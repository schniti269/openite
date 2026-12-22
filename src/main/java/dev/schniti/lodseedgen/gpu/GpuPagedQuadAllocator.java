package dev.schniti.lodseedgen.gpu;

import org.lwjgl.opengl.GL46;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Concrete PagedAttention-inspired GPU quad pool allocator.
 * Manages fixed 2 KB pages (256 packed uint64_t quads each) with zero fragmentation
 * and optional OpenGL 4.6 SSBO backing.
 */
public final class GpuPagedQuadAllocator implements PagedQuadAllocator, AutoCloseable {
    private final long budgetBytes;
    private final int totalPages;
    private final Deque<Integer> freePages = new ArrayDeque<>();
    private final Map<Long, int[]> brickPages = new HashMap<>();

    private int quadPoolSsboId = 0;
    private int pageTableSsboId = 0;
    private int usedPages = 0;

    public GpuPagedQuadAllocator(long budgetBytes) {
        if (budgetBytes < PAGE_SIZE_BYTES) {
            throw new IllegalArgumentException("budgetBytes must hold at least one 2 KB page");
        }
        this.budgetBytes = budgetBytes;
        this.totalPages = (int) Math.min(Integer.MAX_VALUE / 4, budgetBytes / PAGE_SIZE_BYTES);
        for (int i = 0; i < totalPages; i++) {
            freePages.addLast(i);
        }
    }

    /** Allocates the backing OpenGL 4.6 QuadPool and PageTable SSBOs. Call on render thread. */
    public void initGpuBuffers() {
        if (quadPoolSsboId != 0) {
            return;
        }
        long quadBytes = (long) totalPages * PAGE_SIZE_BYTES;
        quadPoolSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(quadPoolSsboId, quadBytes, GL46.GL_DYNAMIC_STORAGE_BIT);

        long pageTableBytes = (long) totalPages * Integer.BYTES;
        pageTableSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(pageTableSsboId, pageTableBytes, GL46.GL_DYNAMIC_STORAGE_BIT);

        // Initialize identity page mapping so GPU mesher writes stay directly readable with zero CPU upload
        int[] identity = new int[totalPages];
        for (int i = 0; i < totalPages; i++) {
            identity[i] = i;
        }
        GL46.glNamedBufferSubData(pageTableSsboId, 0L, identity);
    }

    @Override
    public int[] allocatePages(long brickKey, int quadCount) {
        freePages(brickKey);
        if (quadCount <= 0) {
            return new int[0];
        }
        int needed = (quadCount + QUADS_PER_PAGE - 1) / QUADS_PER_PAGE;
        if (needed > freePages.size()) {
            throw new OutOfMemoryError("GpuPagedQuadAllocator exhausted: need " + needed
                    + " pages, free " + freePages.size() + " (budget " + (budgetBytes / (1024 * 1024)) + " MB)");
        }
        int[] pages = new int[needed];
        for (int i = 0; i < needed; i++) {
            pages[i] = freePages.removeFirst();
        }
        brickPages.put(brickKey, pages);
        usedPages += needed;
        return pages;
    }

    @Override
    public void freePages(long brickKey) {
        int[] released = brickPages.remove(brickKey);
        if (released == null) {
            return;
        }
        for (int page : released) {
            freePages.addFirst(page);
        }
        usedPages -= released.length;
    }

    public boolean canAllocate(int quadCount) {
        if (quadCount <= 0) {
            return true;
        }
        int needed = (quadCount + QUADS_PER_PAGE - 1) / QUADS_PER_PAGE;
        return needed <= freePages.size();
    }

    public int[] getPages(long brickKey) {
        return brickPages.get(brickKey);
    }

    @Override
    public long getUsedBytes() {
        return (long) usedPages * PAGE_SIZE_BYTES;
    }

    @Override
    public long getBudgetBytes() {
        return budgetBytes;
    }

    public int getTotalPages() {
        return totalPages;
    }

    public int getUsedPages() {
        return usedPages;
    }

    public int getQuadPoolSsboId() {
        return quadPoolSsboId;
    }

    public int getPageTableSsboId() {
        return pageTableSsboId;
    }

    @Override
    public void close() {
        if (quadPoolSsboId != 0) {
            GL46.glDeleteBuffers(quadPoolSsboId);
            quadPoolSsboId = 0;
        }
        if (pageTableSsboId != 0) {
            GL46.glDeleteBuffers(pageTableSsboId);
            pageTableSsboId = 0;
        }
    }
}
