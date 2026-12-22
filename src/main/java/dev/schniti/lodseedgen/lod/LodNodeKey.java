package dev.schniti.lodseedgen.lod;

/**
 * Packed 64-bit spatial key for an LOD octree node.
 *
 * Bit layout (64 bits total):
 * - Bits 60..63 (4 bits): LOD level (0..15, where voxel size = 2^level blocks)
 * - Bits 40..59 (20 bits): signed X coordinate (range -524,288..524,287)
 * - Bits 20..39 (20 bits): signed Z coordinate (range -524,288..524,287)
 * - Bits  0..19 (20 bits): signed Y coordinate (range -524,288..524,287)
 */
public final class LodNodeKey {
    private static final long COORD_MASK = 0xFFFFFL; // 20 bits
    private static final int COORD_BIAS = 1 << 19;   // 524,288

    private LodNodeKey() {}

    public static long pack(int lodLevel, int x, int y, int z) {
        long l = ((long) (lodLevel & 0xF)) << 60;
        long px = ((long) (x + COORD_BIAS) & COORD_MASK) << 40;
        long pz = ((long) (z + COORD_BIAS) & COORD_MASK) << 20;
        long py = ((long) (y + COORD_BIAS) & COORD_MASK);
        return l | px | pz | py;
    }

    public static int unpackLod(long key) {
        return (int) ((key >>> 60) & 0xFL);
    }

    public static int unpackX(long key) {
        return (int) ((key >>> 40) & COORD_MASK) - COORD_BIAS;
    }

    public static int unpackZ(long key) {
        return (int) ((key >>> 20) & COORD_MASK) - COORD_BIAS;
    }

    public static int unpackY(long key) {
        return (int) (key & COORD_MASK) - COORD_BIAS;
    }

    public static long parent(long key) {
        return pack(
            unpackLod(key) + 1,
            unpackX(key) >> 1,
            unpackY(key) >> 1,
            unpackZ(key) >> 1
        );
    }

    /** World-space step size in blocks for a single voxel at this LOD level. */
    public static int voxelSizeBlocks(int lodLevel) {
        return 1 << lodLevel;
    }

    /** World-space edge size in blocks of a 32x32x32 brick at this LOD level. */
    public static int brickWorldSizeBlocks(int lodLevel) {
        return LodOctreeManager.SECTION_VOXELS * voxelSizeBlocks(lodLevel);
    }

    public static int worldOriginX(long key) {
        return unpackX(key) * brickWorldSizeBlocks(unpackLod(key));
    }

    public static int worldOriginY(long key) {
        return unpackY(key) * brickWorldSizeBlocks(unpackLod(key));
    }

    public static int worldOriginZ(long key) {
        return unpackZ(key) * brickWorldSizeBlocks(unpackLod(key));
    }
}
