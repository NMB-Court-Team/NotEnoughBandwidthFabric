package net.astrorbits.notenoughbandwidth.api

import io.netty.buffer.ByteBuf
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.fabricmc.fabric.api.event.Event
import net.fabricmc.fabric.api.event.EventFactory
import net.minecraft.network.VarInt
import net.minecraft.resources.Identifier

/**
 * 给别的模组挂进聚合的两个事件。
 *
 * 注册要在自己的模组初始化里完成。这个进程第一次进入配置阶段时冻结当时的注册，之后再注册对之后的连接也不再生效。
 * 两端必须注册同一组去重提取器，否则同一段字节的标记对不上。
 */
object NotEnoughBandwidthEvents {
    /**
     * 收集永不聚合的包。
     *
     * 回调收到的集合会并进直通名单。命中的包先刷出当前缓冲，再按原版路径发送。
     */
    val SKIP_AGGREGATION: Event<SkipAggregation> = EventFactory.createArrayBacked(SkipAggregation::class.java) { listeners ->
        SkipAggregation { types ->
            for (listener in listeners) {
                listener.collect(types)
            }
        }
    }

    /**
     * 注册去重提取器。提取器在快照之后一直使用。
     *
     * 每次 20ms 聚合新建一张 [DedupTable]，提取器不按窗口重建。
     * 正式玩法不注册提取器。稳定性测试只给 `notenoughbandwidth:stability_probe` 登记一个。
     * 告示牌、讲台、地图和文本展示实体要由使用方自己注册。
     * 同一个 id 只保留先加入的那个。
     */
    val REGISTER_DEDUP_EXTRACTOR: Event<RegisterDedupExtractor> = EventFactory.createArrayBacked(RegisterDedupExtractor::class.java) { listeners ->
        RegisterDedupExtractor { registry ->
            for (listener in listeners) {
                listener.register(registry)
            }
        }
    }
}

fun interface SkipAggregation {
    /**
     * @param types 把要直通的包标识加进这个集合。元素是玩法阶段包的 [Identifier]。
     */
    fun collect(types: MutableSet<Identifier>)
}

fun interface RegisterDedupExtractor {
    /**
     * @param registry 把提取器加进这次快照。
     */
    fun register(registry: DedupRegistry)
}

fun interface DedupRegistry {
    /**
     * @param extractor 两端用同一个 [DedupExtractor.id]。同一个包类型可以有多个提取器，调用顺序按 id 排序。
     */
    fun add(extractor: DedupExtractor)
}

/**
 * 一次聚合里对某个包正文做去重的提取器。
 *
 * [packetTypes] 是玩法阶段包的标识，自定义包用 payload id，原版包用 `PacketType.id()`。
 * [encode] 读的是去掉包 id 之后的正文，写出带标记的正文。
 * [decode] 做相反的事，恢复成原版 codec 能读的正文。
 * 没有提取器认领的包不会进入这里，正文原样写出去。
 *
 * @param id 提取器自己的标识，用来排序，也用来要求两端注册同一组。
 * @param packetTypes 这个提取器处理的玩法阶段包标识。
 * @param encode 从去掉包 id 的正文写出带去重标记的正文。缓冲只在这次调用期间有效。
 * @param decode 从带标记的正文恢复去掉包 id 的正文。缓冲只在这次调用期间有效。
 */
class DedupExtractor(
    val id: Identifier,
    val packetTypes: Set<Identifier>,
    val encode: (type: Identifier, raw: ByteBuf, out: ByteBuf, table: DedupTable) -> Unit,
    val decode: (type: Identifier, encoded: ByteBuf, out: ByteBuf, table: DedupTable) -> Unit,
)

/**
 * 只活在一次 20ms 聚合里的去重表。
 *
 * [write] 第一次写出标记字节 `0` 和原文，同一张表里再遇到相同字节时只写出标记字节 `1` 和从 0 开始的 VarInt id。
 * 文本各不相同时，每个被托管片段只多这一个标记字节。
 * [read] 在标记为 `0` 时调用 `readLiteral`，由提取器按原编码把原文从缓冲区读完并返回；标记为 `1` 时按 id 取回之前的原文。
 * 标记不是 `0` 或 `1` 时抛出 [IllegalStateException]。引用的 id 还没有原文时抛出 [IndexOutOfBoundsException]。
 */
class DedupTable {
    private val byBytes = HashMap<Bytes, Int>()
    private val byId = ArrayList<ByteArray>()

    fun write(out: ByteBuf, bytes: ByteArray) {
        val existing = byBytes[Bytes(bytes)]
        if (existing != null) {
            out.writeByte(REFERENCE)
            VarInt.write(out, existing)
            return
        }
        val id = byId.size
        byBytes[Bytes(bytes)] = id
        byId.add(bytes)
        out.writeByte(LITERAL)
        out.writeBytes(bytes)
    }

    fun read(input: ByteBuf, readLiteral: (ByteBuf) -> ByteArray): ByteArray {
        return when (input.readUnsignedByte().toInt()) {
            LITERAL -> {
                val bytes = readLiteral(input)
                byId.add(bytes)
                bytes
            }
            REFERENCE -> byId[VarInt.read(input)]
            else -> throw IllegalStateException("Unknown dedup marker")
        }
    }

    private class Bytes(val data: ByteArray) {
        override fun equals(other: Any?): Boolean = other is Bytes && data.contentEquals(other.data)

        override fun hashCode(): Int = data.contentHashCode()
    }

    companion object {
        private const val LITERAL = 0
        private const val REFERENCE = 1
    }
}

/**
 * 第一次进入配置阶段时冻结的跳过名单和提取器。
 *
 * 冻结前 [skips] 返回 false，[extractorsFor] 返回空列表，事件里的跳过和去重还没生效。
 * 配置里的公共黑名单，以及兼容模式开启时的用户黑名单，在冻结前仍然直通。
 */
object AggregationHooks {
    @Volatile
    private var ready = false
    private var skipTypes: Set<Identifier> = emptySet()
    private var extractors: List<DedupExtractor> = emptyList()

    fun snapshot() {
        if (ready) {
            return
        }
        synchronized(this) {
            if (ready) {
                return
            }
            val skips = HashSet<Identifier>()
            NotEnoughBandwidthEvents.SKIP_AGGREGATION.invoker().collect(skips)
            val registered = ArrayList<DedupExtractor>()
            NotEnoughBandwidthEvents.REGISTER_DEDUP_EXTRACTOR.invoker().register { registered.add(it) }
            val ids = HashSet<Identifier>()
            extractors = registered
                .filter { extractor ->
                    if (!ids.add(extractor.id)) {
                        NotEnoughBandwidthMain.LOGGER.error("Ignored duplicate dedup extractor {}", extractor.id)
                        false
                    } else {
                        true
                    }
                }
                .sortedBy { it.id.toString() }
            skipTypes = skips
            ready = true
        }
    }

    fun skips(type: Identifier): Boolean = ready && type in skipTypes

    fun extractorsFor(type: Identifier): List<DedupExtractor> {
        if (!ready) {
            return emptyList()
        }
        return extractors.filter { type in it.packetTypes }
    }
}
