package dev.jeffreymaas.fblodcompat.client;

import dev.jeffreymaas.fblodcompat.FBLodCompat;
import dev.jeffreymaas.fblodcompat.SlabLod;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;
import xfacthd.framedblocks.api.block.FramedBlockEntity;
import xfacthd.framedblocks.api.data.CamoContainer;
import xfacthd.framedblocks.common.blockentity.FramedDoubleBlockEntity;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every slab, panel or board (see {@link SlabLod}) the player has seen in one level, per chunk, as its shape's boxes
 * with their colors (a two-camo block as its two parts in their own camo's color), so they can be drawn far away where their chunks aren't loaded. Saved in
 * {@code <game dir>/fblodcompat/<world or server>/<dimension>/}.
 * Game thread only.
 */
final class SlabStore
{
    private static final String FILE_NAME = "fblodcompat_slabs.dat";
    private static final int FORMAT = 3;
    /** FramedBlocks' bare frame, opaque */
    private static final int FRAME_COLOR = 0xFF9C7A4E;

    /** One box of a block's shape: its position, the box packed by {@link SlabLod#packBox}, and its color with opacity ({@code 0xAARRGGBB}) */
    record Slab(long pos, int box, int color) { }

    private final Map<Long, List<Slab>> byChunk = new HashMap<>();
    private boolean dirty = false;

    /** Replaces what's known about a chunk with its current slabs and panels, returns whether anything changed */
    boolean scanChunk(Level level, LevelChunk chunk)
    {
        List<Slab> found = new ArrayList<>();
        LevelChunkSection[] sections = chunk.getSections();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < sections.length; i++)
        {
            LevelChunkSection section = sections[i];
            if (section.hasOnlyAir() || !section.getStates().maybeHas(SlabLod::isPartial))
            {
                continue;
            }
            int sectionY = chunk.getSectionYFromSectionIndex(i) << 4;
            for (int y = 0; y < 16; y++)
            {
                for (int z = 0; z < 16; z++)
                {
                    for (int x = 0; x < 16; x++)
                    {
                        BlockState state = section.getBlockState(x, y, z);
                        if (SlabLod.isPartial(state))
                        {
                            pos.set(minX + x, sectionY + y, minZ + z);
                            addBlock(found, level, chunk, pos, state);
                        }
                    }
                }
            }
        }

        long key = chunk.getPos().toLong();
        List<Slab> known = byChunk.getOrDefault(key, List.of());
        if (known.equals(found))
        {
            return false;
        }
        if (found.isEmpty())
        {
            byChunk.remove(key);
        }
        else
        {
            byChunk.put(key, List.copyOf(found));
        }
        dirty = true;
        return true;
    }

    /** A block's boxes: a two-camo block as its two parts in their own colors, anything else in one color */
    private static void addBlock(List<Slab> found, Level level, LevelChunk chunk, BlockPos pos, BlockState state)
    {
        int[][] parts = SlabLod.partBoxes(state);
        if (parts != null && chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) instanceof FramedDoubleBlockEntity doubleBe)
        {
            int[] colors = { camoColor(doubleBe.getCamo(), level, pos), camoColor(doubleBe.getCamoTwo(), level, pos) };
            for (int part = 0; part < 2; part++)
            {
                for (int box : parts[part])
                {
                    found.add(new Slab(pos.asLong(), box, colors[part]));
                }
            }
            return;
        }
        int color = colorOf(level, chunk, pos, state);
        for (int box : SlabLod.boxes(state))
        {
            found.add(new Slab(pos.asLong(), box, color));
        }
    }

    private static int camoColor(CamoContainer camo, Level level, BlockPos pos)
    {
        return camo.isEmpty() ? FRAME_COLOR : CamoColors.argbOf(camo.getState(), level, pos);
    }

    /** A framed slab's camo, or a vanilla slab's own (full block) look */
    private static int colorOf(Level level, LevelChunk chunk, BlockPos pos, BlockState state)
    {
        if (state.getBlock() instanceof SlabBlock)
        {
            return CamoColors.argbOf(state.setValue(SlabBlock.TYPE, SlabType.DOUBLE), level, pos);
        }
        if (chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) instanceof FramedBlockEntity framed)
        {
            CamoContainer camo = framed.getCamo();
            if (camo.isEmpty() && framed instanceof FramedDoubleBlockEntity doubleBe)
            {
                camo = doubleBe.getCamoTwo();
            }
            if (!camo.isEmpty())
            {
                return CamoColors.argbOf(camo.getState(), level, pos);
            }
        }
        return FRAME_COLOR;
    }

    Set<Long> chunks()
    {
        return byChunk.keySet();
    }

    List<Slab> slabs(long chunk)
    {
        return byChunk.getOrDefault(chunk, List.of());
    }

    void load(@Nullable File folder)
    {
        File file = folder == null ? null : new File(folder, FILE_NAME);
        if (file == null || !file.isFile())
        {
            return;
        }
        try
        {
            CompoundTag root = NbtIo.readCompressed(file);
            if (root.getInt("format") != FORMAT)
            {
                // Older lists have other contents (top/bottom only, colors without opacity): start over, chunks get
                // rescanned as they load
                return;
            }
            ListTag chunks = root.getList("chunks", Tag.TAG_COMPOUND);
            for (int i = 0; i < chunks.size(); i++)
            {
                CompoundTag chunk = chunks.getCompound(i);
                long[] positions = chunk.getLongArray("pos");
                int[] colors = chunk.getIntArray("color");
                int[] boxes = chunk.getIntArray("box");
                List<Slab> slabs = new ArrayList<>(positions.length);
                for (int j = 0; j < positions.length && j < colors.length && j < boxes.length; j++)
                {
                    slabs.add(new Slab(positions[j], boxes[j], colors[j]));
                }
                // Chunks scanned this session are newer than the file
                byChunk.putIfAbsent(chunk.getLong("chunk"), List.copyOf(slabs));
            }
        }
        catch (IOException | RuntimeException e)
        {
            FBLodCompat.LOGGER.warn("Couldn't read the slab list {}", file, e);
        }
    }

    void saveIfDirty(@Nullable File folder)
    {
        if (!dirty || folder == null)
        {
            return;
        }
        ListTag chunks = new ListTag();
        byChunk.forEach((key, slabs) ->
        {
            long[] positions = new long[slabs.size()];
            int[] colors = new int[slabs.size()];
            int[] boxes = new int[slabs.size()];
            for (int j = 0; j < slabs.size(); j++)
            {
                positions[j] = slabs.get(j).pos();
                colors[j] = slabs.get(j).color();
                boxes[j] = slabs.get(j).box();
            }
            CompoundTag chunk = new CompoundTag();
            chunk.putLong("chunk", key);
            chunk.putLongArray("pos", positions);
            chunk.putIntArray("color", colors);
            chunk.putIntArray("box", boxes);
            chunks.add(chunk);
        });
        CompoundTag root = new CompoundTag();
        root.putInt("format", FORMAT);
        root.put("chunks", chunks);
        File file = new File(folder, FILE_NAME);
        try
        {
            folder.mkdirs();
            File temp = new File(file.getPath() + ".tmp");
            NbtIo.writeCompressed(root, temp);
            if (file.exists() && !file.delete())
            {
                throw new IOException("Couldn't replace " + file);
            }
            if (!temp.renameTo(file))
            {
                throw new IOException("Couldn't move " + temp + " to " + file);
            }
            dirty = false;
        }
        catch (IOException e)
        {
            FBLodCompat.LOGGER.warn("Couldn't save the slab list {}", file, e);
        }
    }
}
