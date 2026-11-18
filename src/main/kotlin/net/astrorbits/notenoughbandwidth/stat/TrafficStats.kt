package net.astrorbits.notenoughbandwidth.stat

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import net.minecraft.util.Util
import kotlin.jvm.JvmStatic
import java.util.concurrent.atomic.AtomicLong

/**
 * 本机进、出流量。
 *
 * 烘焙值是线上帧长。原始值是聚合前的正文长度；聚合包在编码和收到后分别补上压缩前后的差。
 * 速度是最近 2 秒内计入的字节，折成每秒。
 */
object TrafficStats {
    val local = StatCounters()

    @Volatile var inboundBytesBakedServer: Long = 0
    @Volatile var inboundBytesRawServer: Long = 0
    @Volatile var outboundBytesBakedServer: Long = 0
    @Volatile var outboundBytesRawServer: Long = 0
    @Volatile var inboundSpeedBakedServer: Double = 0.0
    @Volatile var inboundSpeedRawServer: Double = 0.0
    @Volatile var outboundSpeedBakedServer: Double = 0.0
    @Volatile var outboundSpeedRawServer: Double = 0.0

    /** 收到过一次服务器流量回应。没有这个标记时，界面下半保持「-」。 */
    @Volatile var serverSnapshotReady: Boolean = false

    @JvmStatic
    fun inBaked(size: Int) {
        local.inboundBytesBaked.addAndGet(size.toLong())
        local.inboundSpeedBaked.put(size)
    }

    @JvmStatic
    fun inRaw(size: Int) {
        local.inboundBytesRaw.addAndGet(size.toLong())
        local.inboundSpeedRaw.put(size)
    }

    @JvmStatic
    fun outBaked(size: Int) {
        local.outboundBytesBaked.addAndGet(size.toLong())
        local.outboundSpeedBaked.put(size)
    }

    @JvmStatic
    fun outRaw(size: Int) {
        local.outboundBytesRaw.addAndGet(size.toLong())
        local.outboundSpeedRaw.put(size)
    }
}

class StatCounters(
    val inboundBytesBaked: AtomicLong = AtomicLong(),
    val inboundBytesRaw: AtomicLong = AtomicLong(),
    val outboundBytesBaked: AtomicLong = AtomicLong(),
    val outboundBytesRaw: AtomicLong = AtomicLong(),
    val inboundSpeedBaked: SpeedWindow = SpeedWindow(),
    val inboundSpeedRaw: SpeedWindow = SpeedWindow(),
    val outboundSpeedBaked: SpeedWindow = SpeedWindow(),
    val outboundSpeedRaw: SpeedWindow = SpeedWindow(),
)

/**
 * 按毫秒记住最近 [windowMs] 里计入的字节。
 *
 * [perSecond] 用窗口内字节总和除以窗口毫秒数，再乘 1000，得到每秒字节数。默认窗口是 2000 毫秒。
 */
class SpeedWindow(private val windowMs: Int = 2000) {
    private val samples = Long2IntOpenHashMap()

    @Synchronized
    fun put(value: Int) {
        val now = Util.getMillis()
        dropOlderThan(now)
        if (samples.containsKey(now)) {
            samples.put(now, samples.get(now) + value)
        } else {
            samples.put(now, value)
        }
    }

    @Synchronized
    fun perSecond(): Double {
        val now = Util.getMillis()
        dropOlderThan(now)
        var sum = 0L
        val entries = samples.long2IntEntrySet().iterator()
        while (entries.hasNext()) {
            sum += entries.next().intValue
        }
        return sum / windowMs.toDouble() * 1000
    }

    private fun dropOlderThan(now: Long) {
        val entries = samples.long2IntEntrySet().iterator()
        while (entries.hasNext()) {
            if (now - entries.next().longKey > windowMs) {
                entries.remove()
            }
        }
    }
}
