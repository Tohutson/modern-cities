package dev.moderncities.plan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import dev.moderncities.plan.CityPlan.Bridge;
import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.Street;
import dev.moderncities.plan.CityPlan.StreetClass;
import dev.moderncities.plan.CityPlan.Water;
import dev.moderncities.plan.SiteSelector.Site;

final class StreetPlanner {
    private static final int BRIDGE_SAMPLE_STEP = 2;
    private static final int BRIDGE_BANK_MARGIN = 3;

    private record Corridor(double offset, StreetClass streetClass) {}

    private final Terrain terrain;
    private final Site site;
    private final Water water;
    private final SplittableRandom random;

    StreetPlanner(Terrain terrain, Site site, Water water, SplittableRandom random) {
        this.terrain = terrain;
        this.site = site;
        this.water = water;
        this.random = random;
    }

    List<Street> plan() {
        List<Corridor> columns = corridors();
        List<Corridor> rows = corridors();
        Point[][] junctions = junctions(columns, rows);
        List<Street> streets = new ArrayList<>();
        for (int row = 0; row < rows.size(); row++) {
            connect(streets, junctions[row], rows.get(row).streetClass(), row == 0 || row == rows.size() - 1);
        }
        for (int column = 0; column < columns.size(); column++) {
            Point[] line = new Point[rows.size()];
            for (int row = 0; row < rows.size(); row++) {
                line[row] = junctions[row][column];
            }
            connect(streets, line, columns.get(column).streetClass(), column == 0 || column == columns.size() - 1);
        }
        List<Street> network = connectedNetwork(streets);
        if (network.isEmpty()) {
            throw new IllegalStateException("No connected streets fit the selected site");
        }
        return network;
    }

    private List<Corridor> corridors() {
        double radius = site.radius();
        double centreSpacing = Math.clamp(67 - radius * 0.057, 35, 58);
        double arterialOffset = random.nextDouble(-0.32, 0.32) * centreSpacing;
        List<Corridor> corridors = new ArrayList<>();
        corridors.add(new Corridor(arterialOffset, StreetClass.ARTERIAL));
        for (int sign : new int[] {-1, 1}) {
            double distance = 0;
            int count = 0;
            while (distance < radius * 1.12) {
                double expansion = Math.clamp((distance / radius - 0.25) / 0.62, 0, 1);
                double spacing = centreSpacing + (78 - centreSpacing) * expansion;
                distance += spacing * random.nextDouble(0.80, 1.20);
                count++;
                StreetClass streetClass = StreetClass.LOCAL;
                if (count % 3 == 0) {
                    streetClass = count == 6 ? StreetClass.ARTERIAL : StreetClass.COLLECTOR;
                } else if (radius < 260 && count == 2) {
                    streetClass = StreetClass.COLLECTOR;
                }
                corridors.add(new Corridor(arterialOffset + sign * distance, streetClass));
            }
        }
        corridors.sort((first, second) -> Double.compare(first.offset(), second.offset()));
        return corridors;
    }

    private Point[][] junctions(List<Corridor> columns, List<Corridor> rows) {
        Point[][] points = new Point[rows.size()][columns.size()];
        double angle = random.nextDouble(-Math.PI / 4, Math.PI / 4);
        double radius = site.radius() - 7;
        for (int row = 0; row < rows.size(); row++) {
            for (int column = 0; column < columns.size(); column++) {
                double x = normalized(columns, column);
                double z = normalized(rows, row);
                double east = radius * x * Math.sqrt(1 - z * z / 2);
                double south = radius * z * Math.sqrt(1 - x * x / 2);
                points[row][column] = new Point(site.x() + east * Math.cos(angle) - south * Math.sin(angle),
                        site.z() + east * Math.sin(angle) + south * Math.cos(angle));
            }
        }
        return points;
    }

    private static double normalized(List<Corridor> corridors, int index) {
        double offset = corridors.get(index).offset();
        double bound = offset < 0 ? -corridors.getFirst().offset() : corridors.getLast().offset();
        return offset / bound;
    }

