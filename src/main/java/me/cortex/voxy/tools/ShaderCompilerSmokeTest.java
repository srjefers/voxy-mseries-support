package me.cortex.voxy.tools;

import me.cortex.voxy.client.core.gpu.shader.RuntimeShaderCompiler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Standalone smoke test for {@link RuntimeShaderCompiler}: walks Voxy's
 * shaders/ tree, attempts GLSL → SPIRV → MSL for each stage with the
 * runtime defines we pulled from grep'ing the Java source, and reports
 * pass/fail counts plus first-failure error per shader.
 *
 * Invoked via the {@code testShaderCompiler} Gradle task — not part of the
 * mod runtime. Lives under {@code me.cortex.voxy.tools} to make that obvious.
 */
public final class ShaderCompilerSmokeTest {

    private ShaderCompilerSmokeTest() {}

    private record ShaderCase(String relPath, RuntimeShaderCompiler.Stage stage, Map<String, String> defines, String label, String append) {
        ShaderCase(String relPath, RuntimeShaderCompiler.Stage stage, Map<String, String> defines, String label) {
            this(relPath, stage, defines, label, null);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "src/main/resources/assets/voxy/shaders").toAbsolutePath();
        if (!Files.isDirectory(root)) {
            System.err.println("Shaders directory not found: " + root);
            System.exit(2);
        }

        Map<String, String> empty = Map.of();
        // Defines pulled from MDICSectionRenderer.java:58–91 — cmdgen.comp gets compiled twice
        // with different TRANSLUCENT_DISTANCE_BUFFER_BINDING values per pipeline.
        Map<String, String> cmdgenA = Map.of(
                "TRANSLUCENT_WRITE_BASE", "1024",
                "TEMPORAL_OFFSET", "0",
                "TRANSLUCENT_DISTANCE_BUFFER_BINDING", "7",
                "HAS_STATISTICS", "1",
                "STATISTICS_BUFFER_BINDING", "8");

        // Defines for M9-migrated shaders — keep in sync with the Java callers
        // (FullscreenBlit constructors in AbstractRenderPipeline / NormalRenderPipeline).
        Map<String, String> blitDepthCutoutFog = Map.of("EMIT_COLOUR", "", "USE_ENV_FOG", "");

