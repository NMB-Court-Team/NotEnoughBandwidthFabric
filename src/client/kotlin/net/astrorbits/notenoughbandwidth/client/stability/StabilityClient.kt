package net.astrorbits.notenoughbandwidth.client.stability

import net.astrorbits.notenoughbandwidth.stability.StabilityAggregate
import net.astrorbits.notenoughbandwidth.stability.StabilityDirectPayload
import net.astrorbits.notenoughbandwidth.stability.StabilityPatterns
import net.astrorbits.notenoughbandwidth.stability.StabilityPayloads
import net.astrorbits.notenoughbandwidth.stability.StabilityProbePayload
import net.astrorbits.notenoughbandwidth.stability.StabilityReportPayload
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking

/**
 * 客户端记下稳定性测试的探针和直通包，收到结束标记后把计数发回服务器。
 *
 * 序号 [StabilityPayloads.START] 把计数清零并记下这一轮的 session。其它序号只在 session 相同时钟入。
 * [StabilityPayloads.FINISH] 发出 [StabilityReportPayload]，开始和结束标记本身不计入直通数。
 * 计数在客户端游戏线程上更新。序号必须从 0 连续增加，正文必须与 [StabilityPatterns] 一致。
 */
object StabilityClient {
    private val lock = Any()
    private var session = Long.MIN_VALUE
    private var nextProbe = 0
    private var nextDirect = 0
    private var probes = 0
    private var probeGaps = 0
    private var probeMismatches = 0
    private var probeOutside = 0
    private var directs = 0
    private var directGaps = 0
    private var directMismatches = 0
    private var directInside = 0

    fun register() {
        ClientPlayNetworking.registerGlobalReceiver(StabilityProbePayload.TYPE) { payload, _ ->
            onProbe(payload)
        }
        ClientPlayNetworking.registerGlobalReceiver(StabilityDirectPayload.TYPE) { payload, _ ->
            onDirect(payload)
        }
    }

    private fun onProbe(payload: StabilityProbePayload) {
        synchronized(lock) {
            if (payload.session != session) {
                return
            }
            probes++
            if (!StabilityAggregate.inside.get()) {
                probeOutside++
            }
            if (payload.sequence != nextProbe) {
                probeGaps++
            }
            nextProbe = payload.sequence + 1
            if (!payload.blob.contentEquals(StabilityPatterns.probe(payload.sequence))) {
                probeMismatches++
            }
        }
    }

    private fun onDirect(payload: StabilityDirectPayload) {
        when (payload.sequence) {
            StabilityPayloads.START -> synchronized(lock) { reset(payload.session) }
            StabilityPayloads.FINISH -> report(payload.session)
            else -> synchronized(lock) { countDirect(payload) }
        }
    }

    private fun reset(active: Long) {
        session = active
        nextProbe = 0
        nextDirect = 0
        probes = 0
        probeGaps = 0
        probeMismatches = 0
        probeOutside = 0
        directs = 0
        directGaps = 0
        directMismatches = 0
        directInside = 0
    }

    private fun countDirect(payload: StabilityDirectPayload) {
        if (payload.session != session) {
            return
        }
        directs++
        if (StabilityAggregate.inside.get()) {
            directInside++
        }
        if (payload.sequence != nextDirect) {
            directGaps++
        }
        nextDirect = payload.sequence + 1
        if (!payload.blob.contentEquals(StabilityPatterns.direct(payload.sequence))) {
            directMismatches++
        }
    }

    private fun report(active: Long) {
        val message = synchronized(lock) {
            if (active != session) {
                return
            }
            StabilityReportPayload(
                session,
                probes,
                probeGaps,
                probeMismatches,
                probeOutside,
                directs,
                directGaps,
                directMismatches,
                directInside,
            )
        }
        if (ClientPlayNetworking.canSend(StabilityReportPayload.TYPE)) {
            ClientPlayNetworking.send(message)
        }
    }
}
