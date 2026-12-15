package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.moderncities.plan.SiteSelector;
import dev.moderncities.plan.Terrain;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.union.UnaryUnionOp;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

import static dev.moderncities.bakeoff.SketchSite.*;

final class SeededSite {
    private static final int STEP = Terrain.SAMPLE_STEP;
    private static final int BUFFER = 12;
    private static final int BRIDGE_SPACING = 420;
    private static final int MAX_PAIR_BRIDGES = 3;
    private static final Gson JSON = new Gson();

    record Inputs(SketchSite geometry, SketchSite groundGeometry, PreviewWaterworks water, JsonObject description,
                  long samplingNanos, long inputNanos) {}
    private record Crossing(LineString axis, LineString span, Coordinate centre, Polygon a, Polygon b) {}
    private record Landing(Coordinate point, Polygon parcel) {}
    private record Route(List<Crossing> crossings, BitSet reached, double area, double span) {}

    static Inputs make(long seed, SiteSelector.Site site, Terrain terrain) {
        long start = System.nanoTime();
        int radius = site.radius(), rows = Math.ceilDiv(radius, STEP);
        boolean[][] wet = IntStream.rangeClosed(-rows, rows).parallel().mapToObj(row -> {
            boolean[] result = new boolean[2 * rows + 1];
            for (int col = -rows; col <= rows; col++) {
                if (Math.hypot(col * STEP, row * STEP) <= radius + STEP) {
                    result[col + rows] = terrain.at(site.x() + col * STEP, site.z() + row * STEP).water();
                }
            }
            return result;
        }).toArray(boolean[][]::new);
        long sampled = System.nanoTime();
        var origin = new Coordinate(0, 0);
        Geometry footprint = GEOMETRY.createPoint(origin).buffer(radius, 96);
        var runs = new ArrayList<Geometry>();
        for (int row = -rows; row <= rows; row++) {
            for (int col = -rows; col <= rows;) {
                if (!wet[row + rows][col + rows]) {
                    col++;
                    continue;
                }
                int first = col++;
                while (col <= rows && wet[row + rows][col + rows]) col++;
                runs.add(box(first * STEP - STEP / 2., row * STEP - STEP / 2.,
                        col * STEP - STEP / 2., row * STEP + STEP / 2.));
            }
        }
        Geometry nativeWater = areaIntersection(footprint, UnaryUnionOp.union(runs, GEOMETRY));
        double width = 9 + radius * .023;
        var random = new SplittableRandom(seed);
        double bearing = random.nextDouble(Math.TAU);
        // Prefer a vanilla body near the outer city, leaving the founding area on the dry side.
        Coordinate mouth = null;
        double preference = Double.POSITIVE_INFINITY;
        for (Polygon body : polygons(nativeWater)) {
            if (body.getArea() < width * width * 4) continue;
            Coordinate point = body.getInteriorPoint().getCoordinate();
            double distance = point.distance(origin);
            if (distance < radius * .48 || distance > radius * .90) continue;
            double score = Math.abs(distance - radius * .76)
                    + radius * .12 * (1 - Math.cos(Math.atan2(point.y, point.x) - bearing));
            if (score < preference) {
                mouth = point;
                preference = score;
            }
        }
        boolean joinsVanilla = mouth != null;
        if (mouth == null) mouth = move(origin, bearing, radius * .67);
        bearing = Math.atan2(mouth.y, mouth.x);
        Coordinate head = move(origin, bearing + Math.PI, radius * .68);
        double bend = radius * (random.nextBoolean() ? .12 : -.12);
        var points = new ArrayList<Coordinate>();
        for (int i = 0; i <= 24; i++) {
            double t = i / 24.0;
            var point = new Coordinate(Math.fma(mouth.x - head.x, t, head.x), Math.fma(mouth.y - head.y, t, head.y));
            points.add(move(point, bearing + Math.PI / 2, bend * Math.sin(Math.TAU * t)));
        }
        LineString river = line(points.toArray(Coordinate[]::new));
        Geometry channel = river.buffer(width / 2, 6);
        Geometry lake = joinsVanilla ? GEOMETRY.createPolygon() : GEOMETRY.createPoint(mouth).buffer(width * 2.1, 16);
        Geometry water = areaIntersection(footprint, UnaryUnionOp.union(List.of(nativeWater, channel, lake)));
        Geometry upper = GEOMETRY.createPolygon(), weir = GEOMETRY.createPolygon();
        // Raise the upstream reach only if its entire perimeter, apart from the crest,
        // has a dry shoulder. The two-block-wide solid crest separates source levels.
        if (joinsVanilla) {
            var reach = new LengthIndexedLine(river);
            for (double fraction : new double[]{.64, .58, .52, .46}) {
                double at = reach.getEndIndex() * fraction;
                Geometry upstream = ((LineString) reach.extractLine(0, at)).buffer(width / 2, 6);
                if (upstream.isWithinDistance(nativeWater, 8)) continue;
                Geometry transition = areaDifference(areaIntersection(upstream.buffer(4), channel), upstream);
                if (transition.getArea() < width * 2) continue;
                upper = upstream;
                weir = transition;
                water = areaDifference(water, weir);
                break;
            }
        }
        Geometry land = areaDifference(footprint, water);
        // The widened shore apron keeps road shoulders and bridge approaches on dry land.
        Geometry shoreBuffer = water.buffer(BUFFER, 3);
        double scale = radius / 2000.0;
        Geometry park = areaIntersection(land, areaDifference(box(-400 * scale, 340 * scale, 1000 * scale, 1040 * scale), shoreBuffer));
        Geometry dry = areaDifference(areaDifference(land, shoreBuffer.buffer(1, 3)), park.buffer(.1));
        List<Polygon> parcels = polygons(dry).stream().sorted(Comparator.comparingDouble(Polygon::getArea).reversed()).toList();
        var crossings = crossings(river, water, park, weir, parcels, width);
        var reachable = new ArrayList<Polygon>();
        reachable.add(parcels.getFirst());
        var selected = new ArrayList<Crossing>();
        for (Crossing crossing : crossings) {
            boolean a = reachable.contains(crossing.a()), b = reachable.contains(crossing.b());
            if ((!a && !b) || selected.stream().anyMatch(other -> other.centre().distance(crossing.centre()) < BRIDGE_SPACING)) continue;
            // A crossing within one land parcel is still useful across a long river bend.
            selected.add(crossing);
            if (a != b) reachable.add(a ? crossing.b() : crossing.a());
            if (selected.size() == 3) break;
        }
        var groundCrossings = List.copyOf(selected);
        double substantial = footprint.getArea() * .005;
        var channelCrossings = channelCrossings(nativeWater, water, park, weir, parcels);
        selected = selectCrossings(crossings, channelCrossings, parcels, substantial);
        reachable.clear();
        reachable.add(parcels.getFirst());
        for (Crossing crossing : selected) {
            reachable.add(reachable.contains(crossing.a()) ? crossing.b() : crossing.a());
        }
        Geometry natural = UnaryUnionOp.union(parcels.stream().filter(p -> !reachable.contains(p)).toList(), GEOMETRY);
        Geometry core = areaIntersection(land, areaDifference(box(-580 * scale, -640 * scale, 645 * scale, 310 * scale), park));
        Geometry strip = areaIntersection(land, areaDifference(areaDifference(box(-1210 * scale, -275 * scale, 1290 * scale, 525 * scale), park), core));
        Geometry residential = areaDifference(areaDifference(areaDifference(land, park), core), strip);
        Geometry prewar = areaIntersection(residential, box(-radius, -radius, radius, 400 * scale));
        Geometry postwar = areaDifference(residential, prewar);
        var districts = new LinkedHashMap<String, Geometry>();
        districts.put(DENSE, core);
        districts.put(RETAIL, strip);
        districts.put(PREWAR, prewar);
        districts.put(POSTWAR, postwar);
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        root.addProperty("seed", seed);
        root.addProperty("radius", radius);
        root.addProperty("metres_per_unit", 1);
        root.addProperty("river_width", width);
        root.addProperty("shore_buffer", BUFFER);
        root.addProperty("joins_vanilla", joinsVanilla);
        root.addProperty("bridge_budget", groundCrossings.size());
        root.add("world_origin_xz", JSON.toJsonTree(new int[]{site.x(), site.z()}));
        root.add("water", JSON.toJsonTree(area(water)));
        root.add("native_water", JSON.toJsonTree(area(nativeWater)));
        root.add("upper_water", JSON.toJsonTree(area(upper)));
        root.add("weir", JSON.toJsonTree(area(weir)));
        root.add("natural", JSON.toJsonTree(area(natural)));
        root.add("land", JSON.toJsonTree(area(land)));
        root.add("buffer", JSON.toJsonTree(area(shoreBuffer)));
        root.add("parks", JSON.toJsonTree(List.of(area(park))));
        root.add("districts", JSON.toJsonTree(districts.entrySet().stream()
                .map(entry -> Map.of("band", entry.getKey(), "area", area(entry.getValue()))).toList()));
        root.add("bridge_sites", JSON.toJsonTree(bridgeRows(groundCrossings)));
        root.add("river_centreline", JSON.toJsonTree(Map.of("type", "LineString", "coordinates", coordinates(river))));
        var groundGeometry = new SketchSite(root, true);
        root.addProperty("bridge_budget", selected.size());
        root.add("bridge_sites", JSON.toJsonTree(bridgeRows(selected)));
        var works = new PreviewWaterworks(water, upper, weir, natural, park, 64, List.of(), List.of(),
                weir.isEmpty() ? null : new IndexedPointInAreaLocator(weir));
        var geometry = new SketchSite(root, true);
        return new Inputs(geometry, groundGeometry, works, root, sampled - start, System.nanoTime() - sampled);
    }

