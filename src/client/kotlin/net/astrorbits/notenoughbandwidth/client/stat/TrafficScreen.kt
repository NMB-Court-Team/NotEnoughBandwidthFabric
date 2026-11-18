package net.astrorbits.notenoughbandwidth.client.stat

import net.astrorbits.notenoughbandwidth.network.StatQueryPayload
import net.astrorbits.notenoughbandwidth.stat.TrafficStats
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.minecraft.ChatFormatting
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import java.util.Locale
import kotlin.math.abs

/**
 * 流量界面。
 *
 * 上半是本机，下半是服务器。界面打开期间每 10 tick 向服务器查询一次。
 * 没有收到回应时下半保持「-」。服务端只在玩家拥有 [net.minecraft.server.permissions.Permissions.COMMANDS_MODERATOR] 时回应。
 */
class TrafficScreen : Screen(Component.translatable("notenoughbandwidth.stat.title")) {
    private var tick = 0
    private var actualClient: Component = Component.translatable("notenoughbandwidth.stat.unavailable")
    private var rawClient: Component = Component.translatable("notenoughbandwidth.stat.unavailable")
    private var ratioClient: Component = Component.translatable("notenoughbandwidth.stat.unavailable")
    private var actualServer: Component = Component.translatable("notenoughbandwidth.stat.unavailable")
    private var rawServer: Component = Component.translatable("notenoughbandwidth.stat.unavailable")
    private var ratioServer: Component = Component.translatable("notenoughbandwidth.stat.unavailable")

    override fun tick() {
        super.tick()
        if (tick % 10 == 0 && ClientPlayNetworking.canSend(StatQueryPayload.TYPE)) {
            ClientPlayNetworking.send(StatQueryPayload())
            val local = TrafficStats.local
            actualClient = line(
                local.inboundSpeedBaked.perSecond(),
                local.inboundBytesBaked.get(),
                local.outboundSpeedBaked.perSecond(),
                local.outboundBytesBaked.get(),
            )
            rawClient = line(
                local.inboundSpeedRaw.perSecond(),
                local.inboundBytesRaw.get(),
                local.outboundSpeedRaw.perSecond(),
                local.outboundBytesRaw.get(),
            )
            ratioClient = ratio(local.inboundBytesBaked.get(), local.inboundBytesRaw.get(), local.outboundBytesBaked.get(), local.outboundBytesRaw.get())
            if (TrafficStats.serverSnapshotReady) {
                actualServer = line(
                    TrafficStats.inboundSpeedBakedServer,
                    TrafficStats.inboundBytesBakedServer,
                    TrafficStats.outboundSpeedBakedServer,
                    TrafficStats.outboundBytesBakedServer,
                )
                rawServer = line(
                    TrafficStats.inboundSpeedRawServer,
                    TrafficStats.inboundBytesRawServer,
                    TrafficStats.outboundSpeedRawServer,
                    TrafficStats.outboundBytesRawServer,
                )
                ratioServer = ratio(
                    TrafficStats.inboundBytesBakedServer,
                    TrafficStats.inboundBytesRawServer,
                    TrafficStats.outboundBytesBakedServer,
                    TrafficStats.outboundBytesRawServer,
                )
            }
        }
        tick++
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, a: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, a)
        graphics.fill(0, 0, width, height, 0x80000000.toInt())
        text(graphics, 10, 10, Component.translatable("notenoughbandwidth.stat.client"))
        text(graphics, 10, 30, Component.translatable("notenoughbandwidth.stat.actual"))
        text(graphics, 10, 40, actualClient)
        text(graphics, 10, 60, Component.translatable("notenoughbandwidth.stat.raw"))
        text(graphics, 10, 70, rawClient)
        text(graphics, 10, 90, ratioClient)
        text(graphics, 10, 120, Component.translatable("notenoughbandwidth.stat.server"))
        text(graphics, 10, 140, Component.translatable("notenoughbandwidth.stat.actual"))
        text(graphics, 10, 150, actualServer)
        text(graphics, 10, 170, Component.translatable("notenoughbandwidth.stat.raw"))
        text(graphics, 10, 180, rawServer)
        text(graphics, 10, 200, ratioServer)
    }

    override fun isPauseScreen(): Boolean = false

    private fun text(graphics: GuiGraphicsExtractor, x: Int, y: Int, component: Component) {
        graphics.text(font, component, x, y, 0xFFFFFFFF.toInt())
    }

    private fun line(inboundSpeed: Double, inboundTotal: Long, outboundSpeed: Double, outboundTotal: Long): Component {
        return Component.translatable(
            "notenoughbandwidth.stat.line",
            speed(inboundSpeed),
            size(inboundTotal),
            speed(outboundSpeed),
            size(outboundTotal),
        )
    }

    private fun ratio(inboundBaked: Long, inboundRaw: Long, outboundBaked: Long, outboundRaw: Long): Component {
        return Component.translatable(
            "notenoughbandwidth.stat.ratio",
            percent(inboundBaked, inboundRaw),
            percent(outboundBaked, outboundRaw),
        )
    }

    private fun percent(baked: Long, raw: Long): String {
        if (raw == 0L) {
            return "-"
        }
        return String.format(Locale.ROOT, "%.2f", 100.0 * baked / raw)
    }

    private fun speed(bytesPerSecond: Double): Component {
        val bytes = abs(bytesPerSecond).toInt()
        return when {
            bytes < 1000 -> quantity("notenoughbandwidth.stat.speed_bytes", bytes)
            bytes < 1000 * 1000 -> quantity("notenoughbandwidth.stat.speed_kib", String.format(Locale.ROOT, "%.1f", bytes / 1024f))
            else -> quantity("notenoughbandwidth.stat.speed_mib", String.format(Locale.ROOT, "%.2f", bytes / (1024f * 1024f)))
        }
    }

    private fun size(bytes: Long): Component {
        return when {
            bytes < 1000 -> quantity("notenoughbandwidth.stat.size_bytes", bytes)
            bytes < 1000L * 1000 -> quantity("notenoughbandwidth.stat.size_kib", String.format(Locale.ROOT, "%.1f", bytes / 1024.0))
            bytes < 1000L * 1000 * 1000 -> quantity("notenoughbandwidth.stat.size_mib", String.format(Locale.ROOT, "%.2f", bytes / (1024.0 * 1024.0)))
            else -> quantity("notenoughbandwidth.stat.size_gib", String.format(Locale.ROOT, "%.2f", bytes / (1024.0 * 1024.0 * 1024.0)))
        }
    }

    /**
     * 组合数值和单位。
     *
     * [key] 的翻译含有两个 `%s`：第一个替换为 [value]，第二个替换为单位。
     * 单位的翻译键是 [key] 后接 `.unit`，颜色为 [ChatFormatting.GRAY]。数值不设置颜色。
     *
     * @param key 数量的翻译键。
     * @param value 数值。整数直接传入；小数须先用 [Locale.ROOT] 格式化成字符串。
     * @return 含数值和灰色单位的文本。
     */
    private fun quantity(key: String, value: Any): Component {
        return Component.translatable(
            key,
            value,
            Component.translatable("$key.unit").withStyle(ChatFormatting.GRAY),
        )
    }
}
