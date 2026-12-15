package dev.moderncities.world;

import java.util.HashMap;
import java.util.Map;

import dev.moderncities.plan.CityLayout;
import dev.moderncities.plan.CityPlan.District;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.chunk.ChunkAccess;

final class CityPlanting {
    private static final int SPACING = 8;

    private record Tree(Block trunk, Block leaves, int height) {}

    private CityPlanting() {}

    static void apply(ServerLevel level, CityLayout layout, ChunkAccess chunk) {
        ChunkPos bounds = chunk.getPos();
        var pos = new BlockPos.MutableBlockPos();
        int west = bounds.getMinBlockX();
        int north = bounds.getMinBlockZ();

        // Each chunk builds its own part of trees whose deterministic anchors may be next door.
        for (int cz = Math.floorDiv(north - 2, SPACING); cz <= Math.floorDiv(north + 17, SPACING); cz++) {
            for (int cx = Math.floorDiv(west - 2, SPACING); cx <= Math.floorDiv(west + 17, SPACING); cx++) {
                long sample = hash(level.getSeed(), cx, cz);
                int x = cx * SPACING + 1 + (int) (sample & 3);
                int z = cz * SPACING + 1 + (int) (sample >>> 4 & 3);
                if (!plantable(layout, x, z)) {
                    continue;
                }
                int base = ground(layout, x, z);
                var biome = nativeBiome(level, QuartPos.fromBlock(x), QuartPos.fromBlock(layout.vanillaHeight(x, z)),
                        QuartPos.fromBlock(z));
                boolean city = layout.inside(x, z);
                boolean woods = biome.is(BiomeTags.IS_FOREST) || biome.is(BiomeTags.IS_TAIGA)
                        || biome.is(BiomeTags.IS_JUNGLE) || biome.is(Biomes.CHERRY_GROVE);
                int chance = city ? 58 : woods ? 76 : 10;
                if (biome.is(Biomes.DESERT) || biome.is(BiomeTags.IS_BADLANDS)
                        || biome.is(Biomes.SNOWY_SLOPES)) {
                    chance = 0;
                }
                if (Long.remainderUnsigned(sample >>> 8, 100) < chance && treeFits(layout, x, z, base)) {
                    tree(chunk, pos, bounds, x, base, z, species(biome, sample));
                }
            }
        }
        for (int z = north; z <= bounds.getMaxBlockZ(); z++) {
            for (int x = west; x <= bounds.getMaxBlockX(); x++) {
                if (!plantable(layout, x, z)) {
                    continue;
                }
                long sample = hash(level.getSeed(), x, z);
                if ((sample & 31) > 4) {
                    continue;
                }
                int y = ground(layout, x, z);
                if (!chunk.getBlockState(pos.set(x, y, z)).is(Blocks.GRASS_BLOCK)
                        || !chunk.getBlockState(pos.set(x, y + 1, z)).isAir()) {
                    continue;
                }
                var biome = nativeBiome(level, QuartPos.fromBlock(x), QuartPos.fromBlock(layout.vanillaHeight(x, z)),
                        QuartPos.fromBlock(z));
                if (biome.is(Biomes.DESERT) || biome.is(BiomeTags.IS_BADLANDS)) {
                    continue;
                }
                Block plant = biome.is(BiomeTags.IS_TAIGA) && (sample & 32) != 0 ? Blocks.FERN : Blocks.SHORT_GRASS;
                if (layout.inside(x, z) && (sample & 31) == 0) {
                    plant = (sample & 32) == 0 ? Blocks.DANDELION : Blocks.OXEYE_DAISY;
                }
                put(chunk, pos, x, y + 1, z, plant.defaultBlockState());
            }
        }
    }

    private static Holder<Biome> nativeBiome(ServerLevel level, int x, int y, int z) {
        var source = level.getChunkSource();
        return source.getGenerator().getBiomeSource().getNoiseBiome(x, y, z, source.randomState().sampler());
    }

    static void blendSurfaceBiomes(ServerLevel level, CityLayout layout, ChunkAccess chunk) {
        Map<BlockPos, Holder<Biome>> replacements = new HashMap<>();
        int west = chunk.getPos().getMinBlockX();
        int north = chunk.getPos().getMinBlockZ();
        for (int z = north; z < north + 16; z += 4) {
            for (int x = west; x < west + 16; x += 4) {
                if (!layout.touches(x - 2, z - 2) || !layout.touches(x + 5, z - 2)
                        || !layout.touches(x - 2, z + 5) || !layout.touches(x + 5, z + 5)
                        || layout.water(x + 2, z + 2) != CityLayout.DRY) {
                    continue;
                }
                int oldY = QuartPos.fromBlock(layout.vanillaHeight(x + 2, z + 2));
                int newY = QuartPos.fromBlock(ground(layout, x + 2, z + 2));
                if (oldY == newY) {
                    continue;
                }
                int qx = QuartPos.fromBlock(x);
                int qz = QuartPos.fromBlock(z);
                // Preserve the native surface band, including adjacent quart samples used for colour.
                for (int offset = -1; offset <= 1; offset++) {
                    var at = new BlockPos(qx, newY + offset, qz);
                    var nativeSample = nativeBiome(level, qx, oldY + offset, qz);
                    if (!chunk.getNoiseBiome(qx, newY + offset, qz).equals(nativeSample)) {
                        replacements.put(at, nativeSample);
                    }
                }
            }
        }
        if (replacements.isEmpty()) {
            return;
        }
        var sampler = level.getChunkSource().randomState().sampler();
        for (int section : replacements.keySet().stream().mapToInt(p -> Math.floorDiv(p.getY(), 4))
                .distinct().sorted().toArray()) {
            int index = chunk.getSectionIndex(section * 16);
            if (index >= 0 && index < chunk.getSections().length) {
                // The palette updates atomically after the resolver has read all its original cells.
                chunk.getSection(index).fillBiomesFromNoise((qx, qy, qz, ignored) ->
                        replacements.getOrDefault(new BlockPos(qx, qy, qz), chunk.getNoiseBiome(qx, qy, qz)),
                        sampler, QuartPos.fromBlock(west), section * 4, QuartPos.fromBlock(north));
            }
        }
    }

