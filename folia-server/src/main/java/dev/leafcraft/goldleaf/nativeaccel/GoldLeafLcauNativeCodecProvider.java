package dev.leafcraft.goldleaf.nativeaccel;

import io.github.dailystruggle.anvil.audit.LcauNativeCodecSpi;

/**
 * {@link LcauNativeCodecSpi} provider bridging {@code :anvil-api} zero-LZ {@code LCAU-1.0}
 * {@code CausalAstCodec} SoA chunk encoding to GoldLeaf's Tier 1 native C11/SIMD FFM library
 * ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-055}).
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-055
 * @trace REQ-GL-STOR-011, S-002, S-004, S-005
 */
public final class GoldLeafLcauNativeCodecProvider implements LcauNativeCodecSpi {

    @Override
    public boolean isAvailable() {
        return GoldLeafNativeBridge.isAuditCodecEnabled();
    }

    @Override
    public int encodeChunkBlockSoa(
        final int chunkX,
        final int chunkZ,
        final int eventCount,
        final long[] ticks,
        final int[] xs,
        final int[] ys,
        final int[] zs,
        final int[] actors,
        final byte[] actions,
        final int[] oldStates,
        final int[] newStates,
        final int[] amounts,
        final int[] metaIds,
        final long[] causeIds,
        final byte[] elideOldFlags,
        final byte[] elideNewFlags,
        final boolean stateLinked,
        final long startRootId,
        final long endRootId,
        final int minSectionY,
        final byte[] outBuf,
        final int[] outMeta2
    ) {
        if (!GoldLeafNativeBridge.isAuditCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcauEncodeChunkSoa(
            chunkX, chunkZ, eventCount,
            ticks, xs, ys, zs, actors, actions, oldStates, newStates, amounts, metaIds, causeIds,
            elideOldFlags, elideNewFlags,
            stateLinked, startRootId, endRootId, minSectionY,
            outBuf, outMeta2
        );
        if (rc == GoldLeafNativeBridge.GL_OK) {
            return STATUS_OK;
        }
        if (rc == GoldLeafNativeBridge.GL_ERR_INVALID_ARG
            || rc == GoldLeafNativeBridge.GL_ERR_BOUNDS
            || rc == GoldLeafNativeBridge.GL_ERR_CORRUPT) {
            return STATUS_INVALID_INPUT;
        }
        return STATUS_FALLBACK;
    }
}
