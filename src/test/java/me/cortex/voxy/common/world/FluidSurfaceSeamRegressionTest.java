package me.cortex.voxy.common.world;

import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Coarse LOD fluid cells must keep the physical surface height of the source blocks.
 *
 * <p>A level-L voxel covers 2^L blocks vertically. Before this regression the mipper copied
 * a source fluid voxel into the coarse cell unchanged, so every coarse fluid surface was drawn
 * at the top of its whole cell: sea-level water (top block y=62) rose to y=64 at LOD 1-4 while
 * LOD 0 and vanilla stayed at y=63, leaving a wall-less one-block step at every LOD ring and at
 * the vanilla boundary. The voxel's low four bits (unused by block, biome and light) carry the
 * number of non-fluid blocks between the cell top and the fluid surface.
 */
public final class FluidSurfaceSeamRegressionTest {
    private static int failures;
    private interface Case { void run() throws Exception; }
    private static void check(String name, Case test) {
        try { test.run(); System.out.println("PASS: " + name); }
        catch (Throwable error) { failures++; System.err.println("FAIL: " + name + ": " + error); }
    }

    private static int idx(int x, int y, int z) { return (y << 8) | (z << 4) | x; }

    private static boolean hasFluid(Mapper mapper, long id) {
        return !Mapper.isAir(id) && !mapper.getBlockStateFromBlockId(Mapper.getBlockId(id)).getFluidState().isEmpty();
    }

    /** Independent decoding of the documented persisted layout: bits 0..3 = blocks above the surface. */
    private static int renderedFluidTop(Mapper mapper, VoxelizedSection section, int lvl, int x, int z) {
        int size = 16 >> lvl;
        for (int y = size - 1; y >= 0; y--) {
            long id = section.get(lvl, x, y, z);
            if (hasFluid(mapper, id)) return (y + 1) * (1 << lvl) - (int) (id & 0xF);
        }
        return Integer.MIN_VALUE;
    }

    private static VoxelizedSection column(long floor, long fluid, long top, int floorTop, int fluidTop, int[] columnTops) {
        var section = VoxelizedSection.createEmpty();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int columnTop = columnTops == null ? fluidTop : columnTops[(x + z) & 1];
            for (int y = 0; y < 16; y++) {
                long id = 0xF0L << 56;
                if (y <= floorTop) id = floor;
                else if (y < columnTop) id = fluid;
                else if (y == columnTop) id = top;
                section.section[idx(x, y, z)] = id;
            }
        }
        section.lvl0NonAirCount = 4096;
        return section;
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap();
        me.cortex.voxy.common.Logger.SHUTUP = true;
        var engine = new WorldEngine(new SectionSerializationStorage(new MemoryStorageBackend(1)));
        var mapper = engine.getMapper();
        long water = Mapper.composeMappingId((byte) 0xEF, mapper.getIdForBlockState(Blocks.WATER.defaultBlockState()), 0);
        long lava = Mapper.composeMappingId((byte) 0xEF, mapper.getIdForBlockState(Blocks.LAVA.defaultBlockState()), 0);
        BlockState kelpState = Blocks.KELP_PLANT.defaultBlockState();
        long kelp = Mapper.composeMappingId((byte) 0xEF, mapper.getIdForBlockState(kelpState), 0);
        long stone = Mapper.composeMappingId((byte) 0x00, mapper.getIdForBlockState(Blocks.STONE.defaultBlockState()), 0);

        check("default OpenGL mip keeps the original voxel format", () -> {
            var section = column(stone, water, water, 0, 14, null);
            WorldConversionFactory.mipSection(section, mapper);
            if ((section.get(1, 0, 7, 0) & 31) != 0) throw new AssertionError("Metal height bits entered OpenGL mip");
        });
        me.cortex.voxy.common.world.other.Mipper.enableSurfaceRule("Metal");

        // Every top height in a chunk section, including sea level (local y=14 => world y=62).
        for (long fluid : new long[]{water, lava}) for (int fluidTop = 0; fluidTop < 16; fluidTop++) {
            final int top = fluidTop;
            check((fluid == water ? "water" : "lava") + " surface at local y=" + top + " is identical at LOD 0-4", () -> {
                var section = column(stone, fluid, fluid, -1, top, null);
                WorldConversionFactory.mipSection(section, mapper);
                for (int lvl = 0; lvl <= 4; lvl++) {
                    int rendered = renderedFluidTop(mapper, section, lvl, 0, 0);
                    if (rendered != top + 1) throw new AssertionError("lod " + lvl + " fluid top " + rendered + " expected " + (top + 1));
                }
            });
        }

