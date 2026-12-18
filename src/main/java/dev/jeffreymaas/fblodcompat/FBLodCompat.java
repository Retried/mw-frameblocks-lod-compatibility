package dev.jeffreymaas.fblodcompat;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiChunkProcessingEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Distant Horizons builds its far terrain from block states only, so every framed block shows up as the bare
 * wooden frame. This mod hooks DH's chunk processing and hands it the camo block instead. Slabs, panels and other
 * partial blocks are left out of the terrain and drawn by the client as boxes of their real shape.
 */
@Mod(FBLodCompat.MOD_ID)
public final class FBLodCompat
{
    public static final String MOD_ID = "fblodcompat";
    public static final Logger LOGGER = LoggerFactory.getLogger("FramedBlocks LOD Compat");

    public FBLodCompat()
    {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::onCommonSetup);
    }

    private void onCommonSetup(FMLCommonSetupEvent event)
    {
        DhApi.events.bind(DhApiChunkProcessingEvent.class, new CamoReplacer());
        if (FMLEnvironment.dist.isClient())
        {
            dev.jeffreymaas.fblodcompat.client.ClientSlabs.register();
        }
        LOGGER.info("Hooked into Distant Horizons {} chunk processing", DhApi.getModVersion());
    }
}
