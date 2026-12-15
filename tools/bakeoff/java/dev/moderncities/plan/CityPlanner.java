package dev.moderncities.plan;

import java.util.List;
import java.util.SplittableRandom;

import dev.moderncities.plan.CityPlan.Street;
import dev.moderncities.plan.CityPlan.Water;
import dev.moderncities.plan.SiteSelector.Site;

public final class CityPlanner {
    static final int MAX_LAYOUT_RADIUS = 640;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("Modern Cities");

    private CityPlanner() {}

    @FunctionalInterface
    public interface Survey {
        Terrain.Source disk(int x, int z, int extent);
    }

    public record Result(CityPlan plan, CityLayout layout, int rejected, int wideningPasses,
            long siteNanos, long planNanos, long networkNanos, long surveyNanos, long layoutNanos) {
        public long selectionNanos() {
            return siteNanos + planNanos + surveyNanos + layoutNanos;
        }

        public int layoutPasses() {
            return rejected + wideningPasses + (layout == null ? 0 : 1);
        }
    }

    private record TimedPlan(CityPlan plan, long networkNanos) {}

    private record CheckedSite(CityPlan plan, CityLayout layout) {}

    public static Result prepare(long seed, Terrain terrain, int radius, double minLand, Survey survey) {
        if (radius > MAX_LAYOUT_RADIUS) {
            throw new IllegalArgumentException("Radius must be between " + SiteSelector.MIN_RADIUS
                    + " and " + MAX_LAYOUT_RADIUS);
        }
        long started = System.nanoTime();
        var check = new BlendCheck(seed, terrain, survey);
        var accepted = SiteSelector.select(terrain, radius, minLand, check::fit).orElse(null);
        long siteTime = System.nanoTime() - started - check.planTime - check.surveyTime - check.layoutTime;
        return new Result(accepted == null ? null : accepted.plan(), accepted == null ? null : accepted.layout(),
                check.rejected, check.widened, siteTime, check.planTime, check.networkTime, check.surveyTime,
                check.layoutTime);
    }

    private static final class BlendCheck {
        private final long seed;
        private final Terrain terrain;
        private final Survey survey;
        private int rejected;
        private int widened;
        private long planTime;
        private long networkTime;
        private long surveyTime;
        private long layoutTime;

        private BlendCheck(long seed, Terrain terrain, Survey survey) {
            this.seed = seed;
            this.terrain = terrain;
            this.survey = survey;
        }

        private CheckedSite fit(Site site) {
            LOGGER.info("Checking blend for city candidate ({}, {}) at radius {}", site.x(), site.z(), site.radius());
            while (true) {
                long started = System.nanoTime();
                TimedPlan timed = timedPlan(seed, site, terrain);
                long planned = System.nanoTime();
                var exact = survey.disk(site.x(), site.z(), site.radius() + site.blendWidth());
                long sampled = System.nanoTime();
                CityLayout layout = CityLayout.create(timed.plan(), terrain, exact);
                planTime += planned - started;
                networkTime += timed.networkNanos();
                surveyTime += sampled - planned;
                layoutTime += System.nanoTime() - sampled;
                if (layout.blendConflicts() == 0) {
                    return new CheckedSite(timed.plan(), layout);
                }
                Site wider = site.widen(layout.failedSectors());
                if (wider == site) {
                    rejected++;
                    return null;
                }
                widened++;
                site = wider;
            }
        }
    }

    public static CityPlan plan(long seed, Site site, Terrain terrain) {
        return timedPlan(seed, site, terrain).plan();
    }

    private static TimedPlan timedPlan(long seed, Site site, Terrain terrain) {
        SplittableRandom random = new SplittableRandom(seed);
        var relief = Relief.fromVanilla(site, terrain);
        Water water = new WaterPlanner(terrain, site, relief, random.split()).plan();
        long started = System.nanoTime();
        List<Street> streets = new StreetPlanner(terrain, site, water, random.split()).plan();
        long networkTime = System.nanoTime() - started;
        return new TimedPlan(new CityPlan(seed, site, relief, water, streets,
                new BlockPlanner(terrain, site, water, random.split()).plan(streets)), networkTime);
    }
}
