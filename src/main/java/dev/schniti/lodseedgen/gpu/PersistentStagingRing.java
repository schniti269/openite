package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.LodSeedGenClient;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL46;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Persistent Coherent Mapped PCIe Staging Ring (GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT).
 *
 * Streams 32x32x32 brick payloads (128 KB each) from Tier B Off-Heap MemorySegment RAM to GPU SSBOs
 * with ZERO synchronous glBufferSubData stalls, fenced per ring slot with glFenceSync.
 */
public final class PersistentStagingRing implements AutoCloseable {
    public static final int RING_SLOTS = 32; // 32 * 128 KB = 4 MB persistent mapped PCIe ring
    public static final int SLOT_BYTES = QuantizedBrickPool.BRICK_VOXELS * Integer.BYTES;
    private static final long TOTAL_BYTES = (long) RING_SLOTS * SLOT_BYTES;

    private int bufferId = 0;
    private ByteBuffer mappedBuffer = null;
    private final long[] slotFences = new long[RING_SLOTS];
    private int cursor = 0;

    public void init() {
        if (bufferId != 0) return;
        int flags = GL44.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
        bufferId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(bufferId, TOTAL_BYTES, flags);
        mappedBuffer = GL46.glMapNamedBufferRange(bufferId, 0L, TOTAL_BYTES, flags);
        if (mappedBuffer != null) {
            mappedBuffer.order(ByteOrder.nativeOrder());
        }
        LodSeedGenClient.LOGGER.info("Allocated Persistent Mapped PCIe Staging Ring: {} MB ({} x 128 KB slots)",
                TOTAL_BYTES / (1024L * 1024L), RING_SLOTS);
    }

    public boolean isReady() {
        return bufferId != 0 && mappedBuffer != null;
    }

    public int getBufferId() {
        return bufferId;
    }

    /** Acquires the next available ring slot (waiting only if the GPU is >32 uploads behind). */
    public int acquireSlot() {
        int slot = cursor;
        cursor = (cursor + 1) % RING_SLOTS;
        long fence = slotFences[slot];
        if (fence != 0L) {
            int res = GL32.glClientWaitSync(fence, 0, 0L);
            if (res == GL32.GL_TIMEOUT_EXPIRED) {
                GL32.glClientWaitSync(fence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 5_000_000L);
            }
            GL32.glDeleteSync(fence);
            slotFences[slot] = 0L;
        }
        return slot;
    }

    public ByteBuffer getMappedBuffer() {
        return mappedBuffer;
    }

    public long getSlotByteOffset(int slot) {
        return (long) slot * SLOT_BYTES;
    }

    /** Issues an async GPU-side DMA copy from the persistent staging slot into the target SSBO and arms a fence. */
    public void copySlotToSsbo(int ringSlot, int dstSsboId, long dstByteOffset) {
        GL46.glCopyNamedBufferSubData(bufferId, dstSsboId, getSlotByteOffset(ringSlot), dstByteOffset, SLOT_BYTES);
        slotFences[ringSlot] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    }

    @Override
    public void close() {
        for (int i = 0; i < RING_SLOTS; i++) {
            if (slotFences[i] != 0L) {
                GL32.glDeleteSync(slotFences[i]);
                slotFences[i] = 0L;
            }
        }
        if (bufferId != 0) {
            if (mappedBuffer != null) {
                GL46.glUnmapNamedBuffer(bufferId);
                mappedBuffer = null;
            }
            GL46.glDeleteBuffers(bufferId);
            bufferId = 0;
        }
    }
}
