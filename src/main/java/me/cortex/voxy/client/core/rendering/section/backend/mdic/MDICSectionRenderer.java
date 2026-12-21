package me.cortex.voxy.client.core.rendering.section.backend.mdic;


import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gpu.BackendType;
import me.cortex.voxy.client.core.gpu.ComputeEncoder;
import me.cortex.voxy.client.core.gpu.IGpuBuffer;
import me.cortex.voxy.client.core.gpu.RenderBackendFactory;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.LightMapHelper;
import me.cortex.voxy.client.core.rendering.util.MetalMvpUtil;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.util.JomlCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.world.attribute.EnvironmentAttributes;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import net.minecraft.core.Direction;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.glMultiDrawElementsIndirectCountARB;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL11C.GL_RGBA8;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_2D;
import static org.lwjgl.opengl.GL15C.GL_ELEMENT_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL15C.glGetBufferSubData;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.opengl.GL43.glMultiDrawElementsIndirect;
import static me.cortex.voxy.client.core.gl.GLCompat.bindTextureUnit;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;

//Uses MDIC to render the sections
public class MDICSectionRenderer extends AbstractSectionRenderer<MDICViewport, BasicSectionGeometryData> {
    public static final Factory<MDICViewport, BasicSectionGeometryData> FACTORY = AbstractSectionRenderer.Factory.create(MDICSectionRenderer.class);

    private static final int TRANSLUCENT_OFFSET = 400_000;//in draw calls
    private static final int TEMPORAL_OFFSET = 500_000;//in draw calls
    private static final int STATISTICS_BUFFER_BINDING = 8;
    /**
     * Terrain shaders. Two paths:
     *   - Iris-patched (legacy {@link Shader.Builder}, GL-only by definition since
     *     the Iris pipeline is GL-gated in RenderPipelineFactory).
     *   - Unpatched ({@link me.cortex.voxy.client.core.gpu.IGpuPipeline} via
     *     createGraphicsPipeline). On Metal this is the only path that ever
     *     runs; on GL it's used when no Iris pack is active.
     * Exactly one of each pair is non-null per opaque/translucent slot.
     */
    private final Shader terrainShader;
    private final Shader translucentTerrainShader;
    private final me.cortex.voxy.client.core.gpu.IGpuPipeline terrainPipeline;
    private final me.cortex.voxy.client.core.gpu.IGpuPipeline translucentTerrainPipeline;
    /** H23: the translucent pipeline was built with VOXY_TRANS_STAIR_CUT (binds the staircase map at 10). */
    private boolean stairCutCompiled;
    private final int terrainProgram;
    private final int translucentTerrainProgram;
    /**
     * NEAREST/CLAMP sampler for the chunk-bound depth mask at texture
     * binding 2 (quads.frag's {@code depthTex}; pattern: HiZBuffer's blit
     * sampler). Metal-only — the GL path binds the raw texture unit in
     * {@link #bindRenderingBuffers}; null on OpenGL.
     */
    private final me.cortex.voxy.client.core.gpu.IGpuSampler boundDepthSampler;

    // M9 migration: MDIC's 5 non-Iris-patched shaders (4 compute + 1 graphics)
    // now flow through RenderBackend.create*Pipeline so they compile cleanly on
    // Metal/Vulkan. terrainShader + translucentTerrainShader stay on the legacy
    // Shader.Builder path because they thread Iris's patchOpaqueShader /
    // patchTranslucentShader callbacks; that path is GL-only after the
    // RenderPipelineFactory gate (commit 1e2a1190). Bind/draw stays raw GL —
    // MDIC operates inside AbstractRenderPipeline's FBO context, not a
    // RenderEncoder.

    private final me.cortex.voxy.client.core.gpu.RenderBackend backend = RenderBackendFactory.get();

    private final me.cortex.voxy.client.core.gpu.IGpuPipeline commandGenPipeline = this.backend.createComputePipeline(
            new me.cortex.voxy.client.core.gpu.ComputePipelineDesc(
                    ShaderLoader.parse("voxy:lod/gl46/cmdgen.comp"),
                    cmdgenDefines(),
                    null, null,
                    128, 1, 1, // matches cmdgen.comp's local_size_x=128 (and prep.comp's /128 dispatch math)
                    "MDICSectionRenderer.cmdgen"));
    // M12 chunk 3: commandGen prepass is dispatched via ComputeEncoder; no
    // cached glProgram id needed.

    private final me.cortex.voxy.client.core.gpu.IGpuPipeline prepPipeline = this.backend.createComputePipeline(
            new me.cortex.voxy.client.core.gpu.ComputePipelineDesc(
                    ShaderLoader.parse("voxy:lod/gl46/prep.comp"),
                    java.util.Map.of(),
                    null, null,
                    1, 1, 1,
                    "MDICSectionRenderer.prep"));
    // M12 chunk 2: prep prepass is dispatched via ComputeEncoder; no cached
    // glProgram id needed (encoder pulls it from GlComputePipeline on GL,
    // MTLComputePipelineState on Metal).

    private final me.cortex.voxy.client.core.gpu.IGpuPipeline cullPipeline = this.backend.createGraphicsPipeline(
            new me.cortex.voxy.client.core.gpu.GraphicsPipelineDesc(
                    ShaderLoader.parse("voxy:lod/gl46/cull/raster.vert"),
                    ShaderLoader.parse("voxy:lod/gl46/cull/raster.frag"),
                    java.util.Map.of(),
                    null, null, null, null,
                    GL_RGBA8,
                    me.cortex.voxy.client.core.gpu.VertexLayout.EMPTY,
                    me.cortex.voxy.client.core.gpu.PipelineState.DEFAULT,
                    "MDICSectionRenderer.cull"));
    private final int cullProgram = mdicProgramId(this.cullPipeline);

    /**
     * M12 chunk 5 Metal stub: substitutes for the depth-test-based cull pass
     * on backends that can't currently open a depth-only render pass against
     * MC's depth buffer. Writes `visibilityData[sid] = frameId | (1<<31)` for
     * every section in `indirectLookup`, so cmdgen queues all frustum-visible
     * sections for rendering (slower than real depth occlusion but
     * functionally correct). Allocated unconditionally — only dispatched
     * when the backend isn't OpenGL. Negligible memory cost; the alternative
     * (gating allocation behind a backend check) makes the class harder to
     * read for no real benefit.
     */
    private final me.cortex.voxy.client.core.gpu.IGpuPipeline forceAllVisiblePipeline = this.backend.createComputePipeline(
            new me.cortex.voxy.client.core.gpu.ComputePipelineDesc(
                    ShaderLoader.parse("voxy:lod/gl46/force_all_visible.comp"),
                    java.util.Map.of(),
                    null, null,
                    128, 1, 1,
                    "MDICSectionRenderer.forceAllVisible"));

    private final me.cortex.voxy.client.core.gpu.IGpuPipeline prefixSumPipeline = this.backend.createComputePipeline(
            new me.cortex.voxy.client.core.gpu.ComputePipelineDesc(
                    ShaderLoader.parse(Capabilities.INSTANCE.subgroup ? "voxy:util/prefixsum/inital3.comp" : "voxy:util/prefixsum/simple.comp"),
                    java.util.Map.of("IO_BUFFER", "0"),
                    null, null,
                    256, 1, 1, // matches WORK_SIZE 256 declared in both prefixsum variants
                    "MDICSectionRenderer.prefixSum"));
    // M12 chunk 1: prefixSum prepass is dispatched via ComputeEncoder, so it
    // does not need a cached glProgram id (the encoder pulls it from the
    // GlComputePipeline directly on GL; Metal uses the MTLComputePipelineState).

    private final me.cortex.voxy.client.core.gpu.IGpuPipeline translucentGenPipeline = this.backend.createComputePipeline(
            new me.cortex.voxy.client.core.gpu.ComputePipelineDesc(
                    ShaderLoader.parse("voxy:lod/gl46/buildtranslucents.comp"),
                    java.util.Map.of(
                            "TRANSLUCENT_WRITE_BASE", "1024",
                            "TRANSLUCENT_DISTANCE_BUFFER_BINDING", "5",
                            "TRANSLUCENT_OFFSET", Integer.toString(TRANSLUCENT_OFFSET),
                            // Exclusive upper bound of the translucent region
                            // [TRANSLUCENT_OFFSET, TEMPORAL_OFFSET): buildtranslucents.comp
                            // drops any command whose prefix-sum cursor would land in the
                            // temporal slice or off the buffer end. INT_MAX under the
                            // VOXY_CMDGEN_NOCLAMP A/B switch.
                            "MAX_TRANSLUCENT_DRAW_END",
                            Integer.toString(cmdgenNoClamp() ? Integer.MAX_VALUE : TEMPORAL_OFFSET)),
                    null, null,
                    128, 1, 1, // matches buildtranslucents.comp's local_size_x=128
                    "MDICSectionRenderer.translucentGen"));
    // M12 chunk 4: translucentGen prepass is dispatched via ComputeEncoder;
    // no cached glProgram id needed.

    /** {@code VOXY_CMDGEN_NOCLAMP=1} removes the cmdgen draw-command bound checks
     *  (caps injected as INT_MAX) so the pre-fix overflow can be A/B-reproduced
     *  on-device. Default: clamps ON. */
    private static boolean cmdgenNoClamp() {
        return "1".equals(System.getenv("VOXY_CMDGEN_NOCLAMP"));
    }

    /** {@code VOXY_CMDGEN_MERGE=0} (Metal) stops cmdgen from merging a section's contiguous visible face
     *  groups into one draw: one draw per face group again, as before PR #66 and as on GL. */
    private static final boolean CMDGEN_MERGE = !"0".equals(System.getenv("VOXY_CMDGEN_MERGE"));

