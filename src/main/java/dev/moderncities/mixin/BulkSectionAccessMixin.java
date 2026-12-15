package dev.moderncities.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.moderncities.world.CityWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(BulkSectionAccess.class)
abstract class BulkSectionAccessMixin {
    @Shadow @Final private LevelAccessor level;

    @WrapMethod(method = "getSection")
    private LevelChunkSection moderncities$useChunkMonitor(BlockPos pos, Operation<LevelChunkSection> original) {
        int index = level.getSectionIndex(pos.getY());
        if (level instanceof WorldGenRegion region && index >= 0 && index < level.getSectionsCount()
                && CityWorld.sharesCitySections(region, pos)) {
            // OreFeature takes the chunk monitor for each access. Do not hold vanilla's
            // non-blocking palette detector across the whole vein in these chunks.
            return region.getChunk(pos).getSection(index);
        }
        return original.call(pos);
    }

    @WrapMethod(method = "getBlockState")
    private BlockState moderncities$readNeighbor(BlockPos pos, Operation<BlockState> original) {
        if (level instanceof WorldGenRegion region && !level.isOutsideBuildHeight(pos)
                && CityWorld.sharesCitySections(region, pos)) {
            var chunk = region.getChunk(pos);
            synchronized (chunk) {
                return original.call(pos);
            }
        }
        return original.call(pos);
    }
}
