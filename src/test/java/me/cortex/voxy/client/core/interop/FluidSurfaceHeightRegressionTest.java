package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.metal.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/**
 * The production Metal terrain vertex stage must place coarse fluid tops and fluid wall tops at the
 * physical surface carried by quad bits 42..45 (blocks of non-fluid space above the surface in the
 * coarse cell), so LOD rings and the vanilla boundary meet at one water height.
 */
public final class FluidSurfaceHeightRegressionTest {
    private static final int INSET = 7; // water's baked 6-bit top indentation (7/64 block)
    private static final int WALL_ROWS = 256;

    private static MetalBuffer buffer(TerrainFixture scope, MetalRenderBackend backend, int size) {
        var buffer = scope.own((MetalBuffer) backend.createBuffer(size), MetalBuffer::free); buffer.zero(); return buffer;
    }

    public static void main(String[] args) throws Exception {
        int failures = 0, cases = 0;
        try (var context = new TestGlContext(); var resources = new TerrainFixture()) {
            var backend = resources.own(new MetalRenderBackend(), MetalRenderBackend::shutdown);
            var scene = buffer(resources, backend, 1024); var quad = buffer(resources, backend, 8);
            var model = buffer(resources, backend, 64); var color = buffer(resources, backend, 64);
            var position = buffer(resources, backend, 16); var draw = buffer(resources, backend, 16);
            var indices = buffer(resources, backend, 12);
            var depthRead = buffer(resources, backend, 8 * 8 * 4);
            var wallRead = buffer(resources, backend, 4 * WALL_ROWS * 4);
            TerrainFixture.indices(indices.getContentsPtr());
            var target = resources.own(backend.createTexture().store(GL_RGBA8, 1, 8, 8), IGpuTexture::free);
            var depth = resources.own(backend.createTexture().store(GL_DEPTH_COMPONENT32F, 1, 8, 8), IGpuTexture::free);
            var wallTarget = resources.own(backend.createTexture().store(GL_RGBA8, 1, 4, WALL_ROWS), IGpuTexture::free);
            var wallDepth = resources.own(backend.createTexture().store(GL_DEPTH_COMPONENT32F, 1, 4, WALL_ROWS), IGpuTexture::free);
            var production = TerrainFixture.pipeline(false);
            var descriptor = new GraphicsPipelineDesc(production.vertexGlsl,
                    "#version 460\nlayout(location=0) out vec4 outColor;void main(){outColor=vec4(1);}",
                    production.defines, null, null, null, null, new int[]{GL_RGBA8}, production.vertexLayout, production.state, "Fluid surface heights");
            // Actual fluid + translucent model; full top and north faces, water's top indentation.
            MemoryUtil.memPutInt(model.getContentsPtr() + 4, 0xf0f0 | (INSET << 16));
            MemoryUtil.memPutInt(model.getContentsPtr() + 8, 0xf0f0);
            MemoryUtil.memPutInt(model.getContentsPtr() + 24, 256 | 4);
            MemoryUtil.memPutInt(model.getContentsPtr() + 28, -1);
            try (var pipeline = backend.createGraphicsPipeline(descriptor)) {
                for (int lod = 0; lod <= 4; lod++) for (int gap = 0; gap < (1 << lod); gap++) {
                    cases++;
                    float scale = 1 << lod;
                    float expectedTop = scale - gap - INSET / 64f;
                    MemoryUtil.memPutInt(position.getContentsPtr(), lod << 28);

                    // Top plane depth, looking straight down.
                    MemoryUtil.memPutLong(quad.getContentsPtr(), 1L | (255L << 55) | ((long) gap << 42));
                    var eye = new Vector3f(scale * .5f, scale + 2, scale * .5f);
                    var top = new Matrix4f().ortho(-scale * .75f, scale * .75f, -scale * .75f, scale * .75f, .1f, 100, true)
                            .lookAt(eye, new Vector3f(scale * .5f, 0, scale * .5f), new Vector3f(0, 0, -1));
                    top.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr(), 16));
                    eye.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr() + 80, 3));
                    try (var encoder = backend.beginRenderPass(RenderPassDesc.builder(8, 8).clearColor(target, 0, 0, 0, 0).clearDepth(depth, 1).build())) {
                        encoder.setPipeline(pipeline); encoder.setViewport(0, 0, 8, 8, 0, 1);
                        encoder.setBuffer(0, scene, 0); encoder.setBuffer(1, quad, 0); encoder.setBuffer(3, model, 0);
                        encoder.setBuffer(4, color, 0); encoder.setBuffer(5, position, 0); encoder.setBuffer(6, draw, 0);
                        encoder.bindIndexBuffer(indices, 0, RenderEncoder.INDEX_TYPE_UINT16);
                        encoder.drawIndexed(RenderEncoder.PRIMITIVE_TRIANGLES, 6, 1, 0, 0, 0);
                    }
                    backend.copyTextureToBuffer(depth, depthRead, 8, 8); backend.submit();
                    float actual = MemoryUtil.memGetFloat(depthRead.getContentsPtr() + (4 * 8 + 4) * 4);
                    float expected = top.transformPosition(new Vector3f(scale * .5f, expectedTop, scale * .5f)).z;
                    if (Math.abs(actual - expected) > 1e-5f) {
                        failures++;
                        System.err.println("FAIL: top plane lod=" + lod + " gap=" + gap + " depth=" + actual + " expected=" + expected);
                    }

