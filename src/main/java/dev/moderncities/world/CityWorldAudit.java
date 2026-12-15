package dev.moderncities.world;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;

import dev.moderncities.mixin.ServerChunkCacheInvoker;
import dev.moderncities.plan.CityLayout;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.material.Fluids;

/** Opt-in headless check of the actual generated chunks, after actively ticking the water. */
public final class CityWorldAudit {
    private static final int SETTLE_TICKS = Math.max(120, Integer.getInteger("moderncities.verify.settleTicks", 120));
    private static final int[][] FORWARD = {{1, 0}, {0, 1}};
    private final String vanillaLayout = System.getProperty("moderncities.verify.vanillaLayout");
    private final List<ChunkPos> forced = new ArrayList<>();
    private final Map<String, Check> checks = new LinkedHashMap<>();
    private final int chunkBatch = Math.max(1, Integer.getInteger("moderncities.verify.chunkBatch", 1));
    private final String order = System.getProperty("moderncities.verify.order",
            Boolean.getBoolean("moderncities.verify.reverse") ? "reverse" : "forward");
    private final boolean sampleRim = Boolean.getBoolean("moderncities.verify.sampleRim");
    private final String window = System.getProperty("moderncities.verify.window");
    private List<ChunkPos> inspectionOrder;
    private CityLayout layout;
    private int requested;
    private long generationNanos;
    private long started;
    private int startedTick;
    private int randomTickSpeed;
    private boolean mobGriefing;
    private boolean complete;

    private record Check(int failures, String example) {}
    private record Views(BlockPos spawn, BlockPos slope, BlockPos bridge, BlockPos waterfront, BlockPos blend) {}

    public static void register() {
        if (Boolean.getBoolean("moderncities.verify.world")) {
            var audit = new CityWorldAudit();
            ServerLifecycleEvents.SERVER_STARTED.register(audit::generate);
            ServerTickEvents.END_SERVER_TICK.register(audit::tick);
        }
    }

    private void generate(MinecraftServer server) {
        started = System.nanoTime();
        ServerLevel level = server.overworld();
        layout = vanillaLayout == null ? CityWorld.layout(level) : CityWorld.read(Path.of(vanillaLayout));
        if (layout == null) {
            throw new IllegalStateException("No planned city for the audit");
        }
        var rules = level.getGameRules();
        randomTickSpeed = rules.get(GameRules.RANDOM_TICK_SPEED);
        mobGriefing = rules.get(GameRules.MOB_GRIEFING);
        // Isolate generation and scheduled fluid ticks from grass spreading and sheep eating it.
        rules.set(GameRules.RANDOM_TICK_SPEED, 0, server);
        rules.set(GameRules.MOB_GRIEFING, false, server);
        int reach = layout.extent() + 16;
        var chunks = new ArrayList<ChunkPos>();
        for (int z = Math.floorDiv(layout.z() - reach, 16); z <= Math.floorDiv(layout.z() + reach, 16); z++) {
            for (int x = Math.floorDiv(layout.x() - reach, 16); x <= Math.floorDiv(layout.x() + reach, 16); x++) {
                chunks.add(new ChunkPos(x, z));
            }
        }
        if (window != null) {
            String[] bounds = window.split(",");
            if (bounds.length != 3) {
                throw new IllegalArgumentException("Audit window needs world X,Z and a block radius");
            }
            int x = Integer.parseInt(bounds[0]);
            int z = Integer.parseInt(bounds[1]);
            int radius = Integer.parseInt(bounds[2]);
            if (radius < 16 || radius > layout.extent() || sampleRim) {
                throw new IllegalArgumentException("Invalid audit window");
            }
            chunks.removeIf(chunk -> chunk.getMaxBlockX() < x - radius || chunk.getMinBlockX() > x + radius
                    || chunk.getMaxBlockZ() < z - radius || chunk.getMinBlockZ() > z + radius);
            if (chunks.isEmpty()) {
                throw new IllegalArgumentException("Audit window misses the city");
            }
        } else if (sampleRim) {
            chunks = rimSample(chunks);
        }
        inspectionOrder = List.copyOf(chunks);
        switch (order) {
            case "forward" -> {}
            case "reverse" -> Collections.reverse(chunks);
            case "shuffled" -> Collections.shuffle(chunks, new Random(16));
            default -> throw new IllegalArgumentException("Unknown audit chunk order: " + order);
        }
        requested = chunks.size();
        var loader = (ServerChunkCacheInvoker) level.getChunkSource();
        for (int offset = 0; offset < requested; offset += chunkBatch) {
            var batch = chunks.subList(offset, Math.min(requested, offset + chunkBatch));
            var futures = new ArrayList<CompletableFuture<ChunkResult<ChunkAccess>>>(batch.size());
            for (ChunkPos chunk : batch) {
                futures.add(loader.moderncities$requestChunk(chunk.x(), chunk.z(), ChunkStatus.FULL, true));
            }
            var loaded = CompletableFuture.allOf(futures.toArray(CompletableFuture<?>[]::new));
            server.managedBlock(loaded::isDone);
            for (int i = 0; i < batch.size(); i++) {
                ChunkPos chunk = batch.get(i);
                if (!futures.get(i).join().isSuccess()) {
                    throw new IllegalStateException("Chunk generation did not complete at " + chunk);
                }
                if (level.setChunkForced(chunk.x(), chunk.z(), true)) {
                    forced.add(chunk);
                }
            }
        }
        generationNanos = System.nanoTime() - started;
        startedTick = server.getTickCount();
    }

