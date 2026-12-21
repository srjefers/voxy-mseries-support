package me.cortex.voxy.client.core;

import com.mojang.blaze3d.opengl.GlConst;
import com.mojang.blaze3d.opengl.GlStateManager;
import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.ViewportSelector;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.section.IUsesMeshlets;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;

import java.util.Arrays;
import java.util.List;

import static org.lwjgl.opengl.GL11.GL_VIEWPORT;
import static org.lwjgl.opengl.GL11.glGetIntegerv;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_BINDING;

public class VoxyRenderSystem {
    //Upstream 27f82dda doubled the render-distance tracker's processing budget (20 -> 40 top-level node
    // add/removes per rendered frame — setCenterAndProcess runs in renderOpaque; upstream gives no
    // rationale). The fork applies it only together with the
    // 19-bit request ids (6a691211) so the faster ring cannot exhaust the request space.
    // VOXY_RD_PROCESS_RATE=20 restores pre-sync.
    private static final int RD_PROCESS_RATE = parseRdRate();
    private static int parseRdRate() {
        int r = 40;
        String v = System.getenv("VOXY_RD_PROCESS_RATE");
        if (v != null && !v.isBlank()) { try { r = Math.max(1, Integer.parseInt(v.trim())); } catch (NumberFormatException ignored) {} }
        Logger.info("[Voxy-SYNC] render-distance process rate: " + r + "/frame (upstream 27f82dda; VOXY_RD_PROCESS_RATE=20 restores pre-sync)");
        return r;
    }
    private final WorldEngine worldIn;


    private final ModelBakerySubsystem modelService;
    private final RenderGenerationService renderGen;
    private final IGeometryData geometryData;
    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;


    private final RenderDistanceTracker renderDistanceTracker;
    public final ChunkBoundRenderer chunkBoundRenderer;

    private final ViewportSelector<?> viewportSelector;

    private final AbstractRenderPipeline pipeline;

    /** Diagnostic frame counter for the Metal LOD-ring log in {@link #renderOpaque}. */
    private int metalRingDiagFrame;

    // Bakery warmup burst (2026-07-03, Metal branch only). Root cause of the
    // "gigantic untextured LOD blocks for minutes after world join": mesh
    // builds throw IdNotYetComputedException for any unbaked block (the
    // 2026-05-25 log showed >1M throws vs 54k sections), the mesh queue
    // saturates past HierarchicalOcclusionTraverser's 4000-task request
    // throttle, and the bakery drains the whole backlog at ~5 bakes/tick
    // under the steady-state 0.9 ms budget. While the bake backlog is large
    // the frame is startup-degraded anyway, so spend real frame time
    // draining it: full burst above BAKE_BURST_HIGH pending bakes, half
    // burst above BAKE_BURST_LOW, steady 0.9 ms once warm.
    // VOXY_BAKE_WARMUP_MS tunes the burst budget in ms (default 8;
    // 0 disables the burst entirely — the pre-2026-07 behaviour).
    private static final long BAKE_BUDGET_STEADY_NS = 900_000L;
    private static final long BAKE_WARMUP_NS = parseBakeWarmupNs();
    // 2026-07-03 tier retune from the first BSL session: backlog peaked at 68
    // (full tier at 256 never engaged) and then hovered at 29-31 — just under
    // the old LOW=32 release — leaving a ~30-bake tail draining at 0.9 ms for
    // the whole session. Full burst from 128, and hold the burst until the
    // backlog is basically empty (8).
    private static final int BAKE_BURST_HIGH = 128;
    private static final int BAKE_BURST_LOW = 8;
    private boolean bakeWarmupActive;
    private int bakeWarmupTransitions;

    private static long parseBakeWarmupNs() {
        String v = System.getenv("VOXY_BAKE_WARMUP_MS");
        if (v == null || v.isBlank()) return 8_000_000L;
        try {
            return (long) (Float.parseFloat(v.trim()) * 1_000_000L);
        } catch (NumberFormatException e) {
            return 8_000_000L;
        }
    }

    private long computeBakeBudgetNs() {
        if (BAKE_WARMUP_NS <= 0) return BAKE_BUDGET_STEADY_NS;
        int backlog = this.modelService.getProcessingCount();
        long budget = BAKE_BUDGET_STEADY_NS;
        if (backlog > BAKE_BURST_HIGH) {
            budget = Math.max(BAKE_BUDGET_STEADY_NS, BAKE_WARMUP_NS);
        } else if (backlog > BAKE_BURST_LOW) {
            budget = Math.max(BAKE_BUDGET_STEADY_NS, BAKE_WARMUP_NS / 2);
        }
        boolean active = budget > BAKE_BUDGET_STEADY_NS;
        if (active != this.bakeWarmupActive) {
            this.bakeWarmupActive = active;
            // The low release threshold makes engage/release flap frame-to-
            // frame while bakes trickle in; log the first few transitions
            // (the interesting ones at world join) then sample.
            this.bakeWarmupTransitions++;
            if (this.bakeWarmupTransitions <= 4 || (this.bakeWarmupTransitions % 200) == 0) {
                me.cortex.voxy.common.Logger.info("[Metal-BAKE] warmup burst "
                        + (active ? ("ENGAGED (backlog=" + backlog + ", budget=" + (budget / 1_000_000L) + "ms)")
                                  : ("released (backlog=" + backlog + ", back to 0.9ms)"))
                        + " [transition " + this.bakeWarmupTransitions + "]");
            }
        }
        return budget;
    }

    /**
     * Iris pack-inject state the renderer (and its pipeline) was constructed
     * with. NormalRenderPipeline bakes {@code useEnvFog} from this at
     * construction (it's a compile-time shader define), so a pack
     * enable/disable at runtime needs a full renderer recreation — the same
     * shutdownRenderer()/createRenderer() path Sodium's
     * REQUIRES_RENDERER_RELOAD config flag (e.g. the env-fog toggle) drives.
     * {@link #renderOpaque} watches for the flip on Metal.
     */
    private final boolean constructedIrisGbufferInject;
    /** One-shot guard so the reload is scheduled exactly once per flip. */
    private boolean irisReloadScheduled;

    /** Accessor exposed for the Metal compositing mixin so it can read the IOSurface bridge. */
    public AbstractRenderPipeline getPipeline() {
        return this.pipeline;
    }

    private static AbstractSectionRenderer.Factory<?,? extends IGeometryData> getRenderBackendFactory() {
        //TODO: need todo a thing where selects optimal section render based on if supports the pipeline and geometry data type
        return MDICSectionRenderer.FACTORY;
    }

    public VoxyRenderSystem(WorldEngine world, ServiceManager sm) {
        //Keep the world loaded, NOTE: this is done FIRST, to keep and ensure that even if the rest of loading takes more
        // than timeout, we keep the world acquired
        world.acquireRef();
        Logger.info("Creating Voxy render system");

        System.gc();

        if (Minecraft.getInstance().options.renderDistance().get()<3) {//upstream 0033da2a: the configured value, not the server-clamped effective one
            String msg = "Voxy: Having a vanilla render distance of 2 can cause rare culling near the edge of your screen issues, please use 3 or more";
            Logger.warn(msg);
            Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal(msg), false);//upstream b281d934
        }

