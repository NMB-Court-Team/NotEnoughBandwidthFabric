package net.astrorbits.notenoughbandwidth.aggregation

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.astrorbits.notenoughbandwidth.api.DedupTable
import net.minecraft.network.PacketListener
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.IdDispatchCodec
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.PacketType
import net.minecraft.network.protocol.common.ClientCommonPacketListener
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.common.ServerCommonPacketListener
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier

/**
 * 把玩法阶段包的正文编进聚合缓冲，或从聚合缓冲还原后交回原版处理。
 *
 * 两类包都按玩法协议表里该类型自己的 serializer 编码。自定义包的 serializer 内部是原版
 * [CustomPacketPayload] 的 payload codec，只把 codec 挂进原版 payload codec 列表、没有登记到
 * Fabric 注册表的 payload 因此同样能编解码。
 *
 * 聚合包在外层单独写类型标识，所以自定义包只保留 payload 正文；正文首部由 codec 写下的
 * identifier 在编码后去掉、在解码前补回。
 */
object PacketBodies {
    fun typeOf(packet: Packet<*>): Identifier {
        return when (packet) {
            is ServerboundCustomPayloadPacket -> packet.payload().type().id()
            is ClientboundCustomPayloadPacket -> packet.payload().type().id()
            else -> packet.type().id()
        }
    }

    /**
     * 把一条玩法阶段包的正文写进 [buf]。
     *
     * @return 编码成功时返回 true；该包在协议表里没有对应 codec、编码抛异常、或自定义包写出的
     * identifier 与包里的标识不一致时返回 false，由调用方补发原包，正文不会再进聚合包。
     * 编码抛出 [IdDispatchCodec.DontDecorateException] 时原样抛出，不返回 false。
     */
    fun encode(buf: RegistryFriendlyByteBuf, protocol: ProtocolInfo<*>, packet: Packet<*>): Boolean {
        return if (payloadOf(packet) == null) {
            encodeVanilla(buf, protocol, packet)
        } else {
            encodeCustom(buf, protocol, packet)
        }
    }

    /**
     * 还原一条子包并交给 [listener] 处理。
     *
     * 这条子包在还原、解码或处理阶段抛出的 [Exception] 在本方法内记录后不再向外传播；[Error] 等
     * 非 [Exception] 的失败仍会抛出。
     *
     * @param type 聚合包写下的类型标识，原版包是包类型标识，自定义包是 payload 标识。
     * @param body 子包正文，读取位置在正文开头。
     * @param table 本次聚合包共用的去重表。
     */
    fun handle(
        listener: PacketListener,
        protocol: ProtocolInfo<*>,
        type: Identifier,
        body: RegistryFriendlyByteBuf,
        table: DedupTable,
    ) {
        var restored: RegistryFriendlyByteBuf? = null
        try {
            restored = restore(type, body, table)
            if (!handleVanilla(listener, protocol, type, restored)) {
                handleCustom(listener, protocol.flow(), type, restored)
            }
        } catch (exception: Exception) {
            // 子包正文是按长度切出的独立缓冲，失败不改变父缓冲的读取位置，丢弃这一条后同批其余子包照常处理。
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle packet {}", type, exception)
        } finally {
            val buffer = restored
            if (buffer != null && buffer !== body) {
                buffer.release()
            }
        }
    }

    private fun restore(type: Identifier, body: RegistryFriendlyByteBuf, table: DedupTable): RegistryFriendlyByteBuf {
        val extractors = AggregationHooks.extractorsFor(type)
        if (extractors.isEmpty()) {
            return body
        }
        var current = body
        for (extractor in extractors) {
            val next = RegistryFriendlyByteBuf(Unpooled.buffer(), body.registryAccess())
            extractor.decode(type, current, next, table)
            if (current !== body) {
                current.release()
            }
            current = next
        }
        return current
    }

    /**
     * 按协议表里该包类型的 serializer 写正文。包 id 由 [IdDispatchCodec] 写，这里不写。
     *
     * @return 编码成功时返回 true；协议表里没有该包类型或编码抛异常时返回 false，
     * 抛出的 [IdDispatchCodec.DontDecorateException] 原样抛出。
     */
    @Suppress("UNCHECKED_CAST")
    private fun encodeVanilla(buf: ByteBuf, protocol: ProtocolInfo<*>, packet: Packet<*>): Boolean {
        val codec = protocol.codec() as IdDispatchCodec<ByteBuf, Packet<*>, PacketType<*>>
        val type = codec.typeGetter.apply(packet)
        if (!codec.toId.containsKey(type)) {
            NotEnoughBandwidthMain.LOGGER.error("Failed to encode packet {}: the outbound protocol has no codec for it.", type)
            return false
        }
        val entry = codec.byId[codec.toId.getInt(type)]
        val body = entry.serializer() as StreamCodec<ByteBuf, Packet<*>>
        return encodeCatching(type.id()) { body.encode(buf, packet) }
    }

