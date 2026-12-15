package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.locationtech.jts.operation.union.UnaryUnionOp;
import org.locationtech.jts.operation.union.CascadedPolygonUnion;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.*;

/** Local street repairs shared by the two final-round sketches. */
final class FinalRound {
    private FinalRound() {}

    static void subdivisions(SketchNetwork network) {
        subdivisions(network, false);
    }

    static void subdivisions(SketchNetwork network, boolean grown) {
        var site = network.site;
        Geometry suburb = site.district(POSTWAR);
        // An inset keeps the local streets clear of older roads and leaves frontage along the shore.
        Geometry setback = grown ? subdivisionSetback(network, suburb)
                : streetwork(network.roads).buffer(site.m(36));
        Geometry cells = diff(suburb, setback);
        for (Polygon cell : polygons(cells)) {
            if (cell.getArea() < site.m(105) * site.m(105)) {
                continue;
            }
            // The post-war clearance includes the setback from an existing street.
            double insetDistance = site.m(network.repair ? 42 : 34);
            for (Polygon inset : polygons(cell.buffer(-insetDistance))) {
                var ring = (LineString) DouglasPeuckerSimplifier.simplify(inset.getExteriorRing(), site.m(14));
                var neighbourhood = PreparedGeometryFactory.prepare(cell);
                LineString street = round(ring, site.m(25));
                if (ring.getLength() < site.m(155) || !neighbourhood.covers(street)
                        || network.repair && !site.prepared.covers(street)) {
                    continue;
                }
                var along = new LengthIndexedLine(street);
                var links = new ArrayList<LineString>();
                double length = street.getLength();
                int entries = length >= site.m(340) ? 3 : 2;
                for (int station = 0; station < entries * 6 && links.size() < entries; station++) {
                    Coordinate origin = along.extractPoint(length * (.11 + station * .38196601125) % length);
                    Coordinate tie = network.visibleTarget(origin, site.m(210));
                    if (tie == null || origin.distance(tie) < site.m(25) ||
                            links.stream().anyMatch(other -> other.getCoordinateN(0).distance(origin) < site.m(90)
                                    || other.getCoordinateN(1).distance(tie) < site.m(65))) {
                        continue;
                    }
                    LineString access = line(origin, tie);
                    if (intersection(access, street).getLength() < site.m(.01)
                            && !access.crosses(street) && links.stream().noneMatch(access::intersects)) {
                        links.add(access);
                    }
                }
                if (links.isEmpty()) {
                    continue;
                }
                List<LineString> branchLinks;
                if (network.repair) {
                    var loop = new Road(street, RoadClass.LOCAL, false);
                    var accepted = new ArrayList<LineString>();
                    for (var link : links) {
                        var access = new Road(link, RoadClass.LOCAL, false);
                        if (network.place(accepted.isEmpty() ? List.of(loop, access) : List.of(access))) {
                            accepted.add(link);
                        }
                    }
                    if (accepted.isEmpty()) continue;
                    branchLinks = accepted;
                } else {
                    network.add(RoadClass.LOCAL, street);
                    for (var link : links) {
                        network.add(RoadClass.LOCAL, link);
                    }
                    branchLinks = links;
                }
                // A short street runs into the interior where there's room between opposite sides.
                var branchStations = length > site.m(550) ? new double[]{.67, .36, .84}
                        : length > site.m(400) ? new double[]{.67, .36} : new double[0];
                var branchStarts = new ArrayList<Coordinate>();
                if (grown) {
                    for (LineString link : branchLinks) {
                        branchStarts.add(link.getCoordinateN(0));
                    }
                } else {
                    branchStarts.add(branchLinks.getFirst().getCoordinateN(0));
                }
                for (double station : branchStations) {
                    branchStarts.add(along.extractPoint(length * station));
                }
                for (int station = 0; station < branchStarts.size(); station++) {
                    Coordinate start = branchStarts.get(station);
                    Coordinate inside = inset.getInteriorPoint().getCoordinate();
                    double heading = Math.atan2(inside.y - start.y, inside.x - start.x);
                    double depth = Math.min(start.distance(inside) * .60, site.m(55 + 28 * station));
                    if (depth < site.m(network.repair ? 35 : 27)) {
                        continue;
                    }
                    var branch = line(start, move(start, heading, depth * .53), move(start, heading + .28, depth));
                    if (neighbourhood.covers(branch) && !branch.crosses(street)
                            && branchLinks.stream().noneMatch(link -> !link.getCoordinateN(0).equals2D(start)
                                    && branch.distance(link) < site.m(24))
                            && network.visibleTarget(branch.getEndPoint().getCoordinate(), site.m(22)) == null) {
                        network.add(RoadClass.LOCAL, branch);
                    }
                }
            }
        }
    }

