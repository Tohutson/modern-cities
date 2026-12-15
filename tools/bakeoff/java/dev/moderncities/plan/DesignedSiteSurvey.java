package dev.moderncities.plan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.IntStream;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.moderncities.plan.SiteSelector.Rejection;
import dev.moderncities.preview.VanillaTerrain;

/** Standalone designed-relief screening. No server, chunk generation or full layout. */
public final class DesignedSiteSurvey {
    private DesignedSiteSurvey() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3 && args.length != 6) {
            throw new IllegalArgumentException("Expected seed, radius, mode and optionally site, raw plan and output");
        }
        String mode = args[2];
        if (!(mode.equals("select") || mode.equals("sample") || mode.equals("fixed") || mode.equals("audit"))
                || mode.equals("fixed") && args.length != 6
                || args.length == 6 && !mode.equals("fixed") && !mode.equals("sample")) {
            throw new IllegalArgumentException("Invalid survey mode or planning inputs");
        }
        long seed = Long.parseLong(args[0]);
        int requested = Integer.parseInt(args[1]);
        var vanilla = BakeoffBaseline.vanilla(seed).terrain();
        var origin = vanilla.atSpawnTarget();
        if (mode.equals("fixed")) {
            var inputs = readInputs(args);
            if (inputs.seed() != seed) {
                throw new IllegalArgumentException("Fixed site seed does not match survey seed");
            }
            long start = System.nanoTime();
            sample(vanilla, origin, inputs, inputs.x(), inputs.z(), inputs.radius(), start, start, false);
            return;
        }
        long start = System.nanoTime();
        var rejects = new SiteSelector.Rejections();
        var site = DesignedSiteSelection.select(vanilla, origin, requested, rejects).orElse(null);
        long selected = System.nanoTime();
        System.out.printf(Locale.ROOT, "Seed %d requested %d, spawn (%d,%d), selection %.3f s%n",
                seed, requested, origin.originX(), origin.originZ(), seconds(start, selected));
        if (site != null) {
            System.out.printf(Locale.ROOT, "Site proposal (%d,%d) radius %d, distance %.1f, coarse land %.3f, width %d, ring profile %08x%n",
                    site.x(), site.z(), site.radius(), Math.hypot(site.x() - origin.originX(), site.z() - origin.originZ()),
                    site.landFraction(), site.blendWidth(), Arrays.hashCode(site.rings()));
        }
        System.out.printf(Locale.ROOT, "Rejections: %d ocean, %d wet centre, %d land share, %d blend%n",
                rejects.count(Rejection.OCEAN), rejects.count(Rejection.WET_CENTRE),
                rejects.count(Rejection.LAND_SHARE), rejects.count(Rejection.BLEND));
        if (site == null && args.length == 6) {
            throw new IllegalStateException("No site was selected for the supplied planning inputs");
        }
        if (site != null && mode.equals("audit")) {
            auditFootprint(origin, site);
        }
        if (site != null && mode.equals("sample")) {
            var inputs = args.length > 3 ? readInputs(args) : null;
            if (inputs != null && (inputs.seed() != seed || inputs.x() != site.x() || inputs.z() != site.z()
                    || inputs.radius() != site.radius())) {
                throw new IllegalArgumentException("Planning inputs belong to a different site");
            }
            sample(vanilla, origin, inputs, site.x(), site.z(), site.radius(), start, selected, true);
        }
    }

    private static void auditFootprint(Terrain terrain, SiteSelector.Site site) {
        long start = System.nanoTime();
        int radius = site.radius(), extent = radius / Terrain.SAMPLE_STEP;
        int[] counts = IntStream.rangeClosed(-extent, extent).parallel().collect(() -> new int[3], (row, dz) -> {
            int z = dz * Terrain.SAMPLE_STEP;
            int last = (int) Math.sqrt(radius * radius - z * z) / Terrain.SAMPLE_STEP;
            for (int dx = -last; dx <= last; dx++) {
                var column = terrain.at(site.x() + dx * Terrain.SAMPLE_STEP, site.z() + z);
                row[column.ocean() ? 2 : column.water() ? 1 : 0]++;
            }
        }, (a, b) -> {
            for (int i = 0; i < a.length; i++) a[i] += b[i];
        });
        double land = (double) counts[0] / (counts[0] + counts[1] + counts[2]);
        System.out.printf(Locale.ROOT, "8 m footprint control: %d land, %d inland water, %d ocean, %.3f land, %.3f s, %s%n",
                counts[0], counts[1], counts[2], land, seconds(start, System.nanoTime()),
                counts[2] == 0 && land >= SiteSelector.DEFAULT_MIN_LAND ? "pass" : "rejected");
    }

    private record Inputs(JsonObject site, JsonObject raw, Path output, long seed, int x, int z, int radius) {}

    private static Inputs readInputs(String[] args) throws Exception {
        var site = read(args[3]);
        var centre = site.getAsJsonArray("world_origin_xz");
        return new Inputs(site, read(args[4]), Path.of(args[5]), site.get("seed").getAsLong(),
                centre.get(0).getAsInt(), centre.get(1).getAsInt(), site.get("radius").getAsInt());
    }

    private static JsonObject read(String path) throws Exception {
        return JsonParser.parseString(Files.readString(Path.of(path))).getAsJsonObject();
    }

    private static void sample(VanillaTerrain vanilla, Terrain coarse, Inputs inputs, int x, int z, int radius,
            long start, long selected, boolean checkedFringe) throws Exception {
        int inner = radius - ReliefRimSurvey.PADDING;
        int outer = radius + SiteSelector.MAX_BLEND + ReliefRimSurvey.PADDING + 1;
        var exact = vanilla.exactAnnulus(x, z, inner, outer);
        long sampled = System.nanoTime();
        if (checkedFringe) {
            System.out.printf(Locale.ROOT, "Exact ring %.3f s, total %.3f s, ocean inside outer 2 m: %b%n",
                    seconds(selected, sampled), seconds(start, sampled), DesignedSiteSelection.touchesOcean(x, z, radius, exact));
        }
        if (inputs == null) return;

        var survey = ReliefSurvey.sample(inputs.site(), inputs.raw(), (wx, wz) -> {
            int sx = coarse.snapX(wx);
            int sz = coarse.snapZ(wz);
            long dx = sx - x;
            long dz = sz - z;
            long squared = dx * dx + dz * dz;
            return squared >= inner * inner && squared < outer * outer
                    ? exact.sample(sx, sz) : coarse.at(sx, sz);
        }, true);
        long complete = System.nanoTime();
        Files.createDirectories(inputs.output());
        ReliefSurvey.write(inputs.output().resolve("coarse.json"), survey);
        int columns = ReliefRimSurvey.write(inputs.output().resolve("rim.bin.gz"), inputs.seed(), x, z, radius, exact);
        System.out.printf(Locale.ROOT, "%d exact columns in %.3f s, remaining coarse %.3f s, total %.3f s%n",
                columns, seconds(selected, sampled), seconds(sampled, complete), seconds(start, complete));
    }

    private static double seconds(long from, long to) {
        return (to - from) / 1e9;
    }
}
