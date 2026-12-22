package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.lod.BrickState;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import org.lwjgl.opengl.GL46;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Manages the std430 BrickGpuMeta SSBO (48 bytes per brick, matching shaders/include/lod_common.glsl).
 *
 * Layout:
 *   ivec4 originAndLod       (16 bytes): xyz = world origin (blocks), w = LOD level (0..5)
 *   uvec4 pageAndCounts      (16 bytes): x = firstPageTableIdx, y = totalQuads, z = voxelSlot, w = flags
 *   uvec4 provenanceAndTime  (16 bytes): x = provenance rank, y = generationEpoch, z = fadeStartMs, w = bucketMask
 */
public final class BrickMetaTable implements AutoCloseable {
    public static final int STRIDE_BYTES = 48;

    private final int maxBricks;
    private int ssboId;
    private int uploadedCount;
    private final ByteBuffer staging;

    public BrickMetaTable(int maxBricks) {
        this.maxBricks = maxBricks;
        this.staging = ByteBuffer.allocateDirect(STRIDE_BYTES).order(ByteOrder.nativeOrder());
    }

    public void initGpuBuffer() {
        if (ssboId != 0) {
            return;
        }
        ssboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(ssboId, (long) maxBricks * STRIDE_BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);
    }

    public void uploadBrick(int index, BrickState state, boolean valid) {
        if (ssboId == 0 || index < 0 || index >= maxBricks) {
            return;
        }
        long key = state.nodeKey;
        staging.clear();
        // originAndLod
        staging.putInt(LodNodeKey.worldOriginX(key));
        staging.putInt(LodNodeKey.worldOriginY(key));
        staging.putInt(LodNodeKey.worldOriginZ(key));
        staging.putInt(LodNodeKey.unpackLod(key));
        // pageAndCounts
        staging.putInt(Math.max(0, state.firstPageTableIndex));
        staging.putInt(Math.max(0, state.quadCount));
        staging.putInt(Math.max(0, state.voxelSlot));
        int flags = (valid ? 1 : 0) | (state.visible ? 2 : 0);
        staging.putInt(flags);
        // provenanceAndTime
        staging.putInt(state.provenance.rank);
        staging.putInt(state.generationEpoch);
        staging.putInt((int) (state.fadeStartMs & 0xFFFFFFFFL));
        staging.putInt(0xFF);
        staging.flip();

        GL46.glNamedBufferSubData(ssboId, (long) index * STRIDE_BYTES, staging);
        if (index + 1 > uploadedCount) {
            uploadedCount = index + 1;
        }
    }

    public void resetCount() {
        uploadedCount = 0;
    }

    public int getSsboId() {
        return ssboId;
    }

    public int getUploadedCount() {
        return uploadedCount;
    }

    @Override
    public void close() {
        if (ssboId != 0) {
            GL46.glDeleteBuffers(ssboId);
            ssboId = 0;
        }
    }
}