    private static ArrayList<Crossing> selectCrossings(List<Crossing> riverCrossings, List<Crossing> channelCrossings,
                                                        List<Polygon> parcels, double substantial) {
        var options = new ArrayList<Crossing>(riverCrossings.size() + channelCrossings.size());
        options.addAll(riverCrossings);
        options.addAll(channelCrossings);
        var ids = new IdentityHashMap<Polygon, Integer>();
        for (int i = 0; i < parcels.size(); i++) ids.put(parcels.get(i), i);
        var order = Comparator.comparingDouble(Route::area).reversed()
                .thenComparingInt(route -> route.crossings().size()).thenComparingDouble(Route::span);
        var siteCentre = new Coordinate();
        var start = new BitSet(parcels.size());
        start.set(0);
        var best = new Route(List.of(), start, 0, 0);
        List<Route> routes = List.of(best);
        // Keep alternatives across each channel: the shortest span can block a
        // later crossing within 420 m, even if that crossing is on a different river.
        while (!routes.isEmpty()) {
            var next = new ArrayList<Route>();
            for (Route route : routes) {
                for (Crossing option : options) {
                    int a = ids.get(option.a()), b = ids.get(option.b());
                    if (route.reached().get(a) == route.reached().get(b)
                            || route.crossings().stream().anyMatch(crossing ->
                            crossing.centre().distance(option.centre()) < BRIDGE_SPACING)) continue;
                    int target = route.reached().get(a) ? b : a;
                    double gained = parcels.get(target).getArea();
                    if (gained < substantial) continue;
                    var reached = (BitSet) route.reached().clone();
                    reached.set(target);
                    var chain = new ArrayList<>(route.crossings());
                    chain.add(option);
                    next.add(new Route(chain, reached, route.area() + gained, route.span() + option.span().getLength()));
                }
            }
            next.sort(order);
            var seen = new HashSet<List<Long>>();
            routes = next.stream().filter(route -> seen.add(route.crossings().stream()
                    .map(crossing -> Math.round(crossing.centre().x / 32) * 65536
                            + Math.round(crossing.centre().y / 32))
                    .sorted().toList())).limit(48).toList();
            if (!routes.isEmpty() && order.compare(routes.getFirst(), best) < 0) best = routes.getFirst();
        }
        var selected = new ArrayList<>(best.crossings());
        BitSet reached = best.reached();
        double largeParcel = substantial * 4;
        var pairCounts = new java.util.HashMap<Long, Integer>();
        for (Crossing crossing : selected) {
            pairCounts.merge(pairKey(ids, crossing), 1, Integer::sum);
        }
        Set<Crossing> riverSet = Collections.newSetFromMap(new IdentityHashMap<>());
        riverSet.addAll(riverCrossings);
        var centralRiver = riverCrossings.stream()
                .filter(option -> eligibleExtra(option, ids, reached, parcels, substantial))
                .sorted(Comparator.<Crossing, Boolean>comparing(c -> c.a() == c.b())
                        .thenComparingDouble(c -> c.centre().distance(siteCentre))
                        .thenComparingDouble(c -> c.span().getLength())
                        .thenComparingDouble(c -> c.centre().x)
                        .thenComparingDouble(c -> c.centre().y))
                .toList();
        addExtras(centralRiver, selected, riverSet, ids, pairCounts, 2, 180);
        // Allow well-separated second/third crossings between already-reached large parcels.
        var extras = options.stream()
                .filter(option -> eligibleExtra(option, ids, reached, parcels, largeParcel))
                .sorted(Comparator.<Crossing, Boolean>comparing(c -> c.a() == c.b())
                        .thenComparingDouble(c -> c.span().getLength())
                        .thenComparingDouble(c -> c.centre().x)
                        .thenComparingDouble(c -> c.centre().y))
                .toList();
        addExtras(extras, selected, riverSet, ids, pairCounts, Integer.MAX_VALUE, BRIDGE_SPACING);
        return selected;
    }

