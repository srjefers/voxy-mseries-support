# Compatibility with other mods

Which mods have been tried together with this Apple Silicon port of Voxy, and how they did. This page is
updated after each test session. Progress and discussion are in
[#13](https://github.com/srjefers/voxy-mseries-support/issues/13).

A mod that is not listed has not been tried yet. It may well work: Voxy builds its far terrain (LODs) from
the blocks and block models in the world, whatever generated them.

Last updated: 2026-12-02.

## Status marks

| Mark | Meaning |
|---|---|
| ✅ | Works: every step of the test passed |
| ⚠️ | Works, with issues: playable; the issues are linked |
| ❌ | Does not work: crashes, or no usable far terrain |
| 🔜 | Planned: not tested yet |

The **Source** column says where a result comes from: **tested** with the steps below, **reported** by a
player in an issue, or a **static check** of the jars without running the game.

## How mods are tested

- Apple M4 Max (48 GB), macOS 27, the official Minecraft launcher with its Java 21.
- Minecraft 1.21.11, Fabric Loader 0.18.2 (0.18.6 in runs with C2ME), Fabric API 0.140.0+1.21.11, Sodium
  `mc1.21.11-0.8.1`, Voxy `0.2.8-alpha-metal.2`, Chunky 1.4.55 and JourneyMap 6.0.0 for the map.
  Minecraft's render distance is 16. 6 GB of Java memory (`-Xmx6G`), 8 GB for Terrain Diffusion. No
  shader pack, unless a row says so.
- Each mod gets its own launcher installation and a new world with the same seed as the vanilla reference
  world, so differences come from the mod.
- World generation speed-ups were tested along the way, each time in a new world with the same seed: C2ME
  and Lithium together, on the vanilla world and on each terrain mod. Terratonic, Lithosphere and Tellus
  ran once, without them.

The steps:

1. The game starts and reaches the title screen.
2. A new world loads and far terrain (LODs) appears.
3. Chunky pre-generates a 1,000-block radius (500 for slow generators), and the LODs fill in as it runs.
4. Far terrain is checked from the ground, from Y 175 looking down, at the highest mountain and at the
   coast: holes, seams or rings where normal chunks end, flicker, wrong colours.
5. Blocks that only the mod adds look the same up close and as LODs.
6. LODs cover the full height of the terrain.
7. Frame rate and memory are compared with the vanilla world.
8. After leaving and rejoining the world, the LODs load back from disk.
9. The log passes `scripts/testing/log-check.sh`.

## Terrain generation

| Mod | Version tested | What it changes | Status | Source | Notes |
|---|---|---|---|---|---|
| Tectonic | 3.0.19, with Lithostitched 1.7.2 | Terrain shape: higher mountains, deeper valleys | ✅ | Tested | Tectonic needs Lithostitched. Passed on its own, with C2ME + Lithium, and in a world with `max_y` 640 (what used to be the *Increased Height* option): the LODs cover the full height |
| Terralith | 2.6.1, with Lithostitched 1.7.2 | About 100 biomes, vanilla blocks only | ⚠️ | Tested | Passed on its own and with C2ME + Lithium. Being checked in [#13](https://github.com/srjefers/voxy-mseries-support/issues/13): a grainy look on snowy slopes in the far terrain. Terralith scatters single snow layers in patches on rocky mountains, so it may be the terrain itself. Its floating Skylands islands also generate in the default world type |
| Tectonic + Terralith | 3.0.19 + 2.6.1 | Both together | ✅ | Tested | The tester's favourite combination so far. Passed on its own and with C2ME + Lithium; the full terrain height shows as LODs (checked from up to Y 339). Tectonic's jar turns on its Terralith support by itself; Terratonic is not needed |
| Terratonic (datapack) | 3.0.18, with Terralith 2.6.1 | Tectonic's terrain as a datapack | ✅ | Tested | Passed, with no issues seen; the full terrain height shows as LODs (checked from up to Y 550). Terralith and Lithostitched go in `mods`, and the datapack is added when the world is created. To check that it is on, `/datapack list` shows `file/terratonic-3.0.18.zip` |
| Lithosphere (datapack) | 1.8.2 | Terrain shape, vanilla blocks | ⚠️ | Tested | Passed; the full terrain height shows as LODs (checked from up to Y 500). Being checked in [#13](https://github.com/srjefers/voxy-mseries-support/issues/13): seen from above about Y 330, snow in the middle of the screen shows a faint pattern that looks like a lighting effect. The datapack is added when the world is created; `/datapack list` shows it as `file/…zip` |
| Continents | 1.1.14 | Continents and wide oceans | ✅ | Tested | Passed on its own and with C2ME + Lithium, with no issues seen |
| William Wythers' Overhauled Overworld | 2.6.3, with Cristel Lib 3.0.4 and Cloth Config 21.11.153 | Sub-biomes for every vanilla biome | ✅ | Tested | Passed on its own and with C2ME + Lithium; the full terrain height shows as LODs (checked from up to Y 540). The slowest generator tested so far (see *World generation speed*). The log shows a few `Empty height range` warnings from world generation, with and without C2ME; they are not from Voxy. Version 2.6.4 needs Cristel Lib 3.1, which needs Fabric API 0.141.3 or newer |
| Biomes O' Plenty | 21.11.0.32, with TerraBlender 21.11.0.0 and GlitchCore 21.11.0.4 | New biomes and blocks | ✅ | Tested | Passed on its own and with C2ME + Lithium; its own blocks and trees look the same up close and as LODs, and the full terrain height shows as LODs (checked from up to Y 750) |
| Oh The Biomes We've Gone | 4.4.3, with TerraBlender, CorgiLib, GeckoLib and Oh The Trees You'll Grow | New biomes and blocks | ✅ | Tested | Passed on its own and with C2ME + Lithium; the full terrain height shows as LODs (checked from up to Y 700). Its Shattered Glacier biome is built from Packed Black Ice, a dark block whose lighter streaks only show up close. From a distance it looks charcoal, in the normal chunks, in the LODs and on the JourneyMap map alike: that is the block's own colour, not a Voxy issue |
| Big Globe | 5.3.2 | Its own world generator | ⚠️ | Tested | Passed the log check on its own and with C2ME + Lithium, and the LODs cover the full terrain height (checked from up to Y 743). Grass and leaves in the LODs are a different colour from the normal chunks, olive and yellowish instead of green. Big Globe colours them with its own noise, and Voxy takes one colour per biome from the biome's definition; for Big Globe's warm forests that is savanna's colour. The player spawns about 8,000 blocks from 0 0, so start Chunky with `/chunky center` (no numbers) where you stand. Big Globe has its own far-terrain renderer, and its default setting (`AUTO`) turns it off when Voxy is installed. The world reaches from Y −1024 to 1023, with deep layers underground. The log can show a few `Chunk [...] stream is truncated` errors from Minecraft's chunk storage, seen only with Big Globe; they are not from Voxy. Cannot be combined with Terralith |
| Terrain Diffusion | 2.2.0, cpu build | Terrain generated by an AI model | ✅ | Tested | Passed on its own and with C2ME + Lithium; the full terrain height shows as LODs (checked from up to Y 465). The macOS build is on the author's GitHub, not on Modrinth. **The first start takes longer:** before the game window appears, it downloads its model files (about 2.1 GB; 70 s on the test connection) with no progress on screen, so the game looks as if it did not start. Later starts reuse them (3.2 GB in `terrain-diffusion-models` in the game folder). Creating a world takes about 40 s while the model computes the first region. On a Mac the model runs through CoreML, so the `CUDA not available` and `DirectML not available` warnings in the log are expected |
| Tellus | 0.8.4 | Real Earth terrain from online map data | ⚠️ | Tested | Passed at the normal height, at the 1:10 scale tested (Y −640 to 2031). **Leave *Increase Height* off:** with it on (Y −640 to 10447), the game crashes as soon as the world loads, because Voxy keeps terrain heights only from Y −4096 to 4095 (see *Good to know*). The player does not start at 0 0, so start Chunky with `/chunky center` (no numbers). Needs an internet connection |
| Countered's Terrain Slabs | — | Slabs on natural terrain | ❌ | Reported, [#31](https://github.com/srjefers/voxy-mseries-support/issues/31) | Chunk meshing crashes with a `ClassCastException`. It is a Sodium 0.8.1 bug, fixed in Sodium 0.8.2; the fix for this port is part of #27 |

Not available for Minecraft 1.21.11 yet (checked 2026-11-30): Regions Unexplored, Nature's Spirit, Terra,
and an official ReTerraForged build.

**Good to know:**

- Removing a mod that adds blocks from a world Voxy has already stored can stop that world from loading
  ([#28](https://github.com/srjefers/voxy-mseries-support/issues/28), open). Try terrain mods in a new world.
- Opening a world whose terrain comes from a datapack, such as Terratonic or Lithosphere, can show
  Minecraft's *Worlds using Experimental Settings are not supported* screen. That is Minecraft's usual
  notice for such worlds: choose *I know what I'm doing!*, or *Create Backup and Load*.
- Voxy keeps far terrain only between Y −4096 and 4095. A world taller than that crashes the game as it
  loads, as seen with Tellus's *Increase Height*. The limit comes from upstream Voxy.
- While new terrain generates, the log can show `Detected setBlock in a far chunk` errors (for example from
  `large_dripstone`). They come from Minecraft's own world generation, show with and without C2ME, and are
  not from Voxy.

## World generation speed

Chunky with a 1,000-block radius (16,129 chunks) on the same seed, without and with C2ME + Lithium:

| World | Without speed-ups | With C2ME + Lithium |
|---|---|---|
| Vanilla | 2 min 2 s | 28 s |
| Tectonic | 3 min 34 s | 39 s |
| Terralith | 4 min 19 s | No clean 1,000-block run. A 3,000-block radius (126,000 new chunks) took 6 min 34 s: about 5 times faster |
| Tectonic + Terralith | 5 min 43 s | 58 s |
| Terratonic, with Terralith | 4 min 47 s | Not run |
| Lithosphere | 2 min 54 s | Not run |
| Continents | 1 min 50 s | 28 s |
| William Wythers' Overhauled Overworld | 9 min 10 s | No clean 1,000-block run: half the area was generated before C2ME was added. The other half took 40 s, against 4 min 32 s without: about 7 times faster |
| Biomes O' Plenty | 3 min 30 s | 37 s |
| Oh The Biomes We've Gone | 3 min 56 s | 43 s |
| Big Globe | 4 min 9 s | 3 min 27 s |
| Terrain Diffusion | 1 min 56 s | 32 s |

C2ME barely speeds up Big Globe, which has its own world generator with its own worker threads (`Threads` in
`config/bigglobe/Big Globe.json5`; 12 on the test Mac). Tellus is not in the table: its world is real map
data at another place and scale. At 1:10, a 500-block radius (4,225 chunks) took 18 s and a 2,500-block
radius (99,225 chunks) 9 min 36 s, the fastest per chunk of all; the map data comes from the internet, so
the connection counts too.

The times come from Chunky's own log line. A game left paused (Esc, or another window in front) slows
Chunky down a lot, so such runs are left out; a pause of a second or two does not change the time. Frame
rates are not compared yet: the first ones were read while Chunky or the map was still working.

## Shader packs

| Pack | Version tested | Status | Source | Notes |
|---|---|---|---|---|
| BSL | 10.1.3, with Iris 1.10.3 | ⚠️ | Tested | Works. Small differences remain at the LOD edge; see *Known issues* in the [README](../README.md#known-issues--not-yet-done) |
| Complementary-based packs | Nova Reimagined | ❌ | Reported, [#35](https://github.com/srjefers/voxy-mseries-support/issues/35) | Black sky and black LODs |
| Luster | v1.0b, with Iris 1.10.3 | ❌ | Tested, [#19](https://github.com/srjefers/voxy-mseries-support/issues/19) | Does not load on a Mac with Iris for OpenGL: v1.0b requires compute shaders and image load/store (`iris.features.required = CUSTOM_IMAGES COMPUTE_SHADERS`, OpenGL 4.2–4.3), and macOS stops at OpenGL 4.1. Luster's README sends Mac players to an experimental Vulkan build of Iris, which was not tried. When Iris shows its "features missing" screen, the game can crash with `Can only blur once per frame`: that screen draws the blurred background twice, an Iris bug, not Voxy. The last version with a Mac profile (GitHub, 2026-10-02) fails to compile when a LOD mod is installed (`composite1`: `colortex5` is used but not declared). Later versions fix that line but need compute shaders. With the same line added locally, `composite1` compiles but needs more texture units than the 16 that macOS's OpenGL gives one shader (`No more available texture units`), so Iris turns the shaders off |

## Other mods

| Mod | Version tested | Status | Source | Notes |
|---|---|---|---|---|
| Sodium | `mc1.21.11-0.8.1` | ✅ | Tested | Required, exactly this version |
| Iris | `1.10.3+1.21.11` | ✅ | Tested | Optional. Iris 1.10.4 to 1.10.7 load, but with Sodium 0.8.1 the *Video Settings* screen does not open; see the README |
| Chunky | 1.4.55 | ✅ | Tested | Voxy builds LODs from the chunks Chunky generates: 63,001 chunks (4 × 4 km) in 6 min 37 s, no errors |
| Create (Create Fly, Flywheel) | — | ⚠️ | Reported, [#30](https://github.com/srjefers/voxy-mseries-support/issues/30) | Clouds, particles and items show through walls. Probably a Create Fly bug on Macs, fixed upstream for 26.2; not yet checked with Voxy turned off |
| voxyworldgenv2 | 2.2.2 | ❌ | Upstream Voxy | Voxy's `fabric.mod.json` declares it incompatible: that version calls a Voxy API that changed |
| C2ME | 0.4.0-alpha.0.28 | ✅ | Tested | Speeds up world generation. Passed together with Lithium on the vanilla world and on Tectonic, Terralith, Tectonic + Terralith, Continents, William Wythers' Overhauled Overworld, Biomes O' Plenty, Oh The Biomes We've Gone, Big Globe and Terrain Diffusion: Chunky ran 3.5 to 7 times faster, except on Big Globe, which has its own generator (about 1.2 times) (see *World generation speed*). Needs Fabric Loader 0.18.3 or newer; tested on 0.18.6. Tested only together with Lithium |
| Lithium | 0.21.4 | ✅ | Tested | General game-logic optimizations. Passed together with C2ME (see above); tested only together with it |
| JourneyMap | 6.0.0 | ⚠️ | Tested | The map used in every terrain test; the minimap and the full map work alongside Voxy. Its Automap drew the Chunky-generated Terralith, Biomes O' Plenty, Oh The Biomes We've Gone and Terrain Diffusion worlds. In the worlds with Tectonic, Automap did not work, and the map did not keep the places walked through, only the area around the player. No error in the log; not yet checked without Voxy |
| Fast Noise | 1.1.2 | 🔜 | | Speeds up vanilla world generation. Planned after the first beta; needs Fabric Loader 0.19.5 or newer |
| Voxy SeedGen | 0.3.1 | ❌ | Static check | Built for upstream Voxy 0.2.16-beta: 15 of the methods and classes it calls are missing from 0.2.8-alpha-metal.2. #27 (open) adds them; [#36](https://github.com/srjefers/voxy-mseries-support/issues/36) lists the issues seen with that build. To be tried in game after the first beta |

## Report a result

Tried a mod that is not here, or got a different result? Use the
[test report form](https://github.com/srjefers/voxy-mseries-support/issues/new?template=test-report.yml),
name the mods and their versions, and say whether you created a new world.
