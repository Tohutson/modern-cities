package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.zip.GZIPInputStream;

final class ReliefColumns {
    private static final short MISSING = Short.MIN_VALUE;
    private static final int INFINITY = 16_000;
    private static final int INNER_FEATHER = 36;
    private static final int INSIDE = 1, RING = 2, RIM = 3, OUTSIDE = 4;
    record Issue(String rule, int x, int z, int otherX, int otherZ, double actual, double limit) {}
    record Wall(int x, int z, double terrain, double crest) {}
    record Audit(int blockColumns, int blockErrors, int bankColumns, int ringBankColumns, int bankErrors,
                 int rimColumns, int rimMatches, int blendPairs, int wetColumns, int waterPairs,
                 int waterSteps, int waterMaskChanges, List<Issue> waterLevelRepairs, String hash, int[] ringWidths,
                 List<Issue> blendConflicts,
                 List<Issue> waterConflicts, List<Wall> retainingWalls,
                 int boundaryCorrections, int highBankColumns, double tallestBank,
                 List<Issue> highBankHotspots, int weirColumns, double minimumWeirCrest) {}

    private final ReliefSurface surface;
    private final int extent, width, radius;
    private final short[] nativeColumns, wet, height, face;
    private final byte[] zone;
    private final List<ReliefGround.Range> ranges;
    private final int[] ringWidths;
    private final int[] ring;
    private int[] ringBanks;
    private int boundaryCorrections;
    private final List<Issue> blendConflicts = new ArrayList<>();
    private final List<Issue> waterConflicts = new ArrayList<>();
    private final List<Wall> walls = new ArrayList<>();
    private final List<Issue> waterRepairs = new ArrayList<>();
    private final MessageDigest digest = MessageDigest.getInstance("SHA-256");

    private record NativeRim(int extent, short[] columns) {}

