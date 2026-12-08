package dev.leafcraft.goldleaf.storage;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java systematic Cauchy Reed-Solomon erasure codec over {@code GF(2^8)}
 * (primitive polynomial {@code 0x11D}) for NAS-less RAID-5 / RAID-6 cold {@code .lca} archiving
 * ({@code goldleaf-ADR-036} §3.7, {@code S-004}, {@code S-005}).
 *
 * <p>Top {@code k} rows form the identity matrix so data shards {@code 0..k-1} are stored verbatim
 * and fast-path reads when all data shards are healthy require zero Galois matrix inversion.
 * Bottom {@code m} parity rows use a Cauchy matrix {@code C[r][c] = inv((k + r) ^ c)}, guaranteeing
 * that every {@code k x k} subset of the {@code k + m} shards is invertible for any
 * {@code k + m <= 255}.</p>
 */
public final class ReedSolomonCodec {

    public static final int MIN_DATA_SHARDS = 1;
    public static final int MAX_DATA_SHARDS = 16;
    public static final int MIN_PARITY_SHARDS = 1;
    public static final int MAX_PARITY_SHARDS = 8;

    private static final int GF_PRIMITIVE_POLY = 0x11D;
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];
    private static final byte[][] MUL = new byte[256][256];
    private static final int[] INV = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            EXP[i + 255] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= GF_PRIMITIVE_POLY;
            }
        }
        EXP[510] = EXP[0];
        EXP[511] = EXP[1];
        LOG[0] = 0;

        for (int a = 0; a < 256; a++) {
            for (int b = 0; b < 256; b++) {
                if (a == 0 || b == 0) {
                    MUL[a][b] = 0;
                } else {
                    MUL[a][b] = (byte) EXP[LOG[a] + LOG[b]];
                }
            }
        }
        INV[0] = 0;
        for (int a = 1; a < 256; a++) {
            INV[a] = EXP[255 - LOG[a]];
        }
    }

    private ReedSolomonCodec() {
    }

    /**
     * Validates {@code (dataShards, parityShards)} bounds fail-closed ({@code S-004}).
     */
    public static void validateParams(final int dataShards, final int parityShards) {
        if (dataShards < MIN_DATA_SHARDS || dataShards > MAX_DATA_SHARDS) {
            throw new IllegalArgumentException(
                "dataShards must be in [" + MIN_DATA_SHARDS + ", " + MAX_DATA_SHARDS + "], got " + dataShards
            );
        }
        if (parityShards < MIN_PARITY_SHARDS || parityShards > MAX_PARITY_SHARDS) {
            throw new IllegalArgumentException(
                "parityShards must be in [" + MIN_PARITY_SHARDS + ", " + MAX_PARITY_SHARDS + "], got " + parityShards
            );
        }
    }

    /**
     * Encodes {@code data} into {@code dataShards + parityShards} equal-sized shards.
     * Shards {@code 0..dataShards-1} hold systematic data slices (zero-padded in the final slice
     * if {@code data.length} is not a multiple of {@code dataShards}); shards
     * {@code dataShards..dataShards+parityShards-1} hold Cauchy parity shards.
     */
    public static byte[][] encode(final byte[] data, final int dataShards, final int parityShards) {
        Objects.requireNonNull(data, "data");
        validateParams(dataShards, parityShards);
        final int totalShards = dataShards + parityShards;
        final int shardSize = data.length == 0 ? 0 : (data.length + dataShards - 1) / dataShards;
        final byte[][] shards = new byte[totalShards][shardSize];

        for (int i = 0; i < dataShards; i++) {
            final int srcOffset = i * shardSize;
            if (srcOffset < data.length) {
                final int copyLen = Math.min(shardSize, data.length - srcOffset);
                System.arraycopy(data, srcOffset, shards[i], 0, copyLen);
            }
        }
        if (shardSize == 0) {
            return shards;
        }

        for (int p = 0; p < parityShards; p++) {
            final byte[] parityOut = shards[dataShards + p];
            final int rowElem = dataShards + p;
            for (int c = 0; c < dataShards; c++) {
                final int coeff = INV[rowElem ^ c];
                final byte[] mulRow = MUL[coeff];
                final byte[] dataIn = shards[c];
                for (int b = 0; b < shardSize; b++) {
                    parityOut[b] ^= mulRow[dataIn[b] & 0xFF];
                }
            }
        }
        return shards;
    }

    /**
     * Reconstructs the original {@code originalLength}-byte payload from any {@code >= dataShards}
     * present shards out of {@code dataShards + parityShards}.
     *
     * @throws IllegalArgumentException if fewer than {@code dataShards} shards are present or shard
     *                                  lengths are inconsistent ({@code S-004})
     */
    public static byte[] reconstruct(
        final byte[][] shards,
        final boolean[] present,
        final int dataShards,
        final int parityShards,
        final int originalLength
    ) {
        Objects.requireNonNull(shards, "shards");
        Objects.requireNonNull(present, "present");
        validateParams(dataShards, parityShards);
        final int totalShards = dataShards + parityShards;
        if (shards.length != totalShards || present.length != totalShards) {
            throw new IllegalArgumentException(
                "Expected " + totalShards + " shard slots, got shards=" + shards.length + ", present=" + present.length
            );
        }
        if (originalLength < 0) {
            throw new IllegalArgumentException("originalLength must be >= 0, got " + originalLength);
        }

        final int expectedShardSize = originalLength == 0 ? 0 : (originalLength + dataShards - 1) / dataShards;
        int presentCount = 0;
        boolean allDataPresent = true;
        final int[] selectedRows = new int[dataShards];
        for (int i = 0; i < totalShards; i++) {
            if (present[i]) {
                if (shards[i] == null) {
                    throw new IllegalArgumentException("Shard " + i + " marked present but array is null");
                }
                if (shards[i].length != expectedShardSize) {
                    throw new IllegalArgumentException(
                        "Shard " + i + " length mismatch: expected " + expectedShardSize + ", got " + shards[i].length
                    );
                }
                if (presentCount < dataShards) {
                    selectedRows[presentCount] = i;
                }
                presentCount++;
            } else if (i < dataShards) {
                allDataPresent = false;
            }
        }
        if (presentCount < dataShards) {
            throw new IllegalArgumentException(
                "Insufficient shards for reconstruction: need at least " + dataShards + ", got " + presentCount
            );
        }
        if (originalLength == 0) {
            return new byte[0];
        }

        // Fast path: all k systematic data shards present -> direct copy with zero matrix inversion.
        if (allDataPresent) {
            return assembleDataShards(shards, dataShards, expectedShardSize, originalLength);
        }

        final int[][] subMatrix = new int[dataShards][dataShards];
        for (int r = 0; r < dataShards; r++) {
            final int rowIdx = selectedRows[r];
            if (rowIdx < dataShards) {
                subMatrix[r][rowIdx] = 1;
            } else {
                for (int c = 0; c < dataShards; c++) {
                    subMatrix[r][c] = INV[rowIdx ^ c];
                }
            }
        }

        final int[][] inverse = invertMatrix(subMatrix);
        final byte[][] recoveredData = new byte[dataShards][expectedShardSize];
        for (int dataRow = 0; dataRow < dataShards; dataRow++) {
            final byte[] out = recoveredData[dataRow];
            for (int col = 0; col < dataShards; col++) {
                final int coeff = inverse[dataRow][col];
                if (coeff == 0) {
                    continue;
                }
                final byte[] mulRow = MUL[coeff];
                final byte[] src = shards[selectedRows[col]];
                for (int b = 0; b < expectedShardSize; b++) {
                    out[b] ^= mulRow[src[b] & 0xFF];
                }
            }
        }
        return assembleDataShards(recoveredData, dataShards, expectedShardSize, originalLength);
    }

    /**
     * Computes {@code parityShards} Cauchy parity stripes of length {@code len} in-place from
     * {@code dataShards} systematic data stripes ({@code goldleaf-ADR-036} §3.7, {@code S-004}).
     * Caller owns and reuses the small stripe buffers (e.g. {@code 64 KiB}) to avoid multi-MiB
     * G1 humongous heap allocations.
     */
    public static void encodeStripe(
        final byte[][] dataInputs,
        final byte[][] parityOutputs,
        final int len,
        final int dataShards,
        final int parityShards
    ) {
        Objects.requireNonNull(dataInputs, "dataInputs");
        Objects.requireNonNull(parityOutputs, "parityOutputs");
        validateParams(dataShards, parityShards);
        if (len < 0) {
            throw new IllegalArgumentException("len must be >= 0, got " + len);
        }
        if (dataInputs.length < dataShards || parityOutputs.length < parityShards) {
            throw new IllegalArgumentException(
                "Stripe buffer arrays too small: data=" + dataInputs.length + " (need " + dataShards
                    + "), parity=" + parityOutputs.length + " (need " + parityShards + ")"
            );
        }
        if (len == 0) {
            return;
        }
        for (int p = 0; p < parityShards; p++) {
            final byte[] parityOut = parityOutputs[p];
            Arrays.fill(parityOut, 0, len, (byte) 0);
            final int rowElem = dataShards + p;
            for (int c = 0; c < dataShards; c++) {
                final int coeff = INV[rowElem ^ c];
                final byte[] mulRow = MUL[coeff];
                final byte[] dataIn = dataInputs[c];
                for (int b = 0; b < len; b++) {
                    parityOut[b] ^= mulRow[dataIn[b] & 0xFF];
                }
            }
        }
    }

    /**
     * Precomputes the {@code k x k} inverse decoding matrix for {@code selectedRows}
     * ({@code selectedRows.length == dataShards}, each entry in {@code [0, dataShards + parityShards)}).
     */
    public static int[][] buildDecodeMatrix(
        final int[] selectedRows,
        final int dataShards,
        final int parityShards
    ) {
        Objects.requireNonNull(selectedRows, "selectedRows");
        validateParams(dataShards, parityShards);
        final int totalShards = dataShards + parityShards;
        if (selectedRows.length != dataShards) {
            throw new IllegalArgumentException(
                "Expected " + dataShards + " selected rows, got " + selectedRows.length
            );
        }
        final int[][] subMatrix = new int[dataShards][dataShards];
        for (int r = 0; r < dataShards; r++) {
            final int rowIdx = selectedRows[r];
            if (rowIdx < 0 || rowIdx >= totalShards) {
                throw new IllegalArgumentException("selectedRows[" + r + "] out of range: " + rowIdx);
            }
            if (rowIdx < dataShards) {
                subMatrix[r][rowIdx] = 1;
            } else {
                for (int c = 0; c < dataShards; c++) {
                    subMatrix[r][c] = INV[rowIdx ^ c];
                }
            }
        }
        return invertMatrix(subMatrix);
    }

    /**
     * Recovers {@code dataShards} systematic data stripes of length {@code len} in-place using a
     * precomputed {@code inverse} matrix from {@link #buildDecodeMatrix(int[], int, int)}.
     */
    public static void decodeStripe(
        final byte[][] selectedInputs,
        final int[][] inverse,
        final byte[][] recoveredOutputs,
        final int len,
        final int dataShards
    ) {
        Objects.requireNonNull(selectedInputs, "selectedInputs");
        Objects.requireNonNull(inverse, "inverse");
        Objects.requireNonNull(recoveredOutputs, "recoveredOutputs");
        if (len < 0) {
            throw new IllegalArgumentException("len must be >= 0, got " + len);
        }
        if (selectedInputs.length < dataShards || inverse.length != dataShards || recoveredOutputs.length < dataShards) {
            throw new IllegalArgumentException("Invalid stripe/matrix dimensions for dataShards=" + dataShards);
        }
        if (len == 0) {
            return;
        }
        for (int dataRow = 0; dataRow < dataShards; dataRow++) {
            final byte[] out = recoveredOutputs[dataRow];
            Arrays.fill(out, 0, len, (byte) 0);
            for (int col = 0; col < dataShards; col++) {
                final int coeff = inverse[dataRow][col];
                if (coeff == 0) {
                    continue;
                }
                final byte[] mulRow = MUL[coeff];
                final byte[] src = selectedInputs[col];
                for (int b = 0; b < len; b++) {
                    out[b] ^= mulRow[src[b] & 0xFF];
                }
            }
        }
    }

    private static byte[] assembleDataShards(
        final byte[][] dataShardsArr,
        final int dataShards,
        final int shardSize,
        final int originalLength
    ) {
        final byte[] output = new byte[originalLength];
        int remaining = originalLength;
        for (int i = 0; i < dataShards && remaining > 0; i++) {
            final int copyLen = Math.min(shardSize, remaining);
            System.arraycopy(dataShardsArr[i], 0, output, i * shardSize, copyLen);
            remaining -= copyLen;
        }
        return output;
    }

    private static int[][] invertMatrix(final int[][] matrix) {
        final int n = matrix.length;
        final int[][] aug = new int[n][2 * n];
        for (int r = 0; r < n; r++) {
            System.arraycopy(matrix[r], 0, aug[r], 0, n);
            aug[r][n + r] = 1;
        }

        for (int col = 0; col < n; col++) {
            int pivotRow = -1;
            for (int r = col; r < n; r++) {
                if (aug[r][col] != 0) {
                    pivotRow = r;
                    break;
                }
            }
            if (pivotRow < 0) {
                throw new IllegalStateException("Singular GF(2^8) matrix during Reed-Solomon decode");
            }
            if (pivotRow != col) {
                final int[] tmp = aug[col];
                aug[col] = aug[pivotRow];
                aug[pivotRow] = tmp;
            }
            final int pivotInv = INV[aug[col][col]];
            if (pivotInv != 1) {
                final byte[] mulPivot = MUL[pivotInv];
                for (int c = col; c < 2 * n; c++) {
                    aug[col][c] = mulPivot[aug[col][c]] & 0xFF;
                }
            }
            for (int r = 0; r < n; r++) {
                if (r == col) {
                    continue;
                }
                final int factor = aug[r][col];
                if (factor == 0) {
                    continue;
                }
                final byte[] mulFactor = MUL[factor];
                for (int c = col; c < 2 * n; c++) {
                    aug[r][c] ^= (mulFactor[aug[col][c]] & 0xFF);
                }
            }
        }

        final int[][] inv = new int[n][n];
        for (int r = 0; r < n; r++) {
            inv[r] = Arrays.copyOfRange(aug[r], n, 2 * n);
        }
        return inv;
    }
}
