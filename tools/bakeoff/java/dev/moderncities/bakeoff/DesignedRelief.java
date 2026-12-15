package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Standalone preview: no world and no changes to production terrain or the street graph. */
public final class DesignedRelief {
    private record Street(double[][] path, StreetHeights.Profile profile) {}
    private record District(String name, double maxDeviation, double meanGrade, double junctionSpread, int junctions, double x, double z) {}
    private record Bridge(String id, double minimumClearance, double maximumClearance, double x, double z) {}
    record Checks(Map<String, Double> maximumGrade, double maximumLandingGrade, double maximumStep,
            List<District> districts, List<Bridge> bridges) {}
    private record Timing(double network, double target, double streets, double ground, double total) {}

    private static final class DistrictStats {
        double deviation, x, z;
        double length;
        double rise;
        int junctions;
        int low = Integer.MAX_VALUE;
        int high = Integer.MIN_VALUE;

        District summary(String name) {
            return new District(name, deviation, length == 0 ? 0 : rise / length,
                    junctions == 0 ? 0 : (high - low) / 2.0, junctions, x, z);
        }
    }

    private DesignedRelief() {}

    public static void main(String[] args) throws Exception {
        Path site = Path.of(args[0]);
        Path input = Path.of(args[1]);
        var rim = Path.of(args[2]);
        var setting = ReliefSurface.Setting.GENTLE;
        Path directory = Path.of(args[3]);
        Files.createDirectories(directory);
        long start = System.nanoTime();
        // The shore planner reads the frozen C centreline. Regeneration and
        // shore geometry are independent until we attach new dry approaches.
        var shorePlan = args.length > 5 ? new ProcessBuilder(Arrays.copyOfRange(args, 5, args.length))
                .inheritIO().start() : null;
        SketchMain.Graph graph;
        try {
            graph = SketchMain.plan("C", site);
            if (shorePlan != null && shorePlan.waitFor() != 0) {
                throw new IllegalStateException("Shore and access planning failed");
            }
        } finally {
            if (shorePlan != null && shorePlan.isAlive()) shorePlan.destroyForcibly();
        }
        var works = args.length > 4 ? PreviewWaterworks.load(Path.of(args[4])) : null;
        if (works != null) graph = works.extend(graph);
        var original = graph;
        StreetCleanup.Result cleanup = null;
        boolean repair = Boolean.getBoolean("moderncities.preview.streetRepair");
        if (repair) {
            var geometry = works != null ? SketchSite.withShorelines(site, works) : graph.site();
            graph = SketchMain.plan("C", geometry, true);
            var inspection = StreetCleanup.inspect(graph.site(), graph.roads());
            cleanup = new StreetCleanup.Result(graph.roads(), inspection, inspection);
            SketchMain.writeGraph(original, directory.resolve("before-graph.json"), 0);
            SketchMain.writeGraph(graph, directory.resolve("graph.json"), 0);
        } else if (Boolean.getBoolean("moderncities.preview.streetCleanup")) {
            cleanup = StreetCleanup.clean(graph.site(), graph.roads());
            graph = graph.withRoads(cleanup.roads());
            SketchMain.writeGraph(original, directory.resolve("before-graph.json"), 0);
            SketchMain.writeGraph(graph, directory.resolve("graph.json"), 0);
        }
        long network = System.nanoTime();
        var surface = new ReliefSurface(original.site(), input, setting, works);
        long target = System.nanoTime();
        var originalStreets = cleanup == null ? null : StreetHeights.solve(original, surface);
        var streets = StreetHeights.solve(graph, surface);
        long heights = System.nanoTime();
        if (!streets.conflicts().isEmpty()) {
            try (var writer = Files.newBufferedWriter(directory.resolve("street-conflicts.json"))) {
                new Gson().toJson(streets.conflicts(), writer);
            }
            throw new IllegalStateException("Street height limits conflict at " + streets.conflicts().size() + " stations");
        }
        var ground = originalStreets == null ? ReliefGround.fill(graph, surface, streets.roads())
                : ReliefGround.fill(original, surface, originalStreets.roads());
        long end = System.nanoTime();
        var columns = ReliefColumns.fit(surface, rim, ground);
        long columnsEnd = System.nanoTime();
        var world = Boolean.getBoolean("moderncities.preview.exportWorld") ? new WorldPreviewLayout(surface, columns) : null;
        var audit = columns.audit(ground.heights(), world == null ? null : world::column);
        if (world != null) {
            world.write(directory.resolve("world-layout.dat"), graph.roads(), streets.roads());
        }

        var timing = new Timing(seconds(start, network), seconds(network, target), seconds(target, heights),
                seconds(heights, end), seconds(start, end));
        var checks = check(graph, surface, streets.roads());
        var roads = new ArrayList<Street>();
        for (int i = 0; i < graph.roads().size(); i++) {
            double[][] points = java.util.Arrays.stream(graph.roads().get(i).path().getCoordinates())
                    .map(p -> new double[]{p.x, p.y}).toArray(double[][]::new);
            roads.add(new Street(points, streets.roads().get(i)));
        }
        var digest = MessageDigest.getInstance("SHA-256");
        String streetData = new Gson().toJson(roads);
        digest.update(streetData.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var stream = new DataOutputStream(new DigestOutputStream(
                new BufferedOutputStream(Files.newOutputStream(directory.resolve("surface.bin"))), digest))) {
            stream.writeInt(surface.extent);
            stream.writeInt(surface.width);
            stream.writeInt(ReliefSurface.STEP);
            for (int i = 0; i < surface.target.length; i++) {
                stream.writeFloat(surface.target[i]);
                stream.writeFloat(ground.heights()[i]);
                stream.writeFloat(surface.water[i]);
                stream.writeByte(surface.zone[i]);
            }
        }
        Files.writeString(directory.resolve("streets.json"), streetData);
        String hash = HexFormat.of().formatHex(digest.digest());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("seed", surface.survey.seed());
        summary.put("centre", List.of(surface.survey.x(), surface.survey.z()));
        summary.put("setting", setting);
        summary.put("radius", surface.survey.radius());
        summary.put("ringWidths", audit.ringWidths());
        summary.put("nativeRimDepth", ReliefSurface.NATIVE_RIM);
        summary.put("networkEdges", graph.roads().size());
        summary.put("hash", hash);
        summary.put("timing", timing);
        summary.put("checks", checks);
        summary.put("ground", ground.faces());
        summary.put("groundConflicts", audit.blendConflicts());
        summary.put("streetConflicts", streets.conflicts());
        summary.put("exactColumns", audit);
        summary.put("exactColumnsSeconds", seconds(end, columnsEnd));
        summary.put("planningSeconds", seconds(start, columnsEnd));
        summary.put("waterOutlet", Map.of("claimedJoin", surface.survey.joinsVanilla(), "sampledWet",
                surface.survey.wetOutlet(), "sampledHeight", surface.survey.downstream()));
        if (cleanup != null) {
            summary.put("streetCleanup", Map.of("before", cleanup.before(), "after", cleanup.after()));
        }
        if (repair) summary.put("growthFinish", graph.finishAudit());
        if (world != null) {
            summary.put("pavementSteps", Map.of("before", world.stepsBefore(), "after", world.stepsAfter()));
        }
        try (var writer = Files.newBufferedWriter(directory.resolve("checks.json"))) {
            new Gson().toJson(summary, writer);
        }

        System.out.printf(Locale.ROOT, "%d %s %s  %.3f s (network %.3f, target %.3f, streets %.3f, ground %.3f, columns %.3f)%n",
                surface.survey.seed(), setting, hash, seconds(start, columnsEnd), timing.network(),
                timing.target(), timing.streets(), timing.ground(), seconds(end, columnsEnd));
    }

