package dev.moderncities.plan;

import dev.moderncities.preview.VanillaTerrain;

/** Terrain access for the standalone frame preview. */
public final class FrameSurvey {
    private FrameSurvey() {}

    public static VanillaTerrain vanilla(long seed) {
        return BakeoffBaseline.vanilla(seed).terrain();
    }

    public static int[] initialRings(int radius) {
        int[] rings = new int[SiteSelector.EDGE_SAMPLES];
        java.util.Arrays.fill(rings, SiteSelector.baseBlend(radius));
        return rings;
    }
}