    private static NativeRim read(ReliefSurface surface, Path input) throws Exception {
        int radius = surface.survey.radius();
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(input))))) {
            if (in.readLong() != surface.survey.seed() || in.readInt() != surface.survey.x()
                    || in.readInt() != surface.survey.z() || in.readInt() != radius) {
                throw new IllegalArgumentException("Exact rim survey belongs to a different site");
            }
            int extent = in.readInt();
            int width = 2 * extent + 1;
            short[] nativeColumns = new short[width * width];
            Arrays.fill(nativeColumns, MISSING);
            int x;
            while ((x = in.read()) != -1) {
                x = (short) ((x << 8) | in.readUnsignedByte());
                int z = in.readShort();
                nativeColumns[(z + extent) * width + x + extent] = in.readShort();
            }
            return new NativeRim(extent, nativeColumns);
        }
    }

    private ReliefColumns(ReliefSurface surface, NativeRim rim, List<ReliefGround.Range> ranges) throws Exception {
        this.surface = surface;
        this.ranges = ranges;
        radius = surface.survey.radius();
        extent = rim.extent();
        width = 2 * extent + 1;
        nativeColumns = rim.columns();
        wet = new short[nativeColumns.length];
        Arrays.fill(wet, MISSING);
        height = new short[nativeColumns.length];
        face = new short[nativeColumns.length];
        zone = new byte[nativeColumns.length];
        ringWidths = surface.survey.rings().clone();
        var indices = new int[(int) (Math.PI * (extent * extent - (radius - INNER_FEATHER) * (radius - INNER_FEATHER))) + width];
        int cursor = 0;
        for (int i = 0; i < nativeColumns.length; i++) {
            if (nativeColumns[i] != MISSING || cityFringe(i)) {
                indices[cursor++] = i;
            }
        }
        ring = Arrays.copyOf(indices, cursor);
    }

    static ReliefColumns fit(ReliefSurface surface, Path input, ReliefGround.Result ground) throws Exception {
        return fit(surface, read(surface, input), ground);
    }

    static ReliefColumns fit(ReliefSurface surface, int extent, short[] nativeColumns, ReliefGround.Result ground)
            throws Exception {
        return fit(surface, new NativeRim(extent, nativeColumns), ground);
    }

    private static ReliefColumns fit(ReliefSurface surface, NativeRim rim, ReliefGround.Result ground) throws Exception {
        var columns = new ReliefColumns(surface, rim, ground.ranges());
        columns.finish(ground.heights());
        return columns;
    }

    int[] widths() {
        return ringWidths.clone();
    }

    @FunctionalInterface
    interface FittedColumn {
        void accept(int x, int z, int halfHeight, int water, int nativeHeight, boolean weir);
    }

    private void finish(float[] coarse) {
        fillCity();
        markZones(coarse);
        levelShallows();
        checkNativeBanks();
        if (widen()) {
            markZones(coarse);
            levelShallows();
        }
        blendConflicts.clear();
        int[] bank = fitRing();
        for (int attempt = 0; !blendConflicts.isEmpty() && attempt < 3 && widen(); attempt++) {
            blendConflicts.clear();
            markZones(coarse);
            levelShallows();
            bank = fitRing();
        }
        ringBanks = bank;
    }

    private boolean widen() {
        boolean wider = false;
        for (var issue : blendConflicts) {
            int sector = (int) Math.round(sector(issue.x(), issue.z()));
            for (int offset = -4; offset <= 4; offset++) {
                int id = Math.floorMod(sector + offset, ringWidths.length);
                int next = Math.min(extent - radius - 2, ringWidths[id] + 32 - 6 * Math.abs(offset));
                wider |= next > ringWidths[id];
                ringWidths[id] = next;
            }
        }
        return wider;
    }

    private void levelShallows() {
        waterRepairs.clear();
        for (int i : ring) {
            if ((zone[i] != RING && zone[i] != RIM) || wet[i] != 61 || edge(i)) {
                continue;
            }
            int lo = 62, hi = 61;
            for (int j : new int[]{i - 1, i + 1, i - width, i + width}) {
                if (wet[j] != MISSING) {
                    lo = Math.min(lo, wet[j]);
                    hi = Math.max(hi, wet[j]);
                }
            }
            if (lo == 62 && hi == 62) {
                waterRepairs.add(issue("inboard shallow lip", i, i, wet[i], hi));
            }
        }
        if (surface.works != null) levelJoinedPockets();
        for (var repair : waterRepairs) {
            wet[index(repair.x(), repair.z())] = (short) repair.limit();
        }
    }

    private void levelJoinedPockets() {
        var visited = new HashSet<Integer>();
        for (int start : ring) {
            if (zone[start] != RING || wet[start] == MISSING || wet[start] == 62 || !visited.add(start)) continue;
            var queue = new ArrayDeque<Integer>();
            var pocket = new ArrayList<Integer>();
            queue.add(start);
            boolean joinsCity = false, nativeEdge = false;
            while (!queue.isEmpty()) {
                int i = queue.removeFirst();
                pocket.add(i);
                nativeEdge |= zone[i] >= RIM || edge(i);
                for (int j : new int[]{i - 1, i + 1, i - width, i + width}) {
                    if (j < 0 || j >= wet.length || wet[j] == MISSING) continue;
                    if (wet[j] == 62) {
                        joinsCity |= zone[j] == INSIDE;
                    } else if (zone[j] >= RING && visited.add(j)) {
                        queue.add(j);
                    }
                }
            }
            if (joinsCity && !nativeEdge) {
                for (int i : pocket) waterRepairs.add(issue("joined inboard pool", i, i, wet[i], 62));
            }
        }
    }

    private void checkNativeBanks() {
        for (int i : ring) {
            if (active(i) && edge(i)) {
                int nativeHeight = nativeColumns[i] >> 1;
                int bank = bank(i);
                if (bank != MISSING && nativeHeight < bank - 1) {
                    blendConflicts.add(issue("native bank below water", i, i, nativeHeight, bank - 1));
                }
            }
        }
    }

    private void markZones(float[] coarse) {
        for (int i : ring) {
            int x = x(i), z = z(i);
            if (Math.abs(x) == extent || Math.abs(z) == extent) continue;
            double r = Math.sqrt(x * x + z * z);
            if (x * x + z * z <= radius * radius) {
                zone[i] = INSIDE;
                double ground = ReliefSurface.interpolate(surface, coarse, x, z);
                if (face[i] > 0) {
                    var range = ranges.get(face[i] - 1);
                    ground = Math.clamp(ground, range.low(), range.high());
                }
                height[i] = (short) Math.round(Math.max(ground, face[i] > 0 ? MISSING : bank(i)));
                continue;
            }
            double sector = sector(x, z);
            int start = (int) sector;
            double reach = radius + ReliefSurface.mix(ringWidths[start % ringWidths.length],
                    ringWidths[(start + 1) % ringWidths.length], sector - start);
            zone[i] = (byte) (r > reach ? OUTSIDE : r >= reach - ReliefSurface.NATIVE_RIM ? RIM : RING);
            wet[i] = (nativeColumns[i] & 1) == 0 ? MISSING : (short) (nativeColumns[i] >> 1);
            double desired = zone[i] == OUTSIDE ? nativeColumns[i] >> 1
                    : ReliefSurface.mix(ReliefSurface.interpolate(surface, coarse, x, z), nativeColumns[i] >> 1,
                            ReliefSurface.smooth((r - radius) / (reach - radius)));
            height[i] = (short) Math.round(desired);
        }
    }

    private void fillCity() {
        // Scan the original polygon boundaries at each column centre, including all holes.
        raster(surface.waterGeometry, (x, z) -> {
            if (x * x + z * z <= radius * radius) {
                wet[index(x, z)] = (short) Math.floor(surface.wetHeight(x, z) + 1e-7);
            }
        });
        if (surface.works != null) {
            for (int i : ring) {
                if (nativeColumns[i] == MISSING || !cityFringe(i)) continue;
                short nativeWater = (nativeColumns[i] & 1) == 0 ? MISSING
                        : (short) surface.wetHeight(x(i), z(i));
                if ((nativeWater == MISSING) != (wet[i] == MISSING)) boundaryCorrections++;
                wet[i] = nativeWater;
            }
        }
        for (int k = 0; k < ranges.size(); k++) {
            short id = (short) (k + 1);
            raster(ranges.get(k).polygon(), (x, z) -> {
                if (x * x + z * z <= radius * radius) {
                    face[index(x, z)] = id;
                }
            });
        }
    }

    private int[] fitRing() {
        short[] floor = new short[height.length], ceiling = new short[height.length];
        int[] banks = new int[ring.length];
        Arrays.fill(banks, MISSING);
        for (int p = 0; p < ring.length; p++) {
            int i = ring[p];
            if (!active(i)) {
                continue;
            }
            int bank = bank(i);
            banks[p] = bank;
            boolean fixed = zone[i] == OUTSIDE || edge(i) || (zone[i] == INSIDE
                    && (face[i] > 0 || zone[i - 1] == 0 || zone[i + 1] == 0
                    || zone[i - width] == 0 || zone[i + width] == 0));
            if (fixed && zone[i] != INSIDE) {
                height[i] = (short) (nativeColumns[i] >> 1);
            }
            floor[i] = fixed ? height[i] : MISSING;
            ceiling[i] = (short) (fixed ? height[i] : INFINITY);
        }
        relax(ceiling, false);
        for (int p = 0; p < ring.length; p++) {
            int i = ring[p];
            if (active(i)) {
                floor[i] = (short) Math.max(floor[i], Math.min(banks[p], ceiling[i]));
            }
        }
        relax(floor, true);
        for (int i : ring) {
            if (!active(i)) {
                continue;
            }
            if (floor[i] > ceiling[i]) {
                blendConflicts.add(issue("fixed blend bounds", i, i, floor[i], ceiling[i]));
            } else {
                height[i] = (short) Math.clamp(height[i], floor[i], ceiling[i]);
            }
        }
        // A second pair of envelopes smooths the feasible target without moving its hard bounds.
        if (blendConflicts.isEmpty()) {
            for (int i : ring) {
                floor[i] = height[i];
                ceiling[i] = height[i];
            }
            relax(floor, true);
            relax(ceiling, false);
            for (int i : ring) {
                if (active(i)) {
                    height[i] = (short) Math.floorDiv(floor[i] + ceiling[i], 2);
                }
            }
        }
        checkNativeBanks();
        return banks;
    }

    private void relax(short[] levels, boolean lower) {
        boolean changed;
        do {
            changed = false;
            for (int i : ring) {
                changed |= relaxAt(levels, lower, i, -1, -width);
            }
            for (int p = ring.length - 1; p >= 0; p--) {
                changed |= relaxAt(levels, lower, ring[p], 1, width);
            }
        } while (changed);
    }

    private boolean relaxAt(short[] levels, boolean lower, int i, int dx, int dz) {
        if (!active(i)) {
            return false;
        }
        int old = levels[i], next = old;
        for (int j = i + dx; ; j = i + dz) {
            if (linked(i, j)) {
                int allowance = rise(i, j);
                next = lower ? Math.max(next, levels[j] - allowance) : Math.min(next, levels[j] + allowance);
            }
            if (j == i + dz) {
                break;
            }
        }
        levels[i] = (short) next;
        return next != old;
    }

    private boolean active(int i) {
        return i >= 0 && i < zone.length && zone[i] != 0 && wet[i] == MISSING;
    }

    private boolean linked(int a, int b) {
        return active(b) && !(zone[a] == OUTSIDE && zone[b] == OUTSIDE)
                && !(zone[a] == INSIDE && zone[b] == INSIDE && face[a] > 0 && face[b] > 0);
    }

    private boolean edge(int i) {
        return zone[i] != OUTSIDE && zone[i] != INSIDE
                && (zone[i - 1] == OUTSIDE || zone[i + 1] == OUTSIDE
                || zone[i - width] == OUTSIDE || zone[i + width] == OUTSIDE);
    }

    private int rise(int a, int b) {
        return zone[a] >= RIM && zone[b] >= RIM
                ? Math.max(1, Math.abs((nativeColumns[a] >> 1) - (nativeColumns[b] >> 1))) : 1;
    }

    private int bank(int i) {
        int water = Math.max(Math.max(wet[i - 1], wet[i + 1]), Math.max(wet[i - width], wet[i + width]));
        return water == MISSING ? MISSING : water + 1;
    }

    Audit audit(float[] coarse, FittedColumn export) {
        int[] banks = ringBanks;
        int rim = 0, matches = 0, pairs = 0, ringBanks = 0, bankErrors = 0;
        for (int p = 0; p < ring.length; p++) {
            int i = ring[p];
            if (zone[i] == OUTSIDE || zone[i] == 0) {
                continue;
            }
            if (edge(i)) {
                rim++;
                if ((wet[i] != MISSING ? wet[i] : height[i]) == nativeColumns[i] >> 1) {
                    matches++;
                } else {
                    blendConflicts.add(issue("native rim height", i, i, height[i], nativeColumns[i] >> 1));
                }
            }
            if (zone[i] != INSIDE && wet[i] == MISSING && banks[p] != MISSING) {
                ringBanks++;
                if (height[i] < banks[p]) {
                    if (!edge(i)) {
                        walls.add(new Wall(x(i), z(i), height[i], banks[p]));
                    } else if (banks[p] - height[i] > 1) {
                        bankErrors++;
                    }
                }
            }
            if (active(i) && zone[i] != INSIDE) {
                pairs += checkPair(i, i + 1) + checkPair(i, i + width);
                if (zone[i - 1] == OUTSIDE) pairs += checkPair(i, i - 1);
                if (zone[i - width] == OUTSIDE || zone[i - width] == INSIDE) pairs += checkPair(i, i - width);
                if (zone[i - 1] == INSIDE) pairs += checkPair(i, i - 1);
            }
        }

        int blocks = 0, blockErrors = 0, cityBanks = 0, wetCount = 0, waterPairs = 0, waterSteps = 0, masks = 0;
        int highBanks = 0, weirColumns = 0;
        double tallestBank = 0, lowestWeirCrest = Double.POSITIVE_INFINITY;
        var highBankHotspots = new LinkedHashMap<Long, Issue>();
        float[] fittedSamples = surface.works == null ? null : coarse.clone();
        byte[] bytes = new byte[width * 3];
        for (int z = -extent + 1; z < extent; z++) {
            int used = 0;
            for (int x = -extent + 1; x < extent; x++) {
                int i = index(x, z);
                boolean city = x * x + z * z <= radius * radius;
                if (!city && zone[i] != RING && zone[i] != RIM) {
                    continue;
                }
                if (wet[i] != MISSING) {
                    wetCount++;
                    for (int side = 0; side < 4; side++) {
                        int j = i + switch (side) { case 0 -> 1; case 1 -> width; case 2 -> -1; default -> -width; };
                        if (wet[j] == MISSING || (j < i && zone[j] != OUTSIDE)) {
                            continue;
                        }
                        waterPairs++;
                        int delta = Math.abs(wet[i] - wet[j]);
                        // One block is the discrete downstream step of the designed river.
                        if (surface.works == null && delta == 1 && city && surface.riverFall(x, z, x(j), z(j))) {
                            waterSteps++;
                        } else if (delta > 0) {
                            waterConflicts.add(issue("water level discontinuity", i, j, wet[i], wet[j]));
                        }
                    }
                }
                if (city && nativeColumns[i] != MISSING && (surface.works == null
                        ? wet[i] == MISSING && (nativeColumns[i] & 1) != 0
                        : (wet[i] == MISSING) != ((nativeColumns[i] & 1) == 0))) {
                    masks++;
                }
                int exact = wet[i] == MISSING ? height[i] * 2 : wet[i] * 2;
                boolean weir = false;
                if (city && wet[i] == MISSING) {
                    double ground = ReliefSurface.interpolate(surface, coarse, x, z);
                    int shore = bank(i);
                    if (shore != MISSING) cityBanks++;
                    if (face[i] > 0) {
                        blocks++;
                        var range = ranges.get(face[i] - 1);
                        ground = Math.clamp(Math.max(shore, ground), range.low(), range.high());
                        if (ground < range.low() || ground > range.high()) blockErrors++;
                        if (shore > range.high()) walls.add(new Wall(x, z, ground, shore));
                    } else {
                        ground = Math.max(ground, shore);
                    }
                    if (zone[i] == INSIDE && face[i] == 0) ground = Math.max(height[i], shore);
                    if (surface.works != null && shore != MISSING) {
                        double top = shore + 4;
                        if (zone[i] == 0) {
                            double low = face[i] == 0 ? shore : ranges.get(face[i] - 1).low();
                            ground = Math.max(low, Math.min(top, ground));
                        }
                        double exposed = Math.max(ground, shore) - shore + 1;
                        if (exposed > 5) {
                            highBanks++;
                            long tile = ((long) Math.floorDiv(x, 100) << 32) | (Math.floorDiv(z, 100) & 0xffffffffL);
                            String rule = zone[i] != 0 ? "blend bank" : "block frontage above shore apron";
                            var issue = issue(rule, i, i, exposed, 5);
                            highBankHotspots.merge(tile, issue, (a, b) -> a.actual() >= b.actual() ? a : b);
                        }
                        tallestBank = Math.max(tallestBank, exposed);
                    }
                    if (surface.works != null && surface.works.onWeir(x, z)) {
                        ground = Math.max(ground, surface.works.upperLevel() + 1);
                        lowestWeirCrest = Math.min(lowestWeirCrest, ground);
                        weir = true;
                        weirColumns++;
                    }
                    exact = (int) Math.round(ground * 2);
                }
                if (fittedSamples != null && city && x % ReliefSurface.STEP == 0 && z % ReliefSurface.STEP == 0) {
                    int sample = surface.index(x, z);
                    fittedSamples[sample] = exact / 2f;
                    surface.water[sample] = wet[i] == MISSING ? Float.NaN : wet[i];
                }
                if (export != null) {
                    int nativeHeight = nativeColumns[i] == MISSING ? exact / 2 : nativeColumns[i] >> 1;
                    export.accept(x, z, exact, wet[i], nativeHeight, weir);
                }
                bytes[used++] = (byte) (exact >> 8);
                bytes[used++] = (byte) exact;
                bytes[used++] = (byte) (wet[i] == MISSING ? 0 : 1);
            }
            digest.update(bytes, 0, used);
        }
        for (var wall : walls) {
            digest.update(wall.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (fittedSamples != null) System.arraycopy(fittedSamples, 0, coarse, 0, coarse.length);
        for (int i = 0; i < coarse.length; i++) {
            int j = index(surface.x(i), surface.z(i));
            if (j < 0 || j >= zone.length) continue;
            if (zone[j] >= RING && zone[j] <= OUTSIDE) {
                coarse[i] = height[j];
                surface.water[i] = wet[j] == MISSING ? Float.NaN : wet[j];
            }
        }
        return new Audit(blocks, blockErrors, cityBanks, ringBanks, bankErrors, rim, matches, pairs,
                wetCount, waterPairs, waterSteps, masks, List.copyOf(waterRepairs), HexFormat.of().formatHex(digest.digest()), ringWidths,
                blendConflicts, waterConflicts, walls, boundaryCorrections, highBanks, tallestBank,
                List.copyOf(highBankHotspots.values()), weirColumns, weirColumns == 0 ? 0 : lowestWeirCrest);
    }

    private int checkPair(int i, int j) {
        if (!linked(i, j)) return 0;
        int difference = Math.abs(height[i] - height[j]), limit = rise(i, j);
        if (difference > limit) blendConflicts.add(issue("blend rise", i, j, difference, limit));
        return 1;
    }

    private Issue issue(String rule, int i, int j, double actual, double limit) {
        return new Issue(rule, x(i), z(i), x(j), z(j), actual, limit);
    }

    private double sector(int x, int z) {
        return (1 + Math.atan2(z, x) / Math.TAU) * ringWidths.length;
    }

    private boolean cityFringe(int index) {
        int x = x(index), z = z(index);
        int squared = x * x + z * z;
        return squared <= radius * radius && squared >= (radius - INNER_FEATHER) * (radius - INNER_FEATHER);
    }

    private int index(int x, int z) {
        return (z + extent) * width + x + extent;
    }

    private int x(int i) { return i % width - extent; }
    private int z(int i) { return i / width - extent; }

    @FunctionalInterface
    private interface Column { void accept(int x, int z); }

    private void raster(Geometry geometry, Column column) {
        for (int p = 0; p < geometry.getNumGeometries(); p++) {
            var polygon = (Polygon) geometry.getGeometryN(p);
            int start = Math.max(-radius, (int) Math.ceil(polygon.getEnvelopeInternal().getMinY()));
            int end = Math.min(radius, (int) Math.floor(polygon.getEnvelopeInternal().getMaxY()));
            if (end < start) continue;
            var rows = new ArrayList<List<Double>>(end - start + 1);
            for (int z = start; z <= end; z++) rows.add(new ArrayList<>());
            crossings(polygon.getExteriorRing(), start, end, rows);
            for (int h = 0; h < polygon.getNumInteriorRing(); h++) {
                crossings(polygon.getInteriorRingN(h), start, end, rows);
            }
            for (int row = 0; row < rows.size(); row++) {
                var cuts = rows.get(row);
                cuts.sort(Double::compare);
                for (int j = 1; j < cuts.size(); j += 2) {
                    int left = Math.max(-radius, (int) Math.ceil(cuts.get(j - 1)));
                    int right = Math.min(radius + 1, (int) Math.ceil(cuts.get(j)));
                    for (int x = left; x < right; x++) column.accept(x, start + row);
                }
            }
        }
    }

    private static void crossings(LineString line, int start, int end, List<List<Double>> rows) {
        var points = line.getCoordinates();
        for (int i = 1; i < points.length; i++) {
            var a = points[i - 1];
            var b = points[i];
            int first = Math.max(start, (int) Math.ceil(Math.min(a.y, b.y)));
            int last = Math.min(end + 1, (int) Math.ceil(Math.max(a.y, b.y)));
            for (int z = first; z < last; z++) rows.get(z - start).add(a.x + (b.x - a.x) * (z - a.y) / (b.y - a.y));
        }
    }
}
