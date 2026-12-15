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
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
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

    private static final ConcurrentHashMap<ServerLevel, ConcurrentHashMap<Long, List<BoundingBox>>> RETAINED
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
            if (selection != null) {
                LOGGER.info("Designed site selection {}s", seconds(loading - started));
            }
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
                throw new java.io.UncheckedIOException(exception);
            }
        }
        int dx = layout.x() - terrain.originX();
        int dz = layout.z() - terrain.originZ();
        LOGGER.info("Selected site ({}, {}) at radius {} of {}, {} blocks from vanilla spawn target ({}, {})",
                layout.x(), layout.z(), layout.radius(), radius,
                String.format(java.util.Locale.ROOT, "%.1f", Math.hypot(dx, dz)), terrain.originX(), terrain.originZ());
        return install(level, layout, started);
    }

    private static CityLayout readDesign(Path file, long seed, int radius) {
        try (var input = new DataInputStream(new GZIPInputStream(Files.newInputStream(file)))) {
            if (input.readLong() != seed) {
                throw new IOException("Preview seed differs from the world seed");
            }
            var layout = CityLayout.read(input);
            if (!layout.designed() || layout.radius() != radius) {
                throw new IOException("Preview layout or radius differs from benchmark settings");
            }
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
        LOGGER.info("City ready at {} in {}s including site survey and plan", spawn,
                seconds(System.nanoTime() - started));
        return spawn;
    }

    private static String seconds(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.3f", nanos / 1e9);
    }

    public static void placeBonusChest(ServerLevel level, BlockPos spawn) {
        level.registryAccess().lookup(Registries.CONFIGURED_FEATURE)
                .flatMap(registry -> registry.get(MiscOverworldFeatures.BONUS_CHEST))
                .ifPresent(feature -> feature.value().place(level, level.getChunkSource().getGenerator(),
                        level.getRandom(), spawn));
    }

    private static BlockPos spawn(CityLayout layout) {
        BlockPos best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (int dz = -layout.radius(); dz <= layout.radius(); dz++) {
            for (int dx = -layout.radius(); dx <= layout.radius(); dx++) {
                int distance = dx * dx + dz * dz;
                int x = layout.x() + dx;
                int z = layout.z() + dz;
                if (distance < bestDistance && layout.inside(x, z) && layout.water(x, z) == CityLayout.DRY
                        && layout.paving(x, z) != 0) {
                    best = new BlockPos(x, layout.ground(x, z) + 1, z);
                    bestDistance = distance;
                }
            }
        }
        if (best == null) {
            throw new IllegalStateException("City does not have a dry street for spawn");
        }
        return best;
    }

    public static void restore(MinecraftServer server) {
        ServerLevel level = server.overworld();
        Path file = layoutFile(server);
        if (LAYOUTS.containsKey(level) || !Files.isRegularFile(file)) {
            return;
        }
        LAYOUTS.put(level, read(file));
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
            RETAINED.remove(server.overworld());
        }
    }

    public static CityLayout layout(ServerLevel level) {
        return LAYOUTS.get(level);
    }

    public static boolean excludes(ServerLevel level, CityLayout layout, StructureStart start) {
        var box = start.getBoundingBox();
        var chunk = start.getChunkPos();
        if (layout.clipsUnderground() && underground(level, start.getStructure())) {
            return layout.inside(chunk.getMiddleBlockX(), chunk.getMiddleBlockZ());
        }
        if (layout.variableBlend()) {
            return layout.touches(chunk.getMiddleBlockX(), chunk.getMiddleBlockZ())
                    || start.getPieces().stream().map(piece -> piece.getBoundingBox())
                            .anyMatch(piece -> layout.intersects(piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ()));
        }
        return layout.inside(chunk.getMiddleBlockX(), chunk.getMiddleBlockZ())
                || layout.inside(Math.clamp(layout.x(), box.minX(), box.maxX()),
                        Math.clamp(layout.z(), box.minZ(), box.maxZ()));
    }

    public static boolean underground(ServerLevel level, Structure structure) {
        var id = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(structure);
        if (id == null || !id.getNamespace().equals("minecraft")) {
            return false;
        }
        return switch (id.getPath()) {
            case "ancient_city", "mineshaft", "mineshaft_mesa", "trial_chambers", "buried_treasure" -> true;
            default -> false;
        };
    }

    public static void retainUnderground(ServerLevel level, CityLayout layout, StructureStart start) {
        if (!layout.clipsUnderground() || !underground(level, start.getStructure())) {
            return;
        }
        for (var piece : start.getPieces()) {
            BoundingBox box = piece.getBoundingBox();
            if (!layout.intersects(box.minX() - 1, box.minZ() - 1, box.maxX() + 1, box.maxZ() + 1)) {
                continue;
            }
            var chunks = RETAINED.computeIfAbsent(level, ignored -> new ConcurrentHashMap<>());
            // Includes the floor and supports immediately around a vanilla piece.
            for (int cz = (box.minZ() - 1) >> 4; cz <= (box.maxZ() + 1) >> 4; cz++) {
                for (int cx = (box.minX() - 1) >> 4; cx <= (box.maxX() + 1) >> 4; cx++) {
                    long packed = ChunkPos.pack(cx, cz);
                    chunks.compute(packed, (key, boxes) -> {
                        var replacement = new java.util.ArrayList<BoundingBox>(boxes == null ? List.of() : boxes);
                        replacement.add(box);
                        return List.copyOf(replacement);
                    });
                }
            }
        }
    }

    private static List<BoundingBox> retained(ServerLevel level, ChunkPos chunk) {
        var chunks = RETAINED.get(level);
        return chunks == null ? List.of() : chunks.getOrDefault(ChunkPos.pack(chunk.x(), chunk.z()), List.of());
    }

    static boolean preserves(BoundingBox box, int x, int y, int z) {
        return x >= box.minX() - 1 && x <= box.maxX() + 1 && z >= box.minZ() - 1 && z <= box.maxZ() + 1
                && y >= box.minY() - 2 && y <= box.maxY() + 1;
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
        if (layout == null || !layout.variableBlend() || !layout.touches(to.getX(), to.getZ())
                || layout.touches(from.getX(), from.getZ())) {
            return false;
        }
        int water = layout.water(to.getX(), to.getZ());
        // Exterior waterfalls must not wet the shaped rim. Engineered outlets can still flow out.
        return water == CityLayout.DRY || to.getY() > water;
    }

    public static boolean sharesCitySections(WorldGenRegion region, BlockPos pos) {
        CityLayout layout = layout(region.getLevel());
        return layout != null && layout.intersectsChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static boolean owns(WorldGenRegion region, BlockPos pos) {
        CityLayout layout = layout(region.getLevel());
        int x = pos.getX();
        int z = pos.getZ();
        if (layout == null || !layout.touches(x, z)) {
            return false;
        }
        if (layout.clipsUnderground() && !layout.inside(x, z) && pos.getY() < CityGround.blendFoundation(layout, x, z)) {
            return retained(region.getLevel(), ChunkPos.containing(pos)).stream()
                    .noneMatch(box -> preserves(box, x, pos.getY(), z));
        }
        return true;
    }

    public static boolean hasBuiltGround(ChunkAccess chunk) {
        return ((GroundState) chunk).moderncities$groundBuilt()
                || chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT);
    }

    public static void beforeLight(ServerLevel level, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk) {
        CityLayout layout = layout(level);
        if (layout != null && !chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT)
                && CityGround.intersects(layout, chunk.getPos())) {
            synchronized (chunk) {
                var timing = new ShapeEvent();
                timing.begin();
                if (layout.clipsUnderground()) {
                    restoreRetained(level, layout, cache, chunk);
                }
                CityGround.apply(layout, chunk, retained(level, chunk.getPos()));
                if (layout.dressed()) {
                    CityPlanting.apply(level, layout, chunk);
                    CityPlanting.blendSurfaceBiomes(level, layout, chunk);
                }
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

    private static void restoreRetained(ServerLevel level, CityLayout layout,
            StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk) {
        // Starts may already be on disk when a previously ungenerated part of a ring is loaded.
        var boxes = new java.util.ArrayList<>(retained(level, chunk.getPos()));
        ChunkPos pos = chunk.getPos();
        long self = ChunkPos.pack(pos.x(), pos.z());
        chunk.getAllReferences().forEach((structure, references) -> {
            if (!underground(level, structure)) {
                return;
            }
            for (long reference : references) {
                int cx = ChunkPos.getX(reference);
                int cz = ChunkPos.getZ(reference);
                if (!cache.contains(cx, cz)) {
                    continue;
                }
                var source = reference == self ? chunk : cache.get(cx, cz).getChunkIfPresentUnchecked(ChunkStatus.STRUCTURE_STARTS);
                if (source == null) {
                    continue;
                }
                var start = source.getStartForStructure(structure);
                if (start != null && start.isValid() && !excludes(level, layout, start)) {
                    for (var piece : start.getPieces()) {
                        var box = piece.getBoundingBox();
                        if (box.maxX() + 1 >= pos.getMinBlockX() && box.minX() - 1 <= pos.getMaxBlockX()
                                && box.maxZ() + 1 >= pos.getMinBlockZ() && box.minZ() - 1 <= pos.getMaxBlockZ()
                                && !boxes.contains(box)) {
                            boxes.add(box);
                        }
                    }
                }
            }
        });
        if (!boxes.isEmpty()) {
            RETAINED.computeIfAbsent(level, ignored -> new ConcurrentHashMap<>()).merge(self, List.copyOf(boxes),
                    (previous, restored) -> java.util.stream.Stream.concat(previous.stream(), restored.stream())
                            .distinct().toList());
        }
    }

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
