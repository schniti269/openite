package dev.schniti.lodseedgen.gpu;

import net.minecraft.client.multiplayer.ClientLevel;
import org.lwjgl.opengl.GL46;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Clean-room MIT toroidal 128x128 chunk-handoff mask texture (GL_R8).
 * Tracks which exact Minecraft chunk columns (cx, cz) are actually loaded around the camera,
 * so LOD terrain yields pixel-for-pixel to real chunks (including translucent ocean water)
 * without ever leaving an empty void ring around the player.
 */
public final class ChunkHandoffMask implements AutoCloseable {
    public static final int SIZE = 128;
    public static final int MASK = SIZE - 1;

    private final byte[] cells = new byte[SIZE * SIZE];
    private final byte[] uploaded = new byte[SIZE * SIZE];
    private final ByteBuffer staging = ByteBuffer.allocateDirect(SIZE * SIZE).order(ByteOrder.nativeOrder());
    private int textureId = 0;

    public void initGpuTexture() {
        if (textureId != 0) {
            return;
        }
        textureId = GL46.glCreateTextures(GL46.GL_TEXTURE_2D);
        GL46.glTextureStorage2D(textureId, 1, GL46.GL_R8, SIZE, SIZE);
        GL46.glTextureParameteri(textureId, GL46.GL_TEXTURE_MIN_FILTER, GL46.GL_NEAREST);
        GL46.glTextureParameteri(textureId, GL46.GL_TEXTURE_MAG_FILTER, GL46.GL_NEAREST);
        uploadBuffer();
    }

    public void update(ClientLevel level, double camX, double camZ, int maxRadiusChunks) {
        Arrays.fill(cells, (byte) 0);
        if (level != null) {
            int cx = Math.floorDiv((int) Math.floor(camX), 16);
            int cz = Math.floorDiv((int) Math.floor(camZ), 16);
            int reach = Math.min(SIZE / 2 - 2, Math.max(4, maxRadiusChunks + 2));
            var source = level.getChunkSource();
            for (int dz = -reach; dz <= reach; dz++) {
                for (int dx = -reach; dx <= reach; dx++) {
                    int x = cx + dx;
                    int z = cz + dz;
                    var chunk = source.getChunkNow(x, z);
                    if (chunk != null && !chunk.isEmpty()) {
                        cells[(x & MASK) + ((z & MASK) * SIZE)] = (byte) 255;
                    }
                }
            }
        }
        if (!Arrays.equals(cells, uploaded)) {
            System.arraycopy(cells, 0, uploaded, 0, cells.length);
            uploadBuffer();
        }
    }

    private void uploadBuffer() {
        if (textureId == 0) {
            return;
        }
        staging.clear();
        staging.put(uploaded);
        staging.flip();
        int prevAlign = GL46.glGetInteger(GL46.GL_UNPACK_ALIGNMENT);
        int prevRowLen = GL46.glGetInteger(GL46.GL_UNPACK_ROW_LENGTH);
        int prevSkipPx = GL46.glGetInteger(GL46.GL_UNPACK_SKIP_PIXELS);
        int prevSkipRows = GL46.glGetInteger(GL46.GL_UNPACK_SKIP_ROWS);
        GL46.glPixelStorei(GL46.GL_UNPACK_ALIGNMENT, 1);
        GL46.glPixelStorei(GL46.GL_UNPACK_ROW_LENGTH, 0);
        GL46.glPixelStorei(GL46.GL_UNPACK_SKIP_PIXELS, 0);
        GL46.glPixelStorei(GL46.GL_UNPACK_SKIP_ROWS, 0);
        GL46.glTextureSubImage2D(textureId, 0, 0, 0, SIZE, SIZE, GL46.GL_RED, GL46.GL_UNSIGNED_BYTE, staging);
        GL46.glPixelStorei(GL46.GL_UNPACK_ALIGNMENT, prevAlign);
        GL46.glPixelStorei(GL46.GL_UNPACK_ROW_LENGTH, prevRowLen);
        GL46.glPixelStorei(GL46.GL_UNPACK_SKIP_PIXELS, prevSkipPx);
        GL46.glPixelStorei(GL46.GL_UNPACK_SKIP_ROWS, prevSkipRows);
    }

    public int getTextureId() {
        return textureId;
    }

    @Override
    public void close() {
        if (textureId != 0) {
            GL46.glDeleteTextures(textureId);
            textureId = 0;
        }
    }
}
