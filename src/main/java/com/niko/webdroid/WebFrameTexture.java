package com.niko.webdroid;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;

/** GPU texture for one browser. Use only on the render thread. */
final class WebFrameTexture {
    private final Identifier id;
    private NativeImageBackedTexture texture;
    private NativeImage image;
    private int width;
    private int height;

    WebFrameTexture(Identifier id) {
        this.id = id;
    }

    Identifier id() {
        return id;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    /** rgba holds w*h*4 bytes: R, G, B, A per pixel, rows from top to bottom. */
    void upload(int w, int h, byte[] rgba) {
        if (texture == null || w != width || h != height) {
            release();
            image = new NativeImage(w, h, false);
            texture = new NativeImageBackedTexture(image);
            texture.setFilter(true, false);
            MinecraftClient.getInstance().getTextureManager().registerTexture(id, texture);
            width = w;
            height = h;
        }
        int i = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int r = rgba[i] & 0xFF;
                int g = rgba[i + 1] & 0xFF;
                int b = rgba[i + 2] & 0xFF;
                int a = rgba[i + 3] & 0xFF;
                // NativeImage (Yarn 1.21.1) хранит пиксель как ABGR, поэтому порядок другой
                image.setColor(x, y, (a << 24) | (b << 16) | (g << 8) | r);
                i += 4;
            }
        }
        texture.upload();
    }

    void release() {
        if (texture != null) {
            MinecraftClient.getInstance().getTextureManager().destroyTexture(id);
            texture = null;
            image = null;
            width = 0;
            height = 0;
        }
    }
}
