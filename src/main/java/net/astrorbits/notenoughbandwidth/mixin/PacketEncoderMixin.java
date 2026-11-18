package net.astrorbits.notenoughbandwidth.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.astrorbits.notenoughbandwidth.aggregation.PacketAggregationPayload;
import net.astrorbits.notenoughbandwidth.stat.TrafficStats;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在包长已经确定、且即将交给性能采样时记下出站流量。
 */
@Mixin(PacketEncoder.class)
public class PacketEncoderMixin {
    @Inject(
            method = "encode(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;Lio/netty/buffer/ByteBuf;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/profiling/jfr/JvmProfiler;onPacketSent(Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketType;Ljava/net/SocketAddress;I)V"
            )
    )
    private void neb$recordOut(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf output, CallbackInfo ci, @Local(name = "writtenBytes") int writtenBytes) {
        TrafficStats.outBaked(writtenBytes);
        CustomPacketPayload payload = neb$payload(packet);
        if (payload instanceof PacketAggregationPayload aggregation) {
            TrafficStats.outRaw(writtenBytes - aggregation.getBakedSize());
        } else {
            TrafficStats.outRaw(writtenBytes);
        }
    }

    @Unique
    private static CustomPacketPayload neb$payload(Packet<?> packet) {
        if (packet instanceof ServerboundCustomPayloadPacket(CustomPacketPayload payload)) {
            return payload;
        }
        if (packet instanceof ClientboundCustomPayloadPacket(CustomPacketPayload payload)) {
            return payload;
        }
        return null;
    }
}
