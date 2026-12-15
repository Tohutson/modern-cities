package dev.moderncities.bakeoff;

import com.google.gson.Gson;
import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

final class ReliefSurface {
    static final int STEP = 8;
    static final int NATIVE_RIM = 20;
    static final double BANK_MARGIN = 1;
    static final double DECK_MARGIN = 4;
    private static final int MISSING = Integer.MIN_VALUE;
    private static final int WATER_DATUM = 62;

    enum Setting {
        GENTLE(10, 12);
        final double base;
        final double hill;

        Setting(double base, double hill) {
            this.base = base;
            this.hill = hill;
        }
    }

    record Sample(int x, int z, int height, boolean water) {}
    record Survey(long seed, int x, int z, int radius, int step, int[] rings,
            Sample[] samples, Sample[] nativeWater, int upstream, int downstream,
            boolean joinsVanilla, boolean wetOutlet, boolean designedWater) {}

    final Survey survey;
    final int width;
    final int extent;
    final float[] target;
    final float[] water;
    final float[] bank;
    final byte[] zone;
    final int[] vanilla;
    final boolean[] nativeWet;
    final SketchSite site;
    final PreviewWaterworks works;
    final Geometry waterGeometry;
    private final IndexedPointInAreaLocator upperWater;
    final List<String> zones;
    private final float[] flatDistrict;
    private final float[] shoreDistance;
    private final float[] riverDistance;
    private final float[] riverLevel;
    private final int[] nearestWet;
    private final int[] rawWater;
    private final Setting setting;
    private final IndexedPointInAreaLocator waterArea;
    private final double outlet;

    ReliefSurface(SketchSite site, Path surveyPath, Setting setting, PreviewWaterworks works) throws Exception {
        this(site, read(surveyPath), setting, works);
    }

    private static Survey read(Path surveyPath) throws Exception {
        try (var reader = Files.newBufferedReader(surveyPath)) {
            return new Gson().fromJson(reader, Survey.class);
        }
    }

    ReliefSurface(SketchSite site, Survey survey, Setting setting, PreviewWaterworks works) {
        this.survey = survey;
        this.site = site;
        this.works = works;
        waterGeometry = works == null ? site.water : works.water();
        upperWater = works == null || works.upper().isEmpty() ? null : new IndexedPointInAreaLocator(works.upper());
        this.setting = setting;
        if (survey.radius() != site.radius || survey.step() != STEP) {
            throw new IllegalArgumentException("The relief survey does not match the fixed site");
        }
        if (survey.designedWater() && works == null) {
            throw new IllegalArgumentException("This survey requires a designed water plan");
        }
        extent = Math.ceilDiv(survey.radius() + 160 + 8, STEP) * STEP;
        width = 2 * extent / STEP + 1;
        int count = width * width;
        target = new float[count];
        water = new float[count];
        bank = new float[count];
        zone = new byte[count];
        vanilla = new int[count];
        nativeWet = new boolean[count];
        flatDistrict = new float[count];
        shoreDistance = new float[count];
        riverDistance = new float[count];
        riverLevel = new float[count];
        nearestWet = new int[count];
        rawWater = new int[count];
        Arrays.fill(water, Float.NaN);
        Arrays.fill(bank, Float.NaN);
        Arrays.fill(vanilla, MISSING);
        Arrays.fill(rawWater, MISSING);
        Arrays.fill(shoreDistance, Float.POSITIVE_INFINITY);
        Arrays.fill(nearestWet, -1);
        for (Sample sample : survey.samples()) {
            int idx = index(sample.x(), sample.z());
            if (idx >= 0) {
                vanilla[idx] = sample.height();
                nativeWet[idx] = sample.water();
            }
        }
        if (survey.nativeWater() != null) {
            for (Sample sample : survey.nativeWater()) {
                int idx = index(sample.x(), sample.z());
                if (idx >= 0) {
                    rawWater[idx] = sample.height();
                }
            }
        }
        outlet = survey.joinsVanilla() && survey.wetOutlet() ? survey.downstream() : WATER_DATUM;
        waterArea = new IndexedPointInAreaLocator(waterGeometry);
        var riverStart = site.river.extractPoint(site.river.getStartIndex());
        var riverEnd = site.river.extractPoint(site.river.getEndIndex());
        var bounds = new Envelope(riverStart, riverEnd);
        for (double k = 0; k <= site.river.getEndIndex(); k += 8) {
            bounds.expandToInclude(site.river.extractPoint(k));
        }
        bounds.expandBy(680);
        for (int i = 0; works == null && survey.joinsVanilla() && i < count; i++) {
            if (!bounds.contains(x(i), z(i))) {
                riverDistance[i] = 1000;
                riverLevel[i] = (float) outlet;
                continue;
            }
            var point = new Coordinate(x(i), z(i));
            double along = site.river.project(point);
            riverDistance[i] = (float) site.river.extractPoint(along).distance(point);
            riverLevel[i] = (float) (outlet + (1 - along / site.river.getEndIndex()) * 3);
        }
        zones = site.districts.keySet().stream().toList();
        var districts = site.districts.values().stream().map(d -> new IndexedPointInAreaLocator(d.area())).toList();
        var park = new IndexedPointInAreaLocator(site.park);
        for (int i = 0; i < count; i++) {
            double x = x(i), z = z(i), r = Math.hypot(x, z);
            if (r > survey.radius() && nativeWet[i]) {
                water[i] = vanilla[i];
            } else if (r <= survey.radius() && wet(x, z)) {
                water[i] = (float) wetHeight(x, z);
            }
            if (Float.isFinite(water[i])) {
                shoreDistance[i] = 0;
                nearestWet[i] = i;
            }
            var point = new Coordinate(x, z);
            if (park.locate(point) != Location.EXTERIOR) {
                zone[i] = (byte) zones.indexOf("park");
            } else {
                zone[i] = -1;
                for (int d = 0; d < districts.size(); d++) {
                    if (districts.get(d).locate(point) != Location.EXTERIOR) {
                        zone[i] = (byte) d;
                        break;
                    }
                }
            }
        }
        flattenDistricts();
        findShores();
        for (int i = 0; i < count; i++) {
            if (!Float.isFinite(water[i]) && shoreDistance[i] <= STEP + .01 && !nativeRim(i)) {
                bank[i] = (float) (water[nearestWet[i]] + BANK_MARGIN);
            }
            target[i] = (float) design(i);
        }
    }

