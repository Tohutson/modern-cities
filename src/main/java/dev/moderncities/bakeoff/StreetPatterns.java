package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;

import static dev.moderncities.bakeoff.SketchNetwork.RoadClass;
import static dev.moderncities.bakeoff.SketchSite.line;
import static dev.moderncities.bakeoff.SketchSite.move;

final class StreetPatterns {
    private StreetPatterns() {}

    static LineString axis(Coordinate origin, double heading, double halfLength) {
        return line(move(origin, heading, -halfLength), move(origin, heading, halfLength));
    }

    static void grid(SketchNetwork network, Geometry patch, double heading, double firstSpacing,
                     double secondSpacing, double warp, double phase, boolean cross) {
        if (patch.isEmpty()) {
            return;
        }
        Envelope envelope = patch.getEnvelopeInternal();
        Coordinate centre = envelope.centre();
        double diagonal = Math.hypot(envelope.getWidth(), envelope.getHeight());
        var prepared = PreparedGeometryFactory.prepare(patch);
        for (int family = 0; family < (cross ? 2 : 1); family++) {
            double angle = heading + family * Math.PI / 2;
            double spacing = network.site.m(family == 0 ? firstSpacing : secondSpacing);
            for (double shift = -diagonal/2 + spacing * phase; shift < diagonal/2; shift += spacing) {
                Coordinate anchor = move(centre, angle + Math.PI/2, shift);
                LineString path;
                if (warp == 0) {
                    path = axis(anchor, angle, diagonal);
                } else {
                    Coordinate[] points = new Coordinate[21];
                    for (int i = 0; i < points.length; i++) {
                        double distance = diagonal * (i / 10.0 - 1);
                        Coordinate p = move(anchor, angle, distance);
                        points[i] = move(p, angle + Math.PI/2, network.site.m(warp) *
                                Math.sin(distance/network.site.m(178) + phase * 2));
                    }
                    path = line(points);
                }
                for (LineString part : network.site.clip(path, patch, prepared)) {
                    network.add(RoadClass.LOCAL, part);
                }
            }
        }
    }
}
