package dev.moderncities.plan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Function;

public final class SiteSelector {
    public static final double DEFAULT_MIN_LAND = 0.85;
    public static final int SEARCH_DISTANCE = 2048;
    public static final int FAR_SEARCH_DISTANCE = 32768;
    public static final int MIN_RADIUS = 128;
    public static final int MAX_RADIUS = 3000;

    private static final int CENTRE_STEP = 32;
    private static final int RADIUS_STEP = 32;
    private static final int FIRST_SURVEY_STEP = 256;
    private static final int COARSE_SURVEY_STEP = 64;
    static final int EDGE_SAMPLES = 64;
    public static final int MAX_BLEND = 160;

    private SiteSelector() {}

    public record Site(int x, int z, int radius, int blendWidth, double landFraction, double edgeGrade, byte[] rings) {
        public Site {
            rings = rings.clone();
        }

        @Override
        public byte[] rings() {
            return rings.clone();
        }

        public Site widen(boolean[] sectors) {
            byte[] wider = rings();
            int largest = blendWidth;
            for (int i = 0; i < wider.length; i++) {
                int extra = 0;
                for (int adjacent = -4; adjacent <= 4; adjacent++) {
                    if (sectors[Math.floorMod(i + adjacent, wider.length)]) {
                        extra = Math.max(extra, 32 - 6 * Math.abs(adjacent));
                    }
                }
                int width = Math.min(MAX_BLEND, Byte.toUnsignedInt(wider[i]) + extra);
                wider[i] = (byte) width;
                largest = Math.max(largest, width);
            }
            return Arrays.equals(wider, rings) ? this : new Site(x, z, radius, largest, landFraction, edgeGrade, wider);
        }
    }

    static int baseBlend(int radius) {
        return Math.clamp(radius / 3, 64, 112);
    }

    static double widthAt(byte[] rings, double angle) {
        double sector = angle * rings.length / Math.TAU + rings.length;
        int index = (int) sector % rings.length;
        return Relief.interpolate(Byte.toUnsignedInt(rings[index]), Byte.toUnsignedInt(rings[(index + 1) % rings.length]),
                sector - Math.floor(sector));
    }

    private record Offset(int x, int z) {
        long distanceSquared() {
            return (long) x * x + (long) z * z;
        }
    }

    public static Optional<Site> find(Terrain terrain, int radius, double minLand) {
        validate(radius, minLand);
        return search(terrain, radius, minLand, centres(SEARCH_DISTANCE), 0,
                SEARCH_DISTANCE, Function.identity(), Terrain.SAMPLE_STEP, null);
    }

    static <T> Optional<T> select(Terrain terrain, int requested, double minLand, Function<Site, T> fit) {
        return select(terrain, requested, minLand, fit, Terrain.SAMPLE_STEP, null);
    }

    private static <T> Optional<T> select(Terrain terrain, int requested, double minLand, Function<Site, T> fit,
            int sampleStep, Rejections rejections) {
        validate(requested, minLand);
        int floor = Math.max(MIN_RADIUS, Math.ceilDiv(3 * requested, 4));
        List<Offset> nearby = centres(SEARCH_DISTANCE);
        for (int radius = requested; ; radius = Math.max(floor, radius - RADIUS_STEP)) {
            Optional<T> result = search(terrain, radius, minLand, nearby, 0, SEARCH_DISTANCE, fit, sampleStep, rejections);
            if (result.isPresent()) {
                return result;
            }
            if (radius == floor) {
                return searchFarther(terrain, floor, minLand, nearby.size(), fit, sampleStep, rejections);
            }
        }
    }

    /** The designed-relief preview shares the spawn grid, radius fallback and tie-breaks. */
    static Optional<Site> selectCoarse(Terrain terrain, int requested, double minLand,
            Function<Site, Rejection> screen, Rejections rejections) {
        return select(terrain, requested, minLand, site -> {
            Rejection rejection = screen.apply(site);
            if (rejection == null) {
                return site;
            }
            rejections.add(rejection);
            return null;
        }, CENTRE_STEP, rejections);
    }

    enum Rejection { OCEAN, WET_CENTRE, LAND_SHARE, BLEND }

    static final class Rejections {
        private final AtomicIntegerArray counts = new AtomicIntegerArray(Rejection.values().length);

        void add(Rejection reason) {
            counts.incrementAndGet(reason.ordinal());
        }

        int count(Rejection reason) {
            return counts.get(reason.ordinal());
        }
    }

    private static <T> Optional<T> searchFarther(Terrain terrain, int floor, double minLand, int checked,
            Function<Site, T> fit, int sampleStep, Rejections rejections) {
        for (int distance = 4 * SEARCH_DISTANCE; distance <= FAR_SEARCH_DISTANCE; distance *= 2) {
            List<Offset> expanded = centres(distance);
            Optional<T> result = search(terrain, floor, minLand, expanded, checked, distance, fit, sampleStep, rejections);
            if (result.isPresent()) {
                return result;
            }
            checked = expanded.size();
        }
        return Optional.empty();
    }

