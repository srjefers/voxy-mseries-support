package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

import static org.mockito.Mockito.*;

/**
 * Coarse water written without surface information (LOD caches built before surface heights existed, and
 * add-ons such as seed generators that write coarse sections directly) must still meet vanilla and finer
 * LOD water at sea level, instead of filling its whole cell. Water whose surface the mipper recorded keeps
 * that record, even when it is the cell top, and other fluids are not guessed.
 */
public final class LegacyFluidSurfaceMeshRegressionTest {
    private static int failures;
    private interface Case { void run() throws Exception; }
    private static void check(String name, Case test) {
        try { test.run(); System.out.println("PASS: " + name); }
        catch (Throwable error) { failures++; System.err.println("FAIL: " + name + ": " + error); }
    }

    private static int topGap(RenderDataFactory factory, WorldSection section) {
        var mesh = factory.generateMesh(section);
        try {
            int gap = -1;
            for (long offset = 0; offset < mesh.quadCount() * 8L; offset += 8) {
                long quad = MemoryUtil.memGetLong(mesh.geometryBuffer.address + offset);
                if ((quad & 7) == 1) gap = (int) ((quad >>> 42) & 15);
            }
            if (gap < 0) throw new AssertionError("no top face");
            return gap;
        } finally { mesh.free(); }
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
        me.cortex.voxy.common.Logger.SHUTUP = true;
        me.cortex.voxy.common.world.other.Mipper.enableSurfaceRule("Metal");
        var engine = new WorldEngine(new SectionSerializationStorage(new MemoryStorageBackend(1)));
        var mapper = engine.getMapper();
        int waterBlock = mapper.getIdForBlockState(Blocks.WATER.defaultBlockState());
        int lavaBlock = mapper.getIdForBlockState(Blocks.LAVA.defaultBlockState());
        long water = Mapper.composeMappingId((byte) 0xEF, waterBlock, 0);
        long lava = Mapper.composeMappingId((byte) 0xEF, lavaBlock, 0);
        var models = mock(ModelFactory.class);
        int[] raw = new int[Math.max(waterBlock, lavaBlock) + 1];
        raw[waterBlock] = 10; raw[lavaBlock] = 11;
        when(models._unsafeRawAccess()).thenReturn(raw);
        long fluid = (16L | 2L | 32L) << 48;
        when(models.getModelMetadataFromClientId(10)).thenReturn(fluid);
        when(models.getModelMetadataFromClientId(11)).thenReturn(fluid);
        var factory = new RenderDataFactory(engine, models, false);
        try {
            // Level 2, section y=0: local cell y covers world y [4y, 4y+4); sea level 63 lies in cell 15 (60..63).
            for (int lvl = 1; lvl <= 4; lvl++) {
                final int level = lvl;
                check("unrecorded sea water at LOD " + lvl + " sits at sea level", () -> {
                    int cell = 62 >> level; // cell holding the top sea block, world section y = 0
                    var section = WorldSection._createRawUntrackedUnsafeSection(level, 0, 0, 0);
                    Arrays.fill(section._unsafeGetRawDataArray(), 0xF0L << 56);
                    section._unsafeGetRawDataArray()[WorldSection.getIndex(8, cell, 8)] = water;
                    int expected = Math.min(15, ((cell + 1) << level) - 63);
                    int actual = topGap(factory, section);
                    if (actual != expected) throw new AssertionError("gap " + actual + " expected " + expected);
                });
            }
            check("unrecorded water away from sea level keeps the old cell top", () -> {
                var section = WorldSection._createRawUntrackedUnsafeSection(2, 0, 0, 0);
                Arrays.fill(section._unsafeGetRawDataArray(), 0xF0L << 56);
                section._unsafeGetRawDataArray()[WorldSection.getIndex(8, 20, 8)] = water; // world y 80..83
                if (topGap(factory, section) != 0) throw new AssertionError("guessed a surface for a lake above sea level");
            });
            check("unrecorded lava is not guessed", () -> {
                var section = WorldSection._createRawUntrackedUnsafeSection(2, 0, 0, 0);
                Arrays.fill(section._unsafeGetRawDataArray(), 0xF0L << 56);
                section._unsafeGetRawDataArray()[WorldSection.getIndex(8, 15, 8)] = lava;
                if (topGap(factory, section) != 0) throw new AssertionError("lava received a sea-level surface");
            });
            check("mipped water keeps its recorded surface, including a full cell", () -> {
                var voxels = VoxelizedSection.createEmpty();
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++)
                    voxels.section[(y << 8) | (z << 4) | x] = water; // section 48..63 completely full of water
                WorldConversionFactory.mipSection(voxels, mapper);
                long full = voxels.get(2, 0, 3, 0);
                var section = WorldSection._createRawUntrackedUnsafeSection(2, 0, 0, 0);
                Arrays.fill(section._unsafeGetRawDataArray(), 0xF0L << 56);
                section._unsafeGetRawDataArray()[WorldSection.getIndex(8, 15, 8)] = full; // cell 60..63, true surface 64
                if (topGap(factory, section) != 0) throw new AssertionError("recorded full-cell surface was overridden");
            });
        } finally { factory.free(); engine.free(); }
        if (failures != 0) { System.err.println(failures + " legacy fluid surface regression(s) failed"); System.exit(1); }
    }
}
