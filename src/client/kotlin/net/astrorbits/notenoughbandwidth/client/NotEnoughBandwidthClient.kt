package net.astrorbits.notenoughbandwidth.client

import net.astrorbits.notenoughbandwidth.aggregation.PacketAggregationPayload
import net.astrorbits.notenoughbandwidth.client.stability.StabilityClient
import net.astrorbits.notenoughbandwidth.client.stat.TrafficKey
import net.astrorbits.notenoughbandwidth.stability.StabilityAggregate
import net.astrorbits.notenoughbandwidth.network.Connections
import net.astrorbits.notenoughbandwidth.network.PlayPayloadSyncClient
import net.astrorbits.notenoughbandwidth.network.StatRespondPayload
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking

object NotEnoughBandwidthClient : ClientModInitializer {
    override fun onInitializeClient() {
        PlayPayloadSyncClient.register()
        StabilityClient.register()
        ClientPlayNetworking.registerGlobalReceiver(PacketAggregationPayload.TYPE) { payload, context ->
            val listener = context.player().connection
            // 子包在这条线程上同步分发，探针用这个标记判断自己是不是从聚合里解开的。
            StabilityAggregate.inside.set(true)
            try {
                payload.handle(Connections.of(listener), listener)
            } finally {
                StabilityAggregate.inside.set(false)
            }
        }
        ClientPlayNetworking.registerGlobalReceiver(StatRespondPayload.TYPE) { payload, _ ->
            payload.applyToClient()
        }
        TrafficKey.register()
    }
}
