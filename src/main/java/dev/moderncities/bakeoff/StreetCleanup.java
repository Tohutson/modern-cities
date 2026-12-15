package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.GEOMETRY;
import static dev.moderncities.bakeoff.SketchSite.line;

/** Audits placement and replays the historical street-removal pass for evidence. */
final class StreetCleanup {
    record Issue(double x, double z, double length, double separation, List<String> streets) {}
    record Audit(int parallel, int stubs, int shortMain,
                 List<Issue> closest, List<Issue> shortestStubs, List<Issue> shortestMain) {}
    record Result(List<Road> roads, Audit before, Audit after) {}

    private record Parallel(Road first, Road second, double length, double separation, Coordinate location) {}
    private record Chord(Road road, LineSegment line, double station) {}
    private record Overlap(double from, double to, double separation) {}

    private final SketchSite site;
    private final double minimumMainLength;
    private final List<Road> roads;
    private final Map<Coordinate, List<Road>> nodes = new LinkedHashMap<>();
    private final Set<Road> crossings = new HashSet<>();

    private StreetCleanup(SketchSite site, List<Road> input, double minimumMainLength) {
        this.site = site;
        this.minimumMainLength = site.m(minimumMainLength);
        roads = new ArrayList<>(input);
        for (Road road : roads) {
            attach(road);
            // Noding can split a bridge axis inside its dry approach.
            if (road.bridge() && !SketchMain.spans(road, site).isEmpty()) crossings.add(road);
        }
    }

    static Result clean(SketchSite site, List<Road> input) {
        var cleaner = new StreetCleanup(site, input, 25);
        var parallel = cleaner.parallels();
        var before = cleaner.audit(parallel);
        while (true) {
            boolean changed = cleaner.removeStubs();
            for (Parallel pair : parallel) changed |= cleaner.removeParallel(pair);
            for (Road link : cleaner.shortMain()) {
                if (cleaner.roads.contains(link) && cleaner.isShortMain(link)) {
                    changed |= cleaner.combineJunctions(link, link.start(), link.end())
                            || cleaner.combineJunctions(link, link.end(), link.start());
                }
            }
            parallel = cleaner.parallels();
            if (!changed) break;
        }
        return new Result(List.copyOf(cleaner.roads), before, cleaner.audit(parallel));
    }

    static Audit inspect(SketchSite site, List<Road> input) {
        var streets = new StreetCleanup(site, input, 60);
        return streets.audit(streets.parallels());
    }

    private void attach(Road road) {
        nodes.computeIfAbsent(road.start(), unused -> new ArrayList<>()).add(road);
        nodes.computeIfAbsent(road.end(), unused -> new ArrayList<>()).add(road);
    }

    private void detach(Road road) {
        nodes.get(road.start()).remove(road);
        nodes.get(road.end()).remove(road);
        roads.remove(road);
    }

    private List<Road> stubs() {
        var result = new ArrayList<Road>();
        var index = new STRtree();
        for (Road road : roads) index.insert(road.path().getEnvelopeInternal(), road);
        for (Road road : roads) {
            boolean first = nodes.get(road.start()).size() == 1 && !site.outlet(road.start());
            boolean last = nodes.get(road.end()).size() == 1 && !site.outlet(road.end());
            if (crossings.contains(road) || !first && !last) continue;
            var end = first ? road.start() : road.end();
            double length = road.path().getLength();
            if (road.type() != RoadClass.LOCAL || !site.postwar(end) || length < site.m(35)) {
                result.add(road);
                continue;
            }
            // Require room for at least one lot along the final 20 m of frontage.
            var path = new LengthIndexedLine(road.path());
            var frontage = first ? path.extractLine(0, site.m(20)) : path.extractLine(length - site.m(20), length);
            var search = new Envelope(frontage.getEnvelopeInternal());
            search.expandBy(site.m(15));
            for (Object item : index.query(search)) {
                if (item != road && ((Road) item).path().isWithinDistance(frontage, site.m(15))) {
                    result.add(road);
                    break;
                }
            }
        }
        result.sort(Comparator.comparingDouble(road -> road.path().getLength()));
        return result;
    }

    private boolean removeStubs() {
        var stubs = stubs();
        stubs.forEach(this::detach);
        return !stubs.isEmpty();
    }

