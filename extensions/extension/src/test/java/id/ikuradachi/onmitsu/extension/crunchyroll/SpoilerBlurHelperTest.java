package id.ikuradachi.onmitsu.extension.crunchyroll;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SpoilerBlurHelperTest {

    @Test
    public void dpToPxScalesAndGuardsInvalidInputs() {
        assertEquals(48f, SpoilerBlurHelper.dpToPx(16, 3f), 0.001f);
        assertEquals(16f, SpoilerBlurHelper.dpToPx(16, 0f), 0.001f);
        assertEquals(16f, SpoilerBlurHelper.dpToPx(16, -2f), 0.001f);
        assertEquals(0f, SpoilerBlurHelper.dpToPx(0, 3f), 0.001f);
        assertEquals(0f, SpoilerBlurHelper.dpToPx(-5, 3f), 0.001f);
    }

    @Test
    public void blurPixelsPreservesUniformColor() {
        int color = 0xCC336699;
        int w = 8;
        int h = 6;
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = color;
        }

        SpoilerBlurHelper.blurPixels(pixels, w, h, 2);

        for (int pixel : pixels) {
            assertEquals(color, pixel);
        }
    }

    @Test
    public void blurPixelsSmoothsHighContrastBoundary() {
        int w = 10;
        int h = 4;
        int[] pixels = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                pixels[y * w + x] = x < 5 ? 0xFF000000 : 0xFFFFFFFF;
            }
        }

        SpoilerBlurHelper.blurPixels(pixels, w, h, 2);

        int leftEdgeRed = (pixels[4] >>> 16) & 0xff;
        int rightEdgeRed = (pixels[5] >>> 16) & 0xff;
        assertTrue("Expected left edge blurred above 0, got " + leftEdgeRed, leftEdgeRed > 0);
        assertTrue("Expected right edge blurred below 255, got " + rightEdgeRed, rightEdgeRed < 255);
        assertTrue("Expected smooth transition across boundary", leftEdgeRed < rightEdgeRed);
        for (int pixel : pixels) {
            int a = (pixel >>> 24) & 0xff;
            int r = (pixel >>> 16) & 0xff;
            int g = (pixel >>> 8) & 0xff;
            int b = pixel & 0xff;
            assertEquals(255, a);
            assertEquals(r, g);
            assertEquals(g, b);
        }
    }

    @Test
    public void blurPixelsHandlesEdgeCases() {
        int[] single = new int[]{0xFF112233};
        SpoilerBlurHelper.blurPixels(single, 1, 1, 5);
        assertEquals(0xFF112233, single[0]);

        int[] unchanged = new int[]{0xFF000000, 0xFFFFFFFF};
        SpoilerBlurHelper.blurPixels(unchanged, 2, 1, 0);
        assertEquals(0xFF000000, unchanged[0]);
        assertEquals(0xFFFFFFFF, unchanged[1]);

        int[] largeRadius = new int[]{0xFF000000, 0xFFFFFFFF, 0xFF000000};
        SpoilerBlurHelper.blurPixels(largeRadius, 3, 1, 10);
        for (int pixel : largeRadius) {
            int r = (pixel >>> 16) & 0xff;
            assertTrue(r > 0 && r < 255);
        }
    }
}
