package dev.leafcraft.goldleaf.nativeaccel;

import io.github.dailystruggle.anvil.LcaNativeCodecSpi;

/**
 * {@link LcaNativeCodecSpi} provider bridging {@code :anvil-api} flat-bitpack codecs to GoldLeaf's
 * Tier 1 native C11/SIMD FFM library ({@code goldleaf-ADR-028}).
 */
public final class GoldLeafLcaNativeCodecProvider implements LcaNativeCodecSpi {

    @Override
    public boolean isAvailable() {
        return GoldLeafNativeBridge.isLcaCodecEnabled();
    }

    @Override
    public int encodeFlatBitpackFromSimpleBitStorage(
        final long[] storageRaw,
        final int storageBits,
        final int flatBits,
        final int palLen,
        final int[] yzxToOctant6,
        final byte[] outBuf,
        final int outOffset,
        final long[] outOctreeMask64
    ) {
        if (!GoldLeafNativeBridge.isLcaCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcaEncodeFlatBitpack(
            storageRaw, storageBits, flatBits, palLen, yzxToOctant6, outBuf, outOffset, outOctreeMask64
        );
        if (rc == GoldLeafNativeBridge.GL_OK) {
            return STATUS_OK;
        }
        if (rc == GoldLeafNativeBridge.GL_ERR_BOUNDS) {
            return STATUS_INVALID_INPUT;
        }
        return STATUS_FALLBACK;
    }

    @Override
    public int unpackFlatOrdinals(
        final byte[] flatPayload,
        final int flatBits,
        final int palLen,
        final int[] outYzx4096
    ) {
        if (!GoldLeafNativeBridge.isLcaCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcaUnpackFlatOrdinals(flatPayload, flatBits, palLen, outYzx4096);
        return rc == GoldLeafNativeBridge.GL_OK ? STATUS_OK : STATUS_FALLBACK;
    }

    @Override
    public int unpackDeltaRoaringOrdinals(
        final byte[] payload,
        final short[] containerOffsets,
        final int curveId,
        final long octreeMask64,
        final int[] curveToYzx4096,
        final int[] outYzx4096
    ) {
        // Per goldleaf-ADR-028 §5 Gate 10: sparse Hilbert-curve indirect scatter measured 0.94x vs
        // JDK 25 C2 without AVX-512 scatter, so keep DELTA_ROARING unpack on the Java C2 fast path.
        return STATUS_FALLBACK;
    }
}