        this.constructedIrisGbufferInject = IrisUtil.irisGbufferInjectMode();

        // 2026-07-03 (Metal): migrate sub_division_size drift. The FPS-based
        // autoBalanceSubDivSize loop (call site commented out below in
        // renderOpaque) used to RAISE this value up to 256 whenever FPS<55
        // and persist it via VoxyConfig.save() — but nothing ever lowers it
        // again. A drifted value (user config had 229.18) makes LOD leaves
        // stop subdividing at a huge screen footprint: 16-block voxels at
        // only ~2000 blocks = the "gigantic shapeless distant blocks"
        // report. Values above 128 can only come from that disabled loop
        // (the config UI stays well below it), so reset them to the
        // default 64. Metal-only guard keeps GL behaviour untouched.
        if (me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getType()
                != me.cortex.voxy.client.core.gpu.BackendType.OPENGL
                && VoxyConfig.CONFIG.subDivisionSize > 128f) {
            Logger.warn("[Metal] sub_division_size drifted to " + VoxyConfig.CONFIG.subDivisionSize
                    + " (residue of the disabled FPS auto-balancer) — resetting to 64 for full LOD detail");
            VoxyConfig.CONFIG.subDivisionSize = 64f;
            VoxyConfig.CONFIG.save();
        }

        //Fking HATE EVERYTHING AAAAAAAAAAAAAAAA
        int[] oldBufferBindings = new int[10];
        for (int i = 0; i < oldBufferBindings.length; i++) {
            oldBufferBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        }

        //A11 (fork): every component built below registers its release here, so a constructor
        // failure (e.g. a pack whose Voxy pipeline cannot be created, GL_OUT_OF_MEMORY on the geometry
        // buffer) frees what was already built instead of leaking it. Without this a failed build kept
        // the ~4 GB geometry arena, the model atlas, 'Async Node Manager' + 'Model factory processor'
        // threads and the HOT buffers alive, and MixinLevelRenderer then built a second renderer on top
        // (Iris disabled). VOXY_CTOR_FAILURE_CLEANUP=0 restores the leak for A/B.
        final java.util.ArrayDeque<Runnable> partialCleanup = new java.util.ArrayDeque<>();
        try {
            //wait for opengl to be finished, this should hopefully ensure all memory allocations are free
            glFinish();
            glFinish();

            this.worldIn = world;

            long geometryCapacity = getGeometryBufferSize();
            var backendFactory = getRenderBackendFactory();

            {
                this.modelService = new ModelBakerySubsystem(world.getMapper());
                {var c = this.modelService; partialCleanup.push(c::shutdown);}
                this.renderGen = new RenderGenerationService(world, this.modelService, sm, IUsesMeshlets.class.isAssignableFrom(backendFactory.clz()));
                {var c = this.renderGen; partialCleanup.push(c::shutdown);}

                this.geometryData = new BasicSectionGeometryData(1 << 20, geometryCapacity);
                {var c = this.geometryData; partialCleanup.push(c::free);}

                this.nodeManager = new AsyncNodeManager(1 << 21, this.geometryData, this.renderGen);
                {var c = this.nodeManager; partialCleanup.push(c::stop);}
                this.nodeCleaner = new NodeCleaner(this.nodeManager);
                {var c = this.nodeCleaner; partialCleanup.push(c::free);}
                this.traversal = new HierarchicalOcclusionTraverser(this.nodeManager, this.nodeCleaner, this.renderGen);
                {var c = this.traversal; partialCleanup.push(c::free);}

                world.setDirtyCallback(this.nodeManager::worldEvent);
                partialCleanup.push(() -> world.setDirtyCallback(null));

                Arrays.stream(world.getMapper().getBiomeEntries()).forEach(this.modelService::addBiome);
                world.getMapper().setBiomeCallback(this.modelService::addBiome);
                partialCleanup.push(() -> world.getMapper().setBiomeCallback(null));

                this.nodeManager.start();
            }
            //Test trigger for the A11 cleanup (diagnostic, remove once verified): the first construction of the
            // process fails here, after the worker threads started. Use it with a shader pack active: the level
            // renderer then disables Iris and builds the renderer again (without a pack the exception crashes).
            if ("1".equals(System.getenv("VOXY_CTOR_FAIL_ONCE")) && CTOR_FAIL_ONCE_FIRED.compareAndSet(false, true)) {
                throw new RuntimeException("VOXY_CTOR_FAIL_ONCE: simulated renderer construction failure");
            }

            this.pipeline = RenderPipelineFactory.createPipeline(this.nodeManager, this.nodeCleaner, this.traversal, this::frexStillHasWork);
            {var c = this.pipeline; partialCleanup.push(c::free);}
            this.pipeline.setupExtraModelBakeryData(this.modelService);//Configure the model service
            var sectionRenderer = backendFactory.create(this.pipeline, this.modelService.getStore(), this.geometryData);
            this.pipeline.setSectionRenderer(sectionRenderer);
            this.viewportSelector = new ViewportSelector<>(sectionRenderer::createViewport);
            {var c = this.viewportSelector; partialCleanup.push(c::free);}

            {
                int minSec = Minecraft.getInstance().level.getMinSectionY() >> 5;
                int maxSec = (Minecraft.getInstance().level.getMaxSectionY() - 1) >> 5;

                //Do some very cheeky stuff for MiB
                if (VoxyCommon.IS_MINE_IN_ABYSS) {//TODO: make this somehow configurable
                    minSec = -8;
                    maxSec = 7;
                }

                this.renderDistanceTracker = new RenderDistanceTracker(RD_PROCESS_RATE,//upstream 27f82dda: 40 (was 20); VOXY_RD_PROCESS_RATE tunes
                        minSec,
                        maxSec,
                        this.nodeManager::addTopLevel,
                        this.nodeManager::removeTopLevel);

                this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);
            }

            this.chunkBoundRenderer = new ChunkBoundRenderer(this.pipeline);

