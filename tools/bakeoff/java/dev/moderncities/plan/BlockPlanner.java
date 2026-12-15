package dev.moderncities.plan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import dev.moderncities.plan.CityPlan.Block;
import dev.moderncities.plan.CityPlan.District;
import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.Street;
import dev.moderncities.plan.CityPlan.StreetClass;
import dev.moderncities.plan.CityPlan.Water;
import dev.moderncities.plan.SiteSelector.Site;

final class BlockPlanner {
    private record Edge(Point from, Point to, StreetClass streetClass) {}

    private final Terrain terrain;
    private final Site site;
    private final Water water;
    private final SplittableRandom random;

    BlockPlanner(Terrain terrain, Site site, Water water, SplittableRandom random) {
        this.terrain = terrain;
        this.site = site;
        this.water = water;
        this.random = random;
    }

    List<Block> plan(List<Street> streets) {
        List<Edge> edges = new ArrayList<>();
        Map<Point, List<Edge>> outgoing = new HashMap<>();
        for (Street street : streets) {
            addEdge(edges, outgoing, new Edge(street.start(), street.end(), street.streetClass()));
            addEdge(edges, outgoing, new Edge(street.end(), street.start(), street.streetClass()));
        }
        for (List<Edge> exits : outgoing.values()) {
            exits.sort(Comparator.comparingDouble(edge ->
                    Math.atan2(edge.to().z() - edge.from().z(), edge.to().x() - edge.from().x())));
        }

        Set<Edge> seen = new HashSet<>();
        List<Block> blocks = new ArrayList<>();
        for (Edge start : edges) {
            if (seen.contains(start)) {
                continue;
            }
            List<Point> boundary = new ArrayList<>();
            boolean arterial = false;
            Edge edge = start;
            while (seen.add(edge)) {
                boundary.add(edge.from());
                arterial |= edge.streetClass() == StreetClass.ARTERIAL;
                List<Edge> exits = outgoing.get(edge.to());
                int reverse = exits.indexOf(new Edge(edge.to(), edge.from(), edge.streetClass()));
                edge = exits.get(Math.floorMod(reverse - 1, exits.size()));
            }
            if (edge.equals(start) && signedArea(boundary) > 1) {
                blocks.add(new Block(boundary, district(boundary, arterial)));
            }
        }
        return blocks;
    }

    private void addEdge(List<Edge> edges, Map<Point, List<Edge>> outgoing, Edge edge) {
        edges.add(edge);
        outgoing.computeIfAbsent(edge.from(), ignored -> new ArrayList<>()).add(edge);
    }

    private double signedArea(List<Point> points) {
        double area = 0;
        Point previous = points.getLast();
        for (Point point : points) {
            area += (previous.x() - site.x()) * (point.z() - site.z())
                    - (point.x() - site.x()) * (previous.z() - site.z());
            previous = point;
        }
        return area / 2;
    }

    private District district(List<Point> points, boolean arterial) {
        double x = points.stream().mapToDouble(Point::x).average().orElseThrow();
        double z = points.stream().mapToDouble(Point::z).average().orElseThrow();
        Point middle = new Point(x, z);
        double distance = Math.hypot(x - site.x(), z - site.z()) / site.radius();
        double centreRadius = Math.clamp(site.radius() / 1800.0 + 0.16, 0.22, 0.43);
        boolean wet = water.covers(middle) || terrain.at(x, z).water();
        boolean waterfront = points.stream().anyMatch(point -> water.covers(middle.toward(point, 0.72)));
        if (wet || (waterfront && random.nextDouble() < 0.67)) {
            return District.PARK;
        }
        if (distance < centreRadius) {
            return District.CENTRE;
        }
        if (arterial && distance < 0.72) {
            return District.COMMERCIAL;
        }
        return distance > 0.36 && random.nextDouble() < 0.11 ? District.PARK : District.RESIDENTIAL;
    }
}
