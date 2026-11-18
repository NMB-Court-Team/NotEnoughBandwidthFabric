package net.astrorbits.notenoughbandwidth.stability

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.api.DedupExtractor
import net.astrorbits.notenoughbandwidth.api.DedupTable
import net.astrorbits.notenoughbandwidth.api.NotEnoughBandwidthEvents
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.VarInt
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload

/**
 * 稳定性测试的三个玩法包。
 *
 * [StabilityProbePayload] 会进入聚合，并且正文里序号之后的字节交给 [DedupTable]。
 * [StabilityDirectPayload] 和 [StabilityReportPayload] 在初始化时登记为永不聚合。
 * 两端都要在配置阶段快照之前完成登记。
 * [START] 是 -1，[FINISH] 是 -2。正文长度小于 0 或超过 [MAX_BLOB]（2_000_000 字节）时，读取抛出 IllegalStateException。
 */
object StabilityPayloads {
    const val START = -1
    const val FINISH = -2
    const val MAX_BLOB = 2_000_000

    fun registerCodecs() {
        PayloadTypeRegistry.clientboundPlay().register(StabilityProbePayload.TYPE, StabilityProbePayload.CODEC)
        PayloadTypeRegistry.clientboundPlay().register(StabilityDirectPayload.TYPE, StabilityDirectPayload.CODEC)
        PayloadTypeRegistry.serverboundPlay().register(StabilityReportPayload.TYPE, StabilityReportPayload.CODEC)
    }

    fun registerHooks() {
        NotEnoughBandwidthEvents.SKIP_AGGREGATION.register { types ->
            types.add(StabilityDirectPayload.TYPE.id())
            types.add(StabilityReportPayload.TYPE.id())
        }
        NotEnoughBandwidthEvents.REGISTER_DEDUP_EXTRACTOR.register { registry ->
            registry.add(
                DedupExtractor(
                    NotEnoughBandwidthMain.id("stability_probe_blob"),
                    setOf(StabilityProbePayload.TYPE.id()),
                    { _, raw, out, table -> encodeProbe(raw, out, table) },
                    { _, encoded, out, table -> decodeProbe(encoded, out, table) },
                ),
            )
        }
    }

    /**
     * 保留序号，只把后面的长度前缀和字节交给去重表。
     *
     * 缓冲里的顺序是 8 字节 session、VarInt 序号，然后才是被去重的那段。
     */
    fun encodeProbe(raw: ByteBuf, out: ByteBuf, table: DedupTable) {
        out.writeLong(raw.readLong())
        VarInt.write(out, VarInt.read(raw))
        val rest = ByteArray(raw.readableBytes())
        raw.readBytes(rest)
        table.write(out, rest)
    }

    /**
     * [encodeProbe] 的反向操作。
     *
     * 去重单元是一个 VarInt 长度和紧跟的那么多字节。读回调按这个长度取走单元，再交回同样的长度前缀和字节，接到序号后面。
     */
    fun decodeProbe(encoded: ByteBuf, out: ByteBuf, table: DedupTable) {
        out.writeLong(encoded.readLong())
        VarInt.write(out, VarInt.read(encoded))
        val rest = table.read(encoded) { buf ->
            val size = VarInt.read(buf)
            val payload = ByteArray(size)
            buf.readBytes(payload)
            framed(payload)
        }
        out.writeBytes(rest)
    }

    private fun framed(payload: ByteArray): ByteArray {
        val buffer = Unpooled.buffer()
        try {
            VarInt.write(buffer, payload.size)
            buffer.writeBytes(payload)
            val stored = ByteArray(buffer.readableBytes())
            buffer.readBytes(stored)
            return stored
        } finally {
            buffer.release()
        }
    }
}

/**
 * 会被聚合的探针。
 *
 * 字节顺序：8 字节 session、VarInt 序号、VarInt 长度、正文。序号从 0 递增。
 */