    private static boolean eligibleExtra(Crossing option, IdentityHashMap<Polygon, Integer> ids,
                                         BitSet reached, List<Polygon> parcels, double largeParcel) {
        int a = ids.get(option.a()), b = ids.get(option.b());
        return reached.get(a) && reached.get(b)
                && parcels.get(a).getArea() >= largeParcel
                && parcels.get(b).getArea() >= largeParcel;
    }

    private static long pairKey(IdentityHashMap<Polygon, Integer> ids, Crossing crossing) {
        int a = ids.get(crossing.a()), b = ids.get(crossing.b());
        return ((long) Math.min(a, b) << 32) | (Math.max(a, b) & 0xffffffffL);
    }

    private static void addExtras(List<Crossing> candidates, List<Crossing> selected, Set<Crossing> riverSet,
                                  IdentityHashMap<Polygon, Integer> ids, Map<Long, Integer> pairCounts, int limit,
                                  double channelSpacing) {
        int added = 0;
        for (Crossing option : candidates) {
            if (added >= limit) break;
            long key = pairKey(ids, option);
            if (pairCounts.getOrDefault(key, 0) >= MAX_PAIR_BRIDGES) continue;
            if (selected.stream().anyMatch(crossing -> crossing.centre().distance(option.centre())
                    < (riverSet.contains(crossing) ? BRIDGE_SPACING : channelSpacing))) {
                continue;
            }
            selected.add(option);
            pairCounts.merge(key, 1, Integer::sum);
            added++;
        }
    }

