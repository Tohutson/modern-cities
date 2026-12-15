package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.noding.NodedSegmentString;
import org.locationtech.jts.noding.SegmentString;
import org.locationtech.jts.noding.snapround.SnapRoundingNoder;
import org.locationtech.jts.operation.distance.DistanceOp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.moderncities.bakeoff.SketchSite.GEOMETRY;
import static dev.moderncities.bakeoff.SketchSite.line;

final class SketchNetwork {
    enum RoadClass { ARTERIAL, COLLECTOR, LOCAL }

    record Road(LineString path, RoadClass type, boolean bridge) {
        Coordinate start() { return path.getCoordinateN(0); }
        Coordinate end() { return path.getCoordinateN(path.getNumPoints() - 1); }
    }

    final SketchSite site;
    final List<Road> roads = new ArrayList<>();
    private final boolean finalRound;
    private final boolean grown;
    final boolean repair;
    private final StreetPlacement placement;
    private boolean repairedFoundingStreets;
    private double prunedMetres;
    private double disconnectedMetres;

    record FinishAudit(double prunedMetres, double disconnectedMetres) {}

    FinishAudit finishAudit() {
        return new FinishAudit(prunedMetres, disconnectedMetres);
    }

    SketchNetwork(SketchSite site, boolean finalRound, boolean grown, boolean repair) {
        this.site = site;
        this.finalRound = finalRound;
        this.grown = grown;
        this.repair = repair;
        placement = repair ? new StreetPlacement(site, roads) : null;
    }

    void add(RoadClass type, Coordinate... coordinates) {
        add(type, line(coordinates));
    }

    void add(RoadClass type, LineString path) {
        addClipped(type, site.clip(path, site.safe, site.prepared));
    }

    private void addClipped(RoadClass type, List<LineString> paths) {
        for (LineString path : paths) {
            if (path.getLength() >= site.m(18)) {
                place(List.of(new Road(path, type, false)));
            }
        }
    }

    boolean place(List<Road> proposal) {
        return place(proposal, placement, roads);
    }

    private boolean place(List<Road> proposal, StreetPlacement targetPlacement, List<Road> targetRoads) {
        return targetPlacement == null ? targetRoads.addAll(proposal) : targetPlacement.place(proposal, targetRoads);
    }

    void waterfront() {
        for (LineString path : site.waterfront()) {
            if (path.getLength() > site.m(75)) {
                var strip = site.districts.get(SketchSite.RETAIL).area();
                RoadClass type = strip.distance(path) < site.m(20) ? RoadClass.ARTERIAL : RoadClass.COLLECTOR;
                add(type, path);
            }
        }
    }

    void bridges() {
        var router = new LandLinks(site, finalRound ? 12 : 32);
        int used = 0;
        for (SketchSite.Bridge bridge : site.bridges) {
            if (used >= site.bridgeBudget) {
                break;
            }
            Coordinate first = bridge.axis().getCoordinateN(0);
            Coordinate second = bridge.axis().getCoordinateN(bridge.axis().getNumPoints() - 1);
            if (repair) {
                var crossing = new Road(bridge.axis(), RoadClass.ARTERIAL, true);
                roads.add(crossing);
                placement.record(crossing);
                fitApproach(first, bridge.first(), router);
                fitApproach(second, bridge.second(), router);
                used++;
                continue;
            }
            List<Road> firstLinks = approach(first, bridge.first(), router);
            List<Road> secondLinks = approach(second, bridge.second(), router);
            if (firstLinks == null || secondLinks == null) {
                continue;
            }
            var crossing = new Road(bridge.axis(), RoadClass.ARTERIAL, true);
            roads.add(crossing);
            place(firstLinks);
            place(secondLinks);
            used++;
        }
    }

    private void fitApproach(Coordinate tip, Polygon parcel, LandLinks router) {
        fitApproach(tip, parcel, router, placement, roads, true);
    }