    private java.util.Map<String, String> cmdgenDefines() {
        var m = new java.util.LinkedHashMap<String, String>();
        if (this.backend.getType() == BackendType.METAL) {
            if (CMDGEN_MERGE) {
                m.put("VOXY_MERGE_LIMIT", Integer.toString(SharedIndexBuffer.QUAD_CAPACITY));
            }
            Logger.info("[Metal-LODTEST] cmdgen draw merging " + (CMDGEN_MERGE
                    ? "ON (up to " + SharedIndexBuffer.QUAD_CAPACITY + " quads per draw); VOXY_CMDGEN_MERGE=0 reverts to one draw per face group"
                    : "OFF (VOXY_CMDGEN_MERGE=0): one draw per face group"));
        }
        m.put("TRANSLUCENT_WRITE_BASE", "1024");
        m.put("TEMPORAL_OFFSET", Integer.toString(TEMPORAL_OFFSET));
        m.put("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "7");
        // Capacities of the opaque and temporal draw-command regions, mirroring
        // MDICViewport.drawCallBuffer = 5*4*(400_000 + 100_000 + 100_000):
        //   opaque    [0, TRANSLUCENT_OFFSET)               -> 400_000 cmds
        //   temporal  [TEMPORAL_OFFSET, TEMPORAL_OFFSET+100k) -> 100_000 cmds (the tail)
        // cmdgen.comp clamps its unbounded atomic write cursors to these so a
        // large visible-section render list can never scatter draw commands past
        // a region into the next slice or off the end of the buffer. Past-the-end
        // SSBO writes are undefined on Metal (device fault / cmd-buffer abort) and
        // corrupt the adjacent slices on GL; the CPU read side already saturates
        // its draw counts at the same caps (maxDrawCount / metalDrawCount).
        boolean noClamp = cmdgenNoClamp();
        m.put("MAX_OPAQUE_DRAWS",   Integer.toString(noClamp ? Integer.MAX_VALUE : TRANSLUCENT_OFFSET));
        m.put("MAX_TEMPORAL_DRAWS", Integer.toString(noClamp ? Integer.MAX_VALUE : (TEMPORAL_OFFSET - TRANSLUCENT_OFFSET)));
        if (RenderStatistics.enabled) {
            m.put("HAS_STATISTICS", "");
            m.put("STATISTICS_BUFFER_BINDING", Integer.toString(STATISTICS_BUFFER_BINDING));
        }
        return m;
    }

    private static int mdicProgramId(me.cortex.voxy.client.core.gpu.IGpuPipeline p) {
        if (p instanceof me.cortex.voxy.client.core.gl.GlGraphicsPipeline gg) return gg.program();
        if (p instanceof me.cortex.voxy.client.core.gl.GlComputePipeline gc) return gc.program();
        return 0;
    }

    private final IGpuBuffer uniform = RenderBackendFactory.get().createBuffer(1024).zero();//TODO move to viewport?

    // Far-water alpha ramp (2026-07-03, Metal translucent shader only —
    // see the VOXY_WATER_FAR_ALPHA injection + quads.frag). Target alpha at
    // the far end of the ramp; 0 disables. Ramp distances default to a
    // render-distance-relative window (uploadUniformBuffer) unless the
    // START/END envs pin them in blocks.
    private static final float WATER_FAR_ALPHA = parseEnvFloat("VOXY_WATER_FAR_ALPHA", 0.95f);
    private static final float WATER_FAR_ALPHA_START = parseEnvFloat("VOXY_WATER_FAR_ALPHA_START", 0.0f);
    private static final float WATER_FAR_ALPHA_END = parseEnvFloat("VOXY_WATER_FAR_ALPHA_END", 0.0f);

    // Near-cull metric (2026-07-03 round 3). XZ mode compares the horizontal
    // Chebyshev distance max(|dx|,|dz|) against the threshold — the metric MC
    // renders chunks in — instead of the 3D slant distance, which from a high
    // camera / toward the square's diagonals let LOD water survive INSIDE the
    // MC ring and double-composite with BSL/Sodium water (the flickering pale
    // squares). VOXY_TRANS_NEAR_CULL_XZ=0 restores the slant metric. The
    // margin shrinks from 48 to 16 in XZ mode because Chebyshev matches the
    // loaded-chunk square exactly (48 only papered over the slant mismatch);
    // VOXY_TRANS_NEAR_CULL_MARGIN overrides in blocks.
    private static final boolean TRANS_NEAR_CULL_XZ =
            !"0".equals(System.getenv("VOXY_TRANS_NEAR_CULL_XZ"));
    // 2026-07-03 round 5: Sodium renders sections in a Euclidean XZ CYLINDER
    // (OcclusionCuller fx*fx+fz*fz <= r*r), so the Chebyshev SQUARE cull left
    // a ring toward the render square's diagonals (Euclid RD..RD*sqrt(2))
    // with NEITHER MC water NOR LOD water — the naked kelp/seafloor band the
    // colortex16 clear fix exposed. Radial matches Sodium's real coverage and
    // turns the diagonal gap into the same ~margin-wide overlap ring the axes
    // already have (handled by the chunk-bound mask).
    // VOXY_TRANS_NEAR_CULL_RADIAL=0 falls back to the Chebyshev square.
    private static final boolean TRANS_NEAR_CULL_RADIAL =
            TRANS_NEAR_CULL_XZ && !"0".equals(System.getenv("VOXY_TRANS_NEAR_CULL_RADIAL"));
    private static final float TRANS_NEAR_CULL_MARGIN =
            parseEnvFloat("VOXY_TRANS_NEAR_CULL_MARGIN", TRANS_NEAR_CULL_XZ ? 16f : 48f);
    // 2026-07-15 border-band panes: the masked cull's radius gate stopped at
    // rdBlocks - margin while Sodium renders real water out to ~rdBlocks, so
    // in the margin-wide overlap ring at the vanilla border the mask test was
    // structurally UNREACHABLE (nested inside the radius test) — LOD water
    // there double-composited over real mid-distance water as undimmed pale
    // panes, entering the frame only at near-horizon pitches. Round 5's
    // comment assumed "handled by the chunk-bound mask"; in MASKED mode
    // extend the radius to the full border so it actually can be — coverage
    // still decides per pixel (built -> ghost-cull, unbuilt -> kept fallback).
    // The unmasked legacy cull keeps the margin (no per-pixel safety net).
    // 2026-07-16 round-14 FALSIFIED as the pane fix (panes persisted with the
    // full ring live; the probe run showed they never enter the resolve water
    // branch at all) — now opt-in via VOXY_TRANS_NEAR_CULL_FULLRING=1, default
    // back to the -margin radius.
    // 2026-11-28 H23: default ON again, for a different defect it does fix. With
    // the -margin radius the LOD water from 240 to 256 blocks (RD 16) is drawn
    // UNDER Sodium's water, which is there out to 256 in every direction: a
    // bright ring at the border (+2.4 L*, CIEDE2000 2.0 against Sodium's own
    // water at RD 32, noon, 99 blocks over the sea). FULLRING: -0.3 L* (0.5).
    // Not further than rdBlocks: coverage is per pixel with no depth test, and
    // past rdBlocks a ray can cross a Sodium box and still hit LOD water
    // beyond Sodium's last water (a gap, tens of blocks wide at low cameras).
    // VOXY_TRANS_NEAR_CULL_FULLRING=0 reverts to the -margin radius.
    private static final boolean TRANS_NEAR_CULL_MASKED_ON =
            !"0".equals(System.getenv("VOXY_TRANS_NEAR_CULL_MASKED"));
    private static final boolean TRANS_NEAR_CULL_FULLRING = TRANS_NEAR_CULL_MASKED_ON
            && !"0".equals(System.getenv("VOXY_TRANS_NEAR_CULL_FULLRING"));
    private static boolean loggedNearCullRuntime;

    private static float parseEnvFloat(String name, float def) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) return def;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    //TODO: needs to be in the viewport, since it contains the compute indirect call/values
    private final IGpuBuffer distanceCountBuffer = RenderBackendFactory.get().createBuffer(1024*4+100_000*4).zero();//TODO move to viewport?

    //Statistics
    private final IGpuBuffer statisticsBuffer = RenderBackendFactory.get().createBuffer(1024).zero();