    /**
     * 按协议表里自定义包自己的 serializer 编码，再丢掉它写在开头的 identifier。
     *
     * 协议表的 serializer 内部调用原版 payload codec，未在 Fabric 注册表登记而只挂在
     * payload codec 列表里的 payload 也能编码。scratch 必须是 [RegistryFriendlyByteBuf]，
     * 需要注册表的 payload codec 会按这个类型取用。
     *
     * @return 编码成功时返回 true；协议表里没有自定义包类型、写出的 identifier 与包里的
     * payload 标识不一致时返回 false。其余编码失败与异常的取舍见 [encodeVanilla]。
     */
    private fun encodeCustom(buf: RegistryFriendlyByteBuf, protocol: ProtocolInfo<*>, packet: Packet<*>): Boolean {
        val scratch = RegistryFriendlyByteBuf(Unpooled.buffer(), buf.registryAccess())
        try {
            if (!encodeVanilla(scratch, protocol, packet)) {
                return false
            }
            val declared = scratch.readIdentifier()
            val expected = typeOf(packet)
            if (declared != expected) {
                NotEnoughBandwidthMain.LOGGER.error(
                    "Failed to encode packet {}: the codec wrote payload identifier {}.",
                    expected,
                    declared,
                )
                return false
            }
            buf.writeBytes(scratch)
            return true
        } finally {
            scratch.release()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleVanilla(listener: PacketListener, protocol: ProtocolInfo<*>, type: Identifier, body: ByteBuf): Boolean {
        val codec = protocol.codec() as IdDispatchCodec<ByteBuf, Packet<*>, PacketType<*>>
        var id = -1
        for (entry in codec.toId.object2IntEntrySet()) {
            val packetType = entry.key as PacketType<*>
            if (packetType.id() == type) {
                id = entry.intValue
                break
            }
        }
        if (id == -1) {
            return false
        }
        val serializer = codec.byId[id].serializer() as StreamCodec<ByteBuf, Packet<*>>
        dispatch(serializer.decode(body), listener)
        return true
    }

    /**
     * 补回 identifier 后按原版 payload codec 还原，再交回原版处理。
     *
     * 本端没有该标识的 codec 时，原版 payload codec 会还原成
     * [net.minecraft.network.protocol.common.custom.DiscardedPayload]，正文由它跳过，
     * 与直接收到同一条 payload 时的行为一致。
     *
     * @param flow 接收方向，决定按哪个方向的自定义包 codec 还原。
     */
    private fun handleCustom(listener: PacketListener, flow: PacketFlow, type: Identifier, body: RegistryFriendlyByteBuf) {
        val full = RegistryFriendlyByteBuf(Unpooled.buffer(), body.registryAccess())
        try {
            full.writeIdentifier(type)
            full.writeBytes(body)
            val packet = when (flow) {
                PacketFlow.CLIENTBOUND -> ClientboundCustomPayloadPacket.GAMEPLAY_STREAM_CODEC.decode(full)
                PacketFlow.SERVERBOUND -> ServerboundCustomPayloadPacket.STREAM_CODEC.decode(full)
            }
            if (full.isReadable) {
                NotEnoughBandwidthMain.LOGGER.warn(
                    "Custom payload {} has {} trailing bytes.",
                    type,
                    full.readableBytes(),
                )
            }
            when (packet) {
                is ClientboundCustomPayloadPacket if listener is ClientCommonPacketListener -> dispatch(packet, listener)
                is ServerboundCustomPayloadPacket if listener is ServerCommonPacketListener -> dispatch(packet, listener)
                else -> NotEnoughBandwidthMain.LOGGER.error(
                    "Skipped: Failed to handle packet {}, listener {} cannot accept a custom payload.",
                    type,
                    listener,
                )
            }
        } catch (exception: Exception) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle packet {}", type, exception)
        } finally {
            full.release()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun dispatch(packet: Packet<*>, listener: PacketListener) {
        (packet as Packet<PacketListener>).handle(listener)
    }

    private fun payloadOf(packet: Packet<*>): CustomPacketPayload? {
        return when (packet) {
            is ServerboundCustomPayloadPacket -> packet.payload()
            is ClientboundCustomPayloadPacket -> packet.payload()
            else -> null
        }
    }

    private fun encodeCatching(type: Identifier, encode: () -> Unit): Boolean {
        try {
            encode()
            return true
        } catch (exception: Exception) {
            if (exception is IdDispatchCodec.DontDecorateException) {
                throw exception
            }
            NotEnoughBandwidthMain.LOGGER.error("Failed to encode packet {}", type, exception)
            return false
        }
    }
}
