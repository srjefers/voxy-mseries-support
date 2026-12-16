//Common utility functions for decoding and operating on quads

vec3 swizzelDataAxis(uint axis, vec3 data) {
    //Metal fix: bool-select mix() overload miscompiles via SPIRV-Cross MSL (see frustum.glsl)
    return axis==1 ? data : (axis==0 ? data.xzy : data.zxy);
}

uint extractDetail(uvec2 encPos) {
    return encPos.x>>28;
}

ivec3 extractLoDPosition(uvec2 encPos) {
    //Metal fix: (v<<L)>>R sign-extension shifts miscompile via SPIR-V->MSL (see screenspace.glsl); bitfieldExtract is well-defined
    int y = bitfieldExtract(int(encPos.x), 20, 8);
    int x = bitfieldExtract(int(encPos.y), 4, 24);
    int z = bitfieldExtract(int(((encPos.x&((1u<<20)-1))<<4)|(encPos.y>>28)), 0, 24);
    return ivec3(x,y,z);
}

vec4 getFaceSize(uint faceData) {
    float EPSILON = 0.00005f;

    vec4 faceOffsetsSizes = extractFaceSizes(faceData);

    //Expand the quads by a very small amount (because of the subtraction after this also becomes an implicit add)
    faceOffsetsSizes.xz -= vec2(EPSILON);

    //Make the end relative to the start
    faceOffsetsSizes.yw -= faceOffsetsSizes.xz;

    return faceOffsetsSizes;
}


vec2 taaOffset = vec2(0);//TODO: compute this

struct QuadData {
    uvec4 attributeData;

    float lodScale;
    uint axis;
    //Used for computing the 4 corners of the quad
    vec3 basePoint;
    vec2 quadSizeAddin;
    vec2 uvCorner;
    //Quad origin in section-local cell units (ambient occlusion lookups)
    vec3 localBase;
    //Cross vegetation side face: the mesher emits only north and west faces, which become the two diagonals
    bool plantCross;
    vec3 cellOrigin;
};

// Preserve the horizontal crop used by the UVs. Only move the depth
// coordinate onto the diagonal, or narrow flowers stretch to cell width.
vec3 plantCrossPoint(in QuadData quad, vec3 point) {
    if (quad.axis == 1u) {
        point.z = quad.cellOrigin.z + (point.x - quad.cellOrigin.x);
    } else {
        point.x = quad.cellOrigin.x + quad.lodScale - (point.z - quad.cellOrigin.z);
    }
    return point;
}

uint makeQuadFlags(uint faceData, uint modelId, ivec2 quadSize, const in BlockModel model, uint face) {
    //bit: 0-use cuttout, 1-dont use mipmaps, 2|3-tint state, 4|6-face, 8|11-width, 12|15-height, 16|31-model id
    uint flags = 0;

    flags |= modelId<<16;//Model id
    flags |= (uint(quadSize.x-1)<<8)|(uint(quadSize.y-1)<<12);//quad size

    {//Cuttout
        flags |= faceHasAlphaCuttout(faceData);
        flags |= uint(any(greaterThan(quadSize, ivec2(1)))) & faceHasAlphaCuttoutOverride(faceData);
    }

    //TODO: remove, there is no non mip code path anymore
    //flags |= uint(!modelHasMipmaps(model))<<1;//Not mipmaps

    flags |= faceTintState(faceData)<<2;
    flags |= face<<4;//Face

    #ifdef VOXY_LOD_PLANT_EDGEFADE
    //Fork (Metal only, never defined on GL): bit 7 = plant cross model, for quads.frag's edge-on
    // plane fade. The fragment stage only has the model buffer in the PATCHED_SHADER path, so the
    // vertex stage (which always has it) forwards the flag in this unused bit.
    flags |= uint(modelIsPlantCross(model))<<7;
    #endif
    #ifdef VOXY_LOD_MIP_DISCARD
    //Fork (Metal only, never defined on GL): bit 1 (free since upstream dropped the non-mip path) =
    // bamboo stalk (H18), which quads.frag keeps out of the distance-mip alpha test.
    flags |= uint(modelIsBamboo(model))<<1;
    #endif

    return flags;
}

uint packVec4(vec4 vec) {
    uvec4 vec_=uvec4(vec*255)<<uvec4(24,16,8,0);
    return vec_.x|vec_.y|vec_.z|vec_.w;
}


#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face);
#endif

