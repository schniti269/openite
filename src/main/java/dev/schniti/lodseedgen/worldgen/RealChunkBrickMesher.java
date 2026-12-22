package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.gpu.UnifiedLodRenderer;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Clean-room MIT Lossless 1x1x1 Real-Chunk Brick Mesher (Zone 2 Nvidium Hybrid Cache).
 *
 * Whenever all 4 real LevelChunks (2x2 chunks = 32x32 blocks) belonging to a LOD 0 brick column (bx, bz)
 * are loaded on the client, meshes the EXACT real BlockStates (trees, leaves, houses, cliffs, water, player builds)
 * on background worker threads into the identical 8-byte uint64_t packLodQuad format used by the GPU renderer.
 *
 * Once uploaded, the brick is promoted to BrickProvenance.REAL_CACHED so GPU SeedGen NEVER overwrites it —
 * completely eliminating real-to-LOD-0 tree and terrain popping when flying away from visited areas!
 */
public final class RealChunkBrickMesher implements AutoCloseable {
    public record CompletedRealBrick(long brickKey, long[] quads) {}

    private static final int MIN_BY = 1; // Y = 32..63
    private static final int MAX_BY = 7; // Y = 224..255
    private static final int MAX_QUADS = UnifiedLodRenderer.MAX_QUADS_PER_BRICK;

    private final ExecutorService workers;
    private final Set<Long> capturedColumns = ConcurrentHashMap.newKeySet();
    private final Set<Long> queuedColumns = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<CompletedRealBrick> completedQueue = new ConcurrentLinkedQueue<>();
    private volatile ClientLevel activeLevel;

