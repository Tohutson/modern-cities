package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.union.UnaryUnionOp;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;
import org.locationtech.jts.operation.distance.IndexedFacetDistance;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.*;

final class GrownHistory {
    private record Proposal(Coordinate from, double angle, double distance, RoadClass type,
                            PreparedGeometry zone, double curve) {
        Proposal(Coordinate from, double angle, double distance, RoadClass type, PreparedGeometry zone) {
            this(from, angle, distance, type, zone, 0);
        }
    }

    private final SketchNetwork network;
    private final SketchSite site;
    private final ArrayDeque<Proposal> queue = new ArrayDeque<>();
    private PreparedGeometry inherited;

    GrownHistory(SketchNetwork network) {
        this.network = network;
        site = network.site;
    }

    void plan() {
        Coordinate founding = site.centre(DENSE);
        double angle = site.shore(founding).angle();

        // Era 1 lays out a river town and grows outward on radial roads.
        network.waterfront();
        foundingGrid(angle);
        Coordinate gridTie = network.visibleTarget(founding, site.m(100));
        if (gridTie != null) {
            founding = gridTie;
        }
        for (double radial : new double[]{-.52, -1.48, -2.61, 2.97, .19, .65}) {
            queue.add(new Proposal(founding, radial, site.radius * 1.2, RoadClass.ARTERIAL, site.prepared));
        }
        runEra();
        if (site.radius >= site.m(900)) {
            ringArterial(founding, angle, site.radius * 0.58);
        }
        expandPrewar(founding, angle);
        expandRetail(angle + Math.PI / 2);
        runEra();

        network.closeFoundingStreets();
        if (network.repair) network.bridges();
        inherited = PreparedGeometryFactory.prepare(
                UnaryUnionOp.union(network.roads.stream().map(SketchNetwork.Road::path).toList()));

        // Era 2 starts from inherited roads and the dry landings of the approved bridges.
        var suburb = site.district(POSTWAR);
        for (Polygon parcel : polygons(suburb)) {
            var zone = PreparedGeometryFactory.prepare(parcel);
            seedSuburb(parcel, zone);
            runEra();
        }
        FinalRound.subdivisions(network, true);
        if (!network.repair) network.bridges();
    }

    private void foundingGrid(double angle) {
        Geometry core = site.districts.get(DENSE).area(), frame = core.buffer(site.m(200), 4);
        Geometry dry = intersection(frame, site.safe);
        var bankDistance = new IndexedFacetDistance(site.water);
        for (Polygon parcel : polygons(dry)) {
            for (Polygon inset : polygons(parcel.buffer(-site.m(24), 4))) {
                var smoothed = (LineString) DouglasPeuckerSimplifier.simplify(inset.getExteriorRing(), site.m(12));
                var nearBank = new ArrayList<Coordinate>();
                for (int i = 1; i < smoothed.getNumPoints(); i++) {
                    Coordinate a = smoothed.getCoordinateN(i - 1), b = smoothed.getCoordinateN(i);
                    var centre = GEOMETRY.createPoint(new Coordinate((a.x + b.x) / 2, (a.y + b.y) / 2));
                    if (bankDistance.isWithinDistance(centre, site.m(90)) && site.dry(a, b)) {
                        if (nearBank.isEmpty()) nearBank.add(a);
                        nearBank.add(b);
                    } else addBank(nearBank);
                }
                addBank(nearBank);
            }
        }
        StreetPatterns.grid(network, frame, angle, 90, 110, 0, .54, true);
    }

    private void addBank(List<Coordinate> points) {
        if (points.size() >= 2) {
            var bank = line(points.toArray(Coordinate[]::new));
            if (bank.getLength() >= site.m(85)) network.add(RoadClass.COLLECTOR, bank);
        }
        points.clear();
    }

    private void ringArterial(Coordinate centre, double startAngle, double ringRadius) {
        int segments = 28;
        var ring = new Coordinate[segments + 1];
        for (int i = 0; i <= segments; i++) ring[i] = move(centre, startAngle + i * Math.TAU / segments, ringRadius);
        for (LineString arc : site.clip(line(ring), site.safe, site.prepared)) {
            if (arc.getLength() < site.m(18)) continue;
            if (!network.repair) { network.add(RoadClass.ARTERIAL, arc); continue; }
            if (network.place(List.of(new Road(arc, RoadClass.ARTERIAL, false)))) continue;
            var indexed = new LengthIndexedLine(arc);
            double total = arc.getLength(), step = site.m(350);
            for (double start = 0; start < total; start += step) {
                double end = Math.min(total, start + step);
                if (end - start >= site.m(18)) network.place(List.of(new Road((LineString) indexed.extractLine(start, end), RoadClass.ARTERIAL, false)));
            }
        }
    }

