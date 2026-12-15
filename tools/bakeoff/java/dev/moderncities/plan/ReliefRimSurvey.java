package dev.moderncities.plan;

import com.google.gson.JsonParser;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import dev.moderncities.plan.Terrain.Source;

/** Vanilla noise columns for the preview rim only, with no world or saved chunks. */
public final class ReliefRimSurvey {
    static final int PADDING = 2;

    private ReliefRimSurvey() {}

    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        var site = JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject();
        var origin = site.getAsJsonArray("world_origin_xz");
        long seed = site.get("seed").getAsLong();
        int x = origin.get(0).getAsInt(), z = origin.get(1).getAsInt();
        int radius = site.get("radius").getAsInt();
        var terrain = BakeoffBaseline.vanilla(seed).terrain();
        int outer = radius + SiteSelector.MAX_BLEND + PADDING;
        var exact = terrain.exactAnnulus(x, z, radius - PADDING, outer + 1);
        int columns = write(Path.of(args[1]), seed, x, z, radius, exact);
        System.out.printf(java.util.Locale.ROOT, "Seed %d, %d exact vanilla columns, %.3f s including bootstrap%n",
                seed, columns, (System.nanoTime() - start) / 1e9);
    }

    static int write(Path path, long seed, int x, int z, int radius, Source exact) throws Exception {
        int inner = radius - PADDING, outer = radius + SiteSelector.MAX_BLEND + PADDING;
        int innerSquared = inner * inner, outerSquared = outer * outer;
        int columns = 0;
        try (var out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(path))))) {
            out.writeLong(seed);
            out.writeInt(x);
            out.writeInt(z);
            out.writeInt(radius);
            out.writeInt(outer);
            for (int row = -outer; row <= outer; row++) {
                int last = (int) Math.sqrt(outerSquared - row * row);
                int gap = row * row < innerSquared ? (int) Math.ceil(Math.sqrt(innerSquared - row * row)) : 0;
                for (int col = -last; col <= last; col++) {
                    if (Math.abs(col) < gap) continue;
                    var cell = exact.sample(x + col, z + row);
                    out.writeShort(col);
                    out.writeShort(row);
                    out.writeShort(cell.height() * 2 + (cell.water() ? 1 : 0));
                    columns++;
                }
            }
        }
        return columns;
    }
}
