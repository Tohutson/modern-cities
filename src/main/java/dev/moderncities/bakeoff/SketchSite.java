package dev.moderncities.bakeoff;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.union.UnaryUnionOp;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SketchSite {
    static final GeometryFactory GEOMETRY = new GeometryFactory();
    static final String DENSE = "dense", RETAIL = "retail", PREWAR = "prewar", POSTWAR = "postwar";

    record District(String zone, Geometry area) {}
    record Bridge(String id, LineString axis, LineString span, Polygon first, Polygon second) {}
    record Shore(double angle, double distance, Coordinate nearest) {}

    final double radius;
    final Geometry water;
    final Geometry park;
    final Geometry safe;
    final PreparedGeometry prepared;
    final List<Polygon> parcels;
    final Map<String, District> districts = new LinkedHashMap<>();
    final List<Bridge> bridges = new ArrayList<>();
    final int bridgeBudget;
    final LengthIndexedLine river;
    private final LineSegment[] riverSegments;
    private final double unitsPerMetre;
    final double riverWidth;
    private final List<PreparedGeometry> dryParcels;
    private final PreparedGeometry postwar;

    SketchSite(Path path, boolean indexDryParcels) throws IOException {
        this(read(path), indexDryParcels);
    }

    private static JsonObject read(Path path) throws IOException {
        try (var input = Files.newBufferedReader(path)) {
            return JsonParser.parseReader(input).getAsJsonObject();
        }
    }

    static SketchSite withShorelines(Path path, PreviewWaterworks works) throws IOException {
        var root = read(path);
        var json = new com.google.gson.Gson();
        Geometry footprint = polygonal(root.getAsJsonObject("land")).union(polygonal(root.getAsJsonObject("water")));
        root.add("water", json.toJsonTree(SeededSite.area(works.water())));
        root.add("land", json.toJsonTree(SeededSite.area(diff(footprint, works.water()))));
        root.add("buffer", json.toJsonTree(SeededSite.area(works.water().buffer(root.get("shore_buffer").getAsDouble()))));
        if (works.park() != null) {
            root.add("parks", json.toJsonTree(List.of(SeededSite.area(works.park()))));
        }
        for (JsonElement entry : root.getAsJsonArray("bridge_sites")) {
            var bridge = entry.getAsJsonObject();
            var axis = line(coords(bridge.getAsJsonArray("coordinates")));
            var spans = lines(intersection(axis, works.water()));
            if (spans.size() != 1) {
                throw new IllegalArgumentException(bridge.get("id").getAsString() + " no longer crosses one span");
            }
            bridge.add("span", json.toJsonTree(SeededSite.coordinates(spans.getFirst())));
        }
        return new SketchSite(root, true);
    }

    SketchSite(JsonObject root, boolean indexDryParcels) {
        if (root.get("version").getAsInt() != 1) {
            throw new IllegalArgumentException("Unsupported site format");
        }
        radius = root.get("radius").getAsDouble();
        unitsPerMetre = 1 / root.get("metres_per_unit").getAsDouble();
        riverWidth = root.get("river_width").getAsDouble();
        water = polygonal(root.getAsJsonObject("water"));
        Geometry land = polygonal(root.getAsJsonObject("land"));
        List<Geometry> parks = new ArrayList<>();
        for (JsonElement p : root.getAsJsonArray("parks")) {
            parks.add(polygonal(p.getAsJsonObject()));
        }
        park = UnaryUnionOp.union(parks, GEOMETRY);
        Geometry shoreBuffer = polygonal(root.getAsJsonObject("buffer")).buffer(m(1), indexDryParcels ? 3 : 8);
        // The extra metre absorbs snapping and rounding at the edge of the measured buffer.
        Geometry dry = diff(diff(land, shoreBuffer), park.buffer(m(0.1)));
        parcels = polygons(dry).stream().sorted(Comparator.comparingDouble(Polygon::getArea).reversed()).toList();
        for (JsonElement entry : root.getAsJsonArray("districts")) {
            JsonObject row = entry.getAsJsonObject();
            String zone = row.get("band").getAsString();
            districts.put(zone, new District(zone, polygonal(row.getAsJsonObject("area"))));
        }
        bridgeBudget = root.get("bridge_budget").getAsInt();
        for (JsonElement entry : root.getAsJsonArray("bridge_sites")) {
            JsonObject row = entry.getAsJsonObject();
            String id = row.get("id").getAsString();
            LineString axis = line(coords(row.getAsJsonArray("coordinates")));
            LineString span = line(coords(row.getAsJsonArray("span")));
            double tolerance = m(0.01);
            Geometry approaches = diff(axis, span.buffer(tolerance));
            Geometry nearWater = water;
            if (indexDryParcels) {
                var neighbourhood = new org.locationtech.jts.geom.Envelope(axis.getEnvelopeInternal());
                neighbourhood.expandBy(m(2));
                // Envelope clipping can return isolated contact points and lines
                // alongside polygons. Only area contributes to a water crossing.
                nearWater = GEOMETRY.createMultiPolygon(polygons(
                        intersection(water, GEOMETRY.toGeometry(neighbourhood))).toArray(Polygon[]::new));
            }
            if (!row.get("road_class").getAsString().equals("arterial") || park.intersects(axis)
                    || intersection(approaches, nearWater).getLength() > tolerance
                    || !axis.buffer(tolerance).covers(span)
                    || diff(span, nearWater.buffer(tolerance)).getLength() > tolerance) {
                throw new IllegalArgumentException(id + " must cross only its designated water span and avoid the park");
            }
            Polygon first = parcelAt(axis.getCoordinateN(0));
            Polygon second = parcelAt(axis.getCoordinateN(axis.getNumPoints() - 1));
            if (first == null || second == null) {
                throw new IllegalArgumentException(id + " must connect two buildable approaches outside the shore buffer");
            }
            bridges.add(new Bridge(id, axis, span, first, second));
        }
        // Follow the fixed axes in either direction from the largest dry parcel.
        List<Polygon> serviceable = new ArrayList<>();
        serviceable.add(parcels.getFirst());
        int size;
        do {
            size = serviceable.size();
            for (Bridge bridge : bridges) {
                boolean firstReachable = serviceable.contains(bridge.first());
                boolean secondReachable = serviceable.contains(bridge.second());
                if (firstReachable != secondReachable) {
                    serviceable.add(firstReachable ? bridge.second() : bridge.first());
                }
            }
        } while (serviceable.size() != size);
        for (Bridge bridge : bridges) {
            if (!serviceable.contains(bridge.first()) || !serviceable.contains(bridge.second())) {
                throw new IllegalArgumentException(bridge.id() + " has an approach unreachable from the main land parcel");
            }
        }
        safe = GEOMETRY.createMultiPolygon(serviceable.toArray(Polygon[]::new));
        prepared = PreparedGeometryFactory.prepare(safe);
        dryParcels = indexDryParcels ? serviceable.stream().map(PreparedGeometryFactory::prepare).toList() : null;
        postwar = PreparedGeometryFactory.prepare(districts.get(POSTWAR).area());
        LineString riverLine = line(coords(root.getAsJsonObject("river_centreline").getAsJsonArray("coordinates")));
        river = new LengthIndexedLine(riverLine);
        Coordinate[] pathPoints = riverLine.getCoordinates();
        riverSegments = new LineSegment[pathPoints.length - 1];
        for (int i = 0; i < riverSegments.length; i++) {
            riverSegments[i] = new LineSegment(pathPoints[i], pathPoints[i+1]);
        }
    }

    double m(double metres) {
        return metres * unitsPerMetre;
    }

    Polygon parcelAt(Coordinate p) {
        var point = GEOMETRY.createPoint(p);
        for (Polygon parcel : parcels) {
            if (parcel.covers(point)) {
                return parcel;
            }
        }
        return null;
    }

    Shore shore(Coordinate p) {
        LineSegment nearest = riverSegments[0];
        double distance = nearest.distance(p);
        for (LineSegment segment : riverSegments) {
            double other = segment.distance(p);
            if (other < distance) {
                distance = other;
                nearest = segment;
            }
        }
        return new Shore(nearest.angle(), distance, nearest.closestPoint(p));
    }

    Coordinate centre(String zone) {
        Geometry area = district(zone);
        return area.getInteriorPoint().getCoordinate();
    }

    Geometry district(String zone) {
        return intersection(safe, districts.get(zone).area());
    }

    boolean postwar(Coordinate p) {
        return postwar.covers(GEOMETRY.createPoint(p));
    }

    boolean outlet(Coordinate p) {
        return Math.hypot(p.x, p.y) >= radius - m(8);
    }

    boolean dry(Coordinate p) {
        return covers(GEOMETRY.createPoint(p));
    }

    boolean dry(Coordinate a, Coordinate b) {
        return !a.equals2D(b) && covers(line(a, b));
    }

    PreparedGeometry dryParcel(Coordinate position) {
        var point = GEOMETRY.createPoint(position);
        for (PreparedGeometry parcel : dryParcels) {
            if (parcel.covers(point)) {
                return parcel;
            }
        }
        return null;
    }

    private boolean covers(Geometry path) {
        if (dryParcels == null) {
            return prepared.covers(path);
        }
        for (PreparedGeometry parcel : dryParcels) {
            if (parcel.covers(path)) {
                return true;
            }
        }
        return false;
    }

    List<LineString> clip(LineString path, Geometry zone, PreparedGeometry preparedZone) {
        if (preparedZone.covers(path)) {
            return List.of(path);
        }
        if (!preparedZone.intersects(path)) {
            return List.of();
        }
        return lines(intersection(path, zone));
    }

    List<LineString> waterfront() {
        List<LineString> result = new ArrayList<>();
        for (int side : new int[]{-1, 1}) {
            List<Coordinate> points = new ArrayList<>();
            for (double d = 0; d <= river.getEndIndex(); d += m(30)) {
                Coordinate before = river.extractPoint(Math.max(0, d - m(35)));
                Coordinate after = river.extractPoint(Math.min(river.getEndIndex(), d + m(35)));
                double angle = Math.atan2(after.y - before.y, after.x - before.x);
                points.add(move(river.extractPoint(d), angle + side * Math.PI / 2, riverWidth/2 + m(35)));
            }
            LineString offset = line(points.toArray(Coordinate[]::new));
            result.addAll(clip((LineString) DouglasPeuckerSimplifier.simplify(offset, m(3)), safe, prepared));
        }
        return result;
    }

    static Geometry intersection(Geometry a, Geometry b) {
        return OverlayNGRobust.overlay(homogeneous(a), homogeneous(b), OverlayNG.INTERSECTION);
    }

    static Geometry diff(Geometry a, Geometry b) {
        Geometry ha = homogeneous(a);
        Geometry hb = homogeneous(b);
        if (ha.isEmpty() || hb.isEmpty()) {
            return ha;
        }
        return OverlayNGRobust.overlay(ha, hb, OverlayNG.DIFFERENCE);
    }

    private static Geometry homogeneous(Geometry g) {
        if (g.isEmpty() || !(g instanceof org.locationtech.jts.geom.GeometryCollection)
                || g instanceof org.locationtech.jts.geom.MultiPolygon
                || g instanceof org.locationtech.jts.geom.MultiLineString
                || g instanceof org.locationtech.jts.geom.MultiPoint) {
            return g;
        }
        List<Polygon> polys = polygons(g);
        if (!polys.isEmpty()) {
            return GEOMETRY.createMultiPolygon(polys.toArray(Polygon[]::new));
        }
        List<LineString> lines = lines(g);
        if (!lines.isEmpty()) {
            return GEOMETRY.createMultiLineString(lines.toArray(LineString[]::new));
        }
        return GEOMETRY.createPolygon();
    }

    static List<LineString> lines(Geometry g) {
        return parts(g, LineString.class);
    }

    static List<Polygon> polygons(Geometry g) {
        return parts(g, Polygon.class);
    }

    private static <T extends Geometry> List<T> parts(Geometry source, Class<T> type) {
        List<T> result = new ArrayList<>();
        if (type.isInstance(source) && !source.isEmpty()) {
            result.add(type.cast(source));
        } else if (source instanceof org.locationtech.jts.geom.GeometryCollection) {
            for (int i = 0; i < source.getNumGeometries(); i++) {
                result.addAll(parts(source.getGeometryN(i), type));
            }
        }
        return result;
    }

    static LineString line(Coordinate... coordinates) {
        return GEOMETRY.createLineString(coordinates);
    }

    static Coordinate move(Coordinate p, double angle, double distance) {
        return new Coordinate(p.x + Math.cos(angle) * distance, p.y + Math.sin(angle) * distance);
    }

    private static Coordinate[] coords(JsonArray values) {
        Coordinate[] coordinates = new Coordinate[values.size()];
        for (int i = 0; i < values.size(); i++) {
            JsonArray p = values.get(i).getAsJsonArray();
            coordinates[i] = new Coordinate(p.get(0).getAsDouble(), p.get(1).getAsDouble());
        }
        return coordinates;
    }

    static Geometry polygonal(JsonObject obj) {
        return switch (obj.get("type").getAsString()) {
            case "Polygon" -> polygon(obj.getAsJsonArray("coordinates"));
            case "MultiPolygon" -> {
                var coords = obj.getAsJsonArray("coordinates");
                Polygon[] polygons = new Polygon[coords.size()];
                for (int i = 0; i < coords.size(); i++) {
                    polygons[i] = polygon(coords.get(i).getAsJsonArray());
                }
                yield GEOMETRY.createMultiPolygon(polygons);
            }
            case "GeometryCollection" -> {
                List<Polygon> polygons = new ArrayList<>();
                for (JsonElement element : obj.getAsJsonArray("geometries")) {
                    polygons.addAll(polygons(polygonal(element.getAsJsonObject())));
                }
                yield GEOMETRY.createMultiPolygon(polygons.toArray(Polygon[]::new));
            }
            default -> GEOMETRY.createMultiPolygon();
        };
    }

    private static Polygon polygon(JsonArray rings) {
        var holes = new org.locationtech.jts.geom.LinearRing[rings.size() - 1];
        for (int i = 0; i < holes.length; i++) {
            holes[i] = GEOMETRY.createLinearRing(coords(rings.get(i+1).getAsJsonArray()));
        }
        return GEOMETRY.createPolygon(GEOMETRY.createLinearRing(coords(rings.get(0).getAsJsonArray())), holes);
    }
}