    private void seedSuburb(Polygon parcel, PreparedGeometry zone) {
        var collectors = new ArrayList<Proposal>();
        sweepRays(parcel, zone, -.15, site.m(420), site.m(420), unused -> site.m(315), (family, index, angle, section) -> {
            RoadClass type = index % 2 == 0 ? RoadClass.ARTERIAL : RoadClass.COLLECTOR;
            if (section.getLength() < site.m(type == RoadClass.ARTERIAL ? 220 : 170)) return;
            addOppositeProposals(type == RoadClass.ARTERIAL ? queue : collectors,
                    section.getCentroid().getCoordinate(), angle, section.getLength() * .55, type, zone, 0);
        });
        queue.addAll(collectors);
        for (SketchSite.Bridge bridge : site.bridges) {
            for (int end : new int[]{0, bridge.axis().getNumPoints() - 1}) {
                Coordinate tip = bridge.axis().getCoordinateN(end);
                if (zone.covers(GEOMETRY.createPoint(tip))) {
                    Coordinate bank = bridge.axis().getCoordinateN(end == 0 ? 1 : end - 1);
                    queue.add(new Proposal(tip, Math.atan2(tip.y - bank.y, tip.x - bank.x), site.m(500), RoadClass.ARTERIAL, zone));
                }
            }
        }
    }

    private void expandPrewar(Coordinate founding, double baseAngle) {
        var area = site.districts.get(PREWAR).area().buffer(site.m(18));
        var prepared = PreparedGeometryFactory.prepare(area);
        var locals = new ArrayList<Proposal>();
        for (Polygon parcel : polygons(intersection(area, site.safe))) {
            if (parcel.getArea() < site.m(85) * site.m(85)) continue;
            Coordinate interior = parcel.getInteriorPoint().getCoordinate();
            double bearing = interior.x < founding.x - site.m(40) ? baseAngle + .21 : baseAngle - .31;
            expandPatch(parcel, prepared, bearing, 115, 180, .021, .016, 2, true, locals);
        }
        queue.addAll(locals);
    }

    private void expandRetail(double angle) {
        var area = site.districts.get(RETAIL).area().buffer(site.m(18));
        Geometry dryArea = multiPolygon(intersection(area, site.safe));
        var locals = new ArrayList<Proposal>();
        expandPatch(dryArea, PreparedGeometryFactory.prepare(area), angle, 155, 120, 0, 0, 1, false, locals);
        queue.addAll(locals);
    }

    private void expandPatch(Geometry dryArea, PreparedGeometry zone, double angle, double spacing, double cross,
                             double turn, double curve, int collectorEvery, boolean crossCollectors,
                             List<Proposal> locals) {
        var dry = PreparedGeometryFactory.prepare(dryArea);
        sweepRays(dryArea, dry, angle, site.m(spacing), site.m(cross), sep -> sep * .54, (family, lineIndex, axis, segment) -> {
            if (segment.getLength() <= site.m(85)) return;
            Coordinate middle = segment.getCentroid().getCoordinate();
            if (!site.dry(middle)) return;
            boolean isCollector = collectorEvery > 0 && (family == 0 || crossCollectors) && lineIndex % collectorEvery == 0;
            RoadClass type = isCollector ? RoadClass.COLLECTOR : RoadClass.LOCAL;
            addOppositeProposals(type == RoadClass.COLLECTOR ? queue : locals,
                    middle, axis + turn, segment.getLength() * .56, type, zone, curve);
        });
    }

    @FunctionalInterface
    private interface RayVisitor {
        void visit(int family, int lineIndex, double axis, LineString segment);
    }

    private void sweepRays(Geometry area, PreparedGeometry dry, double baseAngle,
                           double firstSpacing, double secondSpacing, DoubleUnaryOperator startOffset,
                           RayVisitor visitor) {
        var bounds = area.getEnvelopeInternal();
        Coordinate centre = bounds.centre();
        double diagonal = Math.hypot(bounds.getWidth(), bounds.getHeight());
        for (int family = 0; family < 2; family++) {
            double axis = baseAngle + family * Math.PI / 2;
            double separation = family == 0 ? firstSpacing : secondSpacing;
            double offset = -diagonal / 2 + startOffset.applyAsDouble(separation);
            for (int lineIndex = 0; offset < diagonal / 2; offset += separation, lineIndex++) {
                var ray = StreetPatterns.axis(move(centre, axis + Math.PI / 2, offset), axis, diagonal);
                for (LineString segment : site.clip(ray, area, dry)) {
                    visitor.visit(family, lineIndex, axis, segment);
                }
            }
        }
    }

