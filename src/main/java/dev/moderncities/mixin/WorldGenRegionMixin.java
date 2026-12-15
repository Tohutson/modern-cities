package dev.moderncities.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.moderncities.world.CityWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionMixin {
    @WrapMethod(method = "getBlockState")
    private BlockState moderncities$readBlock(BlockPos pos, Operation<BlockState> original) {
        return moderncities$read(pos, original);
    }

    @WrapMethod(method = "getFluidState")
    private FluidState moderncities$readFluid(BlockPos pos, Operation<FluidState> original) {
        return moderncities$read(pos, original);
    }

    @Unique
    private <T> T moderncities$read(BlockPos pos, Operation<T> original) {
        var region = (WorldGenRegion) (Object) this;
        if (CityWorld.sharesCitySections(region, pos)) {
            var target = region.getChunk(pos);
            synchronized (target) {
                return original.call(pos);
            }
        }
        return original.call(pos);
    }

    @WrapMethod(method = "setBlock")
    private boolean moderncities$protectBuiltGround(BlockPos pos, BlockState state, int flags, int depth,
            Operation<Boolean> original) {
        var region = (WorldGenRegion) (Object) this;
        if (!CityWorld.sharesCitySections(region, pos) || !region.ensureCanWrite(pos)) {
            return original.call(pos, state, flags, depth);
        }

        var target = region.getChunk(pos);
        synchronized (target) {
            if (CityWorld.hasBuiltGround(target) && CityWorld.owns(region, pos)) {
                // Acknowledge an in-range write so features can still place their exterior portion.
                return true;
            }
            return original.call(pos, state, flags, depth);
        }
    }
}
