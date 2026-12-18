package dev.jeffreymaas.fblodcompat.client;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiCustomRenderObjectFactory;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiCustomRenderRegister;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiRenderableBoxGroup;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiWorldProxy;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeGenericRenderCleanupEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiLevelUnloadEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.render.DhApiRenderableBox;
import dev.jeffreymaas.fblodcompat.FBLodCompat;
import dev.jeffreymaas.fblodcompat.SlabLod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Draws slabs, panels and the other partial blocks (see {@link SlabLod}) in the DH far terrain as boxes of their
 * real shape (DH box groups), instead of the full cubes DH's terrain would make of them. They are remembered per
 * level (see {@link SlabStore}), so they show up even when their chunks aren't loaded. Within the vanilla render
 * distance the boxes are switched off: there the real blocks are drawn. On macOS DH can't draw extra objects, so
 * there nothing is registered and these blocks stay as DH draws them. Game thread only, except the DH events which
 * hop over to it.
 */
public final class ClientSlabs
{
    private static final int SAVE_INTERVAL_TICKS = 1200;
    private static final int ATTACH_INTERVAL_TICKS = 20;

    /** One loaded client level: its slabs, and once DH knows the level, their box groups */
    private static final class LevelSlabs
    {
        /** Loaded chunks, and whether each is past the handoff (see {@link #isFar}) */
        final Map<Long, Boolean> loadedChunks = new HashMap<>();
        final SlabStore store = new SlabStore();
        /** Per chunk: its opaque boxes and its see-through ones (glass), as separate groups */
        final Map<Long, List<IDhApiRenderableBoxGroup>> groups = new HashMap<>();
        @Nullable IDhApiLevelWrapper dhLevel;
        @Nullable final File saveFolder;

        LevelSlabs(ClientLevel level)
        {
            saveFolder = saveFolder(level.dimension().location().toString());
            store.load(saveFolder);
        }
    }

    /** Opaque boxes write depth, whatever a see-through group drawn before them left behind */
    private static final Consumer<DhApiRenderParam> DEPTH_WRITES_ON = param -> GL11.glDepthMask(true);

    private static final Map<ClientLevel, LevelSlabs> LEVELS = new ConcurrentHashMap<>();
    private static int ticks = 0;
    /** DH's current fade start distance, refreshed every tick (see {@link DhFade}) */
    private static double fadeStart = Double.MAX_VALUE;

    public static void register()
    {
        if (!SlabLod.GENERIC_RENDERING)
        {
            FBLodCompat.LOGGER.info("Far slabs and panels: left to DH's terrain as full blocks (DH can't draw extra objects on macOS)");
            return;
        }
        MinecraftForge.EVENT_BUS.register(ClientSlabs.class);
        FBLodCompat.LOGGER.info("Far slabs and panels: drawn as boxes of their real shape");
        DhApi.events.bind(DhApiBeforeGenericRenderCleanupEvent.class, new DhApiBeforeGenericRenderCleanupEvent()
        {
            @Override
            public void beforeCleanup(DhApiEventParam<DhApiRenderParam> event)
            {
                GL11.glDepthMask(true);
            }
        });
        DhApi.events.bind(DhApiLevelUnloadEvent.class, new DhApiLevelUnloadEvent()
        {
            @Override
            public void onLevelUnload(DhApiEventParam<EventParam> event)
            {
                IDhApiLevelWrapper wrapper = event.value.levelWrapper;
                Minecraft.getInstance().execute(() -> guard("detach", () -> detach(wrapper)));
            }
        });
    }

    /**
     * Finds DH's level for a client level. In singleplayer DH may only hand out the server's level wrapper for a
     * dimension, so wrappers are matched by dimension name, preferring one wrapping the client level itself.
     */
    @Nullable
    private static IDhApiLevelWrapper findDhLevel(ClientLevel level)
    {
        IDhApiWorldProxy world = DhApi.Delayed.worldProxy;
        if (world == null || !world.worldLoaded())
        {
            return null;
        }
        // DH renders from its client level wrapper, but its API only lists the server's wrappers in singleplayer,
        // and boxes registered there never get drawn. The client wrapper is only reachable through DH internals.
        IDhApiLevelWrapper client = internalClientWrapper(level);
        if (client != null && client.getRenderRegister() != null)
        {
            return client;
        }
        String dimension = level.dimension().location().toString();
        IDhApiLevelWrapper match = null;
        for (IDhApiLevelWrapper wrapper : world.getAllLoadedLevelWrappers())
        {
            if (wrapper.getWrappedMcObject() == level)
            {
                return wrapper;
            }
            if (match == null && dimension.equals(wrapper.getDimensionName()))
            {
                match = wrapper;
            }
        }
        return match;
    }

