package net.astrorbits.notenoughbandwidth.index

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.PacketType
import net.minecraft.network.protocol.common.CommonPacketTypes
import net.minecraft.network.protocol.configuration.ConfigurationPacketTypes
import net.minecraft.network.protocol.cookie.CookiePacketTypes
import net.minecraft.network.protocol.game.GamePacketTypes
import net.minecraft.network.protocol.handshake.HandshakePacketTypes
import net.minecraft.network.protocol.login.LoginPacketTypes
import net.minecraft.network.protocol.ping.PingPacketTypes
import net.minecraft.network.protocol.status.StatusPacketTypes
import net.minecraft.resources.Identifier
import java.lang.reflect.Modifier

/**
 * 一条连接上的紧凑包头索引。
 *
 * 子包类型能索引时写成 namespace id 和 path id 两个 VarInt。namespace id 从 1 开始，0 留给保留名 `ILLEGAL`。path id 从 0 开始。
 * 公共黑名单里的类型、兼容模式开启时用户黑名单里的类型，以及不在这张表里的类型，仍写完整的 [Identifier]。
 * 原版包来自各个 `*PacketTypes` 的静态字段，按标识排序。
 * 自定义包是配置阶段双方列表的交集，同样排序，排在原版包后面。
 * 两端用同一份列表建表，所以同一个标识得到同一对 id。
 */
class PacketIndex(vanilla: List<Identifier>, custom: List<Identifier>, knownFullIds: Set<Identifier>) {
    private val namespaces = ArrayList<String>()
    private val paths = ArrayList<ArrayList<String>>()
    private val namespaceIds = Object2IntOpenHashMap<String>().apply { defaultReturnValue(-1) }
    private val pathIds = Int2ObjectOpenHashMap<Object2IntOpenHashMap<String>>()
    private val readableNames = validPackets + knownFullIds.map { it.toString() }

    init {
        namespaces.add(RESERVED_NAMESPACE)
        paths.add(ArrayList())
        for (identifier in vanilla) {
            add(identifier)
        }
        for (identifier in custom) {
            add(identifier)
        }
        if (namespaces.size > MAX_IDS || paths.any { it.size > MAX_IDS }) {
            throw IllegalStateException("There are too many namespaces and/or paths (max $MAX_IDS each).")
        }
    }

    /**
     * 这条类型能否写进聚合包：能查表，或对端认得它的完整标识。
     *
     * 两者都不成立时只能写完整标识，而对端靠标识名分辨完整标识和两个查表 id，所以这类类型不能进聚合包。
     */
    fun canEncode(type: Identifier): Boolean = contains(type) || type.toString() in readableNames

    fun write(type: Identifier, buf: FriendlyByteBuf) {
        if (NotEnoughBandwidthConfig.get().skips(type) || !contains(type)) {
            buf.writeIdentifier(type)
            return
        }
        buf.writeVarInt(namespaceIds.getInt(type.namespace))
        buf.writeVarInt(pathIds.get(namespaceIds.getInt(type.namespace)).getInt(type.path))
    }

    fun read(buf: FriendlyByteBuf): Identifier {
        val seen = buf.readerIndex()
        val fullName = peekIdentifier(buf)
        if (fullName != null && fullName in readableNames) {
            return buf.readIdentifier()
        }
        val namespace = buf.readVarInt()
        val path = buf.readVarInt()
        val pathsInNamespace = paths.getOrNull(namespace)
        if (pathsInNamespace != null && path in pathsInNamespace.indices) {
            return Identifier.fromNamespaceAndPath(namespaces[namespace], pathsInNamespace[path])
        }
        // 完整标识不在已知名字里时，长度 VarInt 会被当成 namespace id。越界就回到完整标识。
        buf.readerIndex(seen)
        return buf.readIdentifier()
    }

    private fun peekIdentifier(buf: FriendlyByteBuf): String? {
        val seen = buf.readerIndex()
        return try {
            FriendlyByteBuf(buf.slice()).readIdentifier().toString()
        } catch (_: Exception) {
            null
        } finally {
            buf.readerIndex(seen)
        }
    }

    private fun contains(type: Identifier): Boolean {
        val namespace = namespaceIds.getInt(type.namespace)
        if (namespace == -1) {
            return false
        }
        return pathIds.get(namespace).containsKey(type.path)
    }

    private fun add(identifier: Identifier) {
        var namespace = namespaceIds.getInt(identifier.namespace)
        if (namespace == -1) {
            namespace = namespaces.size
            namespaceIds.put(identifier.namespace, namespace)
            namespaces.add(identifier.namespace)
            paths.add(ArrayList())
            pathIds.put(namespace, Object2IntOpenHashMap<String>().apply { defaultReturnValue(-1) })
        }
        val pathMap = pathIds.get(namespace)
        if (pathMap.containsKey(identifier.path)) {
            return
        }
        pathMap.put(identifier.path, pathMap.size)
        paths[namespace].add(identifier.path)
    }

    companion object {
        private const val RESERVED_NAMESPACE = "ILLEGAL"
        private const val MAX_IDS = 4096

        // 这张表在 validPackets 和 vanillaPackets 初始化时被读取，因此排在这两个集合之前。
        private val PACKET_TYPE_CLASSES = listOf(
            GamePacketTypes::class.java,
            CommonPacketTypes::class.java,
            ConfigurationPacketTypes::class.java,
            LoginPacketTypes::class.java,
            HandshakePacketTypes::class.java,
            StatusPacketTypes::class.java,
            PingPacketTypes::class.java,
            CookiePacketTypes::class.java,
        )
        private val validPackets: Set<String> = collectValidPackets()
        private val vanillaPackets: List<Identifier> = collectVanillaPackets()

        fun vanillaPackets(): List<Identifier> = vanillaPackets

        private fun collectVanillaPackets(): List<Identifier> {
            return PACKET_TYPE_CLASSES
                .flatMap { identifiersIn(it) }
                .distinct()
                .sortedWith(compareBy({ it.namespace }, { it.path }))
        }

        private fun collectValidPackets(): Set<String> {
            return PACKET_TYPE_CLASSES.flatMap { identifiersIn(it) }.map { it.toString() }.toSet()
        }

        private fun identifiersIn(type: Class<*>): List<Identifier> {
            val found = ArrayList<Identifier>()
            for (field in type.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) || !PacketType::class.java.isAssignableFrom(field.type)) {
                    continue
                }
                field.isAccessible = true
                val value = field.get(null) as? PacketType<*> ?: continue
                found.add(value.id())
            }
            return found
        }

        init {
            NotEnoughBandwidthMain.LOGGER.debug("Collected {} vanilla packet types for the compact header.", vanillaPackets.size)
        }
    }
}
