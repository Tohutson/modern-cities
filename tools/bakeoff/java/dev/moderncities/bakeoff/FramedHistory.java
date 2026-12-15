package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.locationtech.jts.algorithm.RobustLineIntersector;
import org.locationtech.jts.algorithm.construct.MaximumInscribedCircle;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.operation.overlayng.UnaryUnionNG;
import org.locationtech.jts.operation.distance.IndexedFacetDistance;
import org.locationtech.jts.operation.distance.DistanceOp;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.locationtech.jts.operation.union.UnaryUnionOp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.ARTERIAL;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.COLLECTOR;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.LOCAL;
import static dev.moderncities.bakeoff.SketchSite.*;

/** Preview of a connected main-road frame with independently grown era cells. */
final class FramedHistory {
    private static final Gson JSON = new Gson();
    private static final double CROSSING_SEPARATION = 500;
    private static final double MIN_MAIN = 60;
    private static final Geometry EMPTY = GEOMETRY.createPolygon();

    record Timing(double inputs, double frame, double crossings, double districts, double growth) {}
    record Result(SketchMain.Graph graph, JsonObject site, List<Road> frame, Coordinate hub,
                  int loopCount, int substantialUnreached, Timing timing) {}
    private record Crossing(LineString axis, LineString span, Polygon a, Polygon b) {}
    private record Connection(LineString line) {}
    private record Cell(Polygon shape, String era, double angle) {}
    private record DryParcel(Polygon shape, IndexedPointInAreaLocator locator) {}

    private final Geometry land;
    private final STRtree banks = new STRtree();
    private final STRtree dryParcels = new STRtree();
    private final IndexedPointInAreaLocator wetMask;
    private final double substantial;
    private final Geometry water;
    private final Geometry buffer;
    private final Geometry weir;
    private final double radius;
    private final double core;
    private final double prewar;
    private final double framePitch;
    private final Map<LineString, Map<LineString, Coordinate[]>> meetings = new IdentityHashMap<>();
    private final List<Polygon> parcels;
    private final Map<Polygon, List<Road>> frames = new LinkedHashMap<>();
    private final List<Crossing> crossings = new ArrayList<>();
    private final Coordinate hub;
    private final double bearing;
    private final SketchSite input;
    private final LandLinks routes;
    private final List<Road> frame = new ArrayList<>();
    private final List<Road> growth = new ArrayList<>();
    private int loopCount;

    private FramedHistory(JsonObject root) {
        land = polygonal(root.getAsJsonObject("land"));
        water = polygonal(root.getAsJsonObject("water"));
        wetMask = new IndexedPointInAreaLocator(water);
        substantial = land.getArea() * .02;
        for (LineString bank : lines(water.getBoundary())) {
            var points = bank.getCoordinates();
            for (int i = 1; i < points.length; i++) {
                var segment = new LineSegment(points[i - 1], points[i]);
                banks.insert(new Envelope(segment.p0, segment.p1), segment);
            }
        }
        banks.build();
        buffer = polygonal(root.getAsJsonObject("buffer"));
        weir = root.has("weir") ? polygonal(root.getAsJsonObject("weir")) : EMPTY;
        radius = root.get("radius").getAsDouble();
        core = Math.max(265, radius * .40);
        framePitch = Math.min(480, Math.max(252, radius * .24));
        prewar = radius * (radius <= 750 ? 1 : radius < 1300 ? .84 : .69);
        parcels = polygons(diff(land, buffer.buffer(1.75, 3))).stream()
                .sorted(Comparator.comparingDouble(Polygon::getArea).reversed()).toList();

        for (Polygon parcel : parcels) {
            dryParcels.insert(parcel.getEnvelopeInternal(), new DryParcel(parcel, new IndexedPointInAreaLocator(parcel)));
        }
        dryParcels.build();

        var seed = root.deepCopy();
        noParksOrBridges(seed);
        input = new SketchSite(seed, true);
        var origin = new Coordinate();
        Polygon largest = parcels.getFirst();
        double hubClearance = Math.max(90, radius * .13);
        hub = parcel(origin) == largest && largest.getBoundary().distance(GEOMETRY.createPoint(origin)) > hubClearance
                ? origin : centre(largest, origin, hubClearance);
        bearing = input.shore(hub).angle() + Math.PI / 6;
        routes = new LandLinks(input, 44, true);
    }

