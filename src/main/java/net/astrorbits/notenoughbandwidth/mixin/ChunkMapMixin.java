package net.astrorbits.notenoughbandwidth.mixin;

import net.astrorbits.notenoughbandwidth.chunk.CachedChunkTrackingView;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import org.jspecify.annotations.NonNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在区块追踪更新开头取消原方法，改走延迟区块缓存。
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    private TicketStorage ticketStorage;

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    protected abstract int getPlayerViewDistance(ServerPlayer player);

    @Shadow
    protected abstract void markChunkPendingToSend(ServerPlayer player, ChunkPos pos);

    @Shadow
    private static void dropChunk(ServerPlayer player, ChunkPos pos) {
    }

    @Inject(method = "updateChunkTracking", at = @At("HEAD"), cancellable = true)
    private void neb$cache(ServerPlayer player, CallbackInfo ci) {
        if (player.level() != this.level) {
            ci.cancel();
            return;
        }
        CachedChunkTrackingView.update(player, this.getPlayerViewDistance(player), new CachedChunkTrackingView.Hooks() {
            @Override
            public void start(@NonNull ChunkPos pos) {
                markChunkPendingToSend(player, pos);
            }

            @Override
            public void stop(@NonNull ChunkPos pos) {
                dropChunk(player, pos);
            }

            @Override
            public void ticket(@NonNull ChunkPos pos, int ticks) {
                CachedChunkTrackingView.retain(ticketStorage, pos, ticks);
            }
        });
        ci.cancel();
    }
}
