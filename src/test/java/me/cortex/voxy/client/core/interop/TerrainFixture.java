package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.tools.ShaderCompilerSmokeTest;
import org.lwjgl.system.MemoryUtil;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** Reuse the upstream smoke test's live no-pack shader settings and import expansion. */
final class TerrainFixture implements AutoCloseable {
    private final Deque<Runnable> releases = new ArrayDeque<>();
    <T> T own(T value, Consumer<T> release) {
        releases.push(() -> release.accept(value));
        return value;
    }
    public void close() {
        while (!releases.isEmpty()) releases.pop().run();
    }

    @SuppressWarnings("unchecked")
    static GraphicsPipelineDesc pipeline(boolean opaque) throws Exception {
        var smoke = ShaderCompilerSmokeTest.class;
        var layers = smoke.getDeclaredMethod("liveMdicLayers");
        layers.setAccessible(true);
        var expand = smoke.getDeclaredMethod("expandImports", Path.class, Path.class);
        expand.setAccessible(true);
        Path assets = Path.of("src/main/resources").toAbsolutePath();
        var shaders = assets.resolve("assets/voxy/shaders/lod/gl46");
        for (Object layer : (List<?>) layers.invoke(null)) {
            var label = layer.getClass().getDeclaredMethod("label");
            label.setAccessible(true);
            if (!label.invoke(layer).equals(opaque ? "no pack, opaque" : "no pack, translucent")) continue;
            var defines = layer.getClass().getDeclaredMethod("defines");
            defines.setAccessible(true);
            var options = new HashMap<>((Map<String, String>) defines.invoke(layer));
            if (opaque) options.put("VOXY_LOD_AO", "");
            return new GraphicsPipelineDesc(
                    (String) expand.invoke(null, shaders.resolve("quads3.vert"), assets),
                    (String) expand.invoke(null, shaders.resolve("quads.frag"), assets), options,
                    null, null, null, null, new int[]{0x8058}, VertexLayout.EMPTY,
                    new PipelineState(PipelineState.DepthState.DEFAULT, PipelineState.BlendState.OPAQUE,
                            PipelineState.RasterState.NO_CULL), "Metal terrain fixture");
        }
        throw new AssertionError("Missing no-pack pipeline");
    }

    static void indices(long address) {
        MemoryUtil.memShortBuffer(address, 6).put(new short[]{1, 2, 0, 1, 3, 2});
    }
}
