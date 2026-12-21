package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.gpu.BackendType;
import me.cortex.voxy.client.core.gpu.IGpuTexture;
import me.cortex.voxy.client.core.gpu.RenderBackend;
import me.cortex.voxy.client.core.metal.MetalTexture;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL11C.*;

/** Render-thread model storage. Model IDs always use eight column bits and eight row bits. */
final class ModelAtlas {
    private static final int WIDTH = 256 * 3 * ModelFactory.MODEL_TEXTURE_SIZE;
    private static final int ROW_HEIGHT = 2 * ModelFactory.MODEL_TEXTURE_SIZE;
    private static final int INITIAL_ROWS = 16;
    private static final boolean CLEAR = !"0".equals(System.getenv("VOXY_ATLAS_ZERO_INIT"));

    /** {@code VOXY_ATLAS_GROW=0} (Metal) allocates the whole atlas up front (256 rows, ~0.5 GB with mips),
     *  as before PR #66, instead of 16 rows that double on demand. */
    private static final boolean GROW = !"0".equals(System.getenv("VOXY_ATLAS_GROW"));

    static IGpuTexture create(RenderBackend backend) {
        boolean metal = backend.getType() == BackendType.METAL;
        if (metal && !GROW) {
            Logger.info("[Metal-ATLAS] VOXY_ATLAS_GROW=0: model atlas allocated at full size (256 rows), as before PR #66");
        }
        return allocate(backend, metal && GROW ? INITIAL_ROWS : 256, null);
    }

    static IGpuTexture ensureCapacity(RenderBackend backend, IGpuTexture current, int modelId) {
        if (modelId < 0 || modelId >= 65536) throw new IllegalArgumentException("Invalid model " + modelId);
        int row = modelId >>> 8;
        if (row * ROW_HEIGHT < current.getHeight()) return current;
        // Drain prior users before reading the shared texture. Publish only a
        // complete replacement, so allocation/copy failures leave it usable.
        backend.submit();
        int rows = Integer.highestOneBit(row) << 1;
        IGpuTexture replacement = allocate(backend, rows, (MetalTexture) current);
        current.free();
        return replacement;
    }

    private static IGpuTexture allocate(RenderBackend backend, int rows, MetalTexture old) {
        IGpuTexture texture = backend.createTexture();
        try {
            texture.storeUploadable(GL_RGBA8, ModelFactory.LAYERS, WIDTH, rows * ROW_HEIGHT).name("ModelTextures");
            if (backend.getType() == BackendType.METAL) initialize(texture, old);
            return texture;
        } catch (Throwable failure) {
            texture.free();
            throw failure;
        }
    }

    // Zero only new rows. Copy prior mips directly from the live texture to
    // preserve animated water frames, using at most 1.5 MiB of staging memory.
    private static void initialize(IGpuTexture target, MetalTexture old) {
        int oldHeight = old == null ? 0 : old.getHeight();
        long scratch = MemoryUtil.nmemCallocChecked(WIDTH * ROW_HEIGHT, 4);
        try {
            if (CLEAR) transfer(null, target, oldHeight, target.getHeight(), scratch);
            if (old != null) transfer(old, target, 0, oldHeight, scratch);
        } finally {
            MemoryUtil.nmemFree(scratch);
        }
    }

    private static void transfer(MetalTexture source, IGpuTexture target, int start, int end, long scratch) {
        for (int level = 0; level < ModelFactory.LAYERS; level++) {
            int width = WIDTH >> level;
            int limit = end >> level;
            for (int y = start >> level; y < limit; y += ROW_HEIGHT << level) {
                int height = Math.min(ROW_HEIGHT << level, limit - y);
                if (source != null) source.getBytes(level, 0, y, width, height, scratch);
                target.uploadSubImage2D(level, 0, y, width, height, GL_RGBA, GL_UNSIGNED_BYTE, scratch);
            }
        }
    }
}
