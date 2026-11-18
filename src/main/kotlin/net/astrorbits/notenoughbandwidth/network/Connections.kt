package net.astrorbits.notenoughbandwidth.network

import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider
import net.minecraft.network.Connection
import net.minecraft.network.PacketListener

/**
 * 从已经注入 [PacketContextProvider] 的监听器上取这条连接。
 */
object Connections {
    fun of(listener: PacketListener): Connection {
        val provider = listener as PacketContextProvider
        return provider.packetContext.orElseThrow(PacketContext.CONNECTION)
    }
}