uvec3 makeRemainingAttributes(const in BlockModel model, const in Quad quad, uint lodLevel, uint face) {
    uvec3 attributes = uvec3(0);

    uint lighting = extractLightId(quad);

    //Apply model colour tinting
    uint tintColour = model.colourTint;

#ifdef VOXY_WLOG_TINT_FIX
    // Pale plant-field squares (2026-07-04): waterlogged plant models
    // (seagrass/kelp) inherit the water model's biome-LUT flag but bake no
    // colour provider, so the colour slot holds the uint(-1) sentinel;
    // colourData[uint(-1) + biomeId] wraps unsigned into ANOTHER model's LUT
    // entry (pale water blue), tinting every plant-field quad of the
    // double-sided opaque batch. Treat the sentinel as "no tint" instead of
    // indexing. Injected on the Metal path only; VOXY_WLOG_TINT_FIX=0 reverts.
    if (modelHasBiomeLUT(model) && tintColour != uint(-1)) {
        tintColour = colourData[tintColour + extractBiomeId(quad)];
    }
#else
    if (modelHasBiomeLUT(model)) {
        tintColour = colourData[tintColour + extractBiomeId(quad)];
    }
#endif

    #ifdef PATCHED_SHADER
    attributes.x = lighting;
    attributes.y = tintColour;
    #else
    bool isTranslucent = modelIsTranslucent(model);

    //afak, these are the same variable in vanilla, (i.e. shaded == ao)
    bool isShaded = modelIsShaded(model);
    bool hasAO = isShaded;

    vec4 tinting = getLighting(lighting);

    uint conditionalTinting = 0;
    if (tintColour != uint(-1)) {
        conditionalTinting = tintColour;
    }
#ifdef VOXY_WLOG_TINT_FIX
    else {
        // Sentinel survived to here (see the guard above): the quad's tinting
        // function may still fire in the fragment shader, and 0 would multiply
        // the texture to black — hand it neutral white instead.
        conditionalTinting = uint(-1);
    }
#endif

    uint addin = 0;
    if (!isTranslucent) {
        tinting.w = 0.0;
        //Encode the face, the lod level and
        uint encodedData = 0;
        encodedData |= face;
        encodedData |= (lodLevel<<3);
        encodedData |= uint(hasAO)<<6;
        addin = encodedData;
    }

    tinting.rgb *= computeDirectionalFaceTint(isShaded, face);

#ifdef VOXY_LOD_AO
    // Low light nibble is sky exposure. Keep torch-only surfaces and vegetation unchanged.
    if (isShaded && !modelIsPlantCross(model)) {
        uint sky = lighting & 15u;
        addin |= sky << 21;
        if (face == 4u || face == 5u) {
            float east = face == 5u ? 1.0 : -1.0;
            tinting.rgb *= 1.0 + east * voxyLodParams2.y * float(sky) * (0.1 / 15.0);
        }
    }
#endif
    attributes.x = packVec4(tinting);
    attributes.y = conditionalTinting;
    attributes.z = addin|(face<<8);
    #endif

    #ifdef VOXY_LOD_DIST_MIP
    // Distance-mip (Metal): the fragment stage needs the quad's LOD scale to
    // turn view distance into an atlas mip level. `addin` only carries the
    // lod level for OPAQUE quads (translucent leaves it 0, and quads.frag
    // adds interData.w&0xFF to alpha, so the low byte is off-limits). Pack it
    // in bits 16-18, which no reader touches on any backend. Applies to BOTH
    // the base and PATCHED (vx material) attribute layouts — PATCHED leaves
    // attributes.z at 0, and without these bits its dist-mip would compute
    // texel size with lodScale=1 and over-blur every far quad.
    attributes.z |= (lodLevel&7u)<<16;
    #endif

    #ifdef VOXY_LOD_BRIGHTNESS_LEAVES_ONLY
    // H4 (Metal): leaf model flag for the leaves-only LOD brightness in quads.frag, bit 20 (no other reader).
    attributes.z |= uint(modelIsLeaves(model))<<20;
    #endif

    return attributes;
}

