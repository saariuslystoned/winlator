package com.winlator.cmod.xserver;

import android.graphics.Bitmap;

import com.winlator.cmod.renderer.GPUImage;

import java.nio.ByteBuffer;

public class Pixmap extends XResource {
    public final Drawable drawable;

    public Pixmap(Drawable drawable) {
        super(drawable.id);
        this.drawable = drawable;
    }

    public Bitmap toBitmap(Pixmap maskPixmap) {
        Bitmap bitmap = Bitmap.createBitmap(drawable.width, drawable.height, Bitmap.Config.ARGB_8888);
        GPUImage colorGpu = drawable.getTexture() instanceof GPUImage ? (GPUImage)drawable.getTexture() : null;
        GPUImage maskGpu = maskPixmap != null && maskPixmap.drawable.getTexture() instanceof GPUImage ? (GPUImage)maskPixmap.drawable.getTexture() : null;
        if (colorGpu != null || maskGpu != null) {
            try (GPUImage.MultiBufferLock locks = GPUImage.lockMultiple(
                    new GPUImage[]{colorGpu, maskGpu},
                    new int[]{GPUImage.LOCK_READ, GPUImage.LOCK_READ})) {
                if (locks == null) return bitmap;
                ByteBuffer colorData = colorGpu != null ? locks.bufferFor(colorGpu) : drawable.getData();
                ByteBuffer maskData = maskPixmap != null ? (maskGpu != null ? locks.bufferFor(maskGpu) : maskPixmap.drawable.getData()) : null;
                toBitmap(colorData, maskData, bitmap);
            }
            return bitmap;
        }
        ByteBuffer maskData = maskPixmap != null ? maskPixmap.drawable.getData() : null;
        toBitmap(drawable.getData(), maskData, bitmap);
        return bitmap;
    }

    private static native void toBitmap(ByteBuffer colorData, ByteBuffer maskData, Bitmap bitmap);
}
