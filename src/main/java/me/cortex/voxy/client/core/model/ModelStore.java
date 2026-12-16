package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.gpu.IGpuBuffer;
import me.cortex.voxy.client.core.gpu.IGpuTexture;
import me.cortex.voxy.client.core.gpu.RenderBackendFactory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL11C.GL_NEAREST;
import static org.lwjgl.opengl.GL11C.GL_NEAREST_MIPMAP_LINEAR;
import static org.lwjgl.opengl.GL12C.GL_TEXTURE_MAX_LOD;
import static org.lwjgl.opengl.GL12C.GL_TEXTURE_MIN_LOD;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.opengl.GL33C.glSamplerParameteri;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static me.cortex.voxy.client.core.gl.GLCompat.bindTextureUnit;

public class ModelStore {
    public static final int MODEL_SIZE = 64;
    final IGpuBuffer modelBuffer;
    final IGpuBuffer modelColourBuffer;
    IGpuTexture textures;
    public final int blockSampler = glGenSamplers();
    /**
     * Cross-backend sampler for {@link #textures}. Used by Metal's render
     * encoder path (MDIC's renderTerrainMetal). On GL we keep the legacy
     * {@link #blockSampler} that {@code glBindSampler}-binds directly.
     * Both samplers use the same filter/wrap state so visual output stays
     * consistent across backends.
     */
    public final me.cortex.voxy.client.core.gpu.IGpuSampler atlasSampler;

    public ModelStore() {
        this.modelBuffer = RenderBackendFactory.get().createBuffer(MODEL_SIZE * (1<<16));
        this.modelColourBuffer = RenderBackendFactory.get().createBuffer(4 * (1<<16));
        this.textures = ModelAtlas.create(RenderBackendFactory.get());
        // Rejoin-gray forensics: the native handle identity is the whole
        // question (which MTLTexture does each session write/sample, and do
        // pointer values get recycled across teardowns). One line per store.
        if (this.textures instanceof me.cortex.voxy.client.core.metal.MetalTexture mt) {
            me.cortex.voxy.common.Logger.info(String.format(java.util.Locale.ROOT,
                    "[Metal-ATLASLIFE] model atlas CREATED handle=0x%x id=%d", mt.getHandle(), mt.id()));
        }


        //Limit the mips of the texture to match that of the terrain atlas
        int mipLvl = ((TextureAtlas) Minecraft.getInstance().getTextureManager()
                .getTexture(Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png")))
                .maxMipLevel;

        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_LINEAR);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MIN_LOD, 0);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MAX_LOD, mipLvl);//Integer.numberOfTrailingZeros(ModelFactory.MODEL_TEXTURE_SIZE)

        // Cross-backend mirror of blockSampler — same filter/wrap state.
        // Used by Metal's RenderEncoder.setSampler path; GL still uses
        // glBindSampler(unit, this.blockSampler) for its raw-GL draws.
        this.atlasSampler = RenderBackendFactory.get().createSampler(
                me.cortex.voxy.client.core.gpu.SamplerDesc.builder()
                        .filter(me.cortex.voxy.client.core.gpu.SamplerDesc.Filter.NEAREST,
                                me.cortex.voxy.client.core.gpu.SamplerDesc.Filter.NEAREST)
                        .mipFilter(me.cortex.voxy.client.core.gpu.SamplerDesc.MipFilter.LINEAR)
                        .wrap(me.cortex.voxy.client.core.gpu.SamplerDesc.Wrap.CLAMP_TO_EDGE,
                                me.cortex.voxy.client.core.gpu.SamplerDesc.Wrap.CLAMP_TO_EDGE)
                        .lod(0, mipLvl)
                        .label("ModelAtlasSampler")
                        .build());
    }


    IGpuTexture atlasForUpload(int modelId) {
        this.textures = ModelAtlas.ensureCapacity(RenderBackendFactory.get(), this.textures, modelId);
        return this.textures;
    }

    public void free() {
        if (this.textures instanceof me.cortex.voxy.client.core.metal.MetalTexture mt) {
            me.cortex.voxy.common.Logger.info(String.format(java.util.Locale.ROOT,
                    "[Metal-ATLASLIFE] model atlas FREED handle=0x%x id=%d", mt.getHandle(), mt.id()));
        }
        this.modelBuffer.free();
        this.modelColourBuffer.free();
        this.textures.free();
        this.atlasSampler.close();
        glDeleteSamplers(this.blockSampler);
    }


    public void bind(int modelBindingIndex, int colourBindingIndex, int textureBindingIndex) {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, modelBindingIndex, this.modelBuffer.id());
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, colourBindingIndex, this.modelColourBuffer.id());
        bindTextureUnit(textureBindingIndex, this.textures.id());
        glBindSampler(textureBindingIndex, this.blockSampler);
    }

    /**
     * Encoder-aware overload — binds model + colour SSBOs and (M13 chunk 1
     * onward) the model atlas texture + cross-backend sampler. Used by
     * Metal's MDIC render path.
     */
    public void bindBuffers(me.cortex.voxy.client.core.gpu.RenderEncoder encoder,
                            int modelBindingIndex, int colourBindingIndex,
                            int atlasBindingIndex) {
        encoder.setBuffer(modelBindingIndex, this.modelBuffer, 0);
        encoder.setBuffer(colourBindingIndex, this.modelColourBuffer, 0);
        encoder.setTexture(atlasBindingIndex, this.textures);
        encoder.setSampler(atlasBindingIndex, this.atlasSampler);
        // Rejoin-gray forensics (VOXY_ATLAS_VERIFY): confirm the DRAW binds
        // the same native texture the uploads verified against.
        if (AtlasVerify.enabled() && (this.bindLogCounter++ % 1200) == 0
                && this.textures instanceof me.cortex.voxy.client.core.metal.MetalTexture mt) {
            me.cortex.voxy.common.Logger.info(String.format(java.util.Locale.ROOT,
                    "[Metal-ATLASLIFE] bind atlas handle=0x%x id=%d", mt.getHandle(), mt.id()));
        }
    }

    private int bindLogCounter;
}
