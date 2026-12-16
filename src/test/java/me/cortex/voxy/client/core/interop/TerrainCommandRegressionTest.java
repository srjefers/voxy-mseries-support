package me.cortex.voxy.client.core.interop;

import me.cortex.voxy.client.core.gpu.*;
import me.cortex.voxy.client.core.metal.*;
import me.cortex.voxy.tools.ShaderCompilerSmokeTest;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.*;

/** Compare actual Metal indirect draws with an independent per - quad visibility mask. */
public final class TerrainCommandRegressionTest {
    private static final int N = 135, TEMP = 7 * N, STRIDE = 40000;

    public static void main(String[] args) throws Exception {
        var expand = ShaderCompilerSmokeTest.class.getDeclaredMethod("expandImports", Path.class, Path.class);
        expand.setAccessible(true);
        Path assets = Path.of("src/main/resources").toAbsolutePath();
        String source = (String) expand.invoke(null, assets.resolve("assets/voxy/shaders/lod/gl46/cmdgen.comp"), assets);
        try (var scope = new TerrainFixture()) {
            var gpu = scope.own(new MetalRenderBackend(), MetalRenderBackend::shutdown);
            int original = run(gpu, source, false);
            int merged = run(gpu, source, true);
            System.out.printf("Verified identical visible quads. Commands %d -> %d%n", original, merged);
            if (original != 315 || merged != 174)
                throw new AssertionError("Unexpected draw count for the five layouts across 27 camera positions");
        }
    }

    private static int run(MetalRenderBackend gpu, String source, boolean merge) {
        var defines = new HashMap<>(Map.of("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "7",
                "TRANSLUCENT_WRITE_BASE", "1024", "TEMPORAL_OFFSET", Integer.toString(TEMP),
                "HAS_STATISTICS", "1", "STATISTICS_BUFFER_BINDING", "8"));
        if (merge) defines.put("VOXY_MERGE_LIMIT", "16380");
        try (var scope = new TerrainFixture();
             var pipeline = gpu.createComputePipeline(new ComputePipelineDesc(source, defines,
                     null, null, 128, 1, 1, "terrain commands"))) {
            // Bindings 0–8 mirror cmdgen.comp. Each indirect draw occupies five words.
            int[] sizes = {256, 10 * TEMP, 16, 8 * N, N, N + 1, 2 * N, 1024 + N, 10};
            var buffers = new MetalBuffer[sizes.length];
            var data = new IntBuffer[sizes.length];
            for (int i = 0; i < sizes.length; i++) {
                buffers[i] = scope.own((MetalBuffer) gpu.createBuffer(4L * sizes[i]), MetalBuffer::free);
                buffers[i].zero();
                data[i] = MemoryUtil.memIntBuffer(buffers[i].getContentsPtr(), sizes[i]);
            }
            data[5].put(N);
            BitSet[] expected = new BitSet[N];
            int total = 0, translucent = 0;
            for (int i = 0; i < N; i++) {
                int x = i % 3 - 1, y = i / 3 % 3 - 1, z = i / 9 % 3 - 1;
                int[] counts = switch (i / 27) {
                    case 0 -> new int[]{3, 1, 2, 3, 4, 5, 6, 7};
                    case 1 -> new int[]{0, 3, 0, 0, 1, 0, 0, 6};
                    case 2 -> new int[]{5, 16379, 1, 1, 0, 0, 0, 0};
                    case 3 -> new int[]{0, 0, 4, 0, 3, 0, 7, 0};
                    default -> new int[]{2, 0, 0, 0, 0, 0, 0, 0};
                };
                data[5].put(i);
                data[4].put(i << 31); // Only even sections need a temporal draw.
                data[3].put((y & 255) << 20 | (z >>> 4 & 0xfffff)).put((x & 0xffffff) << 4 | z << 28)
                        .put(0).put(i * STRIDE);
                for (int j = 0; j < 8; j += 2) data[3].put(counts[j] | counts[j + 1] << 16);
                boolean[] visible = {false, true, y >= 0, y <= 0, z >= 0, z <= 0, x >= 0, x <= 0};
                expected[i] = new BitSet();
                int offset = 0;
                for (int j = 0; j < 8; j++) {
                    if (visible[j]) expected[i].set(offset, offset + counts[j]);
                    offset += counts[j];
                }
                total += expected[i].cardinality() + counts[0];
                if (counts[0] != 0) translucent++;
            }
            try (var encoder = gpu.beginComputePass()) {
                encoder.setPipeline(pipeline);
                for (int i = 0; i < buffers.length; i++) encoder.setBuffer(i, buffers[i], 0);
                encoder.dispatch((N + 127) / 128, 1, 1);
            }
            gpu.submit();
            check(data[2].get(4) == translucent && data[8].get(0) == N && data[8].get(5) == total);
            verify(data[1], 0, data[2].get(3), expected);
            verify(data[1], TEMP, data[2].get(5), expected);
            return data[2].get(3);
        }
    }

    private static void verify(IntBuffer commands, int start, int count, BitSet[] expected) {
        int[] cursor = new int[N];
        for (int j = start; j < start + count; j++) {
            int id = commands.get(5 * j + 4), vertex = commands.get(5 * j + 3), indices = commands.get(5 * j);
            check(indices > 0 && indices % 6 == 0 && indices <= 16380 * 6 && vertex % 4 == 0);
            check(commands.get(5 * j + 1) == 1 && commands.get(5 * j + 2) == 0);
            int first = vertex / 4 - id * STRIDE;
            check(first == expected[id].nextSetBit(cursor[id]));
            cursor[id] = first + indices / 6;
            check(cursor[id] <= expected[id].nextClearBit(first));
        }
        for (int i = 0; i < N; i++) {
            if (start == 0 || i % 2 == 0) check(expected[i].nextSetBit(cursor[i]) == -1);
            else check(cursor[i] == 0);
        }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Incorrect Metal command stream");
    }
}
