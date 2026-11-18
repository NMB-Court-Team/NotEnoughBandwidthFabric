package net.astrorbits.notenoughbandwidth.aggregation

import io.netty.buffer.ByteBuf
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.astrorbits.notenoughbandwidth.api.DedupTable
import net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl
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
 * 原版包走 [IdDispatchCodec] 里该类型自己的 codec，不重复写包 id。
 * 自定义包走 [PayloadTypeRegistryImpl] 在玩法阶段登记的 codec。
 */
object PacketBodies {
    fun typeOf(packet: Packet<*>): Identifier {
        return when (packet) {
            is ServerboundCustomPayloadPacket -> packet.payload().type().id()
            is ClientboundCustomPayloadPacket -> packet.payload().type().id()
            else -> packet.type().id()
        }
    }

    fun encode(buf: RegistryFriendlyByteBuf, protocol: ProtocolInfo<*>, flow: PacketFlow, packet: Packet<*>): Boolean {
        val payload = payloadOf(packet)
        return if (payload == null) {
            encodeVanilla(buf, protocol, packet)
        } else {
            encodeCustom(buf, flow, payload)
        }
    }

    fun handle(
        listener: PacketListener,
        protocol: ProtocolInfo<*>,
        type: Identifier,
        body: RegistryFriendlyByteBuf,
        table: DedupTable,
    ) {
        val restored = restore(type, body, table)
        try {
            if (!handleVanilla(listener, protocol, type, restored)) {
                handleCustom(listener, protocol.flow(), type, restored)
            }
        } finally {
            if (restored !== body) {
                restored.release()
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
            val next = RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(), body.registryAccess())
            extractor.decode(type, current, next, table)
            if (current !== body) {
                current.release()
            }
            current = next
        }
        return current
    }

    @Suppress("UNCHECKED_CAST")
    private fun encodeVanilla(buf: ByteBuf, protocol: ProtocolInfo<*>, packet: Packet<*>): Boolean {
        val codec = protocol.codec() as IdDispatchCodec<ByteBuf, Packet<*>, PacketType<*>>
        val type = codec.typeGetter.apply(packet)
        if (!codec.toId.containsKey(type)) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped EncoderException: Sending unknown packet {}", type)
            return false
        }
        val entry = codec.byId[codec.toId.getInt(type)]
        val body = entry.serializer() as StreamCodec<ByteBuf, Packet<*>>
        return encodeCatching(type.id()) { body.encode(buf, packet) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun encodeCustom(buf: RegistryFriendlyByteBuf, flow: PacketFlow, payload: CustomPacketPayload): Boolean {
        val registry = if (flow == PacketFlow.CLIENTBOUND) {
            PayloadTypeRegistryImpl.CLIENTBOUND_PLAY
        } else {
            PayloadTypeRegistryImpl.SERVERBOUND_PLAY
        }
        val registered = registry.get(payload.type().id())
        if (registered == null) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to encode packet {}, failed to find a codec for it.", payload.type().id())
            return false
        }
        val body = registered.codec() as StreamCodec<RegistryFriendlyByteBuf, CustomPacketPayload>
        return encodeCatching(payload.type().id()) { body.encode(buf, payload) }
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

    @Suppress("UNCHECKED_CAST")
    private fun handleCustom(listener: PacketListener, flow: PacketFlow, type: Identifier, body: RegistryFriendlyByteBuf) {
        val registry = if (flow == PacketFlow.CLIENTBOUND) {
            PayloadTypeRegistryImpl.CLIENTBOUND_PLAY
        } else {
            PayloadTypeRegistryImpl.SERVERBOUND_PLAY
        }
        val registered = registry.get(type)
        if (registered == null) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle packet {}, failed to find a codec for it.", type)
            return
        }
        try {
            val payload = (registered.codec() as StreamCodec<RegistryFriendlyByteBuf, CustomPacketPayload>).decode(body)
            when (listener) {
                is ServerCommonPacketListener -> listener.handleCustomPayload(ServerboundCustomPayloadPacket(payload))
                is ClientCommonPacketListener -> listener.handleCustomPayload(ClientboundCustomPayloadPacket(payload))
                else -> NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle packet {}, listener {} cannot accept a custom payload.", type, listener)
            }
        } catch (exception: Exception) {
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to handle packet {}", type, exception)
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
            NotEnoughBandwidthMain.LOGGER.error("Skipped: Failed to encode packet {}", type, exception)
            return false
        }
    }
}
