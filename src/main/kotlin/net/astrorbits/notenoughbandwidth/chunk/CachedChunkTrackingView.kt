package net.astrorbits.notenoughbandwidth.chunk

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap
import kotlin.jvm.JvmStatic
import it.unimi.dsi.fastutil.longs.Long2LongMaps
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket
import net.minecraft.server.level.ChunkTrackingView
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.TicketStorage
import java.util.concurrent.TimeUnit

/**
 * 视距外、距离内的区块延迟卸载。
 *
 * 玩家还在 [NotEnoughBandwidthConfig.dccDistance] 的切比雪夫距离内、
 * 且停留时间少于 [NotEnoughBandwidthConfig.dccTimeout] 秒时，区块留在追踪视图里。
 * 停留时间达到超时的区块会被删掉。数量达到 [NotEnoughBandwidthConfig.dccSizeLimit] 时，还会从最旧的未超时区块开始删，直到数量低于上限。
 */
class CachedChunkTrackingView(private var major: ChunkTrackingView.Positioned) : ChunkTrackingView {
    private val cache = Long2LongLinkedOpenHashMap().apply { defaultReturnValue(NO_CACHE) }

    override fun contains(x: Int, z: Int, includeNeighbors: Boolean): Boolean {
        return major.contains(x, z, includeNeighbors) || cache.containsKey(ChunkPos.pack(x, z))
    }

    override fun forEach(consumer: java.util.function.Consumer<ChunkPos>) {
        major.forEach(consumer)
        val keys = cache.long2LongEntrySet().iterator()
        while (keys.hasNext()) {
            consumer.accept(ChunkPos.unpack(keys.next().longKey))
        }
    }

    private fun tick(player: ServerPlayer, next: ChunkTrackingView.Positioned, hooks: Hooks) {
        val now = System.currentTimeMillis()
        val config = NotEnoughBandwidthConfig.get()
        val timeoutMs = TimeUnit.SECONDS.toMillis(config.dccTimeout.toLong())
        if (major != next) {
            ChunkTrackingView.difference(
                major,
                next,
                { chunkPos ->
                    if (cache.remove(chunkPos.pack()) == NO_CACHE) {
                        hooks.start(chunkPos)
                        NotEnoughBandwidthMain.LOGGER.trace("Cache miss at {} in {}'s chunk cache.", chunkPos, player.scoreboardName)
                    } else {
                        NotEnoughBandwidthMain.LOGGER.trace("Cache hit at {} in {}'s chunk cache.", chunkPos, player.scoreboardName)
                    }
                },
                { chunkPos ->
                    if (next.center().getChessboardDistance(chunkPos) <= config.dccDistance) {
                        hooks.ticket(player.chunkPosition(), config.dccTimeout * 20)
                        cache.put(chunkPos.pack(), now)
                    }
                },
            )
            enumerate { pos, _ ->
                if (next.center().getChessboardDistance(ChunkPos.getX(pos), ChunkPos.getZ(pos)) > config.dccDistance) {
                    val chunkPos = ChunkPos.unpack(pos)
                    hooks.stop(chunkPos)
                    NotEnoughBandwidthMain.LOGGER.trace("Remove {} from {}'s chunk cache: too far away.", chunkPos, player.scoreboardName)
                    CacheAction.REMOVE
                } else {
                    CacheAction.CONTINUE
                }
            }
        }
        enumerate { pos, time ->
            val expired = time <= now - timeoutMs
            if (expired || cache.size >= config.dccSizeLimit) {
                val chunkPos = ChunkPos.unpack(pos)
                hooks.stop(chunkPos)
                NotEnoughBandwidthMain.LOGGER.trace(
                    "Remove {} from {}'s chunk cache: {}",
                    chunkPos,
                    player.scoreboardName,
                    if (expired) "timeout" else "buffer is full",
                )
                CacheAction.REMOVE
            } else {
                CacheAction.STOP
            }
        }
        major = next
    }

    private fun enumerate(consumer: (Long, Long) -> CacheAction) {
        val iterator = Long2LongMaps.fastIterator(cache)
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val action = consumer(entry.longKey, entry.longValue)
            if (action == CacheAction.REMOVE) {
                iterator.remove()
            }
            if (action == CacheAction.STOP) {
                return
            }
        }
    }

    /** 区块追踪视图要加载、卸载或续票时回调。回调发生在服务端主线程。 */
    interface Hooks {
        fun start(pos: ChunkPos)
        fun stop(pos: ChunkPos)
        fun ticket(pos: ChunkPos, ticks: Int)
    }

    private enum class CacheAction {
        CONTINUE,
        REMOVE,
        STOP,
    }

    companion object {
        private const val NO_CACHE = -1L
        private var ticketType: TicketType? = null

        @JvmStatic
        fun update(player: ServerPlayer, playerViewDistance: Int, hooks: Hooks) {
            val current = player.chunkTrackingView
            val playerChunk = player.chunkPosition()
            val last = when (current) {
                is CachedChunkTrackingView -> current.major
                is ChunkTrackingView.Positioned -> current
                else -> null
            }
            val next = if (last == null || last.center() != playerChunk || last.viewDistance() != playerViewDistance) {
                player.connection.send(ClientboundSetChunkCacheCenterPacket(playerChunk.x, playerChunk.z))
                ChunkTrackingView.Positioned(playerChunk, playerViewDistance)
            } else {
                null
            }
            if (current is CachedChunkTrackingView) {
                current.tick(player, next ?: current.major, hooks)
            } else if (next != null) {
                val cached = CachedChunkTrackingView(next)
                ChunkTrackingView.difference(current, cached, { hooks.start(it) }, { hooks.stop(it) })
                player.chunkTrackingView = cached
            }
        }

        @JvmStatic
        fun retain(storage: TicketStorage, pos: ChunkPos, ticks: Int) {
            var type = ticketType
            if (type == null || type.timeout() != ticks.toLong()) {
                type = TicketType(
                    ticks.toLong(),
                    TicketType.FLAG_LOADING or TicketType.FLAG_SIMULATION or TicketType.FLAG_CAN_EXPIRE_IF_UNLOADED,
                )
                ticketType = type
            }
            storage.addTicketWithRadius(type, pos, 1)
        }
    }
}
