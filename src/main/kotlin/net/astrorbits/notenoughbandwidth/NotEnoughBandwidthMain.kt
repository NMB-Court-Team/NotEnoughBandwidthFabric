package net.astrorbits.notenoughbandwidth

import net.astrorbits.notenoughbandwidth.aggregation.Aggregation
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.astrorbits.notenoughbandwidth.network.PlayPayloadSync
import net.astrorbits.notenoughbandwidth.network.StatPayloads
import net.astrorbits.notenoughbandwidth.runtime.NebScheduler
import net.astrorbits.notenoughbandwidth.stability.StabilityPayloads
import net.astrorbits.notenoughbandwidth.stability.StabilityTest
import net.fabricmc.api.ModInitializer
import net.minecraft.resources.Identifier
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object NotEnoughBandwidthMain : ModInitializer {
    const val MOD_ID = "notenoughbandwidth"
    val LOGGER: Logger = LoggerFactory.getLogger("NotEnoughBandwidth")

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    override fun onInitialize() {
        NotEnoughBandwidthConfig.load()
        // 钩子要在任何连接进入配置阶段之前登记，快照才会带上探针去重和直通名单。
        StabilityPayloads.registerCodecs()
        StabilityPayloads.registerHooks()
        StabilityTest.register()
        StatPayloads.registerCodecs()
        StatPayloads.registerServer()
        PlayPayloadSync.registerCodecs()
        PlayPayloadSync.registerServer()
        NebScheduler.start()
        Aggregation.registerReceivers()
        Aggregation.start()
    }
}
