package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.lwjgl.opengl.GL46;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 4 of the V2 5-Stage Progressive Refinement Pipeline (Hybrid CPU Template -> GPU Rasterizer):
 *
 * Scans ALL registered vanilla & modded StructureSets around the player using O(1) StructurePlacement checks,
 * invokes Minecraft's real Structure.generate() to assemble exact Jigsaw StructurePieces (villages, houses,
 * churches, outposts, temples, modded buildings), and uploads up to 4,096 real 3D piece BoundingBoxes
 * (minX, minY, minZ, maxX | maxY, maxZ, wallMatId, roofMatId) to a 128 KB GPU SSBO (binding = 5).
 *
 * Zero fake procedural village boxes: every building renders at its EXACT real world coordinates & size on GPU!
 */
public final class GpuStructureStampExtractor implements AutoCloseable {
    public static final int MAX_PIECES = 4096;
    private static final int HEADER_BYTES = 16;
    private static final int PIECE_STRIDE_BYTES = 32; // 2 x vec4
    private static final int TOTAL_BYTES = HEADER_BYTES + MAX_PIECES * PIECE_STRIDE_BYTES;

    public record PieceBox(float minX, float minY, float minZ, float maxX,
                           float maxY, float maxZ, int wallMatId, int roofMatId) {}

    private int stampSsboId = 0;
    private int lastStampCount = 0;

    public void initGpuBuffer() {
        if (stampSsboId == 0) {
            stampSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(stampSsboId, TOTAL_BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);
            GL46.glNamedBufferSubData(stampSsboId, 0L, new int[4]);
        }
    }

    public int getStampSsboId() {
        return stampSsboId;
    }

    public int getLastStampCount() {
        return lastStampCount;
    }

    public void scanAndUpload(ServerLevel level, int centerChunkX, int centerChunkZ, int radiusChunks) {
        if (stampSsboId == 0 || level == null) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            ChunkGeneratorStructureState state = level.getChunkSource().getGeneratorState();
            List<Holder<StructureSet>> sets = state.possibleStructureSets();
            var gen = level.getChunkSource().getGenerator();
            var rs = level.getChunkSource().randomState();
            var tm = level.getStructureManager();
            int seaLevel = gen.getSeaLevel();

            List<PieceBox> found = new ArrayList<>(512);
            int scanR = Math.min(radiusChunks, 128);
            int structStartsBuilt = 0;

            for (Holder<StructureSet> holder : sets) {
                if (found.size() >= MAX_PIECES) break;
                StructureSet set = holder.value();
                StructurePlacement placement = set.placement();
                String idStr = holder.unwrapKey().map(k -> k.identifier().toString().toLowerCase()).orElse("modded");
                if (isPurelyUnderground(idStr)) continue;

                for (int dz = -scanR; dz <= scanR && found.size() < MAX_PIECES; dz++) {
                    for (int dx = -scanR; dx <= scanR && found.size() < MAX_PIECES; dx++) {
                        int cx = centerChunkX + dx;
                        int cz = centerChunkZ + dz;
                        if (!placement.isStructureChunk(state, cx, cz)) {
                            continue;
                        }
                        int wx = (cx << 4) + 8;
                        int wz = (cz << 4) + 8;
                        int approxY = (int) rs.router().preliminarySurfaceLevel()
                                .compute(new DensityFunction.SinglePointContext(wx, 0, wz)) + 8;
                        if (approxY <= seaLevel - 4) continue;

                        var biome = gen.getBiomeSource().getNoiseBiome(wx >> 2, Math.max(16, approxY >> 2), wz >> 2, rs.sampler());
                        StructureSet.StructureSelectionEntry matchedEntry = null;
                        for (var entry : set.structures()) {
                            if (entry.structure().value().biomes().contains(biome)) {
                                matchedEntry = entry;
                                break;
                            }
                        }
                        if (matchedEntry == null) continue;

                        // Invoke Minecraft's REAL Structure.generate() to assemble exact Jigsaw pieces!
                        try {
                            Structure struct = matchedEntry.structure().value();
                            StructureStart start = struct.generate(
                                    matchedEntry.structure(),
                                    level.dimension(),
                                    level.registryAccess(),
                                    gen,
                                    gen.getBiomeSource(),
                                    rs,
                                    tm,
                                    level.getSeed(),
                                    new ChunkPos(cx, cz),
                                    0,
                                    level,
                                    b -> struct.biomes().contains(b)
                            );
                            if (start != null && start.isValid()) {
                                structStartsBuilt++;
                                int[] mats = inferStructureMaterials(idStr);
                                for (StructurePiece piece : start.getPieces()) {
                                    if (found.size() >= MAX_PIECES) break;
                                    BoundingBox bb = piece.getBoundingBox();
                                    if (bb.maxY() <= seaLevel || bb.getYSpan() < 2) continue;
                                    // Filter out 1-block road strips that shouldn't extrude as tall boxes
                                    if (bb.getYSpan() <= 2 && Math.max(bb.getXSpan(), bb.getZSpan()) > 12) continue;
                                    found.add(new PieceBox(
                                            bb.minX(), bb.minY(), bb.minZ(), bb.maxX() + 1,
                                            bb.maxY() + 1, bb.maxZ() + 1, mats[0], mats[1]
                                    ));
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }

            ByteBuffer buf = ByteBuffer.allocateDirect(TOTAL_BYTES).order(ByteOrder.nativeOrder());
            buf.putInt(found.size());
            buf.putInt(structStartsBuilt);
            buf.putInt(0);
            buf.putInt(0);
            for (PieceBox p : found) {
                buf.putFloat(p.minX);
                buf.putFloat(p.minY);
                buf.putFloat(p.minZ);
                buf.putFloat(p.maxX);
                buf.putFloat(p.maxY);
                buf.putFloat(p.maxZ);
                buf.putFloat((float) p.wallMatId);
                buf.putFloat((float) p.roofMatId);
            }
            buf.flip();
            GL46.glNamedBufferSubData(stampSsboId, 0L, buf);
            lastStampCount = found.size();
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            LodSeedGenClient.LOGGER.info(
                    "Stage-4 Hybrid Structures: assembled {} real StructureStarts -> uploaded {} exact Jigsaw piece boxes to GPU SSBO in {} ms",
                    structStartsBuilt, found.size(), String.format("%.1f", ms));
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Stage-4 Structure template bake failed: {}", t.getMessage());
        }
    }

    private static boolean isPurelyUnderground(String id) {
        return id.contains("mineshaft") || id.contains("stronghold") || id.contains("ancient_city")
                || id.contains("trial_chamber") || id.contains("buried_treasure") || id.contains("shipwreck")
                || id.contains("ocean_ruin") || id.contains("monument") || id.contains("fossil");
    }

    private static int[] inferStructureMaterials(String id) {
        if (id.contains("desert") || id.contains("pyramid")) return new int[]{5, 5};
        if (id.contains("nether") || id.contains("fortress") || id.contains("bastion")) return new int[]{6, 12};
        if (id.contains("end_city")) return new int[]{8, 13};
        if (id.contains("village") || id.contains("mansion") || id.contains("outpost")) return new int[]{22, 21};
        return new int[]{23, 21};
    }

    @Override
    public void close() {
        if (stampSsboId != 0) {
            GL46.glDeleteBuffers(stampSsboId);
            stampSsboId = 0;
        }
    }
}
