package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.metal.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;


import static org.lwjgl.opengl.GL33C.*;

/**
 * Near LOD plants must stand as vanilla-style diagonal crosses, not as the box of four projected side faces
 * the bakery produces, or vanilla flower fields visibly turn into boxes at the render-distance boundary.
 * North/south faces become the (0,0)-(1,1) diagonal, east/west the (1,0)-(0,1) diagonal, each drawn once;
 * plant faces never merge horizontally so every cross stays inside its own cell.
 */
public final class PlantCrossRegressionTest {
    private static final int SIZE = 32;
    private static int failures;

    private static MetalBuffer buffer(TerrainFixture scope, MetalRenderBackend backend, int size) {
        var buffer = scope.own((MetalBuffer) backend.createBuffer(size), MetalBuffer::free); buffer.zero(); return buffer;
    }

    public static void main(String[] args) throws Exception {
        try (var context = new TestGlContext(); var resources = new TerrainFixture()) {
            var backend = resources.own(new MetalRenderBackend(), MetalRenderBackend::shutdown);
            RenderBackendFactory.set(backend);

            // Vertex stage: production opaque program, coverage-only fragment.
            var scene = buffer(resources, backend, 1024); var quad = buffer(resources, backend, 8);
            var model = buffer(resources, backend, 64); var color = buffer(resources, backend, 64);
            var position = buffer(resources, backend, 16); var draw = buffer(resources, backend, 16);
            var indices = buffer(resources, backend, 12); var read = buffer(resources, backend, SIZE * SIZE * 4);
            TerrainFixture.indices(indices.getContentsPtr());
            var target = resources.own(backend.createTexture().store(GL_RGBA8, 1, SIZE, SIZE), IGpuTexture::free);
            var depth = resources.own(backend.createTexture().store(GL_DEPTH_COMPONENT32F, 1, SIZE, SIZE), IGpuTexture::free);
            var production = TerrainFixture.pipeline(true);
            var descriptor = new GraphicsPipelineDesc(production.vertexGlsl,
                    "#version 460\nlayout(location=0) out vec4 outColor;void main(){outColor=vec4(1);}",
                    production.defines, null, null, null, null, new int[]{GL_RGBA8}, production.vertexLayout, production.state, "Plant crosses");
            for (int f = 2; f < 6; f++) MemoryUtil.memPutInt(model.getContentsPtr() + f * 4, 0xf0f0 | (32 << 16)); // projected blade at the cell center
            MemoryUtil.memPutInt(model.getContentsPtr(), -1); MemoryUtil.memPutInt(model.getContentsPtr() + 4, -1);
            MemoryUtil.memPutInt(model.getContentsPtr() + 24, 16 | 8); // cross plant, shaded
            MemoryUtil.memPutInt(model.getContentsPtr() + 28, -1);
            var bounds = buffer(resources, backend, 16 + SIZE * SIZE * 4);
            var tint = buffer(resources, backend, 2048);
            var atlas = resources.own((MetalTexture) backend.createTexture(GL_TEXTURE_2D), MetalTexture::free);
            atlas.storeUploadable(GL_RGBA8, 2, 2, 2);
            var sampler = resources.own(backend.createSampler(SamplerDesc.builder()
                    .mipFilter(SamplerDesc.MipFilter.NEAREST).build()), IGpuSampler::close);
            long pixels = read.getContentsPtr();
            MemoryUtil.memSet(pixels, 255, 16);
            atlas.uploadSubImage2D(0, 0, 0, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE, pixels);

            // The west blade is face-on from -X,-Z. Reverse Z to see the north blade.
            record View(int face, int z, int crop, int alpha, float pixelScale, int expectedWidth) {}
            var views = new View[]{
                    new View(2, -5, 0xf0f0, -1, 0, 0),
                    new View(4, -5, 0xf0f0, -1, 0, 23),
                    new View(2,  5, 0xf0b4, -1, 0, 11), // half-width flower
                    new View(4, -5, 0x73f0, -1, 0, 7),  // five columns, off center
                    new View(4, -5, 0xf0f0, 64, 0, 23), // zoomed, mip zero
                    new View(4, -5, 0xf0f0, 64, .04f, 0), // sparse blade at distance
                    new View(4, -5, 0xf0f0, 192, .04f, 23)
            };
            try (var geometry = backend.createGraphicsPipeline(descriptor);
                 var shaded = backend.createGraphicsPipeline(production)) {
                for (var view : views) {
                    var pipeline = view.alpha < 0 ? geometry : shaded;
                    MemoryUtil.memPutInt(pixels, (view.alpha << 24) | 0xffffff);
                    atlas.uploadSubImage2D(1, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                    var eye = new Vector3f(.5f - 5, .5f, .5f + view.z);
                    var matrix = new Matrix4f().ortho(-1, 1, -1, 1, .1f, 20, true)
                            .lookAt(eye, new Vector3f(.5f), new Vector3f(0, 1, 0));
                    matrix.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr(), 16));
                    eye.get(MemoryUtil.memFloatBuffer(scene.getContentsPtr() + 80, 3));
                    MemoryUtil.memPutFloat(scene.getContentsPtr() + 128, view.pixelScale);
                    MemoryUtil.memPutInt(model.getContentsPtr() + view.face * 4, view.crop | (32 << 16) | (1 << 22));
                    MemoryUtil.memPutLong(quad.getContentsPtr(), view.face | (255L << 55));
                    try (var encoder = backend.beginRenderPass(RenderPassDesc.builder(SIZE, SIZE).clearColor(target, 0, 0, 0, 0).clearDepth(depth, 1).build())) {
                        encoder.setPipeline(pipeline); encoder.setViewport(0, 0, SIZE, SIZE, 0, 1);
                        encoder.setBuffer(0, scene, 0); encoder.setBuffer(1, quad, 0); encoder.setBuffer(3, model, 0);
                        encoder.setBuffer(4, color, 0); encoder.setBuffer(5, position, 0); encoder.setBuffer(6, draw, 0);
                        encoder.setBuffer(9, bounds, 0); encoder.setBuffer(11, tint, 0);
                        encoder.setTexture(0, atlas); encoder.setSampler(0, sampler);
                        encoder.setTexture(1, atlas); encoder.setSampler(1, sampler);
                        encoder.bindIndexBuffer(indices, 0, RenderEncoder.INDEX_TYPE_UINT16);
                        encoder.drawIndexed(RenderEncoder.PRIMITIVE_TRIANGLES, 6, 1, 0, 0, 0);
                    }
                    backend.copyTextureToBuffer(target, read, SIZE, SIZE); backend.submit();
                    int covered = 0;
                    for (int p = 0; p < SIZE * SIZE; p++) {
                        if (MemoryUtil.memGetByte(pixels + p * 4L + 3) != 0) covered++;
                    }
                    // Unit height spans 16 rows. Allow one column for raster rounding.
                    int expected = view.expectedWidth * SIZE / 2;
                    if (Math.abs(covered - expected) > (expected == 0 ? 0 : SIZE / 2)) {
                        failures++;
                        System.err.println("FAIL " + view + " pixels=" + covered + " expected=" + expected);
                    } else System.out.println("PASS " + view + " pixels=" + covered);
                }
            }
        }
        if (failures != 0) System.exit(1);
    }
}
