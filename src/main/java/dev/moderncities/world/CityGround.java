package dev.moderncities.world;

import dev.moderncities.plan.CityLayout;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

final class CityGround {
    private CityGround() {}

    static boolean intersects(CityLayout layout, ChunkPos chunk) {
        return layout.intersectsChunk(chunk.x(), chunk.z());
    }

    static void apply(CityLayout layout, ChunkAccess chunk) {
        var pos = new BlockPos.MutableBlockPos();
        ChunkPos chunkPos = chunk.getPos();
        for (int z = chunkPos.getMinBlockZ(); z <= chunkPos.getMaxBlockZ(); z++) {
            for (int x = chunkPos.getMinBlockX(); x <= chunkPos.getMaxBlockX(); x++) {
                if (!layout.touches(x, z)) continue;
                buildColumn(layout, chunk, pos, x, z);
            }
        }
        chunk.markUnsaved();
    }

    private static void buildColumn(CityLayout layout, ChunkAccess chunk, BlockPos.MutableBlockPos pos, int x, int z) {
        boolean inside = layout.inside(x, z);
        int water = layout.water(x, z), paving = inside ? layout.paving(x, z) : 0;
        int ground = layout.effectiveGround(x, z);
        int bed = water == CityLayout.DRY ? ground : water - 4;
        int bank = water == CityLayout.DRY ? layout.bankLevel(x, z) : CityLayout.DRY;
        boolean pier = paving != 0 && water != CityLayout.DRY && layout.pier(x, z);
        Block slabOrRoad = paving == 0 ? Blocks.AIR : streetBlock(paving, layout.halfStep(x, z));
        for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
            Block block;
            if (y == chunk.getMinY()) block = Blocks.BEDROCK;
            else if (y < bed - 3) block = y < 0 ? Blocks.DEEPSLATE : Blocks.STONE;
            else if (y == ground && paving != 0) block = slabOrRoad;
            else if (water == CityLayout.DRY && y <= ground) {
                if (layout.weir(x, z) && y == ground) block = layout.halfStep(x, z) ? Blocks.STONE_BRICK_SLAB : Blocks.STONE_BRICKS;
                else if (inside && y == ground && layout.halfStep(x, z)) block = Blocks.MOSSY_STONE_BRICK_SLAB;
                else block = drySurface(y, ground, bank, x, z);
            } else if (y < bed) block = Blocks.STONE;
            else if (y == bed) block = Blocks.GRAVEL;
            else if (pier && y < ground) block = Blocks.STONE_BRICKS;
            else if (water != CityLayout.DRY && y <= water) block = Blocks.WATER;
            else block = Blocks.AIR;
            set(chunk, pos.set(x, y, z), block);
        }
    }

    private static Block drySurface(int y, int ground, int water, int x, int z) {
        if (water != CityLayout.DRY) {
            if (ground - water <= 2) {
                if (y <= water || y == ground && Math.floorMod(x * 31 + z * 17, 7) < 2) {
                    return Math.floorMod(x * 17 + z * 13 + y, 3) == 0 ? Blocks.GRAVEL : Blocks.COBBLESTONE;
                }
                return y == ground ? Blocks.GRASS_BLOCK : Blocks.DIRT;
            }
            if (y < ground - 1) {
                return Blocks.COBBLESTONE;
            }
            return y == ground ? Blocks.SMOOTH_STONE : Blocks.STONE_BRICKS;
        }
        return y == ground ? Blocks.GRASS_BLOCK : Blocks.DIRT;
    }

    private static Block streetBlock(int paving, boolean half) {
        return switch (paving) {
            case CityLayout.SIDEWALK -> half ? Blocks.SMOOTH_STONE_SLAB : Blocks.SMOOTH_STONE;
            case 3 -> half ? Blocks.POLISHED_BLACKSTONE_SLAB : Blocks.POLISHED_BLACKSTONE;
            case 2 -> half ? Blocks.POLISHED_DEEPSLATE_SLAB : Blocks.POLISHED_DEEPSLATE;
            default -> half ? Blocks.POLISHED_TUFF_SLAB : Blocks.POLISHED_TUFF;
        };
    }

    private static void set(ChunkAccess chunk, BlockPos pos, Block block) {
        set(chunk, pos, block.defaultBlockState());
    }

    private static void set(ChunkAccess chunk, BlockPos pos, BlockState state) {
        BlockState old = chunk.getBlockState(pos);
        if (old == state && state.is(Blocks.AIR)) {
            var section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
            if (section.hasOnlyAir()) {
                // ChunkAccess masks cave air in empty sections and skips writes of ordinary air.
                int x = pos.getX() & 15;
                int y = pos.getY() & 15;
                int z = pos.getZ() & 15;
                if (section.getBlockState(x, y, z) != state) {
                    section.setBlockState(x, y, z, state);
                }
            }
        }
        if (old != state) {
            if (old.hasBlockEntity()) {
                chunk.removeBlockEntity(pos);
            }
            chunk.setBlockState(pos, state, Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
        }
    }
}