    private static void addOppositeProposals(Collection<Proposal> target, Coordinate seed, double heading,
                                             double distance, RoadClass type, PreparedGeometry zone, double curve) {
        target.add(new Proposal(seed, heading, distance, type, zone, curve));
        target.add(new Proposal(seed, heading + Math.PI, distance, type, zone, -curve));
    }

    private void runEra() {
        while (!queue.isEmpty()) {
            Proposal proposal = queue.removeFirst();
            if (!site.dry(proposal.from())) continue;
            List<Coordinate> path = grow(proposal);
            if (path.size() > 1) network.add(proposal.type(), line(path.toArray(Coordinate[]::new)));
        }
    }

    private List<Coordinate> grow(Proposal proposal) {
        var path = new ArrayList<Coordinate>();
        Coordinate from = proposal.from();
        path.add(from);
        double heading = proposal.angle(), remaining = proposal.distance();
        while (remaining >= site.m(18)) {
            double step = Math.min(remaining, site.m(proposal.type() == RoadClass.LOCAL ? 82 : 119));
            Coordinate next = move(from, heading, step);
            if (!valid(from, next, proposal.zone()) && (next = adjustedEnd(from, heading, step, proposal.zone())) == null) break;
            Coordinate crossing = inherited == null ? null : inheritedJunction(from, next);
            if (crossing != null) { path.add(crossing); break; }
            Coordinate snap = network.visibleTarget(next, site.m(16));
            boolean meetsStreet = snap != null && valid(from, snap, proposal.zone());
            if (meetsStreet) next = snap;
            double traveled = from.distance(next);
            if (traveled < site.m(5)) break;
            path.add(next);
            if (meetsStreet && proposal.type() == RoadClass.LOCAL && path.size() > 3) break;
            heading = Math.atan2(next.y - from.y, next.x - from.x) + proposal.curve();
            from = next;
            remaining -= traveled;
        }
        return path;
    }

    private Coordinate inheritedJunction(Coordinate from, Coordinate to) {
        LineString segment = line(from, to);
        if (!inherited.intersects(segment)) return null;
        Coordinate closest = null;
        double best = from.distance(to) + site.m(.01);
        for (Coordinate at : intersection(segment, inherited.getGeometry()).getCoordinates()) {
            double d = from.distance(at);
            if (d > site.m(.01) && d < best) { closest = at; best = d; }
        }
        return closest;
    }

    private Coordinate adjustedEnd(Coordinate from, double heading, double step, PreparedGeometry zone) {
        var shore = site.shore(from);
        if (shore.distance() < site.m(135)) {
            Coordinate along = move(from, heading + Math.IEEEremainder(shore.angle() - heading, Math.PI), step * .67);
            if (valid(from, along, zone)) return along;
        }
        for (double delta : new double[]{0, .31, -.31, .56, -.56}) {
            for (double fraction : new double[]{.75, .49, .28}) {
                Coordinate attempt = move(from, heading + delta, step * fraction);
                if (valid(from, attempt, zone)) return attempt;
            }
        }
        for (var part : site.clip(line(from, move(from, heading, step)), site.safe, site.prepared)) {
            Coordinate end = part.getCoordinateN(part.getNumPoints() - 1);
            if (part.getCoordinateN(0).equals2D(from) && site.outlet(end) && valid(from, end, zone)) return end;
        }
        return null;
    }

    private boolean valid(Coordinate from, Coordinate to, PreparedGeometry zone) {
        return site.dry(from, to) && (zone == site.prepared || zone.covers(line(from, to)));
    }

