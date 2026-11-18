package net.astrorbits.notenoughbandwidth.zstd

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
 * 每个聚合包单独压成一帧，也单独解开。上下文对象可以留在连接上，压缩参数也留着，但不会把上一包的压缩流接到下一包。
 * 接收方向是 [PacketFlow.CLIENTBOUND] 时保留上下文。服务端玩法监听器上的玩家 UUID 在 [NotEnoughBandwidthConfig.playersDoNotUseContext] 里时，这次压缩和解压用完即关。
 * 窗口 log 用配置里的 [NotEnoughBandwidthConfig.contextLevel]，夹在 21 到 25。
 * 传给 zstd 的字节先复制到一块 position 为 0 的直接缓冲区，长度等于可读字节数。
 */
object ZstdContexts {
    private val contexts = HashMap<Connection, Context>()

    fun compress(connection: Connection, raw: ByteBuf): ByteBuf {
        val context = context(connection)
        val compressed = context.compress(readableDirect(raw))
        return Unpooled.wrappedBuffer(compressed)
    }

    fun decompress(connection: Connection, compressed: ByteBuf, originalSize: Int): ByteBuf {
        val max = NotEnoughBandwidthConfig.get().maxPacketSizeByte()
        if (originalSize !in 1..max) {
            throw IllegalArgumentException("Aggregated packet size $originalSize is outside 1..$max")
        }
        val context = context(connection)
        return Unpooled.wrappedBuffer(context.decompress(readableDirect(compressed), originalSize))
    }

    /**
     * 把 [buf] 的可读字节复制到一块新的直接缓冲区。
     *
     * 复制后 position 为 0，limit 为可读字节数。zstd 只按这块缓冲区的 position 和 limit 取字节。
     */
    private fun readableDirect(buf: ByteBuf): ByteBuffer {
        val direct = ByteBuffer.allocateDirect(buf.readableBytes())
        buf.getBytes(buf.readerIndex(), direct)
        direct.flip()
        return direct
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
        private val compressCtx = if (reuse) newCompressCtx() else null
        private val decompressCtx = if (reuse) newDecompressCtx() else null

        fun compress(raw: ByteBuffer): ByteBuffer {
            val ctx = compressCtx
            if (ctx == null) {
                return newCompressCtx().use { it.compress(raw) }
            }
            return ctx.compress(raw)
        }

        fun decompress(compressed: ByteBuffer, originalSize: Int): ByteBuffer {
            val ctx = decompressCtx
            if (ctx == null) {
                return newDecompressCtx().use { decompress(it, compressed, originalSize) }
            }
            return decompress(ctx, compressed, originalSize)
        }

        override fun close() {
            compressCtx?.close()
            decompressCtx?.close()
        }

        private fun decompress(ctx: ZstdDecompressCtx, compressed: ByteBuffer, originalSize: Int): ByteBuffer {
            val destination = ByteBuffer.allocateDirect(originalSize)
            val size = ctx.decompress(destination, compressed)
            if (size != originalSize) {
                throw IllegalStateException("zstd decompressed $size bytes, expected $originalSize")
            }
            destination.flip()
            return destination
        }
    }

    private fun newCompressCtx(): ZstdCompressCtx {
        return ZstdCompressCtx().apply {
            setLevel(3)
            setContentSize(false)
            setMagicless(true)
            setWindowLog(NotEnoughBandwidthConfig.get().contextLevel())
        }
    }

    private fun newDecompressCtx(): ZstdDecompressCtx {
        return ZstdDecompressCtx().apply {
            setMagicless(true)
        }
    }
}
