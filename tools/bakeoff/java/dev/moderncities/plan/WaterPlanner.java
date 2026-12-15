package dev.moderncities.plan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.SplittableRandom;

import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.Water;
import dev.moderncities.plan.SiteSelector.Site;

final class WaterPlanner {
    private static final int STEP = Terrain.SAMPLE_STEP;
    private static final int MAX_OUTLETS = 8;
    private static final int MAX_OUTLET_CUT = 14;

    private record SearchNode(int index, double estimate) {}
    private record Shore(Point point, double preference) {}

    private final Terrain terrain;
    private final Site site;
    private final Relief relief;
    private final SplittableRandom random;
    private final Point centre;
    private final int extent;
    private final int side;
    private final double riverWidth;

    WaterPlanner(Terrain terrain, Site site, Relief relief, SplittableRandom random) {
        this(terrain, site, relief, random, 9 + site.radius() * 0.023);
    }

    WaterPlanner(Terrain terrain, Site site, Relief relief, SplittableRandom random, double riverWidth) {
        this.terrain = terrain;
        this.site = site;
        this.relief = relief;
        this.random = random;
        this.centre = new Point(site.x(), site.z());
        this.extent = (site.radius() + site.blendWidth()) / STEP;
        this.side = extent * 2 + 1;
        this.riverWidth = riverWidth;
    }

    Water plan() {
        double bearing = random.nextDouble(Math.TAU);
        double meander = random.nextBoolean() ? 1 : -1;
        for (Point outlet : outlets(bearing)) {
            Point head = inland(heading(outlet) + Math.PI, 0.68);
            if (!nearRelief(head, terrain.at(outlet.x(), outlet.z()).height())) {
                continue;
            }
            List<Point> route = route(head, outlet, meander, true);
            if (!route.isEmpty()) {
                return new Water(smooth(route), riverWidth, lake(head, route.get(1), 0.78), true);
            }
        }

        for (int attempt = 0; attempt < 6; attempt++) {
            double angle = bearing + attempt * Math.TAU / 6;
            Point head = inland(angle + Math.PI, 0.68);
            Point mouth = inland(angle, 0.67);
            List<Point> route = route(head, mouth, meander, false);
            if (!route.isEmpty()) {
                return new Water(smooth(route), riverWidth, lake(mouth, route.get(route.size() - 2), 1.15), false);
            }
        }
        throw new IllegalStateException("Could not route a river across the selected site");
    }

    private List<Point> outlets(double bearing) {
        List<Shore> candidates = new ArrayList<>();
        double limit = site.radius() + site.blendWidth() - riverWidth / 2;
        for (int z = -extent; z <= extent; z++) {
            for (int x = -extent; x <= extent; x++) {
                double distance = Math.hypot(x, z) * STEP;
                if (distance > limit) {
                    continue;
                }
                Point point = new Point(centre.x() + x * STEP, centre.z() + z * STEP);
                Terrain.Column column = terrain.at(point.x(), point.z());
                if (!column.water() || !nearRelief(point, column.height()) || !isShore(point)) {
                    continue;
                }
                double insidePenalty = distance < site.radius() ? site.blendWidth() : 0;
                double bearingPenalty = (1 - Math.cos(heading(point) - bearing)) * STEP;
                double preference = insidePenalty + Math.abs(distance - site.radius()) + bearingPenalty;
                candidates.add(new Shore(point, preference));
            }
        }
        candidates.sort(Comparator.comparingDouble(Shore::preference)
                .thenComparingDouble(shore -> shore.point().x()).thenComparingDouble(shore -> shore.point().z()));
        List<Point> outlets = new ArrayList<>();
        for (Shore candidate : candidates) {
            if (outlets.stream().noneMatch(outlet -> outlet.distance(candidate.point()) < 4 * STEP)) {
                outlets.add(candidate.point());
                if (outlets.size() == MAX_OUTLETS) {
                    break;
                }
            }
        }
        return outlets;
    }

    private boolean isShore(Point point) {
        int wetNeighbors = 0;
        for (int direction = 0; direction < 4; direction++) {
            double angle = direction * Math.PI / 2;
            if (terrain.at(point.x() + Math.cos(angle) * STEP, point.z() + Math.sin(angle) * STEP).water()) {
                wetNeighbors++;
            }
        }
        return wetNeighbors > 0 && wetNeighbors < 4;
    }