class StabilityProbePayload(val session: Long, val sequence: Int, val blob: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        val TYPE: CustomPacketPayload.Type<StabilityProbePayload> =
            CustomPacketPayload.Type(NotEnoughBandwidthMain.id("stability_probe"))
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, StabilityProbePayload> = StreamCodec.of(::write, ::read)

        private fun write(buf: RegistryFriendlyByteBuf, value: StabilityProbePayload) {
            buf.writeLong(value.session)
            buf.writeVarInt(value.sequence)
            buf.writeVarInt(value.blob.size)
            buf.writeBytes(value.blob)
        }

        private fun read(buf: RegistryFriendlyByteBuf): StabilityProbePayload {
            val session = buf.readLong()
            val sequence = buf.readVarInt()
            val size = buf.readVarInt()
            if (size < 0 || size > StabilityPayloads.MAX_BLOB) {
                throw IllegalStateException("Stability probe blob is $size bytes")
            }
            val blob = ByteArray(size)
            buf.readBytes(blob)
            return StabilityProbePayload(session, sequence, blob)
        }
    }
}

/**
 * 不进入聚合的直通包。
 *
 * 序号 [StabilityPayloads.START] 开始一轮，[StabilityPayloads.FINISH] 要求客户端回报告。
 * 大于等于 0 的序号是直通正文，字节顺序与探针相同。
 */
class StabilityDirectPayload(val session: Long, val sequence: Int, val blob: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        val TYPE: CustomPacketPayload.Type<StabilityDirectPayload> =
            CustomPacketPayload.Type(NotEnoughBandwidthMain.id("stability_direct"))
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, StabilityDirectPayload> = StreamCodec.of(::write, ::read)

        private fun write(buf: RegistryFriendlyByteBuf, value: StabilityDirectPayload) {
            buf.writeLong(value.session)
            buf.writeVarInt(value.sequence)
            buf.writeVarInt(value.blob.size)
            buf.writeBytes(value.blob)
        }

        private fun read(buf: RegistryFriendlyByteBuf): StabilityDirectPayload {
            val session = buf.readLong()
            val sequence = buf.readVarInt()
            val size = buf.readVarInt()
            if (size < 0 || size > StabilityPayloads.MAX_BLOB) {
                throw IllegalStateException("Stability direct blob is $size bytes")
            }
            val blob = ByteArray(size)
            buf.readBytes(blob)
            return StabilityDirectPayload(session, sequence, blob)
        }
    }
}

/**
 * 客户端在收到 [StabilityPayloads.FINISH] 后交给服务器的计数。
 *
 * 字节顺序：8 字节 session，然后 8 个 VarInt：探针数、探针序号不是下一期待值的次数、探针正文不符数、探针未走聚合数、
 * 直通数、直通序号不是下一期待值的次数、直通正文不符数、直通被聚合数。
 */
class StabilityReportPayload(
    val session: Long,
    val probes: Int,
    val probeGaps: Int,
    val probeMismatches: Int,
    val probeOutside: Int,
    val directs: Int,
    val directGaps: Int,
    val directMismatches: Int,
    val directInside: Int,
) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = TYPE

    companion object {
        val TYPE: CustomPacketPayload.Type<StabilityReportPayload> =
            CustomPacketPayload.Type(NotEnoughBandwidthMain.id("stability_report"))
        val CODEC: StreamCodec<RegistryFriendlyByteBuf, StabilityReportPayload> = StreamCodec.of(::write, ::read)

        private fun write(buf: RegistryFriendlyByteBuf, value: StabilityReportPayload) {
            buf.writeLong(value.session)
            buf.writeVarInt(value.probes)
            buf.writeVarInt(value.probeGaps)
            buf.writeVarInt(value.probeMismatches)
            buf.writeVarInt(value.probeOutside)
            buf.writeVarInt(value.directs)
            buf.writeVarInt(value.directGaps)
            buf.writeVarInt(value.directMismatches)
            buf.writeVarInt(value.directInside)
        }

        private fun read(buf: RegistryFriendlyByteBuf): StabilityReportPayload {
            return StabilityReportPayload(
                buf.readLong(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
            )
        }
    }
}
