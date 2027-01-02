package id.ikuradachi.onmitsu.extension.crunchyroll;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class SpeedHelper {

    private static final List<Float> ALL_SPEEDS = Arrays.asList(
        4.0f, 3.5f, 3.0f, 2.5f, 2.25f, 2.0f, 1.75f, 1.5f, 1.25f, 1.0f, 0.75f, 0.5f
    );

    /**
     * Maximum playback speed included in the menu. Patched at build time by PlaybackSpeedPatch.
     */
    public static float getMaxSpeed() {
        return 4.0f;
    }

    public static List<Float> buildSpeeds() {
        float maxSpeed = getMaxSpeed();
        List<Float> filtered = new ArrayList<>();
        for (Float speed : ALL_SPEEDS) {
            if (speed <= maxSpeed) {
                filtered.add(speed);
            }
        }
        return filtered.isEmpty() ? ALL_SPEEDS : filtered;
    }
}
