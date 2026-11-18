package net.astrorbits.notenoughbandwidth.aggregation

import io.netty.buffer.Unpooled
import kotlin.jvm.JvmStatic
import io.netty.channel.ChannelFutureListener
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.astrorbits.notenoughbandwidth.api.DedupTable
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.astrorbits.notenoughbandwidth.network.Connections
import net.astrorbits.notenoughbandwidth.network.PlayPayloadSync
import net.astrorbits.notenoughbandwidth.runtime.NebScheduler
import net.astrorbits.notenoughbandwidth.stability.StabilityAggregate
import net.astrorbits.notenoughbandwidth.stat.TrafficStats
import net.astrorbits.notenoughbandwidth.zstd.ZstdContexts
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.network.Connection
import net.minecraft.network.ConnectionProtocol
import net.minecraft.network.PacketDecoder
import net.minecraft.network.PacketEncoder
import net.minecraft.network.PacketListener
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.protocol.BundlePacket
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import java.util.WeakHashMap

/**
 * 按连接把玩法阶段的包攒进 20ms 窗口，再打成一个 [PacketAggregationPayload]。
 *
 * 本地连接和玩法阶段以外的包不接管。公共黑名单、跳过事件里的包，以及 [NotEnoughBandwidthConfig.compatibleMode] 为 true 时用户黑名单里的包，会先刷出缓冲再原样发送。
 * [BundlePacket] 先拆开，再按子包逐个处理。
 */
object Aggregation {
    private val buffers = WeakHashMap<Connection, ArrayList<PendingPacket>>()
    private val bypass = ThreadLocal.withInitial { false }
    private val writing = ThreadLocal.withInitial { false }

    fun start() {
        NebScheduler.startFlush { flushAll() }
    }

    /** 玩法阶段收到聚合包后解开，交给这条连接的监听器处理。 */
    fun registerReceivers() {
        ServerPlayNetworking.registerGlobalReceiver(PacketAggregationPayload.TYPE) { payload, context ->
            val listener = context.player().connection
            // 子包在这条线程上同步分发，探针用这个标记判断自己是不是从聚合里解开的。
            StabilityAggregate.inside.set(true)
            try {
                payload.handle(Connections.of(listener), listener)
            } finally {
                StabilityAggregate.inside.set(false)
            }
        }
    }

    @JvmStatic
    fun bypassing(): Boolean = bypass.get()

    /**
     * @return 调用方应取消原版发送。
     */
    @JvmStatic
    fun offer(connection: Connection, packet: Packet<*>, listener: ChannelFutureListener?, flush: Boolean): Boolean {
        if (bypass.get()) {
            return false
        }
        if (connection.remoteAddress is io.netty.channel.local.LocalAddress) {
            return false
        }
        val packetListener = connection.packetListener ?: return false
        if (packetListener.protocol() != ConnectionProtocol.PLAY) {
            return false
        }
        NebScheduler.launch {
            accept(connection, packet, listener, flush)
        }
        return true
    }

    /**
     * 拆分器会再进一次编码。嵌套调用直接返回，避免同一段正文被再压一次。
     * 最外层仍正常写出，因为 Fabric 的拆分器用这次编码结果切包。
     */
    fun writeAggregate(payload: PacketAggregationPayload, buffer: RegistryFriendlyByteBuf) {
        if (writing.get()) {
            return
        }
        writing.set(true)
        try {
            payload.writeBody(buffer)
        } finally {
            writing.set(false)
        }
    }

    private fun accept(connection: Connection, packet: Packet<*>, listener: ChannelFutureListener?, flush: Boolean) {
        if (packet is BundlePacket<*>) {
            for (sub in packet.subPackets()) {
                accept(connection, sub, listener, flush)
            }
            return
        }
        val type = PacketBodies.typeOf(packet)
        if (NotEnoughBandwidthConfig.get().skips(type) || AggregationHooks.skips(type)) {
            flush(connection)
            sendRaw(connection, packet, listener, flush)
            return
        }
        buffers.getOrPut(connection) { ArrayList() }.add(PendingPacket(packet, type))
    }

    private fun flushAll() {
        val stale = buffers.keys.filter { !it.isConnected }
        for (connection in stale) {
            buffers.remove(connection)
        }
        for (connection in buffers.keys.toList()) {
            flush(connection)
        }
    }

