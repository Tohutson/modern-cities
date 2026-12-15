package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.TreeSet;

final class StreetHeights {
    private static final double LANDING = 20;
    private static final double SAMPLE = 12;
    private static final int UNBOUNDED = 100_000;

    record Point(double x, double z, double distance, double target, int halfHeight) {}
    record Profile(String from, String to, String roadClass, List<double[]> bridges, List<Point> points) {}
    record Conflict(double x, double z, int minimumHalfHeight, int maximumHalfHeight) {}
    record Result(List<Profile> roads, List<Conflict> conflicts) {}
    private record Arc(int to, int allowance, double length) {}
    private record Entry(int node, int height) implements Comparable<Entry> {
        @Override public int compareTo(Entry other) {
            int order = Integer.compare(height, other.height);
            return order == 0 ? Integer.compare(node, other.node) : order;
        }
    }
    private static final class Vertex {
        final Coordinate position;
        final double target;
        final List<Arc> links = new ArrayList<>();
        int low = -UNBOUNDED;
        int high = UNBOUNDED;

        Vertex(Coordinate position, double target) {
            this.position = position;
            this.target = target;
        }
    }
    private record Road(SketchNetwork.Road source, String from, String to, List<double[]> bridges,
            List<Double> marks, int[] nodes) {}

    private final List<Vertex> vertices = new ArrayList<>();
    private final List<Road> roads = new ArrayList<>();
    private final List<Conflict> conflicts = new ArrayList<>();

    private StreetHeights(SketchMain.Graph graph, ReliefSurface surface) {
        var junctions = new LinkedHashMap<String, Integer>();
        for (var source : graph.roads()) {
            var line = new LengthIndexedLine(source.path());
            double length = line.getEndIndex();
            List<double[]> spans = source.bridge() ? SketchMain.spans(source, surface.waterGeometry) : List.of();
            List<Double> marks = stations(length, spans);
            int[] deckFloors = spans.stream().mapToInt(span ->
                    surface.deckFloor(line, span[0] * length, span[1] * length)).toArray();
            var ids = new int[marks.size()];
            String from = SketchMain.node(source.start());
            String to = SketchMain.node(source.end());
            for (int i = 0; i < ids.length; i++) {
                double at = marks.get(i);
                Coordinate where = line.extractPoint(at);
                if (i == 0 || i == ids.length - 1) {
                    String key = i == 0 ? from : to;
                    ids[i] = junctions.computeIfAbsent(key, ignored -> add(where, surface));
                } else {
                    ids[i] = add(where, surface);
                }
                Vertex current = vertices.get(ids[i]);
                for (int crossing = 0; crossing < spans.size(); crossing++) {
                    double[] span = spans.get(crossing);
                    // Bound both ends of every interval touching the deck by its highest water level.
                    double before = i == 0 ? 0 : marks.get(i - 1);
                    double after = i + 1 == ids.length ? length : marks.get(i + 1);
                    double first = span[0] * length;
                    double last = span[1] * length;
                    if (after > first + 1e-7 && before < last - 1e-7) {
                        current.low = Math.max(current.low, deckFloors[crossing]);
                    }
                }
                if (i > 0) {
                    double before = marks.get(i - 1);
                    double run = at - before;
                    double grade = before < LANDING - 1e-7 || length - at < LANDING - 1e-7
                            ? .03 : grade(source.type());
                    int allowance = (int) Math.floor(2 * grade * run + 1e-8);
                    vertices.get(ids[i - 1]).links.add(new Arc(ids[i], allowance, run));
                    current.links.add(new Arc(ids[i - 1], allowance, run));
                }
            }
            roads.add(new Road(source, from, to, spans, marks, ids));
        }
    }

    static Result solve(SketchMain.Graph graph, ReliefSurface surface) {
        return new StreetHeights(graph, surface).solve();
    }