            Logger.info("Voxy render system created with " + geometryCapacity + " geometry capacity, using pipeline '" + this.pipeline.getClass().getSimpleName() + "' with renderer '" + sectionRenderer.getClass().getSimpleName() + "'");
        } catch (RuntimeException | Error e) {//fork: an Error (e.g. OutOfMemoryError) also releases the world and the partial build
            if (!"0".equals(System.getenv("VOXY_CTOR_FAILURE_CLEANUP"))) {
                Logger.error("Voxy render system construction failed, releasing " + partialCleanup.size() + " partially built components", e);
                while (!partialCleanup.isEmpty()) {//newest first, like a stack unwind
                    try {
                        partialCleanup.pop().run();
                    } catch (Throwable t) {
                        Logger.error("Error releasing a partially built renderer component", t);
                    }
                }
            }
            world.releaseRef();//If something goes wrong, we must release the world first
            throw e;
        }

        for (int i = 0; i < oldBufferBindings.length; i++) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, oldBufferBindings[i]);
        }

        for (int i = 0; i < 12; i++) {
            GlStateManager._activeTexture(GlConst.GL_TEXTURE0+i);
            GlStateManager._bindTexture(0);
            glBindSampler(i, 0);
        }
    }


    /**
     * Temporal smoothing of the captured fog. MC's eye-in-fluid test is a
     * binary per-frame flip (no hysteresis), so bobbing across the water
     * surface alternates the captured FogParameters between water-fog (dark,
     * env end ~24-96) and air-fog (light, env end ~render distance) every
     * frame. Voxy paints the ENTIRE far field from this one record (bridge
     * clear + LOD fog mix), so the raw flip strobes the whole horizon.
     * Exponentially lerp all components toward the current value (~200 ms
     * time constant) so a crossing becomes a brief fade instead.
     * VOXY_FOG_SMOOTH_MS overrides the time constant; 0 disables.
     */
    private static final float FOG_SMOOTH_MS = parseFogSmoothMs();
    private static float parseFogSmoothMs() {
        String v = System.getenv("VOXY_FOG_SMOOTH_MS");
        if (v == null || v.isBlank()) return 200.0f;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            return 200.0f;
        }
    }
    private FogParameters smoothedFog;
    private long lastFogSmoothNs;
    private boolean fogClassWater;
    private int fogClassStreak;
    private long fogClassStreakStartNs;
    private static boolean loggedViewportLeak;
    private static boolean loggedZeroViewport;
    private static final java.util.concurrent.atomic.AtomicBoolean CTOR_FAIL_ONCE_FIRED = new java.util.concurrent.atomic.AtomicBoolean();

    /** Metal-only kill switch: VOXY_LOD_ZOOM_REFINE=1 restores the upstream
     *  refine-on-zoom behaviour (spyglass demands finer LOD levels → ~3s
     *  pop-in) instead of the zoom-invariant minSSS compensation. */
    private static final boolean ZOOM_REFINE_ENABLED =
            "1".equals(System.getenv("VOXY_LOD_ZOOM_REFINE"));
    /** Number of LOD levels a zoom is allowed to refine (each level is 4x
     *  projected area / 2x linear). The compensation divides zoomComp by
     *  4^N before engaging, so the traversal only sees the zoom EXCESS
     *  beyond the budget. VOXY_LOD_ZOOM_REFINE_LEVELS tunes (default 2);
     *  0 restores full zoom invariance (effComp = zoomComp). */
    private static final int ZOOM_REFINE_LEVELS = parseZoomRefineLevels();
    private static final float ZOOM_REFINE_BUDGET_AREA =
            (float) Math.pow(4.0, ZOOM_REFINE_LEVELS);
    private static boolean zoomCompEngaged;

    /** Round-27 FOV-stability latch (see setupViewport): true while the frame's
     *  projection is FOV-unstable (scope lerp) or zoom compensation is engaged.
     *  Consumers pause hole-filling work for these frames. Volatile: read from
     *  the render thread only, but keep publication safe for diagnostics. */
    public static volatile boolean FOV_HOLD_ACTIVE;
    private static final boolean FOV_HOLD_ENABLED =
            !"0".equals(System.getenv("VOXY_VX_FOV_HOLD"));
    private static float lastFrameM00;

    private static int parseZoomRefineLevels() {
        String v = System.getenv("VOXY_LOD_ZOOM_REFINE_LEVELS");
        if (v == null || v.isBlank()) return 2;
        try {
            return Math.max(0, Integer.parseInt(v.trim()));
        } catch (NumberFormatException e) {
            return 2;
        }
    }

    /**
     * Submersion-type fog records (water/lava/powder-snow/blindness) carry a
     * short environmental end; atmospheric fog is hundreds of blocks. The
     * class of the RAW captured record tracks MC's binary eye-in-fluid
     * verdict without querying the camera.
     */
    private static boolean isSubmersionClassFog(FogParameters p) {
        return p.environmentalEnd() < 128.0f;
    }

    private FogParameters smoothFogParameters(FogParameters target) {
        if (FOG_SMOOTH_MS <= 0 || target == null) return target;
        long now = System.nanoTime();
        if (this.smoothedFog == null) {
            this.smoothedFog = target;
            this.lastFogSmoothNs = now;
            this.fogClassWater = isSubmersionClassFog(target);
            this.fogClassStreak = 0;
            return target;
        }
        // ASYMMETRIC DEBOUNCED SNAP on fog-class change. MC's eye-in-fluid
        // verdict is binary per frame and OSCILLATES while swimming at the
        // surface (flowing-water fractional fluid heights + swim bob), with
        // run lengths of 100-300 ms — long enough to defeat a symmetric
        // 4-frame filter (each bob produced two full-screen snaps). The
        // failure modes are asymmetric, so the filter is too:
        //  - AIR→WATER (densify) adopts after 2 agreeing frames — murk hides
        //    everything, divers get instant response, and a spurious densify
        //    is visually harmless.
        //  - WATER→AIR (thin/REVEAL) adopts only after 400 ms of consecutive
        //    air verdicts — bobbing never thins the fog, so the far field
        //    stays murky and stable through any splash pattern; a real
        //    surfacing pays 0.4 s of lingering haze.
        // While a flip is pending, hold the DISTANCE fields stable and keep
        // lerping the colour toward the target (no colour strobe either).
        boolean targetClass = isSubmersionClassFog(target);
        if (targetClass != this.fogClassWater) {
            if (this.fogClassStreak == 0) {
                this.fogClassStreakStartNs = now;
            }
            this.fogClassStreak++;
            boolean adopt = targetClass
                    ? this.fogClassStreak >= 2
                    : (now - this.fogClassStreakStartNs) >= 400_000_000L;
            if (adopt) {
                this.fogClassWater = targetClass;
                this.fogClassStreak = 0;
                this.smoothedFog = target;
                this.lastFogSmoothNs = now;
                return target;
            }
            float dtHold = (now - this.lastFogSmoothNs) / 1.0e9f;
            this.lastFogSmoothNs = now;
            float kHold = 1.0f - (float) Math.exp(-dtHold / (FOG_SMOOTH_MS / 1000.0f));
            FogParameters h = this.smoothedFog;
            this.smoothedFog = new FogParameters(
                    h.red()   + (target.red()   - h.red())   * kHold,
                    h.green() + (target.green() - h.green()) * kHold,
                    h.blue()  + (target.blue()  - h.blue())  * kHold,
                    h.alpha() + (target.alpha() - h.alpha()) * kHold,
                    h.environmentalStart(), h.environmentalEnd(),
                    h.renderStart(), h.renderEnd());
            return this.smoothedFog;
        }
        this.fogClassStreak = 0;
        float dt = (now - this.lastFogSmoothNs) / 1.0e9f;
        this.lastFogSmoothNs = now;
        // Colour uses the full time constant (kills the eye-crossing colour
        // strobe); the DISTANCE fields use a fast constant (<=250 ms) so fog
        // density tracks promptly within a fog type (e.g. waterVision ramp) —
        // slow distance smoothing dilutes underwater murk and reveals the far
        // field that vanilla hides.
        float kCol = 1.0f - (float) Math.exp(-dt / (FOG_SMOOTH_MS / 1000.0f));
        float kDist = 1.0f - (float) Math.exp(-dt / (Math.min(FOG_SMOOTH_MS, 250.0f) / 1000.0f));
        FogParameters p = this.smoothedFog;
        this.smoothedFog = new FogParameters(
                p.red()   + (target.red()   - p.red())   * kCol,
                p.green() + (target.green() - p.green()) * kCol,
                p.blue()  + (target.blue()  - p.blue())  * kCol,
                p.alpha() + (target.alpha() - p.alpha()) * kCol,
                p.environmentalStart() + (target.environmentalStart() - p.environmentalStart()) * kDist,
                p.environmentalEnd()   + (target.environmentalEnd()   - p.environmentalEnd())   * kDist,
                p.renderStart() + (target.renderStart() - p.renderStart()) * kDist,
                p.renderEnd()   + (target.renderEnd()   - p.renderEnd())   * kDist);
        return this.smoothedFog;
    }

    public Viewport<?> setupViewport(ChunkRenderMatrices matrices, FogParameters fogParameters, double cameraX, double cameraY, double cameraZ) {
        var viewport = this.getViewport();
        if (viewport == null) {
            return null;
        }
        fogParameters = this.smoothFogParameters(fogParameters);

        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (((int)Math.floor(cameraX)>>4)+512)>>10;
            cameraX -= sector<<14;//10+4
            cameraY += (16+(256-32-sector*30))*16;
        }

        //cameraY += 100;
        var projection = computeProjectionMat(matrices.projection());//RenderSystem.getProjectionMatrix();
        //var projection = ShadowMatrices.createOrthoMatrix(160, -16*300, 16*300);
        //var projection = new Matrix4f(matrices.projection());

        int[] dims = new int[4];
        glGetIntegerv(GL_VIEWPORT, dims);

        int width = dims[2];
        int height = dims[3];
        if (me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getType()
                != me.cortex.voxy.client.core.gpu.BackendType.OPENGL) {
            // GL_VIEWPORT is NOT trustworthy here: MC re-renders the 16x16
            // lightmap every game tick and blaze3d's createRenderPass sets the
            // GL viewport eagerly without restoring; above water the fullscreen
            // sky pass resets it before Sodium's terrain hook, but UNDERWATER
            // Sodium skips the sky pass — so GL_VIEWPORT reads 16x16 on every
            // tick frame (~20 Hz). That inflated minSSS 6400x (the octree walk
            // stopped at the top level: renderList collapsed to ~16) and
            // reallocated the IOSurface bridge to 16x16 (broken blit) — the
            // underwater strobe. MC's main RT is the authoritative frame size
            // (same source the compositor uses).
            var rt = Minecraft.getInstance().getMainRenderTarget();
            if (rt != null && rt.width > 0 && rt.height > 0) {
                if ((width != rt.width || height != rt.height) && !loggedViewportLeak) {
                    loggedViewportLeak = true;
                    Logger.warn("[Metal-VIEWPORT] GL_VIEWPORT " + width + "x" + height
                            + " != mainRT " + rt.width + "x" + rt.height
                            + " (leaked pass viewport; using mainRT size)");
                }
                width = rt.width;
                height = rt.height;
            }
        }

        {//Apply render scaling factor
            var factor = this.pipeline.getRenderScalingFactor();
            if (factor != null) {
                width = (int) (width*factor[0]);
                height = (int) (height*factor[1]);
            }
        }
        if (width <= 0 || height <= 0) {//upstream 1952d3df: a 0x0 viewport (minimised window, Iris resize) must not reach the frame
            if (!loggedZeroViewport) {//fork: once per transition (upstream logs every frame; Logger.error also posts to chat)
                loggedZeroViewport = true;
                Logger.error("Viewport width or height was zero, skipping Voxy frames until it is valid again");
            }
            return null;
        }
        loggedZeroViewport = false;

        viewport.zoomCompensation = 1.0f;
        if (!ZOOM_REFINE_ENABLED
                && me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getType()
                        != me.cortex.voxy.client.core.gpu.BackendType.OPENGL) {
            // The projection's FOV includes spyglass zoom (getFov(..., true) in
            // makeProjectionMatrix) but the HOT traversal's minSSS is uploaded
            // FOV-independent — zooming inflates every node's screenspace area
            // ~170x, so the walk demands 3-4 finer LOD levels that each need a
            // request→build→upload round trip (~3s of pop-in). Scale minSSS by
            // the projected-AREA zoom factor instead so the already-built level
            // stays selected. The REQUEST/cull frustum keeps the zoomed planes.
            float m00 = projection.m00();
            float m11 = projection.m11();
            float baseFov = Minecraft.getInstance().options.fov().get();
            float baseM11 = 1.0f / (float) Math.tan(Math.toRadians(baseFov) * 0.5);
            float aspect = m00 != 0.0f ? Math.abs(m11 / m00) : 0.0f;
            float baseM00 = aspect > 0.0f ? baseM11 / aspect : 0.0f;
            float zoomComp = (baseM00 != 0.0f && baseM11 != 0.0f)
                    ? (m00 / baseM00) * (m11 / baseM11)
                    : 1.0f;
            if (!Float.isFinite(zoomComp)) {
                zoomComp = 1.0f;
            }
            zoomComp = Math.min(400.0f, Math.max(1.0f, zoomComp));
            // Continuous refine budget instead of the old binary >16x engage:
            // divide out 4^N of the zoom area so the traversal refines exactly
            // N LOD levels (2^N linear) under the scope and the compensation
            // absorbs the rest. Full compensation was EXACT (projected-area
            // metric), so the scope showed the unzoomed level magnified ~13x —
            // giant amorphous blocks. The max(1,·) floor also structurally
            // neutralizes the world-join transient (zoomComp~4.1 on the first
            // frame with no spyglass → effComp=1 for N>=1) that the old 16x
            // threshold existed to guard against.
            float effComp = Math.min(400.0f,
                    Math.max(1.0f, zoomComp / ZOOM_REFINE_BUDGET_AREA));
            viewport.zoomCompensation = effComp;
            boolean engaged = effComp > 1.0f;
            if (engaged != zoomCompEngaged) {
                zoomCompEngaged = engaged;
                if (engaged) {
                    Logger.info("[Metal-LODTEST] LOD zoom compensation ON (zoomComp="
                            + zoomComp + ", refine budget N=" + ZOOM_REFINE_LEVELS
                            + " levels, effComp=" + effComp + "): minSSS scaled by the"
                            + " EXCESS projected-area zoom so the scope refines exactly"
                            + " N levels finer; VOXY_LOD_ZOOM_REFINE_LEVELS tunes N,"
                            + " VOXY_LOD_ZOOM_REFINE=1 restores full refine-on-zoom");
                } else {
                    Logger.info("[Metal-LODTEST] LOD zoom compensation off (zoomComp="
                            + zoomComp + " within the " + ZOOM_REFINE_LEVELS
                            + "-level refine budget; effComp=1)");
                }
            }
        }

        // 2026-07-17 round-27 FOV-stability latch (VOXY_VX_FOV_HOLD=0 reverts)
        // + [Metal-FRUSTUM-DELTA] probe. Root chain (bytecode-verified trace):
        // a spyglass scope (or any FOV transition — the 0.5/tick fovModifier
        // lerp) engages the zoom compensation, HOT re-selects finer LOD levels
        // whose sections are NOT yet built, the mid-distance opaque LOD floor
        // goes missing for the build round-trip, and missing-opaque +
        // present-trans-depth is exactly the abyss-fill trigger — its synthetic
        // dark seabed (or, with the fill off, the raw hole) paints the dark
        // section-shaped panes over mid-distance ocean until the zoom settles.
        // The latch marks the frame FOV-unstable while m00 moves >1%/frame or
        // the compensation is engaged; consumers (abyss fill + seafloor dim in
        // VxContractInjector, the HOT request boost) pause for those frames —
        // fail-open, render MVP untouched (the scope still draws zoomed).
        {
            float m00Now = projection.m00();
            boolean unstable = false;
            if (lastFrameM00 != 0.0f && m00Now != 0.0f) {
                float rel = Math.abs(m00Now - lastFrameM00) / Math.abs(lastFrameM00);
                unstable = rel > 0.01f;
            }
            boolean hold = FOV_HOLD_ENABLED
                    && (unstable || viewport.zoomCompensation > 1.0f);
            if (hold != FOV_HOLD_ACTIVE) {
                Logger.info("[Metal-FRUSTUM-DELTA] fov " + (hold ? "UNSTABLE" : "stable")
                        + " (m00 " + lastFrameM00 + " -> " + m00Now
                        + ", zoomComp=" + viewport.zoomCompensation + ")"
                        + (hold ? " — abyss fill / seafloor dim / request boost PAUSED"
                                + " (VOXY_VX_FOV_HOLD=0 reverts)" : ""));
            }
            FOV_HOLD_ACTIVE = hold;
            lastFrameM00 = m00Now;
        }

        viewport
                .setVanillaProjection(matrices.projection())
                .setProjection(projection)
                .setModelView(new Matrix4f(matrices.modelView()))
                .setCamera(cameraX, cameraY, cameraZ)
                .setScreenSize(width, height)
                .setFogParameters(fogParameters)
                .update();

        if (VoxyClient.getOcclusionDebugState()==0) {
            viewport.frameId++;
        }

        return viewport;
    }

    public void renderOpaque(Viewport<?> viewport) {
        if (viewport == null) {
            return;
        }
        if (viewport.width <= 0 || viewport.height <= 0) {//upstream d4acdaf1/1952d3df: only render on a valid viewport
            return;//logged once by setupViewport's guard (the GL Iris path reuses a viewport that was valid when built)
        }
        me.cortex.voxy.client.core.rendering.util.AtlasMirror.beginFrame();
        this.renderGen.setCamera(viewport.cameraX, viewport.cameraZ);

        if (me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getType()
                != me.cortex.voxy.client.core.gpu.BackendType.OPENGL) {
            // Iris pack toggled since construction? The pipeline's env-fog
            // define (and the inject mode it pairs with) is baked at
            // construction, so recreate the renderer through the same
            // shutdown/create path the config screen's renderer-reload flag
            // uses. Deferred via execute(): the task runs on the render
            // thread BETWEEN frames — tearing this renderer down from inside
            // its own renderOpaque would free GPU objects mid-render.
            if (!this.irisReloadScheduled
                    && IrisUtil.irisGbufferInjectMode() != this.constructedIrisGbufferInject) {
                this.irisReloadScheduled = true;
                Logger.info("Iris pack state changed (gbufferInject "
                        + this.constructedIrisGbufferInject + " -> "
                        + IrisUtil.irisGbufferInjectMode()
                        + ") — scheduling Voxy renderer reload to rebake fog/inject mode");
                Minecraft.getInstance().execute(() -> {
                    if (Minecraft.getInstance().levelRenderer instanceof IGetVoxyRenderSystem holder
                            && holder.getVoxyRenderSystem() == this) {
                        holder.shutdownRenderer();
                        holder.createRenderer();
                    }
                });
            }
            // Metal path — skip all the GL state save/restore. Drive the
            // chunk-bound depth mask + the pipeline's Metal render. The
            // compositing mixin runs separately at renderLevel RETURN.
            this.pipeline.preSetup(viewport);
            // M13 chunk 3 — mirror the GL chunk-bound gate below (~:430):
            // rasterize the loaded-chunk AABB depth mask into
            // viewport.depthBoundingBuffer so quads.frag's depth-bound test
            // discards LOD fragments inside MC's loaded-chunk volume (the
            // LOD↔terrain ring fix + second line of defense for underwater
            // X-ray). Must run BEFORE runPipeline so the LOD pass samples
            // this frame's mask.
            if ((!VoxyClient.disableSodiumChunkRender()) && !IrisUtil.irisShadowActive()) {
                this.chunkBoundRenderer.renderMetal(viewport,
                        me.cortex.voxy.client.core.gpu.RenderBackendFactory.get());
            } else {
                this.chunkBoundRenderer.clearMetal(viewport);
            }
            this.pipeline.runPipeline(viewport, 0, viewport.width, viewport.height);

            // M13 chunk 2 follow-up: drive the per-frame dynamic-runtime
            // block on Metal too. Without these, the section tree never
            // advances with the player — `setCenterAndProcess` is what
            // adds/removes top-level LOD nodes as the player moves
            // (more than CHECK_DISTANCE_BLOCKS = 128), loading their
            // subtrees from LMDB into AsyncNodeManager. Without it, the
            // initial nodes are the ONLY LOD that ever renders, so the
            // distant horizon disappears once the player walks out of
            // the spawn ring. `UploadStream.tick` commits the geometry
            // upload buffer copies to the GPU and rotates fenced frames.
            // M13 chunk 1 follow-up: `modelService.tick` runs on Metal
            // too now. The bakery's resources are all raw GL bound to
            // MC's GL context (which is always current on the render
            // thread regardless of Voxy's backend) and the CPU readback
            // path in GlViewCapture works on Apple's GL 4.1 cap. Without
            // this tick the bakery queue stalls at 1 invocation and
            // every mesher call throws IdNotYetComputedException →
            // no LOD geometry ever materializes.
            UploadStream.INSTANCE.tick();
            boolean processedThisFrame = this.renderDistanceTracker.setCenterAndProcess(
                    viewport.cameraX, viewport.cameraZ);
            while (processedThisFrame && VoxyClient.isFrexActive()) {
                processedThisFrame = this.renderDistanceTracker.setCenterAndProcess(
                        viewport.cameraX, viewport.cameraZ);
            }
            // 2026-07-03: adaptive budget — burst through the startup bake
            // backlog instead of the flat 0.9 ms (see computeBakeBudgetNs).
            do { this.modelService.tick(this.computeBakeBudgetNs()); } while (VoxyClient.isFrexActive() && !this.modelService.areQueuesEmpty());
            // Diagnostic: log every ~10s (600 frames) whether the LOD ring is
            // still adding/removing cells. After the ring converges this
            // should mostly read `processedThisFrame=false` until the player
            // moves >128 blocks.
            this.metalRingDiagFrame++;
            if (this.metalRingDiagFrame % 600 == 1) {
                me.cortex.voxy.common.Logger.info(String.format(
                        "[Metal-RING f=%d] processedThisFrame=%s  cam=(%.0f, %.0f)  cfgRD=%d",
                        this.metalRingDiagFrame, processedThisFrame,
                        viewport.cameraX, viewport.cameraZ,
                        me.cortex.voxy.client.config.VoxyConfig.CONFIG.sectionRenderDistance));
            }
            return;
        }

        TimingStatistics.resetSamplers();

        long startTime = System.nanoTime();
        TimingStatistics.all.start();
        GPUTiming.INSTANCE.marker();//Start marker
        TimingStatistics.main.start();

        //TODO: optimize
        int[] oldBufferBindings = new int[10];
        for (int i = 0; i < oldBufferBindings.length; i++) {
            oldBufferBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        }


        int oldFB = GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int boundFB = oldFB;

        int[] dims = new int[4];
        glGetIntegerv(GL_VIEWPORT, dims);

        glViewport(0,0, viewport.width, viewport.height);

        //var target = DefaultTerrainRenderPasses.CUTOUT.getTarget();
        //boundFB = ((net.minecraft.client.texture.GlTexture) target.getColorAttachment()).getOrCreateFramebuffer(((GlBackend) RenderSystem.getDevice()).getFramebufferManager(), target.getDepthAttachment());
        if (boundFB == 0) {
            throw new IllegalStateException("Cannot use the default framebuffer as cannot source from it");
        }

        //this.autoBalanceSubDivSize();

        this.pipeline.preSetup(viewport);

        TimingStatistics.E.start();
        if ((!VoxyClient.disableSodiumChunkRender())&&!IrisUtil.irisShadowActive()) {
            this.chunkBoundRenderer.render(viewport);
        } else {
            viewport.depthBoundingBuffer.clear(0);
        }
        TimingStatistics.E.stop();


        //The entire rendering pipeline (excluding the chunkbound thing)
        this.pipeline.runPipeline(viewport, boundFB, dims[2], dims[3]);


        TimingStatistics.main.stop();
        TimingStatistics.postDynamic.start();

        PrintfDebugUtil.tick();

        //As much dynamic runtime stuff here
        {
            //Tick upload stream (this is ok to do here as upload ticking is just memory management)
            UploadStream.INSTANCE.tick();

            while (this.renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ) && VoxyClient.isFrexActive());//While FF is active, run until everything is processed
            TimingStatistics.H.start();
            //Done here as is allows less gl state resetup
            do { this.modelService.tick(900_000); } while (VoxyClient.isFrexActive() && !this.modelService.areQueuesEmpty());
            TimingStatistics.H.stop();
        }
        GPUTiming.INSTANCE.marker();
        TimingStatistics.postDynamic.stop();

        GPUTiming.INSTANCE.tick();

        glBindFramebuffer(GlConst.GL_FRAMEBUFFER, oldFB);
        glViewport(dims[0], dims[1], dims[2], dims[3]);

        {//Reset state manager stuffs
            glUseProgram(0);
            glEnable(GL_DEPTH_TEST);

            GlStateManager._glBindVertexArray(0);//Clear binding

            GlStateManager._activeTexture(GlConst.GL_TEXTURE1);
            for (int i = 0; i < 12; i++) {
                GlStateManager._activeTexture(GlConst.GL_TEXTURE0+i);
                GlStateManager._bindTexture(0);
                glBindSampler(i, 0);
            }

            IrisUtil.clearIrisSamplers();//Thanks iris (sigh)

            //TODO: should/needto actually restore all of these, not just clear them
            //Clear all the bindings
            for (int i = 0; i < oldBufferBindings.length; i++) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, oldBufferBindings[i]);
            }

            //((SodiumShader) Iris.getPipelineManager().getPipelineNullable().getSodiumPrograms().getProgram(DefaultTerrainRenderPasses.CUTOUT).getInterface()).setupState(DefaultTerrainRenderPasses.CUTOUT, fogParameters);
        }

        TimingStatistics.all.stop();

        //TimingStatistics.I.start();
        //glFlush();
        //TimingStatistics.I.stop();

        /*
        TimingStatistics.F.start();
        this.postProcessing.setup(viewport.width, viewport.height, boundFB);
        TimingStatistics.F.stop();

        this.renderer.renderFarAwayOpaque(viewport, this.chunkBoundRenderer.getDepthBoundTexture());


        TimingStatistics.F.start();
        //Compute the SSAO of the rendered terrain, TODO: fix it breaking depth or breaking _something_ am not sure what
        this.postProcessing.computeSSAO(viewport.MVP);
        TimingStatistics.F.stop();

        TimingStatistics.G.start();
        //We can render the translucent directly after as it is the furthest translucent objects
        this.renderer.renderFarAwayTranslucent(viewport, this.chunkBoundRenderer.getDepthBoundTexture());
        TimingStatistics.G.stop();


        TimingStatistics.F.start();
        this.postProcessing.renderPost(viewport, matrices.projection(), boundFB);
        TimingStatistics.F.stop();
         */
    }



    private void autoBalanceSubDivSize() {
        //only increase quality while there are very few mesh queues, this stops,
        // e.g. while flying and is rendering alot of low quality chunks
        boolean canDecreaseSize = this.renderGen.getTaskCount() < 300;
        int MIN_FPS = 55;
        int MAX_FPS = 65;
        float INCREASE_PER_SECOND = 60;
        float DECREASE_PER_SECOND = 30;
        //Auto fps targeting
        if (Minecraft.getInstance().getFps() < MIN_FPS) {
            VoxyConfig.CONFIG.subDivisionSize = Math.min(VoxyConfig.CONFIG.subDivisionSize + INCREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), 256);
        }

        if (MAX_FPS < Minecraft.getInstance().getFps() && canDecreaseSize) {
            VoxyConfig.CONFIG.subDivisionSize = Math.max(VoxyConfig.CONFIG.subDivisionSize - DECREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), 28);
        }
    }

    private static Matrix4f makeProjectionMatrix(float near, float far) {
        //TODO: use the existing projection matrix use mulLocal by the inverse of the projection and then mulLocal our projection

        var projection = new Matrix4f();
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;//tickCounter.getTickDelta(true);

        float fov = gameRenderer.getFov(gameRenderer.getMainCamera(), client.getDeltaTracker().getGameTimeDeltaPartialTick(true), true);

        projection.setPerspective(fov * 0.01745329238474369f,
                (float) client.getWindow().getWidth() / (float)client.getWindow().getHeight(),
                near, far);
        return projection;
    }

    //TODO: Make a reverse z buffer
    private static Matrix4f computeProjectionMat(Matrix4fc base) {
        //THis is a wild and insane problem to have
        // at short render distances the vanilla terrain doesnt end up covering the 16f near plane voxy uses
        // meaning that it explodes (due to near plane clipping).. _badly_ with the rastered culling being wrong in rare cases for the immediate
        // sections rendered after the vanilla render distance
        float nearVoxy = Minecraft.getInstance().gameRenderer.getRenderDistance()<=32.0f?8f:16f;
        nearVoxy = VoxyClient.disableSodiumChunkRender()?0.1f:nearVoxy;

        return base.mulLocal(
                makeProjectionMatrix(0.05f, Minecraft.getInstance().gameRenderer.getDepthFar()).invert(),
                new Matrix4f()
        ).mulLocal(makeProjectionMatrix(nearVoxy, 16*3000));
    }

    private boolean frexStillHasWork() {
        if (!VoxyClient.isFrexActive()) {
            return false;
        }
        //If frex is running we must tick everything to ensure correctness
        UploadStream.INSTANCE.tick();
        //Done here as is allows less gl state resetup
        this.modelService.tick(100_000_000);
        GL11.glFinish();
        return this.nodeManager.hasWork() || this.renderGen.getTaskCount()!=0 || !this.modelService.areQueuesEmpty();
    }

    public void setRenderDistance(int renderDistance) {
        this.renderDistanceTracker.setRenderDistance(renderDistance);
    }

    public Viewport<?> getViewport() {
        if (IrisUtil.irisShadowActive()) {
            return null;
        }
        return this.viewportSelector.getViewport();
    }





    public void addDebugInfo(List<String> debug) {
        var backend = me.cortex.voxy.client.core.gpu.RenderBackendFactory.get();
        debug.add("Buf/Tex [#/Mb]: [" + backend.getBufferCount() + "/" + (backend.getBufferTotalSize()/1_000_000) + "],[" + backend.getTextureCount() + "/" + (backend.getTextureEstimatedTotalSize()/1_000_000)+"]");
        {
            this.modelService.addDebugData(debug);
            this.renderGen.addDebugData(debug);
            this.nodeManager.addDebug(debug);
            this.pipeline.addDebug(debug);
        }
        {
            TimingStatistics.update();
            debug.add("Voxy frame runtime (millis): " + TimingStatistics.dynamic.pVal() + ", " + TimingStatistics.main.pVal()+ ", " + TimingStatistics.postDynamic.pVal()+ ", " + TimingStatistics.all.pVal());
            debug.add("Extra time: " + TimingStatistics.A.pVal() + ", " + TimingStatistics.B.pVal() + ", " + TimingStatistics.C.pVal() + ", " + TimingStatistics.D.pVal());
            debug.add("Extra 2 time: " + TimingStatistics.E.pVal() + ", " + TimingStatistics.F.pVal() + ", " + TimingStatistics.G.pVal() + ", " + TimingStatistics.H.pVal() + ", " + TimingStatistics.I.pVal());
        }
        PrintfDebugUtil.addToOut(debug);
    }

    public void shutdown() {
        try {
            this.shutdown0();
        } catch (Throwable t) {
            //Fork: an Error (or anything escaping the per-step catches) must not skip the world release, or
            // VoxyInstance.shutdown spins forever on isWorldUsed.
            Logger.error("Error during render shutdown, releasing the world anyway", t);
            if (!this.worldReleased) {
                this.worldReleased = true;
                this.worldIn.releaseRef();
            }
            throw t;
        }
    }

    private boolean worldReleased;

    private static final boolean SHUTDOWN_PER_STEP = !"0".equals(System.getenv("VOXY_SHUTDOWN_PER_STEP"));

    private static void shutdownStep(String what, Runnable step) {
        try {
            step.run();
        } catch (Throwable t) {
            Logger.error("Error shutting down renderer component: " + what, t);
        }
    }

    private void shutdown0() {
        Logger.info("Flushing download stream");
        try {//fork: a throwing callback (dead node-manager worker) must not abort the teardown that follows
            DownloadStream.INSTANCE.flushWaitClear();
        } catch (Exception e) {
            Logger.error("Error flushing download stream", e);
            //leftover frames would run stale callbacks against this (dead) renderer, possibly in the next session
            try { DownloadStream.INSTANCE.waitDiscard(); } catch (Exception e2) { Logger.error("Error discarding download stream", e2); }
        }
        // World-rejoin fix: UploadStream is a process-lifetime singleton but
        // its queued copies target the world-lifetime buffers freed below.
        // Un-flushed session-N entries used to execute on session-N+1's first
        // commit against freed Metal handles (native use-after-free — prime
        // suspect for the white/untextured LODs on rejoin). Drain here while
        // every target is still alive; VOXY_UPLOAD_FLUSH_FIX=0 reverts.
        if (!"0".equals(System.getenv("VOXY_UPLOAD_FLUSH_FIX"))) {
            try {
                Logger.info("Flushing upload stream");
                me.cortex.voxy.client.core.rendering.util.UploadStream.INSTANCE.flushWaitClear();
            } catch (Exception e) {
                Logger.error("Error flushing upload stream", e);
            }
        }
        Logger.info("Shutting down rendering");
        if (!SHUTDOWN_PER_STEP) {
            try {
                //Cleanup callbacks
                this.worldIn.setDirtyCallback(null);
                this.worldIn.getMapper().setBiomeCallback(null);
                this.worldIn.getMapper().setStateCallback(null);

                this.nodeManager.stop();

                this.modelService.shutdown();
                this.renderGen.shutdown();
                this.traversal.free();
                this.nodeCleaner.free();

                this.geometryData.free();
                this.chunkBoundRenderer.free();

                this.viewportSelector.free();
            } catch (Exception e) {Logger.error("Error shutting down renderer components", e);}
        } else {
            //Fork: one guarded step per component, same order. A throw in one step used to skip the rest:
            // a failed nodeManager.stop() left the 'Model factory processor' thread running and the mesh
            // service registered, which then made the instance's thread pool refuse to shut down.
            // Identical to the block above when nothing throws. VOXY_SHUTDOWN_PER_STEP=0 restores it.
            shutdownStep("world callbacks", () -> {
                this.worldIn.setDirtyCallback(null);
                this.worldIn.getMapper().setBiomeCallback(null);
                this.worldIn.getMapper().setStateCallback(null);
            });
            //Lambdas, not method references: a method reference dereferences the field before the step's
            // try, so a null component would throw past the guard.
            shutdownStep("node manager", () -> this.nodeManager.stop());
            shutdownStep("model service", () -> this.modelService.shutdown());
            shutdownStep("render generation service", () -> this.renderGen.shutdown());
            shutdownStep("traversal", () -> this.traversal.free());
            shutdownStep("node cleaner", () -> this.nodeCleaner.free());
            shutdownStep("geometry data", () -> this.geometryData.free());
            shutdownStep("chunk bound renderer", () -> this.chunkBoundRenderer.free());
            shutdownStep("viewport selector", () -> this.viewportSelector.free());
        }
        Logger.info("Shutting down render pipeline");
        try {this.pipeline.free();} catch (Exception e){Logger.error("Error releasing render pipeline", e);}

        // The vx resolve pass caches its build in STATICS that outlive this
        // instance (GL programs compiled against ONE Iris pipeline generation +
        // a native UBO scratch sized for that generation's uniform layout).
        // Iris recreates its pipeline on every world rejoin, so free the stale
        // build here — on the render thread with the GL context current — and
        // let the next contract frame rebuild against the live pipeline. The
        // per-frame identity check in MetalVxResolvePass covers recreations
        // that don't pass through this shutdown (shader option toggles). No-op
        // on the GL backend (nothing is ever built there) and under
        // VOXY_VX_RESOLVE_REBUILD=0.
        try {
            me.cortex.voxy.client.core.util.MetalVxResolvePass.reset();
        } catch (Exception e) {
            Logger.error("Error resetting vx resolve pass", e);
        }
        // 2026-09-25 memory audit: two more process-lifetime statics outlived
        // the session on the Metal + pack path — the vx depth side-channel
        // (2 x D32F fbw*fbh textures + FBOs/programs; destroy() had no caller)
        // and the compositor's GL rect textures / FBO that pin the last
        // session's IOSurfaces at the title screen (plus any aux entry a bridge
        // close missed). Both are no-ops on the GL backend (never created).
        // VOXY_GL_SESSION_RELEASE=0 keeps the old behaviour for A/B.
        if (!"0".equals(System.getenv("VOXY_GL_SESSION_RELEASE"))) {
            try {
                me.cortex.voxy.client.core.util.VxIrisSideChannel.destroy();
            } catch (Exception e) {
                Logger.error("Error destroying vx side-channel", e);
            }
            try {
                me.cortex.voxy.client.core.interop.IOSurfaceBridgeCompositor.releaseSession();
            } catch (Exception e) {
                Logger.error("Error releasing compositor GL objects", e);
            }
        }



        Logger.info("Flushing download stream");
        try {//fork: a throwing callback (dead node-manager worker) must not abort the teardown that follows
            DownloadStream.INSTANCE.flushWaitClear();
        } catch (Exception e) {
            Logger.error("Error flushing download stream", e);
            //leftover frames would run stale callbacks against this (dead) renderer, possibly in the next session
            try { DownloadStream.INSTANCE.waitDiscard(); } catch (Exception e2) { Logger.error("Error discarding download stream", e2); }
        }
        // Anything queued into the upload stream DURING the teardown above
        // targets buffers that may already be freed — drop those entries
        // WITHOUT executing them (see UploadStream.discardClear).
        if (!"0".equals(System.getenv("VOXY_UPLOAD_FLUSH_FIX"))) {
            try {
                me.cortex.voxy.client.core.rendering.util.UploadStream.INSTANCE.discardClear();
            } catch (Exception e) {
                Logger.error("Error discarding upload stream", e);
            }
        }

        //Release hold on the world
        this.worldReleased = true;
        this.worldIn.releaseRef();
        Logger.info("Render shutdown completed");
    }

    private static long getGeometryBufferSize() {
        // M9 transitional: on Mac with Metal/Vulkan backend, Apple's frozen GL 4.1
        // doesn't expose GL_MAX_SHADER_STORAGE_BLOCK_SIZE, so Capabilities.INSTANCE.ssboMaxSize
        // is 0 — the bit-magic computation below produces -1024, which is invalid
        // and BasicSectionGeometryData rejects it (must be %8==0). Use the
        // backend-agnostic getter when GL capabilities aren't available.
        long ssboMaxSize = Capabilities.INSTANCE.ssboMaxSize;
        if (ssboMaxSize <= 0) {
            ssboMaxSize = me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getMaxSSBOSize();
        }
        if (ssboMaxSize <= 0) {
            // Final fallback: a sane 1GB default. Caller may further clamp by
            // available GPU memory below.
            ssboMaxSize = 1L << 30;
        }
        long geometryCapacity = Math.min((1L<<(64-Long.numberOfLeadingZeros(ssboMaxSize-1)))<<1, 1L<<32)-1024/*(1L<<32)-1024*/;
        if (Capabilities.INSTANCE.isIntel) {
            geometryCapacity = Math.max(geometryCapacity, 1L<<30);//intel moment, force min 1gb
        }

        //Limit to available dedicated memory if possible
        if (Capabilities.INSTANCE.canQueryGpuMemory) {
            //512mb less than avalible,
            long limit = Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - (long)(1.5*1024*1024*1024);//1.5gb vram buffer
            // Give a minimum of 512 mb requirement
            limit = Math.max(512*1024*1024, limit);

            geometryCapacity = Math.min(geometryCapacity, limit);
        }
        //Fork (Metal, unified memory): the arena is a Shared MTLBuffer, and the first command buffer that
        // binds it makes the WHOLE length resident and wired (probe: +4096 MB footprint on first bind),
        // while a heavily explored session peaked at ~440 MB of geometry. The VRAM clamp above only exists
        // for NVIDIA GL, so every Apple Silicon Mac paid the full 4 GB. Scale the cap with physical RAM:
        // RAM/16, clamped to 1..4 GB (16 GB -> 1 GB, 48 GB -> 3 GB, 64 GB+ -> 4 GB). NodeCleaner evicts
        // when less than 256 MB is left, and on Metal the upload loop defers a section that has no
        // contiguous block (AsyncNodeManager fit gate) instead of throwing 'Geometry OOM', so a smaller
        // arena costs far-LOD detail, not a crash.
        // -Dvoxy.geometryBufferSizeOverrideMB still wins; VOXY_METAL_ARENA_RAM_SCALE=0 restores 4 GB.
        boolean metal = me.cortex.voxy.client.core.gpu.RenderBackendFactory.get().getType()
                != me.cortex.voxy.client.core.gpu.BackendType.OPENGL;
        String arenaSource = null;
        long ram = -1;
        if (metal) {
            if ("0".equals(System.getenv("VOXY_METAL_ARENA_RAM_SCALE"))) {
                arenaSource = "VOXY_METAL_ARENA_RAM_SCALE=0, not RAM-scaled";
            } else {
                ram = physicalMemoryBytes();
                if (ram > 0) {
                    long cap = Math.min(Math.max(ram / 16, 1L << 30), 1L << 32);
                    cap = (cap & ~((1L << 28) - 1)) - 1024;//256 MiB steps, same -1 KiB shape as the default
                    if (cap < geometryCapacity) {
                        geometryCapacity = cap;
                    }
                    arenaSource = "RAM/16 clamped to 1-4 GB";
                } else {
                    arenaSource = "physical RAM unknown, not RAM-scaled";
                }
            }
        }
        //geometryCapacity = 1<<28;
        //geometryCapacity = 1<<30;//1GB test
        var override = System.getProperty("voxy.geometryBufferSizeOverrideMB", "");
        if (!override.isEmpty()) {
            geometryCapacity = Long.parseLong(override)*1024L*1024L;
            arenaSource = "-Dvoxy.geometryBufferSizeOverrideMB";
        }
        if (metal) {
            Logger.info("[Metal-MEM] geometry arena " + ((geometryCapacity + 1024) >> 20) + " MB"
                    + (ram > 0 ? " for " + (ram >> 30) + " GB of unified memory" : "")
                    + " (" + arenaSource + "; the override property wins, VOXY_METAL_ARENA_RAM_SCALE=0 restores 4 GB)");
        }
        return geometryCapacity;
    }

    private static long physicalMemoryBytes() {
        try {
            var os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getTotalMemorySize();
            }
        } catch (Throwable t) {
            Logger.warn("Could not read physical memory size: " + t);
        }
        return -1;
    }

    public WorldEngine getEngine() {
        return this.worldIn;
    }
}
