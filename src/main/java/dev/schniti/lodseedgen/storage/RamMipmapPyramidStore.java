package dev.schniti.lodseedgen.storage;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.gpu.QuantizedBrickPool;
import dev.schniti.lodseedgen.lod.LodNodeKey;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tier B of the v0.3 Sparse Virtual Mipmap Pyramid:
 * Off-Heap System RAM Brick Store backed by Java 25 Foreign Function & Memory API (MemorySegment).
 *
 * Holds real 1x1 surface bricks (LOD 0, Stages 1-5 + player edits) and their bottom-up mip-pooled
 * parents (LOD 1..3) inside R_ram (default 256 chunks) completely off the JVM heap (zero GC pauses)
 * and decoupled from the 2.2 GB VRAM L1 render cache.
 */
public final class RamMipmapPyramidStore implements AutoCloseable {
    public static final int BRICK_VOXELS = QuantizedBrickPool.BRICK_VOXELS; // 32*32*32 = 32,768
    public static final long BRICK_BYTES = (long) BRICK_VOXELS * Integer.BYTES; // 131,072 bytes (128 KB)
    public static final int DEFAULT_R_RAM_CHUNKS = 256;

    private final Arena arena;
    private final MemorySegment slab;
    private final int maxSlots;
    private final int[] freeStack;
    private int freeTop;
    private final LinkedHashMap<Long, Integer> keyToSlot;
    private final int rRamChunks;

    public RamMipmapPyramidStore(int ramBudgetMb, int rRamChunks) {
        this.rRamChunks = Math.max(64, rRamChunks);
        long budgetBytes = Math.max(64L, Math.min(4096L, ramBudgetMb)) * 1024L * 1024L;
        this.maxSlots = (int) Math.max(256L, budgetBytes / BRICK_BYTES);
        this.arena = Arena.ofShared();
        this.slab = arena.allocate((long) maxSlots * BRICK_BYTES, 64L);
        this.freeStack = new int[maxSlots];
        for (int i = 0; i < maxSlots; i++) {
            freeStack[i] = maxSlots - 1 - i;
        }
        this.freeTop = maxSlots;
        this.keyToSlot = new LinkedHashMap<>(Math.min(maxSlots, 8192), 0.75f, true);
        LodSeedGenClient.LOGGER.info(
                "Tier B Off-Heap MemorySegment RAM Pyramid initialized: {} MB ({} brick slots, R_ram={}c)",
                ((long) maxSlots * BRICK_BYTES) / (1024L * 1024L), maxSlots, this.rRamChunks);
    }

    public int getRRamChunks() {
        return rRamChunks;
    }

    public synchronized int getResidentCount() {
        return keyToSlot.size();
    }

    public int getMaxSlots() {
        return maxSlots;
    }

    public long getUsedBytes() {
        return (long) getResidentCount() * BRICK_BYTES;
    }

    public synchronized boolean contains(long nodeKey) {
        return keyToSlot.containsKey(nodeKey);
    }

    /** Stores a 32x32x32 packed uint32 brick into off-heap System RAM (evicting LRU slot if full). */
    public synchronized int putBrick(long nodeKey, int[] voxels32k) {
        if (voxels32k == null || voxels32k.length < BRICK_VOXELS) return -1;
        int slot = allocateOrGetSlot(nodeKey);
        MemorySegment dst = slab.asSlice((long) slot * BRICK_BYTES, BRICK_BYTES);
        MemorySegment.copy(voxels32k, 0, dst, ValueLayout.JAVA_INT, 0L, BRICK_VOXELS);
        return slot;
    }

    /** Copies a brick directly from a native/direct ByteBuffer into off-heap System RAM. */
    public synchronized int putBrick(long nodeKey, ByteBuffer srcDirectBuf) {
        if (srcDirectBuf == null || srcDirectBuf.remaining() < BRICK_BYTES) return -1;
        int slot = allocateOrGetSlot(nodeKey);
        MemorySegment dst = slab.asSlice((long) slot * BRICK_BYTES, BRICK_BYTES);
        MemorySegment src = MemorySegment.ofBuffer(srcDirectBuf);
        MemorySegment.copy(src, 0L, dst, 0L, BRICK_BYTES);
        return slot;
    }

    /** Zero-allocation copy from off-heap System RAM directly into a mapped PCIe staging ByteBuffer. */
    public synchronized boolean copyBrickToStaging(long nodeKey, ByteBuffer dstMappedStaging, long dstByteOffset) {
        Integer slot = keyToSlot.get(nodeKey);
        if (slot == null) return false;
        MemorySegment src = slab.asSlice((long) slot * BRICK_BYTES, BRICK_BYTES);
        MemorySegment dst = MemorySegment.ofBuffer(dstMappedStaging);
        MemorySegment.copy(src, 0L, dst, dstByteOffset, BRICK_BYTES);
        return true;
    }

    /** Returns true if at least one of the 8 child bricks for (parentLod, px, py, pz) is in Tier B RAM. */
    public synchronized boolean hasAnyChild(long parentKey) {
        int lod = LodNodeKey.unpackLod(parentKey);
        if (lod <= 0) return false;
        int px = LodNodeKey.unpackX(parentKey);
        int py = LodNodeKey.unpackY(parentKey);
        int pz = LodNodeKey.unpackZ(parentKey);
        for (int oz = 0; oz < 2; oz++) {
            for (int oy = 0; oy < 2; oy++) {
                for (int ox = 0; ox < 2; ox++) {
                    long ck = LodNodeKey.pack(lod - 1, (px << 1) + ox, (py << 1) + oy, (pz << 1) + oz);
                    if (keyToSlot.containsKey(ck)) return true;
                }
            }
        }
        return false;
    }

    public synchronized void clear() {
        keyToSlot.clear();
        for (int i = 0; i < maxSlots; i++) {
            freeStack[i] = maxSlots - 1 - i;
        }
        freeTop = maxSlots;
    }

    private int allocateOrGetSlot(long nodeKey) {
        Integer existing = keyToSlot.get(nodeKey);
        if (existing != null) {
            return existing;
        }
        int slot;
        if (freeTop > 0) {
            slot = freeStack[--freeTop];
        } else {
            // Evict least-recently-used brick from Tier B RAM
            var it = keyToSlot.entrySet().iterator();
            Map.Entry<Long, Integer> eldest = it.next();
            slot = eldest.getValue();
            it.remove();
        }
        keyToSlot.put(nodeKey, slot);
        return slot;
    }

    @Override
    public synchronized void close() {
        keyToSlot.clear();
        arena.close();
    }
}