        ShaderCase[] cases = new ShaderCase[]{
                new ShaderCase("post/noop.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "post/noop.frag (no defines)"),
                new ShaderCase("post/blit_texture_cutout.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "post/blit_texture_cutout.frag"),
                new ShaderCase("post/depth0.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "post/depth0.frag"),
                new ShaderCase("post/depth_copy.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "post/depth_copy.frag (M9 — UBO push)"),
                new ShaderCase("post/blit_texture_depth_cutout.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "post/blit_texture_depth_cutout.frag (Iris path — no EMIT_COLOUR)"),
                new ShaderCase("post/blit_texture_depth_cutout.frag", RuntimeShaderCompiler.Stage.FRAGMENT, blitDepthCutoutFog, "post/blit_texture_depth_cutout.frag (NormalRenderPipeline — EMIT_COLOUR + USE_ENV_FOG)"),
                new ShaderCase("hiz/blit.fsh", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "hiz/blit.fsh"),
                new ShaderCase("post/fullscreen.vert", RuntimeShaderCompiler.Stage.VERTEX, empty, "post/fullscreen.vert"),
                new ShaderCase("hiz/blit.vsh", RuntimeShaderCompiler.Stage.VERTEX, empty, "hiz/blit.vsh (M9 — TRIANGLE_STRIP corners)"),
                new ShaderCase("chunkoutline/outline.vsh", RuntimeShaderCompiler.Stage.VERTEX, empty, "chunkoutline/outline.vsh (M9 — integer-mix extension)"),
                new ShaderCase("chunkoutline/outline.fsh", RuntimeShaderCompiler.Stage.FRAGMENT, empty, "chunkoutline/outline.fsh"),
                new ShaderCase("lod/gl46/prep.comp", RuntimeShaderCompiler.Stage.COMPUTE, empty, "lod/gl46/prep.comp"),
                // hiz/hiz.comp (subgroups) removed 2026-09-26: HiZBuffer2 is never created on any backend
                // (Viewport comments it out), and its known MSL failure made this task exit 1 on every run,
                // hiding new failures.
                new ShaderCase("lod/gl46/cmdgen.comp", RuntimeShaderCompiler.Stage.COMPUTE, cmdgenA, "lod/gl46/cmdgen.comp + injected defines"),
                new ShaderCase("lod/hierarchical/debug/setup.comp", RuntimeShaderCompiler.Stage.COMPUTE, empty, "lod/hierarchical/debug/setup.comp"),
                new ShaderCase("util/scatter.comp", RuntimeShaderCompiler.Stage.COMPUTE,
                        Map.of("INPUT_BUFFER_BINDING", "0", "OUTPUT_BUFFER1_BINDING", "1", "OUTPUT_BUFFER2_BINDING", "2", "PUSH_BINDING", "14"),
                        "util/scatter.comp (M9 — UBO push)"),
                new ShaderCase("util/memcpy.comp", RuntimeShaderCompiler.Stage.COMPUTE,
                        Map.of("INPUT_HEADER_BUFFER_BINDING", "0", "INPUT_DATA_BUFFER_BINDING", "1", "OUTPUT_BUFFER_BINDING", "2"),
                        "util/memcpy.comp"),
                new ShaderCase("bakery/position_tex.vsh", RuntimeShaderCompiler.Stage.VERTEX,
                        Map.of("PUSH_BINDING", "14"),
                        "bakery/position_tex.vsh (M9 — UBO push)"),
                new ShaderCase("bakery/position_tex.fsh", RuntimeShaderCompiler.Stage.FRAGMENT, empty,
                        "bakery/position_tex.fsh (M9 — binding-based sampler)"),
                // M13 chunk 1: Metal-native bakery uses BAKERY_SINGLE_ATTACHMENT
                // to gate out the metadata colour output so the shader matches
                // the single-attachment Metal bake target.
                new ShaderCase("bakery/position_tex.fsh", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("BAKERY_SINGLE_ATTACHMENT", ""),
                        "bakery/position_tex.fsh (M13 — Metal single-attachment)"),
                // MDIC's terrain shaders — realistic defines for the non-Iris,
                // non-debug, no-NV-barrycoords path (the configuration Voxy on
                // Mac will run with first).
                new ShaderCase("lod/gl46/quads3.vert", RuntimeShaderCompiler.Stage.VERTEX,
                        Map.of(
                                "NO_SHADE_FACE_TINT", "1.0",
                                "UP_FACE_TINT", "1.0",
                                "DOWN_FACE_TINT", "0.5",
                                "Z_AXIS_FACE_TINT", "0.8",
                                "X_AXIS_FACE_TINT", "0.6"),
                        "lod/gl46/quads3.vert (MDIC terrain — non-Iris baseline)"),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty,
                        "lod/gl46/quads.frag (MDIC terrain — non-Iris baseline; PATCHED_SHADER undef)"),
                // M12 chunk 6 follow-up: non-GL backends define VOXY_NO_ATLAS so
                // quads.frag emits a debug per-instance colour instead of
                // sampling the (still-GL-only) ModelTextureBakery atlas.
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_NO_ATLAS", ""),
                        "lod/gl46/quads.frag (Metal — VOXY_NO_ATLAS debug colour path)"),
                // M13 chunk 5: fog-enabled Metal terrain path. quads3.vert
                // adds the voxyFogDist out-varying + a length(cornerPoint -
                // cameraSubPos) computation; quads.frag mixes voxyFogColour
                // in at the end. Both should still transpile to MSL cleanly.
                new ShaderCase("lod/gl46/quads3.vert", RuntimeShaderCompiler.Stage.VERTEX,
                        Map.of(
                                "NO_SHADE_FACE_TINT", "1.0",
                                "UP_FACE_TINT", "1.0",
                                "DOWN_FACE_TINT", "0.5",
                                "Z_AXIS_FACE_TINT", "0.8",
                                "X_AXIS_FACE_TINT", "0.6",
                                "USE_ENV_FOG", ""),
                        "lod/gl46/quads3.vert (Metal — USE_ENV_FOG fog dist out)"),
                // Translucent water variant (2026-05-26): VOXY_WATER_DEPTH_BIAS
                // nudges water toward the camera so it wins the depth test vs the
                // seafloor LOD. Verify the biased vertex path transpiles to MSL.
                new ShaderCase("lod/gl46/quads3.vert", RuntimeShaderCompiler.Stage.VERTEX,
                        Map.of(
                                "NO_SHADE_FACE_TINT", "1.0",
                                "UP_FACE_TINT", "1.0",
                                "DOWN_FACE_TINT", "0.5",
                                "Z_AXIS_FACE_TINT", "0.8",
                                "X_AXIS_FACE_TINT", "0.6",
                                "USE_ENV_FOG", "",
                                "VOXY_WATER_DEPTH_BIAS", "0.0008"),
                        "lod/gl46/quads3.vert (Metal — translucent water depth bias)"),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_NO_ATLAS", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — VOXY_NO_ATLAS + USE_ENV_FOG)"),
                // M13 chunk 1 Metal path with the VOXY_NO_DEPTH_BOUND kill
                // switch active (the pre-chunk-3 default): real atlas bakery,
                // depth-bound sample compiled out, fog enabled.
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_NO_DEPTH_BOUND", "", "VOXY_FORCE_OPAQUE_ALPHA", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — atlas bakery + USE_ENV_FOG)"),
                // Translucent water variant (2026-05-26): the TRANSLUCENT branch
                // emits the tuned ocean-blue water colour and fog-fades it. Mirror
                // the Metal translucent pipeline's frag defines so the smoke test
                // covers that early-return path (TRANSLUCENT + USE_ENV_FOG).
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_NO_DEPTH_BOUND", "", "VOXY_FORCE_OPAQUE_ALPHA", "",
                               "TRANSLUCENT", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — translucent water + USE_ENV_FOG)"),
                // Optional debug path: real atlas bakery with magenta-missing
                // fallback when bakery output is empty.
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_NO_DEPTH_BOUND", "", "VOXY_DEBUG_MAGENTA_MISSING", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — atlas bakery + magenta missing)"),
                // M13 chunk 3: chunk-bound depth mask. The Metal default now
                // ENABLES the depth-bound sample (no VOXY_NO_DEPTH_BOUND) —
                // verify the depthTex texelFetch path transpiles for both the
                // opaque and translucent pipelines, plus the VOXY_BOUND_DEBUG
                // red-tint verification variant. The mask's own raster
                // pipeline (chunkoutline/outline.vsh + outline.fsh) is
                // covered by the cases near the top of this list.
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_FORCE_OPAQUE_ALPHA", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — depth-bound enabled default)"),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_FORCE_OPAQUE_ALPHA", "", "TRANSLUCENT", "", "USE_ENV_FOG", ""),
                        "lod/gl46/quads.frag (Metal — depth-bound enabled translucent)"),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_FORCE_OPAQUE_ALPHA", "", "USE_ENV_FOG", "", "VOXY_BOUND_DEBUG", ""),
                        "lod/gl46/quads.frag (Metal — depth-bound VOXY_BOUND_DEBUG red tint)"),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("VOXY_FORCE_OPAQUE_ALPHA", "", "USE_ENV_FOG", "", "VOXY_BOUND_DEBUG", "",
                                "VOXY_LOD_MAGENTA", ""),
                        "lod/gl46/quads.frag (Metal — VOXY_LOD_MAGENTA owner tint + red bound debug)"),
                // M9 — MDIC's compute pipelines (cmdgen already covered above).
                new ShaderCase("util/prefixsum/simple.comp", RuntimeShaderCompiler.Stage.COMPUTE,
                        Map.of("IO_BUFFER", "0"),
                        "util/prefixsum/simple.comp (MDIC prefix-sum fallback)"),
                new ShaderCase("util/prefixsum/inital3.comp", RuntimeShaderCompiler.Stage.COMPUTE,
                        Map.of("IO_BUFFER", "0"),
                        "util/prefixsum/inital3.comp (MDIC prefix-sum subgroup)"),
                new ShaderCase("lod/gl46/buildtranslucents.comp", RuntimeShaderCompiler.Stage.COMPUTE,
                        Map.of(
                                "TRANSLUCENT_WRITE_BASE", "1024",
                                "TRANSLUCENT_DISTANCE_BUFFER_BINDING", "5",
                                "TRANSLUCENT_OFFSET", "500000"),
                        "lod/gl46/buildtranslucents.comp"),
                new ShaderCase("lod/gl46/cull/raster.vert", RuntimeShaderCompiler.Stage.VERTEX, empty,
                        "lod/gl46/cull/raster.vert"),
                new ShaderCase("lod/gl46/cull/raster.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty,
                        "lod/gl46/cull/raster.frag"),
                // LOD cloud layer (LodCloudLayer): proxy quad + cell march with gl_FragDepth.
                new ShaderCase("clouds/lod_clouds.vert", RuntimeShaderCompiler.Stage.VERTEX, empty,
                        "clouds/lod_clouds.vert (LOD cloud layer proxy quad)"),
                new ShaderCase("clouds/lod_clouds.frag", RuntimeShaderCompiler.Stage.FRAGMENT, empty,
                        "clouds/lod_clouds.frag (LOD cloud layer cell march)"),
                // M12 chunk 5 Metal cull stub — force-all-visible compute.
                new ShaderCase("lod/gl46/force_all_visible.comp", RuntimeShaderCompiler.Stage.COMPUTE, empty,
                        "lod/gl46/force_all_visible.comp (M12 Metal cull stub)"),
                // Phase C (issue #11) material g-buffer: quads.frag's PATCHED_SHADER
                // path + the MetalVxGbufferEmitter appended, writing the 3 MRT planes.
                // Probes that this permutation transpiles to MSL on Apple before the
                // pipeline is wired on-device (MDIC vxMaterialMode path).
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "VOXY_FORCE_OPAQUE_ALPHA", "",
                               "NO_SHADE_FACE_TINT", "1.0", "UP_FACE_TINT", "1.0", "DOWN_FACE_TINT", "0.5",
                               "Z_AXIS_FACE_TINT", "0.8", "X_AXIS_FACE_TINT", "0.6"),
                        "lod/gl46/quads.frag (Phase C material g-buffer — opaque)",
                        me.cortex.voxy.client.core.util.MetalVxGbufferEmitter.SOURCE),
                new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT,
                        Map.of("PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "TRANSLUCENT", "",
                               "NO_SHADE_FACE_TINT", "1.0", "UP_FACE_TINT", "1.0", "DOWN_FACE_TINT", "0.5",
                               "Z_AXIS_FACE_TINT", "0.8", "X_AXIS_FACE_TINT", "0.6"),
                        "lod/gl46/quads.frag (Phase C material g-buffer — translucent)",
                        me.cortex.voxy.client.core.util.MetalVxGbufferEmitter.SOURCE),
        };
        java.util.List<ShaderCase> all = new java.util.ArrayList<>(java.util.Arrays.asList(cases));
        all.addAll(liveMdicCases());

        int passSpv = 0, failSpv = 0, passMsl = 0, failMsl = 0;
        StringBuilder failures = new StringBuilder();
        long start = System.nanoTime();
        // assetsBase is the directory CONTAINING `assets/`, i.e. the resource root
        // (src/main/resources). expand() prepends "assets/" + namespace + "/shaders/".
        Path assetsBase = root.getParent().getParent().getParent();
        // Optional last step: compile the MSL into a Metal library (MSL 3.0 pinned by the dylib), which
        // catches MSL-level errors the transpile alone cannot. Skipped when the dylib is not available.
        long metalDevice = 0;
        int passLib = 0, failLib = 0;
        try {
            if (me.cortex.voxy.client.core.metal.MetalNative.load()) {
                metalDevice = me.cortex.voxy.client.core.metal.MetalNative.mtlCreateSystemDefaultDevice();
            }
        } catch (Throwable t) {
            metalDevice = 0;
        }
        for (ShaderCase c : all) {
            String src = expandImports(root.resolve(c.relPath), assetsBase);
            if (c.append() != null) src = src + c.append();
            RuntimeShaderCompiler.Result spvResult;
            try {
                spvResult = RuntimeShaderCompiler.compile(src, c.stage, c.defines, RuntimeShaderCompiler.Target.VULKAN_SPIRV);
                System.out.printf("PASS spv  %5d B  %s%n", spvResult.spirv().length, c.label);
                passSpv++;
            } catch (Throwable t) {
                System.out.printf("FAIL spv             %s%n", c.label);
                failures.append("  ").append(c.label).append(" [SPIRV]: ").append(t.getMessage()).append('\n');
                failSpv++;
                continue;
            }
            try {
                RuntimeShaderCompiler.Result mslResult = RuntimeShaderCompiler.compile(src, c.stage, c.defines, RuntimeShaderCompiler.Target.METAL_MSL);
                int mslLen = mslResult.mslSource() == null ? 0 : mslResult.mslSource().length();
                System.out.printf("PASS msl  %5d ch %s%n", mslLen, c.label);
                passMsl++;
                if (metalDevice != 0 && mslResult.mslSource() != null) {
                    long lib = me.cortex.voxy.client.core.metal.MetalNative.mtlDeviceNewLibraryWithSource(metalDevice, mslResult.mslSource());
                    if (lib != 0) {
                        me.cortex.voxy.client.core.metal.MetalNative.mtlRelease(lib);
                        passLib++;
                    } else {
                        System.out.printf("FAIL lib             %s%n", c.label);
                        failures.append("  ").append(c.label).append(" [METAL LIB]: ")
                                .append(me.cortex.voxy.client.core.metal.MetalNative.mtlGetLastCompileError()).append('\n');
                        failLib++;
                    }
                }
            } catch (Throwable t) {
                System.out.printf("FAIL msl             %s%n", c.label);
                failures.append("  ").append(c.label).append(" [MSL]: ").append(t.getMessage()).append('\n');
                failMsl++;
            }
        }
        int failLink = metalDevice != 0 ? linkLiveMdicPipelines(root, assetsBase, failures) : 0;
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println();
        System.out.printf("=== SPV: %d/%d  MSL: %d/%d  METAL LIB: %s  in %d ms ===%n",
                passSpv, passSpv + failSpv, passMsl, passMsl + failMsl,
                metalDevice != 0 ? (passLib + "/" + (passLib + failLib)) : "skipped (no dylib)", ms);
        if (failures.length() > 0) {
            System.out.println("Failures:");
            System.out.println(failures);
            System.exit(1);
        }
    }

    /** One live MDIC layer: its define set, whether it is the opaque layer, whether it writes the 3-plane material g-buffer. */
    private record MdicLayer(String label, Map<String, String> defines, boolean opaque, boolean material, boolean contract) {}

    /**
     * The MDIC terrain pipelines with the define sets the Metal backend builds today (MDICSectionRenderer,
     * Metal branch), for every pack state and the material kill switches. The older hand-written cases
     * above predate most of these defines, which let a fragment-only reference to the model buffer ship:
     * without a pack the opaque pipeline did not compile and every world join crashed (2026-09-26).
     * Keep this in sync with MDICSectionRenderer.
     */
    private static java.util.List<MdicLayer> liveMdicLayers() {
        Map<String, String> common = new java.util.LinkedHashMap<>();
        common.put("NO_SHADE_FACE_TINT", "1.0f");
        common.put("UP_FACE_TINT", "1.0f");
        common.put("DOWN_FACE_TINT", "0.5f");
        common.put("Z_AXIS_FACE_TINT", "0.8f");
        common.put("X_AXIS_FACE_TINT", "0.6f");
        common.put("VOXY_METAL_BOUND_SSBO", "");
        common.put("VOXY_LOD_FIXED_MIP", "");
        common.put("VOXY_LOD_DIST_MIP", "");
        common.put("VOXY_ATLAS_MAX_LOD", "3.0");
        common.put("VOXY_LOD_DIST_MIP_BIAS", "0.0000");
        common.put("VOXY_LOD_ABS_INDENT", "");
        common.put("VOXY_WLOG_TINT_FIX", "");
        common.put("VOXY_METAL_BI_FIX", "");

        Map<String, String> opaque = new java.util.LinkedHashMap<>(common);
        opaque.put("VOXY_FORCE_OPAQUE_ALPHA", "");
        opaque.put("VOXY_LOD_STEP_ALL", "");
        opaque.put("VOXY_LOD_MIP_DISCARD", "");
        opaque.put("VOXY_LOD_MIP_DISCARD_ALPHA", "0.5000");
        opaque.put("VOXY_LOD_PLANT_EDGEFADE", "");
        opaque.put("VOXY_LOD_PLANT_EDGE_ANISO", "3.0000");

        Map<String, String> translucent = new java.util.LinkedHashMap<>(common);
        translucent.put("TRANSLUCENT", "");
        translucent.put("VOXY_WATER_FAR_ALPHA", "");
        translucent.put("VOXY_WATER_DEPTH_BIAS", "0");
        translucent.put("VOXY_LOD_STEP_ALL", "");
        // The near-cull is only compiled under the vx contract (MDICSectionRenderer).
        Map<String, String> translucentContract = new java.util.LinkedHashMap<>(translucent);
        translucentContract.put("VOXY_TRANS_NEAR_CULL", "");
        translucentContract.put("VOXY_TRANS_NEAR_CULL_XZ", "");
        translucentContract.put("VOXY_TRANS_NEAR_CULL_RADIAL", "");
        translucentContract.put("VOXY_TRANS_NEAR_CULL_MASKED", "");
        translucentContract.put("VOXY_TRANS_NEAR_CULL_GHOST", "");
        // H23 staircase cut (default on with the ghost; VOXY_TRANS_STAIR_CUT=0 drops it, compiled below too).
        Map<String, String> translucentContractNoStair = new java.util.LinkedHashMap<>(translucentContract);
        translucentContract.put("VOXY_TRANS_STAIR_CUT", "");

        java.util.List<MdicLayer> out = new java.util.ArrayList<>();
        // No shader pack: env fog on, LOD brightness compensation on leaf models only (H4).
        out.add(new MdicLayer("no pack, opaque", with(opaque, "USE_ENV_FOG", "", "VOXY_LOD_BRIGHTNESS", "0.8700",
                "VOXY_LOD_BRIGHTNESS_LEAVES_ONLY", ""), true, false, false));
        // VOXY_LOD_AO_LEAVES=0 (H4 kill switch): 0.92 on every AO model, as in H19.
        out.add(new MdicLayer("no pack, VOXY_LOD_AO_LEAVES=0, opaque", with(opaque, "USE_ENV_FOG", "", "VOXY_LOD_BRIGHTNESS", "0.9200",
                "VOXY_LOD_BRIGHTNESS_AO_ONLY", ""), true, false, false));
        out.add(new MdicLayer("no pack, translucent", with(translucent, "USE_ENV_FOG", ""), false, false, false));
        // A pack without voxy.json (gbuffer inject): env fog off, brightness kept.
        out.add(new MdicLayer("pack without contract, opaque", with(opaque, "VOXY_LOD_BRIGHTNESS", "0.8700",
                "VOXY_LOD_BRIGHTNESS_LEAVES_ONLY", ""), true, false, false));
        // VOXY_LOD_BRIGHTNESS_AO=0 (H19 kill switch): brightness on every quad.
        out.add(new MdicLayer("no pack, VOXY_LOD_BRIGHTNESS_AO=0, opaque", with(opaque, "USE_ENV_FOG", "", "VOXY_LOD_BRIGHTNESS", "0.9200"), true, false, false));
        out.add(new MdicLayer("pack without contract, translucent", translucent, false, false, false));
        // Contract pack (BSL): both layers go through the material g-buffer emitter.
        out.add(new MdicLayer("contract pack, opaque", with(opaque, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", ""), true, true, true));
        out.add(new MdicLayer("contract pack, translucent", with(translucentContract, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", ""), false, true, true));
        out.add(new MdicLayer("contract pack, VOXY_TRANS_STAIR_CUT=0, translucent",
                with(translucentContractNoStair, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", ""), false, true, true));
        // Contract pack with VOXY_VX_MATERIAL_OPAQUE=0: opaque back on the plain path.
        out.add(new MdicLayer("contract pack, VOXY_VX_MATERIAL_OPAQUE=0, opaque", opaque, true, false, true));
        // Contract pack with VOXY_VX_MATERIAL=0: neither layer patched, near-cull kept.
        out.add(new MdicLayer("contract pack, VOXY_VX_MATERIAL=0, translucent", translucentContract, false, false, true));
        // Debug knob that broke the pack path (VOXY_BAKERY_DEBUG_MISSING=1).
        out.add(new MdicLayer("contract pack + magenta-missing debug, opaque",
                with(opaque, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "VOXY_DEBUG_MAGENTA_MISSING", ""), true, true, true));
        out.add(new MdicLayer("contract pack + magenta-missing debug, translucent",
                with(translucentContract, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "VOXY_DEBUG_MAGENTA_MISSING", ""), false, true, true));
        // The water-only step rule (VOXY_LOD_STEP=water).
        out.add(new MdicLayer("no pack, VOXY_LOD_STEP=water, translucent", with(translucent, "USE_ENV_FOG", "", "VOXY_LOD_WATER_STEP", ""), false, false, false));
        // LOD level tint (VOXY_LOD_LEVEL_TINT=all), no pack.
        out.add(new MdicLayer("no pack + level tint, opaque", with(opaque, "USE_ENV_FOG", "", "VOXY_LOD_LEVEL_TINT", ""), true, false, false));
        out.add(new MdicLayer("no pack + level tint, translucent", with(translucent, "USE_ENV_FOG", "", "VOXY_LOD_LEVEL_TINT", ""), false, false, false));
        // Border-ownership tint (VOXY_LOD_MAGENTA=1) with the red bound debug, on the pack path.
        out.add(new MdicLayer("contract pack + magenta owner tint, opaque",
                with(opaque, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "VOXY_LOD_MAGENTA", "", "VOXY_BOUND_DEBUG", ""), true, true, true));
        out.add(new MdicLayer("contract pack + magenta owner tint, translucent",
                with(translucentContract, "PATCHED_SHADER", "", "VOXY_VX_GBUFFER", "", "VOXY_LOD_MAGENTA", "", "VOXY_BOUND_DEBUG", ""), false, true, true));
        return out;
    }

    private static Map<String, String> with(Map<String, String> base, String... kv) {
        Map<String, String> m = new java.util.LinkedHashMap<>(base);
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static java.util.List<ShaderCase> liveMdicCases() {
        String emitter = me.cortex.voxy.client.core.util.MetalVxGbufferEmitter.SOURCE;
        java.util.List<ShaderCase> out = new java.util.ArrayList<>();
        for (MdicLayer l : liveMdicLayers()) {
            out.add(new ShaderCase("lod/gl46/quads3.vert", RuntimeShaderCompiler.Stage.VERTEX, l.defines(), "MDIC live: " + l.label() + " (vert)"));
            out.add(new ShaderCase("lod/gl46/quads.frag", RuntimeShaderCompiler.Stage.FRAGMENT, l.defines(), "MDIC live: " + l.label() + " (frag)",
                    l.material() ? emitter : null));
        }
        return out;
    }

    /**
     * Builds every live MDIC layer as a real Metal render pipeline, the way MDICSectionRenderer does, so a
     * vertex/fragment interface mismatch (a varying guarded differently in quads3.vert and quads.frag) fails
     * here instead of at world join: per-stage library compiles cannot see it. Returns the failure count.
     */
    private static int linkLiveMdicPipelines(Path root, Path assetsBase, StringBuilder failures) throws Exception {
        me.cortex.voxy.client.core.metal.MetalRenderBackend backend;
        try {
            backend = new me.cortex.voxy.client.core.metal.MetalRenderBackend();
        } catch (Throwable t) {
            System.out.println("SKIP link (no Metal backend: " + t.getMessage() + ")");
            return 0;
        }
        String vert = expandImports(root.resolve("lod/gl46/quads3.vert"), assetsBase);
        String frag = expandImports(root.resolve("lod/gl46/quads.frag"), assetsBase);
        String emitter = me.cortex.voxy.client.core.util.MetalVxGbufferEmitter.SOURCE;
        final int RGBA8 = 0x8058;
        int failed = 0;
        try {
            for (MdicLayer l : liveMdicLayers()) {
                me.cortex.voxy.client.core.gpu.PipelineState state = l.opaque()
                        ? new me.cortex.voxy.client.core.gpu.PipelineState(
                                me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DEFAULT,
                                me.cortex.voxy.client.core.gpu.PipelineState.BlendState.OPAQUE,
                                me.cortex.voxy.client.core.gpu.PipelineState.RasterState.NO_CULL)
                        : new me.cortex.voxy.client.core.gpu.PipelineState(
                                l.contract() ? me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DEFAULT
                                        : me.cortex.voxy.client.core.gpu.PipelineState.DepthState.TEST_NO_WRITE,
                                l.material() ? me.cortex.voxy.client.core.gpu.PipelineState.BlendState.OPAQUE
                                        : me.cortex.voxy.client.core.gpu.PipelineState.BlendState.PREMULTIPLIED_ALPHA,
                                me.cortex.voxy.client.core.gpu.PipelineState.RasterState.NO_CULL);
                int[] formats = l.material() ? new int[]{RGBA8, RGBA8, RGBA8} : new int[]{RGBA8};
                String label = "MDIC live link: " + l.label();
                try {
                    var pso = backend.createGraphicsPipeline(new me.cortex.voxy.client.core.gpu.GraphicsPipelineDesc(
                            vert, l.material() ? frag + emitter : frag, l.defines(),
                            null, null, null, null, formats,
                            me.cortex.voxy.client.core.gpu.VertexLayout.EMPTY, state, label));
                    pso.close();
                    System.out.printf("PASS link          %s%n", label);
                } catch (Throwable t) {
                    System.out.printf("FAIL link          %s%n", label);
                    Throwable root0 = t;
                    while (root0.getCause() != null) root0 = root0.getCause();
                    failures.append("  ").append(label).append(" [LINK]: ").append(root0.getMessage()).append('\n');
                    failed++;
                }
            }
        } finally {
            backend.shutdown();
        }
        return failed;
    }

    /** Resolve Voxy's #import &lt;ns:path&gt; directives recursively against the assets root. */
    private static String expandImports(Path file, Path assetsRoot) throws Exception {
        return expand(file, assetsRoot, new java.util.HashSet<>());
    }

    private static String expand(Path file, Path assetsRoot, java.util.Set<String> seen) throws Exception {
        String key = file.toAbsolutePath().toString();
        if (!seen.add(key)) return ""; // already included; first wins
        StringBuilder out = new StringBuilder();
        for (String line : Files.readString(file, StandardCharsets.UTF_8).split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("#import")) {
                int lt = trimmed.indexOf('<');
                int gt = trimmed.indexOf('>');
                if (lt >= 0 && gt > lt) {
                    String ref = trimmed.substring(lt + 1, gt);
                    int colon = ref.indexOf(':');
                    if (colon < 0) { out.append(line).append('\n'); continue; }
                    String ns = ref.substring(0, colon);
                    String rel = ref.substring(colon + 1);
                    Path target = assetsRoot.resolve("assets/" + ns + "/shaders/" + rel);
                    out.append("// >>> ").append(ref).append('\n');
                    out.append(expand(target, assetsRoot, seen));
                    out.append("// <<< ").append(ref).append('\n');
                    continue;
                }
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }
}
