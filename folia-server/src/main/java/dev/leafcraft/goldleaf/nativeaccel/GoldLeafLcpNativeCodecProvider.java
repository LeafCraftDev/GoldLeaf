package dev.leafcraft.goldleaf.nativeaccel;

import io.github.dailystruggle.anvil.pitr.LcpNativeCodecSpi;

/**
 * {@link LcpNativeCodecSpi} provider bridging {@code :anvil-api} {@code LCP-ICD-1.0} voxel
 * packing and Extended Hamming {@code (72, 64)} {@code SEC-DED} batch codecs to GoldLeaf's Tier 1
 * native C11/SIMD FFM library ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-054}).
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-054
 * @trace REQ-GL-STOR-010, S-004, S-005
 */
public final class GoldLeafLcpNativeCodecProvider implements LcpNativeCodecSpi {

    @Override
    public boolean isAvailable() {
        return GoldLeafNativeBridge.isPitrCodecEnabled();
    }

    @Override
    public int packOctant64(final int[] mortonStates64, final byte[] outBuf, final int[] outLen1) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpPackOctant64(mortonStates64, outBuf, outLen1);
        return mapStatus(rc);
    }

    @Override
    public int unpackOctant64(
        final byte[] payload, final int offset, final int length, final int[] outMortonStates64
    ) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpUnpackOctant64(payload, offset, length, outMortonStates64);
        return mapStatus(rc);
    }

    @Override
    public int packFlatPaletteSection(
        final int[] mortonStates4096, final long merkleHash, final byte[] outBuf, final int[] outLen1
    ) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpPackFlatSection(mortonStates4096, merkleHash, outBuf, outLen1);
        return mapStatus(rc);
    }

    @Override
    public int unpackFlatOctantSlice(
        final byte[] slice, final int offset, final int bits,
        final int[] palette, final int paletteLen, final int[] outMorton64
    ) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpUnpackFlatOctant(slice, offset, bits, palette, paletteLen, outMorton64);
        return mapStatus(rc);
    }

    @Override
    public int packRawSection(
        final int[] mortonStates4096, final long merkleHash, final byte[] outBuf, final int[] outLen1
    ) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled()) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpPackRawSection(mortonStates4096, merkleHash, outBuf, outLen1);
        return mapStatus(rc);
    }

    @Override
    public int secDedEncodeBatch(final long[] dataWords, final int count, final byte[] out9ByteWords) {
        // Gate 10 (goldleaf-ADR-028 §5): post-C2 Java Long.bitCount loop measured 1.05 us vs 0.76 us
        // native (1.38x < 2.0x bar, 0% alloc cut). Route back to pure Java until batch size justifies FFM.
        return STATUS_FALLBACK;
    }

    @Override
    public int secDedDecodeBatch(
        final byte[] in9ByteWords, final int count, final long[] outDataWords, final int[] outCorrectedCount1
    ) {
        if (!GoldLeafNativeBridge.isPitrCodecEnabled() || count > 512) {
            return STATUS_FALLBACK;
        }
        final int rc = GoldLeafNativeBridge.lcpSecDedDecodeBatch(in9ByteWords, count, outDataWords, outCorrectedCount1);
        return mapStatus(rc);
    }

    private static int mapStatus(final int rc) {
        if (rc == GoldLeafNativeBridge.GL_OK) {
            return STATUS_OK;
        }
        if (rc == GoldLeafNativeBridge.GL_ERR_CORRUPT || rc == GoldLeafNativeBridge.GL_ERR_BOUNDS) {
            return STATUS_INVALID_INPUT;
        }
        return STATUS_FALLBACK;
    }
}
