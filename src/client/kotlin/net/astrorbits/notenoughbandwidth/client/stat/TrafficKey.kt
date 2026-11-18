package net.astrorbits.notenoughbandwidth.client.stat

import com.mojang.blaze3d.platform.InputConstants
import net.astrorbits.notenoughbandwidth.NotEnoughBandwidthMain
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import org.lwjgl.glfw.GLFW

/**
 * Alt+N 打开流量界面。
 *
 * 原版按键没有修饰键，所以绑定的是 N，按下时再要求左 Alt 或右 Alt 处于按下。
 * 玩家可以在控制设置里改 N 这一键，Alt 仍然要按着。
 */
object TrafficKey {
    private val category = KeyMapping.Category.register(NotEnoughBandwidthMain.id("stat"))
    private val mapping: KeyMapping = KeyMappingHelper.registerKeyMapping(
        KeyMapping(
            "key.notenoughbandwidth.stat",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_N,
            category,
        ),
    )

    fun register() {
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            if (!mapping.consumeClick() || !altDown(client)) {
                return@register
            }
            client.gui.setScreen(TrafficScreen())
        }
    }

    private fun altDown(client: Minecraft): Boolean {
        val window = client.window
        return InputConstants.isKeyDown(window, GLFW.GLFW_KEY_LEFT_ALT)
            || InputConstants.isKeyDown(window, GLFW.GLFW_KEY_RIGHT_ALT)
    }
}
