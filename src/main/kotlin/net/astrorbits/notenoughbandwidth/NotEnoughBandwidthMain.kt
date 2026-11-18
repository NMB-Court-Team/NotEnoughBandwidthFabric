package net.astrorbits.notenoughbandwidth

import net.astrorbits.notenoughbandwidth.aggregation.Aggregation
import net.astrorbits.notenoughbandwidth.config.NotEnoughBandwidthConfig
import net.astrorbits.notenoughbandwidth.network.PlayPayloadSync
import net.astrorbits.notenoughbandwidth.network.StatPayloads
import net.astrorbits.notenoughbandwidth.runtime.NebScheduler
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
        StatPayloads.registerCodecs()
        StatPayloads.registerServer()
        PlayPayloadSync.registerCodecs()
        PlayPayloadSync.registerServer()
        NebScheduler.start()
        Aggregation.start()
    }
}