    private static boolean plantable(CityLayout layout, int x, int z) {
        return layout.touches(x, z) && layout.water(x, z) == CityLayout.DRY && layout.paving(x, z) == 0
                && !layout.inPlantingFreeRim(x, z) && !layout.weir(x, z)
                && (layout.bankLevel(x, z) == CityLayout.DRY || ground(layout, x, z) >= layout.bankLevel(x, z) + 2)
                && (!layout.inside(x, z) || layout.district(x, z) == District.PARK);
    }

    private static boolean treeFits(CityLayout layout, int x, int z, int height) {
        // Logs start at a full block boundary. A designed half-height cap would
        // leave a gap beneath the trunk, even when the canopy has clearance.
        if (layout.designed() && layout.inside(x, z) && layout.halfStep(x, z)) {
            return false;
        }
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                if (!plantable(layout, x + dx, z + dz)
                        || ground(layout, x + dx, z + dz) > height + 1
                        || ground(layout, x + dx, z + dz) < height - 3) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int ground(CityLayout layout, int x, int z) {
        return layout.inside(x, z) ? layout.ground(x, z) : layout.blendedGround(x, z);
    }

    private static Tree species(Holder<Biome> biome, long sample) {
        if (biome.is(BiomeTags.IS_TAIGA) || biome.is(Biomes.GROVE)) {
            return new Tree(Blocks.SPRUCE_LOG, Blocks.SPRUCE_LEAVES, 6 + (int) (sample >>> 20 & 1));
        }
        if (biome.is(Biomes.CHERRY_GROVE)) {
            return new Tree(Blocks.CHERRY_LOG, Blocks.CHERRY_LEAVES, 4);
        }
        if (biome.is(Biomes.BIRCH_FOREST) || biome.is(Biomes.OLD_GROWTH_BIRCH_FOREST) || (sample & 256) != 0) {
            return new Tree(Blocks.BIRCH_LOG, Blocks.BIRCH_LEAVES, 5);
        }
        return new Tree(Blocks.OAK_LOG, Blocks.OAK_LEAVES, 4 + (int) (sample >>> 20 & 1));
    }

    private static void tree(ChunkAccess chunk, BlockPos.MutableBlockPos pos, ChunkPos bounds,
            int x, int ground, int z, Tree tree) {
        var leaves = tree.leaves().defaultBlockState().setValue(LeavesBlock.PERSISTENT, true);
        for (int dy = tree.height() - 2; dy <= tree.height() + 1; dy++) {
            int radius = dy <= tree.height() - 1 ? 2 : 1;
            if (tree.trunk() == Blocks.SPRUCE_LOG && (dy & 1) == 1) {
                radius = 1;
            }
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (Math.abs(dx) + Math.abs(dz) == radius * 2
                            || x + dx < bounds.getMinBlockX() || x + dx > bounds.getMaxBlockX()
                            || z + dz < bounds.getMinBlockZ() || z + dz > bounds.getMaxBlockZ()
                            || dx == 0 && dz == 0 && dy <= tree.height()) {
                        continue;
                    }
                    int distance = Math.abs(dx) + Math.abs(dz) + Math.max(0, dy - tree.height());
                    put(chunk, pos, x + dx, ground + dy, z + dz, leaves.setValue(LeavesBlock.DISTANCE, distance));
                }
            }
        }
        if (x >= bounds.getMinBlockX() && x <= bounds.getMaxBlockX()
                && z >= bounds.getMinBlockZ() && z <= bounds.getMaxBlockZ()) {
            for (int y = ground + 1; y <= ground + tree.height(); y++) {
                put(chunk, pos, x, y, z, tree.trunk().defaultBlockState());
            }
        }
    }

    private static void put(ChunkAccess chunk, BlockPos.MutableBlockPos pos, int x, int y, int z,
            net.minecraft.world.level.block.state.BlockState state) {
        if (chunk.getBlockState(pos.set(x, y, z)).isAir()) {
            chunk.setBlockState(pos, state, Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
        }
    }

    private static long hash(long seed, int x, int z) {
        long mixed = seed ^ x * 0x9e3779b97f4a7c15L ^ z * 0xc2b2ae3d27d4eb4fL;
        mixed = (mixed ^ mixed >>> 30) * 0xbf58476d1ce4e5b9L;
        mixed = (mixed ^ mixed >>> 27) * 0x94d049bb133111ebL;
        return mixed ^ mixed >>> 31;
    }
}
