package dev.moderncities.plan;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Read-only vanilla terrain sampled on a common lattice relative to the world spawn. */
public final class Terrain {
    public static final int SAMPLE_STEP = 8;

    @FunctionalInterface
    public interface Source {
        Column sample(int x, int z);
    }

    public record Column(int height, boolean water, boolean ocean) {}

    private final int originX;
    private final int originZ;
    private final Source source;
    private final Map<Long, Column> columns = new ConcurrentHashMap<>();

    public Terrain(int originX, int originZ, Source source) {
        this.originX = originX;
        this.originZ = originZ;
        this.source = source;
    }

    public int originX() {
        return originX;
    }

    public int originZ() {
        return originZ;
    }

    public int snapX(double x) {
        return originX + (int) Math.round((x - originX) / SAMPLE_STEP) * SAMPLE_STEP;
    }

    public int snapZ(double z) {
        return originZ + (int) Math.round((z - originZ) / SAMPLE_STEP) * SAMPLE_STEP;
    }

    public Column at(double x, double z) {
        int sampleX = snapX(x);
        int sampleZ = snapZ(z);
        long key = ((long) sampleX << 32) | Integer.toUnsignedLong(sampleZ);
        return columns.computeIfAbsent(key, ignored -> source.sample(sampleX, sampleZ));
    }
}