    private static List<Map<String, Object>> bridgeRows(List<Crossing> selected) {
        List<Map<String, Object>> bridges = new ArrayList<>();
        for (Crossing crossing : selected) {
            bridges.add(Map.of("id", "arterial-" + (bridges.size() + 1), "road_class", "arterial",
                    "coordinates", coordinates(crossing.axis()), "span", coordinates(crossing.span())));
        }
        return bridges;
    }

    private static List<Crossing> channelCrossings(Geometry nativeWater, Geometry water, Geometry park,
                                                    Geometry weir, List<Polygon> parcels) {
        var result = new ArrayList<Crossing>();
        var banks = lines(nativeWater.getBoundary());
        var bankSegments = new STRtree();
        var wet = PreparedGeometryFactory.prepare(water);
        var parcelLocators = parcels.stream().map(IndexedPointInAreaLocator::new).toList();
        for (LineString bank : banks) {
            for (int i = 1; i < bank.getNumPoints(); i++) {
                var segment = new org.locationtech.jts.geom.LineSegment(bank.getCoordinateN(i - 1),
                        bank.getCoordinateN(i));
                bankSegments.insert(new Envelope(segment.p0, segment.p1), segment);
            }
        }
        for (LineString bank : banks) {
            for (int i = 1; i < bank.getNumPoints(); i++) {
                Coordinate first = bank.getCoordinateN(i - 1), last = bank.getCoordinateN(i);
                double length = first.distance(last);
                double normal = Math.atan2(last.y - first.y, last.x - first.x) + Math.PI / 2;
                for (double at = 4; at <= length - 4; at += 16) {
                    var entry = first.copy();
                    entry.x += (last.x - first.x) * at / length;
                    entry.y += (last.y - first.y) * at / length;
                    for (double turn : new double[]{0, -.26, .26, Math.PI, Math.PI - .26, Math.PI + .26}) {
                        double heading = normal + turn;
                        Coordinate a = move(entry, heading, -45);
                        Polygon from = indexedParcel(parcels, parcelLocators, a);
                        if (from == null || !wet.covers(GEOMETRY.createPoint(move(entry, heading, 1)))) continue;
                        var candidate = line(a, move(entry, heading, 160));
                        var bounds = new Envelope(candidate.getEnvelopeInternal());
                        bounds.expandBy(1);
                        var window = GEOMETRY.toGeometry(bounds);
                        var spans = lines(intersection(candidate, intersection(water, window)));
                        if (spans.isEmpty()) continue;
                        var span = spans.getFirst();
                        var end = span.getEndPoint().getCoordinate();
                        if (span.getStartPoint().getCoordinate().distance(entry) > .01
                                || span.getLength() > 140 || span.getLength() < 8) continue;
                        var bankSearch = new Envelope(end);
                        bankSearch.expandBy(.01);
                        boolean square = false;
                        for (Object item : bankSegments.query(bankSearch)) {
                            var segment = (org.locationtech.jts.geom.LineSegment) item;
                            if (segment.distance(end) < .01 && Math.abs(Math.sin(segment.angle() - heading))
                                    >= Math.sin(Math.toRadians(60))) {
                                square = true;
                                break;
                            }
                        }
                        if (!square) continue;
                        Coordinate b = move(end, heading, 45);
                        Polygon to = indexedParcel(parcels, parcelLocators, b);
                        if (to == null || to == from) continue;
                        var axis = line(a, b);
                        if (park.intersects(axis) || (!weir.isEmpty() && weir.isWithinDistance(axis, 36))
                                || intersection(axis, water).getLength() > span.getLength() + .01
                                || !from.covers(line(a, move(entry, heading, -14)))
                                || !to.covers(line(b, move(end, heading, 14)))) continue;
                        var centre = span.getCentroid().getCoordinate();
                        result.add(new Crossing(axis, span, centre, from, to));
                    }
                }
            }
        }
        return result;
    }

