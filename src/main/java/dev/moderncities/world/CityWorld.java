package dev.moderncities.world;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import dev.moderncities.plan.CityLayout;
import dev.moderncities.bakeoff.DesignedCity;
import dev.moderncities.plan.DesignedSiteSelection;
import dev.moderncities.plan.SiteSelector;
import dev.moderncities.preview.VanillaTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.StaticCache2D;
import net.minecraft.data.worldgen.features.MiscOverworldFeatures;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CityWorld {
    private static final Logger LOGGER = LoggerFactory.getLogger("Modern Cities");
    private static final int DEFAULT_RADIUS = 192;
    private static final String LAYOUT_FILE = "modern-cities-layout.dat";
    private static final ConcurrentHashMap<ServerLevel, CityLayout> LAYOUTS = new ConcurrentHashMap<>();

    private static final ConcurrentHashMap<ServerLevel, ConcurrentSkipListMap<String, List<BoundingBox>>> REMOVED
            = new ConcurrentHashMap<>();

    private CityWorld() {}

    public static BlockPos planSpawn(ServerLevel level, boolean debug) {
        if (debug || System.getProperty("moderncities.preview.radii") != null
                || System.getProperty("moderncities.verify.vanillaLayout") != null
                || !(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise)
                || !noise.generatorSettings().is(NoiseGeneratorSettings.OVERWORLD)) {
            return null;
        }
        long started = System.nanoTime();
        boolean benchmark = Boolean.getBoolean("moderncities.verify.world");
        int radius = Math.min(benchmark ? SiteSelector.MAX_RADIUS : CityLayout.PRODUCTION_RADIUS_CAP,
                Integer.getInteger("moderncities.radius", DEFAULT_RADIUS));
        String design = System.getProperty("moderncities.verify.designedLayout");
        if (design != null && Boolean.getBoolean("moderncities.verify.world")) {
            var selection = Boolean.getBoolean("moderncities.verify.compareSelection")
                    ? DesignedSiteSelection.select(new VanillaTerrain(level), radius).orElseThrow() : null;
            long loading = System.nanoTime();
            if (selection != null) LOGGER.info("Designed site selection {}s", seconds(loading - started));
            var layout = readDesign(Path.of(design), level.getSeed(), radius);
            if (selection != null && (selection.x() != layout.x() || selection.z() != layout.z()
                    || selection.radius() != layout.radius())) {
                throw new IllegalStateException("World selector disagrees with the supplied preview layout");
            }
            LOGGER.info("Loaded preview raster at radius {} in {}s", radius, seconds(System.nanoTime() - loading));
            return install(level, layout, started);
        }
        var sampler = new VanillaTerrain(level);
        var terrain = sampler.atSpawnTarget();
        var result = DesignedCity.prepare(level.getSeed(), sampler, radius, SiteSelector.DEFAULT_MIN_LAND);
        LOGGER.info("City stages: {}", result.timings().summary());
        if (result.layout() == null) {
            LOGGER.warn("No city site qualifies within {} blocks of spawn for seed {}, radius {}",
                    SiteSelector.FAR_SEARCH_DISTANCE, level.getSeed(), radius);
            return null;
        }
        var layout = result.layout();
        LOGGER.info("Planned {} streets, {} bridged spans, {} blend conflicts, {} water conflicts",
                result.streets(), result.bridges(), result.blendConflicts(), result.waterConflicts());
        if (benchmark) {
            try {
                result.writeInputs(Path.of("seeded-inputs.json"));
                result.writeGraph(Path.of("seeded-graph.json"));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }
        LOGGER.info("Selected site ({}, {}) at radius {} of {}, {} blocks from vanilla spawn target ({}, {})",
                layout.x(), layout.z(), layout.radius(), radius,
                String.format(java.util.Locale.ROOT, "%.1f", Math.hypot(layout.x() - terrain.originX(), layout.z() - terrain.originZ())),
                terrain.originX(), terrain.originZ());
        return install(level, layout, started);
    }

    private static CityLayout readDesign(Path file, long seed, int radius) {
        try (var input = new DataInputStream(new GZIPInputStream(Files.newInputStream(file)))) {
            if (input.readLong() != seed) throw new IOException("Preview seed differs from the world seed");
            var layout = CityLayout.read(input);
            if (!layout.designed() || layout.radius() != radius) throw new IOException("Preview layout or radius differs from benchmark settings");
            return layout;
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot load designed preview layout", exception);
        }
    }

    private static BlockPos install(ServerLevel level, CityLayout layout, long started) {
        long saving = System.nanoTime();
        save(level.getServer(), layout);
        LOGGER.info("City centre ({}, {}); layout saved in {}s", layout.x(), layout.z(), seconds(System.nanoTime() - saving));
        LAYOUTS.put(level, layout);
        BlockPos spawn = spawn(layout);
        LOGGER.info("City ready at {} in {}s including site survey and plan", spawn, seconds(System.nanoTime() - started));
        return spawn;
    }

    private static String seconds(long nanos) { return String.format(java.util.Locale.ROOT, "%.3f", nanos / 1e9); }

    public static void placeBonusChest(ServerLevel level, BlockPos spawn) {
        level.registryAccess().lookup(Registries.CONFIGURED_FEATURE)
                .flatMap(r -> r.get(MiscOverworldFeatures.BONUS_CHEST))
                .ifPresent(f -> f.value().place(level, level.getChunkSource().getGenerator(), level.getRandom(), spawn));
    }

    private static BlockPos spawn(CityLayout layout) {
        BlockPos best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (int dz = -layout.radius(); dz <= layout.radius(); dz++) {
            for (int dx = -layout.radius(); dx <= layout.radius(); dx++) {
                int distance = dx * dx + dz * dz, x = layout.x() + dx, z = layout.z() + dz;
                if (distance < bestDistance && layout.inside(x, z) && layout.water(x, z) == CityLayout.DRY && layout.paving(x, z) != 0) {
                    best = new BlockPos(x, layout.ground(x, z) + 1, z);
                    bestDistance = distance;
                }
            }
        }
        if (best == null) throw new IllegalStateException("City does not have a dry street for spawn");
        return best;
    }

    public static void restore(MinecraftServer server) {
        ServerLevel level = server.overworld();
        Path file = layoutFile(server);
        if (!LAYOUTS.containsKey(level) && Files.isRegularFile(file)) LAYOUTS.put(level, read(file));
    }

    static CityLayout read(Path file) {
        try (var input = new DataInputStream(new GZIPInputStream(Files.newInputStream(file)))) {
            return CityLayout.read(input);
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot restore Modern Cities layout", exception);
        }
    }

    public static void close(MinecraftServer server) {
        if (server.overworld() != null) {
            LAYOUTS.remove(server.overworld());
            REMOVED.remove(server.overworld());
        }
    }

    public static CityLayout layout(ServerLevel level) { return LAYOUTS.get(level); }

    public static boolean excludes(ServerLevel level, CityLayout layout, StructureStart start) {
        var chunk = start.getChunkPos();
        return layout.touches(chunk.getMiddleBlockX(), chunk.getMiddleBlockZ())
                || start.getPieces().stream().map(piece -> piece.getBoundingBox())
                        .anyMatch(piece -> layout.intersects(piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ()));
    }

    public static void recordRemoved(ServerLevel level, StructureStart start) {
        String id = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(start.getStructure())
                + " " + start.getChunkPos().x() + " " + start.getChunkPos().z();
        REMOVED.computeIfAbsent(level, ignored -> new ConcurrentSkipListMap<>())
                .putIfAbsent(id, start.getPieces().stream().map(piece -> piece.getBoundingBox()).toList());
    }

    static void appendRemoved(ServerLevel level, StringBuilder report) {
        var removed = REMOVED.get(level);
        report.append("Whole structures removed ").append(removed == null ? 0 : removed.size()).append('\n');
        if (removed != null) {
            removed.forEach((id, boxes) -> {
                report.append("Removed ").append(id).append('\n');
                for (var box : boxes) {
                    report.append("Piece ").append(box.minX()).append(' ').append(box.minY()).append(' ')
                            .append(box.minZ()).append(' ').append(box.maxX()).append(' ').append(box.maxY())
                            .append(' ').append(box.maxZ()).append('\n');
                }
            });
        }
    }

    public interface GroundState {
        boolean moderncities$groundBuilt();
        void moderncities$markGroundBuilt();
    }

    public static boolean blocksExteriorWater(ServerLevel level, BlockPos from, BlockPos to) {
        CityLayout layout = layout(level);
        if (layout == null || !layout.touches(to.getX(), to.getZ())
                || layout.touches(from.getX(), from.getZ())) return false;
        int water = layout.water(to.getX(), to.getZ());
        return water == CityLayout.DRY || to.getY() > water;
    }

    public static boolean sharesCitySections(WorldGenRegion region, BlockPos pos) {
        CityLayout layout = layout(region.getLevel());
        return layout != null && layout.intersectsChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static boolean owns(WorldGenRegion region, BlockPos pos) {
        CityLayout layout = layout(region.getLevel());
        return layout != null && layout.touches(pos.getX(), pos.getZ());
    }

    public static boolean hasBuiltGround(ChunkAccess chunk) {
        return ((GroundState) chunk).moderncities$groundBuilt() || chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT);
    }

    public static void beforeLight(ServerLevel level, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk) {
        CityLayout layout = layout(level);
        if (layout != null && !chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT)
                && CityGround.intersects(layout, chunk.getPos())) {
            synchronized (chunk) {
                var timing = new ShapeEvent();
                timing.begin();
                CityGround.apply(layout, chunk);
                CityPlanting.apply(level, layout, chunk);
                CityPlanting.blendSurfaceBiomes(level, layout, chunk);
                ((GroundState) chunk).moderncities$markGroundBuilt();
                timing.end();
                timing.commit();
            }
        }
    }

    @jdk.jfr.Name("moderncities.Shape")
    @jdk.jfr.Label("City terrain shaping")
    @jdk.jfr.Enabled(false)
    @jdk.jfr.StackTrace(false)
    private static final class ShapeEvent extends jdk.jfr.Event {}

    private static Path layoutFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(LAYOUT_FILE);
    }

    private static void save(MinecraftServer server, CityLayout layout) {
        Path file = layoutFile(server);
        try {
            Path staging = Files.createTempFile(file.getParent(), "modern-cities-", ".tmp");
            try {
                try (var output = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(staging)))) {
                    layout.write(output);
                }
                Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(staging);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot save Modern Cities layout", exception);
        }
    }
}