    private final AbstractRenderPipeline pipeline;
    public MDICSectionRenderer(AbstractRenderPipeline pipeline, ModelStore modelStore, BasicSectionGeometryData geometryData) {
        super(modelStore, geometryData);
        this.pipeline = pipeline;
        //The pipeline can be used to transform the renderer in abstract ways

        // M13 chunk 3: sampler for the bound-depth texture at binding 2 —
        // quads.frag only texelFetches it, but the MSL signature still wants
        // a sampler bound alongside the texture.
        this.boundDepthSampler = this.backend.getType() != BackendType.OPENGL
                ? this.backend.createSampler(me.cortex.voxy.client.core.gpu.SamplerDesc.builder()
                        .filter(me.cortex.voxy.client.core.gpu.SamplerDesc.Filter.NEAREST,
                                me.cortex.voxy.client.core.gpu.SamplerDesc.Filter.NEAREST)
                        .mipFilter(me.cortex.voxy.client.core.gpu.SamplerDesc.MipFilter.NEAREST)
                        .wrap(me.cortex.voxy.client.core.gpu.SamplerDesc.Wrap.CLAMP_TO_EDGE,
                                me.cortex.voxy.client.core.gpu.SamplerDesc.Wrap.CLAMP_TO_EDGE)
                        .label("MDIC.boundDepthSampler")
                        .build())
                : null;

        String vertex = ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
        String taa = pipeline.taaFunction("taaShift");
        if (taa != null) {
            vertex += "\n"+taa;//inject it at the end
        }
        var builder = Shader.make()
                .defineIf("TAA_PATCH", taa != null)
                .defineIf("DEBUG_RENDER", false)

                //.defineIf("USE_NV_BARRY", Capabilities.INSTANCE.nvBarryCoords)

                .addSource(ShaderType.VERTEX, vertex);

        //Apply per face tinting
        addDirectionalFaceTint(builder, Minecraft.getInstance().level);

        String frag = ShaderLoader.parse("voxy:lod/gl46/quads.frag");

        String opaqueFrag = pipeline.patchOpaqueShader(this, frag);
        boolean opaquePatched = opaqueFrag != null;
        if (!opaquePatched) opaqueFrag = frag;

        String translucentFrag = pipeline.patchTranslucentShader(this, frag);
        boolean translucentPatched = translucentFrag != null;
        if (!translucentPatched) translucentFrag = frag;

        if (opaquePatched || translucentPatched) {
            // Iris-patched path stays on the legacy Shader.Builder. It's GL-only
            // because the Iris pipeline itself is now gated to OpenGL in
            // RenderPipelineFactory (commit 1e2a1190).
            this.terrainShader = tryCompilePatchedOrNormal(builder, opaqueFrag, frag);
            this.translucentTerrainShader = tryCompilePatchedOrNormal(
                    builder.define("TRANSLUCENT"), translucentFrag, frag);
            this.terrainPipeline = null;
            this.translucentTerrainPipeline = null;
            this.terrainProgram = 0;
            this.translucentTerrainProgram = 0;
        } else {
            // Unpatched path — runs on every backend including Metal. Build the
            // two pipelines via the cross-backend abstraction. Defines mirror
            // what Shader.Builder collected above (face-tint floats from
            // addDirectionalFaceTint + TAA_PATCH if a TAA function exists).
            this.terrainShader = null;
            this.translucentTerrainShader = null;
            java.util.Map<String, String> commonDefines = buildTerrainDefines(taa);
            java.util.Map<String, String> opaqueDefines = new java.util.LinkedHashMap<>(commonDefines);
            java.util.Map<String, String> translucentDefines = new java.util.LinkedHashMap<>(commonDefines);
            translucentDefines.put("TRANSLUCENT", "");

            // Phase C material g-buffer mode (Metal + Iris vx-contract). Compile
            // quads.frag's PATCHED_SHADER path with the MRT emitter appended so it
            // writes the 3 material planes (albedo/tint/misc) instead of a final
            // colour; the pack's real voxy_opaque/voxy_translucent runs later GL-side
            // in MetalVxResolvePass. quads.frag's water/flat early-outs are guarded by
            // !defined(PATCHED_SHADER), so they are bypassed automatically here.
            boolean vxMaterial = pipeline.vxMaterialMode();
            // Opaque uses the material emitter (3 planes for the GL resolve) ONLY when
            // opaque-material is explicitly opted in. Default trans-only: opaque keeps the
            // proven base shader (single lit colour → bridge → normal composite, untouched
            // on dev); only the TRANSLUCENT (water) layer goes through the material g-buffer
            // + voxy_translucent resolve (issue #11). This is the mergeable shape.
            boolean vxOpaqueMat = pipeline.vxOpaqueMaterialMode();
            String emitter = me.cortex.voxy.client.core.util.MetalVxGbufferEmitter.SOURCE;
            String vxOpaqueFrag = vxOpaqueMat ? frag + emitter : frag;
            String vxTransFrag = vxMaterial ? frag + emitter : frag;
            boolean gbufferDebug = "1".equals(System.getenv("VOXY_VX_GBUFFER_DEBUG"));
            if (vxOpaqueMat) {
                opaqueDefines.put("PATCHED_SHADER", "");
                opaqueDefines.put("VOXY_VX_GBUFFER", "");
                if (gbufferDebug) opaqueDefines.put("VOXY_VX_GBUFFER_DEBUG", "");
            }
            if (vxMaterial) {
                translucentDefines.put("PATCHED_SHADER", "");
                translucentDefines.put("VOXY_VX_GBUFFER", "");
                if (gbufferDebug) translucentDefines.put("VOXY_VX_GBUFFER_DEBUG", "");
            }
            if (this.backend.getType() != BackendType.OPENGL) {
                // M13 chunk 3: the chunk-bound depth mask now renders on Metal
                // (ChunkBoundRenderer.renderMetal → viewport.depthBoundingBuffer,
                // bound at texture slot 2 in renderTerrainMetal), so the
                // per-fragment depth-bound test is ON by default.
                // VOXY_NO_DEPTH_BOUND=1 is the kill switch restoring the old
                // skip-the-sample behaviour; VOXY_BOUND_DEBUG=1 tints
                // bound-discarded fragments red instead of discarding
                // (mask-verification aid, opaque + translucent).
                boolean noDepthBound = "1".equals(System.getenv("VOXY_NO_DEPTH_BOUND"));
                boolean boundDebug = !noDepthBound && "1".equals(System.getenv("VOXY_BOUND_DEBUG"));
                if (noDepthBound) {
                    opaqueDefines.put("VOXY_NO_DEPTH_BOUND", "");
                    translucentDefines.put("VOXY_NO_DEPTH_BOUND", "");
                } else {
                    // Round 20: the bound test reads the mask from a plain
                    // buffer (binding 6), not from the depthTex sampler —
                    // depth-format textures sampled via texture2d<float>
                    // silently read zeros on Metal, which left the mask
                    // INERT since M13 chunk 3 (exposed by the Iris gbuffer
                    // inject writing real depth: LODs stomped pack terrain).
                    // ChunkBoundRenderer.exportBoundMaskMetal feeds it.
                    opaqueDefines.put("VOXY_METAL_BOUND_SSBO", "");
                    translucentDefines.put("VOXY_METAL_BOUND_SSBO", "");
                }
                if (boundDebug) {
                    opaqueDefines.put("VOXY_BOUND_DEBUG", "");
                    translucentDefines.put("VOXY_BOUND_DEBUG", "");
                }
                // VOXY_LOD_MAGENTA=1 (diagnostic, inert otherwise): every LOD
                // fragment that draws is solid magenta, so the vanilla/LOD
                // border shows who owns each pixel — texture = Sodium,
                // magenta = LOD, anything else = nobody draws there.
                String levelTint = System.getenv("VOXY_LOD_LEVEL_TINT");
                if ("1".equals(levelTint) || "all".equalsIgnoreCase(levelTint)) {
                    translucentDefines.put("VOXY_LOD_LEVEL_TINT", "");
                    if ("all".equalsIgnoreCase(levelTint)) opaqueDefines.put("VOXY_LOD_LEVEL_TINT", "");
                    Logger.info("[Metal-LODTEST] VOXY_LOD_LEVEL_TINT=" + levelTint + ": LOD "
                            + ("all".equalsIgnoreCase(levelTint) ? "fragments" : "water")
                            + " coloured by level (0 cyan, 1 yellow, 2 green, 3 orange, 4 blue, 5+ white)");
                }
                if ("1".equals(System.getenv("VOXY_LOD_MAGENTA"))) {
                    opaqueDefines.put("VOXY_LOD_MAGENTA", "");
                    translucentDefines.put("VOXY_LOD_MAGENTA", "");
                    Logger.info("[Metal-LODTEST] VOXY_LOD_MAGENTA: every LOD fragment that draws is solid magenta"
                            + (boundDebug ? "; mask-removed LOD fragments are red (VOXY_BOUND_DEBUG)" : ""));
                }
                opaqueDefines.put("VOXY_FORCE_OPAQUE_ALPHA", "");
                // H20 grid: under the H17 MSAA a quad-edge pixel is shaded at its centre even when only some of
                // its samples are covered, so the uv is extrapolated past the quad and modf() reads the
                // neighbouring atlas tile (1 px lines along quad edges, a grid over ice and water). Centroid
                // interpolation keeps uv inside the quad. Only with MSAA; VOXY_LOD_UV_CENTROID=0 is the kill switch.
                if (me.cortex.voxy.client.core.metal.MetalLodMsaa.SAMPLES > 1
                        && !"0".equals(System.getenv("VOXY_LOD_UV_CENTROID"))) {
                    opaqueDefines.put("VOXY_LOD_UV_CENTROID", "");
                    translucentDefines.put("VOXY_LOD_UV_CENTROID", "");
                    Logger.info("[Metal-LODTEST] uv centroid ON (H20 grid under MSAA; VOXY_LOD_UV_CENTROID=0 reverts)");
                }

                // 2026-07-16 round-15 pane probe: orange-tint in-ring OPAQUE-layer
                // LOD fragments (see quads.frag). The pale border panes evaded every
                // translucent-resolve/abyss tint; this classifies whether they are
                // opaque-layer LOD content in one run. Probe only — no behavior
                // without the env.
                if ("1".equals(System.getenv("VOXY_OPAQUE_RING_DEBUG"))) {
                    opaqueDefines.put("VOXY_OPAQUE_RING_DEBUG", "");
                    Logger.info("[Metal-LODTEST] opaque ring debug ARMED (in-ring opaque-layer"
                            + " LOD fragments tint ORANGE; panes orange = they are opaque-layer"
                            + " LOD content, outside every water/abyss path probed so far)");
                }

                // VOXY_LOD_FIXED_MIP — sample atlas at LOD 0 instead of the
                //   derivative-based mip. DEFAULT ON for Metal (2026-06-09): the
                //   dFdx/dFdy-based mip collapses to the smallest mip on Metal,
                //   flattening every face to its texture's average colour (the
                //   "paper" look). Forcing mip 0 restored full texture detail at
                //   no measured FPS cost (user-verified ~111 fps).
                //   VOXY_LOD_FIXED_MIP=0 opts back into derivative mips.
                // VOXY_LOD_NO_DISCARD — skip the alpha discard (tests whether the
                //   discard is punching the flickering transparent holes).
                String fixedMipEnv = System.getenv("VOXY_LOD_FIXED_MIP");
                boolean lodFixedMip = fixedMipEnv == null || !"0".equals(fixedMipEnv.trim());
                boolean lodNoDiscard = "1".equals(System.getenv("VOXY_LOD_NO_DISCARD"));
                if (lodFixedMip) {
                    opaqueDefines.put("VOXY_LOD_FIXED_MIP", "");
                    translucentDefines.put("VOXY_LOD_FIXED_MIP", "");
                }
                if (lodNoDiscard) {
                    opaqueDefines.put("VOXY_LOD_NO_DISCARD", "");
                    translucentDefines.put("VOXY_LOD_NO_DISCARD", "");
                }
                if (lodFixedMip || lodNoDiscard) {
                    Logger.info("[Metal-LODTEST] fixedMip=" + lodFixedMip + " noDiscard=" + lodNoDiscard);
                }
                // VOXY_LOD_DIST_MIP — analytic distance-based atlas mip
                //   (2026-07-03), DEFAULT ON, takes precedence over the
                //   fixed-mip-0 diagnostic above (#ifdef order in quads.frag).
                //   Fixed mip 0 means NO minification: every distant pixel
                //   picks one arbitrary texel of its 16x16 face cell — the
                //   spyglass moire on LOD water and the pixel shimmer on
                //   distant terrain. Screen-space derivatives stay unusable
                //   (1-2 px quads -> noisy dFdx, the original "paper" collapse),
                //   so quads.frag computes the mip analytically from view
                //   distance, quad lodScale and the per-frame projection scale
                //   (voxyLodParams.x — tracks spyglass FOV). The mip chain has
                //   been in the atlas all along (MipGen bakes + uploads levels
                //   0..LAYERS-1 per cell; cell origins stay 2^lvl-aligned so
                //   NEAREST never crosses cells).
                //   VOXY_LOD_DIST_MIP=0 reverts to fixed mip 0.
                //   VOXY_LOD_MIP_BIAS=<f> biases the level (+0.5 = blurrier).
                String distMipEnv = System.getenv("VOXY_LOD_DIST_MIP");
                boolean lodDistMip = distMipEnv == null || !"0".equals(distMipEnv.trim());
                if (lodDistMip) {
                    float mipBias = 0.0f;
                    String mb = System.getenv("VOXY_LOD_MIP_BIAS");
                    if (mb != null && !mb.isBlank()) {
                        try {
                            mipBias = Float.parseFloat(mb.trim());
                        } catch (NumberFormatException e) {
                            mipBias = 0.0f;
                        }
                    }
                    String maxLod = String.format(java.util.Locale.ROOT, "%.1f",
                            (float) (me.cortex.voxy.client.core.model.ModelFactory.LAYERS - 1));
                    String biasStr = String.format(java.util.Locale.ROOT, "%.4f", mipBias);
                    opaqueDefines.put("VOXY_LOD_DIST_MIP", "");
                    opaqueDefines.put("VOXY_ATLAS_MAX_LOD", maxLod);
                    opaqueDefines.put("VOXY_LOD_DIST_MIP_BIAS", biasStr);
                    translucentDefines.put("VOXY_LOD_DIST_MIP", "");
                    translucentDefines.put("VOXY_ATLAS_MAX_LOD", maxLod);
                    translucentDefines.put("VOXY_LOD_DIST_MIP_BIAS", biasStr);
                    Logger.info("[Metal-LODTEST] distance-based atlas mip ON (maxLod=" + maxLod
                            + ", bias=" + biasStr + "); VOXY_LOD_DIST_MIP=0 reverts to fixed mip 0");
                    // VOXY_LOD_MIP_DISCARD (2026-09-25, opaque cutout only): the
                    //   alpha test also samples the distance mip, so undilated
                    //   plant sprites thin out with distance like vanilla's
                    //   mipmapped cutout instead of staying bold specks.
                    //   =0 reverts; VOXY_LOD_MIP_DISCARD_ALPHA=<f> tunes (0.5).
                    if (!"0".equals(System.getenv("VOXY_LOD_MIP_DISCARD"))) {
                        float cutA = 0.5f;
                        String ca = System.getenv("VOXY_LOD_MIP_DISCARD_ALPHA");
                        if (ca != null && !ca.isBlank()) {
                            try { cutA = Math.max(0.0f, Math.min(1.0f, Float.parseFloat(ca.trim()))); }
                            catch (NumberFormatException e) { cutA = 0.5f; }
                        }
                        String cutStr = String.format(java.util.Locale.ROOT, "%.4f", cutA);
                        opaqueDefines.put("VOXY_LOD_MIP_DISCARD", "");
                        opaqueDefines.put("VOXY_LOD_MIP_DISCARD_ALPHA", cutStr);
                        Logger.info("[Metal-LODTEST] mip-aware cutout discard ON (alpha <= " + cutStr
                                + " at the distance mip; plant tufts thin with distance); VOXY_LOD_MIP_DISCARD=0 reverts");
                    }
                    // VOXY_LOD_PLANT_EDGEFADE (2026-09-25, opaque only): drop the
                    //   near-edge-on plane of a plant '+' cross (UV footprint
                    //   anisotropy > VOXY_LOD_PLANT_EDGE_ANISO, default 3.0) —
                    //   the tall solid centre column next to vanilla's X.
                    //   =0 reverts; _ANISO=<f> tunes (lower = more aggressive).
                    if (!"0".equals(System.getenv("VOXY_LOD_PLANT_EDGEFADE"))) {
                        float an = 3.0f;
                        String av = System.getenv("VOXY_LOD_PLANT_EDGE_ANISO");
                        if (av != null && !av.isBlank()) {
                            try { an = Math.max(1.0f, Math.min(64.0f, Float.parseFloat(av.trim()))); }
                            catch (NumberFormatException e) { an = 3.0f; }
                        }
                        String anStr = String.format(java.util.Locale.ROOT, "%.4f", an);
                        opaqueDefines.put("VOXY_LOD_PLANT_EDGEFADE", "");
                        opaqueDefines.put("VOXY_LOD_PLANT_EDGE_ANISO", anStr);
                        Logger.info("[Metal-LODTEST] plant edge-on plane fade ON (UV anisotropy > " + anStr
                                + " discards); VOXY_LOD_PLANT_EDGEFADE=0 reverts");
                    }
                }
                // VOXY_WATER_FAR_ALPHA — far-water opacity ramp (2026-07-03),
                //   DEFAULT ON, translucent only. Constant vanilla alpha 0.706
                //   out to the horizon lets seafloor/kelp ghost through LOD
                //   water and the fog-coloured bridge clear bleed up through
                //   it (the washed-out flat-blue sheet). Ramp start sits past
                //   the LOD<->MC seam so ring parity (alpha 0.706 exactly at
                //   neutral knobs) is untouched; params ride per frame in
                //   voxyLodParams.yzw (see uploadUniformBuffer).
                //   VOXY_WATER_FAR_ALPHA=0 kills it; =<f> sets the far target
                //   (default 0.95). VOXY_WATER_FAR_ALPHA_START/_END override
                //   the ramp distances in blocks.
                if (WATER_FAR_ALPHA > 0.0f) {
                    translucentDefines.put("VOXY_WATER_FAR_ALPHA", "");
                    Logger.info("[Metal-LODTEST] far-water alpha ramp ON (target=" + WATER_FAR_ALPHA
                            + "); VOXY_WATER_FAR_ALPHA=0 disables");
                }
                // VOXY_LOD_ABS_INDENT — lodScale-invariant face indentation
                //   (2026-07-03), DEFAULT ON. quad_util scales the model-space
                //   indent by lodScale, so a level-L water plane sat
                //   0.109*2^L blocks below its cell top: parent planes floated
                //   ~0.9 blocks above child planes → stacked translucent
                //   blending (pale section-aligned veil squares), an exposed
                //   gap band at LOD ring transitions, and wrong mid/far water
                //   heights. VOXY_LOD_ABS_INDENT=0 restores upstream scaling.
                String absIndentEnv = System.getenv("VOXY_LOD_ABS_INDENT");
                boolean absIndent = absIndentEnv == null || !"0".equals(absIndentEnv.trim());
                if (absIndent) {
                    opaqueDefines.put("VOXY_LOD_ABS_INDENT", "");
                    translucentDefines.put("VOXY_LOD_ABS_INDENT", "");
                    Logger.info("[Metal-LODTEST] absolute face indent ON (water plane height "
                            + "lodScale-invariant); VOXY_LOD_ABS_INDENT=0 reverts");
                    // VOXY_LOD_WATER_STEP (H10, 2026-11-24), DEFAULT ON, needs
                    //   the absolute indent: water top faces of LOD levels >= 1
                    //   drop one block, so the sea sits at 62.89 at every level
                    //   like level 0 and vanilla. Without it, the 1-block step up
                    //   at the level-0/level-1 ring showed the dark seafloor as a
                    //   thin zigzag line on far water (quad_util.glsl).
                    // VOXY_LOD_STEP (2026-11-24), DEFAULT "all": the same step
                    //   exists on land (the owner saw it on snow), so every face
                    //   of levels >= 1, opaque and translucent, drops one block
                    //   (VOXY_LOD_STEP_ALL; the water rule is then implied).
                    //   =water keeps only the water rule, =0 or
                    //   VOXY_LOD_WATER_STEP=0 disables both.
                    String waterStepEnv = System.getenv("VOXY_LOD_WATER_STEP");
                    String stepEnv = System.getenv("VOXY_LOD_STEP");
                    String stepMode = stepEnv == null || stepEnv.isBlank() ? "all" : stepEnv.trim().toLowerCase(java.util.Locale.ROOT);
                    if (waterStepEnv != null && "0".equals(waterStepEnv.trim())) stepMode = "0";
                    if ("all".equals(stepMode)) {
                        opaqueDefines.put("VOXY_LOD_STEP_ALL", "");
                        translucentDefines.put("VOXY_LOD_STEP_ALL", "");
                        Logger.info("[Metal-LODTEST] LOD step fix ON: all geometry of levels >= 1 one block lower"
                                + " (no step up at the level-0/level-1 and vanilla edges); VOXY_LOD_STEP=water"
                                + " keeps only the water rule, =0 disables");
                    } else if ("water".equals(stepMode)) {
                        translucentDefines.put("VOXY_LOD_WATER_STEP", "");
                        Logger.info("[Metal-LODTEST] LOD water step fix ON (level >= 1 water surface"
                                + " one block lower, level-0 height); VOXY_LOD_STEP=water");
                    } else {
                        Logger.info("[Metal-LODTEST] LOD step fix OFF (VOXY_LOD_STEP=0 / VOXY_LOD_WATER_STEP=0)");
                    }
                }
                // VOXY_TRANS_NEAR_CULL — vx contract only (2026-07-03),
                //   DEFAULT ON. BSL composites the injected LOD water AND
                //   draws MC's own water inside render distance; LOD water
                //   that survives the chunk-bound mask there (the depth
                //   compare flips with camera pitch at grazing angles)
                //   double-blends into pale veil squares on near/mid water.
                //   Hard-cull translucent LOD fragments inside the MC ring;
                //   the cull distance rides in voxyLodParams2.x per frame.
                //   VOXY_TRANS_NEAR_CULL=0 disables.
                String nearCullEnv = System.getenv("VOXY_TRANS_NEAR_CULL");
                boolean transNearCull = (nearCullEnv == null || !"0".equals(nearCullEnv.trim()))
                        && me.cortex.voxy.client.core.util.IrisUtil.vxContractActive();
                if (transNearCull) {
                    translucentDefines.put("VOXY_TRANS_NEAR_CULL", "");
                    if (TRANS_NEAR_CULL_XZ) {
                        translucentDefines.put("VOXY_TRANS_NEAR_CULL_XZ", "");
                        if (TRANS_NEAR_CULL_RADIAL) {
                            translucentDefines.put("VOXY_TRANS_NEAR_CULL_RADIAL", "");
                        }
                    }
                    // 2026-07-04: gate the cull on chunk-bound mask coverage so
                    // LOD water survives over UNBUILT sections inside the ring
                    // (naked-seafloor "gray squares" fix — see quads.frag).
                    // VOXY_TRANS_NEAR_CULL_MASKED=0 restores the unconditional cull.
                    if (TRANS_NEAR_CULL_MASKED_ON) {
                        translucentDefines.put("VOXY_TRANS_NEAR_CULL_MASKED", "");
                        Logger.info("[Metal-LODTEST] trans near-cull MASKED (cull only under built-"
                                + "section coverage; LOD water kept over unbuilt sections); "
                                + "VOXY_TRANS_NEAR_CULL_MASKED=0 reverts");
                        // 2026-07-14: masked-culled LOD water keeps a depth-only
                        // "ghost" write so the trans depth bridge carries the water
                        // surface (dT < d) and the seafloor water-column dim reaches
                        // LOD floors under REAL MC water (the near pale patches —
                        // the plain discard erased the depth too, so dT==d made the
                        // dim structurally unreachable at exactly those pixels).
                        // VOXY_TRANS_NEAR_CULL_GHOST=0 reverts to the plain discard.
                        if (!"0".equals(System.getenv("VOXY_TRANS_NEAR_CULL_GHOST"))) {
                            translucentDefines.put("VOXY_TRANS_NEAR_CULL_GHOST", "");
                            Logger.info("[Metal-LODTEST] trans near-cull GHOST depth ON "
                                    + "(culled LOD water keeps its depth write; floors under "
                                    + "real MC water get the seafloor dim); "
                                    + "VOXY_TRANS_NEAR_CULL_GHOST=0 reverts");
                            // H23 staircase cut: past the near-cull radius, LOD water inside a
                            // section Sodium drew (ChunkBoundRenderer's staircase map) leaves the
                            // same ghost — Sodium's water is there. See
                            // ChunkBoundRenderer.stairCutActive and quads.frag.
                            if (me.cortex.voxy.client.core.rendering.ChunkBoundRenderer.stairCutActive()) {
                                translucentDefines.put("VOXY_TRANS_STAIR_CUT", "");
                                this.stairCutCompiled = true;
                                Logger.info("[Metal-LODTEST] trans stair cut ON (past the near-cull radius,"
                                        + " LOD water inside a section Sodium drew leaves the ghost:"
                                        + " no double water or pale seafloor in its section staircase,"
                                        + " H23); VOXY_TRANS_STAIR_CUT=0 reverts");
                            } else {
                                Logger.info("[Metal-LODTEST] trans stair cut OFF (VOXY_TRANS_STAIR_CUT=0 or VOXY_NO_DEPTH_BOUND=1)");
                            }
                        }
                    }
                    Logger.info("[Metal-LODTEST] translucent near-cull ON (vx contract: no LOD water "
                            + "inside MC render distance; metric="
                            + (TRANS_NEAR_CULL_RADIAL ? "xz-radial" : TRANS_NEAR_CULL_XZ ? "xz-chebyshev" : "3d-slant")
                            + ", margin=" + TRANS_NEAR_CULL_MARGIN + "); VOXY_TRANS_NEAR_CULL=0 disables, "
                            + "VOXY_TRANS_NEAR_CULL_RADIAL=0 restores the Chebyshev square, "
                            + "VOXY_TRANS_NEAR_CULL_XZ=0 restores the slant metric");
                }
                // VOXY_WLOG_TINT_FIX — the pale plant-field squares (2026-07-04,
                //   issue 2). Waterlogged plant models (seagrass/kelp) inherit
                //   the water model's biome-LUT flag (ModelFactory keeps it so
                //   the mesher preserves per-voxel biome bits) but bake no
                //   colour provider, leaving the uint(-1) sentinel in the
                //   colour slot; the vertex-side LUT fetch colourData[-1+biome]
                //   wraps unsigned into another model's entry (pale water blue)
                //   and tints every plant-field quad of the DOUBLE-SIDED opaque
                //   batch — which has no near-cull, so the quads shine through
                //   INSIDE MC render distance wherever the fail-open chunk-bound
                //   mask misses. Guard the sentinel shader-side (Metal-injected
                //   define; GL source unchanged). VOXY_WLOG_TINT_FIX=0 reverts;
                //   VOXY_DEBUG_WLOG_TINT=1 paints affected quads magenta for
                //   one-screenshot adjudication.
                String wlogFixEnv = System.getenv("VOXY_WLOG_TINT_FIX");
                if (wlogFixEnv == null || !"0".equals(wlogFixEnv.trim())) {
                    opaqueDefines.put("VOXY_WLOG_TINT_FIX", "");
                    translucentDefines.put("VOXY_WLOG_TINT_FIX", "");
                    Logger.info("[Metal-LODTEST] waterlogged-plant tint sentinel guard ON "
                            + "(biome-LUT flag + colour=-1 no longer wraps into another model's "
                            + "tint); VOXY_WLOG_TINT_FIX=0 reverts");
                }
                if ("1".equals(System.getenv("VOXY_DEBUG_WLOG_TINT"))) {
                    opaqueDefines.put("VOXY_DEBUG_WLOG_TINT", "");
                    translucentDefines.put("VOXY_DEBUG_WLOG_TINT", "");
                    Logger.info("[Metal-LODTEST] wlog tint DEBUG ON — sentinel-tint quads render "
                            + "solid magenta");
                }
                // Seam-ring brightness parity: GL runs SSAO between opaque and
                // translucent; that pass is parked on Metal, so LOD terrain sits
                // ~10% brighter than AO-darkened Sodium terrain — the visible
                // brightness step at the render-distance boundary. Interim
                // compensation until the SSAO port: darken opaque LOD slightly.
                // VOXY_LOD_BRIGHTNESS=<f> tunes it; 1.0 disables.
                // vx contract mode: the pack's deferred applies ITS OWN AO
                // to LOD pixels (BSL deferred.glsl reads vxDepthTexOpaque),
                // so the interim darkening would double-darken — neutral.
                boolean vxContract = me.cortex.voxy.client.core.util.IrisUtil.vxContractActive();
                if (!vxContract && RenderDataFactory.EMIT_OCCUPANCY && !opaqueDefines.containsKey("PATCHED_SHADER")
                        && !me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled()
                        && Minecraft.getInstance().options.ambientOcclusion().get()) {
                    opaqueDefines.put("VOXY_LOD_AO", "");
                }
                if (!vxContract) {
                    // H4: Sodium's AO darkens where blocks touch: inside a canopy a lot (measured x0.89-0.90 at
                    // level 0), flat open ground not at all (snow plains, sea ice, sand: x1.00). The flat 0.92 on
                    // every AO model made snow and stone 8 % greyer than Sodium and still left canopies ~6 %
                    // brighter. Without any factor the LOD matches Sodium-without-AO within ~3 % on every material
                    // but ice (H4 ICE_OVER_WATER), so the compensation now goes to leaf models only
                    // (ModelFactory flag 128), x0.87: canopy LOD / Sodium 1.15 -> ~1.00. VOXY_LOD_AO_LEAVES=0 restores
                    // the 0.92 on every AO model (H19); VOXY_LOD_BRIGHTNESS overrides the factor in both modes.
                    boolean leavesOnly = !"0".equals(String.valueOf(System.getenv("VOXY_LOD_AO_LEAVES")).trim());
                    float brightness = leavesOnly ? 0.87f : 0.92f;
                    String b = System.getenv("VOXY_LOD_BRIGHTNESS");
                    if (b != null && !b.isBlank()) {
                        try {
                            brightness = Float.parseFloat(b.trim());
                        } catch (NumberFormatException e) {
                            brightness = leavesOnly ? 0.87f : 0.92f;
                        }
                    }
                    if (brightness != 1.0f) {
                        opaqueDefines.put("VOXY_LOD_BRIGHTNESS", String.format(java.util.Locale.ROOT, "%.4f", brightness));
                        // H19: the factor stands in for Sodium's AO, which vanilla applies only to models
                        // with ambient occlusion: plants, bamboo leaves and other unshaded models have
                        // none, so the factor made them darker than Sodium's. quads.frag applies it only
                        // to quads whose model has AO. VOXY_LOD_BRIGHTNESS_AO=0 darkens every quad again.
                        boolean aoOnly = !"0".equals(String.valueOf(System.getenv("VOXY_LOD_BRIGHTNESS_AO")).trim());
                        if (leavesOnly) {
                            opaqueDefines.put("VOXY_LOD_BRIGHTNESS_LEAVES_ONLY", "");
                        } else if (aoOnly) {
                            opaqueDefines.put("VOXY_LOD_BRIGHTNESS_AO_ONLY", "");
                        }
                        Logger.info("[Metal-LODTEST] LOD brightness compensation = " + brightness + " (SSAO parity interim"
                                + (leavesOnly ? ", leaf models only, H4; VOXY_LOD_AO_LEAVES=0 reverts to 0.92 on AO models)"
                                : aoOnly ? ", AO models only, H19; VOXY_LOD_BRIGHTNESS_AO=0 reverts)" : ", every quad)"));
                    }
                }
                // Water parity knobs — NEUTRAL by default since the chunk-bound
                // depth mask landed. The 0.90/0.85 interim defaults were tuned
                // for blending against the bright fog clear; with the bound the
                // seam background is real LOD seafloor and any non-neutral
                // value CREATES a tone step at the LOD<->MC water line (MC
                // water is alpha 0.706 exactly; LOD matches term-for-term at
                // neutral). Tunables kept for experiments:
                // VOXY_WATER_SHADE (1.0 = off), VOXY_WATER_MIN_ALPHA (0 = off).
                {
                    float waterShade = 1.0f;
                    float waterMinAlpha = 0.0f;
                    String ws = System.getenv("VOXY_WATER_SHADE");
                    if (ws != null && !ws.isBlank()) {
                        try {
                            waterShade = Float.parseFloat(ws.trim());
                        } catch (NumberFormatException e) {
                            waterShade = 1.0f;
                        }
                    }
                    String wa = System.getenv("VOXY_WATER_MIN_ALPHA");
                    if (wa != null && !wa.isBlank()) {
                        try {
                            waterMinAlpha = Float.parseFloat(wa.trim());
                        } catch (NumberFormatException e) {
                            waterMinAlpha = 0.0f;
                        }
                    }
                    if (waterShade != 1.0f) {
                        translucentDefines.put("VOXY_WATER_SHADE", String.format(java.util.Locale.ROOT, "%.4f", waterShade));
                    }
                    if (waterMinAlpha > 0.0f) {
                        translucentDefines.put("VOXY_WATER_MIN_ALPHA", String.format(java.util.Locale.ROOT, "%.4f", waterMinAlpha));
                    }
                    if (waterShade != 1.0f || waterMinAlpha > 0.0f) {
                        Logger.info("[Metal-LODTEST] water parity: shade=" + waterShade + " minAlpha=" + waterMinAlpha);
                    }
                }
                // Water diagnostic: paint translucent LOD water solid magenta so
                // a screenshot reveals exactly where water geometry rasterizes.
                if ("1".equals(System.getenv("VOXY_LOD_WATER_DEBUG"))) {
                    translucentDefines.put("VOXY_LOD_WATER_DEBUG", "");
                    Logger.info("[Metal-LODTEST] VOXY_LOD_WATER_DEBUG: translucent LOD water = solid magenta + depth test OFF");
                }
                // Probe (2026-07-14): orange-tint OPAQUE-pass fragments whose
                // model carries a water customId. The near pale water quads
                // showed NO tint from any voxy_translucent/voxy_opaque debug
                // arm — if they turn orange here, they are water faces meshed
                // into the OPAQUE LOD pass (Mipper rep-selection), which the
                // whole pack-side water path can never touch.
                if ("1".equals(System.getenv("VOXY_LOD_OPAQUE_WATER_DEBUG"))) {
                    opaqueDefines.put("VOXY_OPAQUE_WATER_DEBUG", "");
                    Logger.info("[Metal-LODTEST] VOXY_LOD_OPAQUE_WATER_DEBUG: opaque-pass water-customId fragments = solid orange");
                }
                // Depth bias for translucent LOD water (toward the camera).
                // DEFAULT 0 (off): testing on 2026-05-26 proved the water "holes"
                // are NOT z-fighting — VOXY_LOD_WATER_DEBUG (magenta + depth OFF)
                // still showed holes, i.e. the translucent water GEOMETRY itself
                // is missing in those patches (an LOD meshing/coverage gap, not a
                // depth-test loss). A non-zero bias here only caused artifacts
                // ("water bleeds through the ground"), so it stays off. Kept as a
                // tunable knob (VOXY_WATER_DEPTH_BIAS=<f>) for future experiments.
                {
                    String waterBias = System.getenv("VOXY_WATER_DEPTH_BIAS");
                    if (waterBias == null || waterBias.isBlank()) waterBias = "0";
                    try {
                        Float.parseFloat(waterBias.trim());
                    } catch (NumberFormatException e) {
                        waterBias = "0";
                    }
                    translucentDefines.put("VOXY_WATER_DEPTH_BIAS", waterBias.trim());
                    if (!"0".equals(waterBias.trim())) {
                        Logger.info("[Metal-LODTEST] translucent water depth bias = " + waterBias.trim());
                    }
                }
                // Real translucent water is now the default (quads.frag falls
                // through to the atlas+tint+blend path). VOXY_LOD_FLAT_WATER=1
                // restores the interim flat ocean-blue via the VOXY_FLAT_WATER
                // define. Injected ONLY inside this non-GL guard — the old gate
                // (bare TRANSLUCENT) leaked the flat colour into plain-GL runs
                // because TRANSLUCENT is injected for every backend above (~:240).
                if ("1".equals(System.getenv("VOXY_LOD_FLAT_WATER"))) {
                    translucentDefines.put("VOXY_FLAT_WATER", "");
                    Logger.info("[Metal-LODTEST] VOXY_LOD_FLAT_WATER: translucent LOD water = flat ocean blue (interim path)");
                }

                // M13 diagnostic — log the Metal shader define set ONCE at
                // construction so it's unambiguous in the runtime log
                // which terrain shader variant compiled. Catches "the
                // expected define wasn't injected" bugs that pure source
                // grep can't.
                boolean bakeryOff = "1".equals(System.getenv("VOXY_BAKERY_OFF"));
                boolean debugMissing = "1".equals(System.getenv("VOXY_BAKERY_DEBUG_MISSING"));
                Logger.info("[Metal-DEFINES] terrain shader injections: " +
                        (noDepthBound
                                ? "VOXY_NO_DEPTH_BOUND (depth-bound kill switch)"
                                : "depth-bound ON" + (boundDebug ? " + VOXY_BOUND_DEBUG (red tint)" : "")) +
                        " + VOXY_FORCE_OPAQUE_ALPHA" +
                        (bakeryOff
                                ? " + VOXY_NO_ATLAS (bakery disabled hash-colour fallback)"
                                : (debugMissing ? " + VOXY_DEBUG_MAGENTA_MISSING" : " + atlas bakery")) +
                        (pipeline.useEnvFog() ? " + USE_ENV_FOG" : ""));

                // Default Metal now uses the real atlas path. VOXY_BAKERY_OFF
                // is retained as a runtime kill switch: ModelTextureBakery
                // writes synthetic face-visibility data and the shader skips
                // atlas sampling, restoring the old hash-colour fallback.
                if (bakeryOff) {
                    opaqueDefines.put("VOXY_NO_ATLAS", "");
                    translucentDefines.put("VOXY_NO_ATLAS", "");
                } else if (debugMissing) {
                    opaqueDefines.put("VOXY_DEBUG_MAGENTA_MISSING", "");
                    translucentDefines.put("VOXY_DEBUG_MAGENTA_MISSING", "");
                }

                // M13 chunk 5: on the Metal terrain path we apply fog
                // per-fragment inside quads.frag because the GL post-pass
                // (NormalRenderPipeline.finish) is skipped on this backend.
                // Gated on the pipeline's useEnvFog() so Iris / chunk-debug
                // pipelines don't pull fog in. The CPU-side uploadUniformBuffer
                // packs the fog params into SceneUniform regardless — at
                // zero alpha if the flag is off — but the shader only reads
                // them when this define is present.
                if (pipeline.useEnvFog()) {
                    opaqueDefines.put("USE_ENV_FOG", "");
                    translucentDefines.put("USE_ENV_FOG", "");
                }

                // M13 2026-05-14 baseInstance workaround. Metal's
                // drawIndexedPrimitives:indirectBuffer: doesn't propagate
                // the indirect args' baseInstance to [[base_instance]] in
                // the vertex function — diagnosed via shader probes
                // (gl_BaseInstance + gl_InstanceID both read 0). The
                // MetalRenderEncoder.drawIndexedIndirect loop pushes the
                // per-draw baseInstance via setVertexBytes at binding 6;
                // quads3.vert reads it from a small UBO when this define
                // is set, instead of gl_BaseInstance.
                opaqueDefines.put("VOXY_METAL_BI_FIX", "");
                translucentDefines.put("VOXY_METAL_BI_FIX", "");
            }

            // NOTE: MDIC terrain pipelines do NOT opt into supportIndirectCommandBuffers.
            // quads.frag uses gl_FragDepth writes + discard, both incompatible
            // with Metal's ICB linking ("Fragment shader cannot be used with
            // indirect command buffers"). For now MDIC uses the CPU-readback
            // path on Metal (read drawCountCallBuffer back, issue per-draw
            // glMultiDrawElementsIndirect — which MetalRenderEncoder.drawIndexedIndirect
            // implements as a CPU loop). The ICB infrastructure stays available
            // (smoke-tested independently) for future simpler-shader use cases.
            //
            // M12 chunk 6 polish: on non-GL backends the pipeline state uses
            // NO_CULL because the GL renderTerrain path explicitly calls
            // glDisable(GL_CULL_FACE) at draw time — that override doesn't
            // apply to Metal where the cull mode is baked into the pipeline.
            // Without this, ~half the LOD triangles disappear due to wrong-
            // winding back-face culling.
            me.cortex.voxy.client.core.gpu.PipelineState opaqueState
                    = me.cortex.voxy.client.core.gpu.PipelineState.OPAQUE_MESH;
            me.cortex.voxy.client.core.gpu.PipelineState translucentState
                    = me.cortex.voxy.client.core.gpu.PipelineState.TRANSLUCENT_MESH;
            if (this.backend.getType() != BackendType.OPENGL) {
                // DIAGNOSTIC (2026-05-25): VOXY_LOD_NO_DEPTH=1 disables the LOD
                // opaque depth test/write to check whether the view-dependent
                // flicker is z-fighting in the LOD's own depth buffer (overlapping
                // LOD geometry competing for depth; winner flips with tiny camera
                // angle changes). If the per-angle disappearing stops, depth/z-fight
                // is confirmed (the image may look unordered with depth off).
                boolean lodNoDepth = "1".equals(System.getenv("VOXY_LOD_NO_DEPTH"));
                if (lodNoDepth) {
                    Logger.info("[Metal-LODTEST] VOXY_LOD_NO_DEPTH active: opaque LOD depth test/write DISABLED");
                }
                opaqueState = new me.cortex.voxy.client.core.gpu.PipelineState(
                        lodNoDepth
                                ? me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DISABLED
                                : me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DEFAULT,
                        me.cortex.voxy.client.core.gpu.PipelineState.BlendState.OPAQUE,
                        me.cortex.voxy.client.core.gpu.PipelineState.RasterState.NO_CULL);
                // VOXY_LOD_WATER_DEBUG also DISABLES the depth test for the
                // translucent pass so the magenta shows ALL water geometry
                // regardless of depth — distinguishing "water missing" (coverage
                // / meshing) from "water depth-rejected" (z-fight vs seafloor).
                boolean waterDebugDepth = "1".equals(System.getenv("VOXY_LOD_WATER_DEBUG"));
                // Phase D (issue #11): in vx-contract mode the translucent
                // pass renders into its OWN depth attachment (seeded with
                // opaque depth) and must WRITE depth — the water surface
                // depth becomes vxDepthTexTrans, which the pack's deferred
                // uses to composite LOD water as water.
                var transDepthState = me.cortex.voxy.client.core.util.IrisUtil.vxContractActive()
                        ? me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DEFAULT
                        : me.cortex.voxy.client.core.gpu.PipelineState.DepthState.TEST_NO_WRITE;
                // Material mode: the 3 g-buffer planes carry DATA (straight-alpha
                // albedo + nibble-packed light/face/id), not composited colour —
                // the pack's blender does the real compositing at resolve time.
                // Blending them is doubly wrong: MetalRenderBackend only wires
                // blending onto attachment 0 (planes 1/2 were silently
                // last-writer-wins anyway), and plane 0 would premultiplied-over-
                // accumulate straight-alpha samples under any overlapping draws
                // (RGB x1.294 / alpha 0.914 for water — "pale, more opaque").
                // OPAQUE writes + depth LEQUAL+write make all 3 planes agree on
                // nearest-fragment-wins. VOXY_VX_PLANE_BLEND=1 restores blending.
                var transBlend = vxMaterial && !"1".equals(System.getenv("VOXY_VX_PLANE_BLEND"))
                        ? me.cortex.voxy.client.core.gpu.PipelineState.BlendState.OPAQUE
                        : me.cortex.voxy.client.core.gpu.PipelineState.BlendState.PREMULTIPLIED_ALPHA;
                translucentState = new me.cortex.voxy.client.core.gpu.PipelineState(
                        waterDebugDepth
                                ? me.cortex.voxy.client.core.gpu.PipelineState.DepthState.DISABLED
                                : transDepthState,
                        transBlend,
                        me.cortex.voxy.client.core.gpu.PipelineState.RasterState.NO_CULL);
            }
            // Material mode renders 3 BGRA8 planes (P0 albedo, P1 tint, P2 misc);
            // otherwise the single colour attachment as before.
            // 3-plane material g-buffer only for the layer(s) that go through the resolve:
            // opaque only when opted in, translucent under vxMaterial; else single bridge colour.
            int[] threePlane = new int[]{GL_RGBA8, GL_RGBA8, GL_RGBA8};
            int[] onePlane = new int[]{GL_RGBA8};
            int[] opaqueFormats = vxOpaqueMat ? threePlane : onePlane;
            int[] translucentFormats = vxMaterial ? threePlane : onePlane;
            this.terrainPipeline = this.backend.createGraphicsPipeline(
                    new me.cortex.voxy.client.core.gpu.GraphicsPipelineDesc(
                            vertex, vxOpaqueFrag, opaqueDefines,
                            null, null, null, null,
                            opaqueFormats,
                            me.cortex.voxy.client.core.gpu.VertexLayout.EMPTY,
                            opaqueState,
                            "MDIC.terrain"));
            this.translucentTerrainPipeline = this.backend.createGraphicsPipeline(
                    new me.cortex.voxy.client.core.gpu.GraphicsPipelineDesc(
                            vertex, vxTransFrag, translucentDefines,
                            null, null, null, null,
                            translucentFormats,
                            me.cortex.voxy.client.core.gpu.VertexLayout.EMPTY,
                            translucentState,
                            "MDIC.translucentTerrain"));
            this.terrainProgram = mdicProgramId(this.terrainPipeline);
            this.translucentTerrainProgram = mdicProgramId(this.translucentTerrainPipeline);
        }
    }