    private ArrayList<ChunkPos> rimSample(List<ChunkPos> bounds) {
        var sample = new TreeSet<ChunkPos>(Comparator.comparingInt(ChunkPos::z)
                .thenComparingInt(ChunkPos::x));
        for (ChunkPos chunk : bounds) {
            if (!layout.intersectsChunk(chunk.x(), chunk.z())) {
                continue;
            }
            if (Math.floorMod(chunk.x(), 16) == 0 && Math.floorMod(chunk.z(), 16) == 0) {
                sample.add(chunk);
            }
            if (layout.inside(chunk.getMinBlockX(), chunk.getMinBlockZ())
                    && layout.inside(chunk.getMinBlockX(), chunk.getMaxBlockZ())
                    && layout.inside(chunk.getMaxBlockX(), chunk.getMinBlockZ())
                    && layout.inside(chunk.getMaxBlockX(), chunk.getMaxBlockZ())) {
                continue;
            }
            // Include every horizontal transition into the shaped area, plus its adjacent vanilla chunk.
            for (int z = chunk.getMinBlockZ(); z <= chunk.getMaxBlockZ(); z++) {
                for (int x = chunk.getMinBlockX(); x <= chunk.getMaxBlockX(); x++) {
                    if (!layout.touches(x, z)) {
                        continue;
                    }
                    for (var direction : Direction.Plane.HORIZONTAL) {
                        int nx = x + direction.getStepX();
                        int nz = z + direction.getStepZ();
                        if (!layout.touches(nx, nz)) {
                            sample.add(chunk);
                            sample.add(new ChunkPos(nx >> 4, nz >> 4));
                        }
                    }
                }
            }
        }
        return new ArrayList<>(sample);
    }

    private void tick(MinecraftServer server) {
        int elapsed = server.getTickCount() - startedTick;
        if (layout == null || complete || elapsed < 20) {
            return;
        }
        ServerLevel level = server.overworld();
        if (elapsed == 20 && vanillaLayout == null) {
            int columns = scheduleWater(level);
            System.out.println("City audit scheduled water updates in " + columns + " columns");
        }
        if (elapsed >= 20 + SETTLE_TICKS) {
            complete = true;
            try {
                Files.writeString(Path.of("world-report.txt"), sampled() ? inspectSample(level) : inspect(level));
            } catch (IOException exception) {
                throw new java.io.UncheckedIOException(exception);
            } finally {
                level.getGameRules().set(GameRules.RANDOM_TICK_SPEED, randomTickSpeed, server);
                level.getGameRules().set(GameRules.MOB_GRIEFING, mobGriefing, server);
                for (ChunkPos chunk : forced) {
                    level.setChunkForced(chunk.x(), chunk.z(), false);
                }
                server.halt(false);
            }
        }
    }

    private int scheduleWater(ServerLevel level) {
        var position = new BlockPos.MutableBlockPos();
        int count = 0;
        if (!sampled()) {
            for (int z = layout.z() - layout.extent(); z <= layout.z() + layout.extent(); z++) {
                for (int x = layout.x() - layout.extent(); x <= layout.x() + layout.extent(); x++) {
                    count += scheduleWaterAt(level, position, x, z);
                }
            }
            return count;
        }
        for (ChunkPos chunk : inspectionOrder) {
            for (int z = chunk.getMinBlockZ(); z <= chunk.getMaxBlockZ(); z++) {
                for (int x = chunk.getMinBlockX(); x <= chunk.getMaxBlockX(); x++) {
                    count += scheduleWaterAt(level, position, x, z);
                }
            }
        }
        return count;
    }

    private boolean sampled() {
        return sampleRim || window != null;
    }