    public RealChunkBrickMesher() {
        this.workers = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "lodseedgen-real-mesher");
            t.setDaemon(true);
            return t;
        });
    }

    public void setActiveLevel(ClientLevel level) {
        if (this.activeLevel != level) {
            this.activeLevel = level;
            capturedColumns.clear();
            queuedColumns.clear();
            completedQueue.clear();
        }
    }

    public void clear() {
        capturedColumns.clear();
        queuedColumns.clear();
        completedQueue.clear();
    }

    /** Called when a real client chunk finishes loading; triggers capture of its 2x2-chunk LOD 0 brick column. */
    public void onClientChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (level == null) return;
        this.activeLevel = level;
        int bx = Math.floorDiv(chunkX, 2);
        int bz = Math.floorDiv(chunkZ, 2);
        tryEnqueueColumn(level, bx, bz);
    }

    /** Marks a column dirty (e.g., player block edit) so it re-meshes with the new real blocks. */
    public void invalidateColumn(ClientLevel level, int blockX, int blockZ) {
        if (level == null) return;
        int bx = Math.floorDiv(blockX, 32);
        int bz = Math.floorDiv(blockZ, 32);
        long colKey = packCol(bx, bz);
        capturedColumns.remove(colKey);
        tryEnqueueColumn(level, bx, bz);
    }

    private void tryEnqueueColumn(ClientLevel level, int bx, int bz) {
        long colKey = packCol(bx, bz);
        if (capturedColumns.contains(colKey) || !queuedColumns.add(colKey)) {
            return;
        }
        int cx0 = bx * 2;
        int cz0 = bz * 2;
        var src = level.getChunkSource();
        if (!src.hasChunk(cx0, cz0) || !src.hasChunk(cx0 + 1, cz0)
                || !src.hasChunk(cx0, cz0 + 1) || !src.hasChunk(cx0 + 1, cz0 + 1)) {
            queuedColumns.remove(colKey);
            return;
        }
        LevelChunk c00 = src.getChunkNow(cx0, cz0);
        LevelChunk c10 = src.getChunkNow(cx0 + 1, cz0);
        LevelChunk c01 = src.getChunkNow(cx0, cz0 + 1);
        LevelChunk c11 = src.getChunkNow(cx0 + 1, cz0 + 1);
        if (c00 == null || c10 == null || c01 == null || c11 == null) {
            queuedColumns.remove(colKey);
            return;
        }
        workers.submit(() -> {
            try {
                if (activeLevel != level) return;
                meshColumn(level, bx, bz, c00, c10, c01, c11);
                capturedColumns.add(colKey);
            } catch (Throwable t) {
                LodSeedGenClient.LOGGER.debug("RealChunkBrickMesher column ({},{}) skipped: {}", bx, bz, t.getMessage());
            } finally {
                queuedColumns.remove(colKey);
            }
        });
    }

    public CompletedRealBrick pollCompleted() {
        return completedQueue.poll();
    }

    public int getCapturedColumnCount() {
        return capturedColumns.size();
    }

    private void meshColumn(ClientLevel level, int bx, int bz,
                            LevelChunk c00, LevelChunk c10, LevelChunk c01, LevelChunk c11) {
        LevelChunk[] chunks = { c00, c10, c01, c11 };
        int baseX = bx * 32;
        int baseZ = bz * 32;
        int minBuildY = level.getMinY();
        int maxBuildY = minBuildY + level.getHeight();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        // Reusable per-brick 32x32x32 arrays + 8x8 biome grid (4-block quart resolution)
        short[] mats = new short[32 * 32 * 32];
        byte[] lights = new byte[32 * 32 * 32];
        int[] colBiome = new int[64];
        long[] outBuf = new long[MAX_QUADS];

        for (int by = MIN_BY; by <= MAX_BY; by++) {
            int baseY = by * 32;
            if (baseY + 32 <= minBuildY || baseY >= maxBuildY) continue;

            // Fast air-only skip across all 8 chunk sections (4 chunks x 2 vertical sections)
            boolean anyNonAir = false;
            for (int ci = 0; ci < 4 && !anyNonAir; ci++) {
                LevelChunkSection[] secs = chunks[ci].getSections();
                for (int sy = 0; sy < 2; sy++) {
                    int secIdx = ((baseY + sy * 16) - minBuildY) >> 4;
                    if (secIdx >= 0 && secIdx < secs.length && !secs[secIdx].hasOnlyAir()) {
                        anyNonAir = true;
                        break;
                    }
                }
            }
            if (!anyNonAir) {
                // Emit empty real brick so SeedGen doesn't leave floating artifacts in air!
                completedQueue.add(new CompletedRealBrick(LodNodeKey.pack(0, bx, by, bz), new long[0]));
                continue;
            }

            Arrays.fill(mats, (short) 0);
            Arrays.fill(lights, (byte) 0xF0);
            for (int gz = 0; gz < 8; gz++) {
                for (int gx = 0; gx < 8; gx++) {
                    mpos.set(baseX + gx * 4 + 2, Math.max(minBuildY, Math.min(maxBuildY - 1, baseY + 16)), baseZ + gz * 4 + 2);
                    colBiome[gz * 8 + gx] = LodSeedGenClient.lookupLiveBiomeIdx(level.getBiome(mpos).value());
                }
            }

            int solidCount = 0;
            for (int ly = 0; ly < 32; ly++) {
                int wy = baseY + ly;
                if (wy < minBuildY || wy >= maxBuildY) continue;
                int yOff = ly << 10;
                for (int lz = 0; lz < 32; lz++) {
                    int wz = baseZ + lz;
                    int czBit = (lz >= 16) ? 2 : 0;
                    int zOff = yOff | (lz << 5);
                    for (int lx = 0; lx < 32; lx++) {
                        int wx = baseX + lx;
                        LevelChunk ch = chunks[czBit | (lx >= 16 ? 1 : 0)];
                        mpos.set(wx, wy, wz);
                        BlockState st = ch.getBlockState(mpos);
                        if (st.isAir()) continue;
                        int mat = classifyMaterial(st);
                        if (mat == 0) continue;
                        int idx = zOff | lx;
                        mats[idx] = (short) mat;
                        int sky = level.getBrightness(LightLayer.SKY, mpos);
                        int blk = level.getBrightness(LightLayer.BLOCK, mpos);
                        lights[idx] = (byte) (((sky & 15) << 4) | (blk & 15));
                        solidCount++;
                    }
                }
            }

            if (solidCount == 0) {
                completedQueue.add(new CompletedRealBrick(LodNodeKey.pack(0, bx, by, bz), new long[0]));
                continue;
            }

            // Greedy 1D X-run meshing across all 6 faces (matches lod_common.glsl packLodQuad bit-for-bit!)
            int qCount = 0;
            for (int ly = 0; ly < 32 && qCount < MAX_QUADS; ly++) {
                int yOff = ly << 10;
                for (int lz = 0; lz < 32 && qCount < MAX_QUADS; lz++) {
                    int zOff = yOff | (lz << 5);

                    // Face 1 (+Y top) & Face 0 (-Y bottom) — greedy merged along X!
                    for (int face = 1; face >= 0 && qCount < MAX_QUADS; face--) {
                        int ny = (face == 1) ? (ly + 1) : (ly - 1);
                        int lx = 0;
                        while (lx < 32 && qCount < MAX_QUADS) {
                            int idx = zOff | lx;
                            int m = mats[idx];
                            if (m == 0 || isOccluded(mats, lx, ny, lz, m)) {
                                lx++;
                                continue;
                            }
                            int lt = lights[idx] & 0xFF;
                            int w = 1;
                            while (lx + w < 32) {
                                int nIdx = zOff | (lx + w);
                                if (mats[nIdx] != m || (lights[nIdx] & 0xFF) != lt || isOccluded(mats, lx + w, ny, lz, m)) {
                                    break;
                                }
                                w++;
                            }
                            int flags = (m == 4 || m == 14) ? 1 : 0;
                            int bIdx = colBiome[((lz >> 2) << 3) | (lx >> 2)];
                            outBuf[qCount++] = packLodQuad(face, w, 1, lx, ly, lz, m, bIdx, lt, flags);
                            lx += w;
                        }
                    }

                    // Face 2 (-Z North) & Face 3 (+Z South) — greedy merged along X!
                    for (int face = 2; face <= 3 && qCount < MAX_QUADS; face++) {
                        int nz = (face == 2) ? (lz - 1) : (lz + 1);
                        int lx = 0;
                        while (lx < 32 && qCount < MAX_QUADS) {
                            int idx = zOff | lx;
                            int m = mats[idx];
                            if (m == 0 || isOccluded(mats, lx, ly, nz, m)) {
                                lx++;
                                continue;
                            }
                            int lt = lights[idx] & 0xFF;
                            int w = 1;
                            while (lx + w < 32) {
                                int nIdx = zOff | (lx + w);
                                if (mats[nIdx] != m || (lights[nIdx] & 0xFF) != lt || isOccluded(mats, lx + w, ly, nz, m)) {
                                    break;
                                }
                                w++;
                            }
                            int flags = (m == 4 || m == 14) ? 1 : 0;
                            int bIdx = colBiome[((lz >> 2) << 3) | (lx >> 2)];
                            outBuf[qCount++] = packLodQuad(face, w, 1, lx, ly, lz, m, bIdx, lt, flags);
                            lx += w;
                        }
                    }

                    // Face 4 (-X West) & Face 5 (+X East)
                    for (int lx = 0; lx < 32 && qCount < MAX_QUADS; lx++) {
                        int idx = zOff | lx;
                        int m = mats[idx];
                        if (m == 0) continue;
                        int lt = lights[idx] & 0xFF;
                        int flags = (m == 4 || m == 14) ? 1 : 0;
                        int bIdx = colBiome[((lz >> 2) << 3) | (lx >> 2)];
                        if (!isOccluded(mats, lx - 1, ly, lz, m) && qCount < MAX_QUADS) {
                            outBuf[qCount++] = packLodQuad(4, 1, 1, lx, ly, lz, m, bIdx, lt, flags);
                        }
                        if (!isOccluded(mats, lx + 1, ly, lz, m) && qCount < MAX_QUADS) {
                            outBuf[qCount++] = packLodQuad(5, 1, 1, lx, ly, lz, m, bIdx, lt, flags);
                        }
                    }
                }
            }

            long[] exact = Arrays.copyOf(outBuf, qCount);
            completedQueue.add(new CompletedRealBrick(LodNodeKey.pack(0, bx, by, bz), exact));
        }
    }

    private static boolean isOccluded(short[] mats, int x, int y, int z, int selfMat) {
        if (x < 0 || x >= 32 || y < 0 || y >= 32 || z < 0 || z >= 32) {
            return false;
        }
        int nb = mats[(y << 10) | (z << 5) | x];
        if (nb == 0) return false;
        // Translucent water/ice only occludes identical translucent material
        if (nb == 4 || nb == 14) {
            return nb == selfMat;
        }
        // Flora/cross blocks don't occlude solid blocks
        if (nb >= 25 && nb <= 27) return false;
        return true;
    }

    private static int classifyMaterial(BlockState st) {
        Block b = st.getBlock();
        String id = b.toString().toLowerCase();
        if (id.contains("air") || id.contains("cave_air") || id.contains("void_air")) return 0;
        if (id.contains("water")) return 4;
        if (id.contains("lava")) return 7;
        if (id.contains("packed_ice") || id.contains("blue_ice") || id.contains("ice")) return 14;
        if (id.contains("snow")) return 3;
        if (id.contains("grass_block")) return 2;
        if (id.contains("short_grass") || id.contains("tall_grass") || id.contains("fern")) return 25;
        if (id.contains("dandelion") || id.contains("sunflower") || id.contains("wildflowers")) return 26;
        if (id.contains("poppy") || id.contains("tulip") || id.contains("rose") || id.contains("flower") || id.contains("allium") || id.contains("orchid")) return 27;
        if (id.contains("pumpkin") || id.contains("melon")) return 28;
        if (id.contains("spruce_leaves") || id.contains("pine")) return 17;
        if (id.contains("birch_leaves")) return 18;
        if (id.contains("leaves") || id.contains("azalea")) return 16;
        if (id.contains("birch_log") || id.contains("birch_wood")) return 29;
        if (id.contains("log") || id.contains("wood") || id.contains("stem")) return 21;
        if (id.contains("planks") || id.contains("fence") || id.contains("door") || id.contains("slab") || id.contains("stairs") || id.contains("hay") || id.contains("wheat") || id.contains("farmland")) return 22;
        if (id.contains("cobblestone") || id.contains("bricks") || id.contains("wall")) return 23;
        if (id.contains("sand") || id.contains("sandstone")) return 5;
        if (id.contains("gravel") || id.contains("clay")) return 11;
        if (id.contains("dirt") || id.contains("mud") || id.contains("podzol") || id.contains("mycelium") || id.contains("coarse_dirt") || id.contains("rooted_dirt")) return 10;
        if (id.contains("terracotta") || id.contains("red_sand")) return 19;
        if (id.contains("deepslate") || id.contains("tuff") || id.contains("blackstone")) return 9;
        if (id.contains("basalt")) return 12;
        if (id.contains("obsidian")) return 13;
        if (id.contains("netherrack")) return 6;
        if (id.contains("end_stone")) return 8;
        if (id.contains("glowstone") || id.contains("lantern") || id.contains("torch") || id.contains("sea_lantern")) return 15;
        if (id.contains("kelp") || id.contains("seagrass")) return 24;
        if (id.contains("stone") || id.contains("andesite") || id.contains("diorite") || id.contains("granite") || id.contains("calcite") || id.contains("ore") || id.contains("bedrock")) return 1;
        return st.isSolid() ? 1 : 0;
    }

    private static long packLodQuad(int face, int w, int h, int x, int y, int z, int matId, int biomeId, int light, int flags) {
        long q = (face & 7L);
        q |= ((long) ((w - 1) & 31)) << 3;
        q |= ((long) ((h - 1) & 31)) << 8;
        q |= ((long) (x & 31)) << 13;
        q |= ((long) (y & 31)) << 18;
        q |= ((long) (z & 31)) << 23;
        q |= ((long) (matId & 0xFFFF)) << 28;
        q |= ((long) (biomeId & 511)) << 44;
        q |= ((long) (light & 255)) << 53;
        q |= ((long) (flags & 7)) << 61;
        return q;
    }

    private static long packCol(int bx, int bz) {
        return (((long) bx) << 32) ^ (bz & 0xFFFFFFFFL);
    }

    @Override
    public void close() {
        workers.shutdownNow();
    }
}
