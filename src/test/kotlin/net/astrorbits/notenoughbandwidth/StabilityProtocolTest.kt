package net.astrorbits.notenoughbandwidth

import io.netty.buffer.Unpooled
import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.astrorbits.notenoughbandwidth.api.DedupExtractor
import net.astrorbits.notenoughbandwidth.api.DedupTable
import net.astrorbits.notenoughbandwidth.api.NotEnoughBandwidthEvents
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.astrorbits.notenoughbandwidth.index.PacketIndex
import net.astrorbits.notenoughbandwidth.stability.StabilityPayloads
import net.astrorbits.notenoughbandwidth.stability.StabilityPatterns
import net.astrorbits.notenoughbandwidth.zstd.ZstdContexts
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.resources.Identifier
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 不启动游戏窗口的协议测试。
 *
 * 覆盖紧凑包头往返、完整标识回退、去重表、探针去重、图案长度、配置夹取、黑名单直通、注册快照冻结，以及一条未连接的 [Connection] 上的 zstd 往返。
 */
class StabilityProtocolTest {
    @Test
    fun compactHeaderRoundTrip() {
        val first = Identifier.fromNamespaceAndPath("notenoughbandwidth", "stability_probe")
        val second = Identifier.fromNamespaceAndPath("notenoughbandwidth", "stability_direct")
        val index = PacketIndex(emptyList(), listOf(first, second), emptySet())
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        index.write(first, buffer)
        index.write(second, buffer)
        assertTrue(buffer.readableBytes() < first.toString().length)
        assertEquals(first, index.read(buffer))
        assertEquals(second, index.read(buffer))
        buffer.release()
    }

    @Test
    fun blacklistAndUnknownStayFullIdentifiers() {
        val login = Identifier.fromNamespaceAndPath("minecraft", "login")
        val unknown = Identifier.fromNamespaceAndPath("example", "unknown")
        val index = PacketIndex(emptyList(), emptyList(), setOf(login, unknown))
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        index.write(login, buffer)
        index.write(unknown, buffer)
        assertEquals(login, index.read(buffer))
        assertEquals(unknown, index.read(buffer))
        buffer.release()
    }

    @Test
    fun dedupTableRepeatsTheSameBytes() {
        val table = DedupTable()
        val out = Unpooled.buffer()
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(9)
        writeFramed(table, out, first)
        writeFramed(table, out, first)
        writeFramed(table, out, second)
        val reader = DedupTable()
        assertArrayEquals(first, readFramed(reader, out))
        assertArrayEquals(first, readFramed(reader, out))
        assertArrayEquals(second, readFramed(reader, out))
        out.release()
    }

    @Test
    fun dedupTableRejectsABadMarkerAndAMissingId() {
        val bad = Unpooled.buffer().writeByte(9)
        assertThrows(IllegalStateException::class.java) {
            DedupTable().read(bad) { buf ->
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                bytes
            }
        }
        bad.release()
        val missing = Unpooled.buffer()
        missing.writeByte(1)
        net.minecraft.network.VarInt.write(missing, 3)
        assertThrows(IndexOutOfBoundsException::class.java) {
            DedupTable().read(missing) { buf ->
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                bytes
            }
        }
        missing.release()
    }

    @Test
    fun probeExtractorRestoresRepeatedBlobs() {
        val encoded = Unpooled.buffer()
        encodeProbe(encoded, 7L, 1, byteArrayOf(4, 4, 4))
        encodeProbe(encoded, 7L, 2, byteArrayOf(4, 4, 4))
        val reader = DedupTable()
        val decoded = Unpooled.buffer()
        decodeProbe(reader, encoded, decoded)
        decodeProbe(reader, encoded, decoded)
        val restored = FriendlyByteBuf(decoded)
        assertEquals(7L, restored.readLong())
        assertEquals(1, restored.readVarInt())
        assertEquals(3, restored.readVarInt())
        val first = ByteArray(3)
        restored.readBytes(first)
        assertArrayEquals(byteArrayOf(4, 4, 4), first)
        assertEquals(7L, restored.readLong())
        assertEquals(2, restored.readVarInt())
        assertEquals(3, restored.readVarInt())
        val second = ByteArray(3)
        restored.readBytes(second)
        assertArrayEquals(byteArrayOf(4, 4, 4), second)
        encoded.release()
        decoded.release()
    }

    @Test
    fun patternsAreStableAndTheLargeOneIsIncompressibleSized() {
        assertEquals(StabilityPatterns.LARGE_BYTES, StabilityPatterns.probe(0).size)
        assertArrayEquals(StabilityPatterns.probe(1000), StabilityPatterns.probe(1000))
        assertArrayEquals(StabilityPatterns.probe(1), StabilityPatterns.probe(6))
        assertEquals(16, StabilityPatterns.direct(3).size)
    }

