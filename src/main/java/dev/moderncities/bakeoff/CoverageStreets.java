package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.quadtree.Quadtree;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Set;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.line;

/** Extends the connected grown network at under-served points on buildable land. */
final class CoverageStreets {
    private record Street(Road road, LengthIndexedLine linear, int order) {}
    private record Tie(Street street, double station, Coordinate point, double distance) {}
    private record Gap(Coordinate point, double distance) {}

    private final SketchSite site;
    private final LandLinks router;
    private final Quadtree index = new Quadtree();
    private final Set<Coordinate> attempted = new HashSet<>();
    private final List<Road> roads = new ArrayList<>();
    private final StreetPlacement placement;

    private CoverageStreets(SketchSite site, List<Road> initial, boolean repair) {
        this.site = site;
        router = new LandLinks(site, 20, true);
        initial.forEach(this::add);
        placement = repair ? new StreetPlacement(site, initial) : null;
    }

    static List<Road> fill(SketchSite site, List<Road> initial, boolean repair) {
        var fill = new CoverageStreets(site, initial, repair);
        fill.grow();
        return fill.roads;
    }

    private boolean place(Road... proposed) {
        if (placement != null && !placement.admit(List.of(proposed))) return false;
        for (Road road : proposed) add(road);
        return true;
    }

    private void add(Road road) {
        if (!road.bridge()) {
            index.insert(road.path().getEnvelopeInternal(),
                    new Street(road, new LengthIndexedLine(road.path()), roads.size()));
        }
        roads.add(road);
    }

    private void grow() {
        var stations = new ArrayList<Coordinate>();
        double pitch = site.m(49);
        int count = (int) (site.radius / pitch);
        for (int row = -count; row <= count; row++) {
            for (int col = -count; col <= count; col++) {
                var point = new Coordinate(col * pitch + (row & 1) * pitch / 2, row * pitch);
                if (site.dry(point)) {
                    stations.add(point);
                }
            }
        }
        double reach = site.m(72);
        for (int pass = 0; pass < 8; pass++) {
            int previous = roads.size();
            var gaps = new ArrayList<Gap>();
            for (Coordinate point : stations) {
                if (!attempted.contains(point) && !served(point, reach)) {
                    List<Tie> ties = nearby(point, site.m(560));
                    if (!ties.isEmpty()) {
                        gaps.add(new Gap(point, ties.getFirst().distance));
                    }
                }
            }
            // Extend outward along the existing fabric. Newly served stations are skipped below.
            gaps.sort(Comparator.comparingDouble(Gap::distance));
            for (Gap gap : gaps) {
                Coordinate point = gap.point;
                if (!served(point, reach)) {
                    boolean route = pass > 0 && !served(point, site.m(105));
                    if (connect(point, route) || pass >= 2 || served(point, reach)) {
                        attempted.add(point);
                    }
                }
            }
            if (previous == roads.size()) {
                break;
            }
        }
    }

    private boolean served(Coordinate point, double reach) {
        var search = new Envelope(point);
        search.expandBy(reach);
        for (Object item : index.query(search)) {
            Street street = (Street) item;
            if (street.road.path().getEnvelopeInternal().intersects(search)
                    && street.linear.extractPoint(street.linear.project(point)).distance(point) < reach) {
                return true;
            }
        }
        return false;
    }

    private List<Tie> nearby(Coordinate point, double reach) {
        var origin = new Envelope(point);
        var search = new Envelope(origin);
        search.expandBy(reach);
        var ties = new ArrayList<Tie>();
        index.query(search, value -> {
            Street street = (Street) value;
            if (street.road.path().getEnvelopeInternal().distance(origin) >= reach) {
                return;
            }
            double station = street.linear.project(point);
            Coordinate near = street.linear.extractPoint(station);
            double distance = near.distance(point);
            if (distance < reach) {
                ties.add(new Tie(street, station, near, distance));
            }
        });
        ties.sort(Comparator.comparingDouble(Tie::distance).thenComparingInt(tie -> tie.street.order));
        return ties;
    }

