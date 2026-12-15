package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.moderncities.plan.DesignedSiteSelection;
import dev.moderncities.plan.FrameSurvey;
import dev.moderncities.plan.SiteSelector;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Geometry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.moderncities.bakeoff.SketchSite.*;

/** Task 27 preview. It produces sidecars and does not start Minecraft. */
public final class FramePreview {
    private static final Gson JSON = new Gson();

    private FramePreview() {}

    public static void main(String[] args) throws Exception {
        Path sitePath = Path.of(args[0]);
        Path directory = Path.of(args[1]);
        int radius = Integer.parseInt(args[2]);
        Path worksPath = args[3].isEmpty() ? null : Path.of(args[3]);
        Path surveySource = args[4].isEmpty() ? null : Path.of(args[4]);
        Files.createDirectories(directory);
        var seeded = radius == 1000 && !Files.exists(sitePath) ? survey(radius) : null;
        if (seeded != null) write(sitePath, seeded);
        var original = seeded == null ? read(sitePath) : seeded;
        var inputs = original.deepCopy();
        var works = worksPath != null ? PreviewWaterworks.load(worksPath) : seededWater(original);
        SketchSite oldSite;
        if (worksPath != null) {
            oldSite = SketchSite.withShorelines(sitePath, works);
            var footprint = polygonal(original.getAsJsonObject("land")).union(polygonal(original.getAsJsonObject("water")));
            inputs.add("water", JSON.toJsonTree(SeededSite.area(works.water())));
            inputs.add("land", JSON.toJsonTree(SeededSite.area(diff(footprint, works.water()))));
            inputs.add("buffer", JSON.toJsonTree(SeededSite.area(works.water().buffer(original.get("shore_buffer").getAsDouble()))));
            inputs.add("weir", JSON.toJsonTree(SeededSite.area(works.weir())));
        } else {
            oldSite = new SketchSite(original, true);
        }

        // The relief target uses the original districts and water. The framed
        // districts affect street patterns only, so they cannot move the ground.
        Path surveyPath = directory.getParent().resolve("survey-" + radius + "-" + original.get("seed").getAsLong() + ".json");
        ReliefSurface.Survey survey;
        if (surveySource != null) survey = JSON.fromJson(Files.readString(surveySource), ReliefSurface.Survey.class);
        else if (Files.exists(surveyPath)) survey = JSON.fromJson(Files.readString(surveyPath), ReliefSurface.Survey.class);
        else {
            survey = reliefSurvey(original, radius);
            write(surveyPath, survey);
        }

        long start = System.nanoTime();
        var plan = FramedHistory.plan(inputs);
        long network = System.nanoTime();
        var relief = new ReliefSurface(oldSite, survey, ReliefSurface.Setting.GENTLE, works);
        var profiles = StreetHeights.solve(plan.graph(), relief);
        long solved = System.nanoTime();

        var groundAudit = ReliefGround.fill(plan.graph(), relief, profiles.roads()).faces();
        var summary = new LinkedHashMap<String, Object>();
        summary.put("network_seconds", seconds(start, network));
        summary.put("street_relief_seconds", seconds(network, solved));
        summary.put("planning_seconds", seconds(start, solved));
        summary.put("network_stages_seconds", plan.timing());
        summary.put("street_cleanup", StreetCleanup.inspect(plan.graph().site(), plan.graph().roads()));
        summary.put("removed_metres", 0);
        summary.put("whole_loops", plan.loopCount());
        summary.put("substantial_unreached_parcels", plan.substantialUnreached());
        summary.put("height_conflicts", profiles.conflicts());
        summary.put("relief", DesignedRelief.check(plan.graph(), relief, profiles.roads()));
        summary.put("bridge_ends", bridgeEnds(plan));
        summary.put("interpolated_faces", groundAudit.size());
        summary.put("interpolated_face_range_errors", groundAudit.stream().filter(face ->
                face.interiorMin() < face.frontageMin() - .001 || face.interiorMax() > face.frontageMax() + .001).count());
        if (radius == 1000 && !Files.exists(directory.getParent().resolve("before-1000.json"))) {
            SketchMain.writeGraph(SketchMain.plan("C", oldSite, true), directory.getParent().resolve("before-1000.json"), 0);
        }
        var graph = directory.resolve("graph.json");
        plan.site().addProperty("name", "Framed C");
        write(directory.resolve("site.json"), plan.site());
        write(directory.resolve("frame.json"), Map.of("hub", new double[]{plan.hub().x, plan.hub().y},
                "roads", plan.frame().stream().map(road -> Map.of("coordinates", SeededSite.coordinates(road.path()),
                        "class", road.type().name(), "bridge", road.bridge())).toList()));
        SketchMain.writeGraph(plan.graph(), graph, 0);
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update(canonical(read(graph)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update(canonical(plan.site()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update(canonical(read(directory.resolve("frame.json"))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update(canonical(JSON.toJsonTree(profiles)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        summary.put("plan_hash", HexFormat.of().formatHex(digest.digest()));
        write(directory.resolve("checks.json"), summary);
        System.out.printf(Locale.ROOT, "%s: %d road edges, %d bridges, %d loops, %.3f s network, %.3f s heights, %s%n",
                directory.getFileName(), plan.graph().roads().size(), plan.site().get("bridge_budget").getAsInt(),
                plan.loopCount(), seconds(start, network), seconds(network, solved), summary.get("plan_hash"));
    }

    private static List<Map<String, Object>> bridgeEnds(FramedHistory.Result plan) {
        return plan.graph().site().bridges.stream().map(bridge -> {
            var ends = List.of(bridge.axis().getStartPoint().getCoordinate(), bridge.axis().getEndPoint().getCoordinate());
            var tied = ends.stream().map(p -> plan.graph().roads().stream().anyMatch(road -> !road.bridge()
                    && (road.start().distance(p) < .002 || road.end().distance(p) < .002))).toList();
            return Map.<String, Object>of("bridge", bridge.id(), "approaches_joined", tied);
        }).toList();
    }

    private static JsonObject survey(int radius) {
        var vanilla = FrameSurvey.vanilla(4396);
        var terrain = vanilla.atSpawnTarget();
        var site = DesignedSiteSelection.select(vanilla, terrain, radius, SiteSelector.DEFAULT_MIN_LAND).orElseThrow();
        if (site.radius() != radius) throw new IllegalStateException("Selector shrank the 1,000-block site");
        return SeededSite.make(4396, site, terrain).description();
    }

    private static ReliefSurface.Survey reliefSurvey(JsonObject inputs, int radius) {
        long seed = inputs.get("seed").getAsLong();
        var origin = inputs.getAsJsonArray("world_origin_xz");
        int x = origin.get(0).getAsInt(), z = origin.get(1).getAsInt();
        var vanilla = FrameSurvey.vanilla(seed);
        int extent = radius + SiteSelector.MAX_BLEND + 2;
        var exact = vanilla.exactAnnulus(x, z, radius - 2, extent + 1);
        var samples = new ArrayList<ReliefSurface.Sample>();
        for (int dz = -extent; dz <= extent; dz++) {
            for (int dx = -extent; dx <= extent; dx++) {
                long squared = (long) dx * dx + (long) dz * dz;
                if (dx % 8 != 0 || dz % 8 != 0 || squared <= (long) radius * radius
                        || squared > (long) extent * extent) continue;
                var sample = exact.sample(x + dx, z + dz);
                samples.add(new ReliefSurface.Sample(dx, dz, sample.height(), sample.water()));
            }
        }
        int[] rings = FrameSurvey.initialRings(radius);
        return new ReliefSurface.Survey(seed, x, z, radius, ReliefSurface.STEP,
                rings, samples.toArray(ReliefSurface.Sample[]::new), null, 64, 62,
                inputs.get("joins_vanilla").getAsBoolean(), true, true);
    }

    private static PreviewWaterworks seededWater(JsonObject root) {
        Geometry weir = polygonal(root.getAsJsonObject("weir"));
        var parks = new ArrayList<Geometry>();
        root.getAsJsonArray("parks").forEach(p -> parks.add(polygonal(p.getAsJsonObject())));
        return new PreviewWaterworks(polygonal(root.getAsJsonObject("water")),
                polygonal(root.getAsJsonObject("upper_water")), weir, polygonal(root.getAsJsonObject("natural")),
                org.locationtech.jts.operation.union.UnaryUnionOp.union(parks, GEOMETRY), 64, List.of(), List.of(),
                weir.isEmpty() ? null : new IndexedPointInAreaLocator(weir));
    }

    private static String canonical(com.google.gson.JsonElement value) {
        if (value.isJsonArray()) {
            return value.getAsJsonArray().asList().stream().map(FramePreview::canonical)
                    .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        }
        if (value.isJsonObject()) {
            return value.getAsJsonObject().entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(entry -> JSON.toJson(entry.getKey()) + ":" + canonical(entry.getValue()))
                    .collect(java.util.stream.Collectors.joining(",", "{", "}"));
        }
        return value.toString();
    }

    private static JsonObject read(Path path) throws Exception {
        try (var reader = Files.newBufferedReader(path)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static void write(Path path, Object value) throws Exception {
        try (var writer = Files.newBufferedWriter(path)) {
            JSON.toJson(value, writer);
        }
    }

    private static double seconds(long start, long finish) { return (finish - start) / 1e9; }
}