    private static LevelSlabs slabs(ClientLevel level)
    {
        return LEVELS.computeIfAbsent(level, LevelSlabs::new);
    }

    /**
     * {@code <game dir>/fblodcompat/<world or server>/<dimension>}. DH's own folders aren't usable: in
     * singleplayer the client level has none.
     */
    @Nullable
    private static File saveFolder(String dimension)
    {
        Minecraft mc = Minecraft.getInstance();
        String world;
        if (mc.getSingleplayerServer() != null)
        {
            world = "world_" + mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize().getFileName();
        }
        else if (mc.getCurrentServer() != null)
        {
            world = "server_" + mc.getCurrentServer().ip;
        }
        else
        {
            return null;
        }
        return FMLPaths.GAMEDIR.get()
                .resolve(FBLodCompat.MOD_ID)
                .resolve(safeName(world))
                .resolve(safeName(dimension))
                .toFile();
    }

    private static String safeName(String name)
    {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean internalLookupFailed = false;

    /**
     * DH's {@code ClientLevelWrapper_forge.getWrapper(ClientLevel)}: DH's merged Fabric/Forge jar has the Forge side
     * of its wrappers under a {@code _forge} suffix (the plain ClientLevelWrapper is the Fabric side). Checked
     * against DH 3.4.1 for 1.19.2.
     */
    @Nullable
    private static IDhApiLevelWrapper internalClientWrapper(ClientLevel level)
    {
        if (internalLookupFailed)
        {
            return null;
        }
        try
        {
            Object wrapper = Class.forName("com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_forge")
                    .getMethod("getWrapper", ClientLevel.class)
                    .invoke(null, level);
            return wrapper instanceof IDhApiLevelWrapper api ? api : null;
        }
        catch (ReflectiveOperationException | RuntimeException | LinkageError e)
        {
            internalLookupFailed = true;
            FBLodCompat.LOGGER.warn("Couldn't get DH's client level, far slabs may not be drawn (DH {})", DhApi.getModVersion(), e);
            return null;
        }
    }

    private static void attach(ClientLevel level, LevelSlabs slabs, IDhApiLevelWrapper wrapper)
    {
        if (wrapper.getRenderRegister() == null)
        {
            return;
        }
        slabs.dhLevel = wrapper;
        for (long chunk : Set.copyOf(slabs.store.chunks()))
        {
            rebuild(level, slabs, chunk);
        }
        FBLodCompat.LOGGER.info("Attached to DH level {} ({}), saving slabs in {}, drawing {} chunks of slabs",
                wrapper.getDimensionName(), wrapper.getWrappedMcObject().getClass().getSimpleName(),
                slabs.saveFolder, slabs.groups.size());
    }

    private static void detach(IDhApiLevelWrapper wrapper)
    {
        for (LevelSlabs slabs : LEVELS.values())
        {
            if (slabs.dhLevel == wrapper)
            {
                slabs.store.saveIfDirty(slabs.saveFolder);
                removeAllGroups(slabs);
                slabs.dhLevel = null;
            }
        }
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event)
    {
        guard("onChunkLoad", () -> onChunkLoadUnguarded(event));
    }

    private static void onChunkLoadUnguarded(ChunkEvent.Load event)
    {
        if (event.getLevel() instanceof ClientLevel level && event.getChunk() instanceof LevelChunk chunk)
        {
            LevelSlabs slabs = slabs(level);
            ChunkPos pos = chunk.getPos();
            slabs.loadedChunks.put(pos.toLong(), isFar(level, pos.getMinBlockX(), pos.getMinBlockZ(), pos.getMaxBlockX(), pos.getMaxBlockZ()));
            scan(level, slabs, chunk);
        }
    }

    /** The last look at a chunk before it leaves: from now on it's drawn from what's stored */
    @SubscribeEvent
    public static void onChunkUnload(ChunkEvent.Unload event)
    {
        guard("onChunkUnload", () -> onChunkUnloadUnguarded(event));
    }

    private static void onChunkUnloadUnguarded(ChunkEvent.Unload event)
    {
        if (event.getLevel() instanceof ClientLevel level && event.getChunk() instanceof LevelChunk chunk)
        {
            LevelSlabs slabs = slabs(level);
            slabs.loadedChunks.remove(chunk.getPos().toLong());
            scan(level, slabs, chunk);
        }
    }

    /** Load the stored slabs as soon as the level exists, so they're ready when DH knows the level */
    @SubscribeEvent
    public static void onLevelLoad(LevelEvent.Load event)
    {
        guard("onLevelLoad", () -> onLevelLoadUnguarded(event));
    }

    private static void onLevelLoadUnguarded(LevelEvent.Load event)
    {
        if (event.getLevel() instanceof ClientLevel level)
        {
            slabs(level);
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event)
    {
        guard("onLevelUnload", () -> onLevelUnloadUnguarded(event));
    }

    private static void onLevelUnloadUnguarded(LevelEvent.Unload event)
    {
        if (!(event.getLevel() instanceof ClientLevel level))
        {
            return;
        }
        LevelSlabs slabs = LEVELS.remove(level);
        if (slabs == null)
        {
            return;
        }
        // Chunks still loaded at this point don't get an unload event of their own
        for (long chunkKey : slabs.loadedChunks.keySet())
        {
            if (level.getChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), ChunkStatus.FULL, false) instanceof LevelChunk chunk)
            {
                slabs.store.scanChunk(level, chunk);
            }
        }
        slabs.store.saveIfDirty(slabs.saveFolder);
        removeAllGroups(slabs);
    }