    private static void noParksOrBridges(JsonObject root) {
        root.add("parks", JSON.toJsonTree(List.of()));
        root.add("bridge_sites", JSON.toJsonTree(List.of()));
        root.addProperty("bridge_budget", 0);
    }

    static Result plan(JsonObject root) {
        long start = System.nanoTime();
        var planner = new FramedHistory(root);
        return planner.build(root, start);
    }

    private Coordinate centre(Polygon parcel, Coordinate near) {
        return centre(parcel, near, 90);
    }

    private Coordinate centre(Polygon parcel, Coordinate near, double clearance) {
        var boundary = new IndexedFacetDistance(parcel.getBoundary());
        Coordinate best = null;
        double score = Double.POSITIVE_INFINITY;
        for (double x = -radius; x < radius; x += 45) {
            for (double y = -radius; y < radius; y += 45) {
                var p = new Coordinate(x, y);
                double distance = near.distance(p);
                if (distance >= score) continue;
                if (parcel(p) == parcel && boundary.distance(GEOMETRY.createPoint(p)) > clearance) {
                    best = p;
                    score = distance;
                }
            }
        }
        return best != null ? best : MaximumInscribedCircle.getCenter(parcel, 3).getCoordinate();
    }

    private Result build(JsonObject root, long start) {
        long beginFrame = System.nanoTime();
        frames.put(parcels.getFirst(), buildFrame(parcels.getFirst(), hub));
        long beginCrossings = System.nanoTime();
        placeCrossings(root);
        long beginDistricts = System.nanoTime();
        for (List<Road> roads : frames.values()) frame.addAll(roads);
        for (Crossing crossing : crossings) frame.add(new Road(crossing.axis(), ARTERIAL, true));

        var cells = new ArrayList<Cell>();
        for (var entry : frames.entrySet()) cells.addAll(cells(entry.getKey(), entry.getValue()));
        Geometry natural = dissolve(parcels.stream().filter(p -> !frames.containsKey(p)).toList());
        var parks = parks(cells, natural);
        var description = describe(root, cells, parks, natural);
        var site = new SketchSite(description, true);
        long beginGrowth = System.nanoTime();
        var placement = new StreetPlacement(site, frame, true);
        for (Cell cell : cells) {
            if (cell.era().equals(POSTWAR)) fillSuburb(cell, placement);
            else {
                fillGrid(cell, placement);
                if (cell.era().equals(PREWAR)) fillCellEdges(cell, placement, false);
            }
        }

        var all = new ArrayList<>(frame);
        all.addAll(growth);
        List<Road> noded = SketchNetwork.node(all);
        var graph = new SketchMain.Graph(site, noded, "C · Framed grown history", new SketchNetwork.FinishAudit(0, 0));
        int stranded = (int) parcels.stream().filter(p -> !frames.containsKey(p) && p.getArea() >= substantial).count();
        var timing = new Timing(seconds(start, beginFrame), seconds(beginFrame, beginCrossings),
                seconds(beginCrossings, beginDistricts), seconds(beginDistricts, beginGrowth),
                seconds(beginGrowth, System.nanoTime()));
        return new Result(graph, description, List.copyOf(frame), hub, loopCount, stranded, timing);
    }

    private static double seconds(long first, long last) { return (last - first) / 1e9; }

    private List<Road> buildFrame(Polygon parcel, Coordinate anchor) {
        var options = new ArrayList<Road>();
        double cell = framePitch;
        for (int axis = 0; axis < 2; axis++) {
            double angle = bearing + axis * Math.PI / 2;
            for (int side : new int[]{-1, 1}) {
                for (double offset = side < 0 ? 0 : cell; offset < radius * 2; offset += offset >= cell * 2 ? 900 : cell) {
                    var at = move(anchor, angle + Math.PI / 2, offset * side);
                    for (LineString piece : clip(parcel, across(at, angle, radius * 2))) {
                        if (piece.getLength() >= 145) options.add(new Road(piece, ARTERIAL, false));
                    }
                }
            }
        }
        addRadials(parcel, anchor, options);
        options.sort(Comparator.comparingDouble(r -> r.path().distance(GEOMETRY.createPoint(anchor))));
        var keep = new ArrayList<Road>();
        boolean changed;
        do {
            changed = false;
            var it = options.iterator();
            while (it.hasNext()) {
                Road road = it.next();
                boolean touches = keep.isEmpty() || keep.stream().anyMatch(r -> r.path().isWithinDistance(road.path(), .001));
                if (touches && fitsFrame(road.path(), keep)) {
                    keep.add(road);
                    it.remove();
                    changed = true;
                }
            }
            if (!changed && !options.isEmpty() && !keep.isEmpty()) changed = linkFrame(parcel, options, keep);
        } while (changed);
        for (LineString shore : input.waterfront()) {
            for (LineString piece : clip(parcel, shore)) {
                LineString tied = betweenMeetings(piece, keep);
                if (tied != null && fitsFrame(tied, keep)) keep.add(new Road(tied, COLLECTOR, false));
            }
        }
        return keep;
    }