    private int scheduleWaterAt(ServerLevel level, BlockPos.MutableBlockPos position, int x, int z) {
        int water = layout.water(x, z);
        if (water == CityLayout.DRY || (!layout.inside(x, z) && !layout.builtWater(x, z))) {
            return 0;
        }
        position.set(x, water, z);
        if (!level.getFluidState(position).is(FluidTags.WATER)) {
            return 0;
        }
        check("water chunks ticking", level.shouldTickBlocksAt(ChunkPos.pack(position)), position);
        level.scheduleTick(position.immutable(), Fluids.WATER, 1);
        return 1;
    }

    private String inspectSample(ServerLevel level) throws IOException {
        var city = digest();
        var blend = digest();
        var position = new BlockPos.MutableBlockPos();
        var neighbour = new BlockPos.MutableBlockPos();
        var sampledChunks = new java.util.HashSet<>(inspectionOrder);
        var stateId = ByteBuffer.allocate(Integer.BYTES);
        int columns = 0;
        int wet = 0;
        int weir = 0;
        int paved = 0;
        for (ChunkPos pos : inspectionOrder) {
            LevelChunk chunk = level.getChunk(pos.x(), pos.z());
            for (int z = pos.getMinBlockZ(); z <= pos.getMaxBlockZ(); z++) {
                for (int x = pos.getMinBlockX(); x <= pos.getMaxBlockX(); x++) {
                    if (!layout.touches(x, z)) {
                        continue;
                    }
                    columns++;
                    if (layout.designed() && vanillaLayout == null) {
                        int water = layout.water(x, z);
                        if (water != CityLayout.DRY) wet++;
                        if (layout.weir(x, z)) weir++;
                        if (layout.paving(x, z) != 0) paved++;
                        checkDesignedColumn(level, chunk, position, neighbour, sampledChunks, x, z, water);
                    }
                    var hash = layout.inside(x, z) ? city : blend;
                    for (int y = level.getMinY(); y <= level.getMaxY(); y++) {
                        var state = chunk.getBlockState(position.set(x, y, z));
                        hash.update(stateId.putInt(0, Block.getId(state)).array());
                    }
                }
            }
        }
        if (window != null && layout.designed() && vanillaLayout == null) {
            captureWindow(level, position);
        }
        var report = new StringBuilder(String.format(java.util.Locale.ROOT,
                """
                Seed %d, radius %d, centre %d %d
                %s: %d shaped columns in %d requested chunks
                Layout SHA-256 %s
                Sample city blocks SHA-256 %s
                Sample blend blocks SHA-256 %s
                Checked %d water, %d weir and %d paved columns after %d scheduled fluid ticks
                Generated %s in %.3fs, audit from server ready %.3fs
                """, level.getSeed(), layout.radius(), layout.x(), layout.z(),
                window == null ? "Rim and interior sample" : "Window " + window, columns, requested,
                layout.sha256(), HexFormat.of().formatHex(city.digest()), HexFormat.of().formatHex(blend.digest()),
                wet, weir, paved, SETTLE_TICKS, order, generationNanos / 1e9, (System.nanoTime() - started) / 1e9));
        appendChecks(report);
        return report.toString();
    }

    private void checkDesignedColumn(ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos pos,
            BlockPos.MutableBlockPos neighbour, java.util.Set<ChunkPos> sampledChunks, int x, int z, int water) {
        boolean paved = layout.paving(x, z) != 0;
        boolean inside = layout.inside(x, z);
        int ground = inside ? layout.ground(x, z) : layout.blendedGround(x, z);
        if (water != CityLayout.DRY) {
            var fluid = chunk.getFluidState(pos.set(x, water, z));
            check("planned surface water is a source or pier", fluid.is(FluidTags.WATER) && fluid.isSource()
                    || paved && layout.pier(x, z) && chunk.getBlockState(pos).is(Blocks.STONE_BRICKS), pos);
        } else {
            check("no water in dry surface", !chunk.getFluidState(pos.set(x, ground, z)).is(FluidTags.WATER), pos);
            if (!inside) {
                int actual = checkBlend(level, x, z);
                for (int[] offset : FORWARD) {
                    int nx = x + offset[0], nz = z + offset[1];
                    if (layout.touches(nx, nz) && !layout.inside(nx, nz) && layout.water(nx, nz) == CityLayout.DRY
                            && sampledChunks.contains(new ChunkPos(nx >> 4, nz >> 4))) {
                        int next = checkBlend(level, nx, nz);
                        check("built dry blend rise within limit", Math.abs(next - actual) <= layout.permittedRise(x, z, nx, nz),
                                pos.set(x, actual, z));
                    }
                }
            }
        }
        int top = water == CityLayout.DRY || paved ? ground : water;
        for (int y = top + 1; y <= level.getMaxY(); y++) {
            check("no water above planned surface", !chunk.getFluidState(pos.set(x, y, z)).is(FluidTags.WATER), pos);
        }
        if (paved || layout.weir(x, z)) {
            pos.set(x, ground, z);
            double actual = chunk.getBlockState(pos).getCollisionShape(level, pos).max(Direction.Axis.Y);
            check("deck, street or crest surface height", actual == (layout.halfStep(x, z) ? 0.5 : 1), pos);
        }
        if (paved) {
            check("pavement depth and deck clearance", water == CityLayout.DRY
                    ? chunk.getBlockState(pos.set(x, ground - 1, z)).isCollisionShapeFullBlock(level, pos)
                    : layout.surface(x, z) / 2.0 - water - 1 >= 4, pos);
            for (int offset = 1; offset <= 2; offset++) {
                pos.set(x, ground + offset, z);
                check("street headroom", chunk.getBlockState(pos).getCollisionShape(level, pos).isEmpty(), pos);
            }
            double topOfStreet = streetTop(level, pos.set(x, ground, z));
            for (int[] offset : FORWARD) {
                int nx = x + offset[0];
                int nz = z + offset[1];
                if (layout.inside(nx, nz) && layout.paving(nx, nz) != 0
                        && sampledChunks.contains(new ChunkPos(nx >> 4, nz >> 4))) {
                    neighbour.set(nx, layout.ground(nx, nz), nz);
                    check("steps along paved network", Math.abs(topOfStreet - streetTop(level, neighbour)) <= 0.5,
                            neighbour);
                }
            }
        }
    }