    private static void validate(int radius, double minLand) {
        if (radius < MIN_RADIUS || radius > MAX_RADIUS) {
            throw new IllegalArgumentException("Radius must be between " + MIN_RADIUS + " and " + MAX_RADIUS);
        }
        if (!(minLand > 0 && minLand <= 1)) {
            throw new IllegalArgumentException("Minimum land fraction must be greater than zero and at most one");
        }
    }

    private static List<Offset> centres(int distance) {
        List<Offset> centres = diskOffsets(distance, CENTRE_STEP);
        centres.sort(Comparator.comparingLong(Offset::distanceSquared)
                .thenComparingInt(Offset::x).thenComparingInt(Offset::z));
        return centres;
    }

    private static <T> Optional<T> search(Terrain terrain, int radius, double minLand, List<Offset> centres,
            int start, int distance, Function<Site, T> fit, int sampleStep, Rejections rejections) {
        int blend = baseBlend(radius);
        Survey survey = surveyOffsets(radius, sampleStep);
        int requiredLand = (int) Math.ceil(survey.offsets().size() * minLand);
        var ocean = new OceanExclusions(radius, distance);
        var order = Comparator.comparingLong((Site site) -> distanceSquared(terrain, site))
                .thenComparingDouble(Site::edgeGrade).thenComparingInt(Site::x).thenComparingInt(Site::z);
        for (int first = start; first < centres.size();) {
            int end = Math.min(first + (first == 0 ? 1 : 32), centres.size());
            while (end < centres.size()
                    && centres.get(end).distanceSquared() == centres.get(end - 1).distanceSquared()) {
                end++;
            }
            List<Site> candidates = centres.subList(first, end).parallelStream()
                    .map(offset -> candidate(terrain, radius, blend, survey, requiredLand, offset, ocean, rejections))
                    .filter(site -> site != null)
                    .sorted(order).toList();
            for (Site site : candidates) {
                T accepted = fit.apply(site);
                if (accepted != null) {
                    return Optional.of(accepted);
                }
            }
            first = end;
        }
        return Optional.empty();
    }

    private static long distanceSquared(Terrain terrain, Site site) {
        long dx = site.x() - terrain.originX();
        long dz = site.z() - terrain.originZ();
        return dx * dx + dz * dz;
    }

    private static Site candidate(Terrain terrain, int radius, int blend, Survey survey,
            int requiredLand, Offset offset, OceanExclusions ocean, Rejections rejections) {
        int x = terrain.originX() + offset.x();
        int z = terrain.originZ() + offset.z();
        if (rejections == null && ocean.excludes(offset)) {
            return null;
        }
        Terrain.Column centre = terrain.at(x, z);
        if (rejections == null && centre.ocean()) {
            ocean.record(offset.x(), offset.z());
        }
        if (centre.water() || centre.ocean()) {
            if (rejections != null) rejections.add(centre.ocean() ? Rejection.OCEAN : Rejection.WET_CENTRE);
            return null;
        }
        int land = landCount(terrain, offset, survey, requiredLand, ocean, rejections);
        return land < requiredLand ? null : edgeProfile(terrain, x, z, radius, blend,
                (double) land / survey.offsets().size());
    }

    private static List<Offset> diskOffsets(int radius, int step) {
        List<Offset> offsets = new ArrayList<>();
        for (int z = -(radius / step) * step; z <= radius; z += step) {
            for (int x = -(radius / step) * step; x <= radius; x += step) {
                Offset offset = new Offset(x, z);
                if (offset.distanceSquared() <= radius * radius) {
                    offsets.add(offset);
                }
            }
        }
        return offsets;
    }

    private record Survey(List<Offset> offsets, int coarseCount) {}

    private static Survey surveyOffsets(int radius, int sampleStep) {
        // A single ocean column rules out a site. Check distributed positions before
        // filling the intervening rows, but use the full lattice for every passing site.
        List<Offset> offsets = new ArrayList<>();
        int coarseCount = 0;
        for (int step = FIRST_SURVEY_STEP; step >= sampleStep; step /= 2) {
            for (Offset offset : diskOffsets(radius, step)) {
                if (step == FIRST_SURVEY_STEP || offset.x() % (2 * step) != 0 || offset.z() % (2 * step) != 0) {
                    offsets.add(offset);
                }
            }
            if (step == COARSE_SURVEY_STEP) {
                coarseCount = offsets.size();
            }
        }
        return new Survey(offsets, coarseCount);
    }