    private static void scan(ClientLevel level, LevelSlabs slabs, LevelChunk chunk)
    {
        try
        {
            if (slabs.store.scanChunk(level, chunk))
            {
                rebuild(level, slabs, chunk.getPos().toLong());
            }
        }
        catch (RuntimeException e)
        {
            FBLodCompat.LOGGER.warn("Couldn't scan chunk {} for slabs and panels", chunk.getPos(), e);
        }
    }

    /** Replaces a chunk's box groups with ones built from what's stored now */
    private static void rebuild(ClientLevel level, LevelSlabs slabs, long chunk)
    {
        IDhApiCustomRenderRegister register = register(slabs);
        List<IDhApiRenderableBoxGroup> old = slabs.groups.remove(chunk);
        if (register == null)
        {
            return;
        }
        if (old != null)
        {
            old.forEach(group -> register.remove(group.getId()));
        }
        IDhApiCustomRenderObjectFactory factory = DhApi.Delayed.customRenderObjectFactory;
        List<DhApiRenderableBox> boxes = SlabBoxes.build(slabs.store.slabs(chunk));
        if (factory == null || boxes.isEmpty())
        {
            return;
        }
        List<DhApiRenderableBox> opaque = boxes.stream().filter(box -> box.color.getAlpha() == 255).toList();
        List<DhApiRenderableBox> seeThrough = boxes.stream().filter(box -> box.color.getAlpha() < 255).toList();
        int chunkX = ChunkPos.getX(chunk);
        int chunkZ = ChunkPos.getZ(chunk);
        boolean far = isFar(level, chunkX << 4, chunkZ << 4, (chunkX << 4) + 15, (chunkZ << 4) + 15);
        List<IDhApiRenderableBoxGroup> groups = new ArrayList<>(2);
        if (!opaque.isEmpty())
        {
            String id = String.format(Locale.ROOT, "%s:slabs_%d_%d", FBLodCompat.MOD_ID, chunkX, chunkZ);
            IDhApiRenderableBoxGroup group = factory.createAbsolutePositionedGroup(id, opaque);
            group.setPreRenderFunc(DEPTH_WRITES_ON);
            groups.add(group);
        }
        if (!seeThrough.isEmpty())
        {
            String id = String.format(Locale.ROOT, "%s:glass_%d_%d", FBLodCompat.MOD_ID, chunkX, chunkZ);
            IDhApiRenderableBoxGroup glass = factory.createAbsolutePositionedGroup(id, seeThrough);
            // See-through boxes must not hide what's behind them in the depth buffer: DH draws groups in no
            // particular order, so something behind the glass may only be drawn after it
            // (DH calls the pre-render hook even for groups it then skips without calling the post-render one, so
            // only an active group turns depth writes off, every opaque group turns them back on, and so does the
            // end of DH's box pass)
            glass.setPreRenderFunc(param ->
            {
                if (glass.isActive())
                {
                    GL11.glDepthMask(false);
                }
            });
            glass.setPostRenderFunc(param -> GL11.glDepthMask(true));
            groups.add(glass);
        }
        for (IDhApiRenderableBoxGroup group : groups)
        {
            group.setActive(far);
            register.add(group);
        }
        slabs.groups.put(chunk, groups);
    }