    static List<Road> branchSuburbs(SketchSite site, List<Road> streets, boolean repair) {
        var nearby = new STRtree();
        Map<Coordinate, List<Road>> junctions = new LinkedHashMap<>();
        for (Road road : streets) {
            nearby.insert(road.path().getEnvelopeInternal(), road);
            junctions.computeIfAbsent(road.start(), key -> new ArrayList<>()).add(road);
            junctions.computeIfAbsent(road.end(), key -> new ArrayList<>()).add(road);
        }
        var branches = new ArrayList<Road>();
        var placement = repair ? new StreetPlacement(site, streets) : null;
        for (var junction : junctions.entrySet()) {
            Coordinate at = junction.getKey();
            List<Road> legs = junction.getValue();
            if (legs.size() != 3 || !site.postwar(at) || legs.stream().anyMatch(r -> r.type() != RoadClass.LOCAL)) continue;
            double[] headings = legs.stream().mapToDouble(r -> outwardBearing(r, at, site.m(15))).toArray();
            for (int i = 0; i < 3; i++) {
                if (Math.abs(Math.IEEEremainder(headings[(i + 1) % 3] - headings[(i + 2) % 3], 2 * Math.PI)) > 2.6
                        && addBranch(site, nearby, branches, placement, at, headings[i] + Math.PI, site.m(67))) break;
            }
        }
        for (Road road : streets) {
            double length = road.path().getLength();
            if (road.type() != RoadClass.LOCAL || length < site.m(112)) continue;
            var along = new LengthIndexedLine(road.path());
            for (double station = site.m(59); station < length - site.m(52); station += site.m(230)) {
                Coordinate start = along.extractPoint(station);
                if (!site.postwar(start)) continue;
                var before = along.extractPoint(station - site.m(12));
                double heading = Math.atan2(start.y - before.y, start.x - before.x), depth = Math.min(site.m(95), length * .48);
                if (!addBranch(site, nearby, branches, placement, start, heading + 1.2, depth)
                        && !addBranch(site, nearby, branches, placement, start, heading - 1.2, depth)
                        && !addBranch(site, nearby, branches, placement, start, heading + 1.2, depth * .76)) {
                    addBranch(site, nearby, branches, placement, start, heading - 1.2, depth * .76);
                }
            }
        }
        var result = new ArrayList<>(streets);
        result.addAll(branches);
        return result;
    }

    private static double outwardBearing(Road road, Coordinate at, double distance) {
        var along = new LengthIndexedLine(road.path());
        Coordinate next = along.extractPoint(at.equals2D(road.start()) ? distance : along.getEndIndex() - distance);
        return Math.atan2(next.y - at.y, next.x - at.x);
    }

    private static boolean addBranch(SketchSite site, STRtree nearby, List<Road> branches, StreetPlacement placement,
                                     Coordinate start, double heading, double depth) {
        var mid = move(start, heading, depth * .55);
        var end = move(mid, heading + .37, depth * .45);
        if (!site.postwar(end) || !site.dry(start, mid) || !site.dry(mid, end)) return false;
        var path = line(start, mid, end);
        var frontage = line(mid, end);
        var search = new Envelope(path.getEnvelopeInternal());
        search.expandBy(site.m(43));
        for (Object item : nearby.query(search)) {
            Road other = (Road) item;
            if (other.path().isWithinDistance(frontage, site.m(29)) || other.path().crosses(path)) return false;
        }
        if (branches.stream().anyMatch(b -> b.path().isWithinDistance(path, site.m(43)))) return false;
        var branch = new Road(path, RoadClass.LOCAL, false);
        return placement == null ? branches.add(branch) : placement.place(List.of(branch), branches);
    }

    static List<Road> removeWedges(SketchSite site, List<Road> streets) {
        var result = new ArrayList<>(streets);
        double grid = site.shore(site.centre(DENSE)).angle();
        var bank = new IndexedFacetDistance(site.water);
        for (int pass = 0; pass < 3; pass++) {
            var polygonizer = new Polygonizer();
            var index = new STRtree();
            for (Road road : result) { polygonizer.add(road.path()); index.insert(road.path().getEnvelopeInternal(), road); }
            var removed = new HashSet<Road>();
            for (Object face : polygonizer.getPolygons()) {
                Polygon block = (Polygon) face;
                double width = 2 * block.getArea() / block.getLength();
                if (width >= site.m(15) || (width >= site.m(12) && !bank.isWithinDistance(block.getInteriorPoint(), site.m(66)))) continue;
                var boundary = PreparedGeometryFactory.prepare(block.getBoundary());
                var sides = new ArrayList<Road>();
                index.query(block.getEnvelopeInternal(), item -> { if (boundary.covers(((Road) item).path())) sides.add((Road) item); });
                if (sides.stream().anyMatch(removed::contains)) continue;
                sides.stream().filter(r -> !r.bridge() && (r.type() != RoadClass.ARTERIAL || block.getArea() < site.m(45) * site.m(45)))
                        .max(Comparator.comparingDouble(r -> removalPriority(site, grid, r))).ifPresent(removed::add);
            }
            if (removed.isEmpty()) break;
            result.removeAll(removed);
        }
        return result;
    }

    private static double removalPriority(SketchSite site, double grid, Road road) {
        double heading = Math.atan2(road.end().y - road.start().y, road.end().x - road.start().x);
        boolean axis = Math.abs(Math.IEEEremainder(heading - grid, Math.PI / 2)) < .1;
        double weight = switch (road.type()) { case LOCAL -> 1; case COLLECTOR -> .65; case ARTERIAL -> .15; };
        return Math.min(road.path().getLength(), site.m(150)) * weight * (axis ? .45 : 1);
    }
}