    private static int landCount(Terrain terrain, Offset centre, Survey survey, int requiredLand,
            OceanExclusions ocean, Rejections rejections) {
        List<Offset> offsets = survey.offsets();
        int allowedWater = offsets.size() - requiredLand;
        int firstPass = rejections != null || offsets.size() < 16384 ? offsets.size() : survey.coarseCount();
        int water = 0;
        for (int index = 0; index < firstPass; index++) {
            Terrain.Column column = surveyColumn(terrain, centre, offsets.get(index), ocean, rejections == null);
            if (column.ocean() || column.water() && ++water > allowedWater) {
                if (rejections != null) rejections.add(column.ocean() ? Rejection.OCEAN : Rejection.LAND_SHARE);
                return -1;
            }
        }
        if (firstPass == offsets.size()) {
            return offsets.size() - water;
        }
        if (ocean.excludes(centre)) {
            return -1;
        }
        // A large disk that passes the cheap rejection pass still needs every
        // lattice position. Split that work even when there is only one candidate left.
        var totalWater = new AtomicInteger(water);
        boolean rejected = offsets.subList(firstPass, offsets.size()).parallelStream().anyMatch(offset -> {
            Terrain.Column column = surveyColumn(terrain, centre, offset, ocean, true);
            return column.ocean() || column.water() && totalWater.incrementAndGet() > allowedWater;
        });
        return rejected ? -1 : offsets.size() - totalWater.get();
    }

    private static Terrain.Column surveyColumn(Terrain terrain, Offset centre, Offset offset, OceanExclusions ocean, boolean record) {
        int x = centre.x() + offset.x();
        int z = centre.z() + offset.z();
        Terrain.Column column = terrain.at(terrain.originX() + x, terrain.originZ() + z);
        if (record && column.ocean()) {
            ocean.record(x, z);
        }
        return column;
    }

    private static final class OceanExclusions {
        private final int extent;
        private final int side;
        private final BitSet excluded;
        private final HashSet<Long> recorded = new HashSet<>();
        private final int radius;

        OceanExclusions(int radius, int distance) {
            this.radius = radius;
            extent = distance / CENTRE_STEP;
            side = extent * 2 + 1;
            excluded = new BitSet(side * side);
        }

        synchronized boolean excludes(Offset centre) {
            return excluded.get(index(centre.x() / CENTRE_STEP, centre.z() / CENTRE_STEP));
        }

        synchronized void record(int x, int z) {
            if (!recorded.add(((long) x << 32) | Integer.toUnsignedLong(z))) {
                return;
            }
            // Centres on this lattice are disqualified exactly when their survey disk
            // includes this ocean sample. Mark each intersecting row as one range.
            int minZ = Math.max(-extent, Math.ceilDiv(z - radius, CENTRE_STEP));
            int maxZ = Math.min(extent, Math.floorDiv(z + radius, CENTRE_STEP));
            for (int row = minZ; row <= maxZ; row++) {
                int dz = row * CENTRE_STEP - z;
                int halfWidth = (int) Math.sqrt(radius * radius - dz * dz);
                int minX = Math.max(-extent, Math.ceilDiv(x - halfWidth, CENTRE_STEP));
                int maxX = Math.min(extent, Math.floorDiv(x + halfWidth, CENTRE_STEP));
                if (minX <= maxX) {
                    excluded.set(index(minX, row), index(maxX, row) + 1);
                }
            }
        }

        private int index(int x, int z) {
            return (z + extent) * side + x + extent;
        }
    }

    private static Site edgeProfile(Terrain terrain, int x, int z, int radius, int blend, double land) {
        double[] grades = new double[EDGE_SAMPLES];
        int[] required = new int[EDGE_SAMPLES];
        int maximum = blend;
        for (int index = 0; index < grades.length; index++) {
            double angle = index * Math.TAU / grades.length;
            double dx = Math.cos(angle);
            double dz = Math.sin(angle);
            int inner = terrain.at(x + (radius - 32) * dx, z + (radius - 32) * dz).height();
            int far = terrain.at(x + (radius + blend) * dx, z + (radius + blend) * dz).height();
            int middle = terrain.at(x + (radius + blend / 2.0) * dx, z + (radius + blend / 2.0) * dz).height();
            int rise = Math.abs(far - inner);
            grades[index] = rise / (double) (blend + 32);
            required[index] = Math.clamp(2 * Math.max(rise - 20, Math.abs(far - middle)), blend, MAX_BLEND);
        }
        byte[] ring = new byte[EDGE_SAMPLES];
        for (int index = 0; index < ring.length; index++) {
            int width = required[index];
            for (int adjacent = -4; adjacent <= 4; adjacent++) {
                int next = Math.floorMod(index + adjacent, ring.length);
                width = Math.max(width, required[next] - 12 * Math.abs(adjacent));
            }
            ring[index] = (byte) width;
            maximum = Math.max(maximum, width);
        }
        Arrays.sort(grades);
        double percentile = grades[(int) Math.ceil(0.90 * grades.length) - 1];
        return new Site(x, z, radius, maximum, land, percentile, ring);
    }
}
