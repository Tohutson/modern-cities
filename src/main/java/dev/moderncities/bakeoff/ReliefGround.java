package dev.moderncities.bakeoff;

import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.polygonize.Polygonizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

final class ReliefGround {
    private static final int SWEEPS = 48;
    private static final float NONE = Float.NaN;

    record Face(double x, double z, int samples, double frontageMin, double frontageMax,
            double interiorMin, double interiorMax) {}
    record Conflict(String rule, int x, int z, int otherX, int otherZ, double actual, double limit) {}
    record Range(Polygon polygon, double low, double high) {}
    record Result(float[] heights, List<Face> faces, List<Range> ranges) {}
    private record Run(int road, double start, LineSegment line) {}

    private final ReliefSurface site;
    private final float[] height;
    private final float[] street;
    private final float[] distance;
    private final List<Face> faces = new ArrayList<>();
    private final List<Range> ranges = new ArrayList<>();

    private ReliefGround(ReliefSurface site) {
        this.site = site;
        height = site.target.clone();
        street = new float[height.length];
        distance = new float[height.length];
        Arrays.fill(street, NONE);
        Arrays.fill(distance, Float.POSITIVE_INFINITY);
    }

    static Result fill(SketchMain.Graph graph, ReliefSurface site, List<StreetHeights.Profile> profiles) {
        var ground = new ReliefGround(site);
        var polygonizer = new Polygonizer();
        var segments = new HashMap<LineSegment, Run>();
        for (int i = 0; i < graph.roads().size(); i++) {
            var path = graph.roads().get(i).path();
            polygonizer.add(path);
            var indexed = new LengthIndexedLine(path);
            double length = indexed.getEndIndex();
            int steps = Math.max(1, (int) Math.ceil(length / 3));
            for (int p = 0; p <= steps; p++) {
                double at = length * p / steps;
                Coordinate point = indexed.extractPoint(at);
                int cell = site.index(point.x, point.y);
                if (!Float.isFinite(site.water[cell])) {
                    float offset = (float) Math.hypot(site.x(cell) - point.x, site.z(cell) - point.y);
                    if (offset < ground.distance[cell]) {
                        ground.distance[cell] = offset;
                        ground.street[cell] = (float) sample(profiles.get(i), at);
                    }
                }
            }
            Coordinate[] line = path.getCoordinates();
            double along = 0;
            for (int p = 1; p < line.length; p++) {
                var segment = new LineSegment(line[p - 1], line[p]);
                var key = new LineSegment(segment);
                key.normalize();
                segments.put(key, new Run(i, along, segment));
                along += segment.getLength();
            }
        }
        ground.openTerrain();
        for (Object polygon : polygonizer.getPolygons()) {
            ground.fillFace((Polygon) polygon, segments, profiles);
        }
        return new Result(ground.height, List.copyOf(ground.faces), List.copyOf(ground.ranges));
    }

    private static double sample(StreetHeights.Profile profile, double along) {
        var points = profile.points();
        int low = 0, high = points.size() - 1;
        while (high - low > 1) {
            int middle = (high + low) / 2;
            if (points.get(middle).distance() <= along) {
                low = middle;
            } else {
                high = middle;
            }
        }
        var a = points.get(low);
        var b = points.get(high);
        return ReliefSurface.mix(a.halfHeight(), b.halfHeight(),
                Math.clamp((along - a.distance()) / (b.distance() - a.distance()), 0, 1)) / 2;
    }

    private void openTerrain() {
        int width = site.width;
        for (int i = 0; i < height.length; i++) {
            carry(i, -1, 0);
            carry(i, -1, -1);
            carry(i, 0, -1);
            carry(i, 1, -1);
        }
        for (int i = height.length - 1; i >= 0; i--) {
            carry(i, 1, 0);
            carry(i, 1, 1);
            carry(i, 0, 1);
            carry(i, -1, 1);
        }
        int park = site.zones.indexOf("park");
        for (int i = width; i < height.length - width; i++) {
            if (Float.isFinite(site.water[i]) || site.nativeRim(i) || !Float.isFinite(street[i])) {
                continue;
            }
            double radius = Math.hypot(site.x(i), site.z(i));
            double footprint = 1 - ReliefSurface.smooth((distance[i] - 5) / (site.zone[i] == park ? 155 : 55));
            if (radius > site.site.radius) {
                double ring = site.reach(site.x(i), site.z(i)) - site.site.radius - ReliefSurface.NATIVE_RIM;
                footprint *= 1 - ReliefSurface.smooth((radius - site.site.radius) / ring);
            }
            double sum = ReliefSurface.mix(site.target[i], street[i], footprint);
            if (site.zone[i] == park) {
                sum += parkTexture(i);
            }
            height[i] = (float) (Float.isFinite(site.bank[i]) ? Math.max(sum, site.bank[i]) : sum);
        }
    }

    private double parkTexture(int i) {
        // Combined gradient is below 2.1%; no per-cell random steps.
        return .60 * Math.sin(site.x(i) / 45.0) * Math.sin(site.z(i) / 59.0);
    }

