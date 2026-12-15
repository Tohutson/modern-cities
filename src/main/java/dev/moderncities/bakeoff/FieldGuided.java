package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.locationtech.jts.operation.union.UnaryUnionOp;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToDoubleFunction;

import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.*;

final class FieldGuided {
    private static final String[] ZONES = {DENSE, RETAIL, PREWAR, POSTWAR};
    private static final double[] ANGLES = {.13, -.20, .39, -.42};

    private final SketchNetwork network;
    private final SketchSite site;
    private final Coordinate[] centres;
    private final Coordinate civic;

    FieldGuided(SketchNetwork network) {
        this.network = network;
        site = network.site;
        centres = java.util.Arrays.stream(ZONES).map(site::centre).toArray(Coordinate[]::new);
        civic = centres[0];
    }

    void plan() {
        network.waterfront();
        for (int family = 0; family < 2; family++) {
            var major = new ArrayList<LineString>();
            addTrace(civic, family, site.safe, site.prepared, this::majorAngle, 42, 3_600, 400,
                    RoadClass.ARTERIAL, major);
            double step = site.m(515);
            for (double y = -site.radius + step/3; y < site.radius; y += step) {
                for (double x = -site.radius + step/2; x < site.radius; x += step) {
                    var seed = new Coordinate(x + site.m(85) * Math.cos(y / step), y + family*step/3);
                    addTrace(seed, family, site.safe, site.prepared, this::majorAngle, 42, 3_600, 415,
                            RoadClass.ARTERIAL, major);
                }
            }
        }
        for (Polygon cell : majorCells()) {
            populate(cell);
        }
        network.bridges();
    }

    // A fourth-angle moment blends orthogonal pairs without cancelling an axis and its normal.
    private double majorAngle(Coordinate p) {
        double x = 0, y = 0;
        for (int i = 0; i < centres.length; i++) {
            double distance = p.distance(centres[i]) / site.m(510);
            double weight = 1 / (1 + distance * distance);
            x += weight * Math.cos(4 * ANGLES[i]);
            y += weight * Math.sin(4 * ANGLES[i]);
        }
        double radial = Math.atan2(p.y - civic.y, p.x - civic.x);
        double d = p.distance(civic) / site.m(455);
        double radialWeight = 2.2 * d * Math.exp(-d);
        x += radialWeight * Math.cos(4 * radial);
        y += radialWeight * Math.sin(4 * radial);
        var shore = site.shore(p);
        double shoreWeight = 1.7 * Math.exp(-shore.distance() / site.m(140));
        x += shoreWeight * Math.cos(4 * shore.angle());
        y += shoreWeight * Math.sin(4 * shore.angle());
        return Math.atan2(y, x) / 4;
    }

    private List<Polygon> majorCells() {
        List<Geometry> boundaries = new ArrayList<>();
        boundaries.add(site.safe.getBoundary());
        for (var road : network.roads) {
            boundaries.add(road.path());
        }
        var polygonizer = new Polygonizer();
        polygonizer.add(UnaryUnionOp.union(boundaries));
        var cells = new ArrayList<Polygon>();
        for (Object polygon : polygonizer.getPolygons()) {
            Polygon cell = (Polygon) polygon;
            if (cell.getArea() > site.m(75) * site.m(75) && site.prepared.covers(cell.getInteriorPoint())) {
                cells.add(cell);
            }
        }
        return cells;
    }

    private void populate(Polygon cell) {
        Geometry zone = cell.buffer(site.m(0.15));
        PreparedGeometry eligible = PreparedGeometryFactory.prepare(zone);
        var bounds = cell.getEnvelopeInternal();
        var centre = cell.getInteriorPoint().getCoordinate();
        double phase = Math.sin(centre.x/site.m(320) + centre.y/site.m(440));
        ToDoubleFunction<Coordinate> minor = p -> majorAngle(p) + .17 * phase +
                .12 * Math.sin((p.x - centre.x + p.y - centre.y) / site.m(265));
        for (int family = 0; family < 2; family++) {
            var traces = new ArrayList<LineString>();
            double step = site.m(family == 0 ? 79 : 102);
            for (double y = bounds.getMinY() + (.45 + phase*.14)*step; y < bounds.getMaxY(); y += step) {
                for (double x = bounds.getMinX() + (.54 + phase*.13)*step; x < bounds.getMaxX(); x += step) {
                    Coordinate seed = new Coordinate(x, y);
                    String district = district(seed);
                    double spacing = switch (district) {
                        case RETAIL -> 275;
                        case DENSE -> 87;
                        case PREWAR -> family == 0 ? 105 : 152;
                        default -> 220;
                    };
                    if ((district.equals(RETAIL) || district.equals(POSTWAR)) && family == 0) {
                        continue;
                    }
                    addTrace(seed, family, zone, eligible, minor, 22,
                            district.equals(POSTWAR) ? 280 : 1050, spacing, RoadClass.LOCAL, traces);
                }
            }
        }
        if (site.postwar(centre)) {
            Geometry eligibleLoop = SketchSite.intersection(cell, site.safe);
            StreetPatterns.loop(network, eligibleLoop, centre, minor.applyAsDouble(centre) + .24, 34, 60, true);
        }
    }

    private String district(Coordinate p) {
        var point = GEOMETRY.createPoint(p);
        for (String zone : ZONES) {
            if (site.districts.get(zone).area().covers(point)) {
                return zone;
            }
        }
        return PREWAR;
    }

    private void addTrace(Coordinate seed, int family, Geometry area, PreparedGeometry zone,
                          ToDoubleFunction<Coordinate> angle, double step, double run, double spacing,
                          RoadClass type, List<LineString> previous) {
        var point = GEOMETRY.createPoint(seed);
        if (!zone.covers(point) || !site.dry(seed) ||
                previous.stream().anyMatch(path -> path.isWithinDistance(point, site.m(spacing)))) {
            return;
        }
        double heading = angle.applyAsDouble(seed) + family * Math.PI/2;
        List<Coordinate> backward = follow(seed, heading + Math.PI, zone, angle, site.m(step), site.m(run));
        List<Coordinate> forward = follow(seed, heading, zone, angle, site.m(step), site.m(run));
        var points = new ArrayList<>(backward.reversed());
        points.add(seed);
        points.addAll(forward);
        if (points.size() >= 3) {
            LineString path = line(points.toArray(Coordinate[]::new));
            for (LineString segment : site.clip(path, area, zone)) {
                if (segment.getLength() >= site.m(type == RoadClass.ARTERIAL ? 120 : 33)) {
                    network.add(type, segment);
                    previous.add(segment);
                }
            }
        }
    }

    private List<Coordinate> follow(Coordinate start, double heading, PreparedGeometry zone,
                                    ToDoubleFunction<Coordinate> angle, double step, double run) {
        var points = new ArrayList<Coordinate>();
        Coordinate from = start;
        for (double length = 0; length < run; length += step) {
            Coordinate middle = move(from, heading, step/2);
            if (zone.covers(GEOMETRY.createPoint(middle)) && site.dry(middle)) {
                double next = angle.applyAsDouble(middle);
                heading += Math.IEEEremainder(next - heading, Math.PI/2);
            }
            Coordinate to = move(from, heading, step);
            points.add(to);
            if (!zone.covers(line(from, to)) || !site.dry(from, to) ||
                    (length > 6*step && to.distance(start) < step)) {
                break;
            }
            from = to;
        }
        return points;
    }
}
