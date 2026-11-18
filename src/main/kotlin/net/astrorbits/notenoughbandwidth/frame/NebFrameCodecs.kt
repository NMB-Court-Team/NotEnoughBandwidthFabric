package net.astrorbits.notenoughbandwidth.frame

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.CorruptedFrameException
import io.netty.handler.codec.EncoderException
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.minecraft.network.BandwidthDebugMonitor
import net.minecraft.network.VarInt
import net.minecraft.network.Varint21FrameDecoder
import net.minecraft.network.Varint21LengthFieldPrepender

/**
 * 把帧长度从 3 字节 VarInt 放宽到 4 字节。
 *
 * 包体上限是配置里的 [NotEnoughBandwidthConfig.maxPacketSize]，默认 4MB，夹在 2MB 到 64MB。
 */
class NebVarintLengthFieldPrepender : Varint21LengthFieldPrepender() {
    override fun encode(ctx: ChannelHandlerContext, msg: ByteBuf, out: ByteBuf) {
        val bodyLength = msg.readableBytes()
        val maxSize = NotEnoughBandwidthConfig.get().maxPacketSizeByte()
        if (bodyLength > maxSize) {
            throw EncoderException("NEB: Packet too large: size $bodyLength is over $maxSize")
        }
        val headerLength = VarInt.getByteSize(bodyLength)
        if (headerLength > MAX_BYTES) {
            throw EncoderException("Packet too large: size $bodyLength is over 8")
        }
        out.ensureWritable(headerLength + bodyLength)
        VarInt.write(out, bodyLength)
        out.writeBytes(msg, msg.readerIndex(), bodyLength)
    }

    companion object {
        const val MAX_BYTES = 4
    }
}

/**
 * 读取最多 4 字节的帧长度。
 *
 * 长度超过 [NotEnoughBandwidthConfig.maxPacketSize] 时抛出 [CorruptedFrameException]，由连接的异常处理关闭这条连接。长度为 0 视为损坏帧。
 */
class NebVarintFrameDecoder(monitor: BandwidthDebugMonitor?) : Varint21FrameDecoder(monitor) {
    private val helperBuf: ByteBuf = Unpooled.directBuffer(NebVarintLengthFieldPrepender.MAX_BYTES)

    override fun handlerRemoved0(ctx: ChannelHandlerContext) {
        helperBuf.release()
        super.handlerRemoved0(ctx)
    }

    override fun decode(ctx: ChannelHandlerContext, input: ByteBuf, out: MutableList<Any>) {
        input.markReaderIndex()
        helperBuf.clear()
        if (!copyVarint(input, helperBuf)) {
            input.resetReaderIndex()
            return
        }
        val length = VarInt.read(helperBuf)
        val maxSize = NotEnoughBandwidthConfig.get().maxPacketSizeByte()
        if (length > maxSize) {
            throw CorruptedFrameException("NEB: Packet too large: size $length is over $maxSize")
        }
        if (length == 0) {
            throw CorruptedFrameException("Frame length cannot be zero")
        }
        if (input.readableBytes() < length) {
            input.resetReaderIndex()
            return
        }
        monitor?.onReceive(length + VarInt.getByteSize(length))
        out.add(input.readBytes(length))
    }

    private fun copyVarint(input: ByteBuf, output: ByteBuf): Boolean {
        for (index in 0 until NebVarintLengthFieldPrepender.MAX_BYTES) {
            if (!input.isReadable) {
                return false
            }
            val value = input.readByte()
            output.writeByte(value.toInt())
            if (!VarInt.hasContinuationBit(value)) {
                return true
            }
        }
        throw CorruptedFrameException("length wider than 4 bytes")
    }
}