    /** Mirror addDirectionalFaceTint + the TAA flag so the cross-backend pipeline desc gets the same defines. */
    private static java.util.Map<String, String> buildTerrainDefines(String taa) {
        var m = new java.util.LinkedHashMap<String, String>();
        net.minecraft.client.multiplayer.ClientLevel level = Minecraft.getInstance().level;
        if (level != null) {
            m.put("NO_SHADE_FACE_TINT", Float.toString(level.getShade(Direction.UP, false)) + "f");
            m.put("UP_FACE_TINT",       Float.toString(level.getShade(Direction.UP, true))  + "f");
            m.put("DOWN_FACE_TINT",     Float.toString(level.getShade(Direction.DOWN, true))+ "f");
            m.put("Z_AXIS_FACE_TINT",   Float.toString(level.getShade(Direction.NORTH, true))+ "f");
            m.put("X_AXIS_FACE_TINT",   Float.toString(level.getShade(Direction.EAST, true)) + "f");
        }
        if (taa != null) m.put("TAA_PATCH", "");
        return m;
    }

    // Minecraft's sun angle is in degrees. Morning light comes from +X.
    // Fade at both the horizon and noon, where the horizontal cue vanishes.
    private static float sunStrength(float degrees, float rain) {
        double angle = Math.toRadians(degrees);
        return (float) (-2 * Math.sin(angle) * Math.max(0, Math.cos(angle)) * (1 - rain));
    }

