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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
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

    private static final class AuditStats {
        int columns, paved, wet, weir, blendPairs, maxBlendRise, maxAirBelowDeck, maxBankRise, planted;
        int minStreet = Integer.MAX_VALUE, maxStreet = Integer.MIN_VALUE;
        double maxBridgeClearance;
        BlockPos slope, bridge, waterfront, blend;
    }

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
            for (int x = Math.floorDiv(layout.x() - reach, 16); x <= Math.floorDiv(layout.x() + reach, 16); x++) chunks.add(new ChunkPos(x, z));
        }
        if (window != null) {
            String[] bounds = window.split(",");
            if (bounds.length != 3) throw new IllegalArgumentException("Audit window needs world X,Z and a block radius");
            int x = Integer.parseInt(bounds[0]), z = Integer.parseInt(bounds[1]), radius = Integer.parseInt(bounds[2]);
            if (radius < 16 || radius > layout.extent() || sampleRim) throw new IllegalArgumentException("Invalid audit window");
            chunks.removeIf(c -> c.getMaxBlockX() < x - radius || c.getMinBlockX() > x + radius
                    || c.getMaxBlockZ() < z - radius || c.getMinBlockZ() > z + radius);
            if (chunks.isEmpty()) throw new IllegalArgumentException("Audit window misses the city");
        } else if (sampleRim) chunks = rimSample(chunks);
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
            var futures = batch.stream().map(c -> loader.moderncities$requestChunk(c.x(), c.z(), ChunkStatus.FULL, true)).toList();
            server.managedBlock(CompletableFuture.allOf(futures.toArray(CompletableFuture<?>[]::new))::isDone);
            for (int i = 0; i < batch.size(); i++) {
                ChunkPos chunk = batch.get(i);
                if (!futures.get(i).join().isSuccess()) throw new IllegalStateException("Chunk generation did not complete at " + chunk);
                if (level.setChunkForced(chunk.x(), chunk.z(), true)) forced.add(chunk);
            }
        }
        generationNanos = System.nanoTime() - started;
        startedTick = server.getTickCount();
    }

    private ArrayList<ChunkPos> rimSample(List<ChunkPos> bounds) {
        var sample = new TreeSet<ChunkPos>(Comparator.comparingInt(ChunkPos::z).thenComparingInt(ChunkPos::x));
        for (ChunkPos chunk : bounds) {
            if (!layout.intersectsChunk(chunk.x(), chunk.z())) continue;
            if (Math.floorMod(chunk.x(), 16) == 0 && Math.floorMod(chunk.z(), 16) == 0) sample.add(chunk);
            if (layout.inside(chunk.getMinBlockX(), chunk.getMinBlockZ()) && layout.inside(chunk.getMinBlockX(), chunk.getMaxBlockZ())
                    && layout.inside(chunk.getMaxBlockX(), chunk.getMinBlockZ()) && layout.inside(chunk.getMaxBlockX(), chunk.getMaxBlockZ())) continue;
            for (int z = chunk.getMinBlockZ(); z <= chunk.getMaxBlockZ(); z++) {
                for (int x = chunk.getMinBlockX(); x <= chunk.getMaxBlockX(); x++) {
                    if (!layout.touches(x, z)) continue;
                    for (var dir : Direction.Plane.HORIZONTAL) {
                        int nx = x + dir.getStepX(), nz = z + dir.getStepZ();
                        if (!layout.touches(nx, nz)) { sample.add(chunk); sample.add(new ChunkPos(nx >> 4, nz >> 4)); }
                    }
                }
            }
        }
        return new ArrayList<>(sample);
    }

    private void tick(MinecraftServer server) {
        int elapsed = server.getTickCount() - startedTick;
        if (layout == null || complete || elapsed < 20) return;
        ServerLevel level = server.overworld();
        if (elapsed == 20 && vanillaLayout == null) {
            System.out.println("City audit scheduled water updates in " + scheduleWater(level) + " columns");
        }
        if (elapsed >= 20 + SETTLE_TICKS) {
            complete = true;
            try {
                Files.writeString(Path.of("world-report.txt"), inspect(level));
            } catch (IOException exception) {
                throw new java.io.UncheckedIOException(exception);
            } finally {
                level.getGameRules().set(GameRules.RANDOM_TICK_SPEED, randomTickSpeed, server);
                level.getGameRules().set(GameRules.MOB_GRIEFING, mobGriefing, server);
                forced.forEach(c -> level.setChunkForced(c.x(), c.z(), false));
                server.halt(false);
            }
        }
    }

    private int scheduleWater(ServerLevel level) {
        var position = new BlockPos.MutableBlockPos();
        int count = 0;
        if (!sampled()) {
            for (int z = layout.z() - layout.extent(); z <= layout.z() + layout.extent(); z++) {
                for (int x = layout.x() - layout.extent(); x <= layout.x() + layout.extent(); x++) count += scheduleWaterAt(level, position, x, z);
            }
            return count;
        }
        for (ChunkPos chunk : inspectionOrder) {
            for (int z = chunk.getMinBlockZ(); z <= chunk.getMaxBlockZ(); z++) {
                for (int x = chunk.getMinBlockX(); x <= chunk.getMaxBlockX(); x++) count += scheduleWaterAt(level, position, x, z);
            }
        }
        return count;
    }

    private boolean sampled() { return sampleRim || window != null; }

    private int scheduleWaterAt(ServerLevel level, BlockPos.MutableBlockPos position, int x, int z) {
        int water = layout.water(x, z);
        if (water == CityLayout.DRY || (!layout.inside(x, z) && !layout.builtWater(x, z))) return 0;
        position.set(x, water, z);
        if (!level.getFluidState(position).is(FluidTags.WATER)) return 0;
        check("water chunks ticking", level.shouldTickBlocksAt(ChunkPos.pack(position)), position);
        level.scheduleTick(position.immutable(), Fluids.WATER, 1);
        return 1;
    }

    private String inspect(ServerLevel level) throws IOException {
        boolean isSampled = sampled();
        var cityBlocks = digest();
        var blendSurface = digest();
        var blendBlocks = digest();
        var exterior = digest();
        var stateId = ByteBuffer.allocate(Integer.BYTES);
        var pos = new BlockPos.MutableBlockPos();
        var other = new BlockPos.MutableBlockPos();
        var stats = new AuditStats();
        var spawn = level.getRespawnData().pos();
        int reach = layout.extent() + 8;
        List<ChunkPos> chunks = isSampled ? inspectionOrder : fullChunks(reach);
        Set<ChunkPos> scope = isSampled ? new HashSet<>(inspectionOrder) : null;
        for (ChunkPos chunkPos : chunks) {
            LevelChunk chunk = level.getChunk(chunkPos.x(), chunkPos.z());
            if (!isSampled && vanillaLayout == null) {
                boolean clear = chunk.getAllStarts().values().stream()
                        .noneMatch(start -> start.isValid() && CityWorld.excludes(level, layout, start));
                check("no vanilla structure starts in city", clear, new BlockPos(chunkPos.getMinBlockX(), 0, chunkPos.getMinBlockZ()));
            }
            for (int z = chunkPos.getMinBlockZ(); z <= chunkPos.getMaxBlockZ(); z++) {
                for (int x = chunkPos.getMinBlockX(); x <= chunkPos.getMaxBlockX(); x++) {
                    if (isSampled ? !layout.touches(x, z) : layout.distance(x, z) > reach) continue;
                    boolean city = layout.inside(x, z), changed = layout.touches(x, z);
                    if (!isSampled && changed && vanillaLayout != null) continue;
                    if (isSampled) stats.columns++;
                    int water = layout.water(x, z), paving = changed ? layout.paving(x, z) : 0;
                    int ground = changed ? layout.effectiveGround(x, z) : 0;
                    boolean checkColumn = !isSampled || vanillaLayout == null;
                    if (checkColumn) {
                        inspectColumnSurface(level, chunk, pos, other, scope, x, z, city, changed, water, paving, ground, isSampled, stats, spawn);
                    }
                    var hash = city ? cityBlocks : changed ? blendBlocks : exterior;
                    int waterCeiling = water == CityLayout.DRY || paving != 0 ? ground : water;
                    int solidFloor = water == CityLayout.DRY ? ground : water - 4;
                    for (int y = level.getMinY(); y <= level.getMaxY(); y++) {
                        var state = chunk.getBlockState(pos.set(x, y, z));
                        hash.update(stateId.putInt(0, Block.getId(state)).array());
                        if (isSampled) {
                            if (vanillaLayout == null && y > waterCeiling) {
                                check("no water above planned surface", !state.getFluidState().is(FluidTags.WATER), pos);
                            }
                        } else if (city) {
                            if (y < solidFloor) check("solid below city", state.isCollisionShapeFullBlock(level, pos), pos);
                            if (y > waterCeiling) check("dry above waterline", !state.getFluidState().is(FluidTags.WATER), pos);
                        }
                    }
                    if (!isSampled && changed && water == CityLayout.DRY) {
                        int top = city ? ground : checkBlend(level, x, z, other);
                        if (!city) blendSurface.update(stateId.putInt(0, top).array());
                        checkBlendNeighbors(level, pos, other, null, x, z, top, city, false, stats);
                        if (layout.rim(x, z) && (stats.blend == null || x > stats.blend.getX())) {
                            stats.blend = pos.set(x, top, z).immutable();
                        }
                    }
                }
            }
        }
        if (isSampled) {
            if (window != null && vanillaLayout == null) captureWindow(level, pos);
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
                    window == null ? "Rim and interior sample" : "Window " + window, stats.columns, requested,
                    layout.sha256(), HexFormat.of().formatHex(cityBlocks.digest()), HexFormat.of().formatHex(blendBlocks.digest()),
                    stats.wet, stats.weir, stats.paved, SETTLE_TICKS, order, generationNanos / 1e9, (System.nanoTime() - started) / 1e9));
            appendChecks(report);
            return report.toString();
        }
        if (vanillaLayout != null) {
            return "Vanilla seed " + level.getSeed() + "\nEight-block exterior SHA-256 " + HexFormat.of().formatHex(exterior.digest()) + "\n";
        }
        inspectSupports(level);
        check("safe city spawn", layout.inside(spawn.getX(), spawn.getZ())
                && spawn.getY() == layout.ground(spawn.getX(), spawn.getZ()) + 1 && layout.paving(spawn.getX(), spawn.getZ()) != 0
                && level.getFluidState(spawn).isEmpty() && level.getBlockState(spawn).isAir(), spawn);
        var report = new StringBuilder();
        report.append("Seed ").append(level.getSeed()).append(", radius ").append(layout.radius())
                .append(", centre ").append(layout.x()).append(' ').append(layout.z()).append('\n');
        appendViews(report, new Views(spawn, stats.slope, stats.bridge, stats.waterfront, stats.blend));
        inspectStructureSearches(level, spawn, report);
        report.append(String.format(java.util.Locale.ROOT,
                "Blend maximum width %d blocks%n", layout.extent() - layout.radius()));
        var maxima = layout.gradeMaxima();
        if (maxima != null) {
            String[] kinds = {"local", "collector", "arterial", "junction"};
            double[] limits = {12, 10, 8, 3.000001};
            for (int i = 0; i < kinds.length; i++) {
                report.append(String.format(java.util.Locale.ROOT, "%s maximum design grade %.2f%%%n", kinds[i], maxima[i]));
                check(kinds[i] + " design grade", maxima[i] <= limits[i], spawn);
            }
        }
        CityWorld.appendRemoved(level, report);
        report.append(String.format(java.util.Locale.ROOT,
                """
                Surveyed %d city columns, %d paved columns, %d wet columns and %d blend pairs after %d fluid ticks
                Maximum adjacent rise in dry blend %d blocks
                Street floor elevations %.1f to %.1f
                Dressing columns: %d rooted trees
                Largest bridge rise above water %.1f blocks
                Most full blocks of open clearance beneath bridge deck %d
                Largest immediate city bank rise above water %d blocks
                Layout SHA-256 %s
                City blocks SHA-256 %s
                Dry blend grade SHA-256 %s
                All blend blocks SHA-256 %s
                Eight-block exterior SHA-256 %s
                Generated %d chunks with batches of %d (%s) in %.3fs
                Audit from server ready %.3fs
                """,
                stats.columns, stats.paved, stats.wet, stats.blendPairs, SETTLE_TICKS, stats.maxBlendRise,
                stats.minStreet / 2.0, stats.maxStreet / 2.0, stats.planted, stats.maxBridgeClearance,
                stats.maxAirBelowDeck, stats.maxBankRise, layout.sha256(),
                HexFormat.of().formatHex(cityBlocks.digest()), HexFormat.of().formatHex(blendSurface.digest()),
                HexFormat.of().formatHex(blendBlocks.digest()), HexFormat.of().formatHex(exterior.digest()),
                requested, chunkBatch, order, generationNanos / 1e9, (System.nanoTime() - started) / 1e9));
        appendChecks(report);
        return report.toString();
    }

    private List<ChunkPos> fullChunks(int reach) {
        var chunks = new ArrayList<ChunkPos>();
        for (int cz = Math.floorDiv(layout.z() - reach, 16); cz <= Math.floorDiv(layout.z() + reach, 16); cz++) {
            for (int cx = Math.floorDiv(layout.x() - reach, 16); cx <= Math.floorDiv(layout.x() + reach, 16); cx++) {
                chunks.add(new ChunkPos(cx, cz));
            }
        }
        return chunks;
    }

    private void inspectColumnSurface(ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos pos,
            BlockPos.MutableBlockPos other, Set<ChunkPos> scope, int x, int z, boolean city, boolean changed,
            int water, int paving, int ground, boolean isSampled, AuditStats stats, BlockPos spawn) {
        boolean paved = paving != 0;
        if (isSampled) {
            if (water != CityLayout.DRY) {
                stats.wet++;
                var fluid = chunk.getFluidState(pos.set(x, water, z));
                check("planned surface water is a source or pier", fluid.is(FluidTags.WATER) && fluid.isSource()
                        || paved && layout.pier(x, z) && chunk.getBlockState(pos).is(Blocks.STONE_BRICKS), pos);
            } else {
                check("no water in dry surface", !chunk.getFluidState(pos.set(x, ground, z)).is(FluidTags.WATER), pos);
                if (!city) {
                    int actual = checkBlend(level, x, z, other);
                    checkBlendNeighbors(level, pos, other, scope, x, z, actual, false, true, stats);
                }
            }
            if (layout.weir(x, z)) {
                stats.weir++;
                if (!paved) checkSurfaceHeight(level, chunk, pos, x, z, ground);
            }
            if (paved) {
                stats.paved++;
                checkPavedColumn(level, chunk, pos, other, scope, x, z, ground, water, true);
            }
            return;
        }
        if (changed && water != CityLayout.DRY && layout.builtWater(x, z) && !city) {
            pos.set(x, water, z);
            check("settled engineered outlet", level.getFluidState(pos).isSource() && level.getFluidState(pos).is(FluidTags.WATER), pos);
        }
        if (changed && water == CityLayout.DRY && !paved
                && level.getBlockState(pos.set(x, ground + 1, z)).is(BlockTags.LOGS)) {
            stats.planted++;
            check("planting rooted on planned ground", level.getBlockState(pos.move(0, -1, 0)).isCollisionShapeFullBlock(level, pos), pos);
        }
        if (!city) return;
        stats.columns++;
        if (paved) {
            stats.paved++;
            checkPavedColumn(level, chunk, pos, other, null, x, z, ground, water, false);
            int surface = layout.surface(x, z);
            stats.minStreet = Math.min(stats.minStreet, surface);
            stats.maxStreet = Math.max(stats.maxStreet, surface);
            if (water == CityLayout.DRY && pavementSlope(x, z) && (stats.slope == null || closer(pos.set(x, ground, z), stats.slope, spawn))) {
                stats.slope = pos.set(x, ground, z).immutable();
            }
            if (water != CityLayout.DRY) {
                stats.maxBridgeClearance = Math.max(stats.maxBridgeClearance, surface / 2.0 - water - 1);
                if (!layout.pier(x, z)) {
                    stats.maxAirBelowDeck = Math.max(stats.maxAirBelowDeck, ground - water - 1);
                    for (int y = water + 1; y < ground; y++) check("air in bridge span", level.getBlockState(other.set(x, y, z)).isAir(), other);
                }
                if (stats.bridge == null || closer(pos.set(x, ground, z), stats.bridge, spawn)) stats.bridge = pos.set(x, ground, z).immutable();
            }
        }
        if (water != CityLayout.DRY) {
            stats.wet++;
            for (int y = water - 3; y <= water; y++) {
                var state = chunk.getBlockState(pos.set(x, y, z));
                var fluid = state.getFluidState();
                check("settled water", fluid.is(FluidTags.WATER) && fluid.isSource() || state.is(Blocks.STONE_BRICKS), pos);
            }
        } else if (layout.waterfront(x, z) && !paved && (stats.waterfront == null || closer(pos.set(x, ground, z), stats.waterfront, spawn))) {
            stats.waterfront = pos.set(x, ground, z).immutable();
        }
        int bank = layout.bankLevel(x, z);
        if (water == CityLayout.DRY && bank != CityLayout.DRY && !paved) {
            stats.maxBankRise = Math.max(stats.maxBankRise, ground - bank);
            check("natural bank meets water within three blocks", ground - bank <= 3, pos.set(x, ground, z));
        }
    }

    private void checkSurfaceHeight(ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos pos,
            int x, int z, int ground) {
        pos.set(x, ground, z);
        check("deck, street or crest surface height",
                chunk.getBlockState(pos).getCollisionShape(level, pos).max(Direction.Axis.Y) == (layout.halfStep(x, z) ? 0.5 : 1), pos);
    }

    private void checkPavedColumn(ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos pos,
            BlockPos.MutableBlockPos other, Set<ChunkPos> scope, int x, int z, int ground, int water, boolean isSampled) {
        pos.set(x, ground, z);
        double top = streetTop(level, pos);
        if (isSampled) {
            checkSurfaceHeight(level, chunk, pos, x, z, ground);
            check("pavement depth and deck clearance", water == CityLayout.DRY
                    ? chunk.getBlockState(pos.set(x, ground - 1, z)).isCollisionShapeFullBlock(level, pos)
                    : layout.surface(x, z) / 2.0 - water - 1 >= 4, pos);
        } else {
            check("street has a walking surface", top == layout.surface(x, z) / 2.0, pos);
        }
        String headroomCheck = isSampled ? "street headroom" : "headroom";
        for (int offset = 1; offset <= 2; offset++) {
            check(headroomCheck, level.getBlockState(other.set(x, ground + offset, z)).getCollisionShape(level, other).isEmpty(), other);
        }
        for (int[] offset : FORWARD) {
            int nx = x + offset[0], nz = z + offset[1];
            if (!layout.inside(nx, nz) || layout.paving(nx, nz) == 0) continue;
            if (scope != null && !scope.contains(new ChunkPos(nx >> 4, nz >> 4))) continue;
            other.set(nx, layout.ground(nx, nz), nz);
            double rise = Math.abs(top - streetTop(level, other));
            check("steps along paved network", rise <= 0.5, other);
            if (!isSampled && layout.junction(x, z) && layout.junction(nx, nz)) {
                check("built junction within half a block", rise <= 0.5, other);
            }
        }
    }

    private void checkBlendNeighbors(ServerLevel level, BlockPos.MutableBlockPos pos, BlockPos.MutableBlockPos other,
            Set<ChunkPos> scope, int x, int z, int top, boolean city, boolean isSampled, AuditStats stats) {
        String checkName = isSampled ? "built dry blend rise within limit" : "one-block blend rise except vanilla rim";
        for (int[] offset : FORWARD) {
            int nx = x + offset[0], nz = z + offset[1];
            if (!layout.touches(nx, nz) || layout.water(nx, nz) != CityLayout.DRY) continue;
            if (isSampled ? layout.inside(nx, nz) || !scope.contains(new ChunkPos(nx >> 4, nz >> 4))
                    : city && layout.inside(nx, nz)) continue;
            int next = layout.inside(nx, nz) ? layout.ground(nx, nz) : checkBlend(level, nx, nz, other);
            int rise = Math.abs(top - next);
            stats.maxBlendRise = Math.max(stats.maxBlendRise, rise);
            stats.blendPairs++;
            check(checkName, rise <= layout.permittedRise(x, z, nx, nz), pos.set(x, top, z));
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
                    actual.setRGB(x - minX, z - minZ, shade(state.getMapColor(level, position).col, y));
                    if (!layout.touches(x, z)) continue;
                    int water = layout.water(x, z), paving = layout.paving(x, z);
                    int ground = layout.effectiveGround(x, z);
                    int colour = paving != 0 ? (paving == CityLayout.SIDEWALK ? 0xa8a8a8 : 0x4b4b50)
                            : water != CityLayout.DRY ? 0x365c9e : layout.weir(x, z) ? 0x969696
                            : layout.district(x, z) == dev.moderncities.plan.CityPlan.District.PARK ? 0x477038 : 0x698942;
                    planned.setRGB(x - minX, z - minZ, shade(colour, paving == 0 && water != CityLayout.DRY ? water : ground));
                }
            }
        }
        ImageIO.write(planned, "png", Path.of("planned-top.png").toFile());
        ImageIO.write(actual, "png", Path.of("built-top.png").toFile());
    }

    private static int shade(int rgb, int height) {
        int d = Math.clamp(height - 64, -18, 28);
        return Math.clamp((rgb >> 16 & 255) + d, 0, 255) << 16 | Math.clamp((rgb >> 8 & 255) + d, 0, 255) << 8
                | Math.clamp((rgb & 255) + d, 0, 255);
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
                    : !layout.touches(found.getX(), found.getZ()), found == null ? spawn : found);
            report.append(tag.location()).append(" search ").append(coordinates(found)).append('\n');
        }
    }

    private boolean pavementSlope(int x, int z) {
        for (int[] s : FORWARD) {
            if (layout.inside(x + s[0], z + s[1]) && layout.paving(x + s[0], z + s[1]) != 0
                    && layout.surface(x, z) != layout.surface(x + s[0], z + s[1])) return true;
        }
        return false;
    }

    private static double streetTop(ServerLevel level, BlockPos pos) {
        var shape = level.getBlockState(pos).getCollisionShape(level, pos);
        return shape.isEmpty() ? Double.NEGATIVE_INFINITY : pos.getY() + shape.max(Direction.Axis.Y);
    }

    private void inspectSupports(ServerLevel level) {
        int radius = layout.radius(), width = 2 * radius + 1, minX = layout.x() - radius, minZ = layout.z() - radius;
        int[] distance = new int[width * width];
        java.util.Arrays.fill(distance, -1);
        var queue = new java.util.ArrayDeque<Integer>();
        var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < width; z++) {
            for (int x = 0; x < width; x++) {
                int wx = minX + x, wz = minZ + z;
                if (!layout.inside(wx, wz) || layout.paving(wx, wz) == 0) continue;
                int cell = z * width + x;
                distance[cell] = Integer.MAX_VALUE;
                if (level.getBlockState(pos.set(wx, layout.ground(wx, wz) - 1, wz)).isCollisionShapeFullBlock(level, pos)) {
                    distance[cell] = 0;
                    queue.addLast(cell);
                }
            }
        }
        while (!queue.isEmpty()) {
            int from = queue.removeFirst(), x = from % width, z = from / width;
            if (x > 0) visit(distance, queue, from, from - 1);
            if (x < width - 1) visit(distance, queue, from, from + 1);
            if (z > 0) visit(distance, queue, from, from - width);
            if (z < width - 1) visit(distance, queue, from, from + width);
        }
        for (int cell = 0; cell < distance.length; cell++) {
            if (distance[cell] >= 0) check("connected deck within 24 blocks of support", distance[cell] <= 24,
                    pos.set(minX + cell % width, 0, minZ + cell / width));
        }
    }

    private static void visit(int[] distance, java.util.ArrayDeque<Integer> queue, int from, int to) {
        if (distance[to] == Integer.MAX_VALUE) { distance[to] = distance[from] + 1; queue.addLast(to); }
    }

    private int checkBlend(ServerLevel level, int x, int z, BlockPos.MutableBlockPos pos) {
        int expected = layout.blendedGround(x, z);
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        while (y > level.getMinY()) {
            var state = level.getBlockState(pos.set(x, y, z));
            if (state.isCollisionShapeFullBlock(level, pos) && !state.is(BlockTags.LOGS) && !state.is(BlockTags.LEAVES)) break;
            y--;
        }
        check("built blend matches planned ground", y == expected, pos);
        return y;
    }

    private void check(String name, boolean passed, BlockPos pos) {
        Check current = checks.get(name);
        if (current == null) checks.put(name, passed ? new Check(0, null) : new Check(1, pos.toShortString()));
        else if (!passed) checks.put(name, new Check(current.failures() + 1,
                current.example() == null ? pos.toShortString() : current.example()));
    }

    private static void appendViews(StringBuilder report, Views views) {
        report.append("spawn ").append(coordinates(views.spawn())).append('\n')
                .append("sloping street ").append(coordinates(views.slope())).append('\n')
                .append("bridge ").append(coordinates(views.bridge())).append('\n')
                .append("waterfront ").append(coordinates(views.waterfront())).append('\n')
                .append("blend ").append(coordinates(views.blend())).append('\n');
    }

    private static boolean closer(BlockPos pos, BlockPos candidate, BlockPos anchor) {
        int dx = pos.getX() - anchor.getX(), dz = pos.getZ() - anchor.getZ();
        int ox = candidate.getX() - anchor.getX(), oz = candidate.getZ() - anchor.getZ();
        return dx * dx + dz * dz < ox * ox + oz * oz;
    }

    private static String coordinates(BlockPos pos) { return pos == null ? "none" : pos.getX() + " " + pos.getY() + " " + pos.getZ(); }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