    private void connect(List<Street> streets, Point[] line, StreetClass streetClass, boolean perimeter) {
        for (int index = 1; index < line.length; index++) {
            Point start = line[index - 1];
            Point end = line[index];
            if (perimeter) {
                addPerimeterArc(streets, start, end);
                continue;
            }
            List<Bridge> bridges = bridges(start, end);
            double length = start.distance(end);
            boolean fits = bridges.stream()
                    .allMatch(bridge -> (bridge.end() - bridge.start()) * length <= streetClass.maxBridgeSpan());
            if (fits || streetClass != StreetClass.LOCAL) {
                // Through roads carry the crossings. Local roads stop at the adjacent through road.
                if (bridges.isEmpty() || streetClass != StreetClass.LOCAL || (!isWet(start) && !isWet(end))) {
                    streets.add(new Street(start, end, streetClass, bridges));
                }
            }
        }
    }

    private void addPerimeterArc(List<Street> streets, Point start, Point end) {
        double radius = site.radius() - 7;
        double angle = Math.atan2(start.z() - site.z(), start.x() - site.x());
        double sweep = Math.IEEEremainder(Math.atan2(end.z() - site.z(), end.x() - site.x()) - angle, Math.TAU);
        int pieces = (int) Math.ceil(Math.abs(sweep) * radius / 18);
        Point previous = start;
        for (int index = 1; index <= pieces; index++) {
            double nextAngle = angle + sweep * index / pieces;
            Point next = index == pieces ? end : new Point(site.x() + radius * Math.cos(nextAngle),
                    site.z() + radius * Math.sin(nextAngle));
            streets.add(new Street(previous, next, StreetClass.LOCAL, bridges(previous, next)));
            previous = next;
        }
    }

    private boolean isWet(Point point) {
        return water.covers(point) || terrain.at(point.x(), point.z()).water();
    }

    private List<Bridge> bridges(Point start, Point end) {
        double length = start.distance(end);
        int steps = (int) Math.ceil(length / BRIDGE_SAMPLE_STEP);
        double margin = BRIDGE_BANK_MARGIN / length;
        List<Bridge> bridges = new ArrayList<>();
        double wetFrom = -1;
        for (int index = 1; index <= steps; index++) {
            double fraction = (double) index / steps;
            boolean wet = isWet(start.toward(end, fraction));
            if (wet && wetFrom < 0) {
                wetFrom = Math.max(0, fraction - 0.5 / steps - margin);
            } else if (!wet && wetFrom >= 0) {
                double wetTo = Math.min(1, fraction - 0.5 / steps + margin);
                if (!bridges.isEmpty() && bridges.getLast().end() >= wetFrom) {
                    wetFrom = bridges.removeLast().start();
                }
                bridges.add(new Bridge(wetFrom, wetTo));
                wetFrom = -1;
            }
        }
        if (wetFrom >= 0) {
            bridges.add(new Bridge(wetFrom, 1));
        }
        return bridges;
    }

    private List<Street> connectedNetwork(List<Street> streets) {
        Map<Point, List<Point>> neighbors = new HashMap<>();
        for (Street street : streets) {
            neighbors.computeIfAbsent(street.start(), ignored -> new ArrayList<>()).add(street.end());
            neighbors.computeIfAbsent(street.end(), ignored -> new ArrayList<>()).add(street.start());
        }
        Set<Point> visited = new HashSet<>();
        Set<Point> largest = Set.of();
        for (Street street : streets) {
            if (!visited.add(street.start())) {
                continue;
            }
            Set<Point> component = new HashSet<>();
            ArrayDeque<Point> queue = new ArrayDeque<>();
            queue.add(street.start());
            while (!queue.isEmpty()) {
                Point current = queue.removeFirst();
                component.add(current);
                for (Point neighbor : neighbors.get(current)) {
                    if (visited.add(neighbor)) {
                        queue.addLast(neighbor);
                    }
                }
            }
            if (component.size() > largest.size()) {
                largest = component;
            }
        }
        Set<Point> network = largest;
        return streets.stream().filter(street -> network.contains(street.start())).toList();
    }
}