    private static Polygon indexedParcel(List<Polygon> parcels, List<IndexedPointInAreaLocator> locators,
                                         Coordinate point) {
        for (int i = 0; i < parcels.size(); i++) {
            Polygon parcel = parcels.get(i);
            if (parcel.getEnvelopeInternal().covers(point) && locators.get(i).locate(point) != Location.EXTERIOR) {
                return parcel;
            }
        }
        return null;
    }

    private static List<Crossing> crossings(LineString river, Geometry water, Geometry park, Geometry weir,
                                             List<Polygon> parcels, double riverWidth) {
        var index = new LengthIndexedLine(river);
        var options = new ArrayList<Crossing>();
        double length = index.getEndIndex();
        for (double at = 100; at < length - 100; at += 25) {
            Coordinate p = index.extractPoint(at);
            Coordinate before = index.extractPoint(at - 24), after = index.extractPoint(at + 24);
            double normal = Math.atan2(after.y - before.y, after.x - before.x) + Math.PI / 2;
            for (double turn : new double[]{0, -.22, .22}) {
                double heading = normal + turn;
                Landing landingA = landing(p, heading, -1, riverWidth, water, park, parcels);
                Landing landingB = landingA == null ? null : landing(p, heading, 1, riverWidth, water, park, parcels);
                if (landingA == null || landingB == null) continue;
                var axis = line(landingA.point(), landingB.point());
                if (park.intersects(axis) || (!weir.isEmpty() && weir.isWithinDistance(axis, 18))) continue;
                var spans = lines(intersection(axis, water));
                if (spans.size() != 1) continue;
                LineString span = spans.getFirst();
                if (span.getLength() < riverWidth * .9 || span.getLength() > riverWidth * 1.45) continue;
                options.add(new Crossing(axis, span, p, landingA.parcel(), landingB.parcel()));
                break;
            }
        }
        options.sort(Comparator.<Crossing, Boolean>comparing(c -> c.a() == c.b())
                .thenComparingDouble(c -> Math.abs(c.span().getLength() - riverWidth))
                .thenComparingDouble(c -> c.centre().distance(new Coordinate())));
        return options;
    }