    private boolean linkFrame(Polygon parcel, List<Road> options, List<Road> keep) {
        var dry = PreparedGeometryFactory.prepare(parcel);
        for (var it = options.iterator(); it.hasNext();) {
            Road option = it.next();
            if (option.path().getLength() < framePitch * 1.15 || !fitsFrame(option.path(), keep)) continue;
            var connection = keep.stream().map(road -> DistanceOp.nearestPoints(option.path(), road.path()))
                    .min(Comparator.comparingDouble(points -> points[0].distance(points[1]))).orElseThrow();
            double gap = connection[0].distance(connection[1]);
            if (gap < MIN_MAIN || gap > framePitch * .9) continue;
            var link = line(connection[0], connection[1]);
            if (!dry.covers(link) || !fitsFrame(link, keep)) continue;
            keep.add(new Road(link, ARTERIAL, false));
            keep.add(option);
            it.remove();
            return true;
        }
        return false;
    }

    private void addRadials(Polygon parcel, Coordinate anchor, List<Road> options) {
        if (!anchor.equals2D(hub)) return;
        for (double turn : new double[]{.62, 2.18, 3.76, 5.32}) {
            double angle = bearing + turn;
            var end = move(hub, angle, radius * 1.4);
            for (LineString ray : clip(parcel, line(hub, end))) {
                if (ray.getLength() >= 260 && ray.getCoordinateN(0).distance(hub) < .01) {
                    options.add(new Road(ray, ARTERIAL, false));
                }
            }
        }
    }

    private static List<LineString> clip(Polygon area, LineString path) {
        if (!area.getEnvelopeInternal().intersects(path.getEnvelopeInternal())) return List.of();
        return lines(intersection(area, path));
    }

    private static LineString across(Coordinate at, double angle, double reach) {
        return line(move(at, angle, -reach), move(at, angle, reach));
    }

    private static Coordinate pointAlong(LineString road, double fraction) {
        return new LengthIndexedLine(road).extractPoint(road.getLength() * fraction);
    }

    private static LineString betweenMeetings(LineString path, List<Road> network) {
        var index = new LengthIndexedLine(path);
        double min = path.getLength(), max = 0;
        for (Road road : network) {
            for (Coordinate contact : contacts(path, road.path())) {
                double station = index.project(contact);
                min = Math.min(min, station);
                max = Math.max(max, station);
            }
        }
        return max - min >= 110 ? (LineString) index.extractLine(min, max) : null;
    }

    private static Coordinate[] contacts(LineString a, LineString b) {
        var at = StreetPlacement.projectedMeetings(a, b);
        return at == null ? intersection(a, b).getCoordinates() : at;
    }

    private boolean fitsFrame(LineString path, List<Road> existing) {
        var pathIndex = new LengthIndexedLine(path);
        var stations = new ArrayList<Double>();
        for (Road road : existing) {
            var contacts = contacts(path, road.path());
            if (contacts.length == 0) continue;
            if (contacts.length > 1) return false;
            var along = new LengthIndexedLine(road.path());
            for (Coordinate at : contacts) {
                double s = along.project(at);
                for (Road other : existing) {
                    if (other == road) continue;
                    var withRoad = meetings.computeIfAbsent(road.path(), unused -> new IdentityHashMap<>());
                    for (Coordinate p : withRoad.computeIfAbsent(other.path(), shape -> contacts(road.path(), shape))) {
                        double gap = Math.abs(along.project(p) - s);
                        if (gap > .01 && gap < MIN_MAIN + .02) return false;
                    }
                }
                double index = pathIndex.project(at);
                if (stations.stream().anyMatch(other -> Math.abs(other - index) > .01
                        && Math.abs(other - index) < MIN_MAIN + .02)) return false;
                stations.add(index);
            }
        }
        return true;
    }

