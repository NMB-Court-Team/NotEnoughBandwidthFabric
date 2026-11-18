package net.astrorbits.notenoughbandwidth.zstd

import com.github.luben.zstd.EndDirective
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.minecraft.network.Connection
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.server.network.ServerGamePacketListenerImpl
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 按连接保留的 zstd 上下文。
 *
 * 一条连接第一次压缩或解压时决定是否复用上下文，之后沿用这个决定。
 * 接收方向是 [PacketFlow.CLIENTBOUND] 时复用。服务端玩法监听器上的玩家 UUID 在 [NotEnoughBandwidthConfig.playersDoNotUseContext] 里时不复用，其余情况复用。
 * 窗口 log 用配置里的 [NotEnoughBandwidthConfig.contextLevel]，夹在 21 到 25。
 */
object ZstdContexts {
    private val contexts = HashMap<Connection, Context>()

    fun compress(connection: Connection, raw: ByteBuf): ByteBuf {
        val context = context(connection)
        val compressed = context.compress(raw.nioBuffer())
        return Unpooled.wrappedBuffer(compressed)
    }

    fun decompress(connection: Connection, compressed: ByteBuf, originalSize: Int): ByteBuf {
        val context = context(connection)
        val source = if (compressed.isDirect) {
            compressed.nioBuffer()
        } else {
            val direct = ByteBuffer.allocateDirect(compressed.readableBytes())
            compressed.getBytes(compressed.readerIndex(), direct)
            direct.flip()
            direct
        }
        return Unpooled.wrappedBuffer(context.decompress(source, originalSize))
    }

    fun close(connection: Connection) {
        contexts.remove(connection)?.close()
    }

    private fun context(connection: Connection): Context {
        contexts.entries.removeIf { !it.key.isConnected }
        return contexts.getOrPut(connection) { Context(reuseContext(connection)) }
    }

    private fun reuseContext(connection: Connection): Boolean {
        if (connection.receiving == PacketFlow.CLIENTBOUND) {
            return true
        }
        val listener = connection.packetListener
        if (listener !is ServerGamePacketListenerImpl) {
            return true
        }
        val uuid = listener.player.uuid.toString()
        return uuid !in NotEnoughBandwidthConfig.get().playersDoNotUseContext
    }

    private class Context(private val reuse: Boolean) : Closeable {
        private val compressCtx = ZstdCompressCtx().apply {
            setLevel(3)
            setContentSize(false)
            setMagicless(true)
            setWindowLog(NotEnoughBandwidthConfig.get().contextLevel())
        }
        private val decompressCtx = ZstdDecompressCtx().apply {
            setMagicless(true)
        }

        fun compress(raw: ByteBuffer): ByteBuffer {
            if (!reuse) {
                return compressCtx.compress(raw)
            }
            val destination = ByteBuffer.allocateDirect(Zstd.compressBound(raw.remaining().toLong()).toInt())
            compressCtx.compressDirectByteBufferStream(destination, raw, EndDirective.FLUSH)
            destination.flip()
            return destination
        }

        fun decompress(compressed: ByteBuffer, originalSize: Int): ByteBuffer {
            val destination = ByteBuffer.allocateDirect(originalSize)
            decompressCtx.decompressDirectByteBufferStream(destination, compressed)
            destination.flip()
            return destination
        }

        override fun close() {
            compressCtx.close()
            decompressCtx.close()
        }
    }
}
