package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.gpu.BackendType;
import me.cortex.voxy.client.core.gpu.RenderBackend;
import me.cortex.voxy.client.core.gpu.RenderBackendFactory;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Near Metal LOD sections carry their solid-block occupancy after the quads so the shaders-off
 * fragment stage can reproduce vanilla's per-corner ambient occlusion. Layout (uint32 words):
 * 1024 core words (word y*32+z, bit x), then six 32-word border layers -x,+x,-y,+y,-z,+z taken
 * from the neighbor sections (x layers: word y bit z; y layers: word z bit x; z layers: word y bit x).
 */
public final class LodOcclusionMeshRegressionTest {
    private static final int OCCUPANCY_ELEMENTS = (1024 + 6 * 32) / 2;
    private static int failures;
    private interface Case { void run() throws Exception; }
    private static void check(String name, Case test) {
        try { test.run(); System.out.println("PASS: " + name); }
        catch (Throwable error) { failures++; System.err.println("FAIL: " + name + ": " + error); }
    }

    private static WorldSection section(int lvl, int x, int y, int z) {
        var result = WorldSection._createRawUntrackedUnsafeSection(lvl, x, y, z);
        Arrays.fill(result._unsafeGetRawDataArray(), 0);
        return result;
    }

    private static ModelFactory models() {
        var models = mock(ModelFactory.class);
        when(models._unsafeRawAccess()).thenReturn(new int[]{0, 10});
        when(models.getModelId(1)).thenReturn(10);
        // Fully opaque, every face exists and occludes.
        long opaque = (64L << 48) | 0x010101010101L;
        when(models.getModelMetadataFromClientId(10)).thenReturn(opaque);
        return models;
    }

    private static int word(long buffer, int quads, int index) {
        return MemoryUtil.memGetInt(buffer + quads * 8L + index * 4L);
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
        me.cortex.voxy.common.Logger.SHUTUP = true;
        var backend = mock(RenderBackend.class);
        when(backend.getType()).thenReturn(BackendType.METAL);
        RenderBackendFactory.set(backend);

        check("plant geometry", () -> {
            // Mesher: two neighboring flowers and a two-block stack.
            var models = mock(ModelFactory.class);
            when(models._unsafeRawAccess()).thenReturn(new int[]{0, 10});
            when(models.getModelId(1)).thenReturn(10);
            long plant = (4L << 48) | (1L << 55) | 0xffffL; // double sided, no up/down, four side faces
            when(models.getModelMetadataFromClientId(10)).thenReturn(plant);
            var factory = new RenderDataFactory(null, models, false);
            try {
                var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
                Arrays.fill(section._unsafeGetRawDataArray(), 0);
                section._unsafeGetRawDataArray()[WorldSection.getIndex(8, 8, 8)] = 1L << 27;
                section._unsafeGetRawDataArray()[WorldSection.getIndex(9, 8, 8)] = 1L << 27;
                section._unsafeGetRawDataArray()[WorldSection.getIndex(20, 8, 20)] = 1L << 27;
                section._unsafeGetRawDataArray()[WorldSection.getIndex(20, 9, 20)] = 1L << 27;
                var mesh = factory.generateMesh(section);
                try {
                    int[] faces = new int[6];
                    for (int i = 0; i < mesh.geometryBuffer.size / 8L; i++) {
                        long quad = MemoryUtil.memGetLong(mesh.geometryBuffer.address + i * 8L);
                        faces[(int) (quad & 7)]++;
                    }
                    // Two separate cells side by side plus one vertically merged stack.
                    if (faces[2] != 3) { failures++; System.err.println("FAIL: north plant faces=" + faces[2] + " expected 3 (no horizontal merge)"); }
                    else System.out.println("PASS: plant faces stay one cell wide and stack vertically");
                    // North and west faces carry the two diagonals; south and east faces would only be collapsed.
                    if (faces[3] != 0 || faces[5] != 0 || faces[4] != 3) { failures++; System.err.println("FAIL: plant faces south=" + faces[3] + " east=" + faces[5] + " west=" + faces[4] + " (expected 0, 0, 3)"); }
                    else System.out.println("PASS: only the two diagonal faces of each plant are meshed");
                } finally { mesh.free(); }
            } finally { factory.free(); }
        });

        int[][] solids = {{5, 8, 5}, {6, 8, 5}, {5, 9, 6}, {0, 8, 8}, {31, 3, 30}};
        for (int lvl : new int[]{0, 1, 2}) {
            final int level = lvl;
            check("level " + lvl + " section uploads its occupancy after the quads", () -> {
                var world = mock(WorldEngine.class);
                when(world.acquire(anyInt(), anyInt(), anyInt(), anyInt())).thenAnswer(call -> {
                    int nx = call.getArgument(1), ny = call.getArgument(2), nz = call.getArgument(3);
                    var neighbor = section(level, nx, ny, nz);
                    if (nx == -1) neighbor._unsafeGetRawDataArray()[WorldSection.getIndex(31, 9, 8)] = 1L << 27;
                    if (nx == 1) neighbor._unsafeGetRawDataArray()[WorldSection.getIndex(0, 4, 30)] = 1L << 27;
                    neighbor.acquire(); return neighbor;
                });
                var factory = new RenderDataFactory(world, models(), false);
                var current = section(level, 0, 0, 0);
                for (int[] s : solids) current._unsafeGetRawDataArray()[WorldSection.getIndex(s[0], s[1], s[2])] = 1L << 27;
                try {
                    var mesh = factory.generateMesh(current);
                    try {
                        if (mesh.offsets.length != 9) throw new AssertionError("no quad end marker, offsets=" + Arrays.toString(mesh.offsets));
                        int quads = mesh.offsets[8];
                        if (mesh.geometryBuffer.size != (quads + OCCUPANCY_ELEMENTS) * 8L)
                            throw new AssertionError("geometry size " + mesh.geometryBuffer.size + " for " + quads + " quads");
                        if ((mesh.aabb & (1 << 30)) == 0) throw new AssertionError("occupancy flag missing");
                        long base = mesh.geometryBuffer.address;
                        for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) {
                            int expected = 0;
                            for (int[] s : solids) if (s[1] == y && s[2] == z) expected |= 1 << s[0];
                            if (word(base, quads, y * 32 + z) != expected) throw new AssertionError("core word y=" + y + " z=" + z);
                        }
                        if (word(base, quads, 1024 + 9) != 1 << 8) throw new AssertionError("-x border layer missing (word y=9 bit z=8)");
                        if (word(base, quads, 1024 + 32 + 4) != 1 << 30) throw new AssertionError("+x border layer missing (word y=4 bit z=30)");
                        for (int layer = 2; layer < 6; layer++) for (int w = 0; w < 32; w++)
                            if (word(base, quads, 1024 + layer * 32 + w) != 0) throw new AssertionError("unacquired layer " + layer + " not empty");
                    } finally { mesh.free(); }
                } finally { factory.free(); }
            });
        }

