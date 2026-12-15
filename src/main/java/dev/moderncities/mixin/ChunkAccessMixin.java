package dev.moderncities.mixin;

import dev.moderncities.world.CityWorld;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ChunkAccess.class)
abstract class ChunkAccessMixin implements CityWorld.GroundState {
    @Unique private boolean moderncities$groundBuilt;

    @Override
    public boolean moderncities$groundBuilt() {
        return moderncities$groundBuilt;
    }

    @Override
    public void moderncities$markGroundBuilt() {
        moderncities$groundBuilt = true;
    }
}