    private List<Road> shortMain() {
        return roads.stream().filter(this::isShortMain)
                .sorted(Comparator.comparingDouble(road -> road.path().getLength())).toList();
    }

    private boolean isShortMain(Road road) {
        return road.type() != RoadClass.LOCAL && road.path().getLength() < minimumMainLength - site.m(.005)
                && nodes.get(road.start()).size() >= 3 && nodes.get(road.end()).size() >= 3;
    }

    private boolean combineJunctions(Road link, Coordinate from, Coordinate into) {
        if (site.outlet(from) || site.outlet(into)
                || nodes.get(from).stream().anyMatch(crossings::contains)
                || nodes.get(into).stream().anyMatch(crossings::contains)) return false;
        var old = List.copyOf(nodes.get(from));
        var nearby = roads.stream().filter(other -> !old.contains(other)).toList();
        var replacements = new ArrayList<Road>();
        for (Road arm : old) {
            if (arm == link) continue;
            if (opposite(arm, from).equals2D(into)) return false;
            var points = arm.path().getCoordinates().clone();
            int tip = from.equals2D(arm.start()) ? 0 : points.length - 1;
            int adjacent = tip == 0 ? 1 : tip - 1;
            if (!site.dry(points[adjacent], into)) return false;
            points[tip] = into;
            LineString path = line(points);
            if (!path.isSimple() || crossesAny(path, replacements)
                    || crossesAny(path, nearby)) return false;
            replacements.add(new Road(path, arm.type(), false));
        }
        old.forEach(this::detach);
        for (Road road : replacements) {
            roads.add(road);
            attach(road);
        }
        return true;
    }

    private static boolean crossesAny(LineString path, List<Road> others) {
        for (Road other : others) {
            if (!path.getEnvelopeInternal().intersects(other.path().getEnvelopeInternal())) continue;
            var intersection = path.intersection(other.path());
            if (intersection.isEmpty()) continue;
            if (intersection.getDimension() != 0) return true;
            for (Coordinate p : intersection.getCoordinates()) {
                if ((!p.equals2D(path.getCoordinateN(0)) && !p.equals2D(path.getCoordinateN(path.getNumPoints() - 1)))
                        || (!p.equals2D(other.start()) && !p.equals2D(other.end()))) return true;
            }
        }
        return false;
    }

    private boolean removeParallel(Parallel pair) {
        return roads.contains(pair.first) && roads.contains(pair.second)
                && (removeRedundant(pair.second, pair.first) || removeRedundant(pair.first, pair.second));
    }

    private boolean removeRedundant(Road road, Road keep) {
        if (crossings.contains(road) || road.type().ordinal() < keep.type().ordinal()
                || protectedEnd(road, road.start()) || protectedEnd(road, road.end())) return false;
        double reach = road.path().getLength() * 2.5 + site.m(90);
        var pending = new ArrayDeque<Coordinate>();
        Set<Coordinate> seen = new HashSet<>();
        pending.add(road.start());
        seen.add(road.start());
        while (!pending.isEmpty()) {
            Coordinate point = pending.removeFirst();
            if (point.equals2D(road.end())) {
                detach(road);
                return true;
            }
            for (Road other : nodes.get(point)) {
                if (other == road || crossings.contains(other)) continue;
                var next = opposite(other, point);
                if (next.distance(road.start()) + next.distance(road.end()) <= reach && seen.add(next)) {
                    pending.addLast(next);
                }
            }
        }
        return false;
    }

    private boolean protectedEnd(Road road, Coordinate point) {
        if (road.type() == RoadClass.LOCAL) return false;
        var arms = nodes.get(point);
        if (!site.outlet(point) && arms.stream().noneMatch(crossings::contains)) return false;
        return arms.stream().noneMatch(other -> other != road && !crossings.contains(other)
                && other.type().ordinal() <= road.type().ordinal());
    }

    private static Coordinate opposite(Road road, Coordinate at) {
        return road.start().equals2D(at) ? road.end() : road.start();
    }