        check("waterlogged kelp at the sea surface keeps the sea-level height", () -> {
            var section = column(stone, water, kelp, 3, 14, null);
            WorldConversionFactory.mipSection(section, mapper);
            for (int lvl = 1; lvl <= 4; lvl++) {
                int rendered = renderedFluidTop(mapper, section, lvl, 0, 0);
                if (rendered != 15) throw new AssertionError("lod " + lvl + " fluid top " + rendered);
            }
        });

        check("mixed column heights keep the highest surface inside each coarse cell", () -> {
            var section = column(stone, water, water, 1, 0, new int[]{12, 10});
            WorldConversionFactory.mipSection(section, mapper);
            for (int lvl = 1; lvl <= 4; lvl++) {
                int rendered = renderedFluidTop(mapper, section, lvl, 0, 0);
                if (rendered != 13) throw new AssertionError("lod " + lvl + " fluid top " + rendered);
            }
        });

        for (int floorTop = 0; floorTop < 14; floorTop++) {
            final int floor = floorTop;
            check("sea at local y=14 over a seafloor at y=" + floor + " stays water at every LOD", () -> {
                var section = column(stone, water, water, floor, 14, null);
                WorldConversionFactory.mipSection(section, mapper);
                for (int lvl = 1; lvl <= 4; lvl++) {
                    int rendered = renderedFluidTop(mapper, section, lvl, 0, 0);
                    if (rendered != 15) throw new AssertionError("lod " + lvl + " fluid top " + rendered);
                    long topCell = section.get(lvl, 0, (16 >> lvl) - 1, 0);
                    if (!Mapper.isAir(topCell) && !hasFluid(mapper, topCell))
                        throw new AssertionError("lod " + lvl + " top cell became solid above the sea");
                }
            });
        }

        check("shoreline land in the upper half of a coarse cell stays land", () -> {
            var section = VoxelizedSection.createEmpty();
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) {
                boolean land = x == 0 && z == 0;
                section.section[idx(x, y, z)] = land ? (y <= 15 ? stone : 0) : (y <= 14 ? water : 0xF0L << 56);
            }
            WorldConversionFactory.mipSection(section, mapper);
            for (int lvl = 1; lvl <= 4; lvl++) {
                long topCell = section.get(lvl, 0, (16 >> lvl) - 1, 0);
                if (Mapper.getBlockId(topCell) != Mapper.getBlockId(stone)) throw new AssertionError("lod " + lvl + " lost the land cell");
            }
        });

        check("non-fluid coarse voxels carry no surface data", () -> {
            var section = column(stone, water, water, 9, 14, null);
            WorldConversionFactory.mipSection(section, mapper);
            for (int i = 0; i < section.section.length; i++) {
                long id = section.section[i];
                if (!hasFluid(mapper, id) && (id & 0x7FFFFFFL) != 0) throw new AssertionError("index " + i + " = " + Long.toHexString(id));
            }
        });

        check("coarse surface data survives world insertion and storage round trip", () -> {
            var section = column(stone, water, water, 3, 14, null);
            section.setPosition(-3, 3, 5);
            WorldConversionFactory.mipSection(section, mapper);
            int lvl = 2;
            var all = new WorldSection[5];
            for (int level = 0; level < 5; level++)
                all[level] = engine.acquire(level, section.x >> (level + 1), section.y >> (level + 1), section.z >> (level + 1));
            var held = all[lvl];
            try {
                WorldUpdater.insertUpdate(engine, section);
                var copy = WorldSection._createRawUntrackedUnsafeSection(lvl, held.x, held.y, held.z);
                var serialized = SaveLoadSystem3.serialize(held);
                if (!SaveLoadSystem3.deserialize(copy, serialized)) throw new AssertionError("deserialize failed");
                int width = 16 >> lvl, mask = (1 << (lvl + 1)) - 1;
                int bx = (section.x & mask) * width, by = (section.y & mask) * width, bz = (section.z & mask) * width;
                long surface = copy._unsafeGetRawDataArray()[WorldSection.getIndex(bx, by + 3, bz)];
                if (!hasFluid(mapper, surface) || (surface & 0xF) != 1)
                    throw new AssertionError("persisted surface voxel " + Long.toHexString(surface));
            } finally {
                for (var level : all) { level.setNotDirty(); level.release(); }
            }
        });

        engine.free();
        if (failures != 0) { System.err.println(failures + " fluid surface seam regression(s) failed"); System.exit(1); }
    }
}
