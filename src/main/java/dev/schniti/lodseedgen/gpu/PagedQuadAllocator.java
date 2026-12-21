package dev.schniti.lodseedgen.gpu;

/**
 * PagedAttention-inspired fixed-size GPU quad pool allocator.
 * Divides QuadPool VRAM into 2 KB pages (256 packed 64-bit quads per page) mapped via a
 * GPU page-table SSBO to eliminate fragmentation during Zone 2 iterative refinement.
 */
public interface PagedQuadAllocator {
    int QUADS_PER_PAGE = 256;
    int BYTES_PER_QUAD = 8;
    int PAGE_SIZE_BYTES = QUADS_PER_PAGE * BYTES_PER_QUAD; // 2048 bytes (2 KB)

    /** Allocates enough 2 KB pages for quadCount quads and returns their page indices. */
    int[] allocatePages(long brickKey, int quadCount);

    /** Frees pages belonging to an evicted or replaced brick back to the free list. */
    void freePages(long brickKey);

    /** Returns total VRAM currently committed to QuadPool pages (bytes). */
    long getUsedBytes();

    /** Returns hard VRAM budget cap (bytes). */
    long getBudgetBytes();
}
