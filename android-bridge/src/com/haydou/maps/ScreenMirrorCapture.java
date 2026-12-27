package com.haydou.maps;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Captures the live phone screen (Google Maps) via Android MediaProjection without root,
 * crops strictly to the 390:450 portrait map viewport (excluding top turn banner & bottom ETA sheet),
 * skips identical/black frames, and compresses lightweight JPEGs for ACK-paced Bluetooth streaming.
 */
public final class ScreenMirrorCapture {
    public interface Callback {
        boolean shouldCaptureNow();
        void onFrameReady(byte[] jpeg);
        void onFrameSkippedIdle();
        void onMirrorStopped(String reason);
    }

    private static final int OUT_W = MapRenderer.MAP_W; // 195
    private static final int OUT_H = MapRenderer.MAP_H; // 225
    private static final int JPEG_QUALITY = 48;
    private static final long IDLE_KEEPALIVE_MS = 4000L;
    private static final float DIFF_THRESHOLD = 3.5f;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread workerThread;
    private Handler workerHandler;
    private Callback callback;
    private volatile boolean active = false;

    private int capW = 360;
    private int capH = 800;
    private Bitmap rawBmp;
    private Bitmap outBmp;
    private Canvas outCanvas;
    private final Paint blitPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect(0, 0, OUT_W, OUT_H);
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(8192);
    private final int[] lastSig = new int[64 * 3];
    private boolean hasLastSig = false;
    private long lastSentAt = 0L;

    public boolean isActive() {
        return active;
    }

    public synchronized void start(Context ctx, int resultCode, Intent data, Callback cb) throws Exception {
        stop();
        this.callback = cb;

        MediaProjectionManager mpm = (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) throw new Exception("MediaProjectionManager tidak tersedia");

        MediaProjection mp = mpm.getMediaProjection(resultCode, data);
        if (mp == null) throw new Exception("Izin rekam layar ditolak");

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm = ctx.getResources().getDisplayMetrics();
        }
        int realW = Math.max(1, dm.widthPixels);
        int realH = Math.max(1, dm.heightPixels);

        if (realH >= realW) {
            capW = 360;
            capH = Math.max(360, Math.round(360f * realH / realW));
        } else {
            capH = 360;
            capW = Math.max(360, Math.round(360f * realW / realH));
        }
        if ((capW & 1) == 1) capW++;
        if ((capH & 1) == 1) capH++;

        workerThread = new HandlerThread("haydou-mirror");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());

        // Android 14/15 requires registering MediaProjection.Callback BEFORE createVirtualDisplay()
        mp.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (active) {
                    active = false;
                    Callback c = callback;
                    cleanupResources();
                    if (c != null) c.onMirrorStopped("Sesi mirror dihentikan oleh sistem");
                }
            }
        }, workerHandler);

        outBmp = Bitmap.createBitmap(OUT_W, OUT_H, Bitmap.Config.RGB_565);
        outCanvas = new Canvas(outBmp);

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::onImageAvailable, workerHandler);

        virtualDisplay = mp.createVirtualDisplay(
                "HaydouMapsMirror",
                capW,
                capH,
                160,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                workerHandler);

        projection = mp;
        hasLastSig = false;
        lastSentAt = 0L;
        active = true;
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || !active) return;

            Callback cb = this.callback;
            if (cb == null || !cb.shouldCaptureNow()) return;

            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return;
            ByteBuffer buf = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * capW;
            int stridePx = capW + Math.max(0, rowPadding / Math.max(1, pixelStride));

            if (rawBmp == null || rawBmp.getWidth() != stridePx || rawBmp.getHeight() != capH || rawBmp.isRecycled()) {
                if (rawBmp != null && !rawBmp.isRecycled()) rawBmp.recycle();
                rawBmp = Bitmap.createBitmap(stridePx, capH, Bitmap.Config.ARGB_8888);
            }
            buf.rewind();
            rawBmp.copyPixelsFromBuffer(buf);

            // Compute portrait crop matching watch 390:450 ratio
            if (capH >= capW) {
                int srcW = capW;
                int srcH = Math.min(capH, Math.round(capW * 450f / 390f));
                int srcTop = Math.min(capH - srcH, Math.round(capH * 0.21f));
                if (srcTop < 0) srcTop = 0;
                srcRect.set(0, srcTop, srcW, srcTop + srcH);
            } else {
                int srcH = Math.round(capH * 0.80f);
                int srcW = Math.min(capW, Math.round(srcH * 390f / 450f));
                int srcLeft = Math.max(0, (capW - srcW) / 2);
                int srcTop = Math.max(0, (capH - srcH) / 2);
                srcRect.set(srcLeft, srcTop, srcLeft + srcW, srcTop + srcH);
            }

            if (outBmp == null || outBmp.isRecycled() || outCanvas == null) return;
            outCanvas.drawColor(Color.BLACK);
            outCanvas.drawBitmap(rawBmp, srcRect, dstRect, blitPaint);

            // Smart black-screen & idle-frame filter on an 8x8 sample grid
            int[] sig = new int[64 * 3];
            int maxLum = 0;
            int idx = 0;
            float diffSum = 0f;
            for (int gy = 0; gy < 8; gy++) {
                int sy = (gy * OUT_H + OUT_H / 2) / 8;
                for (int gx = 0; gx < 8; gx++) {
                    int sx = (gx * OUT_W + OUT_W / 2) / 8;
                    int px = outBmp.getPixel(sx, sy);
                    int r = Color.red(px);
                    int g = Color.green(px);
                    int b = Color.blue(px);
                    int lum = (r + g + b) / 3;
                    if (lum > maxLum) maxLum = lum;
                    sig[idx] = r;
                    sig[idx + 1] = g;
                    sig[idx + 2] = b;
                    if (hasLastSig) {
                        diffSum += Math.abs(r - lastSig[idx])
                                + Math.abs(g - lastSig[idx + 1])
                                + Math.abs(b - lastSig[idx + 2]);
                    }
                    idx += 3;
                }
            }

            // Skip completely black frames (screen off / locked)
            if (maxLum < 8) return;

            long now = System.currentTimeMillis();
            float meanDiff = diffSum / (64f * 3f);
            if (hasLastSig && meanDiff < DIFF_THRESHOLD && (now - lastSentAt) < IDLE_KEEPALIVE_MS) {
                cb.onFrameSkippedIdle();
                return;
            }

            jpegOut.reset();
            outBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegOut);
            byte[] jpeg = jpegOut.toByteArray();
            if (jpeg.length < 100) return;

            System.arraycopy(sig, 0, lastSig, 0, sig.length);
            hasLastSig = true;
            lastSentAt = now;
            cb.onFrameReady(jpeg);
        } catch (Throwable ignored) {
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public synchronized void stop() {
        active = false;
        cleanupResources();
    }

    private void cleanupResources() {
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (imageReader != null) {
                imageReader.setOnImageAvailableListener(null, null);
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (projection != null) {
                projection.stop();
                projection = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (workerThread != null) {
                if (Build.VERSION.SDK_INT >= 18) workerThread.quitSafely();
                else workerThread.quit();
                workerThread = null;
                workerHandler = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (rawBmp != null && !rawBmp.isRecycled()) rawBmp.recycle();
            rawBmp = null;
        } catch (Throwable ignored) {}
        try {
            if (outBmp != null && !outBmp.isRecycled()) outBmp.recycle();
            outBmp = null;
            outCanvas = null;
        } catch (Throwable ignored) {}
        hasLastSig = false;
    }
}
