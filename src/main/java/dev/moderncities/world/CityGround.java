package dev.moderncities.world;

import java.util.List;

import dev.moderncities.plan.CityLayout;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;

final class CityGround {
    private static final BoundingBox[] NO_PIECES = {};

    private CityGround() {}

    static boolean intersects(CityLayout layout, ChunkPos chunk) {
        return layout.intersectsChunk(chunk.x(), chunk.z());
    }

    static void apply(CityLayout layout, ChunkAccess chunk, List<BoundingBox> retained) {
        var pos = new BlockPos.MutableBlockPos();
        ChunkPos chunkPos = chunk.getPos();
        for (int z = chunkPos.getMinBlockZ(); z <= chunkPos.getMaxBlockZ(); z++) {
            for (int x = chunkPos.getMinBlockX(); x <= chunkPos.getMaxBlockX(); x++) {
                if (!layout.touches(x, z)) {
                    continue;
                }
                if (layout.inside(x, z)) {
                    buildColumn(layout, chunk, pos, x, z, true, List.of());
                } else if (layout.legacy()) {
                    int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
                    legacyBlendColumn(layout, chunk, pos, x, z, top);
                } else {
                    buildColumn(layout, chunk, pos, x, z, false, retained);
                }
            }
        }
        chunk.markUnsaved();
    }

