package net.astrorbits.notenoughbandwidth.client

import net.astrorbits.notenoughbandwidth.client.stat.TrafficKey
import net.astrorbits.notenoughbandwidth.network.PlayPayloadSyncClient
import net.astrorbits.notenoughbandwidth.network.StatRespondPayload
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking

object NotEnoughBandwidthClient : ClientModInitializer {
    override fun onInitializeClient() {
        PlayPayloadSyncClient.register()
        ClientPlayNetworking.registerGlobalReceiver(StatRespondPayload.TYPE) { payload, _ ->
            payload.applyToClient()
        }
        TrafficKey.register()
    }
}