    private static Geometry subdivisionSetback(SketchNetwork network, Geometry suburb) {
        double setback = network.site.m(36);
        Envelope search = new Envelope(suburb.getEnvelopeInternal());
        search.expandBy(setback);
        var strips = new ArrayList<Geometry>();
        for (Road road : network.roads) {
            if (road.path().getEnvelopeInternal().intersects(search)
                    && suburb.isWithinDistance(road.path(), setback)) {
                strips.add(road.path().buffer(setback, 4));
            }
        }
        return strips.isEmpty() ? GEOMETRY.createPolygon() : CascadedPolygonUnion.union(strips);
    }

    private static LineString round(LineString ring, double maxTrim) {
        var points = new ArrayList<Coordinate>();
        int n = ring.getNumPoints() - 1;
        for (int i = 0; i < n; i++) {
            Coordinate last = ring.getCoordinateN((i + n - 1) % n);
            Coordinate at = ring.getCoordinateN(i);
            Coordinate next = ring.getCoordinateN((i + 1) % n);
            Coordinate first = toward(at, last, Math.min(maxTrim, at.distance(last)*.3));
            Coordinate end = toward(at, next, Math.min(maxTrim, at.distance(next)*.3));
            for (int j = 0; j <= 4; j++) {
                double t = j / 4.0;
                double a = (1 - t) * (1 - t);
                double b = 2 * t * (1 - t);
                double c = t * t;
                points.add(new Coordinate(a * first.x + b * at.x + c * end.x, a * first.y + b * at.y + c * end.y));
            }
        }
        points.add(points.getFirst());
        return line(points.toArray(Coordinate[]::new));
    }

    private static Coordinate toward(Coordinate from, Coordinate to, double distance) {
        return move(from, Math.atan2(to.y-from.y, to.x-from.x), distance);
    }

