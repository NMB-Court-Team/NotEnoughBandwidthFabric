package net.astrorbits.notenoughbandwidth.network

import net.astrorbits.notenoughbandwidth.api.AggregationHooks
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents

/**
 * 客户端在配置阶段把自己的玩法包标识发给服务器，并安装服务器发来的列表。
 *
 * 收到服务器列表后只安装索引。配置任务完成后再发送配置包会失败。
 */
object PlayPayloadSyncClient {
    fun register() {
        ClientConfigurationNetworking.registerGlobalReceiver(PlayPayloadSync.TYPE) { payload, context ->
            AggregationHooks.snapshot()
            PlayPayloadSync.install(Connections.of(context.packetListener()), payload.ids)
        }
        ClientConfigurationConnectionEvents.START.register { _, _ ->
            AggregationHooks.snapshot()
            if (ClientConfigurationNetworking.canSend(PlayPayloadSync.TYPE)) {
                ClientConfigurationNetworking.send(PlayPayloadListPayload(PlayPayloadSync.localPlayIds()))
            }
        }
        ClientConfigurationConnectionEvents.DISCONNECT.register { listener, _ ->
            PlayPayloadSync.forget(Connections.of(listener))
        }
        ClientPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            PlayPayloadSync.forget(Connections.of(handler))
        }
    }
}
