package me.cortex.voxy.client.core.model;

import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.*;

public final class MipConcurrencyRegressionTest {
    private static Void run(int seed, CyclicBarrier start) throws Exception {
        var random = new Random(seed);
        var faces = new ColourDepthTextureData[6];
        for (int i = 0; i < faces.length; i++) {
            int[] pixels = new int[256];
            for (int j = 0; j < pixels.length; j++) {
                if (random.nextBoolean()) pixels[j] = 0xff000000 | random.nextInt(1 << 24);
            }
            faces[i] = new ColourDepthTextureData(pixels, new int[256], 16, 16);
        }
        var target = new MemoryBuffer(6 * (256 + 64 + 16 + 4) * 4);
        try {
            var data = MemoryUtil.memIntBuffer(target.address, (int) target.size / 4);
            int[] expected = new int[data.capacity()];
            int[] actual = new int[expected.length];
            synchronized (MipConcurrencyRegressionTest.class) {
                MipGen.putTextures(false, faces, target);
                data.get(0, expected);
            }
            start.await(10, TimeUnit.SECONDS);
            for (int i = 0; i < 200; i++) {
                MipGen.putTextures(false, faces, target);
                data.get(0, actual);
                if (!Arrays.equals(actual, expected)) throw new AssertionError("concurrent bake corrupted mip " + i);
            }
        } finally { target.free(); }
        return null;
    }

    public static void main(String[] args) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> run(42, start));
            var second = pool.submit(() -> run(43, start));
            first.get();
            second.get();
        }
    }
}
