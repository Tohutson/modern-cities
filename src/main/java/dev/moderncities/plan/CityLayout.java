package dev.moderncities.plan;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

import dev.moderncities.plan.CityPlan.District;
import dev.moderncities.plan.CityPlan.Point;
import dev.moderncities.plan.CityPlan.StreetClass;

/** The block-resolution ground plan. The preview and chunk generator read the same cells. */
public final class CityLayout {
    public static final int PRODUCTION_RADIUS_CAP = 1024;
    public static final int DRY = Short.MIN_VALUE;
    public static final int SIDEWALK = 4;
    private static final int DESIGNED_VERSION = 7;
    public static final int WHITE_PAINT = 1;
    public static final int YELLOW_PAINT = 2;
    public static final int CURB = 3;
    private static final int NATIVE_RIM_DEPTH = 20;
    private static final int PIER_SPACING = 14;
    private static final int MAX_DECK_RUN = 18;

    private final int x, z, radius, blend, width;
    private final byte[] rings;
    private final int firstChunkX, firstChunkZ, chunkColumns, chunkRows;
    private final boolean[] occupiedChunks;
    private double[] gradeMaxima;
    private final short[] surface;
    private final short[] base;
    private final short[] water;
    private final short[] grades;
    private final byte[] paving;
    private final byte[] zones;
    private final byte[] flags;
    private final byte[] dressing;
    private static final int BUILT_WATER = 1;
    private static final int WATERFRONT = 4;
    private static final int PIER = 8;
    private static final int JUNCTION = 16;
    private static final int WEIR = 32;

