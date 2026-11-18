package net.astrorbits.notenoughbandwidth.stability

/**
 * 当前线程是不是正在解开一个聚合包。
 *
 * 聚合包的处理函数在同一条线程上同步调用子包。探针在这个标记为 true 时收到，才算走了聚合；
 * 直通包在标记为 false 时收到，才算没有被收进聚合。
 */
object StabilityAggregate {
    val inside: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
}