    private void placeCrossings(JsonObject root) {
        var candidates = new ArrayList<Crossing>();
        if (root.has("bridge_sites")) {
            for (var value : root.getAsJsonArray("bridge_sites")) {
                var row = value.getAsJsonObject();
                var coordinates = row.getAsJsonArray("coordinates");
                consider(candidates, line(readPoint(coordinates.get(0)), readPoint(coordinates.get(coordinates.size() - 1))));
            }
        }
        // Walk the full water boundary, including inherited channels. Normals are
        // measured on the bank and checked again at the opposite bank.
        for (LineString bank : lines(water.getBoundary())) {
            var at = new LengthIndexedLine(bank);
            for (double station = 10; station < bank.getLength() - 10; station += 20) {
                Coordinate p = at.extractPoint(station);
                Coordinate before = at.extractPoint(station - 6), after = at.extractPoint(station + 6);
                double normal = Math.atan2(after.y - before.y, after.x - before.x) + Math.PI / 2;
                for (int side : new int[]{-1, 1}) {
                    double angle = normal + (side < 0 ? Math.PI : 0);
                    Coordinate start = move(p, angle, -54);
                    if (parcel(start) == null) continue;
                    var ray = line(start, move(p, angle, 190));
                    var wet = waterSpans(ray);
                    if (wet.isEmpty()) continue;
                    var span = wet.getFirst();
                    if (span.getLength() < 8 || span.getLength() > 125 || span.getCoordinateN(0).distance(p) > 3) continue;
                    consider(candidates, line(start, move(span.getEndPoint().getCoordinate(), angle, 54)));
                }
            }
        }
        var byQuality = Comparator.<Crossing>comparingDouble(c -> c.span().getLength())
                .thenComparingDouble(c -> c.axis().distance(GEOMETRY.createPoint(hub)));
        candidates.sort(byQuality);
        boolean progress;
        do {
            progress = false;
            for (Polygon parcel : parcels) {
                if (frames.containsKey(parcel) || parcel.getArea() < substantial) continue;
                List<Road> other = null;
                int attempts = 0;
                for (Crossing option : candidates) {
                    boolean forward = option.b() == parcel && frames.containsKey(option.a());
                    boolean reverse = option.a() == parcel && frames.containsKey(option.b());
                    if (!(forward || reverse) || !spaced(option)) continue;
                    if (++attempts > 28) break;
                    var reached = frames.get(forward ? option.a() : option.b());
                    Coordinate dry = forward ? start(option.axis()) : end(option.axis());
                    Coordinate far = forward ? end(option.axis()) : start(option.axis());
                    if (other == null) other = buildFrame(parcel, centre(parcel, far));
                    if (tieBridge(option, reached, other, dry, far, attempts <= 3)) {
                        frames.put(parcel, other);
                        progress = true;
                        break;
                    }
                }
            }
        } while (progress);
        // One cross-river link can serve a large bend within the same district.
        if (crossings.isEmpty()) {
            int attempts = 0;
            for (Crossing option : candidates) {
                if (option.a() != option.b() || option.span().getLength() < input.riverWidth * .65) continue;
                List<Road> roads = frames.get(option.a());
                if (roads != null) {
                    if (++attempts > 14 || tieBridge(option, roads, roads, start(option.axis()), end(option.axis()),
                            attempts <= 2)) break;
                }
            }
        }
    }

    private boolean spaced(Crossing option) {
        Coordinate middle = pointAlong(option.span(), .5);
        return crossings.stream().noneMatch(c -> pointAlong(c.span(), .5).distance(middle) < CROSSING_SEPARATION);
    }

    private boolean tieBridge(Crossing crossing, List<Road> a, List<Road> b, Coordinate first, Coordinate last, boolean detour) {
        var from = connector(first, a, crossing.a() == crossing.b() ? crossing.a() : parcel(first), crossing.axis(), detour);
        if (from == null) return false;
        var to = connector(last, b, crossing.a() == crossing.b() ? crossing.a() : parcel(last), crossing.axis(), detour);
        if (to == null) return false;
        if (a == b && !fitsFrame(to.line(), List.of(new Road(from.line(), ARTERIAL, false)))) return false;
        a.add(new Road(from.line(), ARTERIAL, false));
        b.add(new Road(to.line(), ARTERIAL, false));
        crossings.add(crossing);
        return true;
    }

