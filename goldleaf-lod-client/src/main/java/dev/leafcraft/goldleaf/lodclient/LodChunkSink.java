package dev.leafcraft.goldleaf.lodclient;

import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Pluggable client-side LOD ingestion sink allowing one GoldLeaf {@code goldleaf:lod_v1}
 * companion mod to feed unmodified Voxy and/or unmodified Distant Horizons without hard
 * dependencies or mod forks ({@code goldleaf-ADR-052}).
 */
public interface LodChunkSink {

    String name();

    int capabilityBit();

    boolean isAvailable();

    void ingest(ClientLevel level, LcaV3ClientSectionDecoder.DecodedLodChunk chunk);

    /**
     * Live downstream ingestion backlog (e.g. queued sections waiting on LOD worker threads)
     * used for client-side backpressure ({@code S-002}). Returns {@code 0} when unavailable.
     */
    default int pendingBacklog(final ClientLevel level) {
        return 0;
    }
}