    private void captureWindow(ServerLevel level, BlockPos.MutableBlockPos position) throws IOException {
        int minX = inspectionOrder.stream().mapToInt(ChunkPos::getMinBlockX).min().orElseThrow();
        int minZ = inspectionOrder.stream().mapToInt(ChunkPos::getMinBlockZ).min().orElseThrow();
        int width = inspectionOrder.stream().mapToInt(ChunkPos::getMaxBlockX).max().orElseThrow() - minX + 1;
        int height = inspectionOrder.stream().mapToInt(ChunkPos::getMaxBlockZ).max().orElseThrow() - minZ + 1;
        var planned = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var actual = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (var pos : inspectionOrder) {
            var chunk = level.getChunk(pos.x(), pos.z());
            for (int z = pos.getMinBlockZ(); z <= pos.getMaxBlockZ(); z++) {
                for (int x = pos.getMinBlockX(); x <= pos.getMaxBlockX(); x++) {
                    int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
                    var state = chunk.getBlockState(position.set(x, y, z));
                    int actualColour = state.getMapColor(level, position).col;
                    actual.setRGB(x - minX, z - minZ, shade(actualColour, y));
                    if (!layout.touches(x, z)) {
                        continue;
                    }
                    int water = layout.water(x, z);
                    int paving = layout.paving(x, z);
                    boolean inside = layout.inside(x, z);
                    int ground = inside ? layout.ground(x, z) : layout.blendedGround(x, z);
                    int colour;
                    if (paving != 0) colour = paving == CityLayout.SIDEWALK ? 0xa8a8a8 : 0x4b4b50;
                    else if (water != CityLayout.DRY) colour = 0x365c9e;
                    else if (layout.weir(x, z)) colour = 0x969696;
                    else colour = layout.district(x, z) == dev.moderncities.plan.CityPlan.District.PARK ? 0x477038 : 0x698942;
                    planned.setRGB(x - minX, z - minZ, shade(colour, paving == 0 && water != CityLayout.DRY ? water : ground));
                }
            }
        }
        ImageIO.write(planned, "png", Path.of("planned-top.png").toFile());
        ImageIO.write(actual, "png", Path.of("built-top.png").toFile());
    }

    private static int shade(int rgb, int height) {
        int delta = Math.clamp(height - 64, -18, 28);
        int r = Math.clamp((rgb >> 16 & 255) + delta, 0, 255);
        int g = Math.clamp((rgb >> 8 & 255) + delta, 0, 255);
        int b = Math.clamp((rgb & 255) + delta, 0, 255);
        return r << 16 | g << 8 | b;
    }

