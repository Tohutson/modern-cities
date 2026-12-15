package dev.moderncities.plan;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.google.gson.JsonObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;

/** Fixed vanilla samples for the relief preview. This never opens a world. */
public final class ReliefSurvey {
    private static final int STEP = 8;
    private static final int PAD = 32;

    private record Sample(int x, int z, int height, boolean water) {}
    record Survey(long seed, int x, int z, int radius, int step, int[] rings,
            Sample[] samples, Sample[] nativeWater, int upstream, int downstream, boolean joinsVanilla, boolean wetOutlet,
            boolean designedWater) {}

    private ReliefSurvey() {}

    public static void main(String[] args) throws Exception {
        long started = System.nanoTime();
        var site = JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject();
        var raw = JsonParser.parseString(Files.readString(Path.of(args[1]))).getAsJsonObject();
        long seed = site.get("seed").getAsLong();
        var terrain = BakeoffBaseline.vanilla(seed).terrain().atSpawnTarget();
        Survey survey = sample(site, raw, terrain::at, false);
        write(Path.of(args[2]), survey);
        System.out.printf(java.util.Locale.ROOT, "Vanilla survey seed %d: %d samples in %.3f s (includes bootstrap)%n",
                seed, survey.samples().length, (System.nanoTime() - started) / 1e9);
    }

    static Survey sample(JsonObject site, JsonObject raw, ColumnLookup terrain, boolean designedWater) {
        var origin = site.getAsJsonArray("world_origin_xz");
        int x = origin.get(0).getAsInt();
        int z = origin.get(1).getAsInt();
        int radius = site.get("radius").getAsInt();
        long seed = site.get("seed").getAsLong();
        var profile = raw.getAsJsonObject("site").getAsJsonArray("rings");
        var rings = new byte[profile.size()];
        var widths = new int[rings.length];
        for (int i = 0; i < rings.length; i++) {
            widths[i] = profile.get(i).getAsInt();
            rings[i] = (byte) widths[i];
        }
        var water = raw.getAsJsonObject("water");
        var river = water.getAsJsonArray("river");
        var first = river.get(0).getAsJsonObject();
        var last = river.get(river.size() - 1).getAsJsonObject();
        int upstream = terrain.at(first.get("x").getAsDouble(), first.get("z").getAsDouble()).height();
        var terminal = terrain.at(last.get("x").getAsDouble(), last.get("z").getAsDouble());
        int reach = Math.ceilDiv(radius + SiteSelector.MAX_BLEND + PAD, STEP);
        Sample[] samples = IntStream.rangeClosed(-reach, reach).parallel().boxed().flatMap(row ->
                IntStream.rangeClosed(-reach, reach).filter(col -> {
                    double r = STEP * Math.hypot(col, row);
                    return (designedWater ? r > radius : r >= radius - 128 - PAD)
                            && r <= radius + SiteSelector.widthAt(rings, Math.atan2(row, col)) + PAD;
                }).mapToObj(col -> {
                    int dx = STEP * col;
                    int dz = STEP * row;
                    var cell = terrain.at(x + dx, z + dz);
                    return new Sample(dx, dz, cell.height(), cell.water());
                })).toArray(Sample[]::new);
        // The designed water plan supplies interior levels. Legacy plans still
        // read the original vanilla levels for the interior water lattice.
        var wetRuns = raw.getAsJsonArray("vanillaWater");
        Sample[] nativeWater = designedWater ? new Sample[0] : IntStream.range(0, wetRuns.size()).parallel().boxed().flatMap(index -> {
            var run = wetRuns.get(index).getAsJsonObject();
            int dx = run.get("x").getAsInt();
            int dz = run.get("z").getAsInt();
            return IntStream.range(0, run.get("count").getAsInt()).mapToObj(col -> {
                int wx = dx + col * STEP;
                return new Sample(wx, dz, terrain.at(x + wx, z + dz).height(), true);
            });
        }).toArray(Sample[]::new);
        return new Survey(seed, x, z, radius, STEP, widths, samples, nativeWater, upstream, terminal.height(),
                water.get("joinsVanilla").getAsBoolean(), terminal.water(), designedWater);
    }

    @FunctionalInterface
    interface ColumnLookup {
        Terrain.Column at(double x, double z);
    }

    static void write(Path path, Survey survey) throws Exception {
        try (var writer = Files.newBufferedWriter(path)) {
            new Gson().toJson(survey, writer);
        }
    }
}