    private void fitApproach(Coordinate tip, Polygon parcel, LandLinks router,
                             StreetPlacement targetPlacement, List<Road> targetRoads, boolean fallbackAllRoads) {
        var point = GEOMETRY.createPoint(tip);
        var targets = new ArrayList<Coordinate>();
        for (Road road : targetRoads) {
            if (road.bridge() || road.path().getEnvelopeInternal().distance(point.getEnvelopeInternal()) > site.m(330)) continue;
            targets.add(DistanceOp.nearestPoints(point, road.path())[1]);
            targets.add(road.start());
            targets.add(road.end());
        }
        targets.sort(Comparator.comparingDouble(tip::distance).thenComparing(Comparator.naturalOrder()));
        for (Coordinate target : targets) {
            double length = tip.distance(target);
            if (length < site.m(.005)) return;
            if (length > site.m(330)) break;
            if (site.dry(tip, target) && place(List.of(new Road(line(tip, target), RoadClass.ARTERIAL, false)),
                    targetPlacement, targetRoads)) return;
        }
        List<Road> inParcel = targetRoads.stream().filter(r -> !r.bridge() && parcel.intersects(r.path())).toList();
        if (inParcel.isEmpty() && fallbackAllRoads) {
            inParcel = targetRoads.stream().filter(r -> !r.bridge()).toList();
        }
        if (inParcel.isEmpty()) return;
        Road link = router.connect(router.entrances(tip), router.entrances(inParcel),
                Math.max(site.m(repairedFoundingStreets ? 1100 : 600), site.radius));
        if (link != null) {
            for (RoadClass type : new RoadClass[]{RoadClass.ARTERIAL, RoadClass.COLLECTOR, RoadClass.LOCAL}) {
                if (place(List.of(new Road(link.path(), type, false)), targetPlacement, targetRoads)) return;
            }
        }
        // Snap directly to existing in-parcel junctions/endpoints within 160 m so at.distance(there) < 0.005 avoids tooClose().
        List<Coordinate> junctions = parcelJunctions(tip, inParcel, site.m(160));
        for (Coordinate target : junctions) {
            if (tip.distance(target) < site.m(.005)) return;
            if (site.dry(tip, target)) {
                var path = line(tip, target);
                for (RoadClass type : new RoadClass[]{RoadClass.ARTERIAL, RoadClass.COLLECTOR, RoadClass.LOCAL}) {
                    if (place(List.of(new Road(path, type, false)), targetPlacement, targetRoads)) return;
                }
            }
        }
        // Final fallback: connect directly to the nearest dry road point in the parcel/network.
        var fallback = new ArrayList<Coordinate>();
        for (Road road : inParcel) {
            fallback.add(DistanceOp.nearestPoints(point, road.path())[1]);
        }
        fallback.sort(Comparator.comparingDouble(tip::distance).thenComparing(Comparator.naturalOrder()));
        for (Coordinate target : fallback) {
            if (tip.distance(target) < site.m(.005)) return;
            if (site.dry(tip, target)) {
                var path = line(tip, target);
                for (RoadClass type : new RoadClass[]{RoadClass.ARTERIAL, RoadClass.COLLECTOR, RoadClass.LOCAL}) {
                    if (place(List.of(new Road(path, type, false)), targetPlacement, targetRoads)) return;
                }
            }
        }
        // Last resort in repair mode: force a dry connector so the bridge never becomes a dangling stub.
        if (repair) {
            var emergency = new ArrayList<Coordinate>(junctions);
            emergency.addAll(fallback);
            emergency.sort(Comparator.comparingDouble(tip::distance).thenComparing(Comparator.naturalOrder()));
            for (Coordinate target : emergency) {
                if (tip.distance(target) < site.m(.005)) return;
                if (site.dry(tip, target)) {
                    var connector = new Road(line(tip, target), RoadClass.LOCAL, false);
                    targetRoads.add(connector);
                    if (targetPlacement != null) targetPlacement.record(connector);
                    return;
                }
            }
        }
    }

    private List<Coordinate> parcelJunctions(Coordinate tip, List<Road> inParcel, double maxDistance) {
        var point = GEOMETRY.createPoint(tip);
        List<Road> near = inParcel.stream()
                .filter(r -> r.path().getEnvelopeInternal().distance(point.getEnvelopeInternal()) <= maxDistance)
                .toList();
        var seen = new ArrayList<Coordinate>();
        for (int i = 0; i < near.size(); i++) {
            Road a = near.get(i);
            addUnique(seen, a.start(), tip, maxDistance);
            addUnique(seen, a.end(), tip, maxDistance);
            for (int j = i + 1; j < near.size(); j++) {
                Road b = near.get(j);
                if (!a.path().getEnvelopeInternal().intersects(b.path().getEnvelopeInternal())) continue;
                for (Coordinate at : SketchSite.intersection(a.path(), b.path()).getCoordinates()) {
                    addUnique(seen, at, tip, maxDistance);
                }
            }
        }
        seen.sort(Comparator.comparingDouble(tip::distance).thenComparing(Comparator.naturalOrder()));
        return seen;
    }

