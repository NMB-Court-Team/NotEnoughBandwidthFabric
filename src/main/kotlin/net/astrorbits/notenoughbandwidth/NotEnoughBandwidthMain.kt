package net.astrorbits.notenoughbandwidth

import net.fabricmc.api.ModInitializer
import net.minecraft.resources.Identifier
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object NotEnoughBandwidthMain : ModInitializer {
    const val MOD_ID = "netenoughbandwidthfabric"
    val LOGGER: Logger = LoggerFactory.getLogger("NotEnoughBandwidthFabric")

    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    override fun onInitialize() {
    }
}
