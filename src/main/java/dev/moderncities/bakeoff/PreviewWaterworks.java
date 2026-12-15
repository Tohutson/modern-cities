package dev.moderncities.bakeoff;

import com.google.gson.JsonParser;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Location;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

record PreviewWaterworks(Geometry water, Geometry upper, Geometry weir, Geometry natural, Geometry park, int upperLevel,
                         List<SketchNetwork.Road> additions, List<NamedSpan> bridges,
                         IndexedPointInAreaLocator crest) {
    record NamedSpan(String name, LineString path) {}

    static PreviewWaterworks load(Path file) throws Exception {
        try (var input = Files.newBufferedReader(file)) {
            var root = JsonParser.parseReader(input).getAsJsonObject();
            Geometry water = SketchSite.polygonal(root.getAsJsonObject("water"));
            Geometry upper = SketchSite.polygonal(root.getAsJsonObject("upper"));
            Geometry weir = SketchSite.polygonal(root.getAsJsonObject("weir"));
            Geometry natural = root.has("natural") ? SketchSite.polygonal(root.getAsJsonObject("natural"))
                    : SketchSite.GEOMETRY.createMultiPolygon();
            Geometry park = root.has("park") ? SketchSite.polygonal(root.getAsJsonObject("park")) : null;
            var additions = new ArrayList<SketchNetwork.Road>();
            var bridges = new ArrayList<NamedSpan>();
            for (var row : root.getAsJsonArray("roads")) {
                var entry = row.getAsJsonObject();
                var coordinates = new ArrayList<Coordinate>();
                for (var value : entry.getAsJsonArray("coordinates")) {
                    var pair = value.getAsJsonArray();
                    coordinates.add(new Coordinate(pair.get(0).getAsDouble(), pair.get(1).getAsDouble()));
                }
                var id = entry.get("bridge");
                var line = SketchSite.line(coordinates.toArray(Coordinate[]::new));
                boolean bridge = id != null;
                var type = SketchNetwork.RoadClass.valueOf(entry.get("class").getAsString());
                additions.add(new SketchNetwork.Road(line, type, bridge));
                if (bridge) bridges.add(new NamedSpan(id.getAsString(), line));
            }
            return new PreviewWaterworks(water, upper, weir, natural, park, root.get("upperLevel").getAsInt(),
                    List.copyOf(additions), List.copyOf(bridges),
                    weir.isEmpty() ? null : new IndexedPointInAreaLocator(weir));
        }
    }

    SketchMain.Graph extend(SketchMain.Graph graph) {
        if (additions.isEmpty()) return graph;
        var roads = new ArrayList<>(graph.roads());
        roads.addAll(additions);
        return graph.withRoads(SketchNetwork.node(roads));
    }

    boolean onWeir(int x, int z) {
        return crest != null && crest.locate(new Coordinate(x, z)) != Location.EXTERIOR;
    }

    String bridgeName(SketchSite site, Coordinate point) {
        var where = SketchSite.GEOMETRY.createPoint(point);
        var existing = site.bridges.stream().min(Comparator.comparingDouble(b -> b.span().distance(where))).orElseThrow();
        var added = bridges.stream().min(Comparator.comparingDouble(b -> b.path().distance(where))).orElse(null);
        return added != null && added.path().distance(where) < existing.span().distance(where) ? added.name() : existing.id();
    }
}
