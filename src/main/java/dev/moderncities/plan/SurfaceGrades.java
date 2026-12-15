package dev.moderncities.plan;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.function.IntPredicate;

/** Fits the street network before fitting the softer ground around it. */
final class SurfaceGrades {
    private static final int PRECISION = 100;
    private static final int BANK_APPROACH = 68;
    private static final int UNBOUNDED = 100_000;
    private static final int[] CARDINAL_RISE = {0, 11, 9, 7};
    private static final int[] DIAGONAL_RISE = {0, 15, 12, 10};

    private record Height(int cell, int value) {}

    private SurfaceGrades() {}

    static double[] design(CityLayout layout, Relief relief, short[] surface, byte[] road, int[] junction, int width) {
        int[] nearest = nearestWater(layout, width, false);
        int[] lower = new int[surface.length];
        int[] high = new int[surface.length];
        int[] bank = new int[surface.length];
        int[] ceiling = new int[surface.length];
        int minX = layout.x() - layout.extent();
        int minZ = layout.z() - layout.extent();
        for (int index = 0; index < surface.length; index++) {
            int x = minX + index % width;
            int z = minZ + index / width;
            double broad = relief.at(x, z) + 1;
            int source = nearest[index];
            int water = source < 0 ? CityLayout.DRY : layout.water(minX + source % width, minZ + source / width);
            double target = broad;
            double distance = Double.POSITIVE_INFINITY;
            if (water != CityLayout.DRY) {
                distance = Math.hypot(index % width - source % width, index / width - source / width);
                double t = Math.clamp((distance - 3) / BANK_APPROACH, 0, 1);
                target = Relief.interpolate(water + 3.0, broad, t * t * (3 - 2 * t));
            }
            lower[index] = high[index] = (int) Math.round(target * PRECISION);
            int wet = layout.water(x, z);
            int shore = layout.bankLevel(x, z);
            int actualWater = Math.max(wet, shore);
            bank[index] = actualWater == CityLayout.DRY ? -UNBOUNDED : (actualWater + (wet == CityLayout.DRY ? 2 : 3)) * PRECISION;
            ceiling[index] = actualWater == CityLayout.DRY ? UNBOUNDED : (actualWater + 4) * PRECISION;
            if (distance <= 4 && Math.hypot(x - layout.x(), z - layout.z()) >= layout.radius() - 16) {
                ceiling[index] = Math.min(ceiling[index], (water + 5) * PRECISION);
            }
            surface[index] = (short) Math.round(2 * target);
        }

        envelope(lower, road, junction, width, -1);
        envelope(high, road, junction, width, 1);
        envelope(bank, road, junction, width, -1);
        envelope(ceiling, road, junction, width, 1);
        for (int cell = 0; cell < surface.length; cell++) {
            if (road[cell] != 0) {
                high[cell] = Math.max(bank[cell], Math.min(ceiling[cell], (lower[cell] + high[cell]) / 2));
                surface[cell] = (short) Math.round(high[cell] * 2.0 / PRECISION);
            }
        }
        return maxima(high, road, junction, width);
    }

    private static double[] maxima(int[] heights, byte[] road, int[] junction, int width) {
        double[] maxima = new double[4];
        for (int cell = 0; cell < road.length; cell++) {
            if (road[cell] == 0) {
                continue;
            }
            for (int row = 0; row <= 1; row++) {
                for (int column = row == 0 ? 1 : -1; column <= 1; column++) {
                    int next = cell + row * width + column;
                    if (road[next] == 0) {
                        continue;
                    }
                    int kind = Math.max(road[cell], road[next]) - 1;
                    if (junction[cell] != 0 && junction[cell] == junction[next]) {
                        kind = 3;
                    }
                    double grade = Math.abs(heights[next] - heights[cell]) / Math.hypot(row, column);
                    maxima[kind] = Math.max(maxima[kind], grade);
                }
            }
        }
        return maxima;
    }

    // Shortest-path envelopes bound the change along every paved plan edge. A junction has zero
    // rise internally, so its height is propagated into the approaches before slab rounding.
    private static void envelope(int[] values, byte[] road, int[] junction, int width, int direction) {
        var queue = new PriorityQueue<Height>(Comparator.comparingInt(Height::value));
        for (int cell = 0; cell < values.length; cell++) {
            if (road[cell] != 0 && Math.abs(values[cell]) < UNBOUNDED) {
                queue.add(new Height(cell, direction * values[cell]));
            }
        }
        while (!queue.isEmpty()) {
            Height from = queue.remove();
            if (from.value() != direction * values[from.cell()]) {
                continue;
            }
            for (int row = -1; row <= 1; row++) {
                for (int column = -1; column <= 1; column++) {
                    int to = from.cell() + row * width + column;
                    if (road[to] == 0 || to == from.cell()) {
                        continue;
                    }
                    int kind = Math.max(road[from.cell()], road[to]);
                    int rise = row == 0 || column == 0 ? CARDINAL_RISE[kind] : DIAGONAL_RISE[kind];
                    if (junction[to] != 0 && junction[to] == junction[from.cell()]) {
                        rise = 0;
                    }
                    int limit = from.value() + rise;
                    if (limit < direction * values[to]) {
                        values[to] = direction * limit;
                        queue.add(new Height(to, limit));
                    }
                }
            }
        }
    }

    static int[] nearestWater(CityLayout layout, int width, boolean majorOnly) {
        return nearest(width, i -> {
            int x = layout.x() - layout.extent() + i % width;
            int z = layout.z() - layout.extent() + i / width;
            return majorOnly ? layout.majorWater(x, z) : layout.water(x, z) != CityLayout.DRY;
        });
    }

    static int[] nearest(int width, IntPredicate anchor) {
        int[] nearest = new int[width * width];
        Arrays.fill(nearest, -1);
        var queue = new ArrayDeque<Integer>();
        for (int i = 0; i < nearest.length; i++) {
            if (anchor.test(i)) {
                nearest[i] = i;
                queue.addLast(i);
            }
        }
        while (!queue.isEmpty()) {
            int i = queue.removeFirst();
            if (i % width > 0) {
                visit(nearest, queue, i, i - 1);
            }
            if (i % width < width - 1) {
                visit(nearest, queue, i, i + 1);
            }
            if (i >= width) {
                visit(nearest, queue, i, i - width);
            }
            if (i + width < nearest.length) {
                visit(nearest, queue, i, i + width);
            }
        }
        return nearest;
    }

    private static void visit(int[] nearest, ArrayDeque<Integer> queue, int from, int next) {
        if (nearest[next] == -1) {
            nearest[next] = nearest[from];
            queue.addLast(next);
        }
    }
}
