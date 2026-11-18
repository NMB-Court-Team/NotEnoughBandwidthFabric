package net.astrorbits.notenoughbandwidth.stability

import io.netty.channel.local.LocalAddress
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.network.Connections
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.util.Util
import java.util.UUID

/**
 * 在专用服务器上对一名已连接的玩家做稳定性测试。
 *
 * 命令是 `/notenoughbandwidth stability`，需要 [Permissions.COMMANDS_MODERATOR]。
 * `LocalAddress` 或 [net.minecraft.network.Connection.isMemoryConnection] 为 true 时立刻失败。聚合只跳过 `LocalAddress`；内存连接也排除在这次测试之外，因为这条路径不是专用服务器。
 * 每个服务器 tick 发送 20 个探针和 4 个直通包。包数在每个包发出前检查，到 5 万个就停；时间在 tick 开始时检查，到 120 秒就停。
 * 开始和结束标记不计入直通数。客户端要在 10 秒内回报告。
 * 探针必须从聚合里解开，直通包和报告不能从聚合里解开；数量、序号和正文都要一致。
 * 结果写到日志 `NotEnoughBandwidth`，并向执行命令的玩家发一条聊天消息。
 */
object StabilityTest {
    const val PACKET_LIMIT = 50_000
    const val DURATION_MS = 120_000L
    const val REPORT_TIMEOUT_MS = 10_000L
    private const val PROBES_PER_TICK = 20
    private const val DIRECTS_PER_TICK = 4

    private val lock = Any()
    private var phase = Phase.IDLE
    private var session = 0L
    private var host: MinecraftServer? = null
    private var playerId: UUID? = null
    private var startedAt = 0L
    private var finishedAt = 0L
    private var probes = 0
    private var directs = 0

