package com.niko.webdroid;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class WebBridgeClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("webdroid");
    static final String START_URL = "https://music.yandex.ru/";
    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;
    private static final int HUD_X = 10;
    private static final int HUD_Y = 10;

    private record PendingFrame(int width, int height, byte[] rgba) {}

    /** Filled on the bridge thread, read on the render thread. Only the newest frame per browser is kept. */
    private final Map<Integer, PendingFrame> pending = new ConcurrentHashMap<>();
    private final Map<Integer, WebFrameTexture> textures = new ConcurrentHashMap<>();
    private BridgeServer bridge;
    private KeyBinding toggleKey;
    private int browserId = -1;
    private boolean visible;

    @Override
    public void onInitializeClient() {
        bridge = new BridgeServer((id, w, h, rgba) -> pending.put(id, new PendingFrame(w, h, rgba)));
        try {
            bridge.start();
        } catch (IOException e) {
            LOGGER.error("WebDroid bridge could not bind 127.0.0.1:{}", BridgeServer.PORT, e);
        }
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.webdroid.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Y, "category.webdroid"));
        HudRenderCallback.EVENT.register(this::onHudRender);
    }

    private void onHudRender(DrawContext context, RenderTickCounter tickCounter) {
        while (toggleKey.wasPressed()) {
            toggle();
        }
        if (!visible || browserId < 0) {
            return;
        }
        PendingFrame frame = pending.remove(browserId);
        WebFrameTexture tex = textures.computeIfAbsent(browserId,
                id -> new WebFrameTexture(Identifier.of("webdroid", "browser_" + id)));
        if (frame != null) {
            tex.upload(frame.width(), frame.height(), frame.rgba());
        }
        if (tex.width() == 0) {
            return;
        }
        context.drawTexture(tex.id(), HUD_X, HUD_Y, WIDTH, HEIGHT,
                0, 0, tex.width(), tex.height(), tex.width(), tex.height());
    }

    /** Shows or hides the window. The browser keeps running when hidden, so playback continues. */
    private void toggle() {
        visible = !visible;
        if (visible && browserId < 0) {
            browserId = bridge.open(START_URL, WIDTH, HEIGHT, false);
        }
    }
}