    private void addUnique(List<Coordinate> seen, Coordinate candidate, Coordinate tip, double maxDistance) {
        if (tip.distance(candidate) > maxDistance) return;
        for (Coordinate existing : seen) {
            if (existing.distance(candidate) < site.m(.005)) return;
        }
        seen.add(candidate);
    }

    private List<Road> approach(Coordinate tip, Polygon parcel, LandLinks router) {
        Coordinate target = visibleTarget(tip, site.m(330));
        if (target != null) {
            return tip.equals2D(target) ? List.of() : List.of(new Road(line(tip, target), RoadClass.ARTERIAL, false));
        }
        List<Road> inParcel = roads.stream().filter(r -> !r.bridge() && parcel.intersects(r.path())).toList();
        Road link = router.connect(router.entrances(tip), router.entrances(inParcel), site.m(repairedFoundingStreets ? 1100 : 600));
        return link == null ? null : List.of(new Road(link.path(), RoadClass.ARTERIAL, false));
    }

    Coordinate visibleTarget(Coordinate from, double limit) {
        return visibleTarget(from, limit, roads, null, false);
    }

    private Coordinate visibleTarget(Coordinate from, double limit, List<Road> choices, Road excluded,
                                     boolean crossOnly) {
        var point = GEOMETRY.createPoint(from);
        if (grown && crossOnly) {
            record Target(Coordinate point, double distance) {}
            var targets = new ArrayList<Target>();
            for (Road road : choices) {
                if (road == excluded || road.bridge()
                        || road.path().getEnvelopeInternal().distance(point.getEnvelopeInternal()) >= limit) {
                    continue;
                }
                Coordinate near = DistanceOp.nearestPoints(point, road.path())[1];
                double distance = from.distance(near);
                if (distance >= site.m(.01) && distance < limit) {
                    targets.add(new Target(near, distance));
                }
            }
            targets.sort(Comparator.comparingDouble(Target::distance));
            for (Target candidate : targets) {
                Coordinate near = candidate.point();
                if (site.dry(from, near)
                        && line(from, near).intersection(excluded.path()).getLength() <= site.m(.01)) {
                    return near;
                }
            }
            return null;
        }
        Coordinate target = null;
        double best = limit;
        for (Road road : choices) {
            if (road == excluded || road.bridge() || road.path().getEnvelopeInternal().distance(point.getEnvelopeInternal()) > best) {
                continue;
            }
            Coordinate near = DistanceOp.nearestPoints(point, road.path())[1];
            double distance = from.distance(near);
            if (distance < site.m(0.01)) {
                if (!crossOnly && excluded == null) {
                    return new Coordinate(from);
                }
                continue;
            }
            if (distance < best && site.dry(from, near)) {
                if (crossOnly) {
                    LineString connector = line(from, near);
                    if (connector.intersection(excluded.path()).getLength() > site.m(0.01)) {
                        continue;
                    }
                }
                target = near;
                best = distance;
            }
        }
        return target;
    }

    void closeFoundingStreets() {
        repairedFoundingStreets = true;
        var streetwork = node(roads);
        var ties = new ArrayList<Road>();
        var index = new STRtree();
        if (grown) {
            streetwork.forEach(road -> index.insert(road.path().getEnvelopeInternal(), road));
        }
        for (var entry : adjacency(streetwork).entrySet()) {
            Coordinate end = entry.getKey();
            if (entry.getValue().size() != 1 || site.outlet(end)) {
                continue;
            }
            Road road = entry.getValue().getFirst();
            var candidates = new ArrayList<Road>();
            if (grown) {
                var search = new Envelope(end);
                search.expandBy(site.m(105));
                index.query(search, item -> candidates.add((Road) item));
            } else {
                candidates.addAll(streetwork);
            }
            Coordinate target = visibleTarget(end, site.m(105), candidates, road, true);
            if (target == null || target.distance(road.start()) < site.m(.01)
                    || target.distance(road.end()) < site.m(.01)) {
                continue;
            }
            var tie = line(end, target);
            if (tie.getLength() >= site.m(18)) {
                ties.add(new Road(tie, road.type() == RoadClass.ARTERIAL ? RoadClass.COLLECTOR : road.type(), false));
            }
        }
        if (repair) ties.forEach(tie -> place(List.of(tie)));
        else roads.addAll(ties);
    }