    fun register() {
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            dispatcher.register(
                Commands.literal("notenoughbandwidth")
                    .then(
                        Commands.literal("stability")
                            .requires { it.permissions().hasPermission(Permissions.COMMANDS_MODERATOR) }
                            .executes { ctx ->
                                val player = ctx.source.entity as? ServerPlayer
                                if (player == null) {
                                    ctx.source.sendFailure(Component.translatable("notenoughbandwidth.stability.no_player"))
                                    return@executes 0
                                }
                                if (start(player)) 1 else 0
                            },
                    ),
            )
        }
        ServerTickEvents.END_SERVER_TICK.register { server -> tick(server) }
        ServerPlayNetworking.registerGlobalReceiver(StabilityReportPayload.TYPE) { payload, _ ->
            onReport(payload)
        }
    }

    private fun start(player: ServerPlayer): Boolean {
        val connection = Connections.of(player.connection)
        if (connection.remoteAddress is LocalAddress || connection.isMemoryConnection) {
            tell(player, "notenoughbandwidth.stability.local")
            NotEnoughBandwidthMain.LOGGER.info("Stability FAIL local connection")
            return false
        }
        synchronized(lock) {
            if (phase != Phase.IDLE) {
                tell(player, "notenoughbandwidth.stability.busy")
                return false
            }
            phase = Phase.RUNNING
            session = Util.getMillis()
            host = player.level().server
            playerId = player.uuid
            startedAt = Util.getMillis()
            probes = 0
            directs = 0
        }
        send(player, StabilityDirectPayload(session, StabilityPayloads.START, ByteArray(0)))
        tell(player, "notenoughbandwidth.stability.started")
        NotEnoughBandwidthMain.LOGGER.info("Stability started session {} player {}", session, player.scoreboardName)
        return true
    }

    private fun tick(server: MinecraftServer) {
        val player = synchronized(lock) {
            when (phase) {
                Phase.IDLE -> return
                Phase.WAITING -> {
                    if (Util.getMillis() - finishedAt >= REPORT_TIMEOUT_MS) {
                        fail("report timeout")
                    }
                    return
                }
                Phase.RUNNING -> server.playerList.getPlayer(playerId!!)
            }
        }
        if (player == null) {
            fail("player left")
            return
        }
        val done = synchronized(lock) {
            Util.getMillis() - startedAt >= DURATION_MS || probes + directs >= PACKET_LIMIT
        }
        if (done) {
            finish(player)
            return
        }
        repeat(PROBES_PER_TICK) {
            val sequence = synchronized(lock) {
                if (probes + directs >= PACKET_LIMIT) {
                    return@repeat
                }
                probes++
                probes - 1
            }
            send(player, StabilityProbePayload(session, sequence, StabilityPatterns.probe(sequence)))
        }
        repeat(DIRECTS_PER_TICK) {
            val sequence = synchronized(lock) {
                if (probes + directs >= PACKET_LIMIT) {
                    return@repeat
                }
                directs++
                directs - 1
            }
            send(player, StabilityDirectPayload(session, sequence, StabilityPatterns.direct(sequence)))
        }
    }

    private fun finish(player: ServerPlayer) {
        val active = synchronized(lock) {
            if (phase != Phase.RUNNING) {
                return
            }
            phase = Phase.WAITING
            finishedAt = Util.getMillis()
            true
        }
        if (!active) {
            return
        }
        send(player, StabilityDirectPayload(session, StabilityPayloads.FINISH, ByteArray(0)))
        NotEnoughBandwidthMain.LOGGER.info(
            "Stability finish session {} probes {} direct {}",
            session,
            probes,
            directs,
        )
    }

    private fun onReport(payload: StabilityReportPayload) {
        if (StabilityAggregate.inside.get()) {
            fail("report arrived inside an aggregate")
            return
        }
        val expectedProbes: Int
        val expectedDirects: Int
        val activeSession: Long
        val id: UUID?
        synchronized(lock) {
            if (phase != Phase.WAITING || payload.session != session) {
                return
            }
            expectedProbes = probes
            expectedDirects = directs
            activeSession = session
            id = playerId
            phase = Phase.IDLE
            playerId = null
        }
        val reasons = ArrayList<String>()
        if (payload.probes != expectedProbes) {
            reasons.add("probes ${payload.probes}/$expectedProbes")
        }
        if (payload.directs != expectedDirects) {
            reasons.add("direct ${payload.directs}/$expectedDirects")
        }
        if (payload.probeGaps != 0) {
            reasons.add("probe gaps ${payload.probeGaps}")
        }
        if (payload.probeMismatches != 0) {
            reasons.add("probe mismatches ${payload.probeMismatches}")
        }
        if (payload.probeOutside != 0) {
            reasons.add("probes outside aggregate ${payload.probeOutside}")
        }
        if (payload.directGaps != 0) {
            reasons.add("direct gaps ${payload.directGaps}")
        }
        if (payload.directMismatches != 0) {
            reasons.add("direct mismatches ${payload.directMismatches}")
        }
        if (payload.directInside != 0) {
            reasons.add("direct inside aggregate ${payload.directInside}")
        }
        val player = player(id)
        if (reasons.isEmpty()) {
            val duration = Util.getMillis() - startedAt
            NotEnoughBandwidthMain.LOGGER.info(
                "Stability PASS session {} probes {} direct {} durationMs {}",
                activeSession,
                expectedProbes,
                expectedDirects,
                duration,
            )
            if (player != null) {
                tell(player, "notenoughbandwidth.stability.pass", expectedProbes, expectedDirects, duration)
            }
            return
        }
        notifyFailure(reasons.joinToString("; "), id)
    }

    private fun fail(reason: String) {
        val id = synchronized(lock) {
            phase = Phase.IDLE
            val current = playerId
            playerId = null
            current
        }
        notifyFailure(reason, id)
    }

    private fun notifyFailure(reason: String, id: UUID?) {
        NotEnoughBandwidthMain.LOGGER.info("Stability FAIL {}", reason)
        val online = player(id)
        if (online != null) {
            tell(online, "notenoughbandwidth.stability.fail", reason)
        }
    }

    private fun player(id: UUID? = playerId): ServerPlayer? {
        val current = id ?: return null
        return host?.playerList?.getPlayer(current)
    }

    private fun send(player: ServerPlayer, payload: net.minecraft.network.protocol.common.custom.CustomPacketPayload) {
        player.connection.send(ClientboundCustomPayloadPacket(payload))
    }

    private fun tell(player: ServerPlayer, key: String, vararg args: Any) {
        player.sendSystemMessage(Component.translatable(key, *args))
    }

    private enum class Phase {
        IDLE,
        RUNNING,
        WAITING,
    }
}
