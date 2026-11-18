package net.astrorbits.notenoughbandwidth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 玩家视距发出去和区块源使用的距离加上延迟缓存的额外圈。
 * 字段里保存的视距仍是玩家设置的值。
 */
@Mixin(PlayerList.class)
public class PlayerListMixin {
    @WrapOperation(
            method = "setViewDistance",
            at = @At(value = "NEW", target = "Lnet/minecraft/network/protocol/game/ClientboundSetChunkCacheRadiusPacket;<init>(I)V")
    )
    private ClientboundSetChunkCacheRadiusPacket neb$radius(int radius, Operation<ClientboundSetChunkCacheRadiusPacket> original) {
        return original.call(neb$withCache(radius));
    }

    @WrapOperation(
            method = "setViewDistance",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;setViewDistance(I)V")
    )
    private void neb$distance(ServerChunkCache instance, int newDistance, Operation<Void> original) {
        original.call(instance, neb$withCache(newDistance));
    }

    @Unique
    private int neb$withCache(int distance) {
        try {
            return distance + NotEnoughBandwidthConfig.get().getDccDistance();
        } catch (RuntimeException ignored) {
            return distance;
        }
    }
}
