package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.union.CascadedPolygonUnion;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;

import java.util.ArrayList;
import java.util.List;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.*;

/** Postwar subdivision loops shared by grown-history planning. */
final class FinalRound {
    private FinalRound() {}

    static void subdivisions(SketchNetwork network, boolean grown) {
        if (!grown) {
            throw new IllegalArgumentException("Only grown-history subdivisions are supported");
        }
        var site = network.site;
        Geometry suburb = site.district(POSTWAR);
        Geometry setback = subdivisionSetback(network, suburb);
        for (Polygon cell : polygons(diff(suburb, setback))) {
            if (cell.getArea() < site.m(105) * site.m(105)) continue;
            double insetDistance = site.m(network.repair ? 42 : 34);
            for (Polygon inset : polygons(cell.buffer(-insetDistance))) {
                var ring = (LineString) DouglasPeuckerSimplifier.simplify(inset.getExteriorRing(), site.m(14));
                var neighbourhood = PreparedGeometryFactory.prepare(cell);
                LineString street = round(ring, site.m(25));
                if (ring.getLength() < site.m(155) || !neighbourhood.covers(street)
                        || network.repair && !site.prepared.covers(street)) continue;
                var along = new LengthIndexedLine(street);
                var links = new ArrayList<LineString>();
                double length = street.getLength();
                int entries = length >= site.m(340) ? 3 : 2;
                for (int station = 0; station < entries * 6 && links.size() < entries; station++) {
                    Coordinate origin = along.extractPoint(length * (.11 + station * .38196601125) % length);
                    Coordinate tie = network.visibleTarget(origin, site.m(210));
                    if (tie == null || origin.distance(tie) < site.m(25)
                            || links.stream().anyMatch(o -> o.getCoordinateN(0).distance(origin) < site.m(90)
                                    || o.getCoordinateN(1).distance(tie) < site.m(65))) continue;
                    LineString access = line(origin, tie);
                    if (intersection(access, street).getLength() < site.m(.01)
                            && !access.crosses(street) && links.stream().noneMatch(access::intersects)) links.add(access);
                }
                if (links.isEmpty()) continue;
                List<LineString> branchLinks;
                if (network.repair) {
                    var loop = new Road(street, RoadClass.LOCAL, false);
                    var accepted = new ArrayList<LineString>();
                    for (var link : links) {
                        var access = new Road(link, RoadClass.LOCAL, false);
                        if (network.place(accepted.isEmpty() ? List.of(loop, access) : List.of(access))) accepted.add(link);
                    }
                    if (accepted.isEmpty()) continue;
                    branchLinks = accepted;
                } else {
                    network.add(RoadClass.LOCAL, street);
                    links.forEach(l -> network.add(RoadClass.LOCAL, l));
                    branchLinks = links;
                }
                var branchStations = length > site.m(550) ? new double[]{.67, .36, .84}
                        : length > site.m(400) ? new double[]{.67, .36} : new double[0];
                var branchStarts = new ArrayList<Coordinate>();
                branchLinks.forEach(l -> branchStarts.add(l.getCoordinateN(0)));
                for (double s : branchStations) branchStarts.add(along.extractPoint(length * s));
                for (int station = 0; station < branchStarts.size(); station++) {
                    Coordinate start = branchStarts.get(station), inside = inset.getInteriorPoint().getCoordinate();
                    double heading = Math.atan2(inside.y - start.y, inside.x - start.x);
                    double depth = Math.min(start.distance(inside) * .60, site.m(55 + 28 * station));
                    if (depth < site.m(network.repair ? 35 : 27)) continue;
                    var branch = line(start, move(start, heading, depth * .53), move(start, heading + .28, depth));
                    if (neighbourhood.covers(branch) && !branch.crosses(street)
                            && branchLinks.stream().noneMatch(l -> !l.getCoordinateN(0).equals2D(start)
                                    && branch.distance(l) < site.m(24))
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
            if (road.path().getEnvelopeInternal().intersects(search) && suburb.isWithinDistance(road.path(), setback)) {
                strips.add(road.path().buffer(setback, 4));
            }
        }
        return strips.isEmpty() ? GEOMETRY.createPolygon() : CascadedPolygonUnion.union(strips);
    }

    private static LineString round(LineString ring, double maxTrim) {
        var points = new ArrayList<Coordinate>();
        int n = ring.getNumPoints() - 1;
        for (int i = 0; i < n; i++) {
            Coordinate last = ring.getCoordinateN((i + n - 1) % n), at = ring.getCoordinateN(i), next = ring.getCoordinateN((i + 1) % n);
            Coordinate first = toward(at, last, Math.min(maxTrim, at.distance(last) * .3));
            Coordinate end = toward(at, next, Math.min(maxTrim, at.distance(next) * .3));
            for (int j = 0; j <= 4; j++) {
                double t = j / 4.0, a = (1 - t) * (1 - t), b = 2 * t * (1 - t), c = t * t;
                points.add(new Coordinate(a * first.x + b * at.x + c * end.x, a * first.y + b * at.y + c * end.y));
            }
        }
        points.add(points.getFirst());
        return line(points.toArray(Coordinate[]::new));
    }
}