                    // North wall, looking along +Z: the covered rows give the wall's top edge.
                    MemoryUtil.memPutLong(quad.getContentsPtr(), 2L | (255L << 55) | ((long) gap << 42));
                    var wallEye = new Vector3f(scale * .5f, 0, -10);
                    var wall = new Matrix4f().ortho(-scale * .5f, scale * .5f, 0, scale, .1f, 100, true)
                            .lookAt(wallEye, new Vector3f(scale * .5f, 0, 0), new Vector3f(0, 1, 0));
                    wall.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr(), 16));
                    wallEye.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr() + 80, 3));
                    try (var encoder = backend.beginRenderPass(RenderPassDesc.builder(4, WALL_ROWS).clearColor(wallTarget, 0, 0, 0, 0).clearDepth(wallDepth, 1).build())) {
                        encoder.setPipeline(pipeline); encoder.setViewport(0, 0, 4, WALL_ROWS, 0, 1);
                        encoder.setBuffer(0, scene, 0); encoder.setBuffer(1, quad, 0); encoder.setBuffer(3, model, 0);
                        encoder.setBuffer(4, color, 0); encoder.setBuffer(5, position, 0); encoder.setBuffer(6, draw, 0);
                        encoder.bindIndexBuffer(indices, 0, RenderEncoder.INDEX_TYPE_UINT16);
                        encoder.drawIndexed(RenderEncoder.PRIMITIVE_TRIANGLES, 6, 1, 0, 0, 0);
                    }
                    backend.copyTextureToBuffer(wallTarget, wallRead, 4, WALL_ROWS); backend.submit();
                    int rows = 0;
                    for (int row = 0; row < WALL_ROWS; row++)
                        if (MemoryUtil.memGetByte(wallRead.getContentsPtr() + (row * 4L + 1) * 4 + 3) != 0) rows++;
                    float wallTop = rows * scale / WALL_ROWS;
                    if (Math.abs(wallTop - expectedTop) > 1.5f * scale / WALL_ROWS) {
                        failures++;
                        System.err.println("FAIL: wall top lod=" + lod + " gap=" + gap + " top=" + wallTop + " expected=" + expectedTop);
                    }
                }
            }
        }
        if (failures != 0) { System.err.println(failures + " fluid surface height regression(s) failed"); System.exit(1); }
        System.out.println("PASS: " + cases + " production fluid tops and walls match source surfaces at LOD 0-4");
    }
}