    private static List<Double> stations(double length, List<double[]> spans) {
        var breaks = new TreeSet<Double>();
        breaks.add(0.0);
        breaks.add(length);
        if (length > 2 * LANDING) {
            breaks.add(LANDING);
            breaks.add(length - LANDING);
        }
        for (double[] span : spans) {
            breaks.add(span[0] * length);
            breaks.add(span[1] * length);
        }
        var result = new ArrayList<Double>();
        double previous = 0;
        result.add(previous);
        for (double next : breaks.tailSet(0.0, false)) {
            if (next - previous < 1e-7 && next != length) {
                continue;
            }
            int sections = Math.max(1, (int) Math.ceil((next - previous) / (SAMPLE + 4)));
            for (int i = 1; i < sections; i++) {
                result.add(previous + (next - previous) * i / sections);
            }
            result.add(next);
            previous = next;
        }
        return result;
    }

    static double grade(SketchNetwork.RoadClass type) {
        return switch (type) {
            case ARTERIAL -> .08;
            case COLLECTOR -> .10;
            case LOCAL -> .12;
        };
    }

    private int add(Coordinate p, ReliefSurface surface) {
        var vertex = new Vertex(p, surface.target(p.x, p.y));
        int id = vertices.size();
        vertices.add(vertex);
        return id;
    }

    private Result solve() {
        int count = vertices.size();
        int[] target = new int[count], low = new int[count], high = new int[count];
        for (int i = 0; i < count; i++) {
            var vertex = vertices.get(i);
            target[i] = (int) Math.round(2 * vertex.target);
            low[i] = -vertex.low;
            high[i] = vertex.high;
        }
        int[] minorant = envelope(target);
        int[] majorant = envelope(Arrays.stream(target).map(height -> -height).toArray());
        low = envelope(low);
        high = envelope(high);
        int[] grades = new int[count];
        for (int i = 0; i < count; i++) {
            int floor = -low[i];
            if (floor > high[i]) {
                var p = vertices.get(i).position;
                conflicts.add(new Conflict(p.x, p.y, floor, high[i]));
            } else {
                grades[i] = Math.clamp(Math.floorDiv(minorant[i] - majorant[i], 2), floor, high[i]);
            }
        }
        if (!conflicts.isEmpty()) {
            return new Result(List.of(), conflicts);
        }
        for (int pass = 0; pass < 3; pass++) {
            for (int offset = 0; offset < count; offset++) {
                int i = pass % 2 == 0 ? offset : count - offset - 1;
                int floor = -low[i], ceiling = high[i];
                double sum = 0, weight = 0;
                for (Arc arc : vertices.get(i).links) {
                    floor = Math.max(floor, grades[arc.to()] - arc.allowance());
                    ceiling = Math.min(ceiling, grades[arc.to()] + arc.allowance());
                    double influence = 1 / Math.max(1, arc.length());
                    sum += grades[arc.to()] * influence;
                    weight += influence;
                }
                if (weight > 0) {
                    grades[i] = Math.clamp((int) Math.round((grades[i] + sum / weight) / 2), floor, ceiling);
                }
            }
        }
        var profiles = new ArrayList<Profile>();
        for (Road road : roads) {
            var points = new ArrayList<Point>();
            for (int i = 0; i < road.nodes().length; i++) {
                int id = road.nodes()[i];
                var v = vertices.get(id);
                for (Arc arc : v.links) {
                    if (Math.abs(grades[id] - grades[arc.to()]) > arc.allowance()) {
                        throw new IllegalStateException("Street grade constraint failed at " + v.position);
                    }
                }
                points.add(new Point(v.position.x, v.position.y, road.marks().get(i), v.target, grades[id]));
            }
            profiles.add(new Profile(road.from(), road.to(), road.source().type().name(), road.bridges(), points));
        }
        return new Result(profiles, List.of());
    }

    private int[] envelope(int[] sources) {
        int[] result = sources.clone();
        var queue = new PriorityQueue<Entry>();
        for (int i = 0; i < sources.length; i++) {
            if (sources[i] < UNBOUNDED) {
                queue.add(new Entry(i, sources[i]));
            }
        }
        while (!queue.isEmpty()) {
            Entry front = queue.remove();
            if (front.height() != result[front.node()]) {
                continue;
            }
            for (Arc arc : vertices.get(front.node()).links) {
                int candidate = front.height() + arc.allowance();
                if (candidate < result[arc.to()]) {
                    result[arc.to()] = candidate;
                    queue.add(new Entry(arc.to(), candidate));
                }
            }
        }
        return result;
    }
}
