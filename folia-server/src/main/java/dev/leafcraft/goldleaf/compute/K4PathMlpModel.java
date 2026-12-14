package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable {@code GLK4MD01} quantized {@code INT8} MLP model for Tier-2 Hybrid {@code K4}
 * pathfinding ({@code goldleaf-ADR-035} §2.4, §2.6).
 *
 * <p>Loads and strictly validates {@code GLK4MD01} weights once at startup/reload (never on
 * region tick threads, {@code S-005}), stores weights in a pinned off-heap {@link Arena} for
 * zero-copy Tier-1 C11 FFM and OpenCL GPU batch evaluation ({@code S-002}), and provides
 * bit-identical {@code int32} forward-pass parity across Python, Java, C11, and RTX OpenCL.</p>
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-008, goldleaf-ADR-028, goldleaf-ADR-029
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class K4PathMlpModel implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(K4PathMlpModel.class);

    public static final String BUNDLED_RESOURCE = "/goldleaf/k4_model_small.bin";
    public static final String MAGIC = "GLK4MD01";
    public static final int EXPECTED_D_IN = 32;
    public static final int MAX_HIDDEN = 128;
    public static final int MIN_D_OUT = 11;
    public static final int MAX_D_OUT = 64;

    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final String OPENCL_K4_KERNEL_NAME = "goldleaf_entity_k4_mlp";
    private static final String OPENCL_K4_KERNEL_SRC = """
        __kernel void goldleaf_entity_k4_mlp(
            __global const uchar* in_bytes,
            __global uchar* state_unused,
            __global int* out_ints,
            __global const int* params,
            const int param_count,
            const int global_items
        ) {
            const int i = (int)get_global_id(0);
            if (i >= global_items || param_count < 17) {
                return;
            }
            const int n = params[0];
            if (i >= n) {
                return;
            }
            const int d_in = params[1];
            const int h1 = params[2];
            const int h2 = params[3];
            const int d_out = params[4];
            const int m1 = params[5];
            const int sh1 = params[6];
            const int m2 = params[7];
            const int sh2 = params[8];
            const int mode = params[9]; // 0 = raw int32 logits, 1 = packed int32
            const int off_w1 = params[10];
            const int off_b1 = params[11];
            const int off_w2 = params[12];
            const int off_b2 = params[13];
            const int off_w3 = params[14];
            const int off_b3 = params[15];
            const int off_x = params[16];

            __global const char* w1 = (__global const char*)(in_bytes + off_w1);
            __global const int* b1 = (__global const int*)(in_bytes + off_b1);
            __global const char* w2 = (__global const char*)(in_bytes + off_w2);
            __global const int* b2 = (__global const int*)(in_bytes + off_b2);
            __global const char* w3 = (__global const char*)(in_bytes + off_w3);
            __global const int* b3 = (__global const int*)(in_bytes + off_b3);
            __global const char* xi = (__global const char*)(in_bytes + off_x + i * d_in);

            int a1[128];
            int a2[128];
            int logits[64];

            for (int o = 0; o < h1; o++) {
                int acc = b1[o];
                const int wbase = o * d_in;
                for (int k = 0; k < d_in; k++) {
                    acc += (int)xi[k] * (int)w1[wbase + k];
                }
                if (acc < 0) {
                    acc = 0;
                }
                const long sc = ((long)acc * (long)m1) >> sh1;
                a1[o] = sc > 127L ? 127 : (int)sc;
            }
            for (int o = 0; o < h2; o++) {
                int acc = b2[o];
                const int wbase = o * h1;
                for (int k = 0; k < h1; k++) {
                    acc += a1[k] * (int)w2[wbase + k];
                }
                if (acc < 0) {
                    acc = 0;
                }
                const long sc = ((long)acc * (long)m2) >> sh2;
                a2[o] = sc > 127L ? 127 : (int)sc;
            }
            for (int o = 0; o < d_out; o++) {
                int acc = b3[o];
                const int wbase = o * h2;
                for (int k = 0; k < h2; k++) {
                    acc += a2[k] * (int)w3[wbase + k];
                }
                logits[o] = acc;
            }
            if (mode == 0) {
                const int obase = i * d_out;
                for (int o = 0; o < d_out; o++) {
                    out_ints[obase + o] = logits[o];
                }
            } else {
                int best_a = 0;
                int second_a = 4;
                int best_v = logits[0];
                int second_v = -2147483647 - 1;
                for (int a = 1; a < 9; a++) {
                    const int v = logits[a];
                    if (v > best_v) {
                        second_v = best_v;
                        second_a = best_a;
                        best_v = v;
                        best_a = a;
                    } else if (v > second_v) {
                        second_v = v;
                        second_a = a;
                    }
                }
                const int jump_bit = logits[9] > 0 ? 1 : 0;
                const int reach_bit = logits[10] > 0 ? 1 : 0;
                out_ints[i] = (best_a & 0xF) | (jump_bit << 4) | (reach_bit << 5) | ((second_a & 0xF) << 8);
            }
        }
        """;

    private static final AtomicReference<GoldLeafOpenClBridge.@Nullable CompiledKernel> SHARED_GPU_KERNEL =
        new AtomicReference<>();
    private static final Object GPU_KERNEL_LOCK = new Object();
    private static volatile boolean gpuKernelCompileAttempted = false;

    private static final AtomicReference<GoldLeafVulkanBridge.@Nullable CompiledPipeline> SHARED_VULKAN_PIPELINE =
        new AtomicReference<>();
    private static final Object VULKAN_PIPELINE_LOCK = new Object();
    private static volatile boolean vulkanPipelineCompileAttempted = false;

    private static final String VULKAN_K4_GLSL_SRC = """
        #version 450
        #extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
        layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;

        layout(std430, set = 0, binding = 0) writeonly buffer OutBuf {
            int out_ints[];
        };
        layout(std430, set = 0, binding = 1) readonly buffer InBuf {
            int in_words[];
        };
        layout(std430, set = 0, binding = 2) buffer AuxBuf {
            uint aux_unused[];
        };
        layout(push_constant) uniform PushConstants {
            int pc[16];
        };

        int readI8(int byteOffset) {
            int w = in_words[byteOffset >> 2];
            int shift = (byteOffset & 3) << 3;
            int b = (w >> shift) & 0xFF;
            return (b >= 128) ? (b - 256) : b;
        }

        int readI32(int byteOffset) {
            return in_words[byteOffset >> 2];
        }

        void main() {
            int i = int(gl_GlobalInvocationID.x);
            int n = pc[0];
            if (i >= n) return;
            int d_in = pc[1];
            int h1 = pc[2];
            int h2 = pc[3];
            int d_out = pc[4];
            int m1 = pc[5];
            int sh1 = pc[6];
            int m2 = pc[7];
            int sh2 = pc[8];
            int mode = pc[9];
            int off_w1 = pc[10];
            int off_b1 = pc[11];
            int off_w2 = pc[12];
            int off_b2 = pc[13];
            int off_w3 = pc[14];
            int off_b3 = pc[15];
            int off_x = (off_b3 + d_out * 4 + 63) & (~63);

            int a1[128];
            int a2[128];
            int logits[64];

            int xi_base = off_x + i * d_in;
            for (int o = 0; o < h1; o++) {
                int acc = readI32(off_b1 + o * 4);
                int wbase = off_w1 + o * d_in;
                for (int k = 0; k < d_in; k++) {
                    acc += readI8(xi_base + k) * readI8(wbase + k);
                }
                if (acc < 0) acc = 0;
                int64_t sc = (int64_t(acc) * int64_t(m1)) >> uint(sh1);
                a1[o] = (sc > 127L) ? 127 : int(sc);
            }
            for (int o = 0; o < h2; o++) {
                int acc = readI32(off_b2 + o * 4);
                int wbase = off_w2 + o * h1;
                for (int k = 0; k < h1; k++) {
                    acc += a1[k] * readI8(wbase + k);
                }
                if (acc < 0) acc = 0;
                int64_t sc = (int64_t(acc) * int64_t(m2)) >> uint(sh2);
                a2[o] = (sc > 127L) ? 127 : int(sc);
            }
            for (int o = 0; o < d_out; o++) {
                int acc = readI32(off_b3 + o * 4);
                int wbase = off_w3 + o * h2;
                for (int k = 0; k < h2; k++) {
                    acc += a2[k] * readI8(wbase + k);
                }
                logits[o] = acc;
            }
            if (mode == 0) {
                int dst = i * d_out;
                for (int o = 0; o < d_out; o++) {
                    out_ints[dst + o] = logits[o];
                }
            } else {
                int best_a = 0;
                int second_a = 4;
                int best_v = logits[0];
                int second_v = (-2147483647 - 1);
                for (int a = 1; a < 9; a++) {
                    int v = logits[a];
                    if (v > best_v) {
                        second_v = best_v;
                        second_a = best_a;
                        best_v = v;
                        best_a = a;
                    } else if (v > second_v) {
                        second_v = v;
                        second_a = a;
                    }
                }
                int jump_bit = (logits[9] > 0) ? 1 : 0;
                int reach_bit = (logits[10] > 0) ? 1 : 0;
                out_ints[i] = (best_a & 0xF) | (jump_bit << 4) | (reach_bit << 5) | ((second_a & 0xF) << 8);
            }
        }
        """;

    private static final Object GLOBAL_MODEL_LOCK = new Object();
    private static volatile @Nullable K4PathMlpModel globalModel;
    private static volatile @Nullable String globalModelPathKey;
    private static volatile @Nullable String globalLoadRequestedKey;

    private final int dIn;
    private final int h1;
    private final int h2;
    private final int dOut;
    private final int m1;
    private final int sh1;
    private final int m2;
    private final int sh2;
    private final String sourceLabel;

    private final byte[] w1;
    private final int[] b1;
    private final byte[] w2;
    private final int[] b2;
    private final byte[] w3;
    private final int[] b3;

    private final Arena arena;
    private final MemorySegment w1Seg;
    private final MemorySegment b1Seg;
    private final MemorySegment w2Seg;
    private final MemorySegment b2Seg;
    private final MemorySegment w3Seg;
    private final MemorySegment b3Seg;
    private final MemorySegment modelDesc80Seg;
    private final byte[] packedWeightBlob;
    private final int offW1;
    private final int offB1;
    private final int offW2;
    private final int offB2;
    private final int offW3;
    private final int offB3;
    private final int alignedWeightsBytes;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object gpuStagingLock = new Object();
    private @Nullable ByteBuffer gpuInStaging;
    private @Nullable ByteBuffer gpuOutStaging;
    private boolean gpuWeightsStaged;

    public record ReferenceSamples(int n, int dIn, int dOut, byte[] xIn, int[] refLogits) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final ReferenceSamples that)) {
                return false;
            }
            return this.n == that.n
                && this.dIn == that.dIn
                && this.dOut == that.dOut
                && Arrays.equals(this.xIn, that.xIn)
                && Arrays.equals(this.refLogits, that.refLogits);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.n, this.dIn, this.dOut);
            result = 31 * result + Arrays.hashCode(this.xIn);
            return 31 * result + Arrays.hashCode(this.refLogits);
        }

        @Override
        public String toString() {
            return "ReferenceSamples[n=" + this.n
                + ", dIn=" + this.dIn
                + ", dOut=" + this.dOut
                + ", xIn=" + Arrays.toString(this.xIn)
                + ", refLogits=" + Arrays.toString(this.refLogits) + "]";
        }
    }

    private K4PathMlpModel(
        final int dIn,
        final int h1,
        final int h2,
        final int dOut,
        final int m1,
        final int sh1,
        final int m2,
        final int sh2,
        final byte[] w1,
        final int[] b1,
        final byte[] w2,
        final int[] b2,
        final byte[] w3,
        final int[] b3,
        final String sourceLabel
    ) {
        this.dIn = dIn;
        this.h1 = h1;
        this.h2 = h2;
        this.dOut = dOut;
        this.m1 = m1;
        this.sh1 = sh1;
        this.m2 = m2;
        this.sh2 = sh2;
        this.w1 = w1;
        this.b1 = b1;
        this.w2 = w2;
        this.b2 = b2;
        this.w3 = w3;
        this.b3 = b3;
        this.sourceLabel = sourceLabel;

        this.offW1 = 0;
        this.offB1 = align4(this.offW1 + w1.length);
        this.offW2 = align4(this.offB1 + b1.length * 4);
        this.offB2 = align4(this.offW2 + w2.length);
        this.offW3 = align4(this.offB2 + b2.length * 4);
        this.offB3 = align4(this.offW3 + w3.length);
        this.alignedWeightsBytes = align64(this.offB3 + b3.length * 4);

        this.packedWeightBlob = new byte[this.alignedWeightsBytes];
        final ByteBuffer bb = ByteBuffer.wrap(this.packedWeightBlob).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(this.offW1);
        bb.put(w1);
        bb.position(this.offB1);
        for (int v : b1) {
            bb.putInt(v);
        }
        bb.position(this.offW2);
        bb.put(w2);
        bb.position(this.offB2);
        for (int v : b2) {
            bb.putInt(v);
        }
        bb.position(this.offW3);
        bb.put(w3);
        bb.position(this.offB3);
        for (int v : b3) {
            bb.putInt(v);
        }

        this.arena = Arena.ofShared();
        final MemorySegment slab = this.arena.allocate(this.alignedWeightsBytes, 64L);
        MemorySegment.copy(this.packedWeightBlob, 0, slab, ValueLayout.JAVA_BYTE, 0L, this.alignedWeightsBytes);
        this.w1Seg = slab.asSlice(this.offW1, w1.length);
        this.b1Seg = slab.asSlice(this.offB1, (long) b1.length * 4L);
        this.w2Seg = slab.asSlice(this.offW2, w2.length);
        this.b2Seg = slab.asSlice(this.offB2, (long) b2.length * 4L);
        this.w3Seg = slab.asSlice(this.offW3, w3.length);
        this.b3Seg = slab.asSlice(this.offB3, (long) b3.length * 4L);

        final ValueLayout.OfLong longLe = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
        this.modelDesc80Seg = this.arena.allocate(GoldLeafNativeBridge.GL_K4_MODEL_DESC_BYTES, 64L);
        this.modelDesc80Seg.set(longLe, 0L, this.w1Seg.address());
        this.modelDesc80Seg.set(longLe, 8L, this.b1Seg.address());
        this.modelDesc80Seg.set(longLe, 16L, this.w2Seg.address());
        this.modelDesc80Seg.set(longLe, 24L, this.b2Seg.address());
        this.modelDesc80Seg.set(longLe, 32L, this.w3Seg.address());
        this.modelDesc80Seg.set(longLe, 40L, this.b3Seg.address());
        this.modelDesc80Seg.set(INT_LE, 48L, this.dIn);
        this.modelDesc80Seg.set(INT_LE, 52L, this.h1);
        this.modelDesc80Seg.set(INT_LE, 56L, this.h2);
        this.modelDesc80Seg.set(INT_LE, 60L, this.dOut);
        this.modelDesc80Seg.set(INT_LE, 64L, this.m1);
        this.modelDesc80Seg.set(INT_LE, 68L, this.sh1);
        this.modelDesc80Seg.set(INT_LE, 72L, this.m2);
        this.modelDesc80Seg.set(INT_LE, 76L, this.sh2);
    }

    /**
     * Returns the persistent 80-byte off-heap {@code GlK4ModelDesc80} descriptor for
     * {@link NativeComputeRing#enqueueK4Int8Infer} ({@code goldleaf-ADR-049} {@code TICKLESS-05}).
     */
    public MemorySegment nativeModelDesc80() {
        return this.modelDesc80Seg;
    }

    private static int align4(final int v) {
        return (v + 3) & ~3;
    }

    private static int align64(final int v) {
        return (v + 63) & ~63;
    }

    public int dIn() {
        return this.dIn;
    }

    public int h1() {
        return this.h1;
    }

    public int h2() {
        return this.h2;
    }

    public int dOut() {
        return this.dOut;
    }

    public int m1() {
        return this.m1;
    }

    public int sh1() {
        return this.sh1;
    }

    public int m2() {
        return this.m2;
    }

    public int sh2() {
        return this.sh2;
    }

    public int alignedWeightsBytes() {
        return this.alignedWeightsBytes;
    }

    public String sourceLabel() {
        return this.sourceLabel;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            synchronized (this.gpuStagingLock) {
                this.gpuInStaging = null;
                this.gpuOutStaging = null;
                this.gpuWeightsStaged = false;
            }
            this.arena.close();
        }
    }

    /**
     * Non-blocking O(1) lookup for the globally loaded {@link K4PathMlpModel} ({@code S-005}).
     *
     * <p>If weights for {@code customPath} have not been loaded yet, schedules a single off-thread
     * load via {@link CompletableFuture#runAsync(Runnable)} and returns {@code null} immediately so
     * the calling Folia region thread never performs disk or classpath I/O.</p>
     */
    public static @Nullable K4PathMlpModel getLoadedOrScheduleAsync(final @Nullable String customPath) {
        final String key = customPath == null ? "" : customPath.trim();
        final K4PathMlpModel existing = globalModel;
        if (existing != null && !existing.isClosed() && key.equals(globalModelPathKey)) {
            return existing;
        }
        if (!key.equals(globalLoadRequestedKey)) {
            synchronized (GLOBAL_MODEL_LOCK) {
                if (!key.equals(globalLoadRequestedKey)) {
                    globalLoadRequestedKey = key;
                    CompletableFuture.runAsync(() -> getOrLoadGlobal(key));
                }
            }
        }
        return null;
    }

    /**
     * Synchronously loads the globally cached {@link K4PathMlpModel} for {@code customPath}
     * (empty = bundled {@link #BUNDLED_RESOURCE}) off the tick thread, failing closed with
     * {@code WARN} on error ({@code S-004}).
     */
    public static @Nullable K4PathMlpModel getOrLoadGlobal(final @Nullable String customPath) {
        final String key = customPath == null ? "" : customPath.trim();
        final K4PathMlpModel existing = globalModel;
        if (existing != null && !existing.isClosed() && key.equals(globalModelPathKey)) {
            return existing;
        }
        synchronized (GLOBAL_MODEL_LOCK) {
            final K4PathMlpModel cur = globalModel;
            if (cur != null && !cur.isClosed() && key.equals(globalModelPathKey)) {
                return cur;
            }
            try {
                final K4PathMlpModel loaded = key.isEmpty() ? loadBundled() : loadFromPath(Path.of(key));
                globalModel = loaded;
                globalModelPathKey = key;
                if (cur != null) {
                    cur.close();
                }
                LOGGER.info(
                    "[GoldLeaf-K4] Loaded GLK4MD01 model {} ({}->{}->{}->{}, {} bytes pinned)",
                    loaded.sourceLabel, loaded.dIn, loaded.h1, loaded.h2, loaded.dOut, loaded.alignedWeightsBytes
                );
                return loaded;
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-K4] Failed to load K4 weights '{}' (failing closed to vanilla A*)", key.isEmpty() ? BUNDLED_RESOURCE : key, ex);
                globalModel = null;
                globalModelPathKey = key;
                return null;
            }
        }
    }

    public static void shutdownGlobal() {
        synchronized (GLOBAL_MODEL_LOCK) {
            final K4PathMlpModel cur = globalModel;
            globalModel = null;
            globalModelPathKey = null;
            globalLoadRequestedKey = null;
            if (cur != null) {
                cur.close();
            }
        }
        final GoldLeafOpenClBridge.CompiledKernel kern = SHARED_GPU_KERNEL.getAndSet(null);
        if (kern != null && !kern.isClosed()) {
            kern.close();
        }
        gpuKernelCompileAttempted = false;
        final GoldLeafVulkanBridge.CompiledPipeline vkPipe = SHARED_VULKAN_PIPELINE.getAndSet(null);
        if (vkPipe != null && !vkPipe.isClosed()) {
            vkPipe.close();
        }
        vulkanPipelineCompileAttempted = false;
    }

    public static K4PathMlpModel loadBundled() throws IOException {
        final byte[] raw = readBundledRawBytes();
        return fromBytes(raw, "classpath:" + BUNDLED_RESOURCE);
    }

    public static byte[] readBundledRawBytes() throws IOException {
        try (InputStream is = K4PathMlpModel.class.getResourceAsStream(BUNDLED_RESOURCE)) {
            if (is == null) {
                throw new IOException("Missing bundled K4 weights resource: " + BUNDLED_RESOURCE);
            }
            return is.readAllBytes();
        }
    }

    public static K4PathMlpModel loadFromPath(final Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("K4 weights file does not exist: " + path);
        }
        final byte[] raw = Files.readAllBytes(path);
        return fromBytes(raw, path.toString());
    }

    public static K4PathMlpModel fromBytes(final byte[] raw, final String sourceLabel) throws IOException {
        if (raw.length < 40) {
            throw new IOException("GLK4MD01 file too short (" + raw.length + " bytes)");
        }
        final String magic = new String(raw, 0, 8, StandardCharsets.US_ASCII);
        if (!MAGIC.equals(magic)) {
            throw new IOException("Bad GLK4MD01 magic: " + magic);
        }
        final ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(8);
        final int dIn = bb.getInt();
        final int h1 = bb.getInt();
        final int h2 = bb.getInt();
        final int dOut = bb.getInt();
        final int m1 = bb.getInt();
        final int sh1 = bb.getInt();
        final int m2 = bb.getInt();
        final int sh2 = bb.getInt();

        if (dIn != EXPECTED_D_IN || h1 <= 0 || h1 > MAX_HIDDEN || h2 <= 0 || h2 > MAX_HIDDEN
            || dOut < MIN_D_OUT || dOut > MAX_D_OUT
            || sh1 < 0 || sh1 > 31 || sh2 < 0 || sh2 > 31 || m1 < 0 || m2 < 0) {
            throw new IOException(
                "Invalid GLK4MD01 header dims/quant: dIn=" + dIn + " h1=" + h1 + " h2=" + h2
                    + " dOut=" + dOut + " m1=" + m1 + " sh1=" + sh1 + " m2=" + m2 + " sh2=" + sh2
            );
        }

        final long requiredWeightBytes =
            (long) h1 * dIn + (long) h1 * 4L
                + (long) h2 * h1 + (long) h2 * 4L
                + (long) dOut * h2 + (long) dOut * 4L;
        if (bb.remaining() < requiredWeightBytes) {
            throw new IOException("Truncated GLK4MD01 weights: need " + requiredWeightBytes + ", have " + bb.remaining());
        }

        final byte[] w1 = new byte[h1 * dIn];
        bb.get(w1);
        final int[] b1 = new int[h1];
        for (int i = 0; i < h1; i++) {
            b1[i] = bb.getInt();
        }
        final byte[] w2 = new byte[h2 * h1];
        bb.get(w2);
        final int[] b2 = new int[h2];
        for (int i = 0; i < h2; i++) {
            b2[i] = bb.getInt();
        }
        final byte[] w3 = new byte[dOut * h2];
        bb.get(w3);
        final int[] b3 = new int[dOut];
        for (int i = 0; i < dOut; i++) {
            b3[i] = bb.getInt();
        }

        return new K4PathMlpModel(dIn, h1, h2, dOut, m1, sh1, m2, sh2, w1, b1, w2, b2, w3, b3, sourceLabel);
    }

    /**
     * Parses the optional embedded Python reference validation samples appended to {@code GLK4MD01}
     * files produced by {@code scripts/train_k4_path_mlp.py} (used by Gate 1 parity tests).
     */
    public static @Nullable ReferenceSamples readReferenceSamples(final byte[] raw) throws IOException {
        if (raw.length < 40) {
            return null;
        }
        final ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(8);
        final int dIn = bb.getInt();
        final int h1 = bb.getInt();
        final int h2 = bb.getInt();
        final int dOut = bb.getInt();
        bb.position(40);
        final int skip = h1 * dIn + h1 * 4 + h2 * h1 + h2 * 4 + dOut * h2 + dOut * 4;
        if (bb.remaining() < skip + 4) {
            return null;
        }
        bb.position(40 + skip);
        final int n = bb.getInt();
        if (n <= 0 || bb.remaining() < (long) n * dIn + (long) n * dOut * 4L) {
            return null;
        }
        final byte[] x = new byte[n * dIn];
        bb.get(x);
        final int[] ref = new int[n * dOut];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = bb.getInt();
        }
        return new ReferenceSamples(n, dIn, dOut, x, ref);
    }

    /**
     * Pure-Java bit-exact reference matching Python {@code QuantizedMLP.forward_int8},
     * C11 {@code gl_entity_k4_mlp_eval_batch}, and OpenCL {@code goldleaf_entity_k4_mlp}.
     */
    public void evalJava(
        final byte[] xIn,
        final int n,
        final int @Nullable [] outLogits,
        final int @Nullable [] outPacked
    ) {
        final int[] a1 = new int[this.h1];
        final int[] a2 = new int[this.h2];
        final int[] logits = new int[this.dOut];
        for (int i = 0; i < n; i++) {
            final int xBase = i * this.dIn;
            for (int o = 0; o < this.h1; o++) {
                int acc = this.b1[o];
                final int wBase = o * this.dIn;
                for (int k = 0; k < this.dIn; k++) {
                    acc += xIn[xBase + k] * this.w1[wBase + k];
                }
                if (acc < 0) {
                    acc = 0;
                }
                final long sc = ((long) acc * (long) this.m1) >> this.sh1;
                a1[o] = sc > 127L ? 127 : (int) sc;
            }
            for (int o = 0; o < this.h2; o++) {
                int acc = this.b2[o];
                final int wBase = o * this.h1;
                for (int k = 0; k < this.h1; k++) {
                    acc += a1[k] * this.w2[wBase + k];
                }
                if (acc < 0) {
                    acc = 0;
                }
                final long sc = ((long) acc * (long) this.m2) >> this.sh2;
                a2[o] = sc > 127L ? 127 : (int) sc;
            }
            for (int o = 0; o < this.dOut; o++) {
                int acc = this.b3[o];
                final int wBase = o * this.h2;
                for (int k = 0; k < this.h2; k++) {
                    acc += a2[k] * this.w3[wBase + k];
                }
                logits[o] = acc;
            }
            if (outLogits != null) {
                System.arraycopy(logits, 0, outLogits, i * this.dOut, this.dOut);
            }
            if (outPacked != null) {
                outPacked[i] = packLogits(logits);
            }
        }
    }

    public static int packLogits(final int[] logits) {
        int bestA = 0;
        int secondA = 4;
        int bestV = logits[0];
        int secondV = Integer.MIN_VALUE;
        for (int a = 1; a < 9; a++) {
            final int v = logits[a];
            if (v > bestV) {
                secondV = bestV;
                secondA = bestA;
                bestV = v;
                bestA = a;
            } else if (v > secondV) {
                secondV = v;
                secondA = a;
            }
        }
        final int jumpBit = logits[9] > 0 ? 1 : 0;
        final int reachBit = logits[10] > 0 ? 1 : 0;
        return (bestA & 0xF) | (jumpBit << 4) | (reachBit << 5) | ((secondA & 0xF) << 8);
    }

    public static int unpackBestAction(final int packed) {
        return packed & 0xF;
    }

    public static int unpackSecondAction(final int packed) {
        return (packed >>> 8) & 0xF;
    }

    public static boolean unpackJump(final int packed) {
        return (packed & (1 << 4)) != 0;
    }

    public static boolean unpackCanReach(final int packed) {
        return (packed & (1 << 5)) != 0;
    }

    /**
     * Evaluates {@code n} samples via Tier-1 C11 FFM ({@code gl_entity_k4_mlp_eval_batch}).
     *
     * @return {@code true} if executed natively via C11 FFM, {@code false} if unavailable
     */
    public boolean evalNativeC11(
        final MemorySegment xInSeg,
        final @Nullable MemorySegment outLogitsSeg,
        final @Nullable MemorySegment outPackedSeg,
        final int n
    ) {
        if (this.closed.get() || n <= 0) {
            return false;
        }
        final NativeComputeRing ring = NativeComputeRing.forCurrentThread();
        final int rc = ring.enqueueK4Int8Infer(
            30L,
            xInSeg,
            outLogitsSeg,
            outPackedSeg,
            this.modelDesc80Seg,
            n
        ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
        return rc == GoldLeafNativeBridge.GL_OK;
    }

    /**
     * Fast single-entity packed evaluation using Tier-1 C11 FFM on caller-owned off-heap scratch
     * segments, falling back to pure Java if native acceleration is disabled.
     */
    public int evalSinglePacked(
        final MemorySegment x32Seg,
        final MemorySegment outPacked1Seg,
        final byte[] fallbackX32,
        final int[] fallbackOut1
    ) {
        if (!this.closed.get() && evalNativeC11(x32Seg, null, outPacked1Seg, 1)) {
            return outPacked1Seg.get(INT_LE, 0L);
        }
        MemorySegment.copy(x32Seg, ValueLayout.JAVA_BYTE, 0L, fallbackX32, 0, this.dIn);
        evalJava(fallbackX32, 1, null, fallbackOut1);
        return fallbackOut1[0];
    }

    /**
     * Evaluates a batch of {@code n} samples on the OpenCL GPU via
     * {@link GoldLeafOpenClBridge#dispatchComputeKernel}, writing either raw {@code int32} logits
     * ({@code packedMode == false}) or packed action words ({@code packedMode == true}).
     */
    public boolean evalGpuOpenCl(
        final byte[] xIn,
        final int n,
        final boolean packedMode,
        final int[] outInts
    ) {
        if (this.closed.get() || n <= 0) {
            return false;
        }
        final GoldLeafOpenClBridge.CompiledKernel kernel = ensureGpuKernel();
        if (kernel == null) {
            return false;
        }
        final int inBytes = this.alignedWeightsBytes + n * this.dIn;
        final int outCount = packedMode ? n : n * this.dOut;
        final int outBytes = outCount * 4;
        if (outInts.length < outCount) {
            return false;
        }
        final int[] params = new int[] {
            n, this.dIn, this.h1, this.h2, this.dOut,
            this.m1, this.sh1, this.m2, this.sh2,
            packedMode ? 1 : 0,
            this.offW1, this.offB1, this.offW2, this.offB2, this.offW3, this.offB3,
            this.alignedWeightsBytes
        };
        synchronized (this.gpuStagingLock) {
            if (this.closed.get()) {
                return false;
            }
            final ByteBuffer inBuf = prepareGpuInStagingLocked(inBytes, xIn, n);
            final ByteBuffer outBuf = ensureGpuOutStagingLocked(outBytes);
            final int rc = kernel.dispatchComputeKernel(
                inBuf, inBytes, null, outBuf, outBytes, params, n, 128, false, null
            );
            if (rc != OpenClFailureCircuitBreaker.CL_SUCCESS) {
                LOGGER.warn("[GoldLeaf-K4] OpenCL K4 dispatch returned error {}", rc);
                return false;
            }
            outBuf.position(0);
            outBuf.limit(outBytes);
            outBuf.asIntBuffer().get(outInts, 0, outCount);
            return true;
        }
    }

    /**
     * Evaluates a batch of {@code n} samples on the Vulkan Compute ({@code SPIR-V}) GPU via
     * {@link GoldLeafVulkanBridge}, matching {@link #evalJava}, {@link #evalNativeC11}, and
     * {@link #evalGpuOpenCl} bit-for-bit ({@code goldleaf-ADR-029} §3, {@code goldleaf-ADR-035} §2.4).
     */
    public boolean evalGpuVulkan(
        final byte[] xIn,
        final int n,
        final boolean packedMode,
        final int[] outInts
    ) {
        if (this.closed.get() || n <= 0) {
            return false;
        }
        final GoldLeafVulkanBridge.CompiledPipeline pipe = ensureVulkanPipeline();
        if (pipe == null) {
            return false;
        }
        final int inBytes = this.alignedWeightsBytes + n * this.dIn;
        final int outCount = packedMode ? n : n * this.dOut;
        final int outBytes = outCount * 4;
        if (outInts.length < outCount) {
            return false;
        }
        final int[] pc = new int[] {
            n, this.dIn, this.h1, this.h2, this.dOut,
            this.m1, this.sh1, this.m2, this.sh2,
            packedMode ? 1 : 0,
            this.offW1, this.offB1, this.offW2, this.offB2, this.offW3, this.offB3
        };
        final int groups = (n + 63) / 64;
        synchronized (this.gpuStagingLock) {
            if (this.closed.get()) {
                return false;
            }
            final ByteBuffer inBuf = prepareGpuInStagingLocked(inBytes, xIn, n);
            final ByteBuffer outBuf = ensureGpuOutStagingLocked(outBytes);
            final int rc = pipe.dispatch(inBuf, inBytes, outBuf, outBytes, null, 0, pc, groups, 1, 1, null);
            if (rc != 0) {
                LOGGER.warn("[GoldLeaf-K4] Vulkan K4 dispatch returned error {}", rc);
                return false;
            }
            outBuf.position(0);
            outBuf.limit(outBytes);
            outBuf.asIntBuffer().get(outInts, 0, outCount);
            return true;
        }
    }

    private ByteBuffer prepareGpuInStagingLocked(final int requiredBytes, final byte[] xIn, final int n) {
        if (this.gpuInStaging == null || this.gpuInStaging.capacity() < requiredBytes) {
            final int cap = Math.max(requiredBytes, this.alignedWeightsBytes + 256 * this.dIn);
            this.gpuInStaging = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
            this.gpuWeightsStaged = false;
        }
        final ByteBuffer buf = this.gpuInStaging;
        buf.clear();
        if (!this.gpuWeightsStaged) {
            buf.put(this.packedWeightBlob, 0, this.alignedWeightsBytes);
            this.gpuWeightsStaged = true;
        } else {
            buf.position(this.alignedWeightsBytes);
        }
        buf.put(xIn, 0, n * this.dIn);
        buf.flip();
        return buf;
    }

    private ByteBuffer ensureGpuOutStagingLocked(final int requiredBytes) {
        if (this.gpuOutStaging == null || this.gpuOutStaging.capacity() < requiredBytes) {
            final int cap = Math.max(requiredBytes, 256 * this.dOut * 4);
            this.gpuOutStaging = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
        }
        this.gpuOutStaging.clear();
        return this.gpuOutStaging;
    }

    private static GoldLeafVulkanBridge.@Nullable CompiledPipeline ensureVulkanPipeline() {
        final GoldLeafVulkanBridge.CompiledPipeline existing = SHARED_VULKAN_PIPELINE.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (vulkanPipelineCompileAttempted) {
            return null;
        }
        // Never invoke glslc / vkCreateComputePipelines synchronously on a Folia region tick thread (S-005).
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()) {
            synchronized (VULKAN_PIPELINE_LOCK) {
                if (!vulkanPipelineCompileAttempted) {
                    vulkanPipelineCompileAttempted = true;
                    CompletableFuture.runAsync(K4PathMlpModel::compileVulkanPipelineSync);
                }
            }
            return null;
        }
        synchronized (VULKAN_PIPELINE_LOCK) {
            final GoldLeafVulkanBridge.CompiledPipeline again = SHARED_VULKAN_PIPELINE.get();
            if (again != null && !again.isClosed()) {
                return again;
            }
            if (vulkanPipelineCompileAttempted) {
                return null;
            }
            vulkanPipelineCompileAttempted = true;
            return compileVulkanPipelineSync();
        }
    }

    private static GoldLeafVulkanBridge.@Nullable CompiledPipeline compileVulkanPipelineSync() {
        if (GoldLeafVulkanBridge.initialize() <= 0) {
            return null;
        }
        final GoldLeafVulkanBridge.CompiledPipeline compiled =
            GoldLeafVulkanBridge.compileGlsl(0, VULKAN_K4_GLSL_SRC);
        if (compiled != null) {
            SHARED_VULKAN_PIPELINE.set(compiled);
        }
        return compiled;
    }

    private static GoldLeafOpenClBridge.@Nullable CompiledKernel ensureGpuKernel() {
        final GoldLeafOpenClBridge.CompiledKernel existing = SHARED_GPU_KERNEL.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (gpuKernelCompileAttempted) {
            return null;
        }
        // Never invoke OpenCL kernel compilation synchronously on a Folia region tick thread (S-005).
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()) {
            synchronized (GPU_KERNEL_LOCK) {
                if (!gpuKernelCompileAttempted) {
                    gpuKernelCompileAttempted = true;
                    CompletableFuture.runAsync(K4PathMlpModel::compileOpenClKernelSync);
                }
            }
            return null;
        }
        synchronized (GPU_KERNEL_LOCK) {
            final GoldLeafOpenClBridge.CompiledKernel again = SHARED_GPU_KERNEL.get();
            if (again != null && !again.isClosed()) {
                return again;
            }
            if (gpuKernelCompileAttempted) {
                return null;
            }
            gpuKernelCompileAttempted = true;
            return compileOpenClKernelSync();
        }
    }

    private static GoldLeafOpenClBridge.@Nullable CompiledKernel compileOpenClKernelSync() {
        if (GoldLeafOpenClBridge.initialize() <= 0) {
            return null;
        }
        final GoldLeafOpenClBridge.CompiledKernel compiled =
            GoldLeafOpenClBridge.compileFromSource(0, OPENCL_K4_KERNEL_SRC, OPENCL_K4_KERNEL_NAME, "", null);
        if (compiled != null) {
            SHARED_GPU_KERNEL.set(compiled);
        }
        return compiled;
    }
}