    private void flattenDistricts() {
        int dense = zones.indexOf(SketchSite.DENSE);
        int retail = zones.indexOf(SketchSite.RETAIL);
        float[] crosses = new float[flatDistrict.length];
        // Box-filter the district mask in both directions to feather the flat districts' edges.
        int half = 18;
        for (int row = 0; row < width; row++) {
            int start = row * width;
            int sum = 0;
            for (int col = -half; col < width; col++) {
                if (col + half < width) {
                    byte add = zone[start + col + half];
                    sum += add == dense || add == retail ? 1 : 0;
                }
                if (col - half - 1 >= 0) {
                    byte remove = zone[start + col - half - 1];
                    sum -= remove == dense || remove == retail ? 1 : 0;
                }
                if (col >= 0) {
                    crosses[start + col] = sum / (float) (2 * half + 1);
                }
            }
        }
        for (int col = 0; col < width; col++) {
            double sum = 0;
            for (int row = -half; row < width; row++) {
                if (row + half < width) {
                    sum += crosses[(row + half) * width + col];
                }
                if (row - half - 1 >= 0) {
                    sum -= crosses[(row - half - 1) * width + col];
                }
                if (row >= 0) {
                    flatDistrict[row * width + col] = (float) smooth(sum / (2 * half + 1));
                }
            }
        }
    }

    private void findShores() {
        for (int i = 0; i < water.length; i++) {
            approach(i, -1, 0);
            approach(i, -1, -1);
            approach(i, 0, -1);
            approach(i, 1, -1);
        }
        for (int i = water.length - 1; i >= 0; i--) {
            approach(i, 1, 0);
            approach(i, 1, 1);
            approach(i, 0, 1);
            approach(i, -1, 1);
        }
    }

    private void approach(int i, int dx, int dz) {
        int col = i % width + dx, row = i / width + dz;
        if (col < 0 || row < 0 || col >= width || row >= width) {
            return;
        }
        int other = row * width + col;
        float distance = shoreDistance[other] + (dx == 0 || dz == 0 ? STEP : 11.314f);
        if (distance < shoreDistance[i]) {
            shoreDistance[i] = distance;
            nearestWet[i] = nearestWet[other];
        }
    }

