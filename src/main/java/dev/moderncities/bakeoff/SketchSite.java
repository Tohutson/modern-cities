package dev.moderncities.bakeoff;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryCollection;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.geom.MultiPoint;
import org.locationtech.jts.geom.MultiPolygon;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SketchSite {
    static final GeometryFactory GEOMETRY = new GeometryFactory();
    static final String DENSE = "dense", RETAIL = "retail", PREWAR = "prewar", POSTWAR = "postwar";

    record District(String zone, Geometry area) {}
    record Bridge(String id, LineString axis, LineString span, Polygon first, Polygon second) {}
    record BridgeSpec(String id, LineString axis, LineString span) {}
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
        root.add("water", json.toJsonTree(geoArea(works.water())));
        root.add("land", json.toJsonTree(geoArea(diff(footprint, works.water()))));
        root.add("buffer", json.toJsonTree(geoArea(works.water().buffer(root.get("shore_buffer").getAsDouble()))));
        if (works.park() != null) root.add("parks", json.toJsonTree(List.of(geoArea(works.park()))));
        for (JsonElement entry : root.getAsJsonArray("bridge_sites")) {
            var bridge = entry.getAsJsonObject();
            var spans = lines(intersection(line(coords(bridge.getAsJsonArray("coordinates"))), works.water()));
            if (spans.size() != 1) throw new IllegalArgumentException(bridge.get("id").getAsString() + " no longer crosses one span");
            bridge.add("span", json.toJsonTree(geoCoords(spans.getFirst())));
        }
        return new SketchSite(root, true);
    }

    SketchSite(JsonObject root, boolean indexDryParcels) {
        if (root.get("version").getAsInt() != 1) throw new IllegalArgumentException("Unsupported site format");
        this.radius = root.get("radius").getAsDouble();
        this.unitsPerMetre = 1 / root.get("metres_per_unit").getAsDouble();
        this.riverWidth = root.get("river_width").getAsDouble();
        this.water = polygonal(root.getAsJsonObject("water"));
        Geometry land = polygonal(root.getAsJsonObject("land"));
        List<Geometry> parks = new ArrayList<>();
        for (JsonElement p : root.getAsJsonArray("parks")) parks.add(polygonal(p.getAsJsonObject()));
        this.park = UnaryUnionOp.union(parks, GEOMETRY);
        Geometry shoreBuffer = polygonal(root.getAsJsonObject("buffer")).buffer(m(1), indexDryParcels ? 3 : 8);
        Geometry dry = diff(diff(land, shoreBuffer), park.buffer(m(0.1)));
        this.parcels = polygons(dry).stream().sorted(Comparator.comparingDouble(Polygon::getArea).reversed()).toList();
        for (JsonElement entry : root.getAsJsonArray("districts")) {
            JsonObject row = entry.getAsJsonObject();
            String zone = row.get("band").getAsString();
            districts.put(zone, new District(zone, polygonal(row.getAsJsonObject("area"))));
        }
        this.bridgeBudget = root.get("bridge_budget").getAsInt();
        var specs = new ArrayList<BridgeSpec>();
        for (JsonElement entry : root.getAsJsonArray("bridge_sites")) {
            JsonObject row = entry.getAsJsonObject();
            if (!row.get("road_class").getAsString().equals("arterial")) {
                throw new IllegalArgumentException(row.get("id").getAsString() + " must be arterial");
            }
            specs.add(new BridgeSpec(row.get("id").getAsString(),
                    line(coords(row.getAsJsonArray("coordinates"))), line(coords(row.getAsJsonArray("span")))));
        }
        this.safe = buildBridgesAndSafe(specs, indexDryParcels);
        this.prepared = PreparedGeometryFactory.prepare(safe);
        this.dryParcels = indexDryParcels ? polygons(safe).stream().map(PreparedGeometryFactory::prepare).toList() : null;
        this.postwar = PreparedGeometryFactory.prepare(districts.get(POSTWAR).area());
        LineString riverLine = line(coords(root.getAsJsonObject("river_centreline").getAsJsonArray("coordinates")));
        this.river = new LengthIndexedLine(riverLine);
        this.riverSegments = toSegments(riverLine);
    }

    SketchSite(double radius, double riverWidth, Geometry water, Geometry park, List<Polygon> parcels,
               Map<String, Geometry> districtAreas, List<BridgeSpec> specs, int bridgeBudget, LineString riverLine) {
        this.radius = radius;
        this.unitsPerMetre = 1;
        this.riverWidth = riverWidth;
        this.water = water;
        this.park = park;
        this.parcels = parcels;
        districtAreas.forEach((zone, area) -> districts.put(zone, new District(zone, area)));
        this.bridgeBudget = bridgeBudget;
        this.safe = buildBridgesAndSafe(specs, true);
        this.prepared = PreparedGeometryFactory.prepare(safe);
        this.dryParcels = polygons(safe).stream().map(PreparedGeometryFactory::prepare).toList();
        this.postwar = PreparedGeometryFactory.prepare(districts.get(POSTWAR).area());
        this.river = new LengthIndexedLine(riverLine);
        this.riverSegments = toSegments(riverLine);
    }

    private static LineSegment[] toSegments(LineString riverLine) {
        Coordinate[] pts = riverLine.getCoordinates();
        var segs = new LineSegment[pts.length - 1];
        for (int i = 0; i < segs.length; i++) segs[i] = new LineSegment(pts[i], pts[i + 1]);
        return segs;
    }

    private Geometry buildBridgesAndSafe(List<BridgeSpec> specs, boolean indexDryParcels) {
        double tolerance = m(0.01);
        for (BridgeSpec spec : specs) {
            Geometry nearWater = water;
            if (indexDryParcels) {
                var env = new Envelope(spec.axis().getEnvelopeInternal());
                env.expandBy(m(2));
                nearWater = multiPolygon(intersection(water, GEOMETRY.toGeometry(env)));
            }
            Geometry approaches = diff(spec.axis(), spec.span().buffer(tolerance));
            if (park.intersects(spec.axis()) || intersection(approaches, nearWater).getLength() > tolerance
                    || !spec.axis().buffer(tolerance).covers(spec.span())
                    || diff(spec.span(), nearWater.buffer(tolerance)).getLength() > tolerance) {
                throw new IllegalArgumentException(spec.id() + " must cross only its designated water span and avoid the park");
            }
            Polygon first = parcelAt(spec.axis().getCoordinateN(0));
            Polygon second = parcelAt(spec.axis().getCoordinateN(spec.axis().getNumPoints() - 1));
            if (first == null || second == null) {
                throw new IllegalArgumentException(spec.id() + " must connect two buildable approaches outside the shore buffer");
            }
            bridges.add(new Bridge(spec.id(), spec.axis(), spec.span(), first, second));
        }
        List<Polygon> serviceable = new ArrayList<>();
        serviceable.add(parcels.getFirst());
        int size;
        do {
            size = serviceable.size();
            for (Bridge bridge : bridges) {
                boolean a = serviceable.contains(bridge.first()), b = serviceable.contains(bridge.second());
                if (a != b) serviceable.add(a ? bridge.second() : bridge.first());
            }
        } while (serviceable.size() != size);
        for (Bridge bridge : bridges) {
            if (!serviceable.contains(bridge.first()) || !serviceable.contains(bridge.second())) {
                throw new IllegalArgumentException(bridge.id() + " has an approach unreachable from the main land parcel");
            }
        }
        return GEOMETRY.createMultiPolygon(serviceable.toArray(Polygon[]::new));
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
        if (g.isEmpty() || !(g instanceof GeometryCollection) || g instanceof MultiPolygon
                || g instanceof MultiLineString || g instanceof MultiPoint) return g;
        List<Polygon> polys = polygons(g);
        if (!polys.isEmpty()) return GEOMETRY.createMultiPolygon(polys.toArray(Polygon[]::new));
        List<LineString> lines = lines(g);
        return lines.isEmpty() ? GEOMETRY.createPolygon() : GEOMETRY.createMultiLineString(lines.toArray(LineString[]::new));
    }

    static Geometry multiPolygon(Geometry g) {
        return GEOMETRY.createMultiPolygon(polygons(g).toArray(Polygon[]::new));
    }

    static Polygon box(double x, double z, double right, double bottom) {
        return (Polygon) GEOMETRY.toGeometry(new Envelope(x, right, z, bottom));
    }

    static List<LineString> lines(Geometry g) { return parts(g, LineString.class); }
    static List<Polygon> polygons(Geometry g) { return parts(g, Polygon.class); }

    private static <T extends Geometry> List<T> parts(Geometry source, Class<T> type) {
        List<T> result = new ArrayList<>();
        if (type.isInstance(source) && !source.isEmpty()) result.add(type.cast(source));
        else if (source instanceof GeometryCollection) {
            for (int i = 0; i < source.getNumGeometries(); i++) result.addAll(parts(source.getGeometryN(i), type));
        }
        return result;
    }

    static LineString line(Coordinate... coordinates) { return GEOMETRY.createLineString(coordinates); }

    static Coordinate move(Coordinate p, double angle, double distance) {
        return new Coordinate(p.x + Math.cos(angle) * distance, p.y + Math.sin(angle) * distance);
    }

    static Coordinate toward(Coordinate from, Coordinate to, double distance) {
        return move(from, Math.atan2(to.y - from.y, to.x - from.x), distance);
    }

    static Map<String, Object> geoArea(Geometry shape) {
        return Map.of("type", "MultiPolygon", "coordinates", polygons(shape).stream().map(polygon -> {
            var rings = new ArrayList<double[][]>();
            rings.add(geoCoords(polygon.getExteriorRing()));
            for (int i = 0; i < polygon.getNumInteriorRing(); i++) rings.add(geoCoords(polygon.getInteriorRingN(i)));
            return rings;
        }).toList());
    }

    static double[][] geoCoords(LineString line) {
        return Arrays.stream(line.getCoordinates()).map(p -> new double[]{p.x, p.y}).toArray(double[][]::new);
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
                for (int i = 0; i < coords.size(); i++) polygons[i] = polygon(coords.get(i).getAsJsonArray());
                yield GEOMETRY.createMultiPolygon(polygons);
            }
            case "GeometryCollection" -> {
                List<Polygon> polygons = new ArrayList<>();
                for (JsonElement e : obj.getAsJsonArray("geometries")) polygons.addAll(polygons(polygonal(e.getAsJsonObject())));
                yield GEOMETRY.createMultiPolygon(polygons.toArray(Polygon[]::new));
            }
            default -> GEOMETRY.createMultiPolygon();
        };
    }

    private static Polygon polygon(JsonArray rings) {
        var holes = new LinearRing[rings.size() - 1];
        for (int i = 0; i < holes.length; i++) holes[i] = GEOMETRY.createLinearRing(coords(rings.get(i + 1).getAsJsonArray()));
        return GEOMETRY.createPolygon(GEOMETRY.createLinearRing(coords(rings.get(0).getAsJsonArray())), holes);
    }
}
