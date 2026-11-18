package net.astrorbits.notenoughbandwidth.network

import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.astrorbits.notenoughbandwidth.index.PacketIndex
import net.astrorbits.notenoughbandwidth.zstd.ZstdContexts
import net.fabricmc.fabric.api.networking.v1.FabricServerConfigurationPacketListenerImpl
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationNetworking
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import net.minecraft.server.network.ConfigurationTask
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.function.Consumer

/**
 * 配置阶段交换双方已注册的玩法阶段自定义包标识。
 *
 * 交集按标识排序后和原版包一起建成 [PacketIndex]。
 * 对端没有本模组时，配置通道里没有这个包，连接在配置阶段断开。
 */
object PlayPayloadSync {
    val TYPE: CustomPacketPayload.Type<PlayPayloadListPayload> =
        CustomPacketPayload.Type(NotEnoughBandwidthMain.id("play_payloads"))
    private val TASK = ConfigurationTask.Type("notenoughbandwidth:play_payloads")
    private val indexes = Collections.synchronizedMap(WeakHashMap<Connection, PacketIndex>())
    private val pendingRemote = Collections.synchronizedMap(WeakHashMap<Connection, List<Identifier>>())
    private val taskStarted = Collections.synchronizedSet(HashSet<Connection>())
    private val taskFinished = Collections.synchronizedSet(HashSet<Connection>())
    private val packetTypesField: Field = PayloadTypeRegistryImpl::class.java.getDeclaredField("packetTypes").apply {
        isAccessible = true
    }

    fun registerCodecs() {
        val codec = PlayPayloadListPayload.CODEC
        PayloadTypeRegistry.serverboundConfiguration().register(TYPE, codec)
        PayloadTypeRegistry.clientboundConfiguration().register(TYPE, codec)
    }

    fun registerServer() {
        ServerConfigurationConnectionEvents.CONFIGURE.register { listener, _ ->
            AggregationHooks.snapshot()
            if (!ServerConfigurationNetworking.canSend(listener, TYPE)) {
                listener.disconnect(Component.translatable("notenoughbandwidth.connection.missing"))
                return@register
            }
            val connection = Connections.of(listener)
            (listener as FabricServerConfigurationPacketListenerImpl).addTask(IndexTask(connection))
        }
        ServerConfigurationNetworking.registerGlobalReceiver(TYPE) { payload, context ->
            val listener = context.packetListener()
            val connection = Connections.of(listener)
            pendingRemote[connection] = payload.ids
            install(connection, payload.ids)
            if (connection in taskStarted) {
                finishTask(connection, listener)
            }
        }
        ServerConfigurationConnectionEvents.DISCONNECT.register { listener, _ ->
            forget(Connections.of(listener))
        }
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            forget(Connections.of(handler))
        }
    }

    fun index(connection: Connection): PacketIndex? = indexes[connection]

    /** 用对端在配置阶段发来的玩法包标识安装这条连接的索引。 */
    fun install(connection: Connection, remote: List<Identifier>) {
        val local = localPlayIds()
        val remoteSet = remote.toSet()
        val custom = local.filter { it in remoteSet }.sortedWith(IDENTIFIER_ORDER)
        indexes[connection] = PacketIndex(PacketIndex.vanillaPackets(), custom, (local + remote).toSet())
    }

    private fun finishTask(connection: Connection, listener: ServerConfigurationPacketListenerImpl) {
        if (!taskFinished.add(connection)) {
            return
        }
        (listener as FabricServerConfigurationPacketListenerImpl).completeTask(TASK)
    }

    /** 连接断开时丢掉索引和这条连接上的 zstd 上下文。 */
    fun forget(connection: Connection) {
        indexes.remove(connection)
        pendingRemote.remove(connection)
        taskStarted.remove(connection)
        taskFinished.remove(connection)
        ZstdContexts.close(connection)
    }

    fun localPlayIds(): List<Identifier> {
        val ids = HashSet<Identifier>()
        for (registry in listOf(PayloadTypeRegistryImpl.CLIENTBOUND_PLAY, PayloadTypeRegistryImpl.SERVERBOUND_PLAY)) {
            @Suppress("UNCHECKED_CAST")
            val types = packetTypesField.get(registry) as Map<Identifier, *>
            ids.addAll(types.keys)
        }
        return ids.sortedWith(IDENTIFIER_ORDER)
    }

    private class IndexTask(private val connection: Connection) : ConfigurationTask {
        override fun start(sender: Consumer<Packet<*>>) {
            taskStarted.add(connection)
            sender.accept(ServerConfigurationNetworking.createClientboundPacket(PlayPayloadListPayload(localPlayIds())))
            if (connection in pendingRemote) {
                val listener = connection.packetListener
                if (listener is ServerConfigurationPacketListenerImpl) {
                    finishTask(connection, listener)
                }
            }
        }

        override fun type(): ConfigurationTask.Type = TASK
    }

    private val IDENTIFIER_ORDER = compareBy<Identifier>({ it.namespace }, { it.path })
}

/**
 * 配置阶段双方各自持有的玩法阶段自定义包标识。
 *
 * 字节顺序：VarInt 个数，然后每个标识按 [FriendlyByteBuf.writeIdentifier] 写出。
 */
class PlayPayloadListPayload(val ids: List<Identifier>) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<out CustomPacketPayload> = PlayPayloadSync.TYPE

    companion object {
        val CODEC: StreamCodec<FriendlyByteBuf, PlayPayloadListPayload> = StreamCodec.of(
            { buf, value ->
                buf.writeVarInt(value.ids.size)
                for (id in value.ids) {
                    buf.writeIdentifier(id)
                }
            },
            { buf ->
                val count = buf.readVarInt()
                val ids = ArrayList<Identifier>(count)
                repeat(count) {
                    ids.add(buf.readIdentifier())
                }
                PlayPayloadListPayload(ids)
            },
        )
    }
}