    List<Road> finish() {
        List<Road> noded = stitch(node(roads));
        Map<Coordinate, List<Road>> incident = adjacency(noded);
        STRtree index = new STRtree();
        for (Road road : noded) {
            index.insert(road.path().getEnvelopeInternal(), road);
        }
        List<Road> adjusted = new ArrayList<>(noded);
        var endPlacement = repair ? new StreetPlacement(site, noded) : null;
        for (var entry : incident.entrySet()) {
            Coordinate p = entry.getKey();
            if (entry.getValue().size() != 1 || site.outlet(p)) {
                continue;
            }
            Road road = entry.getValue().getFirst();
            Envelope search = new Envelope(p);
            search.expandBy(site.m(18));
            List<Road> near = new ArrayList<>();
            index.query(search, item -> near.add((Road) item));
            Coordinate target = visibleTarget(p, site.m(18), near, road, true);
            if (target != null) {
                var connection = new Road(line(p, target), road.type(), false);
                if (endPlacement == null) adjusted.add(connection);
                else endPlacement.place(List.of(connection), adjusted);
            }
        }

        List<Road> snapped = node(adjusted);
        if (finalRound) {
            List<Road> cleaned = clean(snapped);
            if (cleaned.isEmpty()) {
                return List.of();
            }
            // Give a planned crossing's approaches a chance to grow together before
            // discarding any component. A newly landed road may start as an island.
            var connected = repair ? cleaned : connectedPart(cleaned);
            snapped = node(grown ? CoverageStreets.fill(site, connected, repair) : FinalRound.fillGaps(site, connected));
            if (repair) snapped = stitch(snapped);
            if (grown) {
                snapped = node(GrownHistory.branchSuburbs(site, GrownHistory.removeWedges(site, snapped), repair));
            } else {
                snapped = FinalRound.removeSlivers(site, snapped);
            }
        }
        List<Road> cleaned = clean(snapped);
        return cleaned.isEmpty() ? List.of() : merge(connectedPart(cleaned));
    }

    private List<Road> connectedPart(List<Road> roads) {
        var connected = components(roads).getFirst();
        disconnectedMetres += (mileage(roads) - mileage(connected)) / site.m(1);
        return connected;
    }

    private List<Road> clean(List<Road> snapped) {
        Set<Road> surviving = new HashSet<>(snapped);
        var incident = adjacency(snapped);
        var pending = new ArrayDeque<>(incident.keySet());
        while (!pending.isEmpty()) {
            Coordinate p = pending.removeFirst();
            List<Road> ends = incident.get(p);
            ends.removeIf(road -> !surviving.contains(road));
            if (ends.size() != 1 || site.outlet(p)) {
                continue;
            }
            Road road = ends.getFirst();
            if (repair && road.bridge()) {
                continue;
            }
            if (!site.postwar(p) || road.path().getLength() < site.m(18)) {
                surviving.remove(road);
                prunedMetres += road.path().getLength() / site.m(1);
                pending.add(road.start().equals2D(p) ? road.end() : road.start());
            }
        }
        return snapped.stream().filter(surviving::contains).toList();
    }

