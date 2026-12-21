package com.niko.webdroid;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mod-side end of the WebView bridge: a loopback server on 127.0.0.1:17864 that an
 * Android WebView host connects to. Written from the protocol observed in Web Droid
 * 26.2 (AndroidBrowserBridge), not copied from it.
 *
 * Only moves bytes. Turning frames into a Minecraft texture is done elsewhere.
 * The FrameListener is called on the bridge thread, so copy the pixels and upload
 * them on the render thread.
 */
public final class BridgeServer {
    public static final int PORT = 17864;

    private static final String HELLO = "WDBRIDGE/1";
    private static final String READY = "READY";
    private static final int MAX_W = 1024;
    private static final int MAX_H = 768;
    private static final int MAX_FRAME_BYTES = 0x300000;
    private static final int MAX_URL_CHARS = 2000;
    private static final int MAX_JS_CHARS = 20000;

    private static final int OP_CREATE = 1;
    private static final int OP_UNREGISTER = 3;
    private static final int OP_NAVIGATE = 4;
    private static final int OP_RESIZE = 5;
    private static final int OP_JS = 6;
    private static final int OP_MOUSE = 7;
    private static final int OP_KEY = 8;
    private static final int OP_WHEEL = 9;
    private static final int OP_FOCUS = 10;
    private static final int OP_FRAME = 100;

    public interface FrameListener {
        void onFrame(int browserId, int width, int height, byte[] rgba);
    }

    private interface Body {
        void write(DataOutputStream d) throws IOException;
    }

    private record Browser(int id, String url, int width, int height, boolean transparent) {}

    private final FrameListener listener;
    private final Map<Integer, Browser> browsers = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Object sendLock = new Object();
    private volatile DataOutputStream out;
    private volatile boolean running;
    private Socket hostSocket;
    private ServerSocket server;

    public BridgeServer(FrameListener listener) {
        this.listener = listener;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), PORT));
        running = true;
        Thread t = new Thread(this::acceptLoop, "webdroid-bridge");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        closeQuietly(server);
        closeConnection();
    }

    public boolean isHostConnected() {
        return out != null;
    }

    // ---------- API for the mod ----------

    /** Registers a browser and sends create now if a host is connected. Returns its id. */
    public int open(String url, int width, int height, boolean transparent) {
        int id = nextId.getAndIncrement();
        Browser b = new Browser(id, url == null ? "about:blank" : cut(url, MAX_URL_CHARS),
                clamp(width, 1, MAX_W), clamp(height, 1, MAX_H), transparent);
        browsers.put(id, b);
        send(d -> writeCreate(d, b));
        return id;
    }

    public void close(int id) {
        if (browsers.remove(id) != null) {
            send(d -> {
                d.writeByte(OP_UNREGISTER);
                d.writeInt(id);
            });
        }
    }

    public void navigate(int id, String url) {
        Browser b = browsers.computeIfPresent(id, (k, v) -> new Browser(k,
                url == null ? "about:blank" : cut(url, MAX_URL_CHARS),
                v.width(), v.height(), v.transparent()));
        if (b != null) {
            send(d -> {
                d.writeByte(OP_NAVIGATE);
                d.writeInt(id);
                d.writeUTF(b.url());
            });
        }
    }

    public void resize(int id, int width, int height) {
        int w = clamp(width, 1, MAX_W);
        int h = clamp(height, 1, MAX_H);
        Browser b = browsers.computeIfPresent(id, (k, v) -> new Browser(k, v.url(), w, h, v.transparent()));
        if (b != null) {
            send(d -> {
                d.writeByte(OP_RESIZE);
                d.writeInt(id);
                d.writeInt(w);
                d.writeInt(h);
            });
        }
    }

    public void executeJs(int id, String script) {
        if (script == null || !browsers.containsKey(id)) return;
        String s = cut(script, MAX_JS_CHARS);
        send(d -> {
            d.writeByte(OP_JS);
            d.writeInt(id);
            d.writeUTF(s);
        });
    }

    /** type: 0 move, 1 press, 2 release. */
    public void mouse(int id, int type, int x, int y, int button) {
        send(d -> {
            d.writeByte(OP_MOUSE);
            d.writeInt(id);
            d.writeByte(type);
            d.writeInt(x);
            d.writeInt(y);
            d.writeInt(button);
        });
    }

    /** type: 0 press, 1 release, 2 typed char. */
    public void key(int id, int type, int keyCode, int modifiers, char c) {
        send(d -> {
            d.writeByte(OP_KEY);
            d.writeInt(id);
            d.writeByte(type);
            d.writeInt(keyCode);
            d.writeInt(modifiers);
            d.writeChar(c);
        });
    }

    public void wheel(int id, int dx, int dy) {
        send(d -> {
            d.writeByte(OP_WHEEL);
            d.writeInt(id);
            d.writeInt(dx);
            d.writeInt(dy);
        });
    }

    public void focus(int id, boolean focused) {
        send(d -> {
            d.writeByte(OP_FOCUS);
            d.writeInt(id);
            d.writeBoolean(focused);
        });
    }

    // ---------- internals ----------

    private void acceptLoop() {
        while (running) {
            Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                return;
            }
            handleHost(s);
        }
    }

    private void handleHost(Socket s) {
        try (s) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(5000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            DataOutputStream dout = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            if (!HELLO.equals(in.readUTF())) return;

            synchronized (sendLock) {
                hostSocket = s;
                dout.writeUTF(READY);
                for (Browser b : browsers.values()) writeCreate(dout, b);
                dout.flush();
                out = dout;
            }
            s.setSoTimeout(0);
            readLoop(in);
        } catch (IOException | RuntimeException e) {
            // host went away or sent something unexpected; drop it and wait for the next one
        } finally {
            closeConnection();
        }
    }

    private void readLoop(DataInputStream in) throws IOException {
        while (true) {
            int op = in.readUnsignedByte();
            if (op != OP_FRAME) throw new IOException("unexpected host opcode " + op);
            int id = in.readInt();
            int w = in.readInt();
            int h = in.readInt();
            int len = in.readInt();
            if (w < 1 || h < 1 || w > MAX_W || h > MAX_H) throw new IOException("bad frame size");
            if ((long) w * h * 4L != len || len > MAX_FRAME_BYTES) throw new IOException("bad frame length");
            byte[] px = new byte[len];
            in.readFully(px);
            if (browsers.containsKey(id)) listener.onFrame(id, w, h, px);
        }
    }

    private static void writeCreate(DataOutputStream d, Browser b) throws IOException {
        d.writeByte(OP_CREATE);
        d.writeInt(b.id());
        d.writeUTF(b.url());
        d.writeInt(b.width());
        d.writeInt(b.height());
        d.writeBoolean(b.transparent());
    }

    private void send(Body body) {
        synchronized (sendLock) {
            DataOutputStream d = out;
            if (d == null) return;
            try {
                body.write(d);
                d.flush();
            } catch (IOException e) {
                closeConnection();
            }
        }
    }

    private void closeConnection() {
        synchronized (sendLock) {
            out = null;
            Socket s = hostSocket;
            hostSocket = null;
            closeQuietly(s);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