    private String inspect(ServerLevel level) throws IOException {
        var cityBlocks = digest();
        var blendSurface = digest();
        var blendBlocks = digest();
        var exterior = digest();
        var stateId = ByteBuffer.allocate(Integer.BYTES);
        var pos = new BlockPos.MutableBlockPos();
        var other = new BlockPos.MutableBlockPos();
        var spawn = level.getRespawnData().pos();
        BlockPos slope = null;
        BlockPos bridge = null;
        BlockPos waterfront = null;
        BlockPos blend = null;
        int columns = 0;
        int paved = 0;
        int wet = 0;
        int blendPairs = 0;
        int maxBlendRise = 0;
        int minStreet = Integer.MAX_VALUE;
        int maxStreet = Integer.MIN_VALUE;
        double maxBridgeClearance = 0;
        int maxAirBelowDeck = 0;
        int maxBankRise = 0;
        int marked = 0;
        int rails = 0;
        int planted = 0;
        int reach = layout.extent() + 8;
        for (int cz = Math.floorDiv(layout.z() - reach, 16); cz <= Math.floorDiv(layout.z() + reach, 16); cz++) {
            for (int cx = Math.floorDiv(layout.x() - reach, 16); cx <= Math.floorDiv(layout.x() + reach, 16); cx++) {
                LevelChunk chunk = level.getChunk(cx, cz);
                if (vanillaLayout == null) {
                    boolean clear = chunk.getAllStarts().values().stream()
                            .noneMatch(start -> start.isValid() && CityWorld.excludes(level, layout, start));
                    check("no vanilla structure starts in city", clear,
                            new BlockPos(cx * 16, 0, cz * 16));
                }
                for (int z = cz * 16; z < cz * 16 + 16; z++) {
                    for (int x = cx * 16; x < cx * 16 + 16; x++) {
                        if (layout.distance(x, z) > reach) {
                            continue;
                        }
                        boolean city = layout.inside(x, z);
                        boolean changed = layout.touches(x, z);
                        if (changed && vanillaLayout != null) {
                            continue;
                        }
                        int water = layout.water(x, z);
                        int paving = changed ? layout.paving(x, z) : 0;
                        int ground = city ? layout.ground(x, z) : 0;
                        if (changed && water != CityLayout.DRY && layout.builtWater(x, z) && !city) {
                            pos.set(x, water, z);
                            check("settled engineered outlet", level.getFluidState(pos).isSource()
                                    && level.getFluidState(pos).is(FluidTags.WATER), pos);
                        }
                        for (int y = level.getMinY(); y <= level.getMaxY(); y++) {
                            var state = chunk.getBlockState(pos.set(x, y, z));
                            stateId.putInt(0, Block.getId(state));
                            (city ? cityBlocks : changed ? blendBlocks : exterior).update(stateId.array());
                            if (city && y < (water == CityLayout.DRY ? ground : water - 4)) {
                                check("solid below city", state.isCollisionShapeFullBlock(level, pos), pos);
                            }
                            if (city && y > (water == CityLayout.DRY ? ground : water)
                                    && (paving == 0 || y > ground)) {
                                check("dry above waterline", !state.getFluidState().is(FluidTags.WATER), pos);
                            }
                        }
                        if (changed && water == CityLayout.DRY && paving == 0
                                && level.getBlockState(pos.set(x, (city ? ground : layout.blendedGround(x, z)) + 1, z))
                                        .is(BlockTags.LOGS)) {
                            planted++;
                            check("planting rooted on planned ground", level.getBlockState(pos.move(0, -1, 0))
                                    .isCollisionShapeFullBlock(level, pos), pos);
                        }
                        if (city) {
                            columns++;
                            if (layout.parapet(x, z)) {
                                rails++;
                                int deck = layout.railDeck(x, z);
                                pos.set(x, deck, z);
                                check("parapet fascia and cap", level.getBlockState(pos).is(Blocks.POLISHED_ANDESITE)
                                        && level.getBlockState(pos.above()).is(Blocks.STONE_BRICK_WALL), pos);
                                boolean attached = false;
                                for (var side : Direction.Plane.HORIZONTAL) {
                                    int nextX = x + side.getStepX();
                                    int nextZ = z + side.getStepZ();
                                    attached |= layout.parapet(nextX, nextZ) && layout.railDeck(nextX, nextZ) == deck
                                            || layout.paving(nextX, nextZ) != 0 && layout.ground(nextX, nextZ) == deck;
                                }
                                check("parapet has an attached fascia", attached, pos);
                            }
                            if (paving != 0) {
                                paved++;
                                int mark = layout.marking(x, z);
                                if (mark == CityLayout.WHITE_PAINT || mark == CityLayout.YELLOW_PAINT) {
                                    marked++;
                                    var finish = level.getBlockState(pos.set(x, ground, z));
                                    check("markings at planned walking height", mark == CityLayout.WHITE_PAINT
                                            ? finish.is(Blocks.SMOOTH_QUARTZ) || finish.is(Blocks.SMOOTH_QUARTZ_SLAB)
                                            : finish.is(Blocks.CUT_SANDSTONE) || finish.is(Blocks.CUT_SANDSTONE_SLAB), pos);
                                }
                                inspectStreet(level, pos.set(x, ground, z), other);
                                int surface = layout.surface(x, z);
                                minStreet = Math.min(minStreet, surface);
                                maxStreet = Math.max(maxStreet, surface);
                                if (water == CityLayout.DRY && pavementSlope(x, z)
                                        && (slope == null || closer(pos.set(x, ground, z), slope, spawn))) {
                                    slope = pos.set(x, ground, z).immutable();
                                }
                                if (water != CityLayout.DRY) {
                                    maxBridgeClearance = Math.max(maxBridgeClearance, surface / 2.0 - water - 1);
                                    if (!layout.pier(x, z)) {
                                        maxAirBelowDeck = Math.max(maxAirBelowDeck, ground - water - 1);
                                        for (int y = water + 1; y < ground; y++) {
                                            other.set(x, y, z);
                                            check("air in bridge span", level.getBlockState(other).isAir(), other);
                                        }
                                    }
                                    if (bridge == null || closer(pos, bridge, spawn)) {
                                        bridge = pos.immutable();
                                    }
                                }
                            }
                            if (water != CityLayout.DRY) {
                                wet++;
                                for (int y = water - 3; y <= water; y++) {
                                    pos.set(x, y, z);
                                    var state = chunk.getBlockState(pos);
                                    var fluid = state.getFluidState();
                                    check("settled water", fluid.is(FluidTags.WATER) && fluid.isSource()
                                            || state.is(Blocks.STONE_BRICKS), pos);
                                }
                            } else if (layout.waterfront(x, z) && paving == 0
                                    && (waterfront == null || closer(pos.set(x, ground, z), waterfront, spawn))) {
                                waterfront = pos.set(x, ground, z).immutable();
                            }
                            int bank = layout.bankLevel(x, z);
                            if (water == CityLayout.DRY && bank != CityLayout.DRY && paving == 0) {
                                maxBankRise = Math.max(maxBankRise, ground - bank);
                                check("natural bank meets water within three blocks", ground - bank <= 3,
                                        pos.set(x, ground, z));
                            }
                        }
                        if (changed && water == CityLayout.DRY) {
                            int top = city ? ground : checkBlend(level, x, z);
                            if (!city) {
                                blendSurface.update(stateId.putInt(0, top).array());
                            }
                            for (int[] offset : FORWARD) {
                                int nx = x + offset[0];
                                int nz = z + offset[1];
                                if (!layout.touches(nx, nz) || layout.water(nx, nz) != CityLayout.DRY
                                        || (city && layout.inside(nx, nz))) {
                                    continue;
                                }
                                int next = layout.inside(nx, nz) ? layout.ground(nx, nz) : checkBlend(level, nx, nz);
                                int rise = Math.abs(top - next);
                                maxBlendRise = Math.max(maxBlendRise, rise);
                                blendPairs++;
                                check("one-block blend rise except vanilla rim", rise <= layout.permittedRise(x, z, nx, nz),
                                        pos.set(x, top, z));
                            }
                            if (layout.rim(x, z)
                                    && (blend == null || x > blend.getX())) {
                                blend = pos.set(x, top, z).immutable();
                            }
                        }
                    }
                }
            }
        }
        if (vanillaLayout != null) {
            return "Vanilla seed " + level.getSeed() + "\nEight-block exterior SHA-256 "
                    + HexFormat.of().formatHex(exterior.digest()) + "\n";
        }
        inspectSupports(level);
        check("safe city spawn", layout.inside(spawn.getX(), spawn.getZ())
                && spawn.getY() == layout.ground(spawn.getX(), spawn.getZ()) + 1 && layout.paving(spawn.getX(), spawn.getZ()) != 0
                && level.getFluidState(spawn).isEmpty() && level.getBlockState(spawn).isAir(), spawn);
        var report = new StringBuilder();
        report.append("Seed ").append(level.getSeed()).append(", radius ").append(layout.radius())
                .append(", centre ").append(layout.x()).append(' ').append(layout.z()).append('\n');
        appendViews(report, new Views(spawn, slope, bridge, waterfront, blend));
        inspectStructureSearches(level, spawn, report);
        report.append("Blend maximum width ").append(layout.extent() - layout.radius()).append(" blocks\n");
        report.append("Perched pools lowered ").append(layout.loweredPools()).append('\n');
        report.append("Blend plan conflicts ").append(layout.blendConflicts()).append('\n');
        var maxima = layout.gradeMaxima();
        if (maxima != null) {
            String[] kinds = {"local", "collector", "arterial", "junction"};
            double[] limits = {12, 10, 8, layout.designed() ? 3.000001 : 0};
            for (int i = 0; i < kinds.length; i++) {
                report.append(String.format(java.util.Locale.ROOT, "%s maximum design grade %.2f%%%n", kinds[i], maxima[i]));
                check(kinds[i] + " design grade", maxima[i] <= limits[i], spawn);
            }
        }
        CityWorld.appendRemoved(level, report);
        report.append("Surveyed ").append(columns).append(" city columns, ").append(paved)
                .append(" paved columns, ").append(wet).append(" wet columns and ").append(blendPairs)
                .append(" blend pairs after ").append(SETTLE_TICKS).append(" fluid ticks\n");
        report.append("Maximum adjacent rise in dry blend ").append(maxBlendRise).append(" blocks\n");
        report.append("Street floor elevations ").append(minStreet / 2.0).append(" to ")
                .append(maxStreet / 2.0).append("\n");
        report.append("Dressing columns: ").append(marked).append(" painted, ").append(rails)
                .append(" parapet, ").append(planted).append(" rooted trees\n");
        report.append("Largest bridge rise above water ").append(maxBridgeClearance).append(" blocks\n");
        report.append("Most full blocks of open clearance beneath bridge deck ").append(maxAirBelowDeck).append('\n');
        report.append("Largest immediate city bank rise above water ").append(maxBankRise).append(" blocks\n");
        report.append("Layout SHA-256 ").append(layout.sha256()).append('\n');
        report.append("City blocks SHA-256 ").append(HexFormat.of().formatHex(cityBlocks.digest())).append('\n');
        report.append("Dry blend grade SHA-256 ").append(HexFormat.of().formatHex(blendSurface.digest())).append('\n');
        report.append("All blend blocks SHA-256 ").append(HexFormat.of().formatHex(blendBlocks.digest())).append('\n');
        report.append("Eight-block exterior SHA-256 ").append(HexFormat.of().formatHex(exterior.digest())).append('\n');
        report.append(String.format(java.util.Locale.ROOT,
                "Generated %d chunks with batches of %d (%s) in %.3fs%n",
                requested, chunkBatch, order, generationNanos / 1e9));
        report.append(String.format(java.util.Locale.ROOT, "Audit from server ready %.3fs%n", (System.nanoTime() - started) / 1e9));
        appendChecks(report);
        return report.toString();
    }

