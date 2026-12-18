package dev.jeffreymaas.fblodcompat;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Tuple;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import xfacthd.framedblocks.api.block.IFramedBlock;
import xfacthd.framedblocks.common.block.AbstractFramedDoubleBlock;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slabs, panels and every other partial framed block in DH's far terrain. DH only knows whole blocks, so they would be full cubes.
 * Where DH can draw extra objects, they are left out of the terrain (air) and the client draws their real shape as
 * boxes (client.ClientSlabs); on macOS DH can't, so there they stay as DH draws them.
 */
public final class SlabLod
{
    /** DH skips all extra-object rendering (its "generic rendering") on macOS */
    public static final boolean GENERIC_RENDERING = !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    private static final Map<BlockState, Boolean> PARTIAL = new ConcurrentHashMap<>();
    private static final Map<BlockState, int[]> BOXES = new ConcurrentHashMap<>();
    /** Per two-camo block state: the boxes of its first and second part, or NO_PARTS if it can't be split */
    private static final Map<BlockState, int[][]> PART_BOXES = new ConcurrentHashMap<>();
    private static final int[][] NO_PARTS = new int[0][];

    /**
     * Vanilla half slabs, every framed block (FramedBlocks and addons) whose shape isn't a full cube (slabs,
     * panels, their centered and divided variants, slopes, boards, stairs and so on), and full framed cubes made
     * of two differently shaped parts
     */
    public static boolean isPartial(BlockState state)
    {
        if (state.getBlock() instanceof SlabBlock)
        {
            return state.getValue(SlabBlock.TYPE) != SlabType.DOUBLE;
        }
        if (!(state.getBlock() instanceof IFramedBlock))
        {
            return false;
        }
        return PARTIAL.computeIfAbsent(state, SlabLod::isPartialShape);
    }

    private static boolean isPartialShape(BlockState state)
    {
        try
        {
            VoxelShape shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty())
            {
                return false;
            }
            // Full cubes too when they're made of two differently shaped parts (double slabs and panels, divided
            // blocks, double stairs): DH's terrain could only show one of their camos
            return !Block.isShapeFullBlock(shape) || partBoxes(state) != null;
        }
        catch (RuntimeException e)
        {
            return false;
        }
    }

    /**
     * For a framed double block (two camos): the boxes of its two parts, {@code [first camo, second camo]}, each
     * part's shape cut to the block's own outline. Null for other blocks, and for double blocks whose parts both
     * cover the whole block (their halves aren't separate shapes): those keep one color.
     * <p>
     * FramedBlocks 6 (1.19.2) keeps the two part states of every double block state in one table, filled at
     * startup; any other state is refused with an exception, which is cached here as "no parts".
     */
    @Nullable
    public static int[][] partBoxes(BlockState state)
    {
        if (!(state.getBlock() instanceof IFramedBlock))
        {
            return null;
        }
        int[][] parts = PART_BOXES.computeIfAbsent(state, s ->
        {
            try
            {
                VoxelShape outline = s.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                Tuple<BlockState, BlockState> pair = AbstractFramedDoubleBlock.getStatePair(s);
                VoxelShape one = Shapes.join(outline, pair.getA().getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), BooleanOp.AND);
                VoxelShape two = Shapes.join(outline, pair.getB().getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), BooleanOp.AND);
                boolean oneIsAll = !Shapes.joinIsNotEmpty(outline, one, BooleanOp.ONLY_FIRST);
                boolean twoIsAll = !Shapes.joinIsNotEmpty(outline, two, BooleanOp.ONLY_FIRST);
                if (one.isEmpty() || two.isEmpty() || (oneIsAll && twoIsAll))
                {
                    return NO_PARTS;
                }
                // Where the parts overlap, the first one wins
                two = Shapes.join(two, one, BooleanOp.ONLY_FIRST);
                return new int[][] { pack(one), pack(two) };
            }
            catch (RuntimeException e)
            {
                return NO_PARTS;
            }
        });
        return parts == NO_PARTS ? null : parts;
    }

    private static int[] pack(VoxelShape shape)
    {
        List<AABB> aabbs = shape.toAabbs();
        int[] packed = new int[aabbs.size()];
        for (int i = 0; i < aabbs.size(); i++)
        {
            AABB box = aabbs.get(i);
            packed[i] = packBox(px(box.minX), px(box.minY), px(box.minZ), px(box.maxX), px(box.maxY), px(box.maxZ));
        }
        return packed;
    }

    /**
     * The block's shape as boxes in pixels, each packed by {@link #packBox}. Taken from the block's outline shape,
     * so every orientation and variant comes out at its real size and place.
     */
    public static int[] boxes(BlockState state)
    {
        return BOXES.computeIfAbsent(state, s -> pack(s.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)));
    }

    private static int px(double coordinate)
    {
        return Math.max(0, Math.min(16, (int) Math.round(coordinate * 16)));
    }

    /** Six 5-bit pixel coordinates (0..16): minX, minY, minZ, maxX, maxY, maxZ */
    public static int packBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ)
    {
        return minX | minY << 5 | minZ << 10 | maxX << 15 | maxY << 20 | maxZ << 25;
    }

    /** The coordinate {@code index} (0 = minX .. 5 = maxZ) of a packed box, in pixels */
    public static int boxCoordinate(int box, int index)
    {
        return (box >> (5 * index)) & 31;
    }

    private SlabLod() { }
}