void setupQuad(out QuadData quad, const in Quad rawQuad, uvec2 sPos, bool generateAttributes) {
    uint lodLevel = extractDetail(sPos);
    float lodScale = 1<<lodLevel;
    //Metal fix: '<<' on negative position ints is UB (see screenspace.glsl); use multiplication
    ivec3 baseSection = (extractLoDPosition(sPos)*(1<<lodLevel)) - baseSectionPos;

    uint face = extractFace(rawQuad);
    uint modelId = extractStateId(rawQuad);
    BlockModel model = modelData[modelId];
    uint faceData = model.faceData[face];
    ivec2 quadSize = extractSize(rawQuad);

    if (generateAttributes) {
        quad.attributeData.x = makeQuadFlags(faceData, modelId, quadSize, model, face);
        quad.attributeData.yzw = makeRemainingAttributes(model, rawQuad, lodLevel, face);
    }

    vec4 faceSize = getFaceSize(faceData);

    float depthOffset = extractFaceIndentation(faceData);
    #ifdef VOXY_LOD_ABS_INDENT
    // Metal fix (2026-07-03): the model-space indent gets multiplied by
    // lodScale below (basePoint = quadStart*lodScale), so an indented face —
    // the water surface at 1-0.1094 being the critical one — sat 0.109*2^L
    // blocks below its cell top at level L: parent water planes floated up
    // to ~0.9 blocks ABOVE child planes. Consequences: stacked translucent
    // planes double-blending into pale section-aligned veils, an exposed
    // see-through gap band at every LOD ring transition, and mid/far water
    // at the wrong world height. Divide by lodScale so the indent stays
    // ABSOLUTE (in blocks) at every level. Metal-only define
    // (VOXY_LOD_ABS_INDENT, kill switch =0); GL keeps upstream scaling.
    // H16: except flat blocks (snow layers, carpets, bottom slabs; model
    // flag 32, set only with VOXY_LOD_FLAT_HEIGHT on). Their side faces are
    // only as tall as the block (face bounds scale with the cell), so an
    // absolute top indent would leave a see-through slit of 0.875*(2^L - 1)
    // blocks between a coarse snow cell's short sides and its top. Keeping
    // the upstream scaling keeps that voxel a closed slab. Water is not flat
    // (fluids never get the flag) and stays absolute.
    // H18: bamboo (model flag 64, VOXY_LOD_BAMBOO) keeps the upstream scaling
    // too: its side faces sit at the stalk, 6.5/16 in from the walls, so the
    // scaled indent keeps a coarse cell's stalk at the cell centre; an absolute
    // one would put the four faces 6.5/16 of a block from the walls, a hollow
    // box (2^L - 0.8) blocks wide.
    if (!modelIsFlat(model) && !modelIsBamboo(model)) {
        depthOffset /= lodScale;
    }
    #endif
    // Coarse fluid surfaces: a level-L fluid cell spans 2^L blocks, but the source surface can sit
    // below its top. The mipper records that drop (in blocks, quad bits 42..45); lower the top plane
    // by it and end fluid walls at that same plane, so LOD rings and the vanilla boundary share one
    // water height instead of stepping up by up to 2^L-1 blocks.
    #ifdef VOXY_METAL_BI_FIX
    if (modelIsFluid(model)) {
        float surfaceDrop = float(extractFluidSurfaceGap(rawQuad))/lodScale;
        if (face == 1u) {
            depthOffset += surfaceDrop;
        } else if ((face>>1) != 0u) {
            bool vertical0 = (face>>1) == 2u;// X faces carry height in faceSize.xy, Z faces in faceSize.zw
            float wallStart = vertical0 ? faceSize.x : faceSize.z;
            float wallTop = wallStart + (vertical0 ? faceSize.y : faceSize.w);
            uint topData = model.faceData[1];
            if (topData != 0xFFFFFFFFu) {
                float topIndent = extractFaceIndentation(topData);
                #ifdef VOXY_LOD_ABS_INDENT
                topIndent /= lodScale;
                #endif
                wallTop = 1.0 - topIndent;
            }
            float wallSize = max(wallTop - surfaceDrop - wallStart, 0.0);
            if (vertical0) {
                faceSize.y = wallSize;
            } else {
                faceSize.w = wallSize;
            }
        }
    }
    #endif
    #ifdef USE_SINGLE_TRI
    faceSize *= 2;
    #endif
    vec3 cellPos = extractPos(rawQuad);
    vec3 quadStart = cellPos + swizzelDataAxis(face>>1, vec3(faceSize.xz, mix(depthOffset, 1-depthOffset, float(face&1u))));

    quad.lodScale = lodScale;
    quad.localBase = quadStart;
    quad.plantCross = modelIsPlantCross(model) && (face>>1) != 0u;
    quad.cellOrigin = (cellPos*lodScale)+vec3(baseSection*32);
    quad.axis = face>>1;
    quad.basePoint = (quadStart*lodScale)+vec3(baseSection*32);//Metal fix: baseSection can be negative, see screenspace.glsl
    #if defined(VOXY_LOD_STEP_ALL) && defined(VOXY_LOD_ABS_INDENT)
    // Metal fix (2026-11-24, generalises the H10 water rule below to all
    // geometry): a cell at level L >= 1 ends on a multiple of 2^L, so its top
    // face sits 0..2^L-1 blocks above the real surface inside it (the Mipper
    // keeps the most opaque child, the cell top is the cell's top). Where the
    // level-0 ring or the vanilla edge meets level 1, the farther surface is
    // then 0-1 block HIGHER than the nearer one: a step up facing the camera
    // whose riser nobody meshes (each level culls its border faces against its
    // own same-level neighbour), so the gap showed what lies behind as a thin
    // "stair" line along the ring's section edges — on the sea (H10: the unlit
    // seafloor) and on land (the owner saw it on snow). Shift every face of
    // levels >= 1 down one block, opaque and translucent alike, so the cell
    // stays closed: at the level-0/level-1 and vanilla/level-1 borders the
    // farther side is now never higher (excess 0..1 becomes -1..0), so any step
    // faces away from the camera and hides nothing; the sea lands on 62.89 at
    // every level, as with the water-only rule. Cost: level >= 1 terrain is
    // 0-1 block low instead of 0-1 block high (2^L - 2 at most above level 1),
    // at distances where a block is a pixel or less. Steps between two coarse
    // levels (1/2, 2/3...) are unchanged. VOXY_LOD_STEP=water keeps only the
    // H10 water rule, =0 (or VOXY_LOD_WATER_STEP=0) disables both.
    if (lodLevel != 0u && !modelIsFluid(model)) {
        quad.basePoint.y -= 1.0;
    }
    #elif defined(VOXY_LOD_WATER_STEP) && defined(VOXY_LOD_ABS_INDENT) && defined(TRANSLUCENT)
    // Metal fix (H10, 2026-11-24): a water cell at level L >= 1 puts its
    // surface at its cell top minus the absolute indent, and coarse cells end
    // on multiples of 2^L. The sea (top block y = 62) sits at 62.89 at level 0
    // and in vanilla but at 63.89 at every level >= 1: a 1-block step up away
    // from the camera at the level-0/level-1 ring (and at the vanilla edge
    // where level 1 starts). Its riser is never meshed, so the step showed a
    // 1-pixel line of the unlit seafloor following the ring's section edges.
    // Drop indented (fluid) top faces of levels >= 1 by one block: the sea
    // lands on its real height at every level, and elsewhere the coarser,
    // farther level is never higher than the finer one, so any remaining
    // step faces away from the camera and hides nothing.
    // VOXY_LOD_WATER_STEP=0 reverts.
    if (face == 1u && lodLevel != 0u && !modelIsFluid(model) && depthOffset > 0.0) {
        quad.basePoint.y -= 1.0;
    }
    #endif
    #ifdef USE_SINGLE_TRI
    quad.quadSizeAddin = (faceSize.yw + (quadSize - 1)*2);
    #else
    quad.quadSizeAddin = faceSize.yw + quadSize - 1;
    #endif
    quad.uvCorner = faceSize.xz;
}

