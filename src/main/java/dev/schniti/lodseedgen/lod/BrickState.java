package dev.schniti.lodseedgen.lod;

/**
 * Runtime residency and provenance state for a single 32x32x32 LOD brick.
 */
public final class BrickState {
    public final long nodeKey;
    public BrickProvenance provenance = BrickProvenance.EMPTY;
    public int generationEpoch;
    public int voxelSlot = -1;
    public int firstPageTableIndex = -1;
    public int quadCount;
    public boolean dirty = true;
    public boolean visible;
    public long lastTouchedFrame;
    public long fadeStartMs;

    public BrickState(long nodeKey, int generationEpoch) {
        this.nodeKey = nodeKey;
        this.generationEpoch = generationEpoch;
    }

    public int lodLevel() {
        return LodNodeKey.unpackLod(nodeKey);
    }

    public boolean tryPromote(BrickProvenance incoming, int incomingEpoch, long nowMs) {
        if (!provenance.canBeReplacedBy(incoming, generationEpoch, incomingEpoch)) {
            return false;
        }
        this.provenance = incoming;
        this.generationEpoch = incomingEpoch;
        this.dirty = true;
        this.fadeStartMs = nowMs;
        return true;
    }
}