    private Connection connector(Coordinate at, List<Road> network, Polygon parcel, LineString bridge, boolean detour) {
        if (parcel == null) return null;
        var targets = new ArrayList<Coordinate>();
        for (Road road : network) {
            var index = new LengthIndexedLine(road.path());
            targets.add(index.extractPoint(index.project(at)));
            for (double s = 30; s < road.path().getLength(); s += 60) targets.add(index.extractPoint(s));
        }
        targets.sort(Comparator.comparingDouble(at::distance));
        var dry = PreparedGeometryFactory.prepare(parcel);
        for (Coordinate there : targets) {
            double distance = there.distance(at);
            if (distance < 10 || distance > Math.min(800, radius * .55)) continue;
            var direct = line(at, there);
            if (dry.covers(direct) && intersection(direct, bridge).getLength() < .01
                    && fitsFrame(direct, network)) return new Connection(direct);
        }
        if (!detour || !parcel.covers(GEOMETRY.createPoint(at)) || input.dryParcel(at) == null) return null;
        Road route = routes.connect(routes.entrances(at), routes.entrances(network), radius * .65);
        if (route == null || !dry.covers(route.path()) || !fitsFrame(route.path(), network)
                || intersection(route.path(), bridge).getLength() >= .01) return null;
        return new Connection(route.path());
    }

    private void consider(List<Crossing> candidates, LineString axis) {
        Polygon a = parcel(start(axis)), b = parcel(end(axis));
        if (a == null || b == null || (!weir.isEmpty() && weir.isWithinDistance(axis, 36))) return;
        var wet = waterSpans(axis);
        if (wet.size() != 1) return;
        LineString span = wet.getFirst();
        double width = span.getLength();
        if (width < 8 || width > 125 || start(axis).distance(start(span)) < 44 || end(axis).distance(end(span)) < 44) return;
        double heading = new LineSegment(start(axis), end(axis)).angle();
        if (!squareBank(start(span), heading) || !squareBank(end(span), heading)) return;
        candidates.add(new Crossing(axis, span, a, b));
    }

    private List<LineString> waterSpans(LineString axis) {
        var segment = new LineSegment(start(axis), end(axis));
        var intersector = new RobustLineIntersector();
        var cuts = new ArrayList<Double>();
        cuts.add(0d);
        cuts.add(1d);
        for (Object item : banks.query(axis.getEnvelopeInternal())) {
            var bank = (LineSegment) item;
            intersector.computeIntersection(segment.p0, segment.p1, bank.p0, bank.p1);
            for (int i = 0; i < intersector.getIntersectionNum(); i++) {
                cuts.add(segment.segmentFraction(intersector.getIntersection(i)));
            }
        }
        cuts.sort(Double::compare);
        var spans = new ArrayList<LineString>();
        for (int i = 1; i < cuts.size(); i++) {
            double from = cuts.get(i - 1), to = cuts.get(i);
            if (to - from > 1e-8 && wetMask.locate(segment.pointAlong((from + to) / 2)) == Location.INTERIOR) {
                spans.add(line(segment.pointAlong(from), segment.pointAlong(to)));
            }
        }
        return spans;
    }

    private boolean squareBank(Coordinate p, double heading) {
        var window = new Envelope(p);
        window.expandBy(.003);
        for (Object item : banks.query(window)) {
            var bank = (LineSegment) item;
            if (bank.distance(p) < .003 && bank.getLength() > .1
                    && Math.abs(Math.sin(bank.angle() - heading)) >= Math.sin(Math.toRadians(70))) return true;
        }
        return false;
    }

    private Polygon parcel(Coordinate p) {
        for (Object item : dryParcels.query(new Envelope(p))) {
            var parcel = (DryParcel) item;
            if (parcel.locator().locate(p) != Location.EXTERIOR) return parcel.shape();
        }
        return null;
    }

    private List<Cell> cells(Polygon parcel, List<Road> main) {
        var boundary = new ArrayList<Geometry>();
        boundary.add(parcel.getBoundary());
        for (Road road : main) boundary.add(road.path());
        var polygonizer = new Polygonizer();
        polygonizer.add(UnaryUnionNG.union(boundary, GEOMETRY, new PrecisionModel(1000)));
        var result = new ArrayList<Cell>();
        for (Object geometry : polygonizer.getPolygons()) {
            var shape = (Polygon) geometry;
            var centre = shape.getInteriorPoint();
            if (!parcel.covers(centre)) continue;
            Coordinate p = centre.getCoordinate();
            double distance = hub.distance(p);
            String era = distance <= core ? DENSE : radius <= 750 || distance <= prewar ? PREWAR : POSTWAR;
            double angle = bearing;
            if (era.equals(PREWAR)) {
                Road radial = main.stream().filter(r -> start(r.path()).distance(hub) < .01)
                        .min(Comparator.comparingDouble(r -> r.path().distance(centre))).orElse(null);
                if (radial != null && radial.path().distance(centre) < 260) {
                    angle = new LineSegment(start(radial.path()), end(radial.path())).angle();
                }
            }
            result.add(new Cell(shape, era, angle));
        }
        return result;
    }