vec3 getQuadCornerLocal(in QuadData quad, uint cornerId) {
    return quad.localBase + swizzelDataAxis(quad.axis, vec3(quad.quadSizeAddin*vec2((cornerId>>1)&1u, cornerId&1u), 0));
}

vec4 getQuadCornerPos(in QuadData quad, uint cornerId) {
    vec2 cornerMask = vec2((cornerId>>1)&1u, cornerId&1u)*quad.lodScale;
    vec3 point = quad.basePoint + swizzelDataAxis(quad.axis,vec3(quad.quadSizeAddin*cornerMask,0));
    if (quad.plantCross) point = plantCrossPoint(quad, point);
    vec4 pos = MVP * vec4(point, 1.0f);
    pos.xy += taaOffset*pos.w;
    return pos;
}

#ifndef USE_NV_BARRY
vec2 getCornerUV(const in QuadData quad, uint cornerId) {
    return quad.uvCorner + quad.quadSizeAddin*vec2((cornerId>>1)&1u, cornerId&1u);
}
#endif

#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face) {
    //Apply face tint
    if (isShaded) {
        //just index on a const array with the face as an index, will be much faster
        // or use a vector and select/sum
        // but per face might be easier?


        if ((face>>1) == 1) {//NORTH, SOUTH
            return Z_AXIS_FACE_TINT;
        } else if ((face>>1) == 2) {//EAST, WEST
            return X_AXIS_FACE_TINT;
        } else if (face == 1) {//UP
            return UP_FACE_TINT;
        }
        //DOWN
        return DOWN_FACE_TINT;
    } else {
        return NO_SHADE_FACE_TINT;
    }
}
#endif