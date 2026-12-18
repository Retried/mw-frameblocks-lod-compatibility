package dev.jeffreymaas.fblodcompat;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;
import xfacthd.framedblocks.api.block.FramedBlockEntity;
import xfacthd.framedblocks.api.data.CamoContainer;
import xfacthd.framedblocks.common.blockentity.FramedDoubleBlockEntity;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Finds the camo of framed blocks for DH's worker threads. Block entities may only be read on the game thread,
 * so the first lookup in a chunk takes a snapshot of all framed camos in that chunk on the game thread; the rest
 * of the chunk is answered from that snapshot.
 * <p>
 * Snapshots are kept per chunk: when DH processes a chunk that is no longer loaded (for example while it unloads),
 * the last known camos are used, so the LOD doesn't fall back to the frame. Camos can only change while a chunk
 * is loaded, and then the snapshot gets refreshed.
 */
final class CamoLookup
{
    /** DH fires the event for every block of a chunk in quick succession; a newer pass takes a fresh snapshot */
    private static final long SNAPSHOT_MAX_AGE_MS = 2000L;
    private static final long GAME_THREAD_TIMEOUT_MS = 2000L;

    /**
     * What a snapshot knows about one chunk: per framed block, its first camo, or for a double block whose first
     * half is bare, its second
     */
    private record ChunkData(Long2ObjectOpenHashMap<BlockState> camos) { }

    /** {@code data} is null for a chunk that was never readable */
    private record Snapshot(long takenAt, @Nullable ChunkData data) { }

    private static final Map<Level, Map<Long, Snapshot>> SNAPSHOTS = new WeakHashMap<>();

    /** @return The camo DH should draw for the framed block at {@code pos}, or null if it's bare or unknown */
    @Nullable
    static BlockState getCamo(Level level, BlockPos pos)
    {
        ChunkData data = chunkData(level, pos);
        return data == null ? null : data.camos().get(pos.asLong());
    }

    @Nullable
    private static ChunkData chunkData(Level level, BlockPos pos)
    {
        long chunkKey = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        Map<Long, Snapshot> levelSnapshots = snapshotsOf(level);
        Snapshot snapshot = levelSnapshots.get(chunkKey);
        long now = System.currentTimeMillis();
        if (snapshot == null || now - snapshot.takenAt() > SNAPSHOT_MAX_AGE_MS)
        {
            ChunkData data = takeSnapshot(level, pos.getX() >> 4, pos.getZ() >> 4);
            // Not loaded (or no answer): keep what was known, and don't ask the game thread again for every block
            snapshot = new Snapshot(now, data != null ? data : snapshot != null ? snapshot.data() : null);
            levelSnapshots.put(chunkKey, snapshot);
        }
        return snapshot.data();
    }

    private static Map<Long, Snapshot> snapshotsOf(Level level)
    {
        synchronized (SNAPSHOTS)
        {
            return SNAPSHOTS.computeIfAbsent(level, l -> new ConcurrentHashMap<>());
        }
    }

    /** @return What's known about the chunk, or null if it isn't loaded (or the game thread didn't answer) */
    @Nullable
    private static ChunkData takeSnapshot(Level level, int chunkX, int chunkZ)
    {
        BlockableEventLoop<?> gameThread = level instanceof ServerLevel serverLevel
                ? serverLevel.getServer()
                : ClientAccess.gameThread();
        if (gameThread.isSameThread())
        {
            return readChunk(level, chunkX, chunkZ);
        }
        try
        {
            return CompletableFuture.supplyAsync(() -> readChunk(level, chunkX, chunkZ), gameThread)
                    .get(GAME_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        catch (Exception e)
        {
            // Game thread busy or shutting down: use what we know
            return null;
        }
    }

    /** Game thread only */
    @Nullable
    private static ChunkData readChunk(Level level, int chunkX, int chunkZ)
    {
        if (!(level.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false) instanceof LevelChunk chunk))
        {
            return null;
        }
        Long2ObjectOpenHashMap<BlockState> camos = new Long2ObjectOpenHashMap<>();
        for (BlockEntity be : chunk.getBlockEntities().values())
        {
            if (be instanceof FramedBlockEntity framed)
            {
                BlockState camo = camoOf(framed);
                if (camo != null)
                {
                    camos.put(be.getBlockPos().asLong(), camo);
                }
            }
        }
        return new ChunkData(camos);
    }

    /** The first camo, or for a double block whose first half is bare, the second */
    @Nullable
    private static BlockState camoOf(FramedBlockEntity be)
    {
        CamoContainer camo = be.getCamo();
        if (camo.isEmpty() && be instanceof FramedDoubleBlockEntity doubleBe)
        {
            camo = doubleBe.getCamoTwo();
        }
        return camo.isEmpty() ? null : camo.getState();
    }

    private CamoLookup() { }
}