    private List<Geometry> parks(List<Cell> cells, Geometry natural) {
        var parks = new ArrayList<Geometry>();
        double area = natural.getArea();
        double target = (land.getArea() + water.getArea()) * .09;
        var shoreline = new IndexedFacetDistance(water.getBoundary());
        var shoreDistances = new IdentityHashMap<Cell, Double>();
        var ordered = cells.stream().sorted(Comparator.<Cell>comparingInt(c -> c.era().equals(DENSE) ? 0 : 1)
                .thenComparingDouble(c -> shoreDistances.computeIfAbsent(c, cell -> shoreline.distance(cell.shape())))
                .thenComparingDouble(c -> -c.shape().getArea())).toList();
        for (Cell cell : ordered) {
            if (area >= target && !parks.isEmpty()) break;
            double cap = cell.era().equals(DENSE) ? 34 : Math.min(185, radius * .14);
            var inside = new MaximumInscribedCircle(cell.shape(), 5);
            Coordinate p = inside.getCenter().getCoordinate();
            double size = Math.min(cap, inside.getRadiusLine().getLength() - 59);
            if (size < 23) continue;
            Geometry park = GEOMETRY.createPoint(p).buffer(size, 2);
            parks.add(park);
            area += park.getArea();
        }
        return parks;
    }

    private JsonObject describe(JsonObject root, List<Cell> cells, List<Geometry> parks, Geometry natural) {
        var out = root.deepCopy();
        var byEra = new LinkedHashMap<String, List<Geometry>>();
        for (String era : List.of(DENSE, PREWAR, POSTWAR)) byEra.put(era, new ArrayList<>());
        for (Cell cell : cells) byEra.get(cell.era()).add(cell.shape());
        Geometry park = dissolve(parks);
        var roads = frame.stream().filter(r -> r.type() == ARTERIAL && !r.bridge()
                && r.path().getLength() >= 240 && r.path().distance(GEOMETRY.createPoint(hub)) < 5)
                .max(Comparator.comparingDouble(r -> r.path().getLength())).map(Road::path).orElse(null);
        Geometry dense = dissolve(byEra.get(DENSE));
        Geometry retail = roads == null ? EMPTY : diff(intersection(land, roads.buffer(32, 2)), dense);
        var rows = new ArrayList<Map<String, Object>>();
        for (var entry : byEra.entrySet()) {
            Geometry area = diff(diff(dissolve(entry.getValue()), park), retail);
            rows.add(district(entry.getKey(), area));
        }
        rows.add(district(RETAIL, diff(retail, park)));
        out.add("districts", JSON.toJsonTree(rows));
        out.add("natural", JSON.toJsonTree(SeededSite.area(natural)));
        out.add("parks", JSON.toJsonTree(parks.stream().map(SeededSite::area).toList()));
        var spans = new ArrayList<Map<String, Object>>();
        for (Crossing crossing : crossings) {
            spans.add(Map.of("id", "frame-" + (spans.size() + 1), "road_class", "arterial",
                    "coordinates", SeededSite.coordinates(crossing.axis()), "span", SeededSite.coordinates(crossing.span())));
        }
        out.addProperty("bridge_budget", spans.size());
        out.add("bridge_sites", JSON.toJsonTree(spans));
        return out;
    }

    private static Geometry dissolve(List<? extends Geometry> shapes) {
        return shapes.isEmpty() ? EMPTY : UnaryUnionOp.union(new ArrayList<>(shapes));
    }

    private static Map<String, Object> district(String era, Geometry area) {
        return Map.of("name", era, "band", era, "area", SeededSite.area(area));
    }