    private fun flush(connection: Connection) {
        val pending = buffers[connection] ?: return
        if (pending.isEmpty() || !connection.isConnected) {
            if (!connection.isConnected) {
                buffers.remove(connection)
            }
            return
        }
        val protocol = outboundProtocol(connection)
        if (protocol == null) {
            NotEnoughBandwidthMain.LOGGER.error(
                "Failed to get PacketEncoder of connection {} {}.",
                connection.sending,
                connection.remoteAddress,
            )
            return
        }
        val packets = ArrayList(pending)
        pending.clear()
        val payload = PacketAggregationPayload(packets, protocol, connection)
        val packet = if (connection.sending == PacketFlow.CLIENTBOUND) {
            ClientboundCustomPayloadPacket(payload)
        } else {
            ServerboundCustomPayloadPacket(payload)
        }
        sendRaw(connection, packet, null, true)
    }

    private fun sendRaw(connection: Connection, packet: Packet<*>, listener: ChannelFutureListener?, flush: Boolean) {
        bypass.set(true)
        try {
            connection.send(packet, listener, flush)
        } finally {
            bypass.set(false)
        }
    }

    private fun outboundProtocol(connection: Connection): ProtocolInfo<*>? {
        for (entry in connection.channel.pipeline()) {
            val handler = entry.value
            if (handler is PacketEncoder<*>) {
                return handler.protocolInfo
            }
        }
        return null
    }

    fun inboundProtocol(connection: Connection): ProtocolInfo<*>? {
        for (entry in connection.channel.pipeline()) {
            val handler = entry.value
            if (handler is PacketDecoder<*>) {
                return handler.protocolInfo
            }
        }
        return null
    }
}

class PendingPacket(val packet: Packet<*>, val type: Identifier)

/**
 * 玩法阶段的聚合包 `notenoughbandwidth:packet_aggregation`。
 *
 * 开头是 boolean。为 true 时接着 VarInt 未压缩长度和 zstd 字节；为 false 时直接是未压缩的子包字节。未压缩长度达到 32 字节才压缩。
 * 每条子包是类型、VarInt 长度和正文。这条连接已有索引时，类型是 namespace id 和 path id 两个 VarInt；类型被跳过或不在索引里时改写完整标识。还没有索引时，类型一律写完整标识。
 * 已注册提取器的正文在长度之内做本次去重。
 *
 * 拆分器再次进入编码时直接返回，避免同一段正文被再压一次。
 */
class PacketAggregationPayload : CustomPacketPayload {
    private val pending: List<PendingPacket>?
    private val protocol: ProtocolInfo<*>?
    private val connection: Connection?
    private var inbound: RegistryFriendlyByteBuf? = null
    var bakedSize: Int = 0

    constructor(pending: List<PendingPacket>, protocol: ProtocolInfo<*>, connection: Connection) {
        this.pending = pending
        this.protocol = protocol
        this.connection = connection
    }

