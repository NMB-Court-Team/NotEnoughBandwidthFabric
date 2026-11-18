package net.astrorbits.notenoughbandwidth.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * 聚合刷出和配置保存共用的单线程调度器。
 *
 * 同一条连接上的接管、刷出和直通发送都提交到这里，按提交顺序执行，
 * 避免 20ms 刷出和黑名单直通把包序打乱。配置写入也走这条线程。
 */
object NebScheduler {
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "notenoughbandwidth").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var flushJob: Job? = null

    fun launch(block: suspend () -> Unit): Job = scope.launch { block() }

    /** 每 20ms 在调度线程上执行一次 [block]。重复调用不会再开一条循环。 */
    fun startFlush(block: suspend () -> Unit) {
        if (flushJob != null) {
            return
        }
        flushJob = scope.launch {
            while (isActive) {
                delay(FLUSH_PERIOD_MS)
                block()
            }
        }
    }

    /** 单线程执行器在这个对象初始化时已经创建。模组入口调用它，调用本身不提交任务。 */
    fun start() {
    }

    const val FLUSH_PERIOD_MS = 20L
}
