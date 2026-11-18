package net.astrorbits.notenoughbandwidth.mixin;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOutboundHandler;
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain;
import net.astrorbits.notenoughbandwidth.aggregation.Aggregation;
import net.astrorbits.notenoughbandwidth.frame.NebVarintFrameDecoder;
import net.astrorbits.notenoughbandwidth.frame.NebVarintLengthFieldPrepender;
import net.minecraft.network.BandwidthDebugMonitor;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.codec.IdDispatchCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 玩法阶段接管发送，并把非本地管道的帧长度编解码器换成允许配置上限的实现。
 * 本地管道仍走原版的 local frame codec。
 * 出站协议表里没有断开包时，不把断开包写进管道，只完成发送回调，让连接在本地关闭。
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    /** {@code exceptionCaught} 开始时记下的原因。同一次调用里取消断开包时和这条日志一起打出，方法返回后清空。 */
    @Unique
    @Nullable
    private Throwable neb$readFault;

    @Inject(method = "exceptionCaught", at = @At("HEAD"))
    private void neb$rememberFault(ChannelHandlerContext ctx, Throwable cause, CallbackInfo ci) {
        this.neb$readFault = cause;
    }

    @Inject(method = "exceptionCaught", at = @At("RETURN"))
    private void neb$clearFault(ChannelHandlerContext ctx, Throwable cause, CallbackInfo ci) {
        this.neb$readFault = null;
    }

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", at = @At("HEAD"), cancellable = true)
    private void neb$takeOver(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush, CallbackInfo ci) {
        if (neb$dropUnsupportedDisconnect(packet, listener, ci)) {
            return;
        }
        if (Aggregation.offer((Connection) (Object) this, packet, listener, flush)) {
            ci.cancel();
        }
    }

    /**
     * 管道里靠尾部的那个 {@link PacketEncoder} 编码不了这个断开包时，取消本次发送。
     * <p>
     * 状态协议没有 {@code minecraft:disconnect}。登录协议只有 {@code minecraft:login_disconnect}。
     * 协议表里没有当前这个包类型时取消发送。{@code listener} 不为空时仍执行它，由它关闭连接。
     * {@code listener} 为空且通道仍开着时直接关闭通道。
     *
     * @param packet 本次要发送的包。只有 {@link ClientboundDisconnectPacket} 和 {@link ClientboundLoginDisconnectPacket} 会进入后续判断。
     * @param listener 原发送完成回调，允许为 null。
     * @param ci 发送注入的回调。取消发送时调用 {@link CallbackInfo#cancel()}。
     * @return 已经取消发送时为 true。包不是断开包，或当前编码器能编码它时为 false。
     */
    @Unique
    private boolean neb$dropUnsupportedDisconnect(Packet<?> packet, @Nullable ChannelFutureListener listener, CallbackInfo ci) {
        if (!(packet instanceof ClientboundDisconnectPacket) && !(packet instanceof ClientboundLoginDisconnectPacket)) {
            return false;
        }
        if (neb$outboundCanSend(packet)) {
            return false;
        }
        Connection connection = (Connection) (Object) this;
        Throwable fault = this.neb$readFault;
        this.neb$readFault = null;
        NotEnoughBandwidthMain.INSTANCE.getLOGGER().warn(
                "Closed the connection without a disconnect packet; the outbound protocol does not include {}",
                packet.type(),
                fault
        );
        ci.cancel();
        if (listener != null && connection.channel != null) {
            try {
                listener.operationComplete(connection.channel.newSucceededFuture());
            } catch (Exception exception) {
                NotEnoughBandwidthMain.INSTANCE.getLOGGER().warn("Disconnect listener failed", exception);
            }
        } else if (connection.channel != null && connection.isConnected()) {
            connection.channel.close();
        }
        return true;
    }

    /**
     * 出站写入先经过最靠近管道尾部的编码器。用这一台判断当前协议能不能发出 {@code packet}。
     *
     * @param packet 要判断的包。
     * @return 该编码器能编码 {@code packet} 时为 true。没有通道、没有编码器，或协议表里没有这个包类型时为 false。
     * 编码器的协议不是按包类型派发时返回 true，不在这里拦截。
     */
    @Unique
    private boolean neb$outboundCanSend(Packet<?> packet) {
        Connection connection = (Connection) (Object) this;
        if (connection.channel == null) {
            return false;
        }
        PacketEncoder<?> encoder = null;
        for (var entry : connection.channel.pipeline()) {
            if (entry.getValue() instanceof PacketEncoder<?> found) {
                encoder = found;
            }
        }
        if (encoder == null) {
            return false;
        }
        if (!(encoder.protocolInfo.codec() instanceof IdDispatchCodec<?, ?, ?> codec)) {
            return true;
        }
        return codec.toId.getOrDefault(packet.type(), -1) != -1;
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
