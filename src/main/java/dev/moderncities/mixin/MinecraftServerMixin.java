package dev.moderncities.mixin;

import dev.moderncities.world.CityWorld;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    @Inject(method = "setInitialSpawn", at = @At("HEAD"), cancellable = true)
    private static void moderncities$planCity(ServerLevel level, ServerLevelData data, boolean bonusChest,
            boolean debug, LevelLoadListener listener, CallbackInfo callback) {
        var spawn = CityWorld.planSpawn(level, debug);
        if (spawn != null) {
            data.setSpawn(LevelData.RespawnData.of(level.dimension(), spawn, 0, 0));
            if (bonusChest) {
                CityWorld.placeBonusChest(level, spawn);
            }
            callback.cancel();
        }
    }

    @Inject(method = "createLevels", at = @At("RETURN"))
    private void moderncities$restoreCity(CallbackInfo callback) {
        CityWorld.restore((MinecraftServer) (Object) this);
    }
}