    private void appendChecks(StringBuilder report) {
        checks.forEach((name, check) -> report.append(name).append(" = ").append(check.failures())
                .append(" failures").append(check.example() == null ? "" : " (first at " + check.example() + ")").append('\n'));
    }

    private void inspectStructureSearches(ServerLevel level, BlockPos spawn, StringBuilder report) {
        var chunk = ChunkPos.containing(spawn);
        var structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        var generator = level.getChunkSource().getGeneratorState();
        var manager = level.structureManager();
        int probes = 0;
        for (var holder : structures.listElements().toList()) {
            for (var placement : generator.getPlacementsForStructure(holder)) {
                BlockPos target = placement.getLocatePos(chunk);
                if (layout.inside(target.getX(), target.getZ())) {
                    probes++;
                    check("in-city structure candidates rejected",
                            manager.checkStructurePresence(chunk, holder.value(), placement, false)
                                    == StructureCheckResult.START_NOT_PRESENT
                            && manager.checkStructurePresence(chunk, holder.value(), placement, true)
                                    == StructureCheckResult.START_NOT_PRESENT, target);
                }
            }
        }
        report.append("Structure candidate probes ").append(probes).append('\n');
        for (var tag : List.of(StructureTags.EYE_OF_ENDER_LOCATED, StructureTags.ON_TRIAL_CHAMBERS_MAPS,
                StructureTags.VILLAGE)) {
            boolean eye = tag.equals(StructureTags.EYE_OF_ENDER_LOCATED);
            boolean map = tag.equals(StructureTags.ON_TRIAL_CHAMBERS_MAPS);
            BlockPos found = level.findNearestMapStructure(tag, spawn, eye ? 100 : 12, map);
            check("structure searches stay outside", found == null ? !eye
                    : (layout.clipsUnderground() && map ? !layout.inside(found.getX(), found.getZ())
                            : !layout.touches(found.getX(), found.getZ())), found == null ? spawn : found);
            report.append(tag.location()).append(" search ").append(coordinates(found)).append('\n');
        }
    }

