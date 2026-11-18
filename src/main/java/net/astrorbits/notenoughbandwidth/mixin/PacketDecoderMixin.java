package net.astrorbits.notenoughbandwidth.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.astrorbits.notenoughbandwidth.aggregation.PacketAggregationPayload;
import net.astrorbits.notenoughbandwidth.stat.TrafficStats;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 在包已经解出、且即将交给性能采样时记入站流量。
 * 聚合包先只记烘焙长度，原始长度等解开子包后再补。
 */
@Mixin(PacketDecoder.class)
public class PacketDecoderMixin {
    @Inject(
            method = "decode",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/profiling/jfr/JvmProfiler;onPacketReceived(Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketType;Ljava/net/SocketAddress;I)V"
            )
    )
    private void neb$recordIn(ChannelHandlerContext ctx, ByteBuf input, List<Object> out, CallbackInfo ci, @Local(name = "readableBytes") int readableBytes, @Local(name = "packet") Packet<?> packet) {
        TrafficStats.inBaked(readableBytes);
        CustomPacketPayload payload = neb$payload(packet);
        if (payload instanceof PacketAggregationPayload aggregation) {
            aggregation.setBakedSize(readableBytes);
        } else {
            TrafficStats.inRaw(readableBytes);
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