    static List<Road> node(List<Road> roads) {
        var segments = roads.stream().map(r -> new NodedSegmentString(r.path().getCoordinates(), r)).toList();
        var noder = new SnapRoundingNoder(new PrecisionModel(1000));
        noder.computeNodes(segments);
        Map<List<Coordinate>, Road> unique = new LinkedHashMap<>();
        for (Object item : noder.getNodedSubstrings()) {
            SegmentString segment = (SegmentString) item;
            Road original = (Road) segment.getData();
            List<Coordinate> forward = List.of(segment.getCoordinates());
            List<Coordinate> reverse = forward.reversed();
            List<Coordinate> key = forward;
            for (int i = 0; i < forward.size(); i++) {
                int order = forward.get(i).compareTo(reverse.get(i));
                if (order != 0) {
                    key = order > 0 ? reverse : forward;
                    break;
                }
            }
            LineString path = line(key.toArray(Coordinate[]::new));
            Road current = unique.get(key);
            if (path.getLength() > 0 && (current == null || original.bridge()
                    || (!current.bridge() && original.type().ordinal() < current.type().ordinal()))) {
                unique.put(key, new Road(path, original.type(), original.bridge()));
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static Map<Coordinate, List<Road>> adjacency(List<Road> roads) {
        Map<Coordinate, List<Road>> nodes = new LinkedHashMap<>();
        for (Road road : roads) {
            nodes.computeIfAbsent(road.start(), p -> new ArrayList<>()).add(road);
            nodes.computeIfAbsent(road.end(), p -> new ArrayList<>()).add(road);
        }
        return nodes;
    }

    private List<Road> stitch(List<Road> noded) {
        List<Road> expanded = new ArrayList<>(noded);
        LandLinks router = new LandLinks(site, grown ? 24 : finalRound ? 12 : 32, grown);
        var linkPlacement = repair ? new StreetPlacement(site, noded) : null;
        if (repairDanglingBridges(expanded, router, linkPlacement)) {
            expanded = node(expanded);
            if (repair) linkPlacement = new StreetPlacement(site, expanded);
        }
        List<List<Road>> parts = components(expanded);
        if (parts.size() < 2) {
            return expanded;
        }
        Map<Integer, Coordinate> main = router.entrances(parts.getFirst());
        var pending = new ArrayList<>(parts.subList(1, parts.size()));
        var entrances = new java.util.IdentityHashMap<List<Road>, Map<Integer, Coordinate>>();
        // A second pass lets a new connection bring a previously distant fragment into range.
        for (int pass = 0; pass < (finalRound ? 3 : 2) && !pending.isEmpty(); pass++) {
            var remaining = new ArrayList<List<Road>>();
            for (List<Road> part : pending) {
                boolean mainRoad = part.stream().anyMatch(
                        r -> r.type() == RoadClass.ARTERIAL || r.type() == RoadClass.COLLECTOR);
                if (!mainRoad && mileage(part) < site.m(finalRound ? 160 : 450)) {
                    continue;
                }
                Map<Integer, Coordinate> entrance = grown
                        ? entrances.computeIfAbsent(part, router::entrances) : router.entrances(part);
                double maxDistance = site.m(mainRoad ? 1150 : 325);
                if (finalRound) {
                    maxDistance = mainRoad
                            ? Math.max(site.m(1800), site.radius * 1.4)
                            : Math.max(site.m(900), site.radius * 0.65);
                }
                Road link = router.connect(entrance, main, maxDistance);
                if (link != null && !place(List.of(link), linkPlacement, expanded)) {
                    Road local = new Road(link.path(), RoadClass.LOCAL, link.bridge());
                    link = link.type() == RoadClass.COLLECTOR && place(List.of(local), linkPlacement, expanded)
                            ? local : null;
                }
                if (link == null && linkPlacement != null) {
                    link = directStitch(entrance, main, linkPlacement, expanded);
                }
                if (link != null) {
                    main.putAll(entrance);
                    main.putAll(router.entrances(List.of(link)));
                } else {
                    remaining.add(part);
                }
            }
            pending = remaining;
        }
        return node(expanded);
    }

    private boolean repairDanglingBridges(List<Road> expanded, LandLinks router, StreetPlacement linkPlacement) {
        if (site.bridges.isEmpty()) return false;
        Map<Coordinate, List<Road>> incident = adjacency(expanded);
        List<Coordinate> danglingTips = new ArrayList<>();
        for (Road road : expanded) {
            if (!road.bridge()) continue;
            for (Coordinate tip : List.of(road.start(), road.end())) {
                if (!site.outlet(tip) && incident.getOrDefault(tip, List.of()).size() == 1) {
                    danglingTips.add(tip);
                }
            }
        }
        if (danglingTips.isEmpty()) return false;
        int before = expanded.size();
        for (Coordinate tip : danglingTips) {
            Polygon parcel = nearestBridgeParcel(tip);
            if (parcel != null) {
                fitApproach(tip, parcel, router, linkPlacement, expanded, false);
            }
        }
        return expanded.size() > before;
    }

    private Polygon nearestBridgeParcel(Coordinate tip) {
        var point = GEOMETRY.createPoint(tip);
        Polygon best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (SketchSite.Bridge bridge : site.bridges) {
            for (Polygon parcel : List.of(bridge.first(), bridge.second())) {
                double distance = parcel.distance(point);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = parcel;
                }
            }
        }
        return best;
    }

    private Road directStitch(Map<Integer, Coordinate> entrance, Map<Integer, Coordinate> main,
                              StreetPlacement placement, List<Road> expanded) {
        record Connection(Coordinate first, Coordinate second, double length) {}
        var options = new ArrayList<Connection>();
        double reach = site.m(190);
        var index = new STRtree();
        main.values().forEach(point -> index.insert(new Envelope(point), point));
        for (Coordinate first : entrance.values()) {
            var bounds = new Envelope(first);
            bounds.expandBy(reach);
            for (Object item : index.query(bounds)) {
                var second = (Coordinate) item;
                double length = first.distance(second);
                if (length >= site.m(18) && length <= reach) options.add(new Connection(first, second, length));
            }
        }
        options.sort(Comparator.comparingDouble(Connection::length)
                .thenComparing(Connection::first).thenComparing(Connection::second));
        for (Connection candidate : options) {
            if (!site.dry(candidate.first(), candidate.second())) continue;
            var tie = new Road(line(candidate.first(), candidate.second()), RoadClass.LOCAL, false);
            if (placement.place(List.of(tie), expanded)) return tie;
        }
        return null;
    }

    private static double mileage(List<Road> roads) {
        return roads.stream().mapToDouble(r -> r.path().getLength()).sum();
    }

    private static List<List<Road>> components(List<Road> roads) {
        var adjacency = adjacency(roads);
        Set<Road> seen = new HashSet<>();
        List<List<Road>> result = new ArrayList<>();
        for (Road road : roads) {
            if (!seen.add(road)) {
                continue;
            }
            List<Road> component = new ArrayList<>();
            var queue = new ArrayDeque<Road>();
            queue.add(road);
            while (!queue.isEmpty()) {
                Road edge = queue.removeFirst();
                component.add(edge);
                for (Coordinate end : List.of(edge.start(), edge.end())) {
                    for (Road next : adjacency.get(end)) {
                        if (seen.add(next)) {
                            queue.add(next);
                        }
                    }
                }
            }
            result.add(component);
        }
        result.sort(Comparator.comparingDouble(SketchNetwork::mileage).reversed());
        return result;
    }

    private List<Road> merge(List<Road> ready) {
        var adjacent = adjacency(ready);
        Set<Road> visited = new HashSet<>();
        List<Road> result = new ArrayList<>();
        for (var node : adjacent.entrySet()) {
            for (Road road : node.getValue()) {
                if (stop(node.getKey(), road, adjacent) && !visited.contains(road)) {
                    addChain(result, chain(node.getKey(), road, adjacent, visited));
                }
            }
        }
        for (Road road : ready) {
            if (!visited.contains(road)) {
                addChain(result, chain(road.start(), road, adjacent, visited));
            }
        }
        return result;
    }

    private void addChain(List<Road> result, Road road) {
        double chord = road.start().distance(road.end());
        double length = road.path().getLength();
        if (road.bridge() || chord >= site.m(18) || length <= 1.5 * chord) {
            result.add(road);
            return;
        }
        // A loop or a hairpin needs two graph links to preserve a meaningful street chord.
        var indexed = new LengthIndexedLine(road.path());
        result.add(new Road((LineString) indexed.extractLine(0, length/2), road.type(), false));
        result.add(new Road((LineString) indexed.extractLine(length/2, length), road.type(), false));
    }

    private Road chain(Coordinate start, Road root, Map<Coordinate, List<Road>> adjacent, Set<Road> visited) {
        Coordinate node = start;
        Road road = root;
        var points = new ArrayList<Coordinate>();
        while (visited.add(road)) {
            List<Coordinate> part = List.of(road.path().getCoordinates());
            if (!road.start().equals2D(node)) {
                part = part.reversed();
            }
            points.addAll(points.isEmpty() ? part : part.subList(1, part.size()));
            node = points.getLast();
            if (stop(node, road, adjacent)) {
                break;
            }
            var options = adjacent.get(node);
            road = options.getFirst() == road ? options.getLast() : options.getFirst();
        }
        return new Road(line(points.toArray(Coordinate[]::new)), root.type(), root.bridge());
    }

    private boolean stop(Coordinate node, Road road, Map<Coordinate, List<Road>> adjacent) {
        List<Road> ends = adjacent.get(node);
        return site.outlet(node) || ends.size() != 2 || ends.stream().anyMatch(other ->
                other.type() != road.type() || other.bridge() != road.bridge());
    }
}