    private float directionalLight() {
        if (this.backend.getType() != BackendType.METAL
                || !VoxyConfig.CONFIG.directionalLighting) return 0;
        var client = Minecraft.getInstance();
        if (client.level == null || !client.level.dimensionType().hasSkyLight()) return 0;
        float partial = client.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        float degrees = client.gameRenderer.getMainCamera().attributeProbe().getValue(EnvironmentAttributes.SUN_ANGLE, partial);
        return sunStrength(degrees, client.level.getRainLevel(partial));
    }

    private void uploadUniformBuffer(MDICViewport viewport) {
        long ptr = UploadStream.INSTANCE.upload(this.uniform, 0, 1024);
        long base = ptr;

        var mat = new Matrix4f(viewport.MVP);
        mat.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        // Experiment (2026-05-26, VOXY_LOD_METAL_NDC=1): GL→Metal NDC-z remap.
        // Extracted to MetalMvpUtil so the chunk-bound depth-mask pass
        // (ChunkBoundRenderer.renderMetal) shares the exact same depth
        // convention — quads.frag compares its gl_FragCoord.z against the
        // mask's depths, so the two MVPs must remap identically.
        if (MetalMvpUtil.METAL_NDC_REMAP && this.backend.getType() != BackendType.OPENGL) {
            MetalMvpUtil.applyNdcRemap(mat);
        }
        JomlCompat.put(mat, ptr); ptr += 4*4*4;

        JomlCompat.put(viewport.section, ptr); ptr += 4*3;

        if (viewport.frameId<0) {
            Logger.error("Frame ID negative, this will cause things to break, wrapping around");
            viewport.frameId &= 0x7fffffff;
        }
        MemoryUtil.memPutInt(ptr, viewport.frameId&0x7fffffff); ptr += 4;
        JomlCompat.put(viewport.innerTranslation, ptr); ptr += 4*3;

        // std140 padding: cameraSubPos (vec3 at offset 80) consumes 12B; the
        // next vec4 must be 16B-aligned, so skip the 4B trailing pad before
        // writing voxyFogEndParams + voxyFogColour. Using offsets from `base`
        // rather than chained `ptr +=` reads more locally about the std140
        // layout and is robust to future intermediate fields.
        // M13 chunk 5: pack the env-fog parameters that quads.frag reads when
        // USE_ENV_FOG is defined. Mirrors NormalRenderPipeline.finish so the
        // Metal terrain-shader fog matches what the GL post-pass would do.
        // When the pipeline doesn't want fog the whole 32-byte tail is zeroed
        // (fogColour.a == 0 makes the shader's mix a no-op anyway).
        long fogBase = base + 96; // matches SceneUniform's std140 layout
        if (this.pipeline.useEnvFog() && viewport.fogParameters != null) {
            float start = viewport.fogParameters.environmentalStart();
            float end   = viewport.fogParameters.environmentalEnd();
            if (Math.abs(end - start) > 1) {
                float invEndFogDelta = 1f / (end - start);
                float endDistance = Math.max(
                        Minecraft.getInstance().gameRenderer.getRenderDistance(),
                        20 * 16);
                endDistance *= (float) Math.sqrt(3);
                float startDelta = -start * invEndFogDelta;
                MemoryUtil.memPutFloat(fogBase +  0, invEndFogDelta);
                MemoryUtil.memPutFloat(fogBase +  4, startDelta);
                MemoryUtil.memPutFloat(fogBase +  8,
                        Math.clamp(endDistance * invEndFogDelta + startDelta, 0f, 1f));
                MemoryUtil.memPutFloat(fogBase + 12, 0f);
                MemoryUtil.memPutFloat(fogBase + 16, viewport.fogParameters.red());
                MemoryUtil.memPutFloat(fogBase + 20, viewport.fogParameters.green());
                MemoryUtil.memPutFloat(fogBase + 24, viewport.fogParameters.blue());
                MemoryUtil.memPutFloat(fogBase + 28, viewport.fogParameters.alpha());
            } else {
                MemoryUtil.memSet(fogBase, 0, 32);
            }
        } else {
            MemoryUtil.memSet(fogBase, 0, 32);
        }

        // voxyLodParams (2026-07-03): distance-mip projection scale + the
        // far-water alpha ramp. Offset 128 = right after voxyFogColour in
        // SceneUniform's std140 layout (the buffer is 1024 B, so no growth).
        // Written on every backend — GL shaders declare the field but no GL
        // code path reads it (VOXY_LOD_DIST_MIP / VOXY_WATER_FAR_ALPHA are
        // Metal-only injections), so this is provably no-op on GL.
        {
            long lodBase = base + 128;
            // World units per pixel per unit view distance, from THIS frame's
            // projection: 2*tan(fovY/2)/viewportH == 2/(m11*viewportH). Tracks
            // spyglass zoom + window resizes. NaN/degenerate projection (the
            // known first-frames state, see HierarchicalOcclusionTraverser's
            // NaN guard) uploads 0, which quads.frag treats as "mip 0".
            float projK = 0.0f;
            float m11 = viewport.projection.m11();
            if (!Float.isNaN(m11) && m11 > 1e-6f && viewport.height > 0) {
                projK = 2.0f / (m11 * viewport.height);
            }
            // Ramp window: start past the LOD<->MC seam (seam parity keeps MC's
            // exact 0.706), reach the target alpha a few render distances out.
            float rdBlocks = Math.max(Minecraft.getInstance().gameRenderer.getRenderDistance(), 32f);
            float rampStart = WATER_FAR_ALPHA_START > 0f
                    ? WATER_FAR_ALPHA_START
                    : Math.max(rdBlocks * 1.5f, 384f);
            float rampEnd = WATER_FAR_ALPHA_END > rampStart
                    ? WATER_FAR_ALPHA_END
                    : Math.max(rdBlocks * 4f, rampStart + 768f);
            MemoryUtil.memPutFloat(lodBase,      projK);
            MemoryUtil.memPutFloat(lodBase +  4, rampStart);
            MemoryUtil.memPutFloat(lodBase +  8, 1.0f / (rampEnd - rampStart));
            MemoryUtil.memPutFloat(lodBase + 12, WATER_FAR_ALPHA);
            // voxyLodParams2.x: translucent near-cull distance (vx contract —
            // see VOXY_TRANS_NEAR_CULL). GL and no-pack sessions read 0.
            float nearCull = 0.0f;
            if (me.cortex.voxy.client.core.util.IrisUtil.vxContractActive()) {
                // FULLRING (masked mode): radius = the full vanilla border so the
                // mask gate is reachable in the border overlap ring — see the
                // TRANS_NEAR_CULL_FULLRING static. MetalVxResolvePass.ringCullNow()
                // mirrors this formula (intentionally identical).
                nearCull = TRANS_NEAR_CULL_FULLRING
                        ? Math.max(rdBlocks, 64f)
                        : Math.max(rdBlocks - TRANS_NEAR_CULL_MARGIN, 64f);
            }
            if (!loggedNearCullRuntime) {
                loggedNearCullRuntime = true;
                // One-shot: getRenderDistance() units (blocks vs chunks) decide
                // whether the cull radius is ~RD or degenerate ~64.
                Logger.info("[Metal-LODTEST] trans near-cull runtime: rdBlocks=" + rdBlocks
                        + " cullDist=" + nearCull + " fullRing=" + TRANS_NEAR_CULL_FULLRING
                        + " (vxContract="
                        + me.cortex.voxy.client.core.util.IrisUtil.vxContractActive()
                        + "); VOXY_TRANS_NEAR_CULL_FULLRING=0 reverts to the -margin radius");
            }
            MemoryUtil.memPutFloat(lodBase + 16, nearCull);
            MemoryUtil.memPutFloat(lodBase + 20, this.directionalLight());
            MemoryUtil.memPutFloat(lodBase + 24, 0f);
            MemoryUtil.memPutFloat(lodBase + 28, 0f);
        }

        UploadStream.INSTANCE.commit();
    }


