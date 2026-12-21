# Seeds and world recipes

The seeds used to test this port and the worlds kept for play. A seed gives the same terrain only when
everything that generates terrain is the same too: Minecraft version, world type, and the world-generation
mods and data packs at the same versions and settings. Voxy, Sodium, Iris, Lithium, Chunky and the map mods
do not change terrain.

Every value below was read from the world's `level.dat` (or from a crash report, for worlds that no longer
exist) on 2026-12-21. All worlds are Minecraft 1.21.11 (DataVersion 4671).

| Seed | World | Terrain |
|---|---|---|
| `226890849304418523` | Valle de los mil lagos (`proyecto_rosario_entre_volcanes`) | Vanilla (see below: no Lithosphere) |
| `-4801110353838028514` | Volcanes y cañones (`proyecto_rosario`) | Tectonic + Terralith, no Skylands |
| `3253012567655467019` | Cumbres de ensueño (`proyecto_rosario`) | Terrain Diffusion, World Scale 2 |
| `-4124916493478842877` | `voxytest`, the vanilla reference world | Vanilla |
| `-4400743972260868899` | Tellus test worlds | Tellus |
| `voxy-p8` (text, = `643561723`) | `voxy-p8`, test P8 (2026-11-23) | Vanilla |

Type a seed as the number. A word is hashed into a different number: typing `voxytest` does not give the
`voxytest` world.

## Valle de los mil lagos

| What | Value |
|---|---|
| Seed | `226890849304418523` |
| Minecraft | 1.21.11 (DataVersion 4671), Fabric Loader 0.18.6 |
| World type | Default |
| Data packs | `vanilla` and `fabric-convention-tags-v2` only (`minecart_improvements`, `redstone_experiments` and `trade_rebalance` disabled) |
| Terrain | **Vanilla** |
| Mod that can touch terrain | C2ME `0.4.0-alpha.0.28` (`c2me-fabric-mc1.21.11-0.4.0-alpha.0.28.jar`) |
| Game | Creative, cheats on, Normal difficulty |

**The world does not use Lithosphere.** The installation was prepared for the Lithosphere data pack, but the
pack was not selected when this world was created:

- the world's enabled data packs are only `vanilla` and `fabric-convention-tags-v2`, and its `datapacks/`
  folder is empty;
- its saved chunks stop at Y 319 (sections −4 to 19, the vanilla 384-block world), while Lithosphere raises the
  overworld to Y 511 (`min_y` −64, `height` 576).

So this terrain is vanilla 1.21.11 terrain. To get it again: *Create New World*, World Type *Default*, the seed
above, no data packs. C2ME ships fixes for vanilla world-generation bugs (`c2me-fixes-worldgen-vanilla-bugs`):
for an exact copy, play with the same C2ME version too.

The other mods in the installation do not change terrain: Fabric API 0.140.0+1.21.11, Sodium
`mc1.21.11-0.8.1`, Iris 1.10.3, Lithium 0.21.4, Chunky 1.4.55, Xaero's Minimap 26.6.2, Xaero's World Map
1.47.2 and Voxy `0.2.8-beta-metal.1` (9a717ced). Shader pack: BSL 10.1.3.

The Lithosphere pack in the installation, for reference. **Enabling it with this seed gives different
terrain**:

| What | Value |
|---|---|
| File | `lithosphere 1.8.2 28.08.2026.zip` (data pack, "Created by Jayzet") |
| Version | 1.8.2, dated 2026-08-28 |
| SHA-1 | `9cca74810737a7f17069d3d89278f69674805906` |
| Pack format | 15 to 900, overlays for 1.21.5, 1.21.9, 26.1 and 26.2 |
| Overworld | Y −64 to 511 |

## Volcanes y cañones

| What | Value |
|---|---|
| Seed | `-4801110353838028514` |
| Minecraft | 1.21.11 (DataVersion 4671), Fabric Loader 0.18.6 |
| World type | Default |
| Data packs | `vanilla`, `fabric-convention-tags-v2`, `lithostitched`, `terralith`, `tectonic:tectonic` |
| Tectonic | 3.0.19 (`tectonic-3.0.19-fabric-1.21.11.jar`, Modrinth), default settings |
| Terralith | 2.6.1 (`Terralith_1.21.11_v2.6.1_Fabric.jar`, Modrinth), `config/terralith.json` with `"skylands": false` |
| Lithostitched | 1.7.2 (`lithostitched-1.7.2-fabric-21.11.jar`, Modrinth) |
| C2ME | `0.4.0-alpha.0.28` |

- Any change to `tectonic.json` changes the relief. `"skylands"` changes the oceans where the islands were.
  Lithostitched's `breaks_seed_parity` changes some structures (shipwrecks).
- The terrain only repeats with these Tectonic and Terralith versions: don't update them for this world.

## Cumbres de ensueño

| What | Value |
|---|---|
| Seed | `3253012567655467019` |
| Minecraft | 1.21.11 (DataVersion 4671), Fabric Loader 0.18.6 |
| World type | Terrain Diffusion, World Scale 2 (dimension `terrain_diffusion_scale_2`) |
| Data packs | `vanilla`, `fabric-convention-tags-v2`, `terrain-diffusion-mc` |
| Terrain Diffusion | 2.2.0-cpu; since 2026-12-03 a local build of the CoreML fix (`2.3.0-dev-712fb3d`) |
| C2ME | `0.4.0-alpha.0.28` |

## Test seeds

- **`voxytest` = `-4124916493478842877`.** The vanilla reference world. Every terrain-mod run in
  [COMPATIBILITY.md](../COMPATIBILITY.md) used it, in a new world per mod, except Tellus.
- **Tellus = `-4400743972260868899`.** The Tellus runs (`voxy-test-12-1`, `-normal`); the worlds were deleted,
  the seed comes from the crash report.
- **P8 = `voxy-p8`**, typed as text: Minecraft turns it into `643561723`.
