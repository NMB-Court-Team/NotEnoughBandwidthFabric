package net.astrorbits.notenoughbandwidth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig;
import net.minecraft.network.protocol.Packet;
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
    /**
     * 视距包按 {@link #neb$withCache(int)} 加大半径后再广播。
     * 包不是 {@link ClientboundSetChunkCacheRadiusPacket} 时按原参数广播。
     * 玩家列表保存的视距不加这份额外圈数。
     */
    @WrapOperation(
            method = "setViewDistance",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;broadcastAll(Lnet/minecraft/network/protocol/Packet;)V")
    )
    private void neb$radius(PlayerList instance, Packet<?> packet, Operation<Void> original) {
        if (packet instanceof ClientboundSetChunkCacheRadiusPacket radiusPacket) {
            original.call(instance, new ClientboundSetChunkCacheRadiusPacket(neb$withCache(radiusPacket.getRadius())));
        } else {
            original.call(instance, packet);
        }
    }

    @WrapOperation(
            method = "setViewDistance",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;setViewDistance(I)V")
    )
    private void neb$distance(ServerChunkCache instance, int newDistance, Operation<Void> original) {
        original.call(instance, neb$withCache(newDistance));
    }

    /**
     * 返回 {@code distance} 加上当前配置的延迟缓存圈数。
     * {@link NotEnoughBandwidthConfig#get()} 或圈数读取抛出 {@link RuntimeException} 时，返回原来的 {@code distance}。
     */
    @Unique
    private int neb$withCache(int distance) {
        try {
            return distance + NotEnoughBandwidthConfig.get().getDccDistance();
        } catch (RuntimeException ignored) {
            return distance;
        }
    }
}
