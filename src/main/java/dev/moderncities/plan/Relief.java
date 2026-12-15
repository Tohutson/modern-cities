package dev.moderncities.plan;

import java.util.stream.IntStream;

import dev.moderncities.plan.SiteSelector.Site;

/** Broad vanilla topography sampled before grading streets and banks. */
final class Relief {
    private static final int KNOT_STEP = 32;
    private static final int FILTER_RADIUS = 144;
    private static final double SIGMA = 60;
    private static final double MAX_KNOT_GRADE = 0.10;

    private final int x;
    private final int z;
    private final double[][] heights;

    private Relief(int x, int z, double[][] heights) {
        this.x = x;
        this.z = z;
        this.heights = heights;
    }

    static Relief fromVanilla(Site site, Terrain terrain) {
        int knots = Math.ceilDiv(site.radius() + site.blendWidth(), KNOT_STEP) + 1;
        int x = site.x() - knots * KNOT_STEP;
        int z = site.z() - knots * KNOT_STEP;
        double[][] heights = new double[2 * knots + 1][2 * knots + 1];
        IntStream.range(0, heights.length).parallel().forEach(iz -> {
            for (int ix = 0; ix < heights.length; ix++) {
                heights[iz][ix] = broadHeight(terrain, x + ix * KNOT_STEP, z + iz * KNOT_STEP);
            }
        });
        double maxRise = MAX_KNOT_GRADE * KNOT_STEP;
        double largest = maxRise;
        for (int iz = 0; iz < heights.length; iz++) {
            for (int ix = 0; ix < heights.length; ix++) {
                double here = heights[iz][ix];
                if (ix > 0) {
                    largest = Math.max(largest, Math.abs(here - heights[iz][ix - 1]));
                }
                if (iz > 0) {
                    largest = Math.max(largest, Math.abs(here - heights[iz - 1][ix]));
                }
            }
        }
        double centre = heights[knots][knots];
        for (double[] row : heights) {
            for (int ix = 0; ix < row.length; ix++) {
                row[ix] = centre + (row[ix] - centre) * maxRise / largest;
            }
        }
        return new Relief(x, z, heights);
    }

    private static double broadHeight(Terrain terrain, int x, int z) {
        double sum = 0;
        double weight = 0;
        for (int dz = -FILTER_RADIUS; dz <= FILTER_RADIUS; dz += KNOT_STEP / 2) {
            for (int dx = -FILTER_RADIUS; dx <= FILTER_RADIUS; dx += KNOT_STEP / 2) {
                int distance = dx * dx + dz * dz;
                if (distance <= FILTER_RADIUS * FILTER_RADIUS) {
                    double contribution = Math.exp(-distance / (2 * SIGMA * SIGMA));
                    sum += terrain.at(x + dx, z + dz).height() * contribution;
                    weight += contribution;
                }
            }
        }
        return sum / weight;
    }

    double at(double worldX, double worldZ) {
        double ix = (worldX - x) / KNOT_STEP;
        double iz = (worldZ - z) / KNOT_STEP;
        int column = (int) ix;
        int row = (int) iz;
        double a = Relief.interpolate(heights[row][column], heights[row][column + 1], ix - column);
        double b = Relief.interpolate(heights[row + 1][column], heights[row + 1][column + 1], ix - column);
        return Relief.interpolate(a, b, iz - row);
    }

    static double interpolate(double start, double end, double amount) {
        return start + (end - start) * amount;
    }

    int waterLevel(CityPlan.Water water, Terrain terrain) {
        var outlet = water.river().getLast();
        var terminal = terrain.at(outlet.x(), outlet.z());
        if (water.joinsVanilla() && terminal.water()) {
            return terminal.height();
        }
        double lowest = water.river().stream().mapToDouble(point -> at(point.x(), point.z())).min().orElseThrow();
        return (int) Math.floor(lowest) - 2;
    }
}
