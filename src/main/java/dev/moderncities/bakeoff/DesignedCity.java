package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.moderncities.plan.CityLayout;
import dev.moderncities.plan.DesignedSiteSelection;
import dev.moderncities.plan.SiteSelector;
import dev.moderncities.plan.Terrain;
import dev.moderncities.preview.VanillaTerrain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/** The seed-to-raster path shared by previews and new worlds. */
public final class DesignedCity {
    public record Timings(long selection, long nativeWater, long exactRim, long inputs,
                          long network, long relief, long raster) {
        public String summary() {
            return String.format(Locale.ROOT, "selection %.3fs, native water %.3fs, exact rim %.3fs, "
                            + "shore/bridge/district inputs %.3fs, network %.3fs, relief %.3fs, raster %.3fs",
                    seconds(selection), seconds(nativeWater), seconds(exactRim), seconds(inputs),
                    seconds(network), seconds(relief), seconds(raster));
        }

        private static double seconds(long nanos) { return nanos / 1e9; }
    }

    public record Result(CityLayout layout, Timings timings, JsonObject inputs,
                         int streets, int bridges, int blendConflicts, int waterConflicts, SketchMain.Graph graph) {
        public void writeInputs(Path path) throws IOException {
            try (var output = Files.newBufferedWriter(path)) {
                new Gson().toJson(inputs, output);
            }
        }

        public void writeGraph(Path path) throws IOException {
            SketchMain.writeGraph(graph, path, timings.network() / 1e9);
        }
    }

    public static Result prepare(long seed, VanillaTerrain vanilla, int radius, double minLand) {
        long start = System.nanoTime();
        Terrain terrain = vanilla.atSpawnTarget();
        var site = DesignedSiteSelection.select(vanilla, terrain, radius, minLand).orElse(null);
        long selected = System.nanoTime();
        if (site == null) {
            return new Result(null, new Timings(selected - start, 0, 0, 0, 0, 0, 0),
                    null, 0, 0, 0, 0, null);
        }
        try {
            return fit(seed, terrain, vanilla, site, selected - start);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not build designed city at (" + site.x() + ", "
                    + site.z() + ") radius " + site.radius(), exception);
        }
    }

    private static Result fit(long seed, Terrain terrain, VanillaTerrain vanilla, SiteSelector.Site site, long selection)
            throws Exception {
        var inputs = SeededSite.make(seed, site, terrain);
        long startRim = System.nanoTime();
        int radius = site.radius(), extent = radius + SiteSelector.MAX_BLEND + 2;
        int side = extent * 2 + 1;
        var exact = vanilla.exactAnnulus(site.x(), site.z(), radius - 2, extent + 1);
        var samples = new ArrayList<ReliefSurface.Sample>();
        short[] rim = new short[side * side];
        Arrays.fill(rim, Short.MIN_VALUE);
        for (int z = -extent; z <= extent; z++) {
            int last = (int) Math.sqrt(extent * extent - z * z);
            int gap = (int) Math.ceil(Math.sqrt(Math.max(0, (radius - 2) * (radius - 2) - z * z)));
            for (int x = -last; x <= last; x++) {
                if (Math.abs(x) < gap) continue;
                var sample = exact.sample(site.x() + x, site.z() + z);
                rim[(z + extent) * side + x + extent] = (short) (sample.height() * 2 + (sample.water() ? 1 : 0));
                if (x % ReliefSurface.STEP == 0 && z % ReliefSurface.STEP == 0 && x * x + z * z > radius * radius) {
                    samples.add(new ReliefSurface.Sample(x, z, sample.height(), sample.water()));
                }
            }
        }
        long surveyed = System.nanoTime();
        var original = SketchMain.plan("C", inputs.groundGeometry());
        var planned = SketchMain.plan("C", inputs.geometry(), true);
        double beforeMetres = planned.roads().stream().mapToDouble(road -> road.path().getLength()).sum();
        var streetCleanup = StreetCleanup.clean(planned.site(), planned.roads());
        var graph = streetCleanup.roads().isEmpty() ? planned : planned.withRoads(streetCleanup.roads());
        double afterMetres = graph.roads().stream().mapToDouble(road -> road.path().getLength()).sum();
        double removedMetres = Math.max(0, (beforeMetres - afterMetres) / graph.site().m(1));
        long network = System.nanoTime();
        byte[] ring = site.rings();
        int[] widths = new int[ring.length];
        for (int i = 0; i < ring.length; i++) widths[i] = Byte.toUnsignedInt(ring[i]);
        var survey = new ReliefSurface.Survey(seed, site.x(), site.z(), radius, ReliefSurface.STEP, widths,
                samples.toArray(ReliefSurface.Sample[]::new), null, 64, 62,
                inputs.description().get("joins_vanilla").getAsBoolean(), true, true);
        var surface = new ReliefSurface(graph.site(), survey, ReliefSurface.Setting.GENTLE, inputs.water());
        // Keep the existing fitted terrain and exact blend ring. Only the paved
        // columns use the new graph's profiles.
        var originalStreets = streetHeights(original, surface);
        var ground = ReliefGround.fill(original, surface, originalStreets.roads());
        var streets = original.roads().equals(graph.roads()) ? originalStreets : streetHeights(graph, surface);
        var columns = ReliefColumns.fit(surface, extent, rim, ground);
        long relief = System.nanoTime();
        var raster = new WorldPreviewLayout(surface, columns);
        var audit = columns.audit(ground.heights(), raster::column);
        var layout = raster.finish(graph.roads(), streets.roads());
        var pavement = new JsonObject();
        var gson = new Gson();
        inputs.description().add("street_cleanup", gson.toJsonTree(java.util.Map.of(
                "before", streetCleanup.before(), "after", streetCleanup.after(),
                "removed_metres", removedMetres)));
        inputs.description().add("growth_finish", gson.toJsonTree(graph.finishAudit()));
        inputs.description().addProperty("underlying_surface_hash", audit.hash());
        pavement.add("before", gson.toJsonTree(raster.stepsBefore()));
        pavement.add("after", gson.toJsonTree(raster.stepsAfter()));
        inputs.description().add("pavement_steps", pavement);
        long done = System.nanoTime();
        int bridges = (int) graph.roads().stream().filter(road -> road.bridge()
                && !SketchMain.spans(road, graph.site()).isEmpty()).count();
        var timings = new Timings(selection, inputs.samplingNanos(), surveyed - startRim, inputs.inputNanos(),
                network - surveyed, relief - network, done - relief);
        return new Result(layout, timings, inputs.description(), graph.roads().size(), bridges,
                audit.blendConflicts().size(), audit.waterConflicts().size(), graph);
    }

    private static StreetHeights.Result streetHeights(SketchMain.Graph graph, ReliefSurface surface) {
        var streets = StreetHeights.solve(graph, surface);
        if (!streets.conflicts().isEmpty()) {
            throw new IllegalStateException("Conflicting street elevations: " + streets.conflicts().getFirst()
                    + " and " + (streets.conflicts().size() - 1) + " others");
        }
        return streets;
    }

    private DesignedCity() {}
}
