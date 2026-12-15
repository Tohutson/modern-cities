package dev.moderncities.bakeoff;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import dev.moderncities.plan.CityLayout;
import dev.moderncities.plan.CityPlan.District;
import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.StreetClass;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.linearref.LengthIndexedLine;

/** Transfers the fitted preview columns and solved street profiles into the world raster. */
final class WorldPreviewLayout {
    private final CityLayout.Designed layout;
    private final ReliefSurface surface;
    private final IndexedPointInAreaLocator park;
    private final IndexedPointInAreaLocator natural;
    private final Coordinate point = new Coordinate();

    WorldPreviewLayout(ReliefSurface surface, ReliefColumns columns) {
        this.surface = surface;
        layout = new CityLayout.Designed(surface.survey.x(), surface.survey.z(), surface.survey.radius(), columns.widths());
        var works = surface.works;
        park = new IndexedPointInAreaLocator(works != null && works.park() != null ? works.park() : surface.site.park);
        natural = works == null ? null : new IndexedPointInAreaLocator(works.natural());
    }

    void column(int x, int z, int halfHeight, int water, int vanilla, boolean weir) {
        point.x = x;
        point.y = z;
        District district = District.RESIDENTIAL;
        if (x * x + z * z <= surface.survey.radius() * surface.survey.radius()) {
            int cell = surface.index(Math.round(x / (float) ReliefSurface.STEP) * ReliefSurface.STEP,
                    Math.round(z / (float) ReliefSurface.STEP) * ReliefSurface.STEP);
            String zone = surface.zone[cell] >= 0 ? surface.zones.get(surface.zone[cell]) : "";
            district = switch (zone) {
                case SketchSite.DENSE -> District.CENTRE;
                case SketchSite.RETAIL -> District.COMMERCIAL;
                default -> District.RESIDENTIAL;
            };
            if (park.locate(point) != Location.EXTERIOR || natural != null && natural.locate(point) != Location.EXTERIOR) {
                district = District.PARK;
            }
        }
        layout.column(x + surface.survey.x(), z + surface.survey.z(), halfHeight, water, vanilla, district, weir);
    }

    void write(Path output, List<SketchNetwork.Road> roads, List<StreetHeights.Profile> profiles) throws IOException {
        var finished = finish(roads, profiles);
        try (var stream = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(output))))) {
            stream.writeLong(surface.survey.seed());
            finished.write(stream);
        }
    }

    CityLayout finish(List<SketchNetwork.Road> roads, List<StreetHeights.Profile> profiles) {
        var degree = new HashMap<String, Integer>();
        for (var profile : profiles) {
            degree.merge(profile.from(), 1, Integer::sum);
            degree.merge(profile.to(), 1, Integer::sum);
        }
        double[] gradeMaxima = new double[4];
        for (int i = 0; i < roads.size(); i++) {
            var road = roads.get(i);
            var profile = profiles.get(i);
            var path = new LengthIndexedLine(road.path());
            var type = StreetClass.valueOf(profile.roadClass().toUpperCase(java.util.Locale.ROOT));
            var stations = profile.points();
            var spans = profile.bridges();
            boolean firstJunction = degree.get(profile.from()) > 2;
            boolean lastJunction = degree.get(profile.to()) > 2;
            double length = path.getEndIndex();
            for (int j = 1; j < stations.size(); j++) {
                var first = stations.get(j - 1);
                var last = stations.get(j);
                double grade = 50 * Math.abs(last.halfHeight() - first.halfHeight()) / (last.distance() - first.distance());
                gradeMaxima[type.ordinal()] = Math.max(gradeMaxima[type.ordinal()], grade);
                if (first.distance() < 20 - 1e-7 || length - last.distance() < 20 - 1e-7) {
                    gradeMaxima[3] = Math.max(gradeMaxima[3], grade);
                }
                var pieces = path.extractLine(first.distance(), last.distance()).getCoordinates();
                double segmentStart = first.distance();
                double oldHeight = first.halfHeight();
                for (int k = 1; k < pieces.length; k++) {
                    var a = pieces[k - 1];
                    var b = pieces[k];
                    double segmentEnd = k + 1 == pieces.length ? last.distance() : segmentStart + a.distance(b);
                    double fraction = (segmentEnd - first.distance()) / (last.distance() - first.distance());
                    double height = Math.fma(last.halfHeight() - first.halfHeight(), fraction, first.halfHeight());
                    boolean bridge = false;
                    for (double[] span : spans) {
                        // The width of the deck can meet water before its centre does.
                        double margin = type.width() / 2.0 + 2;
                        bridge |= span[1] * length + margin >= segmentStart && span[0] * length - margin <= segmentEnd;
                    }
                    layout.street(world(a), world(b), oldHeight, height, type, bridge,
                            firstJunction && j == 1 && k == 1,
                            lastJunction && j + 1 == stations.size() && k + 1 == pieces.length);
                    segmentStart = segmentEnd;
                    oldHeight = height;
                }
            }
        }
        return layout.finish(gradeMaxima);
    }

    CityLayout.Designed.StepAudit stepsBefore() { return layout.stepsBefore(); }
    CityLayout.Designed.StepAudit stepsAfter() { return layout.stepsAfter(); }

    private Point world(Coordinate point) {
        return new Point(surface.survey.x() + point.x, surface.survey.z() + point.y);
    }
}