    private boolean connect(Coordinate point, boolean route) {
        double reach = site.m(560);
        List<Tie> nearby = nearby(point, reach);
        if (placement != null) {
            return connectFitted(point, nearby, reach) || route && pocket(point, nearby);
        }
        Coordinate first = null;
        double heading = 0;
        for (int i = 0; i < Math.min(nearby.size(), 14); i++) {
            Tie tie = nearby.get(i);
            for (double offset : new double[]{0, site.m(52), -site.m(52)}) {
                Coordinate end = offset == 0 ? tie.point : tie.street.linear.extractPoint(tie.station + offset);
                if (end.distance(point) > reach) {
                    continue;
                }
                double direction = Math.atan2(end.y - point.y, end.x - point.x);
                if (first == null) {
                    if (site.dry(point, end)) {
                        first = end;
                        heading = direction;
                    }
                } else if (Math.abs(Math.IEEEremainder(direction - heading, 2 * Math.PI)) >= .68
                        && first.distance(end) >= site.m(74) && site.dry(point, end)) {
                    if (place(new Road(line(first, point, end), RoadClass.LOCAL, false))) return true;
                }
            }
        }
        if (first == null) {
            return route && pocket(point, nearby);
        }
        if (site.postwar(point) && first.distance(point) <= site.m(240)) {
            Coordinate mid = SketchSite.move(first, heading + Math.PI + .18, first.distance(point) * .51);
            var path = line(first, mid, point);
            if (site.dry(first, mid) && site.dry(mid, point)) {
                if (place(new Road(path, RoadClass.LOCAL, false))) return true;
            }
        }
        return route && pocket(point, nearby);
    }

    private boolean connectFitted(Coordinate point, List<Tie> nearby, double reach) {
        var ends = new ArrayList<Coordinate>();
        for (int i = 0; i < Math.min(nearby.size(), 14); i++) {
            Tie tie = nearby.get(i);
            for (double offset : new double[]{0, site.m(60), -site.m(60)}) {
                Coordinate end = tie.street.linear.extractPoint(tie.station + offset);
                if (end.distance(point) <= reach && !ends.contains(end) && site.dry(point, end)) {
                    ends.add(end);
                }
            }
        }
        ends.sort(Comparator.comparingDouble(point::distance));
        for (int i = 0; i < Math.min(ends.size(), 8); i++) {
            Coordinate first = ends.get(i);
            double heading = Math.atan2(first.y - point.y, first.x - point.x);
            for (int j = i + 1; j < Math.min(ends.size(), 18); j++) {
                Coordinate second = ends.get(j);
                double direction = Math.atan2(second.y - point.y, second.x - point.x);
                if (first.distance(second) >= site.m(74)
                        && Math.abs(Math.IEEEremainder(direction - heading, 2 * Math.PI)) >= .68
                        && place(new Road(line(first, point, second), RoadClass.LOCAL, false))) return true;
            }
        }
        if (!site.postwar(point)) return false;
        for (Coordinate first : ends) {
            double length = first.distance(point);
            if (length > site.m(240)) break;
            double heading = Math.atan2(point.y - first.y, point.x - first.x);
            Coordinate mid = SketchSite.move(first, heading + .18, length * .51);
            if (place(new Road(line(first, mid, point), RoadClass.LOCAL, false))) return true;
        }
        return false;
    }

    private boolean pocket(Coordinate point, List<Tie> ties) {
        var entrances = new LinkedHashMap<Integer, Coordinate>();
        for (int i = 0; i < Math.min(8, ties.size()); i++) {
            Tie tie = ties.get(i);
            entrances.putAll(router.entrances(tie.point));
        }
        Road approach = router.connect(router.entrances(point), entrances, site.m(580));
        if (approach == null) {
            return false;
        }
        var approachLine = new LengthIndexedLine(approach.path());
        Coordinate previous = approachLine.extractPoint(Math.max(0, approachLine.getEndIndex() - site.m(55)));
        double heading = Math.atan2(previous.y - point.y, previous.x - point.x);
        for (double side : new double[]{1, -1}) {
            Coordinate corner = SketchSite.move(point, heading + side * 1.15, site.m(68));
            Coordinate returnPoint = SketchSite.move(previous, heading + side * 1.8, site.m(44));
            if (site.dry(point, corner) && site.dry(corner, returnPoint) && site.dry(returnPoint, previous)) {
                if (place(approach, new Road(line(point, corner, returnPoint, previous), RoadClass.LOCAL, false))) {
                    return true;
                }
            }
        }
        return site.postwar(point) && place(new Road(approach.path(), RoadClass.LOCAL, false));
    }
}
