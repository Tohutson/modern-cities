package dev.moderncities.plan;

import java.awt.geom.Path2D;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

import dev.moderncities.plan.CityPlan.District;
import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.Street;
import dev.moderncities.plan.CityPlan.StreetClass;
import dev.moderncities.plan.SiteSelector.Site;

/** The block-resolution ground plan. The preview and chunk generator read the same cells. */
public final class CityLayout {
    public static final int PRODUCTION_RADIUS_CAP = 1024;
    public static final int DRY = Short.MIN_VALUE;
    public static final int SIDEWALK = 4;
    private static final int VERSION = 6;
    private static final int DESIGNED_VERSION = 7;
    public static final int WHITE_PAINT = 1;
    public static final int YELLOW_PAINT = 2;
    public static final int CURB = 3;
    private static final int RAIL = 4;
    private static final int RAIL_CORNER = 5;
    private static final int EDGE_PARK = 18;
    private static final int WATERFRONT_PARK = 6;
    private static final int NATIVE_RIM_DEPTH = 20;
    private static final int QUAY_RADIUS = 6;
    private static final int PIER_SPACING = 14;
    private static final int MAX_DECK_RUN = 18;

    private final int x, z, radius, blend, width;
    private final int version;
    private final byte[] rings;
    private final int firstChunkX, firstChunkZ, chunkColumns, chunkRows;
    private final boolean[] occupiedChunks;
    private double[] gradeMaxima;
    private int blendConflicts;
    private final boolean[] failedSectors = new boolean[SiteSelector.EDGE_SAMPLES];
    private final short[] surface;
    private final short[] base;
    private final short[] water;
    private final boolean[] majorWater;
    private int loweredPools;
    private final short[] grades;
    private final byte[] paving;
    private final byte[] zones;
    private final byte[] flags;
    private final byte[] dressing;
    private static final int BUILT_WATER = 1;
    private static final int KEPT_WATER = 2;
    private static final int WATERFRONT = 4;
    private static final int PIER = 8;
    private static final int JUNCTION = 16;
    private static final int WEIR = 32;

    private record Junction(int degree, int width, double shortest) {
        Junction add(Street street) {
            return new Junction(degree + 1, Math.max(width, street.streetClass().width()),
                    Math.min(shortest, street.start().distance(street.end())));
        }
    }

