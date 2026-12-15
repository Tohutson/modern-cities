package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class SketchMain {
    private SketchMain() {}

    record Graph(SketchSite site, List<SketchNetwork.Road> roads, String name, SketchNetwork.FinishAudit finishAudit) {
        Graph withRoads(List<SketchNetwork.Road> replacement) {
            return new Graph(site, replacement, name, finishAudit);
        }
    }

    static Graph plan(String candidate, Path path) throws Exception {
        boolean grown = candidate.equals("C");
        return plan(candidate, new SketchSite(path, grown));
    }

    static Graph plan(String candidate, SketchSite site) {
        return plan(candidate, site, false);
    }

    static Graph plan(String candidate, SketchSite site, boolean repair) {
        boolean grown = candidate.equals("C");
        SketchNetwork network = new SketchNetwork(site, !candidate.equals("B"), grown, repair);
        String name = switch (candidate) {
            case "A" -> {
                FrameAndFill.plan(network);
                yield "A · Frame and fill";
            }
            case "B" -> {
                new FieldGuided(network).plan();
                yield "B · Field-guided";
            }
            case "C" -> {
                new GrownHistory(network).plan();
                yield "C · Grown history";
            }
            default -> throw new AssertionError(candidate);
        };
        List<SketchNetwork.Road> roads = network.finish();
        if (roads.isEmpty()) {
            throw new IllegalStateException("The sketch produced no connected streets");
        }
        return new Graph(site, roads, name, network.finishAudit());
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !Set.of("A", "B", "C").contains(args[0])) {
            throw new IllegalArgumentException("Supply candidate A, B or C, site JSON and output JSON");
        }
        long started = System.nanoTime();
        Graph graph = plan(args[0], Path.of(args[1]));
        Path output = Path.of(args[2]);
        if (args[0].equals("C") && Boolean.getBoolean("moderncities.preview.streetCleanup")) {
            var cleanup = StreetCleanup.clean(graph.site(), graph.roads());
            Files.createDirectories(output.toAbsolutePath().getParent());
            writeGraph(graph, output.resolveSibling("before-" + output.getFileName()), 0);
            try (var writer = Files.newBufferedWriter(output.resolveSibling("street-cleanup.json"))) {
                new Gson().toJson(Map.of("before", cleanup.before(), "after", cleanup.after()), writer);
            }
            graph = graph.withRoads(cleanup.roads());
        }
        double seconds = (System.nanoTime() - started) / 1e9;
        writeGraph(graph, output, seconds);
        System.out.printf(Locale.ROOT, "%s: %d edges in %.3f s%n", graph.name(), graph.roads().size(), seconds);
    }

    static void writeGraph(Graph graph, Path output, double seconds) throws java.io.IOException {
        SketchSite site = graph.site();
        List<SketchNetwork.Road> plan = graph.roads();
        String name = graph.name();
        Set<String> outlets = new LinkedHashSet<>();
        var rows = plan.stream().map(road -> {
            for (Coordinate end : List.of(road.start(), road.end())) {
                if (site.outlet(end)) {
                    outlets.add(node(end));
                }
            }
            var decks = road.bridge() ? spans(road, site) : List.of();
            var path = java.util.Arrays.stream(road.path().getCoordinates())
                    .map(p -> new double[]{p.x, p.y}).toList();
            return Map.of("nodes", List.of(node(road.start()), node(road.end())), "coordinates", path,
                    "class", road.type().name().toLowerCase(Locale.ROOT), "bridges", decks);
        }).toList();
        if (output.getParent() != null) {
            Files.createDirectories(output.getParent());
        }
        try (var writer = Files.newBufferedWriter(output)) {
            new Gson().toJson(Map.of("version", 1, "name", name, "planning_seconds", seconds,
                    "clipped_nodes", outlets, "edges", rows), writer);
            writer.write('\n');
        }
    }

    static String node(Coordinate p) {
        return Math.round(p.x * 1000) + "/" + Math.round(p.y * 1000);
    }

    static List<double[]> spans(SketchNetwork.Road road, SketchSite site) {
        return spans(road, site.water);
    }

    static List<double[]> spans(SketchNetwork.Road road, Geometry water) {
        LengthIndexedLine index = new LengthIndexedLine(road.path());
        return SketchSite.lines(SketchSite.intersection(road.path(), water)).stream().map(part -> {
            double first = index.project(part.getCoordinateN(0)) / index.getEndIndex();
            double last = index.project(part.getCoordinateN(part.getNumPoints()-1)) / index.getEndIndex();
            return new double[]{Math.min(first, last), Math.max(first, last)};
        }).filter(pair -> pair[1] - pair[0] > 1e-8).toList();
    }
}
