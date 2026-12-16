package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.metal.*;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL30C.GL_DEPTH_COMPONENT32F;
import static org.mockito.Mockito.*;

/**
 * Shaders-off production pixels: a shaded LOD face whose section uploaded occupancy must darken exactly
 * like vanilla smooth-lighting AO (each occluding side/corner neighbor in the face's front layer adds 0.2
 * darkness at its vertex; both sides occluded imply the corner), interpolated across the face, with the
 * falloff limited to one block in coarse cells. Sections without occupancy stay flat.
 */
public final class LodAmbientOcclusionRegressionTest {
    private static final int SIZE = 16;
    private static final int OCCUPANCY_ELEMENTS = (1024 + 6 * 32) / 2;

    private static MetalBuffer buffer(TerrainFixture scope, MetalRenderBackend backend, int bytes) {
        var result = scope.own((MetalBuffer) backend.createBuffer(bytes), MetalBuffer::free);
        MemoryUtil.memSet(result.getContentsPtr(), 0, bytes); return result;
    }

    private record Scene(String name, int lod, int cellX, int[][] occluders, boolean upload, float sunX, int sky) {
        Scene(String name, int lod, int cellX, int[][] occluders, boolean upload) {
            this(name, lod, cellX, occluders, upload, 0, 15);
        }
    }

    private static boolean has(int[][] occluders, int dx, int dz) {
        for (int[] o : occluders) if (o[0] == dx && o[1] == dz) return true;
        return false;
    }

    /** Independent vanilla model; distances are in blocks from each edge of the coarse cell. */
    private static float expected(Scene scene, float fu, float fv) {
        if (!scene.upload) return 1f;
        float s = 1 << scene.lod;
        float gu = fu * s, hu = (1 - fu) * s, gv = fv * s, hv = (1 - fv) * s;
        boolean xl = has(scene.occluders, -1, 0), xh = has(scene.occluders, 1, 0);
        boolean zl = has(scene.occluders, 0, -1), zh = has(scene.occluders, 0, 1);
        float dark = 0;
        dark += (xl ? r(gu) : 0) + (xh ? r(hu) : 0) + (zl ? r(gv) : 0) + (zh ? r(hv) : 0);
        dark += ((has(scene.occluders, -1, -1) || (xl && zl)) ? r(gu) * r(gv) : 0);
        dark += ((has(scene.occluders, 1, -1) || (xh && zl)) ? r(hu) * r(gv) : 0);
        dark += ((has(scene.occluders, -1, 1) || (xl && zh)) ? r(gu) * r(hv) : 0);
        dark += ((has(scene.occluders, 1, 1) || (xh && zh)) ? r(hu) * r(hv) : 0);
        float shadow = scene.sunX < 0 ? (xl ? r(gu) : 0) : (xh ? r(hu) : 0);
        return (1 - 0.2f * dark) * (1 - 0.2f * shadow * Math.abs(scene.sunX) * scene.sky / 15f);
    }
    private static float r(float blocks) { return Math.max(0, Math.min(1, 1 - blocks)); }