    private CityLayout(int x, int z, int radius, int blend, byte[] rings) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.blend = blend;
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
        Arrays.fill(water, (short) DRY);
        paving = new byte[width * width];
        zones = new byte[width * width];
        flags = new byte[width * width];
        dressing = new byte[width * width];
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
            layout = new CityLayout(x, z, radius, blend, rings);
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
            propagatePaving(raised, -1, false);
            joinBlend();
            stepsAfter = inspectSteps(null);
            layout.designPiers();
            return layout;
        }

        public StepAudit stepsBefore() { return stepsBefore; }
        public StepAudit stepsAfter() { return stepsAfter; }

        private void propagatePaving(ArrayDeque<Integer> queue, int delta, boolean lower) {
            while (!queue.isEmpty()) {
                int cell = queue.removeFirst(), bound = layout.surface[cell] + delta;
                for (int next : new int[]{cell - 1, cell + 1, cell - layout.width, cell + layout.width}) {
                    if (layout.paving[next] != 0
                            && (lower ? layout.surface[next] > bound : layout.surface[next] < bound)) {
                        layout.surface[next] = (short) bound;
                        queue.addLast(next);
                    }
                }
            }
        }

        private void joinBlend() {
            var lower = new ArrayDeque<Integer>();
            var raise = new ArrayDeque<Integer>();
            var ceilings = new LinkedHashMap<Integer, Integer>();
            int[][] directions = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
            int radius = layout.radius;
            for (int z = layout.z - radius; z <= layout.z + radius; z++) {
                int dz = z - layout.z;
                int east = (int) Math.sqrt((long) radius * radius - (long) dz * dz);
                int west = Math.abs(dz) >= radius - 1 ? 0 : (int) Math.sqrt((long) (radius - 1) * (radius - 1) - (long) dz * dz);
                for (int offset = west; offset <= east; offset++) {
                    for (int x : new int[]{layout.x - offset, layout.x + offset}) {
                        if (layout.paving(x, z) == 0 || layout.water(x, z) != DRY) continue;
                        int cell = layout.index(x, z), minimum = Integer.MIN_VALUE, maximum = Integer.MAX_VALUE;
                        for (int[] dir : directions) {
                            int nx = x + dir[0], nz = z + dir[1];
                            if (layout.inside(nx, nz) || layout.water(nx, nz) != DRY) continue;
                            int height = layout.blendedGround(nx, nz), rise = layout.permittedRise(x, z, nx, nz);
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
            propagatePaving(raise, -1, false);
            ceilings.forEach((cell, maximum) -> {
                if (layout.surface[cell] > maximum) {
                    layout.surface[cell] = (short) (int) maximum;
                    lower.addLast(cell);
                }
            });
            propagatePaving(lower, 1, true);
        }

        private StepAudit inspectSteps(ArrayDeque<Integer> highCells) {
            var worst = new ArrayList<Step>();
            int count = 0, width = layout.width;
            for (int cell = width; cell < layout.paving.length - width; cell++) {
                if (layout.paving[cell] == 0) continue;
                count += inspectStep(cell, cell + 1, highCells, worst)
                        + inspectStep(cell, cell + width, highCells, worst);
            }
            return new StepAudit(count, List.copyOf(worst));
        }

        private int inspectStep(int cell, int next, ArrayDeque<Integer> highCells, List<Step> worst) {
            if (layout.paving[next] == 0) return 0;
            int rise = layout.surface[next] - layout.surface[cell], magnitude = Math.abs(rise);
            if (magnitude <= 1) return 0;
            if (highCells != null) highCells.addLast(rise > 0 ? next : cell);
            if (worst.size() < 5 || magnitude > worst.getLast().halfBlocks()) {
                int width = layout.width, x = layout.x - layout.extent(), z = layout.z - layout.extent();
                worst.add(new Step(x + cell % width, z + cell / width, x + next % width, z + next / width, magnitude));
                worst.sort(Comparator.comparingInt(Step::halfBlocks).reversed());
                if (worst.size() > 5) worst.removeLast();
            }
            return 1;
        }
    }

    public boolean designed() {
        return true;
    }

    public boolean weir(int x, int z) {
        return touches(x, z) && (flags[index(x, z)] & WEIR) != 0;
    }

    public boolean inPlantingFreeRim(int x, int z) {
        return !inside(x, z) && outerRim(x, z);
    }

    private void designPiers() {
        int[] distance = new int[paving.length];
        Arrays.fill(distance, Integer.MAX_VALUE);
        var queue = new ArrayDeque<Integer>();
        for (int i = 0; i < paving.length; i++) {
            if (paving[i] == 0) continue;
            int wx = x - extent() + i % width, wz = z - extent() + i / width;
            boolean pier = water[i] != DRY && Math.floorMod(wx, PIER_SPACING) < 2 && Math.floorMod(wz, PIER_SPACING) < 2;
            if (pier || water[i] == DRY) {
                if (pier) flags[i] |= PIER;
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
        while (!queue.isEmpty()) {
            int cell = queue.removeFirst(), next = distance[cell] + 1;
            for (int n : new int[]{cell - 1, cell + 1, cell - width, cell + width}) {
                if (paving[n] != 0 && next < distance[n] && next <= MAX_DECK_RUN) {
                    distance[n] = next;
                    queue.addLast(n);
                }
            }
        }
    }

    public double[] gradeMaxima() {
        return gradeMaxima == null ? null : gradeMaxima.clone();
    }

    public boolean junction(int x, int z) {
        return (flags[index(x, z)] & JUNCTION) != 0;
    }

    public void write(DataOutput output) throws IOException {
        output.writeInt(DESIGNED_VERSION);
        output.writeInt(x);
        output.writeInt(z);
        output.writeInt(radius);
        output.writeInt(blend);
        output.write(rings);
        for (int i = 0; i < base.length; i++) {
            output.writeShort(base[i]);
            output.writeShort(water[i]);
            output.writeShort(grades[i]);
            output.writeShort(surface[i]);
        }
        output.write(paving);
        output.write(zones);
        output.write(flags);
        output.write(dressing);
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
        if (version != DESIGNED_VERSION) {
            throw new IOException("Unsupported Modern Cities layout version");
        }
        int x = input.readInt(), z = input.readInt(), radius = input.readInt(), blend = input.readInt();
        boolean replay = Boolean.getBoolean("moderncities.verify.world")
                || Boolean.getBoolean("moderncities.verify.allowDesignedReplay");
        if (radius < SiteSelector.MIN_RADIUS || radius > (replay ? SiteSelector.MAX_RADIUS : PRODUCTION_RADIUS_CAP)
                || blend < 32 || blend > SiteSelector.MAX_BLEND) {
            throw new IOException("Invalid Modern Cities layout size");
        }
        byte[] rings = new byte[SiteSelector.EDGE_SAMPLES];
        input.readFully(rings);
        for (byte ring : rings) {
            int width = Byte.toUnsignedInt(ring);
            if (width < 32 || width > blend) {
                throw new IOException("Invalid Modern Cities blend profile");
            }
        }
        var layout = new CityLayout(x, z, radius, blend, rings);
        for (int i = 0; i < layout.base.length; i++) {
            layout.base[i] = input.readShort();
            layout.water[i] = input.readShort();
            layout.grades[i] = input.readShort();
            layout.surface[i] = input.readShort();
        }
        input.readFully(layout.paving);
        input.readFully(layout.zones);
        input.readFully(layout.flags);
        input.readFully(layout.dressing);
        return layout;
    }

    private int index(int worldX, int worldZ) { return (worldZ - z + extent()) * width + worldX - x + extent(); }
    public int x() { return x; }
    public int z() { return z; }
    public int radius() { return radius; }
    public int extent() { return radius + blend; }
    public double distance(int worldX, int worldZ) { return Math.hypot(worldX - x, worldZ - z); }
    public boolean inside(int worldX, int worldZ) { return distanceSquared(worldX, worldZ) <= (long) radius * radius; }

    public boolean touches(int worldX, int worldZ) {
        int reach = extent();
        long distance = distanceSquared(worldX, worldZ);
        if (distance >= (long) reach * reach) return false;
        int inner = radius + SiteSelector.baseBlend(radius);
        if (distance < (long) inner * inner) return true;
        double edge = edgeRadius(Math.atan2(worldZ - z, worldX - x));
        return distance < edge * edge;
    }

    public double edgeRadius(double angle) { return radius + SiteSelector.widthAt(rings, angle); }

    public boolean intersects(int minX, int minZ, int maxX, int maxZ) {
        int nearestX = Math.clamp(x, minX, maxX), nearestZ = Math.clamp(z, minZ, maxZ);
        if (touches(nearestX, nearestZ)) return true;
        if (distanceSquared(nearestX, nearestZ) >= (long) extent() * extent()) return false;
        for (int wz = Math.max(minZ, z - extent()); wz <= Math.min(maxZ, z + extent()); wz++) {
            for (int wx = Math.max(minX, x - extent()); wx <= Math.min(maxX, x + extent()); wx++) {
                if (touches(wx, wz)) return true;
            }
        }
        return false;
    }

    public boolean intersectsChunk(int chunkX, int chunkZ) {
        int col = chunkX - firstChunkX, row = chunkZ - firstChunkZ;
        return col >= 0 && col < chunkColumns && row >= 0 && row < chunkRows && occupiedChunks[row * chunkColumns + col];
    }

    private long distanceSquared(int worldX, int worldZ) { long dx = (long) worldX - x, dz = (long) worldZ - z; return dx * dx + dz * dz; }
    public int vanillaHeight(int worldX, int worldZ) { return base[index(worldX, worldZ)]; }
    public int water(int worldX, int worldZ) { return touches(worldX, worldZ) ? water[index(worldX, worldZ)] : DRY; }
    public boolean builtWater(int worldX, int worldZ) { return (flags[index(worldX, worldZ)] & BUILT_WATER) != 0; }
    public boolean waterfront(int worldX, int worldZ) { return (flags[index(worldX, worldZ)] & WATERFRONT) != 0; }
    public boolean pier(int worldX, int worldZ) { return (flags[index(worldX, worldZ)] & PIER) != 0; }
    public int paving(int worldX, int worldZ) { return paving[index(worldX, worldZ)]; }
    public District district(int worldX, int worldZ) { return District.values()[zones[index(worldX, worldZ)]]; }
    public StreetClass street(int worldX, int worldZ) { int m = paving(worldX, worldZ); return m == 0 || m == SIDEWALK ? null : StreetClass.values()[m - 1]; }
    public int surface(int x, int z) { return surface[index(x, z)]; }
    public int ground(int x, int z) { return Math.floorDiv(surface(x, z) - 1, 2); }
    public int effectiveGround(int x, int z) { return inside(x, z) ? ground(x, z) : blendedGround(x, z); }
    public boolean halfStep(int x, int z) { return (surface(x, z) & 1) != 0; }
    public boolean rim(int x, int z) { return !touches(x + 1, z) || !touches(x - 1, z) || !touches(x, z + 1) || !touches(x, z - 1); }

    public int permittedRise(int x, int z, int nx, int nz) {
        int nativeRise = Math.abs(vanillaHeight(x, z) - vanillaHeight(nx, nz));
        if (nativeRise <= 1) return 1;
        return outerRim(x, z) && outerRim(nx, nz) ? nativeRise : 1;
    }

    private boolean outerRim(int worldX, int worldZ) {
        int dx = worldX - x, dz = worldZ - z;
        return Math.hypot(dx, dz) >= edgeRadius(Math.atan2(dz, dx)) - NATIVE_RIM_DEPTH;
    }

    public int bankLevel(int x, int z) { return Math.max(Math.max(water(x - 1, z), water(x + 1, z)), Math.max(water(x, z - 1), water(x, z + 1))); }
    public int blendedGround(int worldX, int worldZ) { return grades[index(worldX, worldZ)]; }
}
