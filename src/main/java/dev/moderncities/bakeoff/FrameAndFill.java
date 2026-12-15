package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;

import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.ARTERIAL;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.COLLECTOR;
import static dev.moderncities.bakeoff.SketchSite.*;

final class FrameAndFill {
    private FrameAndFill() {}

    static void plan(SketchNetwork network) {
        SketchSite site = network.site;
        double r = site.radius;
        double[] xs = {-r, site.m(-1370), site.m(-630), site.m(-130), site.m(420), site.m(1060), r};
        double[] ys = {-r, site.m(-1380), site.m(-570), site.m(-90), site.m(470), site.m(1360), r};

        network.waterfront();
        Coordinate civic = site.centre(DENSE);
        network.add(ARTERIAL, new Coordinate(-r, site.m(-470)), new Coordinate(site.m(-970), site.m(-330)),
                new Coordinate(site.m(-470), site.m(-215)), civic, new Coordinate(r, site.m(-345)));
        for (int i = 1; i < xs.length - 1; i++) {
            network.add(ARTERIAL, new Coordinate(xs[i], -r), new Coordinate(xs[i], r));
        }
        for (int j = 1; j < ys.length - 1; j++) {
            network.add(j == 3 ? COLLECTOR : ARTERIAL, new Coordinate(-r, ys[j]), new Coordinate(r, ys[j]));
        }

        for (int i = 0; i < xs.length - 1; i++) {
            for (int j = 0; j < ys.length - 1; j++) {
                Geometry cell = StreetPatterns.box(xs[i] - site.m(1), xs[i+1] + site.m(1),
                        ys[j] - site.m(1), ys[j+1] + site.m(1));
                Coordinate centre = cell.getEnvelopeInternal().centre();
                double phase = (i + j) % 2 == 0 ? .3 : .67;
                for (String zone : new String[]{DENSE, PREWAR, POSTWAR, RETAIL}) {
                    Geometry district = SketchSite.intersection(cell, site.districts.get(zone).area().buffer(site.m(1)));
                    if (district.isEmpty()) {
                        continue;
                    }
                    SketchSite.Shore shore = site.shore(district.getEnvelopeInternal().centre());
                    double angle = shore.distance() < site.m(330) ? shore.angle() : 0;
                    switch (zone) {
                        case DENSE -> StreetPatterns.grid(network, district, angle, 92, 105, 0, phase, true);
                        case PREWAR -> StreetPatterns.grid(network, district, angle, 102, 184, 23, phase, true);
                        case POSTWAR -> { }
                        case RETAIL -> StreetPatterns.grid(network, district, angle + Math.PI/2, 275, 300, 0, phase, false);
                        default -> throw new IllegalArgumentException(zone);
                    }
                }
            }
        }
        FinalRound.subdivisions(network);
        network.bridges();
    }
}