    private void fillGrid(Cell cell, StreetPlacement placement) {
        boolean dense = cell.era().equals(DENSE);
        var p = dense ? hub : cell.shape().getInteriorPoint().getCoordinate();
        Geometry limits = cell.shape().buffer(.006);
        var main = cellRoads(cell);
        for (int axis = 0; axis < 2; axis++) {
            double angle = cell.angle() + axis * Math.PI / 2;
            double pitch = dense ? framePitch / Math.ceil(framePitch / 105) : axis == 0 ? 112 : 172;
            for (int side : new int[]{-1, 1}) {
                for (double offset = dense ? pitch : pitch / 2; offset < radius * 1.6; offset += pitch) {
                    var centre = move(p, angle + Math.PI / 2, offset * side);
                    var ray = across(centre, angle, radius * 2);
                    if (!limits.getEnvelopeInternal().intersects(ray.getEnvelopeInternal())) continue;
                    for (LineString segment : lines(intersection(limits, ray))) {
                        var tied = betweenMeetings(segment, main);
                        if (tied == null) tied = bendToFrame(segment, cell, main);
                        if (tied != null && placement.place(List.of(new Road(tied, LOCAL, false)), growth)) {
                            main.add(growth.getLast());
                        }
                    }
                }
            }
        }
    }

    private LineString bendToFrame(LineString segment, Cell cell, List<Road> network) {
        if (segment.getLength() < 120) return null;
        var index = new LengthIndexedLine(segment);
        double length = segment.getLength();
        Coordinate a = index.extractPoint(40), b = index.extractPoint(length - 40);
        var inside = PreparedGeometryFactory.prepare(cell.shape().buffer(.006));
        Coordinate first = nearestGate(a, b, network, inside);
        if (first == null) return null;
        Coordinate last = nearestGate(b, a, network, inside);
        if (last == null || first.distance(last) < 75) return null;
        var proposal = line(first, a, b, last);
        return inside.covers(proposal) ? proposal : null;
    }

    private Coordinate nearestGate(Coordinate near, Coordinate other, List<Road> network,
            org.locationtech.jts.geom.prep.PreparedGeometry inside) {
        double nearest = 115;
        Coordinate best = null;
        for (Road road : network) {
            var index = new LengthIndexedLine(road.path());
            double station = index.project(near);
            for (double shift : new double[]{0, -28, 28, -62, 62}) {
                Coordinate p = index.extractPoint(station + shift);
                double distance = near.distance(p);
                if (distance < 12 || distance >= nearest || p.distance(other) < 60) continue;
                if (inside.covers(line(near, p))) {
                    best = p;
                    nearest = distance;
                }
            }
        }
        return best;
    }

    private List<Road> cellRoads(Cell cell) {
        var roads = new ArrayList<Road>();
        for (Road road : frame) {
            if (!road.bridge() && cell.shape().getEnvelopeInternal().intersects(road.path().getEnvelopeInternal())) roads.add(road);
        }
        for (Road road : growth) {
            if (cell.shape().getEnvelopeInternal().intersects(road.path().getEnvelopeInternal())) roads.add(road);
        }
        return roads;
    }

    private void fillSuburb(Cell cell, StreetPlacement placement) {
        // Cross streets are tied to the frame first. Whole loops follow with a
        // single entrance and distinct corner radii and offsets.
        fillSubdivision(cell, placement);
        fillCellEdges(cell, placement, true);
        Coordinate p = cell.shape().getInteriorPoint().getCoordinate();
        var boundary = cell.shape().getBoundary();
        var dry = PreparedGeometryFactory.prepare(cell.shape());
        for (int side : new int[]{-1, 1}) {
            for (double offset : new double[]{0, 210, 435, 670}) {
                Coordinate centre = move(p, cell.angle(), side * offset);
                if (!dry.covers(GEOMETRY.createPoint(centre)) || boundary.distance(GEOMETRY.createPoint(centre)) < 105) continue;
                var loop = subdivisionLoop(centre, cell.angle(), side, boundary.distance(GEOMETRY.createPoint(centre)));
                if (!dry.covers(loop)) continue;
                var candidates = cellRoads(cell);
                Coordinate gate = start(loop);
                var roads = new ArrayList<Road>();
                var join = connector(gate, candidates, cell.shape(), loop, false);
                if (join == null || intersection(join.line(), loop).getCoordinates().length > 1) continue;
                roads.add(new Road(join.line(), LOCAL, false));
                roads.add(new Road(loop, LOCAL, false));
                if (placement.place(roads, growth)) loopCount++;
            }
        }
        var surrounding = cellRoads(cell);
        for (Road road : surrounding) {
            if (road.bridge() || road.path().getLength() < 210) continue;
            for (int side : new int[]{-1, 1}) {
                var on = new LengthIndexedLine(road.path());
                for (double station = 90; station < road.path().getLength() - 65; station += 165) {
                    Coordinate foot = on.extractPoint(station);
                    Coordinate ahead = on.extractPoint(station + 2);
                    double angle = new LineSegment(foot, ahead).angle() + side * Math.PI / 2;
                    double length = 47 + 22 * Math.abs(Math.sin((foot.x + foot.y) * .02));
                    var spur = line(foot, move(foot, angle + .09 * side, length * .56),
                            move(foot, angle + .19 * side, length));
                    if (!dry.covers(spur)) continue;
                    if (surrounding.stream().anyMatch(other -> other != road
                            && other.path().isWithinDistance(spur, 22))) continue;
                    placement.place(List.of(new Road(spur, LOCAL, false)), growth);
                }
            }
        }
    }