    private static void buildColumn(CityLayout layout, ChunkAccess chunk, BlockPos.MutableBlockPos pos,
            int x, int z, boolean inside, List<BoundingBox> retained) {
        int water = layout.water(x, z);
        int paving = inside ? layout.paving(x, z) : 0;
        int ground = inside ? layout.ground(x, z) : layout.blendedGround(x, z);
        int bed = water == CityLayout.DRY ? ground : water - 4;
        int bank = water == CityLayout.DRY ? layout.bankLevel(x, z) : CityLayout.DRY;
        boolean pier = paving != 0 && water != CityLayout.DRY && layout.pier(x, z);
        Block slabOrRoad = paving == 0 ? Blocks.AIR : streetBlock(paving, layout.halfStep(x, z),
                layout.marking(x, z), layout.dressed());
        int rail = layout.parapet(x, z) ? layout.railDeck(x, z) : CityLayout.DRY;

        int foundation = inside ? chunk.getMinY() : blendFoundation(layout, x, z);
        var pieces = retained.isEmpty() ? NO_PIECES : retained.stream().filter(box -> x >= box.minX() - 1 && x <= box.maxX() + 1
                && z >= box.minZ() - 1 && z <= box.maxZ() + 1).toArray(BoundingBox[]::new);

        // Leave only retained underground pieces outside the city below the blend foundation.
        for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
            boolean preserve = false;
            if (y < foundation) {
                for (var box : pieces) {
                    preserve |= CityWorld.preserves(box, x, y, z);
                }
            }
            if (preserve) {
                continue;
            }
            Block block;
            if (y == chunk.getMinY()) {
                block = Blocks.BEDROCK;
            } else if (y < bed - 3) {
                block = y < 0 ? Blocks.DEEPSLATE : Blocks.STONE;
            } else if (y == ground && paving != 0) {
                block = slabOrRoad;
            } else if (rail != CityLayout.DRY && y == rail) {
                block = Blocks.POLISHED_ANDESITE;
            } else if (rail != CityLayout.DRY && y == rail + 1) {
                set(chunk, pos.set(x, y, z), parapet(layout, x, z, rail));
                continue;
            } else if (water == CityLayout.DRY && y <= ground) {
                if (layout.weir(x, z) && y == ground) {
                    block = layout.halfStep(x, z) ? Blocks.STONE_BRICK_SLAB : Blocks.STONE_BRICKS;
                } else if (layout.designed() && inside && y == ground && layout.halfStep(x, z)) {
                    block = Blocks.MOSSY_STONE_BRICK_SLAB;
                } else {
                    block = drySurface(y, ground, bank, layout.legacy(), layout.variableBlend(), x, z);
                }
            } else if (y < bed) {
                block = Blocks.STONE;
            } else if (y == bed) {
                block = Blocks.GRAVEL;
            } else if (pier && y < ground) {
                block = Blocks.STONE_BRICKS;
            } else if (water != CityLayout.DRY && y <= water) {
                block = Blocks.WATER;
            } else {
                block = Blocks.AIR;
            }
            set(chunk, pos.set(x, y, z), block);
        }
    }

    private static BlockState parapet(CityLayout layout, int x, int z, int deck) {
        BlockState wall = Blocks.STONE_BRICK_WALL.defaultBlockState();
        Direction first = null;
        int connections = 0;
        boolean opposite = false;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            int nextX = x + side.getStepX();
            int nextZ = z + side.getStepZ();
            if (layout.parapet(nextX, nextZ) && Math.abs(layout.railDeck(nextX, nextZ) - deck) <= 1) {
                wall = wall.setValue(WallBlock.PROPERTY_BY_DIRECTION.get(side), WallSide.LOW);
                if (first == null) {
                    first = side;
                } else if (first == side.getOpposite()) {
                    opposite = true;
                }
                connections++;
            }
        }
        return wall.setValue(WallBlock.UP, connections != 2 || !opposite);
    }

    static int blendFoundation(CityLayout layout, int x, int z) {
        int water = layout.water(x, z);
        return water == CityLayout.DRY ? layout.blendedGround(x, z) - 5 : water - 8;
    }

    private static Block drySurface(int y, int ground, int water, boolean legacy, boolean natural, int x, int z) {
        if (water != CityLayout.DRY) {
            if (natural && ground - water <= 2) {
                if (y <= water || y == ground && Math.floorMod(x * 31 + z * 17, 7) < 2) {
                    return Math.floorMod(x * 17 + z * 13 + y, 3) == 0 ? Blocks.GRAVEL : Blocks.COBBLESTONE;
                }
                return y == ground ? Blocks.GRASS_BLOCK : Blocks.DIRT;
            }
            if (legacy) {
                return y == ground ? Blocks.STONE_BRICKS : Blocks.DIRT;
            }
            if (y < ground - 1) {
                return Blocks.COBBLESTONE;
            }
            return y == ground ? Blocks.SMOOTH_STONE : Blocks.STONE_BRICKS;
        }
        return y == ground ? Blocks.GRASS_BLOCK : Blocks.DIRT;
    }

    private static Block streetBlock(int paving, boolean half, int marking, boolean dressed) {
        switch (marking) {
            case CityLayout.WHITE_PAINT: return half ? Blocks.SMOOTH_QUARTZ_SLAB : Blocks.SMOOTH_QUARTZ;
            case CityLayout.YELLOW_PAINT: return half ? Blocks.CUT_SANDSTONE_SLAB : Blocks.CUT_SANDSTONE;
            case CityLayout.CURB: return half ? Blocks.POLISHED_ANDESITE_SLAB : Blocks.POLISHED_ANDESITE;
            default: break;
        }
        return switch (paving) {
            case CityLayout.SIDEWALK -> half ? Blocks.SMOOTH_STONE_SLAB : Blocks.SMOOTH_STONE;
            case 3 -> half ? Blocks.POLISHED_BLACKSTONE_SLAB : Blocks.POLISHED_BLACKSTONE;
            case 2 -> dressed ? (half ? Blocks.POLISHED_DEEPSLATE_SLAB : Blocks.POLISHED_DEEPSLATE)
                    : (half ? Blocks.POLISHED_ANDESITE_SLAB : Blocks.POLISHED_ANDESITE);
            default -> half ? Blocks.POLISHED_TUFF_SLAB : Blocks.POLISHED_TUFF;
        };
    }

    private static void legacyBlendColumn(CityLayout layout, ChunkAccess chunk, BlockPos.MutableBlockPos pos,
            int x, int z, int originalTop) {
        int baseline = layout.vanillaHeight(x, z);
        int wet = layout.water(x, z);
        if (wet != CityLayout.DRY && !layout.builtWater(x, z)) {
            return;
        }
        if (wet != CityLayout.DRY) {
            for (int y = Math.min(wet - 4, baseline); y <= Math.max(originalTop, wet); y++) {
                Block block = y <= wet - 4 ? Blocks.STONE : y <= wet ? Blocks.WATER : Blocks.AIR;
                set(chunk, pos.set(x, y, z), block);
            }
            return;
        }
        int ground = layout.blendedGround(x, z);
        if (ground == baseline) {
            return;
        }
        int bottom = Math.max(chunk.getMinY() + 1, Math.min(baseline, ground - 3));
        for (int y = bottom; y <= Math.max(originalTop, ground); y++) {
            Block block = y > ground ? Blocks.AIR : y == ground ? Blocks.GRASS_BLOCK
                    : y >= ground - 3 ? Blocks.DIRT : Blocks.STONE;
            set(chunk, pos.set(x, y, z), block);
        }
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