    private List<Parallel> parallels() {
        var chords = new ArrayList<Chord>();
        var index = new STRtree();
        var core = PreparedGeometryFactory.prepare(site.districts.get(SketchSite.DENSE).area());
        var strip = PreparedGeometryFactory.prepare(site.districts.get(SketchSite.RETAIL).area());
        for (Road road : roads) {
            if (crossings.contains(road)) continue;
            var points = road.path().getCoordinates();
            double station = 0;
            for (int i = 1; i < points.length; i++) {
                var segment = new LineSegment(points[i - 1], points[i]);
                if (segment.getLength() == 0) continue;
                var chord = new Chord(road, segment, station);
                chords.add(chord);
                index.insert(new Envelope(segment.p0, segment.p1), chord);
                station += segment.getLength();
            }
        }
        record Pair(Road first, Road second) {}
        Map<Pair, List<Overlap>> overlaps = new LinkedHashMap<>();
        var order = new HashMap<Road, Integer>();
        for (int i = 0; i < roads.size(); i++) order.put(roads.get(i), i);
        for (Chord chord : chords) {
            var search = new Envelope(chord.line.p0, chord.line.p1);
            search.expandBy(site.m(80));
            index.query(search, item -> {
                Chord other = (Chord) item;
                if (order.get(other.road) <= order.get(chord.road)) return;
                var segment = chord.line;
                if (Math.abs(Math.IEEEremainder(segment.angle() - other.line.angle(), Math.PI))
                        > Math.toRadians(12)) return;
                double a = segment.projectionFactor(other.line.p0), b = segment.projectionFactor(other.line.p1);
                double from = Math.max(0, Math.min(a, b)), to = Math.min(1, Math.max(a, b));
                if (from >= to) return;
                Coordinate middle = segment.pointAlong((from + to) / 2);
                double separation = other.line.distance(middle);
                var point = GEOMETRY.createPoint(middle);
                double minimum = site.m(core.covers(point) || strip.covers(point) ? 60
                        : site.postwar(middle) ? 80 : 70);
                if (separation >= minimum) return;
                double length = segment.getLength();
                overlaps.computeIfAbsent(new Pair(chord.road, other.road), unused -> new ArrayList<>())
                        .add(new Overlap(chord.station + from * length, chord.station + to * length, separation));
            });
        }
        var result = new ArrayList<Parallel>();
        for (var entry : overlaps.entrySet()) {
            var pair = entry.getKey();
            var spans = entry.getValue();
            spans.sort(Comparator.comparingDouble(Overlap::from));
            double from = spans.getFirst().from, to = from, spacing = Double.POSITIVE_INFINITY;
            for (int i = 0; i <= spans.size(); i++) {
                Overlap span = i == spans.size() ? null : spans.get(i);
                if (span == null || span.from > to + site.m(2)) {
                    if (to - from >= site.m(45)) {
                        var middle = new LengthIndexedLine(pair.first.path()).extractPoint((from + to) / 2);
                        result.add(new Parallel(pair.first, pair.second, to - from, spacing, middle));
                    }
                    if (span == null) break;
                    from = span.from;
                    spacing = Double.POSITIVE_INFINITY;
                }
                to = Math.max(to, span.to);
                spacing = Math.min(spacing, span.separation);
            }
        }
        result.sort(Comparator.comparingDouble(Parallel::separation).thenComparing(
                Comparator.comparingDouble(Parallel::length).reversed()));
        return result;
    }

    private Audit audit(List<Parallel> parallel) {
        var stubs = stubs();
        var main = shortMain();
        return new Audit(parallel.size(), stubs.size(), main.size(),
                parallel.stream().limit(5).map(pair -> new Issue(pair.location.x, pair.location.y,
                        pair.length, pair.separation, List.of(label(pair.first), label(pair.second))))
                        .toList(), worst(stubs), worst(main));
    }

    private static List<Issue> worst(List<Road> roads) {
        return roads.stream().limit(5).map(road -> {
            double length = road.path().getLength();
            var middle = new LengthIndexedLine(road.path()).extractPoint(length / 2);
            return new Issue(middle.x, middle.y, length, 0, List.of(label(road)));
        }).toList();
    }

    private static String label(Road road) {
        return "%s [%.3f, %.3f]–[%.3f, %.3f]".formatted(road.type(),
                road.start().x, road.start().y, road.end().x, road.end().y);
    }
}
