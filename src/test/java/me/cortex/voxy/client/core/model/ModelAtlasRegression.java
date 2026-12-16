package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.gpu.RenderBackendFactory;
import me.cortex.voxy.client.core.metal.MetalRenderBackend;
import me.cortex.voxy.client.core.metal.MetalTexture;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.util.MemoryBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL11C.*;
import static org.mockito.Mockito.*;

public final class ModelAtlasRegression {
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try (var context = new me.cortex.voxy.client.core.interop.TestGlContext(); var minecraft = mockStatic(Minecraft.class)) {
            var client = mock(Minecraft.class);
            minecraft.when(Minecraft::getInstance).thenReturn(client);
            var backend = new MetalRenderBackend();
            try { check(client, backend); } finally { backend.shutdown(); }
        }
    }

    public static void check(Minecraft client, MetalRenderBackend backend) throws Exception {
        var manager = mock(TextureManager.class);
        when(client.getTextureManager()).thenReturn(manager);
        when(manager.getTexture(any())).thenReturn(mock(TextureAtlas.class));
        RenderBackendFactory.set(backend);
        var mirror = new me.cortex.voxy.client.core.rendering.util.AtlasMirror();
        int id = glGenTextures();
        try {
            glBindTexture(GL_TEXTURE_2D, id);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 16, 16, 0, GL_RGBA, GL_UNSIGNED_BYTE, new int[256]);
            for (int i = 0; i < 50; i++) mirror.syncMetal(id);
            var syncs = mirror.getClass().getDeclaredField("warmupSyncCount");
            syncs.setAccessible(true);
            if (syncs.getInt(mirror) != 1) throw new AssertionError("same-frame atlas reads " + syncs.getInt(mirror));
        } finally {
            mirror.free();
            glDeleteTextures(id);
        }
        var store = new ModelStore();
        long pixel = MemoryUtil.nmemAllocChecked(4);
        try {
            MetalTexture initial = (MetalTexture) store.textures;
            if (initial.getHeight() != 512 || initial.getWidth() != 12288)
                throw new AssertionError("empty atlas capacity " + initial.getHeight() * 8 + " models, expected 4096");
            // Simulate animated water edits at the last pixel of each allocated mip.
            for (int level = 0; level < 4; level++) {
                MemoryUtil.memPutInt(pixel, 0x80403210 + level);
                initial.uploadSubImage2D(level, (12288 >> level)-1, (512 >> level)-1, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
            }
            upload(store, 4096);
            var atlas = (MetalTexture) store.textures;
            if (!initial.isFreed() || atlas.getHeight() != 1024) throw new AssertionError("atlas growth or retirement");
            for (int level = 0; level < 4; level++) {
                verify(atlas, level, (12288 >> level)-1, (512 >> level)-1, pixel, 0x80403210 + level);
                verify(atlas, level, 0, 512 >> level, pixel, 0x55555555);
                verify(atlas, level, 48 >> level, 512 >> level, pixel, 0);
            }
            upload(store, 8191);
            if (atlas != store.textures) throw new AssertionError("unnecessary resize");
            upload(store, 16384);
            if (store.textures.getHeight() != 4096) throw new AssertionError("skipped capacity");
            verify((MetalTexture) store.textures, 0, 0, 512, pixel, 0x55555555);
            System.out.println("PASS: Metal atlas grows on demand and preserves water, mips and empty cells");
        } finally {
            MemoryUtil.nmemFree(pixel);
            UploadStream.INSTANCE.commit();
            backend.submit();
            store.free();
            RenderBackendFactory.set(null);
        }
    }

    private static void verify(MetalTexture atlas, int level, int x, int y, long pixel, int expected) {
        atlas.getBytes(level, x, y, 1, 1, pixel);
        if (MemoryUtil.memGetInt(pixel) != expected) throw new AssertionError("atlas pixel " + x + "," + y + " mip " + level);
    }

    private static void upload(ModelStore store, int id) throws Exception {
        var type = Class.forName(ModelFactory.class.getName() + "$ModelBakeResultUpload");
        var ctor = type.getDeclaredConstructor();
        ctor.setAccessible(true);
        var result = ctor.newInstance();
        try {
            var field = type.getDeclaredField("texture");
            field.setAccessible(true);
            var data = (MemoryBuffer) field.get(result);
            MemoryUtil.memSet(data.address, 0x55, data.size);
            type.getField("modelId").setInt(result, id);
            type.getMethod("upload", ModelStore.class).invoke(result, store);
        } finally {
            type.getMethod("free").invoke(result);
        }
    }
}
