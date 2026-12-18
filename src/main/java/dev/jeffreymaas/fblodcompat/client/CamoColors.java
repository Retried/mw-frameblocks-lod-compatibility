package dev.jeffreymaas.fblodcompat.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.model.data.ModelData;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The color a block shows from above: the average of its top face's texture, tinted the way the game tints that
 * face at that position (grass and leaves by biome, for example). Taking the top face matters for blocks whose
 * sides look different from their top: a grass block's particle and side textures are mostly dirt.
 */
public final class CamoColors
{
    /**
     * Per block state: the top face's average color, the tint index to apply (-1 for none), and how opaque the
     * face is (0..255, from the texture's transparent pixels: low for glass)
     */
    private record Top(int rgb, int tintIndex, int alpha) { }

    /** See-through faces never drop below this opacity, so glass stays faintly visible */
    private static final int MIN_ALPHA = 80;
    /** Faces at least this opaque count as fully opaque */
    private static final int OPAQUE_ALPHA = 242;

    private static final Map<BlockState, Top> TOPS = new ConcurrentHashMap<>();

    /** @return The color with its opacity as {@code 0xAARRGGBB}: see-through for glass, ice and the like */
    public static int argbOf(BlockState state, @Nullable BlockAndTintGetter level, @Nullable BlockPos pos)
    {
        int alpha = TOPS.computeIfAbsent(state, CamoColors::topOf).alpha();
        return alpha << 24 | colorOf(state, level, pos);
    }

    /** @return The color as {@code 0xRRGGBB} */
    public static int colorOf(BlockState state, @Nullable BlockAndTintGetter level, @Nullable BlockPos pos)
    {
        Top top = TOPS.computeIfAbsent(state, CamoColors::topOf);
        if (top.tintIndex() < 0)
        {
            return top.rgb();
        }
        int tint = Minecraft.getInstance().getBlockColors().getColor(state, level, pos, top.tintIndex());
        if (tint == -1)
        {
            return top.rgb();
        }
        int rgb = top.rgb();
        int r = ((rgb >> 16) & 0xFF) * ((tint >> 16) & 0xFF) / 255;
        int g = ((rgb >> 8) & 0xFF) * ((tint >> 8) & 0xFF) / 255;
        int b = (rgb & 0xFF) * (tint & 0xFF) / 255;
        return (r << 16) | (g << 8) | b;
    }

    /** The top face's quads, or the particle texture for models without one */
    private static Top topOf(BlockState state)
    {
        try
        {
            BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            RandomSource random = RandomSource.create(42L);
            List<BakedQuad> quads = model.getQuads(state, Direction.UP, random, ModelData.EMPTY, null);
            if (quads.isEmpty())
            {
                quads = model.getQuads(state, null, random, ModelData.EMPTY, null).stream()
                        .filter(quad -> quad.getDirection() == Direction.UP)
                        .toList();
            }
            if (!quads.isEmpty())
            {
                // The last tinted quad wins: grass draws an untinted base and a tinted overlay, the tint belongs to the top
                BakedQuad main = quads.get(0);
                for (BakedQuad quad : quads)
                {
                    if (quad.isTinted())
                    {
                        main = quad;
                    }
                }
                Integer rgb = average(main.getSprite());
                if (rgb != null)
                {
                    return new Top(rgb, main.isTinted() ? main.getTintIndex() : -1, opacity(main.getSprite()));
                }
            }
            TextureAtlasSprite particleIcon = model.getParticleIcon(ModelData.EMPTY);
            Integer particle = average(particleIcon);
            if (particle != null)
            {
                return new Top(particle, -1, opacity(particleIcon));
            }
        }
        catch (RuntimeException ignored)
        {
            // Fall through to the map color
        }
        try
        {
            return new Top(state.getMapColor(null, BlockPos.ZERO).col, -1, 255);
        }
        catch (RuntimeException e)
        {
            return new Top(0x808080, -1, 255);
        }
    }

    /** How opaque a sprite is on average over all its pixels (0..255), clamped to see-through or fully opaque */
    private static int opacity(TextureAtlasSprite sprite)
    {
        int width = sprite.getWidth();
        int height = sprite.getHeight();
        long sum = 0;
        for (int x = 0; x < width; x++)
        {
            for (int y = 0; y < height; y++)
            {
                sum += (sprite.getPixelRGBA(0, x, y) >>> 24) & 0xFF;
            }
        }
        int alpha = (int) (sum / Math.max(1, (long) width * height));
        return alpha >= OPAQUE_ALPHA ? 255 : Math.max(MIN_ALPHA, alpha);
    }

    /** The average of a sprite's mostly opaque pixels, or null if it has none */
    @Nullable
    private static Integer average(TextureAtlasSprite sprite)
    {
        int width = sprite.getWidth();
        int height = sprite.getHeight();
        long r = 0, g = 0, b = 0, count = 0;
        for (int x = 0; x < width; x++)
        {
            for (int y = 0; y < height; y++)
            {
                // NativeImage pixels are ABGR
                int abgr = sprite.getPixelRGBA(0, x, y);
                if (((abgr >>> 24) & 0xFF) < 128)
                {
                    continue;
                }
                r += abgr & 0xFF;
                g += (abgr >> 8) & 0xFF;
                b += (abgr >> 16) & 0xFF;
                count++;
            }
        }
        if (count == 0)
        {
            return null;
        }
        return (int) (r / count) << 16 | (int) (g / count) << 8 | (int) (b / count);
    }

    private CamoColors() { }
}
