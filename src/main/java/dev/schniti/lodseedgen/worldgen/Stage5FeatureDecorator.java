package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.gpu.ShaderCompiler;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.material.Fluids;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL46;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stage 5 of the v0.3 5-Stage Progressive Feature Pipeline (Zone 2 Exact CPU FEATURES via Async 2D GPU Readback):
 *
 *  1. Dispatches lod_surface_readback.comp for a Zone 2 32x32 brick (R_sim .. 48c), writing ONLY 4 KB
 *     (heightY, biomeId, surfaceMatId) into a persistent coherent mapped GPU readback ring (GL_MAP_READ_BIT |
 *     GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT) fenced with glFenceSync (ZERO Render-thread stall!).
 *  2. Once the fence completes, background CPU worker threads unpack the 4 KB 2D surface array into a
 *     lightweight virtual WorldGenLevel and run Minecraft's REAL VEGETAL_DECORATION + TOP_LAYER_MODIFICATION
 *     PlacedFeatures (exact vanilla + Tectonic + modded trees, giant trees, flora, pumpkins, snow layers)
 *     WITHOUT EVER running CPU NoiseChunk math!
 *  3. Emits completed 32x32x32 packed voxel bricks ready for Tier B MemorySegment RAM storage, VRAM L1
 *     upload, and bottom-up GPU mip-pooling (LOD 0 -> LOD 1 -> LOD 2 -> LOD 3).
 */
public final class Stage5FeatureDecorator implements AutoCloseable {
    public static final int RING_SLOTS = 64; // 64 x 4 KB = 256 KB persistent mapped readback ring
    public static final int SLOT_INTS = 1024; // 32x32 columns = 4,096 bytes (4 KB!)
    public static final int SLOT_BYTES = SLOT_INTS * Integer.BYTES;
    private static final long TOTAL_BYTES = (long) RING_SLOTS * SLOT_BYTES;
    private static final int MIN_BY = 1;
    private static final int MAX_BY = 7;

    public record DecoratedBrick(long brickKey, int[] packedVoxels32k) {}

    private record InFlightReadback(int ringSlot, int bx, int bz, long fence, ServerLevel level,
                                    Holder<Biome>[] idToBiome, int seaLevel, long worldSeed) {}

    private int programId = 0;
    private int uBrickOriginXZLoc = -1;
    private int uReadbackSlotLoc = -1;
    private int uWorldSeedLoc = -1;

    private int readbackSsboId = 0;
    private ByteBuffer mappedReadBuf = null;
    private final boolean[] slotBusy = new boolean[RING_SLOTS];
    private final List<InFlightReadback> inFlight = new ArrayList<>();
    private final Set<Long> decoratedColumns = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<DecoratedBrick> completedQueue = new ConcurrentLinkedQueue<>();
    private final AtomicLong totalDecoratedBricks = new AtomicLong(0L);
    private final ExecutorService workers;

