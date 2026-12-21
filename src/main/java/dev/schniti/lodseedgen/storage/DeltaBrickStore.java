package dev.schniti.lodseedgen.storage;

import java.util.Optional;

/**
 * Glue System #4: Player-edit delta persistence.
 * Only bricks with BrickProvenance.PLAYER_MODIFIED are Zstd-compressed and written to disk;
 * unmodified worldgen remains 100% procedural at zero disk cost.
 */
public interface DeltaBrickStore {
    Optional<byte[]> loadModifiedBrick(String dimensionId, long brickKey);

    void saveModifiedBrickAsync(String dimensionId, long brickKey, byte[] quantizedBrickData);

    void flushAndClose();
}