    private constructor(inbound: RegistryFriendlyByteBuf) {
        this.pending = null
        this.protocol = null
        this.connection = null
        this.inbound = inbound
    }

    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    fun writeBody(buffer: RegistryFriendlyByteBuf) {
        val pending = this.pending ?: return
        val protocol = this.protocol ?: return
        val connection = this.connection ?: return
        val raw = RegistryFriendlyByteBuf(Unpooled.buffer(), buffer.registryAccess())
        val table = DedupTable()
        try {
            for (packet in pending) {
                writeOne(raw, packet, protocol, connection, table)
            }
            val rawSize = raw.readableBytes()
            val compress = rawSize >= COMPRESS_THRESHOLD
            buffer.writeBoolean(compress)
            if (compress) {
                buffer.writeVarInt(rawSize)
                val compressed = ZstdContexts.compress(connection, raw)
                try {
                    logRatio(rawSize, compressed.readableBytes())
                    bakedSize = compressed.readableBytes()
                    buffer.writeBytes(compressed)
                } finally {
                    compressed.release()
                }
            } else {
                buffer.writeBytes(raw)
                bakedSize = rawSize
            }
            TrafficStats.outRaw(rawSize)
        } catch (exception: Exception) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to flush packets.", exception)
        } finally {
            raw.release()
        }
    }

    fun handle(connection: Connection, listener: PacketListener) {
        val data = inbound ?: return
        val protocol = Aggregation.inboundProtocol(connection)
        if (protocol == null) {
            data.release()
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle aggregated packets, inbound protocol is missing.")
            return
        }
        TrafficStats.inRaw(bakedSize - data.readableBytes())
        val raw = try {
            val compressed = data.readBoolean()
            if (compressed) {
                val size = data.readVarInt()
                RegistryFriendlyByteBuf(ZstdContexts.decompress(connection, data, size), data.registryAccess())
            } else {
                RegistryFriendlyByteBuf(data.retainedSlice(), data.registryAccess())
            }
        } catch (exception: Exception) {
            data.release()
            inbound = null
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to read aggregated packets.", exception)
            return
        }
        TrafficStats.inRaw(raw.readableBytes())
        val index = PlayPayloadSync.index(connection)
        val table = DedupTable()
        try {
            while (raw.isReadable) {
                val type = index?.read(raw) ?: raw.readIdentifier()
                val size = raw.readVarInt()
                val slice = RegistryFriendlyByteBuf(raw.readRetainedSlice(size), raw.registryAccess())
                try {
                    PacketBodies.handle(listener, protocol, type, slice, table)
                } finally {
                    slice.release()
                }
            }
        } finally {
            raw.release()
            data.release()
            inbound = null
        }
    }

    private fun writeOne(
        raw: RegistryFriendlyByteBuf,
        packet: PendingPacket,
        protocol: ProtocolInfo<*>,
        connection: Connection,
        table: DedupTable,
    ) {
        val body = RegistryFriendlyByteBuf(Unpooled.buffer(), raw.registryAccess())
        try {
            if (!PacketBodies.encode(body, protocol, connection.sending, packet.packet)) {
                return
            }
            val transformed = transform(packet.type, body, raw, table)
            try {
                val index = PlayPayloadSync.index(connection)
                if (index == null) {
                    raw.writeIdentifier(packet.type)
                } else {
                    index.write(packet.type, raw)
                }
                raw.writeVarInt(transformed.readableBytes())
                raw.writeBytes(transformed)
            } finally {
                transformed.release()
            }
        } finally {
            body.release()
        }
    }

    private fun transform(type: Identifier, body: RegistryFriendlyByteBuf, sample: RegistryFriendlyByteBuf, table: DedupTable): RegistryFriendlyByteBuf {
        val extractors = AggregationHooks.extractorsFor(type)
        if (extractors.isEmpty()) {
            val copy = RegistryFriendlyByteBuf(Unpooled.buffer(), sample.registryAccess())
            copy.writeBytes(body)
            return copy
        }
        var current = body
        var owned = false
        for (extractor in extractors) {
            val next = RegistryFriendlyByteBuf(Unpooled.buffer(), sample.registryAccess())
            extractor.encode(type, current, next, table)
            if (owned) {
                current.release()
            }
            current = next
            owned = true
        }
        return current
    }

    private fun logRatio(rawSize: Int, compressedSize: Int) {
        if (!NotEnoughBandwidthConfig.get().debugLog || rawSize == 0) {
            return
        }
        NotEnoughBandwidthMain.LOGGER.debug(
            "Packet aggregated and compressed: {} bytes -> {} bytes ( {}%)",
            rawSize,
            compressedSize,
            "%.2f".format(100f * compressedSize / rawSize),
        )
    }

    companion object {
        const val COMPRESS_THRESHOLD = 32
        val TYPE: CustomPacketPayload.Type<PacketAggregationPayload> =
            CustomPacketPayload.Type(NotEnoughBandwidthMain.id("packet_aggregation"))
        val CODEC: net.minecraft.network.codec.StreamCodec<RegistryFriendlyByteBuf, PacketAggregationPayload> =
            net.minecraft.network.codec.StreamCodec.of(
                { buf, value -> Aggregation.writeAggregate(value, buf) },
                { buf ->
                    val copy = RegistryFriendlyByteBuf(buf.readBytes(buf.readableBytes()), buf.registryAccess())
                    PacketAggregationPayload(copy)
            },
        )
    }
}