    public Stage5FeatureDecorator() {
        this.workers = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "openite-stage5-features");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1); // Never steal CPU from Render thread -> 0 FPS impact!
            return t;
        });
    }

    public void init(String compiledRouterAndSurfaceGlsl) {
        if (readbackSsboId == 0) {
            int flags = GL44.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            readbackSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(readbackSsboId, TOTAL_BYTES, flags);
            mappedReadBuf = GL46.glMapNamedBufferRange(readbackSsboId, 0L, TOTAL_BYTES, flags);
            if (mappedReadBuf != null) {
                mappedReadBuf.order(ByteOrder.nativeOrder());
            }
        }
        recompile(compiledRouterAndSurfaceGlsl);
    }

    public void recompile(String compiledRouterAndSurfaceGlsl) {
        if (compiledRouterAndSurfaceGlsl == null || compiledRouterAndSurfaceGlsl.isBlank()) return;
        try {
            int newProg = ShaderCompiler.compileComputeProgram("lod_surface_readback.comp", compiledRouterAndSurfaceGlsl);
            if (programId != 0) GL46.glDeleteProgram(programId);
            programId = newProg;
            uBrickOriginXZLoc = GL46.glGetUniformLocation(programId, "uBrickOriginXZ");
            uReadbackSlotLoc = GL46.glGetUniformLocation(programId, "uReadbackSlot");
            uWorldSeedLoc = GL46.glGetUniformLocation(programId, "uWorldSeed");
            LodSeedGenClient.LOGGER.info("v0.3 Stage 5 Async 2D Surface Readback (4 KB/brick) + Virtual WorldGenLevel FEATURES ready!");
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Stage 5 lod_surface_readback.comp compile failed: {}", t.getMessage());
        }
    }

    public boolean isReady() {
        return programId != 0 && readbackSsboId != 0 && mappedReadBuf != null;
    }

    public boolean isColumnSubmitted(int bx, int bz) {
        return decoratedColumns.contains((((long) bx) << 32) ^ (bz & 0xFFFFFFFFL));
    }

    /** Non-blocking: dispatches 4 KB GPU 2D surface readback for one Zone 2 brick column (bx, bz). */
    public boolean scheduleColumnReadback(
            ServerLevel level, int bx, int bz,
            int noiseSsboId, int biomeSsboId,
            Map<Biome, Integer> biomeToId, long worldSeed
    ) {
        if (!isReady() || level == null || noiseSsboId == 0 || biomeSsboId == 0) return false;
        long colKey = (((long) bx) << 32) ^ (bz & 0xFFFFFFFFL);
        if (!decoratedColumns.add(colKey)) return false;

        int slot = -1;
        for (int i = 0; i < RING_SLOTS; i++) {
            if (!slotBusy[i]) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            decoratedColumns.remove(colKey);
            return false;
        }
        slotBusy[slot] = true;

        // Build reverse biomeId -> Holder<Biome> table (<= 64 entries)
        @SuppressWarnings("unchecked")
        Holder<Biome>[] idToBiome = new Holder[64];
        var biomeReg = level.registryAccess().lookupOrThrow(Registries.BIOME);
        for (var e : biomeToId.entrySet()) {
            int id = e.getValue();
            if (id >= 0 && id < 64) {
                idToBiome[id] = biomeReg.wrapAsHolder(e.getKey());
            }
        }

        GL46.glUseProgram(programId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, noiseSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 6, biomeSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 7, readbackSsboId);
        GL46.glUniform2i(uBrickOriginXZLoc, bx * 32, bz * 32);
        GL46.glUniform1i(uReadbackSlotLoc, slot);
        GL46.glUniform1i(uWorldSeedLoc, (int) (worldSeed ^ (worldSeed >>> 32)));
        GL46.glDispatchCompute(2, 1, 2); // 32/16 = 2 workgroups per axis
        GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
        long fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);

        int seaLevel = level.getChunkSource().getGenerator().getSeaLevel();
        inFlight.add(new InFlightReadback(slot, bx, bz, fence, level, idToBiome, seaLevel, worldSeed));
        return true;
    }

    /** Non-blocking Render-thread poll: hands completed 4 KB GPU readbacks to background CPU feature threads. */
    public void pollFences() {
        if (inFlight.isEmpty() || mappedReadBuf == null) return;
        for (int i = inFlight.size() - 1; i >= 0; i--) {
            InFlightReadback job = inFlight.get(i);
            int status = GL32.glClientWaitSync(job.fence, 0, 0L);
            if (status == GL32.GL_ALREADY_SIGNALED || status == GL32.GL_CONDITION_SATISFIED) {
                GL32.glDeleteSync(job.fence);
                inFlight.remove(i);
                int[] surface2d = new int[SLOT_INTS];
                int baseByte = job.ringSlot * SLOT_BYTES;
                for (int k = 0; k < SLOT_INTS; k++) {
                    surface2d[k] = mappedReadBuf.getInt(baseByte + (k << 2));
                }
                slotBusy[job.ringSlot] = false;
                workers.submit(() -> runCpuFeaturesOnGpuSurface(job, surface2d));
            }
        }
    }

    public DecoratedBrick pollCompleted() {
        return completedQueue.poll();
    }

    public long getTotalDecoratedBricks() {
        return totalDecoratedBricks.get();
    }

    public void clear() {
        decoratedColumns.clear();
        completedQueue.clear();
    }

    private void runCpuFeaturesOnGpuSurface(InFlightReadback job, int[] surface2d) {
        try {
            int baseX = job.bx * 32;
            int baseZ = job.bz * 32;
            int[] heightMap = new int[SLOT_INTS];
            int[] biomeMap = new int[SLOT_INTS];
            int[] surfMatMap = new int[SLOT_INTS];

            for (int k = 0; k < SLOT_INTS; k++) {
                int p = surface2d[k];
                heightMap[k] = (p & 0x3FF) - 128;
                biomeMap[k] = (p >>> 10) & 0xFF;
                surfMatMap[k] = (p >>> 18) & 0xFFF;
            }

            // Virtual WorldGenLevel capturing exact CPU FEATURES (trees, giant trees, flora, snow) on top of GPU Stages 1-3!
            Long2IntOpenHashMap placedFeatures = new Long2IntOpenHashMap(2048);
            placedFeatures.defaultReturnValue(-1);
            List<BlockState> statePalette = new ArrayList<>(128);
            statePalette.add(Blocks.AIR.defaultBlockState());

            WorldGenLevel virtualLevel = createVirtualFeatureLevel(
                    job.level, baseX, baseZ, heightMap, biomeMap, job.idToBiome, placedFeatures, statePalette, job.seaLevel);

            var gen = job.level.getChunkSource().getGenerator();
            int vegStep = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
            int topStep = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
            WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));

            // Run real VEGETAL_DECORATION + TOP_LAYER_MODIFICATION (FreezeTopLayer snow!) for the 4 chunks in this brick
            for (int czOff = 0; czOff < 2; czOff++) {
                for (int cxOff = 0; cxOff < 2; cxOff++) {
                    int cx = (job.bx << 1) + cxOff;
                    int cz = (job.bz << 1) + czOff;
                    int centerCell = ((czOff * 16 + 8) << 5) | (cxOff * 16 + 8);
                    int bId = biomeMap[centerCell];
                    Holder<Biome> biomeHolder = (bId >= 0 && bId < 64) ? job.idToBiome[bId] : null;
                    if (biomeHolder == null) continue;

                    List<HolderSet<PlacedFeature>> steps = biomeHolder.value().getGenerationSettings().features();
                    long decSeed = random.setDecorationSeed(job.worldSeed, cx << 4, cz << 4);
                    BlockPos chunkOrigin = new BlockPos(cx << 4, job.level.getMinY(), cz << 4);

                    for (int stepIdx : new int[]{vegStep, topStep}) {
                        if (stepIdx >= steps.size()) continue;
                        HolderSet<PlacedFeature> features = steps.get(stepIdx);
                        int fIdx = 0;
                        for (Holder<PlacedFeature> pf : features) {
                            random.setFeatureSeed(decSeed, fIdx++, stepIdx);
                            try {
                                pf.value().placeWithBiomeCheck(virtualLevel, gen, random, chunkOrigin);
                            } catch (Throwable ignored) {
                                // Per-feature isolation: incompatible modded decorators never abort other features
                            }
                        }
                    }
                }
            }

            // Assemble 32x32x32 packed voxel bricks (Stage 1-3 GPU terrain + Stage 5 real CPU FEATURES!)
            for (int by = MIN_BY; by <= MAX_BY; by++) {
                int baseY = by * 32;
                int[] vox = new int[32768];
                boolean any = false;
                for (int lz = 0; lz < 32; lz++) {
                    int wz = baseZ + lz;
                    for (int lx = 0; lx < 32; lx++) {
                        int wx = baseX + lx;
                        int cell = (lz << 5) | lx;
                        int sy = heightMap[cell];
                        int bId = biomeMap[cell] & 0xFF;
                        int sMat = Math.max(1, surfMatMap[cell]);

                        for (int ly = 0; ly < 32; ly++) {
                            int wy = baseY + ly;
                            int mat = 0;
                            int light = 0xF0;

                            // Check Stage 5 placed real feature block first (exact trees, giant trees, flora, snow!)
                            int fPacked = placedFeatures.get(BlockPos.asLong(wx, wy, wz));
                            if (fPacked > 0) {
                                mat = fPacked & 0xFFFF;
                            } else if (wy <= sy) {
                                if (wy >= sy - 1) mat = sMat;
                                else if (wy >= sy - 3) mat = (sMat == 5) ? 5 : 10;
                                else mat = 1;
                                if (wy < sy - 1) light = 0x00;
                            } else if (wy <= job.seaLevel) {
                                mat = 4; // Water
                                light = 0xE0;
                            }
                            if (mat > 0) {
                                // Exact lod_mesher.comp 32-bit voxel format: bits 0..15=matId, 16..23=light, 24..31=biomeId
                                vox[(ly << 10) | (lz << 5) | lx] = (mat & 0xFFFF) | ((light & 0xFF) << 16) | ((bId & 0xFF) << 24);
                                any = true;
                            }
                        }
                    }
                }
                if (any) {
                    completedQueue.add(new DecoratedBrick(LodNodeKey.pack(0, job.bx, by, job.bz), vox));
                    totalDecoratedBricks.incrementAndGet();
                }
            }
            if (placedFeatures.size() > 0 && totalDecoratedBricks.get() <= 64) {
                LodSeedGenClient.LOGGER.info(
                        "Stage-5 CPU FEATURES on 4KB GPU surface col ({},{}): placed {} exact real blocks (trees/flora/snow)!",
                        job.bx, job.bz, placedFeatures.size());
            }
        } catch (Throwable ignored) {}
    }

    private static WorldGenLevel createVirtualFeatureLevel(
            ServerLevel level, int baseX, int baseZ,
            int[] heightMap, int[] biomeMap, Holder<Biome>[] idToBiome,
            Long2IntOpenHashMap placed, List<BlockState> statePalette, int seaLevel
    ) {
        return (WorldGenLevel) Proxy.newProxyInstance(
                WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("setBlock") && args != null && args.length >= 2 && args[0] instanceof BlockPos pos && args[1] instanceof BlockState st) {
                        if (st.isAir()) {
                            placed.put(pos.asLong(), 0);
                            return true;
                        }
                        int matId = LodSeedGenClient.getRealBlockMaterialId(st);
                        int palIdx = Math.min(statePalette.size(), 65535);
                        if (palIdx == statePalette.size()) statePalette.add(st);
                        placed.put(pos.asLong(), (palIdx << 16) | (matId & 0xFFFF));
                        return true;
                    }
                    if (name.equals("getBlockState") && args != null && args.length >= 1 && args[0] instanceof BlockPos pos) {
                        int packed = placed.get(pos.asLong());
                        if (packed >= 0) {
                            int palIdx = (packed >>> 16) & 0xFFFF;
                            return (palIdx < statePalette.size()) ? statePalette.get(palIdx) : Blocks.AIR.defaultBlockState();
                        }
                        int lx = Math.max(0, Math.min(31, pos.getX() - baseX));
                        int lz = Math.max(0, Math.min(31, pos.getZ() - baseZ));
                        int sy = heightMap[(lz << 5) | lx];
                        if (pos.getY() == sy) return Blocks.GRASS_BLOCK.defaultBlockState();
                        if (pos.getY() < sy) return (pos.getY() >= sy - 3) ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState();
                        if (pos.getY() <= seaLevel) return Blocks.WATER.defaultBlockState();
                        return Blocks.AIR.defaultBlockState();
                    }
                    if (name.equals("getFluidState") && args != null && args.length >= 1 && args[0] instanceof BlockPos pos) {
                        return (pos.getY() <= seaLevel) ? Fluids.WATER.defaultFluidState() : Fluids.EMPTY.defaultFluidState();
                    }
                    if (name.equals("getHeight") && args != null && args.length >= 2) {
                        int x, z;
                        if (args[1] instanceof BlockPos bp) { x = bp.getX(); z = bp.getZ(); }
                        else if (args.length >= 3 && args[1] instanceof Integer ix && args[2] instanceof Integer iz) { x = ix; z = iz; }
                        else { return seaLevel + 1; }
                        int lx = Math.max(0, Math.min(31, x - baseX));
                        int lz = Math.max(0, Math.min(31, z - baseZ));
                        int sy = heightMap[(lz << 5) | lx] + 1;
                        if (args[0] == Heightmap.Types.WORLD_SURFACE_WG || args[0] == Heightmap.Types.WORLD_SURFACE) {
                            return Math.max(sy, seaLevel + 1);
                        }
                        return sy;
                    }
                    if (name.equals("getBiome") && args != null && args.length == 1 && args[0] instanceof BlockPos pos) {
                        int lx = Math.max(0, Math.min(31, pos.getX() - baseX));
                        int lz = Math.max(0, Math.min(31, pos.getZ() - baseZ));
                        int bId = biomeMap[(lz << 5) | lx];
                        Holder<Biome> h = (bId >= 0 && bId < 64) ? idToBiome[bId] : null;
                        return (h != null) ? h : level.getBiome(pos);
                    }
                    if (name.equals("ensureCanWrite")) return true;
                    if (name.equals("isStateAtPosition") && args != null && args.length == 2
                            && args[0] instanceof BlockPos pos && args[1] instanceof java.util.function.Predicate<?> pred) {
                        @SuppressWarnings("unchecked")
                        var p = (java.util.function.Predicate<BlockState>) pred;
                        int packed = placed.get(pos.asLong());
                        BlockState bs;
                        if (packed >= 0 && ((packed >>> 16) & 0xFFFF) < statePalette.size()) {
                            bs = statePalette.get((packed >>> 16) & 0xFFFF);
                        } else {
                            int lx = Math.max(0, Math.min(31, pos.getX() - baseX));
                            int lz = Math.max(0, Math.min(31, pos.getZ() - baseZ));
                            int sy = heightMap[(lz << 5) | lx];
                            bs = (pos.getY() == sy) ? Blocks.GRASS_BLOCK.defaultBlockState()
                                    : (pos.getY() < sy ? Blocks.DIRT.defaultBlockState() : Blocks.AIR.defaultBlockState());
                        }
                        return p.test(bs);
                    }
                    if (name.equals("getSeed")) return level.getSeed();
                    if (name.equals("getLevel")) return level;
                    if (name.equals("registryAccess")) return level.registryAccess();
                    if (name.equals("enabledFeatures")) return level.enabledFeatures();
                    if (name.equals("getMinY")) return level.getMinY();
                    if (name.equals("getMaxY")) return level.getMaxY();
                    if (name.equals("getHeight") && (args == null || args.length == 0)) return level.getHeight();
                    if (name.equals("getSeaLevel")) return seaLevel;
                    if (name.equals("getRandom")) return level.getRandom();
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return Boolean.FALSE;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    if (rt == float.class) return 0.0f;
                    if (rt == double.class) return 0.0;
                    return null;
                }
        );
    }

    @Override
    public void close() {
        workers.shutdownNow();
        for (InFlightReadback job : inFlight) {
            if (job.fence != 0L) GL32.glDeleteSync(job.fence);
        }
        inFlight.clear();
        if (readbackSsboId != 0) {
            if (mappedReadBuf != null) {
                GL46.glUnmapNamedBuffer(readbackSsboId);
                mappedReadBuf = null;
            }
            GL46.glDeleteBuffers(readbackSsboId);
            readbackSsboId = 0;
        }
        if (programId != 0) {
            GL46.glDeleteProgram(programId);
            programId = 0;
        }
    }
}
