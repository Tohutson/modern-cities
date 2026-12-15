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
            addTrace(civic, family, site.safe, site.prepared, this::majorAngle, 42, 3_600, 400, RoadClass.ARTERIAL, major);
            double step = site.m(515);
            for (double y = -site.radius + step / 3; y < site.radius; y += step) {
                for (double x = -site.radius + step / 2; x < site.radius; x += step) {
                    addTrace(new Coordinate(x + site.m(85) * Math.cos(y / step), y + family * step / 3),
                            family, site.safe, site.prepared, this::majorAngle, 42, 3_600, 415, RoadClass.ARTERIAL, major);
                }
            }
        }
        majorCells().forEach(this::populate);
        network.bridges();
    }

    private double majorAngle(Coordinate p) {
        double x = 0, y = 0;
        for (int i = 0; i < centres.length; i++) {
            double d = p.distance(centres[i]) / site.m(510), w = 1 / (1 + d * d);
            x += w * Math.cos(4 * ANGLES[i]);
            y += w * Math.sin(4 * ANGLES[i]);
        }
        double radial = Math.atan2(p.y - civic.y, p.x - civic.x), d = p.distance(civic) / site.m(455);
        double rw = 2.2 * d * Math.exp(-d);
        x += rw * Math.cos(4 * radial);
        y += rw * Math.sin(4 * radial);
        var shore = site.shore(p);
        double sw = 1.7 * Math.exp(-shore.distance() / site.m(140));
        x += sw * Math.cos(4 * shore.angle());
        y += sw * Math.sin(4 * shore.angle());
        return Math.atan2(y, x) / 4;
    }

    private List<Polygon> majorCells() {
        List<Geometry> boundaries = new ArrayList<>();
        boundaries.add(site.safe.getBoundary());
        network.roads.forEach(r -> boundaries.add(r.path()));
        var polygonizer = new Polygonizer();
        polygonizer.add(UnaryUnionOp.union(boundaries));
        var cells = new ArrayList<Polygon>();
        for (Object p : polygonizer.getPolygons()) {
            Polygon cell = (Polygon) p;
            if (cell.getArea() > site.m(75) * site.m(75) && site.prepared.covers(cell.getInteriorPoint())) cells.add(cell);
        }
        return cells;
    }

    private void populate(Polygon cell) {
        Geometry zone = cell.buffer(site.m(0.15));
        PreparedGeometry eligible = PreparedGeometryFactory.prepare(zone);
        var bounds = cell.getEnvelopeInternal();
        var centre = cell.getInteriorPoint().getCoordinate();
        double phase = Math.sin(centre.x / site.m(320) + centre.y / site.m(440));
        ToDoubleFunction<Coordinate> minor = p -> majorAngle(p) + .17 * phase
                + .12 * Math.sin((p.x - centre.x + p.y - centre.y) / site.m(265));
        for (int family = 0; family < 2; family++) {
            var traces = new ArrayList<LineString>();
            double step = site.m(family == 0 ? 79 : 102);
            for (double y = bounds.getMinY() + (.45 + phase * .14) * step; y < bounds.getMaxY(); y += step) {
                for (double x = bounds.getMinX() + (.54 + phase * .13) * step; x < bounds.getMaxX(); x += step) {
                    Coordinate seed = new Coordinate(x, y);
                    String district = district(seed);
                    double spacing = switch (district) {
                        case RETAIL -> 275;
                        case DENSE -> 87;
                        case PREWAR -> family == 0 ? 105 : 152;
                        default -> 220;
                    };
                    if ((district.equals(RETAIL) || district.equals(POSTWAR)) && family == 0) continue;
                    addTrace(seed, family, zone, eligible, minor, 22,
                            district.equals(POSTWAR) ? 280 : 1050, spacing, RoadClass.LOCAL, traces);
                }
            }
        }
        if (site.postwar(centre)) {
            StreetPatterns.loop(network, SketchSite.intersection(cell, site.safe), centre,
                    minor.applyAsDouble(centre) + .24, 34, 60, true);
        }
    }

    private String district(Coordinate p) {
        var point = GEOMETRY.createPoint(p);
        for (String zone : ZONES) if (site.districts.get(zone).area().covers(point)) return zone;
        return PREWAR;
    }

    private void addTrace(Coordinate seed, int family, Geometry area, PreparedGeometry zone,
                          ToDoubleFunction<Coordinate> angle, double step, double run, double spacing,
                          RoadClass type, List<LineString> previous) {
        var point = GEOMETRY.createPoint(seed);
        if (!zone.covers(point) || !site.dry(seed)
                || previous.stream().anyMatch(path -> path.isWithinDistance(point, site.m(spacing)))) return;
        double heading = angle.applyAsDouble(seed) + family * Math.PI / 2;
        var points = new ArrayList<>(follow(seed, heading + Math.PI, zone, angle, site.m(step), site.m(run)).reversed());
        points.add(seed);
        points.addAll(follow(seed, heading, zone, angle, site.m(step), site.m(run)));
        if (points.size() >= 3) {
            for (LineString seg : site.clip(line(points.toArray(Coordinate[]::new)), area, zone)) {
                if (seg.getLength() >= site.m(type == RoadClass.ARTERIAL ? 120 : 33)) {
                    network.add(type, seg);
                    previous.add(seg);
                }
            }
        }
    }

    private List<Coordinate> follow(Coordinate start, double heading, PreparedGeometry zone,
                                    ToDoubleFunction<Coordinate> angle, double step, double run) {
        var points = new ArrayList<Coordinate>();
        Coordinate from = start;
        for (double length = 0; length < run; length += step) {
            Coordinate middle = move(from, heading, step / 2);
            if (zone.covers(GEOMETRY.createPoint(middle)) && site.dry(middle)) {
                heading += Math.IEEEremainder(angle.applyAsDouble(middle) - heading, Math.PI / 2);
            }
            Coordinate to = move(from, heading, step);
            points.add(to);
            if (!zone.covers(line(from, to)) || !site.dry(from, to) || (length > 6 * step && to.distance(start) < step)) break;
            from = to;
        }
        return points;
    }
}
