# Testing changes to terrain rendering

Run `./gradlew verifyMetalTerrain remapJar` on an Apple Silicon Mac with Java 21.
The tests use generated scenes and an invisible graphics context. They do not open
a Minecraft save. Use the remapped jar from `build/libs` for play testing.

## Water and vegetation

Compare a shoreline and an inland lake from above, then from near water level.
The Metal surface rule records the height of each new coarse fluid surface.
Existing caches lack that detail. For old water cells crossing the default sea
level the renderer assumes a surface at Y 63. Custom worlds can override it
with `VOXY_LOD_SEA_SURFACE`. Other old water keeps the cell top until the
area is rebuilt. Ice and snow continue to use the upstream surface selection.

For flowers and grass, change vanilla render distance while looking at the
same patch from two directions. Check the width of individual flowers and
the gaps between blades. The nearest Voxy level uses two diagonal faces.
Coarser levels still omit plants by default.

## Lighting

Use Metal with smooth lighting on and shader packs off. Enable **Directional
LOD lighting** in Voxy settings and apply. Compare a wall and the ground beside
it in morning and afternoon light. The sunlit side should change. The effect
fades in rain and disappears at night. The option is off by default.

The short contact shadows use the same neighboring blocks as the corner shading.
They extend up to one block. Neighboring sections supply face borders only,
so diagonal neighbors across section corners are approximated as open space.
The default shading range covers levels 0 through 2. Set `VOXY_LOD_AO=0` at
launch to disable both the occupancy data and the shading for comparison.