    private static void checkSunCycle() throws ReflectiveOperationException {
        var config = new me.cortex.voxy.client.config.VoxyConfig();
        if (config.directionalLighting) {
            throw new AssertionError("directional lighting must be opt-in");
        }
        var renderer = Class.forName("me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer");
        var sun = renderer.getDeclaredMethod("sunStrength", float.class, float.class);
        sun.setAccessible(true);
        for (float[] sample : new float[][]{{315, 0, 1}, {0, 0, 0}, {45, 0, -1}, {135, 0, 0}, {315, 1, 0}}) {
            float actual = (float) sun.invoke(null, sample[0], sample[1]);
            if (Math.abs(actual - sample[2]) > .001f) throw new AssertionError("sun strength " + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
        me.cortex.voxy.common.Logger.SHUTUP = true;
        int errors = 0, checked = 0;
        try (var context = new TestGlContext(); var minecraft = mockStatic(Minecraft.class); var resources = new TerrainFixture()) {
            var client = mock(Minecraft.class); client.level = mock(net.minecraft.client.multiplayer.ClientLevel.class);
            when(client.level.getShade(any(), anyBoolean())).thenReturn(1f);
            minecraft.when(Minecraft::getInstance).thenReturn(client);
            var backend = resources.own(new MetalRenderBackend(), MetalRenderBackend::shutdown);
            var scene = buffer(resources, backend, 1024);
            var quad = buffer(resources, backend, (1 + OCCUPANCY_ELEMENTS) * 8);
            var model = buffer(resources, backend, 64); var color = buffer(resources, backend, 64);
            var position = buffer(resources, backend, 16); var perDraw = buffer(resources, backend, 16);
            var bounds = buffer(resources, backend, 16 + SIZE * SIZE * 4); var tint = buffer(resources, backend, 2048);
            var indices = buffer(resources, backend, 12); var read = buffer(resources, backend, SIZE * SIZE * 4);
            TerrainFixture.indices(indices.getContentsPtr());
            MemoryUtil.memPutInt(bounds.getContentsPtr(), SIZE);
            for (int f = 0; f < 6; f++) MemoryUtil.memPutInt(model.getContentsPtr() + f * 4, 0xf0f0);
            MemoryUtil.memPutInt(model.getContentsPtr() + 24, 8); // vanilla face-shaded opaque model
            MemoryUtil.memPutInt(model.getContentsPtr() + 28, 0xffffffff);
            long white = MemoryUtil.nmemAllocChecked(4);
            var atlas = resources.own((MetalTexture) backend.createTexture(GL_TEXTURE_2D), MetalTexture::free);
            var lighting = resources.own((MetalTexture) backend.createTexture(GL_TEXTURE_2D), MetalTexture::free);
            try {
                MemoryUtil.memPutInt(white, 0xffffffff);
                atlas.storeUploadable(GL_RGBA8, 1, 1, 1); atlas.uploadSubImage2D(0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, white);
                lighting.storeUploadable(GL_RGBA8, 1, 1, 1); lighting.uploadSubImage2D(0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, white);
            } finally { MemoryUtil.nmemFree(white); }
            var sampler = resources.own(backend.createSampler(SamplerDesc.builder().build()), IGpuSampler::close);
            var target = resources.own(backend.createTexture().store(GL_RGBA8, 1, SIZE, SIZE), IGpuTexture::free);
            var depth = resources.own(backend.createTexture().store(GL_DEPTH_COMPONENT32F, 1, SIZE, SIZE), IGpuTexture::free);
            var descriptor = TerrainFixture.pipeline(true);
            Scene[] scenes = {
                    new Scene("west wall shades afternoon ground", 0, 5, new int[][]{{-1, 0}}, true, -1, 15),
                    new Scene("west wall faces morning light", 0, 5, new int[][]{{-1, 0}}, true, 1, 15),
                    new Scene("east wall in partial sky", 1, 5, new int[][]{{1, 0}}, true, 1, 8),
                    new Scene("no sun underground", 0, 5, new int[][]{{-1, 0}}, true, -1, 0),
                    new Scene("shadow across section edge", 0, 0, new int[][]{{-1, 0}}, true, -.5f, 15),
                    new Scene("open field", 0, 5, new int[0][], true),
                    new Scene("single -x wall", 0, 5, new int[][]{{-1, 0}}, true),
                    new Scene("crease with implied corners", 0, 5, new int[][]{{-1, 0}, {0, -1}, {0, 1}}, true),
                    new Scene("diagonal corner only", 0, 5, new int[][]{{1, 1}}, true),
                    new Scene("wall across the section border", 0, 0, new int[][]{{-1, 0}}, true),
                    new Scene("coarse LOD 2 crease stays one block wide", 2, 5, new int[][]{{-1, 0}, {0, -1}}, true),
                    new Scene("section without occupancy stays flat", 0, 5, new int[][]{{-1, 0}}, false),
            };
            try (var pipeline = backend.createGraphicsPipeline(descriptor)) {
                for (var s : scenes) {
                    int cx = s.cellX, cy = 5, cz = 5;
                    float scale = 1 << s.lod;
                    long occ = quad.getContentsPtr() + 8;
                    MemoryUtil.memSet(occ, 0, OCCUPANCY_ELEMENTS * 8L);
                    for (int[] o : s.occluders) {
                        int ox = cx + o[0], oy = cy + 1, oz = cz + o[1];
                        if (ox < 0) {
                            long w = occ + (1024L + oy) * 4; MemoryUtil.memPutInt(w, MemoryUtil.memGetInt(w) | (1 << oz));
                        } else {
                            long w = occ + ((long) oy * 32 + oz) * 4; MemoryUtil.memPutInt(w, MemoryUtil.memGetInt(w) | (1 << ox));
                        }
                    }
                    MemoryUtil.memPutLong(quad.getContentsPtr(), 1L | ((long) cx << 21) | ((long) cz << 11) | ((long) cy << 16) | ((240L | s.sky) << 55));
                    MemoryUtil.memPutFloat(scene.getContentsPtr() + 148, s.sunX);
                    MemoryUtil.memPutInt(position.getContentsPtr(), s.lod << 28);
                    MemoryUtil.memPutInt(position.getContentsPtr() + 8, s.upload ? 2 : 0); // occupancy element index + 1
                    float centerX = (cx + .5f) * scale, centerZ = (cz + .5f) * scale, top = (cy + 1) * scale;
                    var eye = new Vector3f(centerX, top + 2, centerZ);
                    float half = .5f * scale;
                    var matrix = new Matrix4f().ortho(-half, half, -half, half, .1f, 10f + top, true)
                            .lookAt(eye, new Vector3f(centerX, 0, centerZ), new Vector3f(0, 0, -1));
                    matrix.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr(), 16));
                    eye.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr() + 80, 3));
                    try (var encoder = backend.beginRenderPass(RenderPassDesc.builder(SIZE, SIZE).clearColor(target, 0, 0, 0, 0).clearDepth(depth, 1).build())) {
                        encoder.setPipeline(pipeline); encoder.setViewport(0, 0, SIZE, SIZE, 0, 1);
                        encoder.setBuffer(0, scene, 0); encoder.setBuffer(1, quad, 0); encoder.setBuffer(3, model, 0);
                        encoder.setBuffer(4, color, 0); encoder.setBuffer(5, position, 0); encoder.setBuffer(6, perDraw, 0);
                        encoder.setBuffer(9, bounds, 0); encoder.setBuffer(11, tint, 0);
                        encoder.setTexture(0, atlas); encoder.setSampler(0, sampler); encoder.setTexture(1, lighting); encoder.setSampler(1, sampler);
                        encoder.bindIndexBuffer(indices, 0, RenderEncoder.INDEX_TYPE_UINT16);
                        encoder.drawIndexed(RenderEncoder.PRIMITIVE_TRIANGLES, 6, 1, 0, 0, 0);
                    }
                    backend.copyTextureToBuffer(target, read, SIZE, SIZE); backend.submit();
                    var inverse = matrix.invert(new Matrix4f());
                    int sceneErrors = 0;
                    for (int row = 1; row < SIZE - 1; row++) for (int col = 1; col < SIZE - 1; col++) {
                        float ndcX = (col + .5f) / SIZE * 2 - 1, ndcY = 1 - (row + .5f) / SIZE * 2;
                        var world = inverse.transformProject(new Vector3f(ndcX, ndcY, 0));
                        float fu = world.x / scale - cx, fv = world.z / scale - cz;
                        if (fu < .02f || fu > .98f || fv < .02f || fv > .98f) continue;
                        int expectedValue = Math.round(255 * expected(s, fu, fv));
                        int actual = MemoryUtil.memGetByte(read.getContentsPtr() + (row * SIZE + col) * 4L) & 255;
                        checked++;
                        if (Math.abs(actual - expectedValue) > 3) {
                            if (sceneErrors++ < 3) System.err.println("FAIL: " + s.name + " fu=" + fu + " fv=" + fv + " actual=" + actual + " expected=" + expectedValue);
                        }
                    }
                    errors += sceneErrors;
                    if (sceneErrors == 0) System.out.println("PASS: " + s.name);
                }
            }
        }
        checkSunCycle();
        if (errors != 0) { System.err.println(errors + " ambient occlusion pixel mismatches"); System.exit(1); }
        System.out.println("PASS: " + checked + " shaders-off LOD pixels match vanilla corner ambient occlusion");
    }
}