    private Point inland(double angle, double radiusFraction) {
        Point best = centre;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int radial = 0; radial < 4; radial++) {
            double radius = site.radius() * (radiusFraction - 0.09 * radial);
            for (int angular = -3; angular <= 3; angular++) {
                double direction = angle + angular * 0.18;
                Point point = new Point(terrain.snapX(centre.x() + Math.cos(direction) * radius),
                        terrain.snapZ(centre.z() + Math.sin(direction) * radius));
                Terrain.Column column = terrain.at(point.x(), point.z());
                if (!column.water() && !column.ocean()) {
                    double score = radial * 6 + Math.abs(angular) * 3 + column.height() * 0.20;
                    if (score < bestScore) {
                        best = point;
                        bestScore = score;
                    }
                }
            }
        }
        return best;
    }

    private List<Point> route(Point start, Point end, double meander, boolean joinsVanilla) {
        int first = index(start);
        int last = index(end);
        if (first == last) {
            return List.of();
        }

        double[] costs = new double[side * side];
        Arrays.fill(costs, Double.POSITIVE_INFINITY);
        int[] parent = new int[costs.length];
        Arrays.fill(parent, -1);
        boolean[] visited = new boolean[costs.length];
        PriorityQueue<SearchNode> search = new PriorityQueue<>(
                Comparator.comparingDouble(SearchNode::estimate).thenComparingInt(SearchNode::index));
        costs[first] = 0;
        int outletHeight = terrain.at(end.x(), end.z()).height();
        search.add(new SearchNode(first, start.distance(end)));
        while (!search.isEmpty()) {
            int current = search.remove().index();
            if (visited[current]) {
                continue;
            }
            if (current == last) {
                return trace(parent, last);
            }
            visited[current] = true;
            Point from = point(current);
            Terrain.Column column = terrain.at(from.x(), from.z());
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int x = current % side + dx;
                    int z = current / side + dz;
                    if (x < 0 || z < 0 || x >= side || z >= side) {
                        continue;
                    }
                    int next = z * side + x;
                    if (visited[next]) {
                        continue;
                    }
                    Point to = point(next);
                    if (!canRoute(to, end, joinsVanilla) || (joinsVanilla && !nearRelief(to, outletHeight))) {
                        continue;
                    }
                    Terrain.Column neighbor = terrain.at(to.x(), to.z());
                    if (next != last && (neighbor.water() || neighbor.ocean())) {
                        continue;
                    }
                    double cost = costs[current] + from.distance(to) + 1.25 * Math.abs(neighbor.height() - column.height())
                            + meanderCost(start, end, to, meander);
                    if (cost < costs[next]) {
                        costs[next] = cost;
                        parent[next] = current;
                        search.add(new SearchNode(next, cost + to.distance(end)));
                    }
                }
            }
        }
        return List.of();
    }

    private boolean nearRelief(Point point, int waterHeight) {
        return Math.abs(relief.at(point.x(), point.z()) - waterHeight) <= MAX_OUTLET_CUT;
    }

    private boolean canRoute(Point point, Point end, boolean joinsVanilla) {
        double distance = point.distance(centre);
        if (distance <= site.radius() - riverWidth / 2) {
            return true;
        }
        if (!joinsVanilla || distance > site.radius() + site.blendWidth() - riverWidth / 2) {
            return false;
        }
        return Math.cos(heading(point) - heading(end)) >= 0.92;
    }

    private double meanderCost(Point start, Point end, Point point, double meander) {
        double dx = end.x() - start.x();
        double dz = end.z() - start.z();
        double length = start.distance(end);
        double px = point.x() - start.x();
        double pz = point.z() - start.z();
        double along = (dx * px + dz * pz) / (length * length);
        double across = (dx * pz - dz * px) / length;
        double target = meander * site.radius() * 0.13 * Math.sin(along * Math.TAU);
        return Math.abs(across - target) / site.radius() * STEP * 2.0;
    }

    private int index(Point point) {
        int x = (int) (point.x() - centre.x()) / STEP + extent;
        int z = (int) (point.z() - centre.z()) / STEP + extent;
        return z * side + x;
    }

    private Point point(int index) {
        return new Point(centre.x() + (index % side - extent) * STEP, centre.z() + (index / side - extent) * STEP);
    }

    private double heading(Point point) {
        return Math.atan2(point.z() - centre.z(), point.x() - centre.x());
    }

    private List<Point> trace(int[] parent, int end) {
        List<Point> route = new ArrayList<>();
        for (int current = end; current != -1; current = parent[current]) {
            route.add(point(current));
        }
        Collections.reverse(route);
        return route;
    }

    private List<Point> smooth(List<Point> route) {
        List<Point> points = new ArrayList<>();
        points.add(route.getFirst());
        for (int index = 1; index < route.size() - 1; index++) {
            Point previous = route.get(index - 1);
            Point current = route.get(index);
            Point next = route.get(index + 1);
            if ((current.x() - previous.x()) * (next.z() - current.z())
                    != (current.z() - previous.z()) * (next.x() - current.x())) {
                points.add(current.toward(previous, 0.30));
                points.add(current.toward(next, 0.30));
            }
        }
        points.add(route.getLast());
        return points;
    }

    private List<Point> lake(Point centre, Point adjoiningRiver, double size) {
        double angle = Math.atan2(adjoiningRiver.z() - centre.z(), adjoiningRiver.x() - centre.x());
        double radius = Math.max(14, site.radius() * 0.065) * size;
        double phase = random.nextDouble(Math.TAU);
        List<Point> rim = new ArrayList<>();
        for (int index = 0; index < 36; index++) {
            double theta = index * Math.TAU / 36;
            double edge = 1 + 0.14 * Math.sin(3 * theta + phase) + 0.09 * Math.cos(5 * theta - phase);
            double x = radius * 1.35 * edge * Math.cos(theta);
            double z = radius * 0.83 * edge * Math.sin(theta);
            rim.add(new Point(centre.x() + x * Math.cos(angle) - z * Math.sin(angle),
                    centre.z() + x * Math.sin(angle) + z * Math.cos(angle)));
        }
        return rim;
    }
}