    static List<Road> fillGaps(SketchSite site, List<Road> connected) {
        var result = new ArrayList<>(connected);
        double reach = site.m(94);
        var router = new LandLinks(site, 16);
        for (int pass = 0; pass < 5; pass++) {
            Geometry streets = streetwork(result);
            var index = new STRtree();
            for (Road road : result) {
                if (!road.bridge()) {
                    index.insert(road.path().getEnvelopeInternal(), road);
                }
            }
            var gaps = polygons(diff(site.safe, streets.buffer(reach, 5))).stream()
                    .filter(gap -> gap.getArea() > site.m(35)*site.m(35))
                    .sorted(Comparator.comparingDouble(Polygon::getArea).reversed()).toList();
            var added = new ArrayList<Road>();
            for (Polygon gap : gaps) {
                Coordinate middle = gap.getInteriorPoint().getCoordinate();
                if (added.stream().anyMatch(road -> road.path().distance(GEOMETRY.createPoint(middle)) < reach)) {
                    continue;
                }
                var entries = new ArrayList<Coordinate>();
                var nearby = new Envelope(middle);
                nearby.expandBy(site.m(380));
                var candidates = new ArrayList<Road>();
                index.query(nearby, value -> candidates.add((Road) value));
                for (Road road : candidates) {
                    var along = new LengthIndexedLine(road.path());
                    double near = along.project(middle);
                    for (double offset : new double[]{0, -site.m(42), site.m(42)}) {
                        Coordinate target = along.extractPoint(near + offset);
                        if (target.distance(middle) < site.m(380) && site.dry(middle, target)) {
                            entries.add(target);
                        }
                    }
                }
                entries.sort(Comparator.comparingDouble(middle::distance));
                if (entries.isEmpty() || (entries.size() < 2 && !site.postwar(middle))) {
                    if (gap.getArea() > site.m(78) * site.m(78)) {
                        addRoutedGap(site, router, gap, middle, candidates, added);
                    }
                    continue;
                }
                Coordinate first = entries.getFirst();
                double heading = Math.atan2(first.y-middle.y, first.x-middle.x);
                Coordinate second = entries.stream().filter(target -> {
                    double angle = Math.atan2(target.y-middle.y, target.x-middle.x);
                    return Math.abs(Math.IEEEremainder(angle-heading, Math.PI*2)) > .82
                            && first.distance(target) >= site.m(65);
                }).findFirst().orElse(null);
                if (second != null || site.postwar(middle)) {
                    var path = second == null ? line(first, middle) : line(first, middle, second);
                    added.add(new Road(path, RoadClass.LOCAL, false));
                } else if (gap.getArea() > site.m(78) * site.m(78)) {
                    addRoutedGap(site, router, gap, middle, candidates, added);
                }
            }
            if (added.isEmpty()) {
                break;
            }
            result.addAll(added);
        }
        return result;
    }

    private static void addRoutedGap(SketchSite site, LandLinks router, Polygon gap, Coordinate middle,
                                     List<Road> candidates, List<Road> added) {
        // An inland loop can serve a pocket through a single buildable neck.
        double radius = Math.min(site.m(48), gap.getBoundary().distance(GEOMETRY.createPoint(middle)) * .8);
        if (radius < site.m(14)) {
            return;
        }
        var points = new Coordinate[9];
        for (int i = 0; i < points.length - 1; i++) {
            points[i] = move(middle, i * Math.PI / 4, radius);
        }
        points[8] = points[0];
        var loop = new Road(line(points), RoadClass.LOCAL, false);
        Road link = router.connect(router.entrances(List.of(loop)), router.entrances(candidates), site.m(520));
        if (link != null) {
            added.add(loop);
            added.add(new Road(link.path(), RoadClass.LOCAL, false));
        }
    }

    private static Geometry streetwork(List<Road> roads) {
        return UnaryUnionOp.union(roads.stream().filter(r -> !r.bridge()).map(Road::path).toList(), GEOMETRY);
    }

    static List<Road> removeSlivers(SketchSite site, List<Road> noded) {
        var result = new ArrayList<>(noded);
        var polygonizer = new Polygonizer();
        var index = new STRtree();
        for (Road road : result) {
            polygonizer.add(road.path());
            if (road.type() == RoadClass.LOCAL) {
                index.insert(road.path().getEnvelopeInternal(), road);
            }
        }
        Set<Road> removed = new HashSet<>();
        for (Object face : polygonizer.getPolygons()) {
            Polygon block = (Polygon) face;
            if (2*block.getArea()/block.getLength() >= site.m(15)) {
                continue;
            }
            var boundary = PreparedGeometryFactory.prepare(block.getBoundary());
            var candidates = new ArrayList<Road>();
            index.query(new Envelope(block.getEnvelopeInternal()), value -> {
                Road road = (Road) value;
                if (boundary.covers(road.path())) {
                    candidates.add(road);
                }
            });
            if (candidates.stream().noneMatch(removed::contains)) {
                candidates.stream().max(Comparator.comparingDouble(r -> r.path().getLength())).ifPresent(removed::add);
            }
        }
        result.removeAll(removed);
        return result;
    }
}
