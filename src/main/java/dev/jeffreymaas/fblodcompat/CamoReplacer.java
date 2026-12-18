package dev.jeffreymaas.fblodcompat;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.block.IDhApiBlockStateWrapper;
import com.seibel.distanthorizons.api.interfaces.factories.IDhApiWrapperFactory;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiChunkProcessingEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import xfacthd.framedblocks.api.block.IFramedBlock;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Called by DH (on its worker threads) for every block of a chunk it turns into LOD data. For a framed block, the
 * block DH stores is replaced by the camo block, so the far terrain gets the camo's color and opacity. Slabs,
 * panels and other partial blocks get special treatment, see {@link SlabLod}.
 */
final class CamoReplacer extends DhApiChunkProcessingEvent
{
    private final AtomicBoolean failureLogged = new AtomicBoolean();

    @Override
    public void blockOrBiomeChangedDuringChunkProcessing(DhApiEventParam<EventParam> event)
    {
        EventParam param = event.value;
        IDhApiBlockStateWrapper current = param.currentBlock;
        if (current == null || current.isAir() ||
            !(current.getWrappedMcObject() instanceof BlockState state) ||
            !(param.levelWrapper.getWrappedMcObject() instanceof Level level))
        {
            return;
        }

        try
        {
            BlockPos pos = new BlockPos(
                    (param.chunkX << 4) + param.relativeBlockPosX,
                    param.blockPosY,
                    (param.chunkZ << 4) + param.relativeBlockPosZ
            );
            IDhApiWrapperFactory factory = DhApi.Delayed.wrapperFactory;
            if (factory == null)
            {
                return;
            }

            if (SlabLod.GENERIC_RENDERING && SlabLod.isPartial(state))
            {
                // The client draws slabs and panels as boxes of their real shape (client.ClientSlabs), DH's terrain only knows cubes
                param.setBlockOverride(factory.getAirBlockStateWrapper());
                return;
            }
            if (!(state.getBlock() instanceof IFramedBlock))
            {
                return;
            }

            BlockState camo = CamoLookup.getCamo(level, pos);
            if (camo != null)
            {
                param.setBlockOverride(factory.getBlockStateWrapper(new Object[] { camo }, param.levelWrapper));
            }
        }
        catch (Exception e)
        {
            // Never break DH's chunk processing: the block just keeps its frame look
            if (!failureLogged.getAndSet(true))
            {
                FBLodCompat.LOGGER.warn("Couldn't look up a framed block's camo for Distant Horizons (logged once)", e);
            }
        }
    }
}
