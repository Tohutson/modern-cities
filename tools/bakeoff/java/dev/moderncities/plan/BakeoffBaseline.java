package dev.moderncities.plan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

import com.google.gson.Gson;
import dev.moderncities.plan.CityPlan.Street;
import dev.moderncities.plan.CityPlan.Water;
import dev.moderncities.plan.SiteSelector.Site;
import dev.moderncities.preview.VanillaTerrain;
import net.minecraft.SharedConstants;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

/** Exports a terrain and water survey, with the legacy street baseline on the original site. */
public final class BakeoffBaseline {
    private static final long SEED = 12345;
    private static final int X = -1369;
    private static final int Z = -668;
    private static final int RADIUS = 2000;
    private static final double WIDTH = 80;

    private record WetRun(int x, int z, int count, String kind) {}
    private record Export(long seed, Site site, int sampleStep, List<WetRun> vanillaWater,
            Water water, List<Street> streets, double planningSeconds) {}

    private BakeoffBaseline() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || (args.length != 1 && args.length != 2 && args.length != 5)) {
            throw new IllegalArgumentException("Supply output, optionally seed, or seed and fixed radius, x, z");
        }
        boolean production = args.length >= 2;
        long seed = production ? Long.parseLong(args[1]) : SEED;
        VanillaInputs vanilla = vanilla(seed);
        var generator = vanilla.generator();
        var noise = vanilla.noise();
        Terrain terrain = vanilla.terrain().atSpawnTarget();

        Site site;
        List<WetRun> wet;
        if (production) {
            if (args.length == 2) {
                long selectionStarted = System.nanoTime();
                site = SiteSelector.find(terrain, RADIUS, SiteSelector.DEFAULT_MIN_LAND).orElseThrow(
                        () -> new IllegalStateException("No production site for seed " + seed));
                System.out.printf(java.util.Locale.ROOT, "Site selector: %.3f s at (%d, %d)%n",
                        (System.nanoTime() - selectionStarted) / 1e9, site.x(), site.z());
            } else {
                int radius = Integer.parseInt(args[2]);
                int blend = SiteSelector.baseBlend(radius);
                byte[] rings = new byte[SiteSelector.EDGE_SAMPLES];
                Arrays.fill(rings, (byte) blend);
                site = new Site(Integer.parseInt(args[3]), Integer.parseInt(args[4]), radius, blend, 0, 0, rings);
            }
            long surveyStarted = System.nanoTime();
            wet = wetRuns(terrain, generator, noise, site.x(), site.z(), site.radius());
            System.out.printf(java.util.Locale.ROOT, "Water survey: %.3f s%n", (System.nanoTime() - surveyStarted) / 1e9);
        } else {
            warmBaselineSurvey(terrain);
            wet = wetRuns(terrain, generator, noise, X, Z, RADIUS);
            site = fixedSite(wet);
        }
        var random = new SplittableRandom(seed);
        var relief = Relief.fromVanilla(site, terrain);
        Water water = production
                ? new WaterPlanner(terrain, site, relief, random.split()).plan()
                : new WaterPlanner(terrain, site, relief, random.split(), WIDTH).plan();
        long started = System.nanoTime();
        List<Street> streets = production ? List.of() : new StreetPlanner(terrain, site, water, random.split()).plan();
        double seconds = production ? 0 : (System.nanoTime() - started) / 1e9;

        Path output = Path.of(args[0]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        try (var writer = Files.newBufferedWriter(output, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            new Gson().toJson(new Export(seed, site, Terrain.SAMPLE_STEP, wet, water, streets, seconds), writer);
        }
    }

    record VanillaInputs(NoiseBasedChunkGenerator generator, RandomState noise, VanillaTerrain terrain) {}

    static VanillaInputs vanilla(long seed) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var builtIn = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        RegistryAccess registries;
        try (var packs = new MultiPackResourceManager(PackType.SERVER_DATA,
                List.of(ServerPacksSource.createVanillaPackSource()))) {
            var tags = TagLoader.loadTagsForExistingRegistries(packs, builtIn);
            tags.forEach(Registry.PendingTags::apply);
            registries = RegistryDataLoader.load(packs, builtIn.listRegistries().toList(),
                    RegistryDataLoader.WORLDGEN_REGISTRIES, Runnable::run).join();
        }
        var generator = (NoiseBasedChunkGenerator) WorldPresets.getNormalOverworld(registries).generator();
        var noise = RandomState.create(registries, NoiseGeneratorSettings.OVERWORLD, seed);
        var dimension = WorldPresets.getNormalOverworld(registries).type().value();
        var heights = LevelHeightAccessor.create(dimension.minY(), dimension.height());
        return new VanillaInputs(generator, noise, new VanillaTerrain(generator, noise, heights,
                registries.lookupOrThrow(Registries.BIOME)));

    }

    private static void warmBaselineSurvey(Terrain terrain) {
        int step = Terrain.SAMPLE_STEP;
        int extent = RADIUS + SiteSelector.baseBlend(RADIUS) + 160;
        IntStream.rangeClosed(-extent / step, extent / step).parallel().forEach(row -> {
            for (int column = -extent / step; column <= extent / step; column++) {
                terrain.at(X + column * step, Z + row * step);
            }
        });
    }

    private static Site fixedSite(List<WetRun> wet) {
        int blend = SiteSelector.baseBlend(RADIUS);
        byte[] rings = new byte[SiteSelector.EDGE_SAMPLES];
        Arrays.fill(rings, (byte) blend);
        int extent = RADIUS / Terrain.SAMPLE_STEP;
        long cells = IntStream.rangeClosed(-extent, extent).mapToLong(row ->
                2L * (int) Math.sqrt(extent * extent - row * row) + 1).sum();
        long wetCells = wet.stream().mapToLong(WetRun::count).sum();
        return new Site(X, Z, RADIUS, blend, 1 - (double) wetCells / cells, 0, rings);
    }

    private static List<WetRun> wetRuns(Terrain terrain, NoiseBasedChunkGenerator generator, RandomState noise,
            int centreX, int centreZ, int radius) {
        int step = Terrain.SAMPLE_STEP;
        int extent = radius / step;
        var runs = new ArrayList<WetRun>();
        for (int row = -extent; row <= extent; row++) {
            int z = terrain.snapZ(centreZ + row * step);
            int reach = (int) Math.sqrt(extent * extent - row * row);
            int first = -reach;
            String kind = null;
            for (int column = -reach; column <= reach + 1; column++) {
                int x = terrain.snapX(centreX + column * step);
                String next = column > reach ? null : shoreKind(terrain.at(x, z), x, z, generator, noise);
                if (!Objects.equals(kind, next)) {
                    if (kind != null) {
                        runs.add(new WetRun(terrain.snapX(centreX + first * step) - centreX, z - centreZ,
                                column - first, kind));
                    }
                    first = column;
                    kind = next;
                }
            }
        }
        return runs;
    }

    private static String shoreKind(Terrain.Column cell, int x, int z,
            NoiseBasedChunkGenerator generator, RandomState noise) {
        if (!cell.water()) {
            return null;
        }
        if (cell.ocean()) {
            return "coast";
        }
        var biome = generator.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(x),
                QuartPos.fromBlock(cell.height()), QuartPos.fromBlock(z), noise.sampler());
        return biome.is(BiomeTags.IS_RIVER) ? "riverbank" : "lake";
    }
}