    private CityLayout(int x, int z, int radius, int blend, int version, byte[] rings) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.blend = blend;
        this.version = version;
        this.rings = rings;
        firstChunkX = (x - extent()) >> 4;
        firstChunkZ = (z - extent()) >> 4;
        chunkColumns = ((x + extent()) >> 4) - firstChunkX + 1;
        chunkRows = ((z + extent()) >> 4) - firstChunkZ + 1;
        occupiedChunks = new boolean[chunkColumns * chunkRows];
        for (int row = 0; row < chunkRows; row++) {
            for (int column = 0; column < chunkColumns; column++) {
                int minX = (firstChunkX + column) << 4;
                int minZ = (firstChunkZ + row) << 4;
                occupiedChunks[row * chunkColumns + column] = intersects(minX, minZ, minX + 15, minZ + 15);
            }
        }
        width = 2 * extent() + 1;
        surface = new short[width * width];
        base = new short[width * width];
        grades = new short[width * width];
        water = new short[width * width];
        majorWater = new boolean[width * width];
        Arrays.fill(water, (short) DRY);
        paving = new byte[width * width];
        zones = new byte[width * width];
        flags = new byte[width * width];
        dressing = new byte[width * width];
    }

    public static CityLayout create(CityPlan plan, Terrain terrain, Terrain.Source exact) {
        Site site = plan.site();
        var relief = plan.relief();
        var layout = new CityLayout(site.x(), site.z(), site.radius(), site.blendWidth(), VERSION, site.rings());
        layout.survey(plan.water(), relief.waterLevel(plan.water(), terrain), exact);
        layout.fitEngineeredWater();
        layout.levelConnectedWater();
        layout.fitPerchedPools();
        layout.regularizeShore();
        for (var block : plan.blocks()) {
            layout.zone(block);
        }
        byte[] road = new byte[layout.paving.length];
        for (Street street : plan.streets()) {
            layout.pave(street, road);
        }
        int[] junctions = layout.junctions(plan.streets());
        layout.gradeMaxima = SurfaceGrades.design(layout, relief, layout.surface, road, junctions, layout.width);
        layout.designGround(plan.seed(), terrain);
        layout.designPiers();
        layout.dressStreets(plan.streets());
        layout.designParks();
        return layout;
    }

    /** Builder for the block-resolution plan shared with the designed-relief preview. */
    public static final class Designed {
        public record Step(int x, int z, int nextX, int nextZ, int halfBlocks) {}
        public record StepAudit(int count, List<Step> worst) {}

        private final CityLayout layout;
        private final float[] roadDistance;
        private StepAudit stepsBefore;
        private StepAudit stepsAfter;

        public Designed(int x, int z, int radius, int[] widths) {
            if (widths.length != SiteSelector.EDGE_SAMPLES) {
                throw new IllegalArgumentException("Invalid number of ring sectors");
            }
            byte[] rings = new byte[widths.length];
            int blend = 0;
            for (int i = 0; i < widths.length; i++) {
                if (widths[i] < SiteSelector.baseBlend(radius) || widths[i] > SiteSelector.MAX_BLEND) {
                    throw new IllegalArgumentException("Invalid ring width");
                }
                rings[i] = (byte) widths[i];
                blend = Math.max(blend, widths[i]);
            }
            layout = new CityLayout(x, z, radius, blend, DESIGNED_VERSION, rings);
            roadDistance = new float[layout.paving.length];
            Arrays.fill(roadDistance, Float.POSITIVE_INFINITY);
        }

        public void column(int x, int z, int halfHeight, int water, int vanillaHeight,
                District district, boolean weir) {
            if (!layout.touches(x, z)) {
                return;
            }
            int i = layout.index(x, z);
            layout.surface[i] = (short) (halfHeight + 2);
            layout.grades[i] = (short) Math.floorDiv(halfHeight, 2);
            layout.base[i] = (short) vanillaHeight;
            layout.water[i] = (short) water;
            layout.zones[i] = (byte) district.ordinal();
            if (water != DRY) {
                layout.flags[i] = BUILT_WATER;
            }
            if (weir) {
                layout.flags[i] |= WEIR;
            }
        }

        public void street(Point a, Point b, double firstHeight, double lastHeight, StreetClass street,
                boolean bridge, boolean firstJunction, boolean lastJunction) {
            double dx = b.x() - a.x(), dz = b.z() - a.z();
            double lengthSquared = dx * dx + dz * dz;
            if (lengthSquared == 0) {
                return;
            }
            double carriageway = street.width() / 2.0;
            double width = carriageway + 2;
            for (int z = (int) Math.ceil(Math.min(a.z(), b.z()) - width);
                    z <= Math.floor(Math.max(a.z(), b.z()) + width); z++) {
                for (int x = (int) Math.ceil(Math.min(a.x(), b.x()) - width);
                        x <= Math.floor(Math.max(a.x(), b.x()) + width); x++) {
                    double along = Math.clamp(((x - a.x()) * dx + (z - a.z()) * dz) / lengthSquared, 0, 1);
                    double distance = Math.hypot(x - (a.x() + along * dx), z - (a.z() + along * dz));
                    if (distance > width || !layout.inside(x, z)) {
                        continue;
                    }
                    int i = layout.index(x, z);
                    if (layout.zones[i] == District.PARK.ordinal() || (layout.flags[i] & WEIR) != 0
                            || layout.water[i] != DRY && !bridge) {
                        continue;
                    }
                    int paving = distance <= carriageway ? street.ordinal() + 1 : SIDEWALK;
                    int previous = layout.paving[i];
                    if (previous != 0 && ((previous != SIDEWALK && paving == SIDEWALK)
                            || ((previous == SIDEWALK) == (paving == SIDEWALK) && distance >= roadDistance[i]))) {
                        continue;
                    }
                    layout.paving[i] = (byte) paving;
                    roadDistance[i] = (float) distance;
                    layout.surface[i] = (short) (2 + Math.round(Math.fma(lastHeight - firstHeight, along, firstHeight)));
                    if (firstJunction && along == 0 || lastJunction && along == 1) {
                        layout.flags[i] |= JUNCTION;
                    }
                }
            }
        }

        public CityLayout finish(double[] gradeMaxima) {
            layout.gradeMaxima = gradeMaxima.clone();
            var raised = new ArrayDeque<Integer>();
            stepsBefore = inspectSteps(raised);
            while (!raised.isEmpty()) {
                int cell = raised.removeFirst();
                int height = layout.surface[cell] - 1;
                raisePaving(cell - 1, height, raised);
                raisePaving(cell + 1, height, raised);
                raisePaving(cell - layout.width, height, raised);
                raisePaving(cell + layout.width, height, raised);
            }
            joinBlend();
            stepsAfter = inspectSteps(null);
            layout.designPiers();
            return layout;
        }

        public StepAudit stepsBefore() { return stepsBefore; }
        public StepAudit stepsAfter() { return stepsAfter; }

        private void raisePaving(int cell, int minimum, ArrayDeque<Integer> raised) {
            if (layout.paving[cell] != 0 && layout.surface[cell] < minimum) {
                layout.surface[cell] = (short) minimum;
                raised.addLast(cell);
            }
        }

        private void joinBlend() {
            var lower = new ArrayDeque<Integer>();
            var raise = new ArrayDeque<Integer>();
            var ceilings = new LinkedHashMap<Integer, Integer>();
            int[][] directions = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
            int radius = layout.radius;
            // Only a narrow belt can share a face with the unchanged blend.
            for (int z = layout.z - radius; z <= layout.z + radius; z++) {
                int dz = z - layout.z;
                int east = (int) Math.sqrt((long) radius * radius - (long) dz * dz);
                int west = Math.abs(dz) >= radius - 1 ? 0
                        : (int) Math.sqrt((long) (radius - 1) * (radius - 1) - (long) dz * dz);
                for (int offset = west; offset <= east; offset++) {
                    for (int x : new int[]{layout.x - offset, layout.x + offset}) {
                        if (layout.paving(x, z) == 0 || layout.water(x, z) != DRY) continue;
                        int cell = layout.index(x, z);
                        int minimum = Integer.MIN_VALUE, maximum = Integer.MAX_VALUE;
                        for (int[] direction : directions) {
                            int nx = x + direction[0], nz = z + direction[1];
                            if (layout.inside(nx, nz) || layout.water(nx, nz) != DRY) continue;
                            int height = layout.blendedGround(nx, nz);
                            int rise = layout.permittedRise(x, z, nx, nz);
                            minimum = Math.max(minimum, 2 * (height - rise) + 1);
                            maximum = Math.min(maximum, 2 * (height + rise) + 2);
                        }
                        if (minimum > maximum) continue;
                        if (maximum != Integer.MAX_VALUE) ceilings.put(cell, maximum);
                        if (layout.surface[cell] < minimum) {
                            layout.surface[cell] = (short) minimum;
                            raise.addLast(cell);
                        }
                    }
                }
            }
            while (!raise.isEmpty()) {
                int cell = raise.removeFirst(), minimum = layout.surface[cell] - 1;
                for (int next : new int[]{cell - 1, cell + 1, cell - layout.width, cell + layout.width}) {
                    raisePaving(next, minimum, raise);
                }
            }
            ceilings.forEach((cell, maximum) -> {
                if (layout.surface[cell] > maximum) {
                    layout.surface[cell] = (short) (int) maximum;
                    lower.addLast(cell);
                }
            });
            while (!lower.isEmpty()) {
                int cell = lower.removeFirst(), maximum = layout.surface[cell] + 1;
                for (int next : new int[]{cell - 1, cell + 1, cell - layout.width, cell + layout.width}) {
                    if (layout.paving[next] != 0 && layout.surface[next] > maximum) {
                        layout.surface[next] = (short) maximum;
                        lower.addLast(next);
                    }
                }
            }
        }

        private StepAudit inspectSteps(ArrayDeque<Integer> highCells) {
            var worst = new ArrayList<Step>();
            int count = 0;
            int width = layout.width;
            for (int cell = width; cell < layout.paving.length - width; cell++) {
                if (layout.paving[cell] == 0) continue;
                count += inspectStep(cell, cell + 1, highCells, worst);
                count += inspectStep(cell, cell + width, highCells, worst);
            }
            return new StepAudit(count, List.copyOf(worst));
        }

        private int inspectStep(int cell, int next, ArrayDeque<Integer> highCells, List<Step> worst) {
            if (layout.paving[next] == 0) return 0;
            int rise = layout.surface[next] - layout.surface[cell];
            int magnitude = Math.abs(rise);
            if (magnitude <= 1) return 0;
            if (highCells != null) highCells.addLast(rise > 0 ? next : cell);
            if (worst.size() < 5 || magnitude > worst.getLast().halfBlocks()) {
                int width = layout.width;
                int x = layout.x - layout.extent(), z = layout.z - layout.extent();
                worst.add(new Step(x + cell % width, z + cell / width, x + next % width, z + next / width,
                        magnitude));
                worst.sort(Comparator.comparingInt(Step::halfBlocks).reversed());
                if (worst.size() > 5) worst.removeLast();
            }
            return 1;
        }
    }

    public boolean designed() {
        return version == DESIGNED_VERSION;
    }

    public boolean weir(int x, int z) {
        return touches(x, z) && (flags[index(x, z)] & WEIR) != 0;
    }

    public boolean inPlantingFreeRim(int x, int z) {
        return designed() && !inside(x, z) && outerRim(x, z);
    }

    private void survey(CityPlan.Water design, int waterLevel, Terrain.Source exact) {
        int startX = Math.floorDiv(x - extent(), 16) * 16;
        int startZ = Math.floorDiv(z - extent(), 16) * 16;
        for (int cz = startZ; cz <= z + extent(); cz += 16) {
            for (int cx = startX; cx <= x + extent(); cx += 16) {
                for (int dz = cz; dz < cz + 16; dz++) {
                    for (int dx = cx; dx < cx + 16; dx++) {
                        if (!touches(dx, dz)) {
                            continue;
                        }
                        int index = index(dx, dz);
                        Terrain.Column column = exact.sample(dx, dz);
                        base[index] = (short) column.height();
                        if (column.water()) {
                            flags[index] = KEPT_WATER;
                            water[index] = (short) column.height();
                        } else if (design.covers(new Point(dx, dz))) {
                            flags[index] = BUILT_WATER;
                            water[index] = (short) waterLevel;
                        }
                    }
                }
            }
        }
    }

    // Round narrow inlets outward to make room for a quay. Every found wet column stays wet.
    private void regularizeShore() {
        short[] apron = new short[base.length];
        short[] shaped = water.clone();
        roundPools(shaped);
        Arrays.fill(apron, (short) DRY);
        for (int dz = z - radius; dz <= z + radius; dz++) {
            for (int dx = x - radius; dx <= x + radius; dx++) {
                if (!inside(dx, dz) || water[index(dx, dz)] == DRY) {
                    continue;
                }
                short height = water[index(dx, dz)];
                for (int oz = -QUAY_RADIUS; oz <= QUAY_RADIUS; oz++) {
                    for (int ox = -QUAY_RADIUS; ox <= QUAY_RADIUS; ox++) {
                        if (ox * ox + oz * oz <= QUAY_RADIUS * QUAY_RADIUS) {
                            int next = index(dx + ox, dz + oz);
                            apron[next] = (short) Math.max(apron[next], height);
                        }
                    }
                }
            }
        }
        for (int dz = z - radius; dz <= z + radius; dz++) {
            for (int dx = x - radius; dx <= x + radius; dx++) {
                int cell = index(dx, dz);
                if (inside(dx, dz) && shaped[cell] == DRY && apron[cell] != DRY
                        && inQuay(apron, dx, dz)
                        && sameWaterLevel(shaped, cell, apron[cell])) {
                    addShoreWater(shaped, cell, apron[cell]);
                }
            }
        }
        coarsenShoreRuns(shaped);
        System.arraycopy(shaped, 0, water, 0, water.length);
    }

    // Two-block runs let a diagonal bank read as one edge at walking height.
    // Never remove found water or change the exterior outlet at the city edge.
    private void coarsenShoreRuns(short[] shaped) {
        for (int dz = z - radius; dz < z + radius; dz += 2) {
            for (int dx = x - radius; dx < x + radius; dx += 2) {
                if (distance(dx, dz) >= radius - 6) {
                    continue;
                }
                int cell = index(dx, dz);
                short height = (short) Math.max(Math.max(shaped[cell], shaped[cell + 1]),
                        Math.max(shaped[cell + width], shaped[cell + width + 1]));
                if (height == DRY) {
                    continue;
                }
                if (!canFillShore(shaped, cell, height) || !canFillShore(shaped, cell + 1, height)
                        || !canFillShore(shaped, cell + width, height)
                        || !canFillShore(shaped, cell + width + 1, height)) {
                    continue;
                }
                for (int row = cell; row <= cell + width; row += width) {
                    for (int target = row; target <= row + 1; target++) {
                        if (shaped[target] == DRY) {
                            addShoreWater(shaped, target, height);
                        }
                    }
                }
            }
        }
    }

    private boolean canFillShore(short[] shaped, int cell, int height) {
        return shaped[cell] == height || (shaped[cell] == DRY && sameWaterLevel(shaped, cell, height));
    }

    private boolean sameWaterLevel(short[] levels, int cell, int height) {
        return compatible(levels[cell - 1], height) && compatible(levels[cell + 1], height)
                && compatible(levels[cell - width], height) && compatible(levels[cell + width], height);
    }

    private static boolean compatible(int neighbor, int height) {
        return neighbor == DRY || neighbor == height;
    }

    private void addShoreWater(short[] shaped, int cell, short height) {
        flags[cell] = BUILT_WATER;
        shaped[cell] = height;
    }

    private void roundPools(short[] shaped) {
        boolean[] visited = new boolean[water.length];
        int[] component = new int[water.length];
        for (int first = width; first < water.length - width; first++) {
            if (water[first] == DRY || majorWater[first] || visited[first]) {
                continue;
            }
            short height = water[first];
            int count = 1;
            int totalX = 0;
            int totalZ = 0;
            boolean interior = true;
            component[0] = first;
            visited[first] = true;
            for (int head = 0; head < count; head++) {
                int cell = component[head];
                int dx = cell % width - extent();
                int dz = cell / width - extent();
                totalX += dx;
                totalZ += dz;
                interior &= Math.hypot(dx, dz) < radius - 5;
                for (int neighbor : new int[] {cell - 1, cell + 1, cell - width, cell + width}) {
                    if (water[neighbor] == height && !majorWater[neighbor]) {
                        count = includeWater(visited, component, count, neighbor);
                    }
                }
            }
            if (!interior || count < 12) {
                continue;
            }
            double cx = x + (double) totalX / count;
            double cz = z + (double) totalZ / count;
            double reach = Math.clamp(Math.sqrt(count / Math.PI) * 1.8, 4, 11);
            for (int dz = (int) Math.floor(cz - reach); dz <= cz + reach; dz++) {
                for (int dx = (int) Math.floor(cx - reach); dx <= cx + reach; dx++) {
                    int cell = index(dx, dz);
                    if (shaped[cell] == DRY && distance(dx, dz) < radius - 4 && base[cell] <= height + 11
                            && Math.hypot(dx - cx, dz - cz) < reach && sameWaterLevel(shaped, cell, height)) {
                        addShoreWater(shaped, cell, height);
                    }
                }
            }
        }
    }

    private boolean inQuay(short[] apron, int x, int z) {
        short height = apron[index(x, z)];
        for (int oz = -QUAY_RADIUS; oz <= QUAY_RADIUS; oz++) {
            for (int ox = -QUAY_RADIUS; ox <= QUAY_RADIUS; ox++) {
                if (ox * ox + oz * oz <= QUAY_RADIUS * QUAY_RADIUS && apron[index(x + ox, z + oz)] != height) {
                    return false;
                }
            }
        }
        return true;
    }

    // A channel without a native outlet must leave room for the approach to nearby
    // native water. An actual connection takes the outlet's datum in the next pass.
    private void fitEngineeredWater() {
        int datum = Integer.MAX_VALUE;
        int nearby = 42;
        for (int cell = 0; cell < water.length; cell++) {
            if ((flags[cell] & BUILT_WATER) == 0) {
                continue;
            }
            int column = cell % width;
            int row = cell / width;
            for (int dz = Math.max(0, row - nearby); dz <= Math.min(width - 1, row + nearby); dz++) {
                int reach = nearby - Math.abs(dz - row);
                for (int dx = Math.max(0, column - reach); dx <= Math.min(width - 1, column + reach); dx++) {
                    int neighbor = dz * width + dx;
                    if ((flags[neighbor] & KEPT_WATER) != 0) {
                        int distance = Math.abs(dx - column) + Math.abs(dz - row);
                        datum = Math.min(datum, water[neighbor] + Math.max(0, distance - 20) / 12);
                    }
                }
            }
        }
        for (int cell = 0; cell < water.length; cell++) {
            if ((flags[cell] & BUILT_WATER) != 0) {
                water[cell] = (short) Math.min(water[cell], datum);
            }
        }
    }

    // One level per connected lake or river inside the city. A natural outlet fixes its level.
    private void levelConnectedWater() {
        boolean[] visited = new boolean[water.length];
        int[] component = new int[water.length];
        for (int first = width; first < water.length - width; first++) {
            if (water[first] == DRY || visited[first]) {
                continue;
            }
            int count = 1;
            int level = water[first];
            int outlet = Integer.MAX_VALUE;
            component[0] = first;
            visited[first] = true;
            for (int head = 0; head < count; head++) {
                int cell = component[head];
                int wx = x - extent() + cell % width;
                int wz = z - extent() + cell / width;
                level = Math.min(level, water[cell]);
                if (!inside(wx, wz) && (flags[cell] & KEPT_WATER) != 0) {
                    outlet = Math.min(outlet, water[cell]);
                }
                count = includeWater(visited, component, count, cell - 1);
                count = includeWater(visited, component, count, cell + 1);
                count = includeWater(visited, component, count, cell - width);
                count = includeWater(visited, component, count, cell + width);
            }
            boolean substantial = count >= 128;
            for (int i = 0; i < count; i++) {
                int cell = component[i];
                majorWater[cell] = substantial;
                int wx = x - extent() + cell % width;
                int wz = z - extent() + cell / width;
                if (inside(wx, wz) || (flags[cell] & BUILT_WATER) != 0) {
                    water[cell] = (short) (outlet == Integer.MAX_VALUE ? level : outlet);
                }
            }
        }
    }

    // Fit small high pools into the valley that contains them, preserving the wet footprint.
    // This keeps their local datum from raising the entire connected street network.
    private void fitPerchedPools() {
        boolean[] visited = new boolean[water.length];
        int[] component = new int[water.length];
        int[] nearest = SurfaceGrades.nearestWater(this, width, true);
        for (int first = width; first < water.length - width; first++) {
            if (water[first] == DRY || majorWater[first] || visited[first]) {
                continue;
            }
            int count = 1;
            int ceiling = Integer.MAX_VALUE;
            boolean withinCity = true;
            component[0] = first;
            visited[first] = true;
            for (int head = 0; head < count; head++) {
                int cell = component[head];
                withinCity &= inside(x - extent() + cell % width, z - extent() + cell / width);
                int source = nearest[cell];
                if (source >= 0) {
                    int distance = Math.abs(cell % width - source % width) + Math.abs(cell / width - source / width);
                    if (distance <= 84) {
                        ceiling = Math.min(ceiling, water[source] + distance / 16);
                    }
                }
                count = includeWater(visited, component, count, cell - 1);
                count = includeWater(visited, component, count, cell + 1);
                count = includeWater(visited, component, count, cell - width);
                count = includeWater(visited, component, count, cell + width);
            }
            if (withinCity && water[first] > ceiling + 4L) {
                loweredPools++;
                for (int i = 0; i < count; i++) {
                    water[component[i]] = (short) ceiling;
                }
            }
        }
    }

    public int loweredPools() { return loweredPools; }

    boolean majorWater(int x, int z) {
        return touches(x, z) && majorWater[index(x, z)];
    }

    private int includeWater(boolean[] visited, int[] component, int count, int cell) {
        if (!visited[cell] && water[cell] != DRY) {
            visited[cell] = true;
            component[count++] = cell;
        }
        return count;
    }

    private void designParks() {
        for (int dz = z - radius; dz <= z + radius; dz++) {
            for (int dx = x - radius; dx <= x + radius; dx++) {
                if (!inside(dx, dz) || water(dx, dz) != DRY) {
                    continue;
                }
                int index = index(dx, dz);
                if (distance(dx, dz) >= radius - EDGE_PARK) {
                    zones[index] = (byte) District.PARK.ordinal();
                }
            }
        }
        for (int i = 0; i < water.length; i++) {
            if (water[i] == DRY) {
                continue;
            }
            int wx = x - extent() + i % width;
            int wz = z - extent() + i / width;
            for (int dz = -WATERFRONT_PARK; dz <= WATERFRONT_PARK; dz++) {
                for (int dx = -WATERFRONT_PARK; dx <= WATERFRONT_PARK; dx++) {
                    if (dx * dx + dz * dz <= WATERFRONT_PARK * WATERFRONT_PARK && inside(wx + dx, wz + dz)) {
                        int bank = index(wx + dx, wz + dz);
                        if (water[bank] == DRY) {
                            zones[bank] = (byte) District.PARK.ordinal();
                            flags[bank] |= WATERFRONT;
                        }
                    }
                }
            }
        }
    }

    private void designPiers() {
        int[] distance = new int[paving.length];
        Arrays.fill(distance, Integer.MAX_VALUE);
        var queue = new ArrayDeque<Integer>();
        for (int i = 0; i < paving.length; i++) {
            if (paving[i] == 0) {
                continue;
            }
            int wx = x - extent() + i % width;
            int wz = z - extent() + i / width;
            boolean pier = water[i] != DRY && Math.floorMod(wx, PIER_SPACING) < 2
                    && Math.floorMod(wz, PIER_SPACING) < 2;
            if (pier || water[i] == DRY) {
                if (pier) {
                    flags[i] |= PIER;
                }
                distance[i] = 0;
                queue.addLast(i);
            }
        }
        propagateSupports(distance, queue);
        for (int i = 0; i < paving.length; i++) {
            if (paving[i] != 0 && distance[i] > MAX_DECK_RUN) {
                flags[i] |= PIER;
                distance[i] = 0;
                queue.addLast(i);
                propagateSupports(distance, queue);
            }
        }
    }

    private void propagateSupports(int[] distance, ArrayDeque<Integer> queue) {
        // Every paved cell is surrounded by the blend, so no paved cell is on an array boundary.
        while (!queue.isEmpty()) {
            int cell = queue.removeFirst();
            int next = distance[cell] + 1;
            support(distance, queue, cell - 1, next);
            support(distance, queue, cell + 1, next);
            support(distance, queue, cell - width, next);
            support(distance, queue, cell + width, next);
        }
    }

    private void support(int[] distance, ArrayDeque<Integer> queue, int cell, int candidate) {
        if (paving[cell] != 0 && candidate < distance[cell] && candidate <= MAX_DECK_RUN) {
            distance[cell] = candidate;
            queue.addLast(cell);
        }
    }

    private void zone(CityPlan.Block block) {
        Path2D path = new Path2D.Double();
        Point first = block.boundary().getFirst();
        path.moveTo(first.x(), first.z());
        for (Point point : block.boundary().subList(1, block.boundary().size())) {
            path.lineTo(point.x(), point.z());
        }
        path.closePath();
        var bounds = path.getBounds();
        for (int dz = bounds.y; dz <= bounds.y + bounds.height; dz++) {
            for (int dx = bounds.x; dx <= bounds.x + bounds.width; dx++) {
                if (inside(dx, dz) && path.contains(dx, dz)) {
                    zones[index(dx, dz)] = (byte) block.district().ordinal();
                }
            }
        }
    }

    // Sample the centre once per step along the dominant axis. Every parallel edge
    // uses that sample, keeping its run lengths and the width of the sidewalk.
    private record StreetRaster(Point start, Point end, double ux, double uz, double length,
            boolean eastWest, double halfWidth) {
        StreetRaster(Street street) {
            this(street.start(), street.end(),
                    (street.end().x() - street.start().x()) / street.start().distance(street.end()),
                    (street.end().z() - street.start().z()) / street.start().distance(street.end()),
                    street.start().distance(street.end()),
                    Math.abs(street.end().x() - street.start().x()) >= Math.abs(street.end().z() - street.start().z()),
                    street.streetClass().width() / 2.0);
        }

        double along(int x, int z) {
            return (x - start.x()) * ux + (z - start.z()) * uz;
        }

        int station(int x, int z) {
            return eastWest ? x : z;
        }

        int centre(int station) {
            double minor = eastWest ? start.z() + (station - start.x()) * uz / ux
                    : start.x() + (station - start.z()) * ux / uz;
            return (int) Math.round(minor);
        }

        int minor(int x, int z) {
            return eastWest ? z : x;
        }

        int offset(double distance) {
            return (int) Math.round(distance / (eastWest ? Math.abs(ux) : Math.abs(uz)));
        }

        boolean line(int x, int z, int offset, double dash) {
            int station = station(x, z);
            int minor = minor(x, z) - offset;
            if (minor == centre(station)) {
                return true;
            }
            int previous = station - (eastWest ? (int) Math.signum(ux) : (int) Math.signum(uz));
            return minor == centre(previous) && along(x, z) % 7 >= dash;
        }

        int paving(int x, int z, int kind) {
            double along = along(x, z);
            if (along < 0 || along > length) {
                Point endcap = along < 0 ? start : end;
                double distance = Math.hypot(x - endcap.x(), z - endcap.z());
                return distance <= halfWidth ? kind : distance <= halfWidth + 2 ? SIDEWALK : 0;
            }
            int across = Math.abs(minor(x, z) - centre(station(x, z)));
            return across <= offset(halfWidth) ? kind : across <= offset(halfWidth + 2) ? SIDEWALK : 0;
        }
    }

    private void pave(Street street, byte[] roadClass) {
        var raster = new StreetRaster(street);
        Point start = raster.start();
        Point end = raster.end();
        int kind = street.streetClass().ordinal() + 1;
        int margin = (int) Math.ceil(raster.halfWidth() + 4);
        for (int dz = (int) Math.floor(Math.min(start.z(), end.z())) - margin; dz <= Math.max(start.z(), end.z()) + margin; dz++) {
            for (int dx = (int) Math.floor(Math.min(start.x(), end.x())) - margin; dx <= Math.max(start.x(), end.x()) + margin; dx++) {
                if (!inside(dx, dz)) {
                    continue;
                }
                int cover = raster.paving(dx, dz, kind);
                int cell = index(dx, dz);
                if (cover != 0) {
                    roadClass[cell] = (byte) Math.max(roadClass[cell], kind);
                    if (cover != SIDEWALK) {
                        paving[cell] = (byte) Math.max(paving[cell] == SIDEWALK ? 0 : paving[cell], cover);
                    } else if (paving[cell] == 0) {
                        paving[cell] = SIDEWALK;
                    }
                }
            }
        }
    }

    private void dressStreets(List<Street> streets) {
        var degrees = new LinkedHashMap<Point, Integer>();
        for (Street street : streets) {
            degrees.merge(street.start(), 1, Integer::sum);
            degrees.merge(street.end(), 1, Integer::sum);
        }
        for (Street street : streets) {
            var raster = new StreetRaster(street);
            Point a = raster.start();
            Point b = raster.end();
            double length = raster.length();
            int kind = street.streetClass().ordinal() + 1;
            double halfWidth = raster.halfWidth();
            int verge = (int) Math.ceil(halfWidth + 3);
            for (int wz = (int) Math.floor(Math.min(a.z(), b.z())) - verge; wz <= Math.max(a.z(), b.z()) + verge; wz++) {
                for (int wx = (int) Math.floor(Math.min(a.x(), b.x())) - verge; wx <= Math.max(a.x(), b.x()) + verge; wx++) {
                    if (!inside(wx, wz) || paving(wx, wz) != kind || junction(wx, wz)) {
                        continue;
                    }
                    double along = raster.along(wx, wz);
                    int station = raster.station(wx, wz);
                    int across = raster.minor(wx, wz) - raster.centre(station);
                    if (along < 2 || along > length - 2 || Math.abs(across) > raster.offset(halfWidth)) {
                        continue;
                    }
                    int cell = index(wx, wz);
                    boolean zebra = degrees.get(a) >= 3 && Math.abs(along - halfWidth - 4) < 1
                            || degrees.get(b) >= 3 && Math.abs(length - along - halfWidth - 4) < 1;
                    if (zebra && across % 2 == 0) {
                        dressing[cell] = WHITE_PAINT;
                    } else if (!zebra && dressing[cell] != WHITE_PAINT && kind >= 2
                            && along >= halfWidth + 6 && along <= length - halfWidth - 6) {
                        int median = raster.offset(1);
                        int lane = raster.offset(3.5);
                        boolean dash = along % 7 < 4;
                        if (kind == 3 && (raster.line(wx, wz, median, 0) || raster.line(wx, wz, -median, 0))
                                || kind == 2 && dash && raster.line(wx, wz, 0, 1)) {
                            dressing[cell] = YELLOW_PAINT;
                        } else if (kind == 3 && dash
                                && (raster.line(wx, wz, lane, 1) || raster.line(wx, wz, -lane, 1))) {
                            dressing[cell] = WHITE_PAINT;
                        }
                    }
                }
            }
        }
        for (int wz = z - radius; wz <= z + radius; wz++) {
            for (int wx = x - radius; wx <= x + radius; wx++) {
                if (!inside(wx, wz)) {
                    continue;
                }
                int cell = index(wx, wz);
                if (paving[cell] == SIDEWALK && (roadAt(wx - 1, wz) || roadAt(wx + 1, wz)
                        || roadAt(wx, wz - 1) || roadAt(wx, wz + 1))) {
                    dressing[cell] = CURB;
                }
                if (paving[cell] == 0 && water[cell] != DRY && railDeck(wx, wz) != DRY) {
                    dressing[cell] = RAIL;
                }
            }
        }
        // Fill the wet outside corner of diagonal rail runs so fascia and masonry share faces.
        for (int wz = z - radius; wz <= z + radius; wz++) {
            for (int wx = x - radius; wx <= x + radius; wx++) {
                if (!inside(wx, wz) || paving(wx, wz) != 0 || water(wx, wz) == DRY || parapet(wx, wz)) {
                    continue;
                }
                int horizontal = Math.max(baseRail(wx - 1, wz), baseRail(wx + 1, wz));
                int vertical = Math.max(baseRail(wx, wz - 1), baseRail(wx, wz + 1));
                if (horizontal > water(wx, wz) + 1 && vertical > water(wx, wz) + 1
                        && Math.abs(horizontal - vertical) <= 1) {
                    dressing[index(wx, wz)] = RAIL_CORNER;
                }
            }
        }
    }

    private boolean roadAt(int x, int z) {
        return paving(x, z) > 0 && paving(x, z) < SIDEWALK;
    }

    public boolean dressed() { return version >= 5; }
    public boolean clipsUnderground() { return version == 5; }

    public int marking(int x, int z) {
        int value = dressing[index(x, z)];
        return value >= RAIL ? 0 : value;
    }

    public boolean parapet(int x, int z) { return dressing[index(x, z)] >= RAIL; }

    public int railDeck(int x, int z) {
        if (dressing[index(x, z)] == RAIL_CORNER) {
            return Math.min(Math.max(baseRail(x - 1, z), baseRail(x + 1, z)),
                    Math.max(baseRail(x, z - 1), baseRail(x, z + 1)));
        }
        return baseRailDeck(x, z);
    }

    private int baseRail(int x, int z) {
        return dressing[index(x, z)] == RAIL ? baseRailDeck(x, z) : DRY;
    }

    private int baseRailDeck(int x, int z) {
        int deck = Math.max(Math.max(deckAt(x - 1, z), deckAt(x + 1, z)),
                Math.max(deckAt(x, z - 1), deckAt(x, z + 1)));
        return deck > water(x, z) + 1 ? deck : DRY;
    }

    private int deckAt(int x, int z) {
        return paving(x, z) == SIDEWALK && water(x, z) != DRY ? ground(x, z) : DRY;
    }

    private int[] junctions(List<Street> streets) {
        var nodes = new LinkedHashMap<Point, Junction>();
        for (Street street : streets) {
            for (Point point : List.of(street.start(), street.end())) {
                nodes.compute(point, (key, node) -> (node == null
                        ? new Junction(0, 0, Double.POSITIVE_INFINITY) : node).add(street));
            }
        }
        int[] junctions = new int[paving.length];
        int id = 0;
        for (var entry : nodes.entrySet()) {
            Junction node = entry.getValue();
            if (node.degree() < 3) {
                continue;
            }
            Point point = entry.getKey();
            double length = Math.min(node.width() / 2.0 + 2, node.shortest() * 0.36);
            int reach = (int) Math.ceil(length);
            int px = (int) Math.round(point.x());
            int pz = (int) Math.round(point.z());
            id++;
            for (int z = pz - reach; z <= pz + reach; z++) {
                for (int x = px - reach; x <= px + reach; x++) {
                    int cell = index(x, z);
                    if (paving[cell] != 0 && Math.hypot(x - point.x(), z - point.z()) <= length) {
                        junctions[cell] = id;
                        flags[cell] |= JUNCTION;
                    }
                }
            }
        }
        return junctions;
    }

    public double[] gradeMaxima() { return gradeMaxima == null ? null : gradeMaxima.clone(); }
    public int blendConflicts() { return blendConflicts; }
    boolean[] failedSectors() { return failedSectors.clone(); }
    public boolean junction(int x, int z) { return (flags[index(x, z)] & JUNCTION) != 0; }

    public void write(DataOutput output) throws IOException {
        output.writeInt(version == 2 ? 3 : version);
        output.writeInt(x);
        output.writeInt(z);
        output.writeInt(radius);
        output.writeInt(blend);
        if (version >= 4) {
            output.write(rings);
        }

        for (int index = 0; index < base.length; index++) {
            output.writeShort(base[index]);
            output.writeShort(water[index]);
            output.writeShort(grades[index]);
            output.writeShort(surface[index]);
        }
        output.write(paving);
        output.write(zones);
        output.write(flags);
        if (dressed()) {
            output.write(dressing);
        }
    }

    public String sha256() throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                write(output);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public static CityLayout read(DataInput input) throws IOException {
        int version = input.readInt();
        if (version < 2 || version > DESIGNED_VERSION) {
            throw new IOException("Unsupported Modern Cities layout version");
        }
        int x = input.readInt();
        int z = input.readInt();
        int radius = input.readInt();
        int blend = input.readInt();
        boolean replay = version == DESIGNED_VERSION && (Boolean.getBoolean("moderncities.verify.world")
                || Boolean.getBoolean("moderncities.verify.allowDesignedReplay"));
        if (radius < SiteSelector.MIN_RADIUS || radius > (replay ? SiteSelector.MAX_RADIUS : PRODUCTION_RADIUS_CAP)
                || blend < 32 || blend > (version >= 4 ? SiteSelector.MAX_BLEND : 112)) {
            throw new IOException("Invalid Modern Cities layout size");
        }
        int oldSurface = version == 2 ? (input.readInt() + 1) * 2 : 0;
        if (version == 2) {
            input.readInt(); // The old fixed water datum, already carried by the cells.
        }
        byte[] rings = null;
        if (version >= 4) {
            rings = new byte[SiteSelector.EDGE_SAMPLES];
            input.readFully(rings);
            for (byte ring : rings) {
                if (Byte.toUnsignedInt(ring) < 32 || Byte.toUnsignedInt(ring) > blend) {
                    throw new IOException("Invalid Modern Cities blend profile");
                }
            }
        }
        var layout = new CityLayout(x, z, radius, blend, version, rings);
        for (int index = 0; index < layout.base.length; index++) {
            layout.base[index] = input.readShort();
            layout.water[index] = input.readShort();
            layout.grades[index] = input.readShort();
            layout.surface[index] = version == 2 ? (short) oldSurface : input.readShort();
        }
        input.readFully(layout.paving);
        input.readFully(layout.zones);
        input.readFully(layout.flags);
        if (layout.dressed()) {
            input.readFully(layout.dressing);
        }
        return layout;
    }

    private int index(int worldX, int worldZ) {
        return (worldZ - z + extent()) * width + worldX - x + extent();
    }

    public int x() { return x; }
    public int z() { return z; }
    public int radius() { return radius; }
    public int extent() { return radius + blend; }

    public double distance(int worldX, int worldZ) {
        return Math.hypot(worldX - x, worldZ - z);
    }

    public boolean inside(int worldX, int worldZ) {
        return distanceSquared(worldX, worldZ) <= (long) radius * radius;
    }

    public boolean touches(int worldX, int worldZ) {
        int reach = extent();
        long distance = distanceSquared(worldX, worldZ);
        if (distance >= (long) reach * reach) {
            return false;
        }
        if (rings == null || distance < (long) (radius + SiteSelector.baseBlend(radius))
                * (radius + SiteSelector.baseBlend(radius))) {
            return true;
        }
        double edge = edgeRadius(Math.atan2(worldZ - z, worldX - x));
        return distance < edge * edge;
    }

    public double edgeRadius(double angle) {
        return radius + (rings == null ? blend : SiteSelector.widthAt(rings, angle));
    }

    public boolean intersects(int minX, int minZ, int maxX, int maxZ) {
        int nearestX = Math.clamp(x, minX, maxX);
        int nearestZ = Math.clamp(z, minZ, maxZ);
        if (touches(nearestX, nearestZ)) {
            return true;
        }
        if (distanceSquared(nearestX, nearestZ) >= (long) extent() * extent()) {
            return false;
        }
        if (rings == null) {
            return false;
        }
        // A locally widened spoke can reach the box even when its closest point is outside.
        for (int wz = Math.max(minZ, z - extent()); wz <= Math.min(maxZ, z + extent()); wz++) {
            for (int wx = Math.max(minX, x - extent()); wx <= Math.min(maxX, x + extent()); wx++) {
                if (touches(wx, wz)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean intersectsChunk(int chunkX, int chunkZ) {
        int column = chunkX - firstChunkX;
        int row = chunkZ - firstChunkZ;
        return column >= 0 && column < chunkColumns && row >= 0 && row < chunkRows
                && occupiedChunks[row * chunkColumns + column];
    }

    private long distanceSquared(int worldX, int worldZ) {
        long dx = (long) worldX - x;
        long dz = (long) worldZ - z;
        return dx * dx + dz * dz;
    }

    public int vanillaHeight(int worldX, int worldZ) {
        return base[index(worldX, worldZ)];
    }

    public int water(int worldX, int worldZ) {
        return touches(worldX, worldZ) ? water[index(worldX, worldZ)] : DRY;
    }

    public boolean builtWater(int worldX, int worldZ) {
        return (flags[index(worldX, worldZ)] & BUILT_WATER) != 0;
    }

    public boolean waterfront(int worldX, int worldZ) {
        return (flags[index(worldX, worldZ)] & WATERFRONT) != 0;
    }

    public boolean pier(int worldX, int worldZ) {
        return legacy() ? Math.floorMod(worldX, 12) < 2 && Math.floorMod(worldZ, 12) < 2
                : (flags[index(worldX, worldZ)] & PIER) != 0;
    }

    public int paving(int worldX, int worldZ) {
        return paving[index(worldX, worldZ)];
    }

    public District district(int worldX, int worldZ) {
        return District.values()[zones[index(worldX, worldZ)]];
    }

    public StreetClass street(int worldX, int worldZ) {
        int material = paving(worldX, worldZ);
        return material == 0 || material == SIDEWALK ? null : StreetClass.values()[material - 1];
    }

    public boolean variableBlend() { return version >= 4; }

    public boolean legacy() {
        return version == 2;
    }

    public int surface(int x, int z) {
        return surface[index(x, z)];
    }

    public int ground(int x, int z) {
        return Math.floorDiv(surface(x, z) - 1, 2);
    }

    public boolean halfStep(int x, int z) {
        return (surface(x, z) & 1) != 0;
    }

    public boolean rim(int x, int z) {
        return !touches(x + 1, z) || !touches(x - 1, z) || !touches(x, z + 1) || !touches(x, z - 1);
    }

    public int permittedRise(int x, int z, int nx, int nz) {
        int nativeRise = Math.abs(vanillaHeight(x, z) - vanillaHeight(nx, nz));
        if (nativeRise <= 1) {
            return 1;
        }
        boolean nativeRim = version >= 4
                ? outerRim(x, z) && outerRim(nx, nz)
                : rim(x, z) && rim(nx, nz);
        return nativeRim ? nativeRise : 1;
    }

    private boolean outerRim(int worldX, int worldZ) {
        int dx = worldX - x;
        int dz = worldZ - z;
        return Math.hypot(dx, dz) >= edgeRadius(Math.atan2(dz, dx)) - NATIVE_RIM_DEPTH;
    }

    public int bankLevel(int x, int z) {
        return Math.max(Math.max(water(x - 1, z), water(x + 1, z)),
                Math.max(water(x, z - 1), water(x, z + 1)));
    }

    public int blendedGround(int worldX, int worldZ) {
        return grades[index(worldX, worldZ)];
    }

    private static double groundNoise(long seed, int x, int z, int cellSize) {
        int cx = Math.floorDiv(x, cellSize);
        int cz = Math.floorDiv(z, cellSize);
        double east = smooth(Math.floorMod(x, cellSize) / (double) cellSize);
        double south = smooth(Math.floorMod(z, cellSize) / (double) cellSize);
        return Relief.interpolate(
                Relief.interpolate(groundNoisePoint(seed, cx, cz), groundNoisePoint(seed, cx + 1, cz), east),
                Relief.interpolate(groundNoisePoint(seed, cx, cz + 1), groundNoisePoint(seed, cx + 1, cz + 1), east),
                south);
    }

    private static double groundNoisePoint(long seed, int x, int z) {
        long value = seed ^ (x * 0x9e3779b97f4a7c15L) ^ (z * 0xc2b2ae3d27d4eb4fL);
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return ((value ^ (value >>> 31)) >>> 11) * 0x1.0p-52 - 1;
    }

    private void designGround(long seed, Terrain terrain) {
        short[] floor = new short[grades.length];
        boolean[] fixed = new boolean[grades.length];
        byte[] east = new byte[grades.length];
        byte[] south = new byte[grades.length];
        int[] shore = SurfaceGrades.nearestWater(this, width, false);
        int[] nearestStreet = SurfaceGrades.nearest(width, cell -> paving[cell] != 0 && water[cell] == DRY);
        Arrays.fill(floor, (short) DRY);
        Arrays.fill(grades, (short) DRY);
        double fringe = Math.min(78, radius * 0.38);
        for (int dz = -extent(); dz <= extent(); dz++) {
            for (int dx = -extent(); dx <= extent(); dx++) {
                int wx = x + dx;
                int wz = z + dz;
                if (!touches(wx, wz) || water(wx, wz) != DRY) {
                    continue;
                }
                int cell = index(wx, wz);
                double distance = Math.hypot(dx, dz);
                double angle = Math.atan2(dz, dx);
                double reach = edgeRadius(angle);
                int bank = bankLevel(wx, wz);
                boolean edge = rim(wx, wz);
                int broad = ground(wx, wz);
                if (edge || paving[cell] != 0) {
                    grades[cell] = (short) (edge ? base[cell] : broad);
                    fixed[cell] = true;
                    floor[cell] = grades[cell];
                } else {
                    double towardRim = Math.clamp((distance - radius + fringe) / fringe, 0, 1);
                    int rimX = x + (int) Math.round((reach - 5) * Math.cos(angle));
                    int rimZ = z + (int) Math.round((reach - 5) * Math.sin(angle));
                    double rimHeight = terrain.at(rimX, rimZ).height();
                    double towardNative = smooth(Math.clamp((distance - radius) / (reach - radius), 0, 1));
                    double target = Relief.interpolate(broad, rimHeight, 0.70 * smooth(towardRim));
                    target = Relief.interpolate(target, base[cell], towardNative);
                    // Preserve the broad relief while varying the contour spacing on natural ground.
                    double texture = 3.0 * groundNoise(seed, dx, dz, 19)
                            + 1.8 * groundNoise(seed, dx, dz, 8)
                            + 0.55 * groundNoise(seed, dx, dz, 3);
                    target += texture * (1 - towardNative);
                    int street = nearestStreet[cell];
                    if (distance <= radius && street >= 0) {
                        // Fit the ground to the sidewalk first and let the fringe climb farther away.
                        double setback = Math.hypot(cell % width - street % width, cell / width - street / width);
                        double grade = Relief.interpolate(0.40, 0.90, smooth(towardRim));
                        int roadGround = Math.floorDiv(surface[street] - 1, 2);
                        double range = Math.max(0.5, 1 + setback * grade + texture * Math.min(1, setback / 5));
                        target = Math.clamp(target, roadGround - range, roadGround + range);
                    }
                    int wet = shore[cell];
                    if (distance < radius - 4 && wet >= 0) {
                        double setback = Math.hypot(cell % width - wet % width, cell / width - wet / width);
                        double approach = smooth(Math.clamp((setback - 1) / 16, 0, 1));
                        target = Relief.interpolate(water[wet] + 1 + 0.4 * texture, target, approach);
                    }
                    if (bank != DRY) {
                        target = bank + 1;
                    }
                    grades[cell] = (short) Math.round(target);
                    floor[cell] = (short) (bank == DRY ? DRY : bank + 1);
                }
                if (touches(wx + 1, wz)) {
                    east[cell] = (byte) groundGrade(wx, wz, wx + 1, wz);
                }
                if (touches(wx, wz + 1)) {
                    south[cell] = (byte) groundGrade(wx, wz, wx, wz + 1);
                }
            }
        }
        relax(floor, fixed, null, east, south);
        for (int cell = 0; cell < grades.length; cell++) {
            grades[cell] = (short) Math.max(grades[cell], floor[cell]);
        }
        relax(grades, fixed, floor, east, south);
        for (int cell = width; cell < grades.length - width; cell++) {
            if (grades[cell] == DRY) {
                continue;
            }
            int wx = x - extent() + cell % width;
            int wz = z - extent() + cell / width;
            if (paving[cell] == 0) {
                surface[cell] = (short) ((grades[cell] + 1) * 2);
            }
            if (!inside(wx, wz) || !inside(wx + 1, wz)) {
                countConflict(cell, cell + 1, Byte.toUnsignedInt(east[cell]));
            }
            if (!inside(wx, wz) || !inside(wx, wz + 1)) {
                countConflict(cell, cell + width, Byte.toUnsignedInt(south[cell]));
            }
        }
    }

    private int groundGrade(int x, int z, int nx, int nz) {
        if (inside(x, z) && inside(nx, nz)) {
            // A low bank can meet its back slope across a short riprap shoulder.
            if (paving(x, z) == 0 && paving(nx, nz) == 0 && (bankLevel(x, z) != DRY) != (bankLevel(nx, nz) != DRY)) {
                return 2;
            }
            return 1;
        }
        return Math.min(255, permittedRise(x, z, nx, nz));
    }

    private void countConflict(int cell, int other, int rise) {
        if (rise != 0 && grades[other] != DRY && Math.abs(grades[cell] - grades[other]) > rise) {
            blendConflicts++;
            double angle = Math.atan2(cell / width - extent(), cell % width - extent());
            int sector = (int) Math.floor(angle * failedSectors.length / Math.TAU);
            failedSectors[Math.floorMod(sector, failedSectors.length)] = true;
            failedSectors[Math.floorMod(sector + 1, failedSectors.length)] = true;
        }
    }

    private static double smooth(double fraction) {
        return fraction * fraction * (3 - 2 * fraction);
    }

    private void relax(short[] height, boolean[] fixed, short[] floor, byte[] east, byte[] south) {
        boolean changed;
        do {
            changed = false;
            for (int row = 1; row < width - 1; row++) {
                for (int column = 1; column < width - 1; column++) {
                    int i = row * width + column;
                    changed |= limit(height, fixed, i, i - 1, Byte.toUnsignedInt(east[i - 1]), i - width, Byte.toUnsignedInt(south[i - width]), floor);
                }
            }
            for (int row = width - 2; row > 0; row--) {
                for (int column = width - 2; column > 0; column--) {
                    int i = row * width + column;
                    changed |= limit(height, fixed, i, i + 1, Byte.toUnsignedInt(east[i]), i + width, Byte.toUnsignedInt(south[i]), floor);
                }
            }
        } while (changed);
    }

    private boolean limit(short[] heights, boolean[] fixed, int cell, int horizontal, int horizontalRise,
            int vertical, int verticalRise, short[] floor) {
        if (fixed[cell] || grades[cell] == DRY) {
            return false;
        }
        boolean lowerBound = floor == null;
        int previous = heights[cell];
        int boundX = heightBound(heights, horizontal, horizontalRise, lowerBound);
        int boundZ = heightBound(heights, vertical, verticalRise, lowerBound);
        int next = lowerBound ? Math.max(previous, Math.max(boundX, boundZ))
                : Math.max(floor[cell], Math.min(previous, Math.min(boundX, boundZ)));
        heights[cell] = (short) next;
        return next != previous;
    }

    private static int heightBound(short[] heights, int adjacent, int rise, boolean lowerBound) {
        if (rise == 0 || heights[adjacent] == DRY) {
            return lowerBound ? DRY : Short.MAX_VALUE;
        }
        return heights[adjacent] + (lowerBound ? -rise : rise);
    }
}
