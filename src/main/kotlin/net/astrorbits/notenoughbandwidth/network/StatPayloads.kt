package net.astrorbits.notenoughbandwidth.network

import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.aggregation.PacketAggregationPayload
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.astrorbits.notenoughbandwidth.stat.TrafficStats
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.server.permissions.Permissions
import java.util.function.IntSupplier

/**
 * 流量界面打开期间，客户端每 10 tick 发一次查询。服务端只有 [Permissions.COMMANDS_MODERATOR] 才回服务器侧流量。没有回应时界面下半保持「-」。
 *
 * 回应的字节顺序是四个 VarLong 和四个 Double：
 * 入站烘焙、入站原始、出站烘焙、出站原始，然后同样顺序的每秒速度。
 */
object StatPayloads {
    fun registerCodecs() {
        PayloadTypeRegistry.serverboundPlay().register(StatQueryPayload.TYPE, StatQueryPayload.CODEC)
        PayloadTypeRegistry.clientboundPlay().register(StatRespondPayload.TYPE, StatRespondPayload.CODEC)
        val maxSize = IntSupplier {
            NotEnoughBandwidthConfig.get().maxPacketSizeByte()
        }
        PayloadTypeRegistry.serverboundPlay().registerLarge(PacketAggregationPayload.TYPE, PacketAggregationPayload.CODEC, maxSize)
        PayloadTypeRegistry.clientboundPlay().registerLarge(PacketAggregationPayload.TYPE, PacketAggregationPayload.CODEC, maxSize)
    }

    fun registerServer() {
        ServerPlayNetworking.registerGlobalReceiver(StatQueryPayload.TYPE) { _, context ->
            val player = context.player()
            if (!player.permissions().hasPermission(Permissions.COMMANDS_MODERATOR)) {
                return@registerGlobalReceiver
            }
            val local = TrafficStats.local
            ServerPlayNetworking.send(
                player,
                StatRespondPayload(
                    local.inboundBytesBaked.get(),
                    local.inboundBytesRaw.get(),
                    local.outboundBytesBaked.get(),
                    local.outboundBytesRaw.get(),
                    local.inboundSpeedBaked.perSecond(),
                    local.inboundSpeedRaw.perSecond(),
                    local.outboundSpeedBaked.perSecond(),
                    local.outboundSpeedRaw.perSecond(),
                ),
            )
        }
    }
}

class StatQueryPayload : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        val TYPE: CustomPacketPayload.Type<StatQueryPayload> = CustomPacketPayload.Type(NotEnoughBandwidthMain.id("stat_query"))

        /** 查询包没有正文。任意实例都能编码，解码得到一个新实例。 */
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, StatQueryPayload> = StreamCodec.of(
            { _, _ -> },
            { _ -> StatQueryPayload() },
        )
    }
}

class StatRespondPayload(
    val inboundBytesBaked: Long,
    val inboundBytesRaw: Long,
    val outboundBytesBaked: Long,
    val outboundBytesRaw: Long,
    val inboundSpeedBaked: Double,
    val inboundSpeedRaw: Double,
    val outboundSpeedBaked: Double,
    val outboundSpeedRaw: Double,
) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    fun applyToClient() {
        TrafficStats.inboundBytesBakedServer = inboundBytesBaked
        TrafficStats.inboundBytesRawServer = inboundBytesRaw
        TrafficStats.outboundBytesBakedServer = outboundBytesBaked
        TrafficStats.outboundBytesRawServer = outboundBytesRaw
        TrafficStats.inboundSpeedBakedServer = inboundSpeedBaked
        TrafficStats.inboundSpeedRawServer = inboundSpeedRaw
        TrafficStats.outboundSpeedBakedServer = outboundSpeedBaked
        TrafficStats.outboundSpeedRawServer = outboundSpeedRaw
        TrafficStats.serverSnapshotReady = true
    }

    companion object {
        val TYPE: CustomPacketPayload.Type<StatRespondPayload> = CustomPacketPayload.Type(NotEnoughBandwidthMain.id("stat_respond"))
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, StatRespondPayload> = StreamCodec.of(
            { buf, value ->
                ByteBufCodecs.VAR_LONG.encode(buf, value.inboundBytesBaked)
                ByteBufCodecs.VAR_LONG.encode(buf, value.inboundBytesRaw)
                ByteBufCodecs.VAR_LONG.encode(buf, value.outboundBytesBaked)
                ByteBufCodecs.VAR_LONG.encode(buf, value.outboundBytesRaw)
                ByteBufCodecs.DOUBLE.encode(buf, value.inboundSpeedBaked)
                ByteBufCodecs.DOUBLE.encode(buf, value.inboundSpeedRaw)
                ByteBufCodecs.DOUBLE.encode(buf, value.outboundSpeedBaked)
                ByteBufCodecs.DOUBLE.encode(buf, value.outboundSpeedRaw)
            },
            { buf ->
                StatRespondPayload(
                    ByteBufCodecs.VAR_LONG.decode(buf),
                    ByteBufCodecs.VAR_LONG.decode(buf),
                    ByteBufCodecs.VAR_LONG.decode(buf),
                    ByteBufCodecs.VAR_LONG.decode(buf),
                    ByteBufCodecs.DOUBLE.decode(buf),
                    ByteBufCodecs.DOUBLE.decode(buf),
                    ByteBufCodecs.DOUBLE.decode(buf),
                    ByteBufCodecs.DOUBLE.decode(buf),
                )
            },
        )
    }
}
