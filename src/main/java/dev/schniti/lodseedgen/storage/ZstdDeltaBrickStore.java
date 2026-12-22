package dev.schniti.lodseedgen.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Glue System #4: Async player-edit delta persistence store.
 * Only bricks promoted to BrickProvenance.PLAYER_MODIFIED are compressed and saved to disk;
 * unmodified worldgen remains 100% procedural at zero disk cost.
 */
public final class ZstdDeltaBrickStore implements DeltaBrickStore {
    private final Path rootDir;
    private final ExecutorService ioPool;

    public ZstdDeltaBrickStore(Path rootDir) {
        this.rootDir = rootDir;
        this.ioPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "lodseedgen-delta-io");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public Optional<byte[]> loadModifiedBrick(String dimensionId, long brickKey) {
        Path file = resolveBrickPath(dimensionId, brickKey);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            byte[] compressed = Files.readAllBytes(file);
            return Optional.of(decompress(compressed));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public void saveModifiedBrickAsync(String dimensionId, long brickKey, byte[] quantizedBrickData) {
        byte[] snapshot = quantizedBrickData.clone();
        ioPool.submit(() -> {
            try {
                Path file = resolveBrickPath(dimensionId, brickKey);
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, compress(snapshot));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ignored) {
                // Best-effort async persistence
            }
        });
    }

    @Override
    public void flushAndClose() {
        ioPool.shutdown();
        try {
            ioPool.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Path resolveBrickPath(String dimensionId, long brickKey) {
        String safeDim = dimensionId.replace(':', '_').replace('/', '_');
        return rootDir.resolve(safeDim).resolve(Long.toHexString(brickKey) + ".delta");
    }

    private static byte[] compress(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length / 2);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(baos)) {
            dos.write(raw);
        }
        return baos.toByteArray();
    }

    private static byte[] decompress(byte[] compressed) throws IOException {
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            return iis.readAllBytes();
        }
    }
}
