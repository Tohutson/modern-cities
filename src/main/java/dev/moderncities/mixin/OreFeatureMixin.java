package dev.moderncities.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.moderncities.world.CityWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(OreFeature.class)
abstract class OreFeatureMixin {
    @WrapOperation(method = "doPlace", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/chunk/LevelChunkSection;getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState moderncities$readTarget(LevelChunkSection section, int x, int y, int z,
            Operation<BlockState> original, @Local(argsOnly = true) WorldGenLevel level,
            @Local BlockPos.MutableBlockPos pos) {
        if (level instanceof WorldGenRegion region && CityWorld.sharesCitySections(region, pos)) {
            var chunk = region.getChunk(pos);
            synchronized (chunk) {
                return original.call(section, x, y, z);
            }
        }
        return original.call(section, x, y, z);
    }

    @WrapOperation(method = "doPlace", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/chunk/LevelChunkSection;setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState moderncities$protectBuiltGround(LevelChunkSection section, int x, int y, int z,
            BlockState state, boolean lock, Operation<BlockState> original,
            @Local(argsOnly = true) WorldGenLevel level, @Local BlockPos.MutableBlockPos pos) {
        if (!(level instanceof WorldGenRegion region) || !CityWorld.sharesCitySections(region, pos)) {
            return original.call(section, x, y, z, state, lock);
        }

        // Bulk ore placement writes straight to the section, bypassing WorldGenRegion.setBlock.
        var target = region.getChunk(pos);
        synchronized (target) {
            if (CityWorld.hasBuiltGround(target) && CityWorld.owns(region, pos)) {
                return section.getBlockState(x, y, z);
            }
            return original.call(section, x, y, z, state, lock);
        }
    }
}
