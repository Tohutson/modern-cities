package dev.moderncities.mixin;

import dev.moderncities.plan.CityLayout;
import dev.moderncities.world.CityWorld;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StructureManager.class)
abstract class StructureManagerMixin {
    @Shadow @Final private LevelAccessor level;

    @Inject(method = "setStartForStructure", at = @At("HEAD"), cancellable = true)
    private void moderncities$excludeStarts(SectionPos section, Structure structure, StructureStart start,
            StructureAccess chunk, CallbackInfo callback) {
        ServerLevel world = moderncities$world();
        CityLayout layout = moderncities$layout(world);
        if (layout != null && start.isValid()) {
            if (CityWorld.excludes(world, layout, start)) {
                CityWorld.recordRemoved(world, start);
                callback.cancel();
            } else {
                CityWorld.retainUnderground(world, layout, start);
            }
        }
    }

    @Inject(method = "checkStructurePresence", at = @At("HEAD"), cancellable = true)
    private void moderncities$excludeSearchCandidates(ChunkPos chunk, Structure structure, StructurePlacement placement,
            boolean skipKnown, CallbackInfoReturnable<StructureCheckResult> callback) {
        ServerLevel world = moderncities$world();
        CityLayout layout = moderncities$layout(world);
        if (layout != null) {
            var position = placement.getLocatePos(chunk);
            boolean whole = layout.variableBlend() && (!layout.clipsUnderground() || !CityWorld.underground(world, structure));
            if (whole ? layout.touches(position.getX(), position.getZ()) : layout.inside(position.getX(), position.getZ())) {
                callback.setReturnValue(StructureCheckResult.START_NOT_PRESENT);
            }
        }
    }

    @Unique
    private ServerLevel moderncities$world() {
        return switch (level) {
            case ServerLevel server -> server;
            case WorldGenRegion region -> region.getLevel();
            default -> null;
        };
    }

    @Unique
    private CityLayout moderncities$layout(ServerLevel world) {
        CityLayout layout = world == null ? null : CityWorld.layout(world);
        return layout == null || layout.legacy() ? null : layout;
    }
}