    private static double seconds(long from, long to) {
        return (to - from) / 1e9;
    }

    static Checks check(SketchMain.Graph graph, ReliefSurface surface, List<StreetHeights.Profile> roads) {
        Map<String, Double> maximum = new LinkedHashMap<>();
        Map<String, DistrictStats> stats = new LinkedHashMap<>();
        surface.zones.forEach(name -> stats.put(name, new DistrictStats()));
        var degrees = new LinkedHashMap<String, Integer>();
        var endpoints = new LinkedHashMap<String, StreetHeights.Point>();
        Map<String, Bridge> clearances = new LinkedHashMap<>();
        double landing = 0, step = 0;
        for (int road = 0; road < roads.size(); road++) {
            var profile = roads.get(road);
            var line = new LengthIndexedLine(graph.roads().get(road).path());
            var points = profile.points();
            degrees.merge(profile.from(), 1, Integer::sum);
            degrees.merge(profile.to(), 1, Integer::sum);
            endpoints.put(profile.from(), points.getFirst());
            endpoints.put(profile.to(), points.getLast());
            double length = points.getLast().distance();
            for (int i = 1; i < points.size(); i++) {
                var a = points.get(i - 1);
                var b = points.get(i);
                double run = b.distance() - a.distance();
                double rise = Math.abs(b.halfHeight() - a.halfHeight()) / 2.0;
                maximum.merge(profile.roadClass(), rise / run, Math::max);
                if (a.distance() < 20 - 1e-7 || length - b.distance() < 20 - 1e-7) {
                    landing = Math.max(landing, rise / run);
                }
                var mid = line.extractPoint((a.distance() + b.distance()) / 2);
                var district = stats.get(zone(surface, mid.x, mid.y));
                if (district == stats.get("park")) {
                    district = null; // Roads may follow the park boundary; the park has no streets.
                }
                if (district != null) {
                    district.length += run;
                    district.rise += rise;
                }
                // Audit the full walking line at intervals of at most one block.
                int intervals = Math.max(1, (int) Math.ceil(run));
                long previous = a.halfHeight();
                for (int p = 0; p <= intervals; p++) {
                    double t = (double) p / intervals;
                    long next = Math.round(ReliefSurface.mix(a.halfHeight(), b.halfHeight(), t));
                    step = Math.max(step, Math.abs(next - previous) / 2.0);
                    previous = next;
                    var where = line.extractPoint(ReliefSurface.mix(a.distance(), b.distance(), t));
                    var whereDistrict = stats.get(zone(surface, where.x, where.y));
                    if (whereDistrict != null) {
                        double deviation = Math.abs(next / 2.0 - surface.target(where.x, where.y));
                        if (deviation > whereDistrict.deviation) {
                            whereDistrict.deviation = deviation;
                            whereDistrict.x = where.x;
                            whereDistrict.z = where.y;
                        }
                    }
                }
                for (double[] crossing : profile.bridges()) {
                    double first = Math.max(a.distance(), crossing[0] * length);
                    double last = Math.min(b.distance(), crossing[1] * length);
                    if (first >= last) {
                        continue;
                    }
                    var point = line.extractPoint((first + last) / 2);
                    String id = nearestBridge(graph.site(), surface, point);
                    int count = Math.max(1, (int) Math.ceil((last - first) / 2));
                    for (int p = 0; p <= count; p++) {
                        double at = ReliefSurface.mix(first, last, (double) p / count);
                        var where = line.extractPoint(at);
                        double level = ReliefSurface.mix(a.halfHeight(), b.halfHeight(), (at - a.distance()) / run) / 2;
                        double clearance = level - surface.wetHeight(where.x, where.y);
                        var row = new Bridge(id, clearance, clearance, where.x, where.y);
                        clearances.merge(id, row, (old, next) -> {
                            Bridge low = old.minimumClearance() <= next.minimumClearance() ? old : next;
                            return new Bridge(id, low.minimumClearance(),
                                    Math.max(old.maximumClearance(), next.maximumClearance()), low.x(), low.z());
                        });
                    }
                }
            }
        }
        for (var entry : endpoints.entrySet()) {
            var p = entry.getValue();
            var district = stats.get(zone(surface, p.x(), p.z()));
            if (district != null && degrees.get(entry.getKey()) >= 3) {
                district.junctions++;
                district.low = Math.min(district.low, p.halfHeight());
                district.high = Math.max(district.high, p.halfHeight());
            }
        }
        return new Checks(maximum, landing, step, stats.entrySet().stream()
                .map(entry -> entry.getValue().summary(entry.getKey())).toList(),
                List.copyOf(clearances.values()));
    }

    private static String zone(ReliefSurface surface, double x, double z) {
        byte at = surface.zone[surface.index(x, z)];
        return at < 0 ? "" : surface.zones.get(at);
    }

    private static String nearestBridge(SketchSite site, ReliefSurface surface, Coordinate point) {
        if (site == surface.site && surface.works != null) return surface.works.bridgeName(site, point);
        var where = SketchSite.GEOMETRY.createPoint(point);
        return site.bridges.stream().min(java.util.Comparator.comparingDouble(bridge -> bridge.span().distance(where)))
                .orElseThrow().id();
    }
}
