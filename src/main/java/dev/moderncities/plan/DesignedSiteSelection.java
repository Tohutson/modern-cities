package dev.moderncities.plan;

import java.util.Optional;

import dev.moderncities.plan.SiteSelector.Rejection;
import dev.moderncities.preview.VanillaTerrain;

/** Candidate screening for designed relief. An exact survey is still needed to build the ring. */
public final class DesignedSiteSelection {
    private static final int INNER_RELIEF = 62;
    private static final int NATIVE_RIM = 20;

    private DesignedSiteSelection() {}

    public static Optional<SiteSelector.Site> select(VanillaTerrain vanilla, int requested) {
        return select(vanilla, vanilla.atSpawnTarget(), requested, new SiteSelector.Rejections());
    }

    public static Optional<SiteSelector.Site> select(VanillaTerrain vanilla, Terrain origin, int requested,
            double minLand) {
        return select(vanilla, origin, requested, minLand, new SiteSelector.Rejections());
    }

    static Optional<SiteSelector.Site> select(VanillaTerrain vanilla, Terrain origin, int requested,
            SiteSelector.Rejections rejects) {
        return select(vanilla, origin, requested, SiteSelector.DEFAULT_MIN_LAND, rejects);
    }

    private static Optional<SiteSelector.Site> select(VanillaTerrain vanilla, Terrain origin, int requested,
            double minLand, SiteSelector.Rejections rejects) {
        var coarse = new Terrain(origin.originX(), origin.originZ(), vanilla::preliminary);
        return SiteSelector.selectCoarse(coarse, requested, minLand,
                candidate -> screen(vanilla, origin, candidate), rejects);
    }

    private static Rejection screen(VanillaTerrain vanilla, Terrain terrain, SiteSelector.Site site) {
        var centre = terrain.at(site.x(), site.z());
        if (centre.ocean()) return Rejection.OCEAN;
        if (centre.water()) {
            return Rejection.WET_CENTRE;
        }
        // Reserve the pinned vanilla rim. Today's blend allows one metre of rise
        // per dry column in the remaining width.
        int available = SiteSelector.MAX_BLEND - NATIVE_RIM;
        for (int i = 0; i < SiteSelector.EDGE_SAMPLES; i++) {
            double angle = i * Math.TAU / SiteSelector.EDGE_SAMPLES;
            int reach = site.radius() + available;
            int x = site.x() + (int) Math.round(reach * Math.cos(angle));
            int z = site.z() + (int) Math.round(reach * Math.sin(angle));
            var edge = terrain.at(x, z);
            if (Math.abs(edge.height() - INNER_RELIEF) > available) {
                return Rejection.BLEND;
            }
        }
        var fringe = vanilla.exactAnnulus(site.x(), site.z(), site.radius() - 2, site.radius() + 1);
        return touchesOcean(site.x(), site.z(), site.radius(), fringe) ? Rejection.OCEAN : null;
    }

    static boolean touchesOcean(int x, int z, int radius, Terrain.Source fringe) {
        int innerSquared = (radius - 2) * (radius - 2);
        for (int row = -radius; row <= radius; row++) {
            int end = (int) Math.sqrt(radius * radius - row * row);
            int gap = (int) Math.ceil(Math.sqrt(Math.max(0, innerSquared - row * row)));
            for (int col = gap; col <= end; col++) {
                if (fringe.sample(x - col, z + row).ocean()
                        || fringe.sample(x + col, z + row).ocean()) {
                    return true;
                }
            }
        }
        return false;
    }

}
