package net.astrorbits.notenoughbandwidth.config

import com.google.gson.GsonBuilder
import kotlin.jvm.JvmStatic
import com.google.gson.annotations.Expose
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.astrorbits.notenoughbandwidth.runtime.NebScheduler
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Pattern
import kotlin.math.roundToInt

/**
 * `config/NotEnoughBandwidthConfig.json`。
 *
 * 游戏内没有配置界面。文件不存在时写出默认值。读失败时记录错误，并用默认值覆盖该文件。
 * 保存提交到 [NebScheduler]，不另开线程。
 *
 * 字段：
 * - [blackList] 里的包先刷出缓冲再原样发送，没有开关。元素是 `namespace:path`。
 * - [debugLog] 为 true 时，每次压缩打一条英文 debug 日志。
 * - [contextLevel] 是 zstd 窗口的 window log，夹在 21 到 25。
 * - [dccSizeLimit] 是一名玩家延迟区块缓存的数量上限。达到这个数量时丢掉最旧的，维护结束后保留数低于这个值。
 * - [dccDistance] 是缓存区相对视距中心的切比雪夫距离，同时加到服务端实际视距上。
 * - [dccTimeout] 是缓存区块的超时，单位秒。
 * - [maxPacketSize] 是帧长度上限，写成 `4MB` 这种带单位的字符串，夹在 2MB 到 64MB。
 * - [playersDoNotUseContext] 是玩家 UUID 字符串。命中的玩家关闭 zstd 上下文复用。
 */
class NotEnoughBandwidthConfig {
    var blackList: HashSet<String> = hashSetOf(
        "minecraft:command_suggestion",
        "minecraft:command_suggestions",
        "minecraft:commands",
        "minecraft:chat_command",
        "minecraft:chat_command_signed",
        "minecraft:player_info_update",
        "minecraft:player_info_remove",
        "minecraft:resource_pack",
    )
    var debugLog: Boolean = false
    var contextLevel: Int = 23
    var dccSizeLimit: Int = 60
    var dccDistance: Int = 5
    var dccTimeout: Int = 60
    var maxPacketSize: String = "4MB"
    var playersDoNotUseContext: HashSet<String> = hashSetOf("00000000-0000-0000-0000-000000000000")

    @Expose(serialize = false, deserialize = false)
    @Transient
    private var maxPacketSizeByte: Int = -1

    fun contextLevel(): Int = Mth.clamp(contextLevel, MIN_WINDOW_LOG, MAX_WINDOW_LOG)

    fun maxPacketSizeByte(): Int {
        if (maxPacketSizeByte == -1) {
            val parsed = parseByteSize(maxPacketSize)
            val min = parseByteSize("2MB")
            val max = parseByteSize("64MB")
            if (parsed !in min..max) {
                NotEnoughBandwidthMain.LOGGER.error("maxPacketSize should be between 2MB and 64MB")
            }
            maxPacketSizeByte = Mth.clamp(parsed, min, max)
        }
        return maxPacketSizeByte
    }

    fun skips(type: Identifier): Boolean {
        val id = type.toString()
        return id in COMMON_BLACKLIST || id in blackList
    }

    companion object {
        const val FILE_NAME = "NotEnoughBandwidthConfig.json"
        private const val MIN_WINDOW_LOG = 21
        private const val MAX_WINDOW_LOG = 25
        private val SIZE_PATTERN = Pattern.compile("^([\\d.]+)\\s*(B|KB|MB)?$", Pattern.CASE_INSENSITIVE)
        private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
        private val file: Path = Path.of("config", FILE_NAME)

        /**
         * 公共黑名单始终直通。登录和配置完成包留在里面；
         * 本模组的聚合包和统计包也在里面，避免把已经聚合的包再包一层。
         * 断开包和保活包也在这里：Velocity 这类代理靠断开包处理被踢后的回退，靠保活包统计延迟。
         */
        val COMMON_BLACKLIST: Set<String> = setOf(
            "minecraft:finish_configuration",
            "minecraft:login",
            "minecraft:disconnect",
            "minecraft:keep_alive",
            "notenoughbandwidth:packet_aggregation",
            "notenoughbandwidth:stat_query",
            "notenoughbandwidth:stat_respond",
        )

        @Volatile
        private var current = NotEnoughBandwidthConfig()

        @JvmStatic
        fun get(): NotEnoughBandwidthConfig = current

        fun load() {
            val loaded = try {
                if (Files.isRegularFile(file)) {
                    GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), NotEnoughBandwidthConfig::class.java)
                        ?: NotEnoughBandwidthConfig()
                } else {
                    NotEnoughBandwidthConfig()
                }
            } catch (exception: Exception) {
                NotEnoughBandwidthMain.LOGGER.error("Failed to load config {}. Using defaults.", file, exception)
                NotEnoughBandwidthConfig()
            }
            current = loaded
            save()
        }

        fun save() {
            val snapshot = current
            NebScheduler.launch {
                try {
                    Files.createDirectories(file.parent)
                    Files.writeString(file, GSON.toJson(snapshot), StandardCharsets.UTF_8)
                } catch (exception: Exception) {
                    NotEnoughBandwidthMain.LOGGER.error("Failed to save config {}.", file, exception)
                }
            }
        }

        private fun parseByteSize(text: String): Int {
            val matcher = SIZE_PATTERN.matcher(text.trim())
            if (!matcher.matches()) {
                NotEnoughBandwidthMain.LOGGER.error("Invalid packet size: {} , use default 4MB instead.", text)
                return parseByteSize("4MB")
            }
            val value = matcher.group(1).toDouble()
            val unit = matcher.group(2)
            if (unit == null || unit.equals("B", ignoreCase = true)) {
                return value.roundToInt()
            }
            return when (unit.uppercase()) {
                "KB" -> (value * 1024).roundToInt()
                "MB" -> (value * 1024 * 1024).roundToInt()
                else -> {
                    NotEnoughBandwidthMain.LOGGER.error("Invalid packet size: {} , use default 4MB instead.", text)
                    parseByteSize("4MB")
                }
            }
        }
    }
}