    /**
     * DH's box register for the level, or null while DH has no level or is tearing it down (when leaving a world DH
     * unloads its level before Minecraft does, and the register is gone by then)
     */
    @Nullable
    private static IDhApiCustomRenderRegister register(LevelSlabs slabs)
    {
        IDhApiLevelWrapper dhLevel = slabs.dhLevel;
        if (dhLevel == null)
        {
            return null;
        }
        try
        {
            return dhLevel.getRenderRegister();
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }

    private static void removeAllGroups(LevelSlabs slabs)
    {
        IDhApiCustomRenderRegister register = register(slabs);
        if (register != null)
        {
            try
            {
                for (List<IDhApiRenderableBoxGroup> groups : slabs.groups.values())
                {
                    groups.forEach(group -> register.remove(group.getId()));
                }
            }
            catch (RuntimeException e)
            {
                FBLodCompat.LOGGER.debug("DH's box register went away while removing boxes", e);
            }
        }
        slabs.groups.clear();
    }

    /**
     * Every tick: a loaded chunk that just crossed the handoff gets rescanned, so its slabs are current at the
     * moment their boxes take over (newly built ones included); then every box group is switched on or off
     */
    private static void updateHandoff(ClientLevel level, LevelSlabs slabs)
    {
        for (Map.Entry<Long, Boolean> entry : slabs.loadedChunks.entrySet())
        {
            long key = entry.getKey();
            int minX = ChunkPos.getX(key) << 4;
            int minZ = ChunkPos.getZ(key) << 4;
            boolean far = isFar(level, minX, minZ, minX + 15, minZ + 15);
            if (far && !entry.getValue() &&
                level.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false) instanceof LevelChunk chunk)
            {
                scan(level, slabs, chunk);
            }
            entry.setValue(far);
        }
        slabs.groups.forEach((chunk, groups) ->
        {
            int minX = ChunkPos.getX(chunk) << 4;
            int minZ = ChunkPos.getZ(chunk) << 4;
            boolean far = isFar(level, minX, minZ, minX + 15, minZ + 15);
            for (IDhApiRenderableBoxGroup group : groups)
            {
                if (group.isActive() != far)
                {
                    group.setActive(far);
                }
            }
        });
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event)
    {
        guard("onClientTick", () -> onClientTickUnguarded(event));
    }

    private static void onClientTickUnguarded(TickEvent.ClientTickEvent event)
    {
        if (event.phase != TickEvent.Phase.END)
        {
            return;
        }
        ticks++;
        if (ticks % ATTACH_INTERVAL_TICKS == 0)
        {
            LEVELS.forEach((level, slabs) ->
            {
                if (slabs.dhLevel == null)
                {
                    IDhApiLevelWrapper wrapper = findDhLevel(level);
                    if (wrapper != null)
                    {
                        attach(level, slabs, wrapper);
                    }
                }
            });
        }
        fadeStart = DhFade.fadeStart();
        LEVELS.forEach(ClientSlabs::updateHandoff);
        if (ticks % SAVE_INTERVAL_TICKS == 0)
        {
            for (LevelSlabs slabs : LEVELS.values())
            {
                slabs.store.saveIfDirty(slabs.saveFolder);
            }
        }
    }

    /** The boxes take over this much before DH's fade starts, so they're there as soon as the real blocks start fading */
    private static final double HANDOFF_MARGIN = 16.0;

    /**
     * Whether the boxes for the block area minX..maxX, minZ..maxZ should be drawn instead of the real blocks.
     * <p>
     * DH fades Minecraft's blocks out in favor of its own image (which the boxes are part of) from a distance it
     * works out itself (see {@link DhFade}). The boxes take over as soon as any part of the area comes within
     * {@link #HANDOFF_MARGIN} of that fade, so they're behind the real blocks before those start fading and nothing
     * goes missing. Minecraft (and Embeddium) also only draw a chunk once it and all eight chunks around it are
     * loaded, so where that's not the case the boxes are drawn too.
     */
    private static boolean isFar(ClientLevel level, int minX, int minZ, int maxX, int maxZ)
    {
        Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        double handoff = Math.max(0, fadeStart - HANDOFF_MARGIN);
        double dx = Math.max(Math.abs(camera.x - minX), Math.abs(camera.x - (maxX + 1)));
        double dz = Math.max(Math.abs(camera.z - minZ), Math.abs(camera.z - (maxZ + 1)));
        if (dx * dx + dz * dz >= handoff * handoff)
        {
            return true;
        }
        for (int x = (minX >> 4) - 1; x <= (maxX >> 4) + 1; x++)
        {
            for (int z = (minZ >> 4) - 1; z <= (maxZ >> 4) + 1; z++)
            {
                if (!level.getChunkSource().hasChunk(x, z))
                {
                    return true;
                }
            }
        }
        return false;
    }

    /** The mod must never take the game down: errors in its event handlers are logged once per handler */
    private static final Set<String> FAILED_HANDLERS = ConcurrentHashMap.newKeySet();

    private static void guard(String handler, Runnable body)
    {
        try
        {
            body.run();
        }
        catch (RuntimeException e)
        {
            if (FAILED_HANDLERS.add(handler))
            {
                FBLodCompat.LOGGER.error("Far slabs: {} failed, the game continues (logged once)", handler, e);
            }
        }
    }

    private ClientSlabs() { }
}
