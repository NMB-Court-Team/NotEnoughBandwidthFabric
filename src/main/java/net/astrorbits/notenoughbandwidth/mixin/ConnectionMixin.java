package net.astrorbits.notenoughbandwidth.mixin;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOutboundHandler;
import net.astrorbits.notenoughbandwidth.aggregation.Aggregation;
import net.astrorbits.notenoughbandwidth.frame.NebVarintFrameDecoder;
import net.astrorbits.notenoughbandwidth.frame.NebVarintLengthFieldPrepender;
import net.minecraft.network.BandwidthDebugMonitor;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 玩法阶段接管发送，并把非本地管道的帧长度编解码器换成允许配置上限的实现。
 * 本地管道仍走原版的 local frame codec。
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", at = @At("HEAD"), cancellable = true)
    private void neb$takeOver(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush, CallbackInfo ci) {
        if (Aggregation.offer((Connection) (Object) this, packet, listener, flush)) {
            ci.cancel();
        }
    }

    /**
     * {@code local} 为 false 时使用 {@link NebVarintLengthFieldPrepender}，不再创建原版帧编码器。
     * {@code local} 为 true 时是本地管道，仍由原方法创建本地帧编码器。
     */
    @Inject(method = "createFrameEncoder", at = @At("HEAD"), cancellable = true)
    private static void neb$frameEncoder(boolean local, CallbackInfoReturnable<ChannelOutboundHandler> cir) {
        if (!local) {
            cir.setReturnValue(new NebVarintLengthFieldPrepender());
        }
    }

    /**
     * {@code local} 为 false 时使用 {@link NebVarintFrameDecoder}，不再创建原版帧解码器。
     * {@code monitor} 允许为 null，表示这条连接没有带宽调试监视器。
     * {@code local} 为 true 时是本地管道，仍由原方法创建本地帧解码器。
     */
    @Inject(method = "createFrameDecoder", at = @At("HEAD"), cancellable = true)
    private static void neb$frameDecoder(@Nullable BandwidthDebugMonitor monitor, boolean local, CallbackInfoReturnable<ChannelInboundHandler> cir) {
        if (!local) {
            cir.setReturnValue(new NebVarintFrameDecoder(monitor));
        }
    }
}