    private static Landing landing(Coordinate p, double heading, int sign, double riverWidth,
                                   Geometry water, Geometry park, List<Polygon> parcels) {
        for (int offset : new int[]{20, 28, 38, 52, 68}) {
            Coordinate candidate = move(p, heading, sign * (riverWidth / 2 + offset));
            Polygon found = parcel(parcels, candidate);
            if (found == null) continue;
            var half = line(p, candidate);
            if (!park.intersects(half) && lines(intersection(half, water)).size() == 1) {
                return new Landing(candidate, found);
            }
        }
        return null;
    }

    private static Polygon parcel(List<Polygon> parcels, Coordinate point) {
        var probe = GEOMETRY.createPoint(point);
        for (Polygon candidate : parcels) {
            if (candidate.covers(probe)) return candidate;
        }
        return null;
    }

    private static Geometry areaIntersection(Geometry a, Geometry b) {
        return GEOMETRY.createMultiPolygon(polygons(intersection(a, b)).toArray(Polygon[]::new));
    }

    private static Geometry areaDifference(Geometry a, Geometry b) {
        return GEOMETRY.createMultiPolygon(polygons(diff(a, b)).toArray(Polygon[]::new));
    }

    private static Polygon box(double x, double z, double right, double bottom) {
        return (Polygon) GEOMETRY.toGeometry(new Envelope(x, right, z, bottom));
    }

    static Map<String, Object> area(Geometry shape) {
        return Map.of("type", "MultiPolygon", "coordinates", polygons(shape).stream().map(polygon -> {
            var rings = new ArrayList<double[][]>();
            rings.add(coordinates(polygon.getExteriorRing()));
            for (int i = 0; i < polygon.getNumInteriorRing(); i++) rings.add(coordinates(polygon.getInteriorRingN(i)));
            return rings;
        }).toList());
    }

    static double[][] coordinates(LineString line) {
        return java.util.Arrays.stream(line.getCoordinates()).map(p -> new double[]{p.x, p.y}).toArray(double[][]::new);
    }

    private SeededSite() {}
}