    private void bindRenderingBuffers(MDICViewport viewport) {
        // SceneUniform is now an SSBO (see bindings.glsl); bind it to the
        // GL_SHADER_STORAGE_BUFFER target so the in-shader binding=0 matches.
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, this.uniform.id());
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getGeometryBuffer().id());
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, this.geometryManager.getMetadataBuffer().id());
        this.modelStore.bind(3, 4, 0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.positionScratchBuffer.id());
        LightMapHelper.bind(1);
        bindTextureUnit(2, GL_TEXTURE_2D, viewport.depthBoundingBuffer.getDepthTex().id());

        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCallBuffer.id());
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, viewport.drawCountCallBuffer.id());
    }

    private void renderTerrain(MDICViewport viewport, long indirectOffset, long drawCountOffset, int maxDrawCount) {
        //RenderLayer.getCutoutMipped().startDrawing();


        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        if (this.terrainShader != null) {
            this.terrainShader.bind();
        } else if (this.terrainProgram != 0) {
            org.lwjgl.opengl.GL20C.glUseProgram(this.terrainProgram);
        }
        glBindVertexArray(RenderBackendFactory.get().getStaticVAO());//Needs to be before binding
        this.pipeline.setupAndBindOpaque(viewport);
        this.bindRenderingBuffers(viewport);

        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);//Barrier everything is needed
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);

        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
        }
        if (Capabilities.INSTANCE.indirectCount) {
            glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, indirectOffset, drawCountOffset, maxDrawCount, 0);
        } else {
            int drawCount = Math.min(readDrawCount(viewport.drawCountCallBuffer.id(), drawCountOffset), maxDrawCount);
            glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, indirectOffset, drawCount, 0);
        }
        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        }

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        bindTextureUnit(0, GL_TEXTURE_2D, 0);
        glBindSampler(1, 0);
        bindTextureUnit(1, GL_TEXTURE_2D, 0);

        //RenderLayer.getCutoutMipped().endDrawing();
    }

    @Override
    public void renderOpaque(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        this.uploadUniformBuffer(viewport);

        this.renderTerrain(viewport, 0, 4*3, Math.min((int)(this.geometryManager.getSectionCount()*4.4+128), 400_000));
    }

    /**
     * M12 chunk 6 step 3 — Metal-only opaque draw via {@link RenderEncoder}.
     * Called from {@code AbstractRenderPipeline.runPipelineMetal} inside a
     * render pass that targets the IOSurface bridge color + Voxy's
     * Metal-side depth texture.
     *
     * Differences from the GL {@link #renderTerrain}:
     * <ul>
     *   <li>No raw {@code glUseProgram} / {@code glBindBufferBase} / vertex
     *       array binding — all flows through {@link RenderEncoder.setPipeline}
     *       / {@code setBuffer}.</li>
     *   <li>No {@code setupAndBindOpaque} — the render pass already targets
     *       the bridge; there's no separate FBO bind step.</li>
     *   <li>Lightmap (binding 1 sampler) is bound via
     *       {@code LightMapHelper.bindMetal} — Voxy keeps a Shared-storage
     *       mirror of MC's 16×16 lightmap and CPU-uploads it once per frame
     *       (M13 chunk 2). Depth-bounding texture (binding 2 sampler) stays
     *       unbound — it depends on M13 chunk 3's MC depth import.</li>
     *   <li>Model atlas texture + sampler (binding 0) also skipped —
     *       {@code ModelTextureBakery} is GL-only so the atlas is blank on
     *       Metal anyway; only the model + colour SSBOs feed shape data.</li>
     *   <li>{@code drawIndexedIndirect} with CPU-side {@code maxDrawCount}
     *       instead of {@code drawIndexedIndirectCount} — Metal has no
     *       count-aware MDI compatible with quads.frag (see gotcha #16);
     *       the bound is clamped to the GPU-written count via
     *       {@link #metalDrawCount} (CPU-coherent after runPipelineMetal's
     *       post-buildDrawCalls submit), so stale slots are never drawn.</li>
     * </ul>
     */
    public void renderOpaqueMetal(me.cortex.voxy.client.core.gpu.RenderEncoder encoder, MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        // SceneUniform was already uploaded by buildDrawCalls this frame
        // (runPipelineMetal always pairs them); no re-upload.
        if (this.terrainPipeline == null) {
            // Iris-patched path — GL-only by construction (see 1e2a1190). Should
            // never hit on Metal because RenderPipelineFactory gates Iris pipeline.
            return;
        }
        int maxDrawCount = Math.min((int)(this.geometryManager.getSectionCount()*4.4+128), 400_000);
        maxDrawCount = metalDrawCount(viewport, OPAQUE_DRAW_COUNT_OFFSET, maxDrawCount);
        if (maxDrawCount == 0) return;
        this.renderTerrainMetal(encoder, this.terrainPipeline, viewport, 0L, maxDrawCount);
    }

    /**
     * M12 Metal-side temporal render — reuses the opaque terrain pipeline but
     * draws from the temporal slice of {@code drawCallBuffer}
     * ({@code TEMPORAL_OFFSET}+ slots, populated by commandGen.comp for sections
     * that were visible-this-frame-but-not-last). On GL the equivalent path
     * is {@link #renderTemporal}, which forwards to {@link #renderTerrain}
     * with the temporal offsets.
     */
    public void renderTemporalMetal(me.cortex.voxy.client.core.gpu.RenderEncoder encoder, MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        if (this.terrainPipeline == null) return;
        int maxDrawCount = Math.min(this.geometryManager.getSectionCount(), 100_000);
        maxDrawCount = metalDrawCount(viewport, TEMPORAL_DRAW_COUNT_OFFSET, maxDrawCount);
        if (maxDrawCount == 0) return;
        this.renderTerrainMetal(encoder, this.terrainPipeline, viewport,
                /*indirectOffset bytes*/ (long) TEMPORAL_OFFSET * 5L * 4L,
                maxDrawCount);
    }

    /**
     * M12 Metal-side translucent render — uses the dedicated translucent
     * pipeline ({@code TRANSLUCENT_MESH}-style state with depth-test-no-write
     * + premultiplied-alpha blend, both baked in at pipeline creation) and
     * draws from the translucent slice of {@code drawCallBuffer}
     * ({@code TRANSLUCENT_OFFSET}+ slots, populated by buildtranslucents.comp).
     * Same SSBO bindings as opaque since both share quads3.vert + quads.frag;
     * blend + depth state come from the pipeline state, no per-draw GL state
     * changes needed.
     */
    public void renderTranslucentMetal(me.cortex.voxy.client.core.gpu.RenderEncoder encoder, MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        if (this.translucentTerrainPipeline == null) return;
        int translucentMax = Math.min(this.geometryManager.getSectionCount(), 100_000);
        translucentMax = metalDrawCount(viewport, TRANSLUCENT_DRAW_COUNT_OFFSET, translucentMax);
        if (translucentMax == 0) return;
        this.renderTerrainMetal(encoder, this.translucentTerrainPipeline, viewport,
                /*indirectOffset bytes*/ (long) TRANSLUCENT_OFFSET * 5L * 4L,
                translucentMax);
    }

    /**
     * Byte offsets of the GPU-written draw counts in {@code drawCountCallBuffer}
     * — fields 4/5/6 of bindings.glsl's DrawCommandCountBuffer (after the three
     * cmdGenDispatch uints). Same offsets the GL path feeds to
     * glMultiDrawElementsIndirectCountARB (4*3 / 4*4 / 4*5).
     */
    private static final long OPAQUE_DRAW_COUNT_OFFSET = 4 * 3;
    private static final long TRANSLUCENT_DRAW_COUNT_OFFSET = 4 * 4;
    private static final long TEMPORAL_DRAW_COUNT_OFFSET = 4 * 5;

    /**
     * Metal-only clamp of the CPU-side maxDrawCount to the count cmdgen.comp /
     * buildtranslucents.comp actually wrote. All three drawCallBuffer slices are
     * written compactly from their slice base (opaque: atomicAdd from slot 0;
     * temporal: atomicAdd from TEMPORAL_OFFSET; translucent: prefix-sum scatter
     * covering [TRANSLUCENT_OFFSET, +count) exactly once), so clamping skips
     * only never-written slots. Valid because runPipelineMetal submit()s (and
     * waits) between buildDrawCalls and the render pass — the same coherency
     * the baseInstance CPU-read in MetalRenderEncoder.drawIndexedIndirect
     * already requires. Cuts the per-draw JNI loop from the 150k-450k upper
     * bound to the real count. No-op on GL (drawCountCallBuffer is not a
     * MetalBuffer there).
     */
    private static int metalDrawCount(MDICViewport viewport, long countOffset, int upperBound) {
        if (viewport.drawCountCallBuffer instanceof me.cortex.voxy.client.core.metal.MetalBuffer mb) {
            long p = mb.getContentsPtr();
            if (p != 0) {
                int actual = MemoryUtil.memGetInt(p + countOffset);
                // unsigned compare: garbage >= 2^31 must not wrap negative past min()
                if (Integer.compareUnsigned(actual, upperBound) < 0) return actual;
            }
        }
        return upperBound;
    }

    private void renderTerrainMetal(me.cortex.voxy.client.core.gpu.RenderEncoder encoder,
                                    me.cortex.voxy.client.core.gpu.IGpuPipeline pipeline,
                                    MDICViewport viewport, long indirectOffset, int maxDrawCount) {
        encoder.setPipeline(pipeline);
        // SSBO bindings 0..5 — mirror bindRenderingBuffers; SceneUniform is an
        // SSBO post-chunk-3 SceneUniform flip.
        encoder.setBuffer(0, this.uniform, 0);
        encoder.setBuffer(1, this.geometryManager.getGeometryBuffer(), 0);
        encoder.setBuffer(2, this.geometryManager.getMetadataBuffer(), 0);
        // M13 chunk 1: bindBuffers now also wires up the model atlas texture +
        // cross-backend sampler at binding 0 (blockModelAtlas in quads.frag).
        this.modelStore.bindBuffers(encoder, 3, 4, 0);
        encoder.setBuffer(5, viewport.positionScratchBuffer, 0);
        // Texture / sampler binding 1 — MC's 16×16 RGBA8 lightmap, mirrored
        // into a Shared-storage Metal texture each frame (M13 chunk 2).
        LightMapHelper.bindMetal(encoder, 1, viewport.frameId);
        // Texture / sampler binding 2 — the chunk-bound depth mask
        // (ChunkBoundRenderer.renderMetal rasterized it into
        // viewport.depthBoundingBuffer earlier this frame; same command
        // queue, so ordering is guaranteed). quads.frag's depth-bound test
        // texelFetches it to discard LOD fragments inside MC's loaded-chunk
        // volume (M13 chunk 3). Bound for all three Metal draws (opaque /
        // temporal / translucent share this method). Harmlessly unused when
        // the VOXY_NO_DEPTH_BOUND kill switch removed the sample.
        if (this.boundDepthSampler != null) {
            encoder.setTexture(2, viewport.depthBoundingBuffer.getDepthTex());
            encoder.setSampler(2, this.boundDepthSampler);
        }
        // Buffer binding 9 — the bound mask as raw floats (round 20,
        // VOXY_METAL_BOUND_SSBO; 6 is quads3.vert's per-draw UBO slot, 7/8
        // are cmdgen compute bindings). The texture binding above is kept
        // for compatibility but the shader no longer samples it (depth-
        // format textures read zeros through texture2d<float> declarations).
        if (viewport.metalBoundReadBuffer != null) {
            encoder.setBuffer(9, viewport.metalBoundReadBuffer, 0);
        }
        // Buffer binding 10 — H23 staircase map (one bit per section Sodium draws, written by
        // ChunkBoundRenderer this frame), read only by the translucent quads.frag under
        // VOXY_TRANS_STAIR_CUT.
        if (this.stairCutCompiled && pipeline == this.translucentTerrainPipeline) {
            encoder.setBuffer(10, me.cortex.voxy.client.core.rendering.ChunkBoundRenderer.stairMapFor(viewport), 0);
        }

        encoder.bindIndexBuffer(me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer.INSTANCE.getBuffer(),
                me.cortex.voxy.client.core.gpu.RenderEncoder.INDEX_TYPE_UINT16, 0);
        encoder.drawIndexedIndirect(
                me.cortex.voxy.client.core.gpu.RenderEncoder.PRIMITIVE_TRIANGLES,
                viewport.drawCallBuffer, indirectOffset,
                maxDrawCount,
                /*stride*/ 5 * 4); // DrawElementsIndirectCommand = 5 uint32
    }

    @Override
    public void renderTranslucent(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        if (this.translucentTerrainShader != null) {
            this.translucentTerrainShader.bind();
        } else if (this.translucentTerrainProgram != 0) {
            org.lwjgl.opengl.GL20C.glUseProgram(this.translucentTerrainProgram);
        }
        glBindVertexArray(RenderBackendFactory.get().getStaticVAO());//Needs to be before binding
        this.pipeline.setupAndBindTranslucent(viewport);
        this.bindRenderingBuffers(viewport);

        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);//Barrier everything is needed
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
        int translucentMax = Math.min(this.geometryManager.getSectionCount(), 100_000);
        if (Capabilities.INSTANCE.indirectCount) {
            glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, TRANSLUCENT_OFFSET*5*4, 4*4, translucentMax, 0);
        } else {
            int drawCount = Math.min(readDrawCount(viewport.drawCountCallBuffer.id(), 4*4L), translucentMax);
            glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, TRANSLUCENT_OFFSET*5*4, drawCount, 0);
        }

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        bindTextureUnit(0, GL_TEXTURE_2D, 0);
        glBindSampler(1, 0);
        bindTextureUnit(1, GL_TEXTURE_2D, 0);

        glDisable(GL_BLEND);
    }

    private static boolean COMPUTE_SERIALIZE_LOGGED = false;

    /** Fallback: re-enable the per-frame drawCallBuffer zero on Metal. */
    private static final boolean METAL_ZERO_DRAWBUF =
            "1".equals(System.getenv("VOXY_LOD_ZERO_DRAWBUF"));

    @Override
    public void buildDrawCalls(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        this.uploadUniformBuffer(viewport);

        // DIAGNOSTIC (2026-05-25): VOXY_COMPUTE_SERIALIZE=1 forces submit()+wait
        // after each Metal compute prepass (prep, cull, commandGen) so they run
        // strictly serially with memory coherency — the guarantee the GL path
        // gets from glMemoryBarrier. If the LOD flicker stops with this on, the
        // prepasses were racing across encoder boundaries and the real fix is
        // inter-encoder fences/barriers. Metal-only; GL unaffected.
        boolean computeSerialize = "1".equals(System.getenv("VOXY_COMPUTE_SERIALIZE"))
                && this.backend.getType() != BackendType.OPENGL;
        if (computeSerialize && !COMPUTE_SERIALIZE_LOGGED) {
            COMPUTE_SERIALIZE_LOGGED = true;
            Logger.info("[Metal-SERIALIZE] VOXY_COMPUTE_SERIALIZE active: submit()+wait after each compute prepass");
        }

        // On non-GL backends the renderer issues `drawIndexedIndirect` against
        // viewport.drawCallBuffer with a CPU-side `maxDrawCount` upper bound
        // (Metal has no count-aware MDI without an ICB, and MDIC's terrain
        // pipeline opts out of ICB — see gotcha #16). The render*Metal calls
        // clamp that bound to the GPU-written counts (see metalDrawCount), and
        // all three slices are compact, so stale slots beyond the counts are
        // never drawn — the previous per-frame ~12 MB zero of the whole
        // cmdBuffer is unnecessary (it's zeroed once at allocation in
        // MDICViewport). VOXY_LOD_ZERO_DRAWBUF=1 restores it as a fallback.
        if (this.backend.getType() != BackendType.OPENGL && METAL_ZERO_DRAWBUF) {
            viewport.drawCallBuffer.zero();
        }

        //Can do a sneeky trick, since the sectionRenderList is a list to things to render, it invokes the culler
        // which only marks visible sections


        {//Dispatch prep
            // M12 chunk 2: prep prepass migrated to ComputeEncoder. prep.comp
            // does not reference SceneUniform fields (only writes to the
            // DrawCommandCountBuffer at binding 1 from sectionCount at
            // binding 2), so the encoder skips binding 0 entirely — that
            // keeps the SceneUniform UBO→SSBO decision deferred to chunks
            // 3 and 4 (which DO use SceneUniform).
            try (var encoder = this.backend.beginComputePass()) {
                encoder.setPipeline(this.prepPipeline);
                encoder.setBuffer(1, viewport.drawCountCallBuffer, 0);
                encoder.setBuffer(2, viewport.getRenderList(), 0);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
                encoder.dispatch(1, 1, 1);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
            }
        }
        if (computeSerialize) this.backend.submit(); // serialize: prep complete

        {//Test occlusion
            if (this.backend.getType() == BackendType.OPENGL) {
                // GL path — depth-test-based occlusion cull. Rasterizes each
                // section's AABB against MC's depth buffer with color/depth
                // masks off; raster.frag writes visibilityData for sections
                // whose AABBs survive depth test (with optional
                // NV_representative_fragment_test for perf).
                if (this.cullProgram != 0) org.lwjgl.opengl.GL20C.glUseProgram(this.cullProgram);
                if (Capabilities.INSTANCE.repFragTest) {
                    glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
                }
                glBindVertexArray(RenderBackendFactory.get().getStaticVAO());
                // SceneUniform is an SSBO now (see bindings.glsl).
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, this.uniform.id());
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getMetadataBuffer().id());
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.visibilityBuffer.id());
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, viewport.indirectLookupBuffer.id());
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id());
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
                glEnable(GL_DEPTH_TEST);
                glColorMask(false, false, false, false);
                glDepthMask(false);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_COMMAND_BARRIER_BIT);
                glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_BYTE, 6*4);
                glDepthMask(true);
                glColorMask(true, true, true, true);
                glDisable(GL_DEPTH_TEST);
                if (Capabilities.INSTANCE.repFragTest) {
                    glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
                }
            } else {
                // Non-GL path (Metal today) — compute stub that skips
                // occlusion and marks every frustum-visible section as
                // visible-this-frame + visible-last-frame. Slower than real
                // depth occlusion but functionally correct; the real cull
                // depends on cross-context MC-depth access which is part of
                // chunk 6's IGpuRenderTarget work.
                try (var encoder = this.backend.beginComputePass()) {
                    encoder.setPipeline(this.forceAllVisiblePipeline);
                    encoder.setBuffer(0, this.uniform, 0);
                    encoder.setBuffer(2, viewport.visibilityBuffer, 0);
                    encoder.setBuffer(3, viewport.indirectLookupBuffer, 0);
                    encoder.barrier(ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT,
                                    ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT);
                    // Reuses prep's dispatch sizing — cmdGenDispatchX/Y/Z at
                    // offset 0 of drawCountCallBuffer holds ceil(sectionCount/128),
                    // matching this shader's local_size_x=128.
                    encoder.dispatchIndirect(viewport.drawCountCallBuffer, 0);
                    encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
                }
            }
        }
        if (computeSerialize) this.backend.submit(); // serialize: cull/visibility complete before commandGen


        {//Generate the commands
            this.distanceCountBuffer.zeroRange(0, 1024*4);
            // M12 chunk 3: commandGen migrated to ComputeEncoder. SceneUniform
            // is now an SSBO (see bindings.glsl), so binding 0 flows through
            // setBuffer just like the other SSBOs. Read count comes from
            // drawCountCallBuffer at offset 0 via dispatchIndirect.
            if (RenderStatistics.enabled) {
                this.statisticsBuffer.zero();
            }
            try (var encoder = this.backend.beginComputePass()) {
                encoder.setPipeline(this.commandGenPipeline);
                encoder.setBuffer(0, this.uniform, 0);
                encoder.setBuffer(1, viewport.drawCallBuffer, 0);
                encoder.setBuffer(2, viewport.drawCountCallBuffer, 0);
                encoder.setBuffer(3, this.geometryManager.getMetadataBuffer(), 0);
                encoder.setBuffer(4, viewport.visibilityBuffer, 0);
                encoder.setBuffer(5, viewport.indirectLookupBuffer, 0);
                encoder.setBuffer(6, viewport.positionScratchBuffer, 0);
                encoder.setBuffer(7, this.distanceCountBuffer, 0);
                if (RenderStatistics.enabled) {
                    encoder.setBuffer(STATISTICS_BUFFER_BINDING, this.statisticsBuffer, 0);
                }
                encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
                encoder.dispatchIndirect(viewport.drawCountCallBuffer, 0);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT,
                                ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT);
            }

            if (RenderStatistics.enabled) {
                DownloadStream.INSTANCE.download(this.statisticsBuffer, down->{
                    final int LAYERS = WorldEngine.MAX_LOD_LAYER+1;
                    for (int i = 0; i < LAYERS; i++) {
                        RenderStatistics.visibleSections[i] = MemoryUtil.memGetInt(down.address+i*4L);
                    }

                    for (int i = 0; i < LAYERS; i++) {
                        RenderStatistics.quadCount[i] = MemoryUtil.memGetInt(down.address+LAYERS*4L+i*4L);
                    }
                });
            }
        }
        if (computeSerialize) this.backend.submit(); // serialize: commandGen (draw commands) complete

        {//Do translucency sorting
            // M12 chunk 1: prefixSum migrated to ComputeEncoder. Runs on every
            // backend (GL lowers to glUseProgram + glBindBufferBase +
            // glDispatchCompute; Metal opens an MTLComputeCommandEncoder). The
            // previous raw-GL pattern no-opped on Metal because
            // mdicProgramId(prefixSumPipeline) returns 0.
            try (var encoder = this.backend.beginComputePass()) {
                encoder.setPipeline(this.prefixSumPipeline);
                encoder.setBuffer(0, this.distanceCountBuffer, 0);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
                encoder.dispatch(1, 1, 1);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER, ComputeEncoder.BARRIER_SHADER);
            }

            // M12 chunk 4: translucentGen migrated to ComputeEncoder. SceneUniform
            // is bound as an SSBO at binding 0 (post-flip in chunk 3); the
            // dispatch count comes from drawCountCallBuffer at offset 0 via
            // dispatchIndirect — the same buffer doubles as the indirect arg
            // and as one of the shader's SSBO inputs at binding 2 (an unusual
            // but pre-existing read-then-dispatch pattern).
            try (var encoder = this.backend.beginComputePass()) {
                encoder.setPipeline(this.translucentGenPipeline);
                encoder.setBuffer(0, this.uniform, 0);
                encoder.setBuffer(1, viewport.drawCallBuffer, 0);
                encoder.setBuffer(2, viewport.drawCountCallBuffer, 0);
                encoder.setBuffer(3, this.geometryManager.getMetadataBuffer(), 0);
                encoder.setBuffer(4, viewport.indirectLookupBuffer, 0);
                encoder.setBuffer(5, this.distanceCountBuffer, 0);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT,
                                ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT);
                encoder.dispatchIndirect(viewport.drawCountCallBuffer, 0);
                encoder.barrier(ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT,
                                ComputeEncoder.BARRIER_SHADER | ComputeEncoder.BARRIER_INDIRECT);
            }
        }

    }

    @Override
    public void renderTemporal(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        //Render temporal
        this.renderTerrain(viewport, TEMPORAL_OFFSET*5*4, 4*5, Math.min(this.geometryManager.getSectionCount(), 100_000));
    }

    private int readDrawCount(int bufferId, long offsetBytes) {
        var tmp = MemoryUtil.memAllocInt(1);
        glBindBuffer(GL_COPY_READ_BUFFER, bufferId);
        glGetBufferSubData(GL_COPY_READ_BUFFER, offsetBytes, tmp);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        int count = tmp.get(0);
        MemoryUtil.memFree(tmp);
        return Math.max(count, 0);
    }

    @Override
    public void addDebug(List<String> lines) {
        super.addDebug(lines);
        //lines.add("SC/GS: " + this.geometryManager.getSectionCount() + "/" + (this.geometryManager.getGeometryUsed()/(1024*1024)));//section count/geometry size (MB)
    }

    @Override
    public MDICViewport createViewport() {
        return new MDICViewport(this.geometryManager.getMaxSectionCount());
    }

    @Override
    public void free() {
        this.uniform.free();
        this.distanceCountBuffer.free();
        if (this.translucentTerrainShader != null) this.translucentTerrainShader.free();
        if (this.terrainShader != null) this.terrainShader.free();
        if (this.translucentTerrainPipeline != null) this.translucentTerrainPipeline.close();
        if (this.terrainPipeline != null) this.terrainPipeline.close();
        this.commandGenPipeline.close();
        this.cullPipeline.close();
        this.forceAllVisiblePipeline.close();
        this.prepPipeline.close();
        this.translucentGenPipeline.close();
        this.prefixSumPipeline.close();
        this.statisticsBuffer.free();
        if (this.boundDepthSampler != null) this.boundDepthSampler.close();
    }
}