    @Test
    fun configClampsSizeAndWindowAndAlwaysSkipsBothLists() {
        assertEquals(2 * 1024 * 1024, NotEnoughBandwidthConfig().apply { maxPacketSize = "2MB" }.maxPacketSizeByte())
        assertEquals(2 * 1024 * 1024, NotEnoughBandwidthConfig().apply { maxPacketSize = "1MB" }.maxPacketSizeByte())
        assertEquals(64 * 1024 * 1024, NotEnoughBandwidthConfig().apply { maxPacketSize = "80MB" }.maxPacketSizeByte())
        assertEquals(21, NotEnoughBandwidthConfig().apply { contextLevel = 3 }.contextLevel())
        assertEquals(25, NotEnoughBandwidthConfig().apply { contextLevel = 99 }.contextLevel())
        val config = NotEnoughBandwidthConfig.get()
        val blocked = Identifier.fromNamespaceAndPath("example", "blocked")
        val previous = HashSet(config.blackList)
        try {
            config.blackList.add(blocked.toString())
            assertTrue(config.skips(Identifier.fromNamespaceAndPath("minecraft", "login")))
            assertTrue(config.skips(blocked))
            config.blackList.remove(blocked.toString())
            assertFalse(config.skips(blocked))
        } finally {
            config.blackList.clear()
            config.blackList.addAll(previous)
        }
        // 给代理留的两类包在公共黑名单里，不依赖配置文件。
        assertTrue(config.skips(Identifier.fromNamespaceAndPath("minecraft", "disconnect")))
        assertTrue(config.skips(Identifier.fromNamespaceAndPath("minecraft", "keep_alive")))
    }

    @Test
    fun hooksFreezeTheFirstRegistration() {
        val kept = Identifier.fromNamespaceAndPath("notenoughbandwidth", "kept")
        val dropped = Identifier.fromNamespaceAndPath("notenoughbandwidth", "dropped")
        val packet = Identifier.fromNamespaceAndPath("notenoughbandwidth", "sample")
        val skip = Identifier.fromNamespaceAndPath("notenoughbandwidth", "skip_me")
        assertFalse(AggregationHooks.skips(skip))
        assertTrue(AggregationHooks.extractorsFor(packet).isEmpty())
        NotEnoughBandwidthEvents.SKIP_AGGREGATION.register { it.add(skip) }
        NotEnoughBandwidthEvents.REGISTER_DEDUP_EXTRACTOR.register { registry ->
            registry.add(extractor(kept, packet))
            registry.add(extractor(kept, packet))
            registry.add(extractor(dropped, packet))
        }
        AggregationHooks.snapshot()
        NotEnoughBandwidthEvents.SKIP_AGGREGATION.register { it.add(Identifier.fromNamespaceAndPath("notenoughbandwidth", "later")) }
        AggregationHooks.snapshot()
        assertTrue(AggregationHooks.skips(skip))
        assertFalse(AggregationHooks.skips(Identifier.fromNamespaceAndPath("notenoughbandwidth", "later")))
        val ids = AggregationHooks.extractorsFor(packet).map { it.id }
        assertEquals(listOf(dropped, kept), ids)
    }

    @Test
    fun zstdRoundTripOnAConnection() {
        val connection = Connection(PacketFlow.CLIENTBOUND)
        val rawBytes = ByteArray(200) { it.toByte() }
        val raw = Unpooled.wrappedBuffer(rawBytes)
        val compressed = ZstdContexts.compress(connection, raw)
        try {
            val restored = ZstdContexts.decompress(connection, compressed, rawBytes.size)
            try {
                val back = ByteArray(restored.readableBytes())
                restored.readBytes(back)
                assertArrayEquals(rawBytes, back)
            } finally {
                restored.release()
            }
        } finally {
            compressed.release()
            raw.release()
            ZstdContexts.close(connection)
        }
    }

    private val probeTable = DedupTable()

    private fun encodeProbe(out: io.netty.buffer.ByteBuf, session: Long, sequence: Int, blob: ByteArray) {
        val raw = Unpooled.buffer()
        raw.writeLong(session)
        net.minecraft.network.VarInt.write(raw, sequence)
        net.minecraft.network.VarInt.write(raw, blob.size)
        raw.writeBytes(blob)
        StabilityPayloads.encodeProbe(raw, out, probeTable)
        raw.release()
    }

    private fun decodeProbe(reader: DedupTable, encoded: io.netty.buffer.ByteBuf, out: io.netty.buffer.ByteBuf) {
        StabilityPayloads.decodeProbe(encoded, out, reader)
    }

    private fun writeFramed(table: DedupTable, out: io.netty.buffer.ByteBuf, bytes: ByteArray) {
        table.write(out, frame(bytes))
    }

    private fun readFramed(table: DedupTable, input: io.netty.buffer.ByteBuf): ByteArray {
        val stored = table.read(input) { buf ->
            val size = net.minecraft.network.VarInt.read(buf)
            val payload = ByteArray(size)
            buf.readBytes(payload)
            frame(payload)
        }
        val framed = Unpooled.wrappedBuffer(stored)
        try {
            val size = net.minecraft.network.VarInt.read(framed)
            val payload = ByteArray(size)
            framed.readBytes(payload)
            return payload
        } finally {
            framed.release()
        }
    }

    private fun frame(bytes: ByteArray): ByteArray {
        val buffer = Unpooled.buffer()
        try {
            net.minecraft.network.VarInt.write(buffer, bytes.size)
            buffer.writeBytes(bytes)
            val stored = ByteArray(buffer.readableBytes())
            buffer.readBytes(stored)
            return stored
        } finally {
            buffer.release()
        }
    }

    private fun extractor(id: Identifier, packet: Identifier): DedupExtractor {
        return DedupExtractor(id, setOf(packet), { _, _, _, _ -> }, { _, _, _, _ -> })
    }
}