    private double design(int i) {
        double x = x(i), z = z(i);
        boolean highRiver = works == null && survey.joinsVanilla();
        double mass = WATER_DATUM + setting.base + (highRiver ? 15 : 0);
        double waves = .42 * Math.cos((x + 300) / 410) * Math.cos((z - 360) / 520)
                + .35 * Math.sin((x + .40 * z) / 530)
                + .23 * Math.sin((z - .35 * x) / 300);
        double h = setting.hill * (1 - .65 * flatDistrict[i]) * (.35 + waves);
        h += 4 * Math.sin((x + z * .7) / 240) + 3 * Math.sin((z - x * .6) / 190);
        h -= 5 * Math.sin((x - .3 * z) / 390);
        h = mass + h * (highRiver ? .63 : 1);
        if (nearestWet[i] >= 0) {
            double shoreline = highRiver ? 85 : WATER_DATUM + DECK_MARGIN + 1;
            h = mix(shoreline, h, .64 + .36 * smooth(shoreDistance[i] / 420));
        }
        // Lift the whole valley shoulder toward the joined river's deck datum. The
        // lower neighbouring ponds must not make the target flip along their shared seam.
        if (!highRiver) {
            h = 76 + 10 * Math.tanh((h - 76) / 11);
            h += 1.5 * Math.sin((x + 950) / 195) * Math.exp(-Math.pow((z + 235) / 350, 2));
        } else {
            double shoulder = smooth((riverDistance[i] - site.riverWidth / 2 - 70) / 930);
            h = mix(riverLevel[i] + DECK_MARGIN + 1, h, shoulder);
        }
        if (works != null && nearestWet[i] >= 0) {
            double shore = water[nearestWet[i]] + DECK_MARGIN + .5;
            h = mix(shore, h, .22 + .78 * smooth(shoreDistance[i] / 175));
        }
        return h;
    }

    boolean inUpperReach(double x, double z) {
        return upperWater != null && upperWater.locate(new Coordinate(x, z)) != Location.EXTERIOR;
    }

    double target(double x, double z) {
        return interpolate(this, target, x, z);
    }

    static double interpolate(ReliefSurface surface, float[] field, double x, double z) {
        double col = (x + surface.extent) / STEP, row = (z + surface.extent) / STEP;
        int stride = surface.width;
        int left = Math.clamp((int) col, 0, stride - 2), top = Math.clamp((int) row, 0, stride - 2);
        int i = top * stride + left;
        double dx = Math.clamp(col - left, 0, 1), dz = Math.clamp(row - top, 0, 1);
        return mix(mix(field[i], field[i + 1], dx), mix(field[i + stride], field[i + stride + 1], dx), dz);
    }

    boolean wet(double x, double z) {
        return waterArea.locate(new Coordinate(x, z)) != Location.EXTERIOR;
    }

    double wetHeight(double x, double z) {
        if (works != null) {
            return inUpperReach(x, z) ? works.upperLevel() : WATER_DATUM;
        }
        if (!survey.joinsVanilla()) {
            // This fixed river body connects two standing waters at the same datum.
            return WATER_DATUM;
        }
        int i = index(x, z);
        if (rawWater[i] != MISSING) {
            return rawWater[i] < WATER_DATUM ? WATER_DATUM : rawWater[i];
        }
        return interpolate(this, riverDistance, x, z) <= site.riverWidth / 2 + 2
                ? interpolate(this, riverLevel, x, z) : WATER_DATUM;
    }

    boolean riverFall(double x, double z, double otherX, double otherZ) {
        return survey.joinsVanilla() && interpolate(this, riverDistance, x, z) <= site.riverWidth / 2 + 2
                && interpolate(this, riverDistance, otherX, otherZ) <= site.riverWidth / 2 + 2;
    }

    int deckFloor(LengthIndexedLine line, double start, double end) {
        double highest = -Double.MAX_VALUE;
        int steps = Math.max(1, (int) Math.ceil((end - start) / 2));
        for (int j = 0; j <= steps; j++) {
            var p = line.extractPoint(mix(start, end, (double) j / steps));
            highest = Math.max(highest, wetHeight(p.x, p.y));
        }
        return (int) Math.ceil(2 * (highest + DECK_MARGIN));
    }

    boolean nativeRim(int i) {
        return vanilla[i] != MISSING && Math.hypot(x(i), z(i)) >= reach(x(i), z(i)) - NATIVE_RIM;
    }

    double reach(double x, double z) {
        int[] widths = survey.rings();
        double sector = (1 + Math.atan2(z, x) / Math.TAU) * widths.length;
        int first = (int) sector % widths.length;
        return site.radius + mix(widths[first], widths[(first + 1) % widths.length], sector - Math.floor(sector));
    }

    int index(double x, double z) {
        int col = (int) Math.round((x + extent) / STEP);
        int row = (int) Math.round((z + extent) / STEP);
        return col < 0 || row < 0 || col >= width || row >= width ? -1 : row * width + col;
    }

    int x(int index) {
        return index % width * STEP - extent;
    }

    int z(int index) {
        return index / width * STEP - extent;
    }

    static double smooth(double t) {
        t = Math.clamp(t, 0, 1);
        return t * t * (3 - 2 * t);
    }

    static double mix(double a, double b, double t) {
        return a + (b - a) * t;
    }
}
