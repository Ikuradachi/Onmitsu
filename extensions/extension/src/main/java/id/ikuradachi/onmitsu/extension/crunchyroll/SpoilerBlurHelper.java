package id.ikuradachi.onmitsu.extension.crunchyroll;

import android.graphics.Bitmap;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.widget.ImageView;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Applies hardware RenderEffect blur (API 31+) or downscaled box blur (API 26-30)
 * to the Watch Screen Next Episode thumbnail ImageView.
 */
public final class SpoilerBlurHelper {

    private static final Map<ImageView, Integer> PENDING_BLUR_DP = new WeakHashMap<>();

    // Used only on the main thread. Setting the same instance again does not redraw the view.
    private static RenderEffect cachedEffect;
    private static float cachedEffectPx;

    private SpoilerBlurHelper() {
    }

    /**
     * Blur radius in dp. Patched at build time from the blurRadiusDp option.
     */
    public static int getBlurRadiusDp() {
        return 16;
    }

    public static float dpToPx(int dp, float density) {
        if (dp <= 0) {
            return 0f;
        }
        float safeDensity = density > 0f ? density : 1f;
        return Math.max(1f, dp * safeDensity);
    }

    public static void applyBlur(ImageView view, boolean shouldBlur) {
        if (view == null) {
            return;
        }
        int radiusDp = getBlurRadiusDp();
        if (!shouldBlur || radiusDp <= 0) {
            synchronized (PENDING_BLUR_DP) {
                PENDING_BLUR_DP.remove(view);
            }
            if (Build.VERSION.SDK_INT >= 31) {
                view.setRenderEffect(null);
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            synchronized (PENDING_BLUR_DP) {
                PENDING_BLUR_DP.remove(view);
            }
            float px = dpToPx(radiusDp, view.getResources().getDisplayMetrics().density);
            if (cachedEffect == null || cachedEffectPx != px) {
                cachedEffect = RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP);
                cachedEffectPx = px;
            }
            view.setRenderEffect(cachedEffect);
        } else {
            synchronized (PENDING_BLUR_DP) {
                PENDING_BLUR_DP.put(view, radiusDp);
            }
        }
    }

    public static Drawable maybeBlurDrawable(ImageView view, Drawable drawable) {
        if (Build.VERSION.SDK_INT >= 31 || view == null || !(drawable instanceof BitmapDrawable)) {
            return drawable;
        }
        Integer radiusDp;
        synchronized (PENDING_BLUR_DP) {
            radiusDp = PENDING_BLUR_DP.get(view);
        }
        if (radiusDp == null || radiusDp <= 0) {
            return drawable;
        }
        try {
            Bitmap src = ((BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled() || src.getWidth() <= 1 || src.getHeight() <= 1) {
                return drawable;
            }
            Bitmap working = src;
            boolean copiedSoftware = false;
            if (src.getConfig() == Bitmap.Config.HARDWARE) {
                working = src.copy(Bitmap.Config.ARGB_8888, false);
                if (working == null) {
                    return drawable;
                }
                copiedSoftware = true;
            }
            int w = Math.max(1, working.getWidth() / 4);
            int h = Math.max(1, working.getHeight() / 4);
            Bitmap scaled = Bitmap.createScaledBitmap(working, w, h, true);
            if (copiedSoftware) {
                working.recycle();
            }
            Bitmap out = scaled;
            if (!scaled.isMutable() || scaled.getConfig() != Bitmap.Config.ARGB_8888) {
                out = scaled.copy(Bitmap.Config.ARGB_8888, true);
                if (out == null) {
                    if (scaled != working) {
                        scaled.recycle();
                    }
                    return drawable;
                }
                if (scaled != out && scaled != working) {
                    scaled.recycle();
                }
            }
            float px = dpToPx(radiusDp, view.getResources().getDisplayMetrics().density);
            int scaledRadius = Math.max(1, Math.min(25, Math.round(px / 4f)));
            int[] pixels = new int[w * h];
            out.getPixels(pixels, 0, w, 0, 0, w, h);
            blurPixels(pixels, w, h, scaledRadius);
            out.setPixels(pixels, 0, w, 0, 0, w, h);
            return new BitmapDrawable(view.getResources(), out);
        } catch (Throwable ignored) {
            return drawable;
        }
    }

    static void blurPixels(int[] pixels, int width, int height, int radius) {
        if (pixels == null || width <= 0 || height <= 0 || radius <= 0 || pixels.length < width * height) {
            return;
        }
        int[] tmp = new int[width * height];
        int window = radius * 2 + 1;
        for (int pass = 0; pass < 2; pass++) {
            // Horizontal pass: pixels -> tmp
            for (int y = 0; y < height; y++) {
                int row = y * width;
                int aSum = 0;
                int rSum = 0;
                int gSum = 0;
                int bSum = 0;
                for (int i = -radius; i <= radius; i++) {
                    int x = i < 0 ? 0 : Math.min(i, width - 1);
                    int c = pixels[row + x];
                    aSum += (c >>> 24) & 0xff;
                    rSum += (c >>> 16) & 0xff;
                    gSum += (c >>> 8) & 0xff;
                    bSum += c & 0xff;
                }
                for (int x = 0; x < width; x++) {
                    tmp[row + x] = ((aSum / window) << 24)
                            | ((rSum / window) << 16)
                            | ((gSum / window) << 8)
                            | (bSum / window);
                    int removeX = x - radius;
                    if (removeX < 0) {
                        removeX = 0;
                    }
                    int addX = x + radius + 1;
                    if (addX >= width) {
                        addX = width - 1;
                    }
                    int cRemove = pixels[row + removeX];
                    int cAdd = pixels[row + addX];
                    aSum += ((cAdd >>> 24) & 0xff) - ((cRemove >>> 24) & 0xff);
                    rSum += ((cAdd >>> 16) & 0xff) - ((cRemove >>> 16) & 0xff);
                    gSum += ((cAdd >>> 8) & 0xff) - ((cRemove >>> 8) & 0xff);
                    bSum += (cAdd & 0xff) - (cRemove & 0xff);
                }
            }
            // Vertical pass: tmp -> pixels
            for (int x = 0; x < width; x++) {
                int aSum = 0;
                int rSum = 0;
                int gSum = 0;
                int bSum = 0;
                for (int i = -radius; i <= radius; i++) {
                    int y = i < 0 ? 0 : Math.min(i, height - 1);
                    int c = tmp[y * width + x];
                    aSum += (c >>> 24) & 0xff;
                    rSum += (c >>> 16) & 0xff;
                    gSum += (c >>> 8) & 0xff;
                    bSum += c & 0xff;
                }
                for (int y = 0; y < height; y++) {
                    pixels[y * width + x] = ((aSum / window) << 24)
                            | ((rSum / window) << 16)
                            | ((gSum / window) << 8)
                            | (bSum / window);
                    int removeY = y - radius;
                    if (removeY < 0) {
                        removeY = 0;
                    }
                    int addY = y + radius + 1;
                    if (addY >= height) {
                        addY = height - 1;
                    }
                    int cRemove = tmp[removeY * width + x];
                    int cAdd = tmp[addY * width + x];
                    aSum += ((cAdd >>> 24) & 0xff) - ((cRemove >>> 24) & 0xff);
                    rSum += ((cAdd >>> 16) & 0xff) - ((cRemove >>> 16) & 0xff);
                    gSum += ((cAdd >>> 8) & 0xff) - ((cRemove >>> 8) & 0xff);
                    bSum += (cAdd & 0xff) - (cRemove & 0xff);
                }
            }
        }
    }
}