        check("far sections and stale neighbor data do not leak into occupancy", () -> {
            var world = mock(WorldEngine.class);
            when(world.acquire(anyInt(), anyInt(), anyInt(), anyInt())).thenAnswer(call -> {
                var neighbor = section(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                Arrays.fill(neighbor._unsafeGetRawDataArray(), 1L << 27);
                neighbor.acquire(); return neighbor;
            });
            var factory = new RenderDataFactory(world, models(), false);
            try {
                var first = section(0, 0, 0, 0);
                first._unsafeGetRawDataArray()[WorldSection.getIndex(0, 4, 4)] = 1L << 27;
                factory.generateMesh(first).free();
                var interior = section(0, 0, 0, 0);
                interior._unsafeGetRawDataArray()[WorldSection.getIndex(10, 10, 10)] = 1L << 27;
                var mesh = factory.generateMesh(interior);
                try {
                    int quads = mesh.offsets[8];
                    for (int w = 1024; w < 1024 + 192; w++)
                        if (word(mesh.geometryBuffer.address, quads, w) != 0) throw new AssertionError("stale border word " + w);
                } finally { mesh.free(); }
                var far = section(3, 0, 0, 0);
                far._unsafeGetRawDataArray()[WorldSection.getIndex(10, 10, 10)] = 1L << 27;
                var farMesh = factory.generateMesh(far);
                try {
                    if (farMesh.offsets.length != 8 || (farMesh.aabb & (1 << 30)) != 0 || farMesh.geometryBuffer.size != 6 * 8)
                        throw new AssertionError("level 3 section carried occupancy");
                } finally { farMesh.free(); }
            } finally { factory.free(); }
        });
        if (failures != 0) { System.err.println(failures + " occupancy regression(s) failed"); System.exit(1); }
    }
}
