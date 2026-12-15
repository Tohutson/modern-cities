package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import static dev.moderncities.bakeoff.SketchSite.line;

/** Short dry collector links between substantial parts of a sketch. */
final class LandLinks {
    private static final int[][] STEPS = {{0,1}, {1,0}, {0,-1}, {-1,0}, {1,1}, {1,-1}, {-1,1}, {-1,-1}};

    private record Visit(int cell, double cost) {}

    private final SketchSite site;
    private final double pitch;
    private final int side;
    private final double origin;
    private final byte[] dry;
    private final boolean compact;
    private final byte[][] links;
    private final PreparedGeometry[] parcels;

    LandLinks(SketchSite site) { this(site, 32, false); }
    LandLinks(SketchSite site, double pitchMetres) { this(site, pitchMetres, false); }

    LandLinks(SketchSite site, double pitchMetres, boolean compact) {
        this.site = site;
        this.compact = compact;
        pitch = site.m(pitchMetres);
        side = (int) Math.ceil(site.radius * 2 / pitch) + 1;
        origin = -(side - 1) * pitch / 2;
        dry = new byte[side * side];
        links = new byte[8][side * side];
        parcels = compact ? new PreparedGeometry[dry.length] : null;
    }

    Map<Integer, Coordinate> entrances(List<SketchNetwork.Road> roads) {
        var result = new LinkedHashMap<Integer, Coordinate>();
        for (var road : roads) {
            if (road.bridge()) continue;
            var index = new LengthIndexedLine(road.path());
            for (double d = 0; d < index.getEndIndex(); d += pitch * (compact ? .95 : .7)) enter(result, index.extractPoint(d));
            enter(result, road.end());
        }
        return result;
    }

    Map<Integer, Coordinate> entrances(Coordinate point) {
        var result = new LinkedHashMap<Integer, Coordinate>();
        enter(result, point);
        return result;
    }

    private void enter(Map<Integer, Coordinate> result, Coordinate point) {
        double col = (point.x - origin) / pitch, row = (point.y - origin) / pitch;
        int x = (int) (compact ? Math.floor(col) : Math.round(col));
        int y = (int) (compact ? Math.floor(row) : Math.round(row));
        int first = compact ? 0 : -1;
        for (int dy = first; dy <= 1; dy++) {
            for (int dx = first; dx <= 1; dx++) {
                int tx = x + dx, ty = y + dy;
                if (tx < 0 || tx >= side || ty < 0 || ty >= side) continue;
                int cell = ty * side + tx;
                Coordinate station = point(cell), current = result.get(cell);
                if ((current == null || station.distance(point) < station.distance(current)) &&
                        dry(cell) && (station.equals2D(point) || dryLink(cell, station, point))) {
                    result.put(cell, point);
                }
            }
        }
    }

    SketchNetwork.Road connect(Map<Integer, Coordinate> start, Map<Integer, Coordinate> goal, double maxDistance) {
        if (start.isEmpty() || goal.isEmpty()) return null;
        if (compact) {
            var sources = new HashSet<PreparedGeometry>();
            for (int cell : start.keySet()) sources.add(parcels[cell]);
            if (goal.keySet().stream().noneMatch(cell -> sources.contains(parcels[cell]))) return null;
        }
        double[] distances = new double[dry.length];
        Arrays.fill(distances, Double.POSITIVE_INFINITY);
        int[] parent = new int[dry.length];
        Arrays.fill(parent, -1);
        var open = new PriorityQueue<Visit>(Comparator.comparingDouble(Visit::cost).thenComparingInt(Visit::cell));
        for (var entry : start.entrySet()) {
            int cell = entry.getKey();
            distances[cell] = entry.getValue().distance(point(cell));
            open.add(new Visit(cell, distances[cell]));
        }
        int end = -1;
        double best = maxDistance;
        while (!open.isEmpty()) {
            Visit visit = open.poll();
            if (visit.cost() > best) break;
            int cell = visit.cell();
            if (visit.cost() != distances[cell]) continue;
            if (goal.containsKey(cell)) {
                double score = visit.cost() + goal.get(cell).distance(point(cell));
                if (score < best) { end = cell; best = score; }
            }
            int x = cell % side, y = cell / side;
            for (int i = 0; i < STEPS.length; i++) {
                int dx = STEPS[i][0], dy = STEPS[i][1], nx = x + dx, ny = y + dy;
                if (nx < 0 || nx >= side || ny < 0 || ny >= side) continue;
                int next = ny * side + nx;
                double cost = visit.cost() + pitch * (dx != 0 && dy != 0 ? Math.sqrt(2) : 1);
                if (cost < best && cost < distances[next] && passable(cell, next, i)) {
                    distances[next] = cost;
                    parent[next] = cell;
                    open.add(new Visit(next, cost));
                }
            }
        }
        if (end == -1) return null;
        var path = new ArrayList<Coordinate>();
        path.add(goal.get(end));
        for (int cell = end; cell != -1; cell = parent[cell]) {
            path.add(point(cell));
            if (parent[cell] == -1) path.add(start.get(cell));
        }
        var smoothed = new ArrayList<Coordinate>();
        for (int index = 0; index < path.size() - 1; ) {
            smoothed.add(path.get(index));
            int next = Math.min(index + 6, path.size() - 1);
            while (next > index + 1 && !site.dry(path.get(index), path.get(next))) next--;
            index = next;
        }
        smoothed.add(path.getLast());
        var clean = new ArrayList<Coordinate>();
        for (Coordinate p : smoothed) if (clean.isEmpty() || !clean.getLast().equals2D(p)) clean.add(p);
        return clean.size() < 2 ? null : new SketchNetwork.Road(line(clean.toArray(Coordinate[]::new)),
                SketchNetwork.RoadClass.COLLECTOR, false);
    }

    private Coordinate point(int cell) { return new Coordinate(origin + (cell % side) * pitch, origin + (cell / side) * pitch); }

    private boolean dry(int cell) {
        if (dry[cell] == 0) {
            if (compact) {
                parcels[cell] = site.dryParcel(point(cell));
                dry[cell] = (byte) (parcels[cell] == null ? -1 : 1);
            } else dry[cell] = (byte) (site.dry(point(cell)) ? 1 : -1);
        }
        return dry[cell] == 1;
    }

    private boolean passable(int cell, int next, int direction) {
        if (links[direction][cell] == 0) {
            if (compact) {
                byte result = (byte) (dry(next) && parcels[next] == parcels[cell] && dryLink(cell, point(cell), point(next)) ? 1 : -1);
                links[direction][cell] = result;
                links[direction < 4 ? (direction + 2) % 4 : 11 - direction][next] = result;
            } else {
                links[direction][cell] = (byte) (dry(next) && site.dry(point(cell), point(next)) ? 1 : -1);
            }
        }
        return links[direction][cell] == 1;
    }

    private boolean dryLink(int cell, Coordinate station, Coordinate target) {
        return compact ? parcels[cell].covers(line(station, target)) : site.dry(station, target);
    }
}