    private boolean pavementSlope(int x, int z) {
        for (int[] step : FORWARD) {
            int nx = x + step[0];
            int nz = z + step[1];
            if (layout.inside(nx, nz) && layout.paving(nx, nz) != 0
                    && layout.surface(x, z) != layout.surface(nx, nz)) {
                return true;
            }
        }
        return false;
    }

    private void inspectStreet(ServerLevel level, BlockPos.MutableBlockPos pos, BlockPos.MutableBlockPos other) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        double top = streetTop(level, pos);
        check("street has a walking surface", top == layout.surface(x, z) / 2.0, pos);
        for (int[] offset : FORWARD) {
            int nx = x + offset[0];
            int nz = z + offset[1];
            if (layout.inside(nx, nz) && layout.paving(nx, nz) != 0) {
                other.set(nx, layout.ground(nx, nz), nz);
                double rise = Math.abs(top - streetTop(level, other));
                check("steps along paved network", rise <= 0.5, other);
                if (layout.junction(x, z) && layout.junction(nx, nz)) {
                    check("built junction within half a block", rise <= 0.5, other);
                }
            }
        }
        for (int offset = 1; offset <= 2; offset++) {
            other.set(x, y + offset, z);
            check("headroom", level.getBlockState(other).getCollisionShape(level, other).isEmpty(), other);
        }
    }

    private static double streetTop(ServerLevel level, BlockPos pos) {
        var shape = level.getBlockState(pos).getCollisionShape(level, pos);
        return shape.isEmpty() ? Double.NEGATIVE_INFINITY : pos.getY() + shape.max(net.minecraft.core.Direction.Axis.Y);
    }

    private void inspectSupports(ServerLevel level) {
        int radius = layout.radius();
        int width = 2 * radius + 1;
        int minX = layout.x() - radius;
        int minZ = layout.z() - radius;
        int[] distance = new int[width * width];
        java.util.Arrays.fill(distance, -1);
        var queue = new java.util.ArrayDeque<Integer>();
        var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < width; z++) {
            for (int x = 0; x < width; x++) {
                int wx = minX + x;
                int wz = minZ + z;
                if (!layout.inside(wx, wz) || layout.paving(wx, wz) == 0) {
                    continue;
                }
                int cell = z * width + x;
                distance[cell] = Integer.MAX_VALUE;
                pos.set(wx, layout.ground(wx, wz) - 1, wz);
                if (level.getBlockState(pos).isCollisionShapeFullBlock(level, pos)) {
                    distance[cell] = 0;
                    queue.addLast(cell);
                }
            }
        }
        while (!queue.isEmpty()) {
            int from = queue.removeFirst();
            int x = from % width;
            int z = from / width;
            if (x > 0) visit(distance, queue, from, from - 1);
            if (x < width - 1) visit(distance, queue, from, from + 1);
            if (z > 0) visit(distance, queue, from, from - width);
            if (z < width - 1) visit(distance, queue, from, from + width);
        }
        for (int cell = 0; cell < distance.length; cell++) {
            if (distance[cell] >= 0) {
                check("connected deck within 24 blocks of support", distance[cell] <= 24,
                        pos.set(minX + cell % width, 0, minZ + cell / width));
            }
        }
    }

    private static void visit(int[] distance, java.util.ArrayDeque<Integer> queue, int from, int to) {
        if (distance[to] == Integer.MAX_VALUE) {
            distance[to] = distance[from] + 1;
            queue.addLast(to);
        }
    }

    private int checkBlend(ServerLevel level, int x, int z) {
        int expected = layout.blendedGround(x, z);
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        var pos = new BlockPos.MutableBlockPos();
        while (y > level.getMinY()) {
            var state = level.getBlockState(pos.set(x, y, z));
            if (state.isCollisionShapeFullBlock(level, pos) && !state.is(BlockTags.LOGS)
                    && !state.is(BlockTags.LEAVES)) {
                break;
            }
            y--;
        }
        check("built blend matches planned ground", y == expected, pos);
        return y;
    }

    private void check(String name, boolean passed, BlockPos pos) {
        Check current = checks.get(name);
        if (current == null) {
            checks.put(name, passed ? new Check(0, null) : new Check(1, pos.toShortString()));
        } else if (!passed) {
            checks.put(name, new Check(current.failures() + 1,
                    current.example() == null ? pos.toShortString() : current.example()));
        }
    }

    private static void appendViews(StringBuilder report, Views views) {
        report.append("spawn ").append(coordinates(views.spawn())).append('\n');
        report.append("sloping street ").append(coordinates(views.slope())).append('\n');
        report.append("bridge ").append(coordinates(views.bridge())).append('\n');
        report.append("waterfront ").append(coordinates(views.waterfront())).append('\n');
        report.append("blend ").append(coordinates(views.blend())).append('\n');
    }

    private static boolean closer(BlockPos pos, BlockPos candidate, BlockPos anchor) {
        int dx = pos.getX() - anchor.getX();
        int dz = pos.getZ() - anchor.getZ();
        int otherX = candidate.getX() - anchor.getX();
        int otherZ = candidate.getZ() - anchor.getZ();
        return dx * dx + dz * dz < otherX * otherX + otherZ * otherZ;
    }

    private static String coordinates(BlockPos pos) {
        return pos == null ? "none" : pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