    private void fillCellEdges(Cell cell, StreetPlacement placement, boolean curving) {
        var inside = PreparedGeometryFactory.prepare(cell.shape().buffer(.006));
        var main = cellRoads(cell);
        for (Road road : List.copyOf(main)) {
            if (road.type() == LOCAL) continue;
            var on = new LengthIndexedLine(road.path());
            for (double station = 70; station + 150 < road.path().getLength(); station += 180) {
                var a = on.extractPoint(station);
                var b = on.extractPoint(station + 145);
                double angle = new LineSegment(a, b).angle();
                if (a.distance(b) < 130) continue;
                for (int side : new int[]{-1, 1}) {
                    double inward = angle + side * Math.PI / 2;
                    double depth = curving ? 100 + 19 * Math.sin(station / 130) : 81;
                    var left = move(move(a, inward, depth), angle, 20);
                    var right = move(move(b, inward, depth * (curving ? 1.19 : 1)), angle, -20);
                    var candidate = curving
                            ? line(a, move(a, inward + side * .12, 55), left,
                                    move(new LineSegment(left, right).midPoint(), inward, 15), right,
                                    move(b, inward - side * .20, 53), b)
                            : line(a, move(a, inward, depth), move(b, inward, depth), b);
                    if (!inside.covers(candidate) || !placement.place(List.of(new Road(candidate, LOCAL, false)), growth))
                        continue;
                    if (curving) loopCount++;
                }
            }
        }
    }

    private void fillSubdivision(Cell cell, StreetPlacement placement) {
        Coordinate p = cell.shape().getInteriorPoint().getCoordinate();
        Geometry limits = cell.shape().buffer(.006);
        for (int axis = 0; axis < 2; axis++) {
            double angle = cell.angle() + axis * Math.PI / 2;
            for (int side : new int[]{-1, 1}) {
                for (double offset = 74; offset <= radius; offset += 187) {
                    var at = move(p, angle + Math.PI / 2, offset * side);
                    for (LineString piece : lines(intersection(limits, across(at, angle, 2 * radius)))) {
                        var tied = betweenMeetings(piece, cellRoads(cell));
                        if (tied == null) continue;
                        var middle = pointAlong(tied, .5);
                        var bend = move(middle, angle + Math.PI / 2, 21 * side);
                        LineString curved = line(start(tied), pointAlong(tied, .22), bend,
                                pointAlong(tied, .77), end(tied));
                        if (cell.shape().buffer(.003).covers(curved)) {
                            placement.place(List.of(new Road(curved, COLLECTOR, false)), growth);
                        }
                    }
                }
            }
        }
    }

    private static LineString subdivisionLoop(Coordinate centre, double angle, int side, double clearance) {
        double scale = Math.min(1.4, clearance / 140);
        double[][] outline = {{-96, 0}, {-82, -58}, {-18, -83}, {53, -67}, {107, -25},
                {99, 39}, {63, 77}, {-4, 66}, {-61, 54}, {-96, 0}};
        var vertices = new Coordinate[outline.length];
        for (int i = 0; i < outline.length; i++) {
            Coordinate lateral = move(centre, angle, outline[i][0] * scale);
            vertices[i] = move(lateral, angle + Math.PI / 2, outline[i][1] * scale * side);
        }
        return line(vertices);
    }

    private static Coordinate start(LineString l) { return l.getCoordinateN(0); }
    private static Coordinate end(LineString l) { return l.getCoordinateN(l.getNumPoints() - 1); }
    private static Coordinate readPoint(com.google.gson.JsonElement value) {
        var pt = value.getAsJsonArray();
        return new Coordinate(pt.get(0).getAsDouble(), pt.get(1).getAsDouble());
    }
}
