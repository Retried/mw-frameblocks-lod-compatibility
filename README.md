# FramedBlocks LOD Compat

Makes [Distant Horizons](https://modrinth.com/mod/distanthorizons) draw FramedBlocks blocks in the camo they wear
instead of the bare wooden frame.

This branch targets the [Valhelsia 5](https://www.curseforge.com/minecraft/modpacks/valhelsia-5) modpack (version
5.3.0) with Distant Horizons added on top, so players keep the pack's own client versions:

- Minecraft 1.19.2, Forge 43.3+ (Valhelsia 5.3.0 ships 43.3.8)
- FramedBlocks 6.8.x (Valhelsia 5.3.0 ships 6.8.6)
- Distant Horizons 3.3+ for 1.19.2, built against 3.4.1 (uses `DhApiChunkProcessingEvent`, which exists since DH 2.3.5)

## How it works

DH builds its far terrain from block states only. To DH, a framed block is just `framedblocks:framed_*`, and its
plain texture is the wooden frame. The camo lives in the block entity, which DH never reads.

The mod listens to DH's chunk processing event. For each framed block, it replaces the block DH stores with the
camo block, so the LOD gets the camo's color and opacity. For two-camo blocks it uses the first camo, or the second
if the first is empty.

Block entities can only be read on the game thread. The first framed block DH meets in a chunk triggers one
snapshot of every framed camo in that chunk, taken on the game thread. The rest of the chunk is answered from that
snapshot, which is also kept as a fallback for when DH processes a chunk that is unloading.

## Slabs and panels

DH's terrain only knows whole blocks, so slabs and panels would be full cubes. Where DH can draw extra objects
(Windows/Linux), these blocks are left out of DH's terrain and the client draws their real shape (the block's outline,
in every orientation) as boxes in their colour (a framed block's camo):

- vanilla half slabs
- every framed block whose shape isn't a full cube: slabs and panels with all their variants (centered, divided,
  edge, corner), slopes (as FramedBlocks' stepped shape), boards, stairs and so on
- full framed blocks made of two differently shaped parts (double slabs and panels, divided slabs, panels and
  stairs, double stairs): each part in its own camo's colour

Boxes that continue along x with the same shape and colour are merged per row. They are remembered per chunk and
saved in `<game dir>/fblodcompat/<world or server>/<dimension>/`, so far-away chunks that aren't loaded keep them.
Within the vanilla render distance they're switched off, because the real blocks are drawn there.

**On macOS** DH doesn't draw custom boxes at all (it disables its "generic rendering" there, clouds and beacon beams
included), so these blocks stay as DH draws them there (full blocks, in their camo).

## Limits

- Only chunks that were loaded since the mod was installed get camo colors. Far terrain DH already saved keeps the
  frame look until those chunks are loaded again.
- Install it everywhere DH builds LODs. That means the client, and also the server if the server runs DH and
  sends LODs to players. The mod adds no blocks, so clients and servers don't have to match.

## Building

Needs JDK 17 for the mod itself. ModDevGradle runs its own Minecraft setup tool on Java 21: if no JDK 21 is
installed, Gradle downloads one on the first build (through the foojay toolchain resolver).

```powershell
./gradlew.bat build
```

The jar ends up in `build/libs/` (`fb-lod-compat-1.19.2-<version>.jar`). There's no dev run: DH, like much of the
modpack, doesn't run in the dev environment. Test it in a copy of the modpack instance.

## Credits

The original mod is by [jmaasy](https://github.com/Jmaasy), written for Minecraft 1.20.1 with the SpaceNerds
FramedBlocks addon: [Jmaasy/spacenerds-frameblocks-lod-compatibility](https://github.com/Jmaasy/spacenerds-frameblocks-lod-compatibility).
This fork ports it to 1.19.2 for Valhelsia 5 and drops the SpaceNerds and JourneyMap parts.

## License

MIT, see [LICENSE](LICENSE).
