package dev.moderncities.mixin;

import dev.moderncities.world.CityWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FlowingFluid.class)
abstract class FlowingFluidMixin {
    @Inject(method = "spreadTo", at = @At("HEAD"), cancellable = true)
    private void moderncities$keepDryRim(LevelAccessor level, BlockPos to, BlockState target, Direction direction,
            FluidState fluid, CallbackInfo callback) {
        if (level instanceof ServerLevel server && direction.getAxis().isHorizontal() && fluid.is(FluidTags.WATER)
                && CityWorld.blocksExteriorWater(server, to.relative(direction.getOpposite()), to)) {
            callback.cancel();
        }
    }
}
