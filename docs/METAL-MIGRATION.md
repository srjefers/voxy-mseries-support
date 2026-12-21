# Voxy on Apple Silicon — Metal Migration & Implementation Notes

This document describes how Voxy's LOD renderer was ported to run on Apple
M-series GPUs (tested on an M4), the architecture that makes it possible, the
root causes that were found and fixed along the way, and the runtime knobs
available for debugging. It covers the work on `feature/voxy-lod-textures`
(PR #3) on top of the 88-commit base migration already merged into `dev`
(PR #2).

## Why a port is needed at all

Voxy upstream targets OpenGL 4.6 (compute shaders, multi-draw-indirect,
persistent-mapped buffers, `glMultiDrawElementsIndirectCount`). macOS ships a
frozen OpenGL 4.1 — none of that exists. Minecraft itself (with Sodium) runs
on Apple's GL 4.1; Voxy's renderer cannot. The port therefore runs **Voxy's
renderer on Metal** while Minecraft keeps rendering on GL, and bridges the
two worlds per frame.

## Architecture

```
┌────────────────────────────  Minecraft / Sodium (Apple GL 4.1) ───────────┐
│  vanilla terrain, entities, clouds, UI …                                  │
│        ▲                                                                  │
│        │ ④ compositor (glBlitFramebuffer at the head of                   │
│        │    Sodium's SOLID pass → MC's main RenderTarget)                 │
│  ┌─────┴──────┐                                                           │
│  │ IOSurface  │  shared, zero-copy CPU/GPU surface                        │
│  └─────▲──────┘                                                           │
└────────│──────────────────────────────────────────────────────────────────┘
         │ ③ Metal renders the LOD frame into the IOSurface
┌────────┴────────────────────  Voxy (Metal)  ──────────────────────────────┐
│ ① compute: hierarchical occlusion traversal (HOT) → render list           │
│ ② compute: prep → cull stub → cmdgen → prefix-sum → translucent gen       │
│ ③ render:  opaque → temporal → translucent (MDIC emulation)               │
│    model atlas bakery (block/fluid textures baked on Metal)               │
│    MC lightmap + atlas mirrored from GL each frame/bake                   │
└────────────────────────────────────────────────────────────────────────────┘
```

Key components (all under `me.cortex.voxy.client.core`):

- **`gpu/` abstraction** — cross-backend interfaces (`RenderBackend`,
  `IGpuPipeline`, `ComputeEncoder`, `RenderEncoder`, …) with GL and Metal
  implementations. Upstream call sites were migrated to these instead of raw
  GL.
- **`metal/` backend** — JNI bindings (`MetalNative` ⇄
  `native/metal/src/*.mm`) over MTLDevice/MTLCommandQueue. One lazily-opened
  command buffer per frame section; `submit()` commits + waits
  (synchronous M3-era model; async is future work).
- **Shader pipeline** — upstream GLSL 4.6 is compiled at runtime:
  `shaderc` (GLSL → SPIR-V, `-O`) then SPIRV-Cross (SPIR-V → MSL 3.0), with
  a content-hash disk cache in `~/.voxy/shader-cache`.
- **IOSurface bridge** (`interop/`) — Metal renders the LOD color into an
  IOSurface-backed texture; `IOSurfaceBridgeCompositor` re-binds it to a GL
  rectangle texture each frame (`CGLTexImageIOSurface2D`, required for
  cross-API coherence) and blits it into MC's main render target at the head
  of Sodium's SOLID terrain pass. Sodium then draws near terrain on top.
- **Model bakery on Metal** (`model/bakery/`) — upstream bakes block/fluid
  textures through GL FBO readbacks, which SIGBUS on Apple GL. The Metal
  bakery renders each model's 6 faces with a budget renderer
  (`MetalBudgetBufferRenderer` + `MetalViewCapture`) into the model atlas.
- **Mirrors** — MC's lightmap (16×16) is copied from GL to a Metal texture
  every frame (`LightMapHelper`); the block atlas is mirrored at bake time
  (`AtlasMirror`).

### Frame timeline (Metal path)

1. Sodium SOLID pass head (`MixinDefaultChunkRenderer`) → `setupViewport`
   (captures matrices + Sodium's `FogParameters`, temporally smoothed).
2. Node manager / cleaner compute + HOT traversal → **submit/wait #1** →
   CPU reads the LOD request queue.
3. `buildDrawCalls`: prep → cull-stub → cmdgen → prefix-sum → translucent
   gen → **submit/wait #2** → CPU reads the GPU-written draw counts.
4. Render pass into the bridge: opaque → temporal → translucent, draw counts
   clamped to the real GPU counts → **submit/wait #3**.
5. GL compositor blits the bridge into MC's main RT; Sodium renders near
   terrain over it.

## Root causes found and fixed (June 2026 stabilization)

| Symptom | Root cause | Fix | Commit |
|---|---|---|---|
| LODs/water flickering content↔transparent every few frames, even stationary | Compute pipeline descriptors declared threadgroup size 32 while the shaders declare 128/256; Metal dispatches the descriptor value (GL uses the shader's), so only ~25 % of sections got draw commands, in atomicAdd-scrambled order — a different subset every frame | `ComputeLocalSizeParser` parses the effective `layout(local_size_*)` from the preprocessed GLSL and Metal uses it as authoritative `threadsPerThreadgroup`; PSOs pin `maxTotalThreadsPerThreadgroup` so an under-provisioned pipeline fails loudly at creation | `abcf14b3` |
| Terrain vanishing at screen edges; spyglass made *everything* transparent | Undefined behavior in shared shaders that Metal's compiler exploits: left-shifts of negative ints, sign-extension `(v<<L)>>R` idioms, boolean-select `mix()` overloads | Rewritten as multiplication / `bitfieldExtract` / ternaries — bit-exact, verified against the Java bit-packers | `76159281` |
| GPU readbacks (e.g. node cleaner visibility) returned stale CPU data | Stream buffer copies committed their own command buffers ahead of the still-uncommitted frame work | Copies are encoded into the frame's active command buffer (request order = execution order); fences ride the same buffer, with deferred signaling while the bakery holds a render pass open | `abcf14b3` |
| Water rendered as "grey seafloor" / water faces missing entirely | The Metal bake placed 5 of 6 fluid face quads exactly on the far clip plane; float error clipped them → zero-alpha bakes → the mesher marked water faces nonexistent | Bake depth range compressed to NDC [0.25, 0.75] (depth is unused by the bake); `[Metal-WATERBAKE]` one-shot diagnostic logs per-face alpha coverage | `1117dca2` |
| "Empty squares" lattice on the ocean | A border-face meshing workaround emitted full-column water "walls" on both sides of every section border; with depth-write-off translucency they band through the surface | Workaround removed (the LOD-seam case it targeted never needed it — border culls already pass when the neighbour is air) | `9186dfb2` |
| Whole far field strobing light/dark when crossing the water surface | MC's eye-in-fluid verdict is binary per frame; Voxy painted the entire far field from that one captured fog record | Captured fog is smoothed (~200 ms) **within** a fog type and **snapped** on type changes so near and far field flip together; fog *distance* fields track fast (≤250 ms) so underwater murk applies immediately | `9186dfb2`, `0c2c1a0c` |
| All LOD faces flat single-colour ("paper") | Derivative-based atlas mip selection collapses to the smallest mip through the Metal transpile | Fixed-mip sampling (`textureLod(..,0)`) is the Metal default (`VOXY_LOD_FIXED_MIP=0` re-enables derivative mips) | `36a8ced6` |
| Visible brightness ring at the LOD boundary | GL runs an SSAO pass that darkens LOD ≈10 % to match Sodium's baked vertex AO; the pass is parked on Metal | Interim parity multiplier on opaque LOD (`VOXY_LOD_BRIGHTNESS`, default 0.92) until the SSAO port | `0c2c1a0c` |
| LOD snow, stone and sand 8 % greyer than Sodium, sea ice 18 % brighter (H4) | Sodium's AO darkens canopies (×0.89) but not flat open ground (×1.00), so the flat 0.92 could not match both; LOD ice (solid since H15) showed the bare ice texture, while Sodium blends it (alpha 0.745) over dark water | The parity multiplier on leaf models only, ×0.87 (`VOXY_LOD_AO_LEAVES`); ice baked over the water under it (`VOXY_LOD_ICE_OVER_WATER`). Measured at level 0: snow, ice, sand 1.00, canopies 1.02–1.04, all ΔE < 2 | H4 |
| With BSL, a darker ring of LOD forest past Sodium at Render Distance 16; at RD 32 a lighter middle ring (H11) | At RD 32 the 256–512 band is Sodium without shadows (BSL's *Shadow Distance* is 256): a pack setting, not Voxy. At RD 16: BSL lights Sodium leaves with the vertex AO squared and its shadow map; LOD leaves reach `GetLighting` with no AO and no shadow map, and BSL's screen-space `GetLODShadows` march treats them as solid cubes. Past ~200 blocks Sodium's shadow map no longer resolves canopy self-shadowing, so the LOD canopy read darker (LOD side of the ring at 0.89–0.96 of Sodium with shadows) | FULL path only (`MetalVxResolvePass`): past 128..256 blocks (`VOXY_VX_LOD_LEAVES_FADE`) leaves get an AO stand-in (`color.a` ×0.90, squared by the pack) and skip the contact march (`VOXY_VX_LOD_LEAVES_MARCH` 0). LOD side of the RD 16 ring 0.93–1.01; other materials unchanged. Left open (H4): LOD leaves read yellower than Sodium's under BSL (b* +4…+6) | H11 |
| With BSL, LOD ice up to 25 % duller than Sodium's at the RD 16 ring, with no sun glints (H4 with BSL) | Sodium's ice goes through BSL's water program (id 202: sky reflection and sun specular by fresnel); the LOD ice was baked solid for the no-pack path (H15, plus H4's bake over water) and went through `voxy_opaque` with neither | With a vx pack the bakery keeps ice translucent (`ModelFactory.setPackIceTranslucent`, set by `MetalVxRenderPipeline`), so it reaches the pack's `voxy_translucent`; without a pack nothing changes. Taiga, ice at 256–512 blocks against Sodium with shadows: CIEDE2000 4.3 → 1.3 at noon, 6.9 → 2.9 with the sun low; no H15 mosaic (the pack composites the LOD translucent layer) | H4/H11 |
| With BSL at Render Distance 16, a circle marks the Sodium/LOD border, clearest top-down and on the sea; also on land (H23) | Two pieces, measured one at a time. (1) The vx fog cap (`VxFogCap`, LOD water in `MetalVxResolvePass`) clamped the **3D** view distance to `far`, a horizontal radius: Sodium's last chunk got the pack's fog at sqrt(far² + h²), the first LOD pixel at `far`, a fog step at the border that grows with camera height, and past it the fog stopped growing (LOD water 99 blocks below the camera: −1.4 L* at 272 blocks, −3.5 at 400; −2 on land). (2) The masked near-cull stopped at `rdBlocks − 16` (240) while Sodium's water reaches 256 in every direction, so 240–256 had LOD water under Sodium's (+2.4 L*) | Fog cap measured horizontally and soft: the ray is pulled in to where it crosses the radius (border pixel = fog of the last real chunk), then the horizontal distance rolls off as far + W(1 − e^−(d−far)/W), W = far (`VOXY_VX_FOG_KNEE`); a hard horizontal clamp does not remove the step. FULLRING on by default (cull, parity and seafloor rings at `rdBlocks`). Sea view: 240–255 +2.2 → ≤ +0.6, 272–335 −1.5…−2.9 → −0.4…+0.1; top-down low sun: LOD ΔE00 2.4 → 0.4. Rain/night far LOD stays capped (at 2·far). Left open: the double water in Sodium's section staircase (256–~270, +2 L* at oblique views) and the LOD land tone under BSL (−1.2 L*, not fog); the first two are fixed in the next row | H23 |
| After the fix above, with BSL at RD 16: a thin bright line on the sea just past the border (clearest at oblique views, also top-down) and the far LOD still darker than Sodium at noon (H23 follow-up) | Two more pieces, measured in four views (one 16 blocks over the sea) and four lights at BSL `FOG_DENSITY_LOD` 1.0 and 0.25. (1) Sodium draws whole sections whose nearest point is inside its cylinder, so its water ends in a staircase out to ~22 blocks past the border, and the near-cull stops at the border: two waters there (+2.3 L* oblique, +1.3 top-down), and pale LOD seafloor in staircase sections with kelp (the depth-bound test discarded the LOD water with its depth, so the sky-light floor lit the floor). A coverage cut past the border removes the line but opens holes along the whole staircase from a low camera (−9.4 L*): coverage has no depth. (2) The fog cap started at the border, so the LOD from 296 to 640 blocks stayed under the pack's fog in every light (top-down noon: −3.3/−5.5 L* at density 0.25, −6.6/−8.5 at 1.0); its rain protection had become ~1 L*. A wider knee only scales that down | (1) `ChunkBoundRenderer` keeps one bit per section the mask draws (same sets and `outline.vsh` test, world-wrapped, 128 KiB per viewport) and quads.frag ghosts LOD water in a drawn section past the near-cull radius (`VOXY_TRANS_STAIR_CUT=0` reverts): line +2.3 → +0.1 oblique, +1.3 → +0.3 top-down, no holes at the low camera (−0.2), pale wedges gone, FPS unchanged. (2) The cap starts one render distance past the border (`VOXY_VX_FOG_CAP` default 2.0, `=1` reverts): LOD within ±0.2 L* of RD 32 up to 640 blocks in all lights and both densities, ΔE00 0.0 from 640 to 1200 (RD 32's own cap is the same curve); rain/night fog still stops, at 4·far. Left open: the LOD land tone under BSL (−0.8…−1.4 L*) | H23 |
| 18–20 FPS collapse | 150k–450k CPU-encoded no-op draws per frame (upper-bound loops), a 12 MB/frame buffer clear, ~8–12 throwaway command buffers per frame, duplicate uniform uploads | Draw encode clamps to the GPU-written counts; per-frame zero skipped (slices are compactly written); stream copies/fences batched into the frame buffer | `abcf14b3` |
| Visible LOD↔terrain ring; LOD bleeding under near terrain (underwater X-ray contributor) | The chunk-bound depth mask (`ChunkBoundRenderer`) was GL-only, so Metal shaders compiled with `VOXY_NO_DEPTH_BOUND` and never discarded LOD inside MC's loaded-chunk volume | `ChunkBoundRenderer.renderMetal` rasterizes the loaded-chunk AABBs depth-only into `depthBoundingBuffer` (uint16 cube indices + a shader-side `section.w` count guard instead of a baseInstance tail draw); quads.frag's depth-bound test is now ON by default on Metal, sharing the LOD pass's NDC convention via `MetalMvpUtil`. Also fixes a latent upstream std140 bug (the outline cull radius read stale memory). Kill switch `VOXY_NO_DEPTH_BOUND=1`; verify with `VOXY_BOUND_DEBUG=1` (red tint) | — |

Verified on-device after the fixes: stationary flicker gone, spyglass works,
real translucent biome-tinted water, full texture detail, ~111 FPS.

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `VOXY_FORCE_METAL=0` | on | Kill switch for the Metal render path (same as `-Dvoxy.forceMetal=false`). It used to be a required opt-in (`=1`); since `feature/metal-default-on` the path is on by default |
| `VOXY_LOD_FIXED_MIP` | `1` on Metal | `0` re-enables derivative mip selection |
| `VOXY_LOD_BRIGHTNESS` | `0.87` (leaves) | Opaque LOD brightness parity (1.0 disables). Stands in for Sodium's AO. Since H4 it darkens leaf models only (see `VOXY_LOD_AO_LEAVES`), 0.87: measured at level 0 the canopy without it is ×1.15 against Sodium, flat open ground ×1.00. With `VOXY_LOD_AO_LEAVES=0` the default is 0.92 on every model with AO (H19) |
| `VOXY_LOD_AO_LEAVES=0` | off (fix on) | Kill switch (H4): the brightness factor back to 0.92 on every opaque model with AO, which made LOD snow, stone and sand 8 % greyer than Sodium. Default: leaf models only (`ModelFactory` flag 128 → `interData.w` bit 20 → `quads.frag`) |
| `VOXY_LOD_BRIGHTNESS_AO=0` | off (fix on) | Kill switch (H19): the brightness factor on every opaque LOD quad again. Vanilla gives no AO to plants, bamboo leaves and other unshaded models (`"ambientocclusion": false`), so the factor made them darker than Sodium's. Default: `quads.frag` applies it only when the quad's model has AO (`interData.w` bit 6, quad_util's `hasAO`) |
| `VOXY_FOG_SMOOTH_MS` | `200` | Fog colour smoothing time constant (0 disables) |
| `VOXY_LOD_FRUSTUM_MARGIN` | `96` | Frustum cull margin in blocks |
| `VOXY_LOD_NO_CULL=1` | off | Disable frustum culling (debug) |
| `VOXY_LOD_ZERO_DRAWBUF=1` | off | Restore the per-frame draw-buffer zero |
| `VOXY_WATER_BORDER_FACES=1` | off | Re-enable border water faces (experiment) |
| `VOXY_LOD_FLAT_WATER=1` | off | Interim flat-blue water instead of the real path |
| `VOXY_COMPOSITE_SHADER=1` | off | Experimental alpha-discard compositor (blocked: MC 1.21.11 has no sky in the RT at the composite point) |
| `VOXY_LOD_WATER_DEBUG=1` | off | Magenta water + depth-off (geometry coverage debug) |
| `VOXY_BAKERY_OFF=1` | off | Hash-colour fallback instead of the bakery |
| `VOXY_BRIDGE_SOLID_TEST=1` | off | Solid green bridge (bridge/sync isolation test) |
| `VOXY_NO_DEPTH_BOUND=1` | off | Kill switch: skip the chunk-bound depth test (restores the pre-mask Metal behaviour) |
| `VOXY_BOUND_DEBUG=1` | off | Tint bound-discarded LOD fragments red instead of discarding (mask verification) |
| `VOXY_LOD_MAGENTA=1` | off | Paint every LOD fragment that draws solid magenta (texture = Sodium, magenta = LOD, else nobody draws); combine with `VOXY_BOUND_DEBUG=1` (red = removed by the mask) |
| `VOXY_BOUND_SODIUM_RADIUS=0` | off (fix on) | Kill switch: chunk-bound mask radius back to max(render distance, 320 blocks). Default: the distance Sodium culled its sections at in its last render-list build (`RenderSectionManager.getSearchDistance`) |
| `VOXY_BOUND_ADD_DEFER=0` | off (defer on) | Kill switch: newly built sections enter the chunk-bound mask in their upload frame (Round 23). Default: when Sodium 0.8.1 lists them, mirrored with hooks on `processChunkBuildResults` (its immediate-present `SectionCollector.visit`) and `update` (the next list build) |
| `VOXY_BOUND_RESET_QUEUES=0` | off (fix on) | H1 kill switch: `ChunkBoundRenderer.reset()` (new Sodium RenderSectionManager) clears only the resident set; default also drops the add/defer/removal queues |
| `VOXY_BOUND_MIRROR_ALWAYS=0` | off (fix on) | H2 kill switch: the mirror is updated only while a Voxy renderer exists; default keeps it in step with Sodium once a Metal mask renderer has existed |
| `VOXY_LOD_LEVEL_TINT=1` / `=all` | off | Diagnostic: LOD water (`=1`) or all LOD (`=all`) coloured by LOD level (0 cyan, 1 yellow, 2 green, 3 orange, 4 blue) |
| `VOXY_LOD_WATER_STEP=0` | off (fix on) | Kill switch: water top faces of LOD levels >= 1 stay at their cell top. Default (needs `VOXY_LOD_ABS_INDENT`): one block lower, so the sea is at 62.89 at every level like level 0 and vanilla, and the unmeshed 1-block riser at the level-0/level-1 ring no longer shows the seafloor as a dark line |
| `VOXY_LOD_STEP=water` / `=0` | `all` | Default: all geometry of LOD levels >= 1 one block lower (`VOXY_LOD_STEP_ALL`, needs `VOXY_LOD_ABS_INDENT`). Coarse cells end on multiples of 2^L, so their tops sit 0..2^L-1 above the real surface; at level-0/level-1 and vanilla/level-1 borders the unmeshed step up showed a line on land as on water. `water` = the H10 water-only rule, `0` = off |
| `VOXY_LOD_ICE_OPAQUE=0` | off (solid on) | Kill switch: LOD ice/frosted ice translucent again. Default: baked into the solid layer (`ModelFactory`), which removes the ice-top / ice-bottom / water-top translucent stack the no-pack pass (depth test, no write, no sort) blended in draw order |
| `VOXY_LOD_ICE_OVER_WATER=0` | off (fix on) | Kill switch (H4): solid LOD ice shows the bare ice texture again (×1.18 brighter and bluer than Sodium's). Default: the bake blends each ice pixel with its alpha over (36, 19, 47), the water Sodium shows under the ice (fitted on a frozen ocean at noon). Needs `VOXY_LOD_ICE_OPAQUE` on. Takes effect at model bake (restart) |
| `VOXY_LOD_FLAT_HEIGHT=0` | off (fix on) | Kill switch (H16): flat blocks back to full LOD cubes. The Metal bake writes no depth, so a snow layer's top face sat on its cell top (0.875 above vanilla) and the bake fill made its 1/8 sides full tiles: a camera-facing step at the vanilla/LOD seam (dark stair line on snow). Default: blocks whose shape is one full-footprint box under a block high skip the fill, get a top indent of 1 - height (`ModelFactory.metalFlatHeight`), and model flag 32 keeps that indent scaled with the cell (`quad_util`, not absolute like water) |
| `VOXY_LOD_BAMBOO=0` | off (fix on) | Kill switch (H18): bamboo back to block-wide LOD columns. The Metal bake writes no depth and fills every empty pixel of a face cell, so the 3 px stalk became a full opaque side tile on the cell walls: every bamboo block a full-width column with a flat top and no leaves, at every level and under the spyglass. Default: `BambooStalkBlock` states skip the fill, their side faces get the stalk's real indent (`ModelFactory.metalBambooIndent`: 6.5/16, 7/16 when thin), model flag 64 keeps that indent scaled with the cell (`quad_util`) and exempts the faces from the distance-mip alpha test (`quads.frag`). Marker `[Metal-LODTEST] H18 bamboo` |
| `VOXY_LOD_LEAVES_DARK=0` | off (fix on) | Kill switch (H19): LOD leaves back to the bright fill. Vanilla mips leaves (and mangrove roots) with the `dark_cutout` strategy: the texture's holes count as black, so far leaves get darker, and at mip 0 each hole holds 3/4 of the darkest leaf pixel at alpha 0. Voxy bakes leaves as SOLID, so the GL bake keeps those dark hole pixels (its stencil marks them drawn) and `MipGen` darkens the mips like vanilla. The Metal bake has no stencil, took alpha 0 for "not drawn" and filled the holes with the average leaf colour at alpha 255: LOD leaves 7–36 % brighter than vanilla's in green (jungle +17 %, oak +19 %, spruce +24 %, birch +29 %). Default: DARK_CUTOUT bakes skip the fill and count any non-zero pixel as drawn (`MetalViewCapture.emitToStream`); coverage, face bounds and occlusion are unchanged. Marker `[Metal-LODTEST] H19 leaves` |
| `VOXY_LOD_BAMBOO_UNSHADED=0` | off (fix on) | Kill switch (H19): leafy bamboo shaded again. Vanilla's bamboo leaves are `"shade": false` and `"ambientocclusion": false`, the stalk under them is shaded; Voxy keeps one shade flag per model (any shaded quad sets it), so the LOD darkened the leaves by the side-face shade (0.8 / 0.6) and the AO stand-in: leafy bamboo slopes about 17 % darker than Sodium at level 0. Default: bamboo states with leaves bake unshaded (`ModelFactory.metalBambooUnshaded`); their 3/16-wide stalk loses its side shade, a far smaller error. Marker `[Metal-LODTEST] H19 bamboo leaves unshaded` |
| `VOXY_LOD_MSAA=1` / `=2` | `4` (MSAA on) | Kill switch (H17): `1` (or `0`) draws the LOD pass with one sample per pixel again. Default: 4x MSAA (`MetalLodMsaa`) on the plain path, memoryless colour + depth resolved into the bridge. Far slopes are rows of ~1 px step sides and tops; with one sample a sub-pixel camera turn flips whole rows, so snowy slopes crawl. The Iris export and vx opaque material paths keep one sample (log line `H17 LOD MSAA skipped`) |
| `VOXY_LOD_UV_CENTROID=0` | on with MSAA | Kill switch (H20 grid): the LOD shaders interpolate the atlas `uv` with `centroid` while the LOD pass is multisampled. Under MSAA a quad-edge pixel is shaded once at its centre even when the centre lies outside the quad; the extrapolated `uv` goes negative and `modf()` reads the neighbouring atlas tile, so every quad's low-u/low-v edge gets a 1 px line of another texture: a grid over the big flat quads of ice and water seen from above (any pitch, both mip rules; gone with `VOXY_LOD_MSAA=1` and with centroid, which keeps the MSAA edges). Without MSAA the define is not set (centroid is the pixel centre then). Marker `[Metal-LODTEST] uv centroid ON` |
| `VOXY_WATER_ANIMATE=0` | off | Kill switch: freeze LOD water (disables the `water_still` model-atlas cell re-upload that animates LOD water in step with MC) |
| `VOXY_LOD_CLOUDS=0` | off (layer on) | Kill switch: vanilla clouds untouched (they stop at the Cloud Distance and fade from the camera, no clouds over the LODs). Default: `LodCloudLayer` continues the vanilla cloud mesh over the LOD terrain (only where there is LOD terrain, in 16-block columns: `LodTerrainCoverage`), the vanilla mesh stops fading and grows to cover the vanilla terrain. With BSL, its volumetric clouds reach the LOD distance and form only over LOD terrain (`VxLodCloudDistance` pack-text patch + `vxLodCoverage` texture). Marker `[Metal-CLOUDS]` |
| `VOXY_LOD_CLOUDS_DEBUG=1` | off | Paint the LOD cloud layer's clouds magenta, to see where the vanilla mesh hands over. With BSL: replace the volumetric clouds by a solid slab exactly where `vxLodCoverage` says there is LOD terrain (checks the coverage mapping; the whole sky if the texture never arrived) |
| `VOXY_IRIS_GBUFFER_INJECT=0` | off | Kill switch: disable the Iris gbuffer injection (LODs stay hidden while a pack is active, the pre-injection behaviour) |
| `VOXY_LIGHTMAP_SYNC_EVERY_FRAME=1` | off | Kill switch: `glGetTexImage` MC's lightmap every frame (pre-throttle behaviour) instead of only on frames where `LightTexture.updateLightTexture` rewrote it (client tick, ~20 Hz). Marker `[Metal] lightmap sync throttled to <mode>`; `[Metal-LayerB] … lightmapSync=<run>/<skipped>` |
| `VOXY_BRIDGE_RESYNC=every` | `once` | Kill switch: CGLTexImageIOSurface2D re-specification on every GL acquire (the pre-lever-C behaviour; 7+ per frame). Default re-specifies each bridge once per Metal frame (marker `[Metal-RESYNC]`, counts on `[Metal-TIMING]`) |
| `VOXY_METAL_DRAW_BATCH=0` | off (batch on) | Kill switch: per-draw Java JNI indirect loop instead of the native batched loop (A/B on `[Metal-TIMING] jniDrawLoop` at equal `draws=`) |
| `VOXY_MESH_XFACE_FIX=0` | off (fix on) | Kill switch: pre-sync swapped -x/+x neighbour face-occlusion indices at section borders (upstream 1f985ce6). No-op on Metal: the Metal bakery bakes both faces of an axis with the same occlusion bits |
| `VOXY_MESH_FACE_OCCLUDE=0` | off (upstream predicate on) | Kill switch: pre-sync non-opaque face predicate. Upstream 6212d95c/514d0a0e/89b3dacc mesh MORE faces: a same-model neighbour hides a face only when the model culls-same, and a neighbour's occluding face hides this face only when it can be occluded. Marker `[Voxy-SYNC] mesher face-occlusion predicate` On Metal the only visible difference is LOD-0 plant side faces next to an occluding neighbour: the Metal bakery marks fences, panes, walls, slabs and stairs fully opaque, so they never reach this predicate (a null A/B on them is expected). Metal test scene: a flower or crop in a 1-wide slot between two full blocks on the first LOD ring. On GL: fences, panes, walls, slabs, stairs at LOD 0-2. |
| `VOXY_MIP_BLOCKLIGHT_FIX=0` | off (fix on) | Kill switch: pre-sync Mipper packing that shifted the averaged block light out of the byte (every mip ≥ 1 stored 0/noise block light — torches/lava dark at distance). Stored mips need a re-import. Marker `[Voxy-SYNC] mip block-light packing` |
| `VOXY_MIP_SURFACE=0` | off (rule on) | Kill switch (H13/H20): upstream opacity mip (`dbf1188b`) instead of the Metal surface mip. Upstream keeps the most light-opaque of the 8 children, so water and ice (opacity 1) over sand or gravel and a snow layer (0) over grass become the solid block once a coarse cell reaches it (frozen ocean at (237, 383) from above, simulated from the region files, level 4: ice 34 % → 1 %, snow 40 % → 13 %; measured against Sodium at level 1 from Y 450: ΔE 10.1 → 8.3, brightness 0.90 → 0.98, snow kept white 32 % → 61 %), and its tie order (case label x<<2|y<<1|z) lets a bottom child with x=1 beat the top layer. The surface rule counts an uncovered fluid or ice child as opaque, then breaks ties by uncovered child, then top layer first (the pre-`dbf1188b` order). Decides what is STORED: flip it, then `/voxy import current` re-mips the store with the active rule (on the Metal backend importers write every mip level, rule on or off, `WorldUpdater` allLevels; upstream stops at the first unchanged level, so before this a re-import never refreshed levels 1-4); live ingest only rewrites changed sections. Set from `VoxyClient` on the Metal backend only. Marker `[Voxy-MIP] surface mip` |
| `VOXY_MIP_SNOW=0` / `=2` | 1 (snow on the ground) | Snow part of the surface mip (H13). Default: an uncovered snow layer on a solid child that is not leaves counts as opaque and, if it wins, the cell takes the solid's full cube so the terrain keeps its height: the snowy grass itself when the solid is a `snowy=true` block (see `VOXY_MIP_SNOW_GRASS`), else `snow_block`. `0` drops the snow part; `2` applies it on leaves too (the top cell of a snowy tree becomes a white cube: seen from Y 700 the snowy forest read 40 % brighter than the real blocks, so leaves are left out by default). Needs a re-import like `VOXY_MIP_SURFACE` |
| `VOXY_MIP_SNOW_GRASS=0` | on | Snow on a `snowy=true` block (grass, podzol, mycelium: 59 % of voxytest's snow layers) keeps that block for the coarse cell instead of `snow_block`; the bake draws its top as snow (`VOXY_LOD_SNOWY_TOP`). A `snow_block` is white on all six faces: seen from the side a coarse level was twice as white as level 0 and, since a spot's LOD level changes with its place on screen, the snow "moved with the camera" (same world spot across a 20-degree turn, level 0 -> 1: white 4.2 % -> 8.1 %; with the snowy grass 10.2 % -> 11.1 %. Top view against Sodium, level 1: ΔE 8.3 against 7.4 with `snow_block`, snow kept white 61 % against 62 %). `0` stores `snow_block` again. Needs a re-import |
| `VOXY_LOD_SNOWY_TOP=0` | on | Bake (Metal): `snowy=true` states take `snow_block`'s UP face and no colour provider. Vanilla never shows that top (the snow layer covers it) and its model (`grass_block_snow`) has no tinted quad, but the Metal capture marks every pixel tinted, so the biome grass colour tinted the snow fringe of the side. `0` reverts (grey grass top, tinted). Marker `[Metal-LODTEST] H13 snowy top` |
| `VOXY_SHADER_DEFINE_VERSION=N` | 1 | Value of the `VOXY` define handed to Iris packs (upstream 13230c27 contract v1; packs may test `#if VOXY >= N`). `0` = pre-sync bare define. Do not emit 2 until the depth-hack (eda60134) exists on GL and Metal. Marker `[Voxy-SYNC] Iris shader define` |
| `VOXY_SYNC_UNDEFINED_SKYLIGHT=0` | off (sky 15 on) | Kill switch: pre-sync zero fill for sections that are not in storage (upstream 47053483 fills air with sky light 15 so bordering LOD faces are not cave-dark) |
| `VOXY_SECTION_FREE_ASSERT=1` | off (log) | Upstream c7166d3f/c2dca44e assertion that a section is never freed while dirty/queued. Fork default logs and refuses to free the section (it stays alive and is saved by the thread that dirtied it): the check fires inside ActiveSectionTracker's stripe write lock (no try/finally), so a throw would leak the lock and stall ~1/64 of all section keys. `1` throws like upstream |
| `VOXY_SAVE_BACKPRESSURE=0` | off (backpressure on) | Upstream/dev a15d5e2b: the lock-free unload path enqueues saves blocking, so over the 5000-entry soft cap the unloading thread steals save jobs and the queue (and the dirty sections it pins, 256 KB each) stays bounded. `0` = non-blocking, unbounded |
| `VOXY_SHUTDOWN_WAIT_MS=N` | 30000 | Bound on VoxyInstance.shutdown's wait for a world still in use AFTER the save queue has been drained; on timeout the world is left open (storage recovers an unclean close) instead of freezing the window forever in a crash path. `0` = wait forever (upstream) |
| `VOXY_SYNC_CHUNK_POS_CHECK=0` | off (check on) | Kill switch: pre-sync unchecked chunk-ring slot read (upstream 6189ee38 rejects a slot holding a chunk from another position after death/teleport) |
| `VOXY_NODE_UPLOAD_CAP_KB=N` | 1000 | Per-run geometry upload cap in the async node manager (upstream 36f85026); `0` restores the uncapped loop. Unified memory on Apple Silicon may tolerate a larger cap — measure section fill rate vs frame time |
| `VOXY_GEOMETRY_ALLOC_ALIGN=N` | 128 | Geometry allocation granule in elements (power of two). Upstream 72b3ade6 went 1024 → 128 for ~20% less geometry memory; `1024` restores pre-sync |
| `VOXY_RD_PROCESS_RATE=N` | 40 | Render-distance tracker add/remove budget per rendered frame (upstream 27f82dda doubled it; the fork applies it only with the 19-bit request ids); `20` restores pre-sync |
| `VOXY_WORKER_RETHROW=0` | off (rethrow on) | Pre-sync worker failure handling: Async Node Manager / Model factory threads log and exit instead of surfacing their exception on the render thread (upstream 36f85026/02e490e0 — a crash report with the real cause instead of frozen LODs) |
| `VOXY_CMDGEN_MERGE=0` | off (merging on) | Kill switch (PR #66): `cmdgen.comp` emits one draw per visible face group again instead of merging a section's contiguous visible groups into one draw (up to `SharedIndexBuffer.QUAD_CAPACITY` = 16380 quads; Metal only, GL never merged). Marker: `[Metal-LODTEST] cmdgen draw merging ON/OFF` |
| `VOXY_NEAR_FIRST=0` | off (near first on) | Kill switch (PR #66): LOD loading order from before #66. `RingTracker` processes pending loads, then unloads, in hash-map order instead of loads nearest the camera first, and `RenderGenerationService` ranks build jobs by LOD level and retries only, without the distance band to the camera. Marker when off: `VOXY_NEAR_FIRST=0: LOD loading and build order as before PR #66` |
| `VOXY_ATLAS_GROW=0` | off (growth on) | Kill switch (PR #66): allocate the whole Metal model atlas at start (256 rows, ~0.5 GB with mips) instead of 16 rows that double on demand. `VOXY_ATLAS_ZERO_INIT=0` still skips zeroing. Marker when off: `[Metal-ATLAS] VOXY_ATLAS_GROW=0` |
| `VOXY_CTOR_FAILURE_CLEANUP=0` | off (cleanup on) | Kill switch for the A11 fix: a failed VoxyRenderSystem construction releases every component it had already built (newest first). Marker: `Voxy render system construction failed, releasing N partially built components` |
| `VOXY_METAL_ARENA_RAM_SCALE=0` | off (scaling on) | Kill switch: fixed 4 GB geometry arena. Default = physical RAM / 16, clamped to 1-4 GB (16 GB Mac -> 1 GB, 48 GB -> 3 GB): the arena is a Shared MTLBuffer that becomes fully resident and wired on the first command buffer that binds it, while sessions measured ~440 MB of real geometry. NodeCleaner evicts under 256 MB free. `-Dvoxy.geometryBufferSizeOverrideMB=N` overrides both |
| `VOXY_VX_SKY_FLOOR_UNDERWATER=1` / `=skip` | column | Opaque LOD pixels behind LOD water. The floor was written for the water program; once the pack-shaded opaque resolve became the default it lifted deep seafloors from sky ~0-3 to 12, so far water looked shallow and the bottom showed through. Default: the floor follows the vertical water column (trans/opaque depth pair unprojected with the LOD projection, projected on view-space up), `min(12, 15 - column)` levels, so beaches and river beds stay lit and deep floors keep their stored sky light. `=skip`: no floor behind water. `=1`: floor them like land. Any translucent LOD fragment counts as water here (ice, stained glass). `VOXY_VX_SAMPLER_FIX=0` also disables it (stale sampler -> trans depth reads 0) |
| `VOXY_VX_SKY_FLOOR_WATER_ATTEN=<f>` | 1.0 | Sky levels lost per block of LOD water for the column floor |
| `VOXY_VX_LOD_LEAVES_PARITY=0` | off (fix on) | Kill switch (H11): the pack's `voxy_opaque` text stays byte-identical, so far LOD leaves are lit with no AO and darkened by BSL's contact march again (the darker LOD forest past the RD 16 ring). Default: from 128 to 256 blocks the leaves blend into the AO stand-in and out of the march. Marker `[Metal-LODTEST] vx resolve LOD leaves parity ON` (`FAILED` names the pack-text anchor that drifted) |
| `VOXY_VX_LOD_LEAVES_AO=<f>` | 0.90 | AO stand-in for far LOD leaves (the pack squares it: ×0.81) |
| `VOXY_VX_LOD_LEAVES_MARCH=<f>` | 0.0 | Scale of BSL's contact-march seed on far LOD leaves (1 = the pack's march) |
| `VOXY_VX_LOD_LEAVES_FADE=start,end` | 128,256 | View distance in blocks over which the leaves parity fades in |
| `VOXY_VX_ICE_TRANSLUCENT=0` | off (fix on) | Kill switch: with a vx shader pack, LOD ice baked solid again (the no-pack H15 solid bake and H4 bake over water), lit by `voxy_opaque` without the pack's ice reflections. Default: translucent under a vx pack. Marker `[Metal-LODTEST] vx pack LOD ice translucent` |
| `VOXY_VX_FOG_CAP=<f>` | 2.0 | Where the vx fog cap on LOD pixels starts, as a multiple of the RD border (`far` in deferred1, `uVxRingCull` for LOD water). `0` turns the cap off (LOD fog exactly the pack's). Default 2.0 (H23 follow-up): from the border to 2·far the LOD gets the pack's own fog, as Sodium would; at 1.0 the cap started at the border and kept the LOD up to 8.5 L* darker than RD 32 at noon (296–640 blocks, top-down, BSL `FOG_DENSITY_LOD` 1.0). With `VOXY_VX_FOG_CAP_XZ=0` the default stays 1.0. Marker: `vx-branch Fog clamped to 2.00*far`, `clamped to 2.00*(uVxRingCull) live` |
| `VOXY_VX_FOG_CAP_XZ=0` | off (fix on) | Kill switch (H23): the vx fog cap clamps the 3D view distance to `far` again (deferred1 and LOD-water text byte-identical to before), bringing back the fog step at the RD border. Marker: both `[Metal-LODTEST] vx fog cap ON` lines end in `cap 3D hard clamp` |
| `VOXY_VX_FOG_KNEE=<f>` | 1.0 | Soft-knee width of the horizontal fog cap, as a multiple of the cap distance: past the cap distance the horizontal distance rolls off to at most (1 + f)·cap. `0` = hard horizontal clamp (measured: does not remove the step). Larger = closer to the pack's own far fog, less rain/night protection (measured: 2, 4, 8 only scale the noon darkening down; moving the cap out with `VOXY_VX_FOG_CAP` removes it) |
| `VOXY_TRANS_NEAR_CULL_FULLRING=0` | on | Kill switch (H23): the masked translucent near-cull, the water ring parity and the seafloor-dim ring go back to `rdBlocks − 16`, so LOD water draws under Sodium's in 240–256 at RD 16. Marker: `trans near-cull runtime: … fullRing=true` |
| `VOXY_TRANS_STAIR_CUT=0` | on | Kill switch (H23): past the near-cull radius, LOD water inside a section Sodium draws is no longer ghosted, so it draws under Sodium's water in its section staircase (`rdBlocks` to ~`rdBlocks + 22`: a bright line on the sea with a vx pack) and, in staircase sections with kelp, the depth-bound test discards it with its depth (pale LOD seafloor under Sodium's water). Default: `ChunkBoundRenderer` keeps one bit per section the mask draws (same sets and cylinder; 128 KiB per viewport, changed words uploaded) and quads.frag looks up the fragment's section. Markers `[Metal-LODTEST] trans stair cut ON`, `bound-mask staircase map ON` |
| `VOXY_GEOMETRY_FIT_GATE=0` | on (Metal) | Kill switch: the upload loop's 50 MB gate counts holes as free, so a fragmented arena could pass it and `createMeta` threw `Geometry OOM` mid-mutation (worker death -> crash). Default defers the section to the queue head until a contiguous block exists and backs off 2 ms instead of spinning while gated. GL unchanged |
| `VOXY_METAL_MSL_PIN=0` | pinned | Kill switch: `newLibraryWithSource` with `options:nil` (newest MSL the OS offers). Default pins `MTLLanguageVersion3_0` so the dev box compiles what macOS 13 compiles; all 160 cached runtime shaders compile under 3.0 |
| `VOXY_CTOR_FAIL_ONCE=1` | off | Diagnostic for the A11 on-device check: fails the first renderer construction after the worker threads start. With a shader pack active the level renderer disables the pack for that session and rebuilds; without one it crashes. Expect `releasing 8 partially built components`. Remove once verified |
| `VOXY_IRIS_DISABLE_PERSIST=1` | off | Kill switch: upstream's MixinLevelRenderer fallback calls Iris's setShadersEnabledAndApply(false), which saves enableShaders=false, so one renderer failure turned the pack off for every later launch (2026-09-26: the A11 test did this, and the no-pack shader bug then crashed every join). Default on Metal: the same disable, with the saved value restored in a finally once the reload is done. Iris re-reads the file on its own reloads, so R or re-enabling the pack retries it |
| `VOXY_BOUND_TRANS_SPLIT=all` / `=0` | contract only | The coverage-epsilon split (94bc66bf) relies on the translucent near-cull, which is only compiled under the vx contract. Without a pack it let LOD water and plants show through inside the vanilla ring, so it now runs only under a contract pack with `VOXY_TRANS_NEAR_CULL` on. `all` forces it everywhere (pre-2026-09-26), `0` disables it |
| `VOXY_POOL_SHUTDOWN_FINALLY=0` | on | Kill switch: the service pool releases its worker threads even when a service is still registered (otherwise every Dedicated Voxy Worker stays parked for the rest of the process) |
| `VOXY_SHUTDOWN_PER_STEP=0` | on | Kill switch: renderer teardown runs each component step in its own try, so one throwing step no longer skips the rest (a skipped mesh-service shutdown also blocked the pool shutdown) |
| `VOXY_IRIS_PACK_PREDICATE=mode` | hybrid (Metal) / current (GL) | Iris 'pack enabled' predicate that also selects gbuffer-inject vs composite on Metal: `hybrid` = pack loaded AND pipeline null-or-IrisRenderingPipeline, `quick` = pre-sync `Iris.isPackInUseQuick()`, `current` = pure upstream 1952d3df (drops LODs under Iris's vanilla fallback) |
| `VOXY_FRAME_TIMING=1` | off | Print `[Metal-TIMING]` (hotWait / drawFlushWait / bridgeWait / jniDrawLoop / lightmapSync / resync) and `[Metal-VXTIMING]` (GL-side vx passes, GPU via async timer queries) every 600 frames. Close F3 while sampling: vanilla's GPU-utilization timer owns `GL_TIME_ELAPSED` |
| `VOXY_VX_TIMING=0` | off | With `VOXY_FRAME_TIMING=1`: keep only `[Metal-TIMING]` (no GL queries) |
| `VOXY_VX_TIMING_GPU=0` | off | `[Metal-VXTIMING]` CPU brackets only |

## Running

```bash
./gradlew runClient
```

Useful log markers: `[Metal-DEFINES]` (shader variant), `[Metal-WATERBAKE]`
(fluid bake alpha coverage), `[Metal-LayerB]` (per-frame draw counts),
`IOSurfaceBridgeCompositor` (composite mode and target).

## Known limitations / backlog

- **SSAO** is not ported (interim brightness multiplier instead).
- **Sky-aware composite**: MC 1.21.11 does not have the sky in the main RT
  when Voxy composites, so the bridge's fog-coloured clear acts as the far
  sky and the alpha-discard composite cannot be enabled yet. Fixing this
  requires hooking the composite after MC's sky pass.
- **Clouds over the LODs** (`LodCloudLayer`, kill switch `VOXY_LOD_CLOUDS=0`):
  without a shader pack, the vanilla cloud mesh covers the vanilla terrain
  and a cell-marching cloud slab drawn in the LOD frame continues it out to
  the LOD distance (same cells, drift, height and face shades), only over
  LOD terrain: the mesher records which 16-block columns of each top-level
  section hold any non-air voxel (`LodTerrainCoverage`), so ground that was
  never generated gets no clouds. Seen from above at a shallow angle, the
  clouds over the last terrain still show against the void behind it
  (parallax: they float ~130 blocks above the ground). Shader packs draw
  their own clouds; for BSL's volumetric clouds (`DrawCloudVolumetric`,
  `lib/atmospherics/clouds.glsl`) a pack-text patch (`VxLodCloudDistance`,
  through `MixinIncludeProcessor`) does the same: the clouds reach the LOD
  distance instead of stopping ~1 750 blocks out (the pack's `fadeEnd`),
  and they form only over LOD terrain, sampling `vxLodCoverage`, a
  toroidal R8 texture of the same coverage at 32 blocks per texel
  (`LodCoverageGlTexture`, uniform `vxLodCoverageInfo`). Water reflections
  keep the pack's fade. Other packs' clouds are untouched (the patch is
  anchored on BSL's text and logs if it drifts). Not done: the camera
  inside the 4-block cloud layer without a pack (vanilla clouds only
  there).
- **Synchronous GPU model**: 3 × `waitUntilCompleted` per frame. The fence
  machinery added in `abcf14b3` is the building block for going async
  (estimated to push well past the current ~111 FPS).
- **Visible LOD↔terrain transition on water** and residual underwater
  artifacts — under active investigation.
- **LOD water animation** (`WaterAnimator`) covers the still-water sprite
  only: the source-water model's UP/DOWN atlas cells re-upload the current
  `block/water_still` frame every frametime ticks. The `water_flow` side
  faces and flowing-water states stay frozen at their baked frame, and the
  animation phase matches MC's cadence but not its exact start offset —
  both are follow-ups.
- **Iris shader packs** render the Metal LODs via **gbuffer injection**
  (`IrisGbufferInjector`, default ON, kill switch
  `VOXY_IRIS_GBUFFER_INJECT=0`): at the head of Sodium's SOLID pass the LOD
  bridge color + an R32F depth export of the LOD pass are drawn into the
  pack's SOLID terrain framebuffer (colortex0 attachment only; the FBO's
  DRAWBUFFERS list is saved/restored) with `gl_FragDepth` unprojected from
  Voxy's MVP and reprojected through MC's vanilla MVP — i.e. the pack's
  depthtex0 convention. Because the pack sky sits at depth 1.0 before SOLID,
  LOD pixels (depth < 1.0) survive the pack's deferred/composite/final
  chain, and Iris's near terrain depth-tests over them. Voxy's own env fog
  is disabled in this mode (the pack shades the injected pixels). Expected
  pack-variability caveats: LODs receive **no per-pixel shadows** (they
  never render into the shadow map); deferred-lighting packs may shade LODs
  flat (gbuffer normals/material IDs aren't written, only color + depth);
  and pack fog saturates at MC's far plane, so very distant LODs take the
  pack's maximum fog rather than a Voxy-specific curve.