    private void carry(int i, int dx, int dz) {
        int x = i % site.width + dx, z = i / site.width + dz;
        if (x < 0 || z < 0 || x >= site.width || z >= site.width || Float.isFinite(site.water[i])) {
            return;
        }
        int j = z * site.width + x;
        float length = distance[j] + ReliefSurface.STEP * (dx == 0 || dz == 0 ? 1 : 1.4142f);
        if (length < distance[i]) {
            distance[i] = length;
            street[i] = street[j];
        }
    }

    private void fillFace(Polygon polygon, HashMap<LineSegment, Run> segments, List<StreetHeights.Profile> profiles) {
        var runs = new ArrayList<Run>();
        addRuns(polygon.getExteriorRing().getCoordinates(), segments, runs);
        for (int h = 0; h < polygon.getNumInteriorRing(); h++) {
            addRuns(polygon.getInteriorRingN(h).getCoordinates(), segments, runs);
        }
        double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
        for (Run run : runs) {
            var profile = profiles.get(run.road());
            double end = run.start() + run.line().getLength();
            double a = sample(profile, run.start()), b = sample(profile, end);
            low = Math.min(low, Math.min(a, b));
            high = Math.max(high, Math.max(a, b));
            for (var point : profile.points()) {
                if (point.distance() > run.start() && point.distance() < end) {
                    low = Math.min(low, point.halfHeight() / 2.0);
                    high = Math.max(high, point.halfHeight() / 2.0);
                }
            }
        }
        var box = polygon.getEnvelopeInternal();
        int first = site.index(box.getMinX(), box.getMinY());
        int last = site.index(box.getMaxX(), box.getMaxY());
        int width = site.width;
        int cols = last % width - first % width + 1;
        int rows = last / width - first / width + 1;
        var locate = new IndexedPointInAreaLocator(polygon);
        float[] working = new float[rows * cols];
        Arrays.fill(working, NONE);
        var interior = new ArrayList<Integer>();
        for (int row = 0; row < rows; row++) {
            for (int col = 0; col < cols; col++) {
                int i = first + row * width + col;
                var at = new Coordinate(site.x(i), site.z(i));
                if (Float.isFinite(site.water[i]) || locate.locate(at) != Location.INTERIOR) {
                    continue;
                }
                int j = row * cols + col;
                working[j] = (float) Math.clamp(height[i], low, high);
                if (row == 0 || col == 0 || row + 1 == rows || col + 1 == cols
                        || touchesBoundary(i, locate)) {
                    working[j] = (float) nearest(at, runs, profiles);
                } else {
                    interior.add(j);
                }
            }
        }
        for (int pass = 0; pass < SWEEPS; pass++) {
            double largest = 0;
            for (int j : interior) {
                float l = working[j - 1], r = working[j + 1], t = working[j - cols], b = working[j + cols];
                if (Float.isFinite(l + r + t + b)) {
                    float sum = (l + r + t + b) * .25f;
                    largest = Math.max(largest, Math.abs(sum - working[j]));
                    working[j] = sum;
                }
            }
            if (largest < .005) {
                break;
            }
        }
        double minimum = Double.POSITIVE_INFINITY, maximum = Double.NEGATIVE_INFINITY;
        int samples = 0;
        for (int j = 0; j < working.length; j++) {
            if (!Float.isFinite(working[j])) {
                continue;
            }
            int i = first + j / cols * width + j % cols;
            double finalHeight = working[j] + (site.zone[i] == site.zones.indexOf("park") ? parkTexture(i) : 0);
            height[i] = (float) Math.clamp(finalHeight, low, high);
            minimum = Math.min(minimum, height[i]);
            maximum = Math.max(maximum, height[i]);
            samples++;
        }
        ranges.add(new Range(polygon, low, high));
        var center = polygon.getInteriorPoint().getCoordinate();
        faces.add(new Face(center.x, center.y, samples, low, high, samples == 0 ? low : minimum,
                samples == 0 ? high : maximum));
    }

    private boolean touchesBoundary(int i, IndexedPointInAreaLocator locate) {
        int x = site.x(i), z = site.z(i), step = ReliefSurface.STEP;
        return locate.locate(new Coordinate(x - step, z)) != Location.INTERIOR
                || locate.locate(new Coordinate(x + step, z)) != Location.INTERIOR
                || locate.locate(new Coordinate(x, z - step)) != Location.INTERIOR
                || locate.locate(new Coordinate(x, z + step)) != Location.INTERIOR;
    }

    private static void addRuns(Coordinate[] ring, HashMap<LineSegment, Run> segments, List<Run> runs) {
        for (int i = 1; i < ring.length; i++) {
            var key = new LineSegment(ring[i - 1], ring[i]);
            key.normalize();
            Run run = segments.get(key);
            if (run == null) {
                throw new IllegalStateException("Missing frontage at " + key);
            }
            runs.add(run);
        }
    }

    private static double nearest(Coordinate at, List<Run> runs, List<StreetHeights.Profile> profiles) {
        double best = Double.POSITIVE_INFINITY, height = 0;
        for (Run run : runs) {
            double distance = run.line().distance(at);
            if (distance < best) {
                best = distance;
                double along = run.start() + run.line().segmentFraction(at) * run.line().getLength();
                height = sample(profiles.get(run.road()), along);
            }
        }
        return height;
    }

}
