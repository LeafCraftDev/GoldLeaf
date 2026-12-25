package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.network.CipherEncoder;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable per-EventLoop broadcast wave executed strictly inside a Netty EventLoop thread
 * ({@code goldleaf-ADR-009} §1.2, §2.2; {@code goldleaf-ADR-039}).
 *
 * <p>Supports two complementary delivery encodings within the same coalesced per-viewer buffer:
 * <ul>
 *   <li><strong>Group-exclude packets:</strong> shared crowd packets targeting an entire
 *   {@code groupMembers[g]} slice with an optional single excluded {@code localViewerId}. The
 *   EventLoop thread compacts/reuses contiguous bytes and emits {@code 1..k+1} bulk
 *   {@link ByteBuf#writeBytes(byte[], int, int)} runs per viewer instead of one tiny write per
 *   packet, preserving exact ascending packet FIFO order.</li>
 *   <li><strong>Individual packets:</strong> arbitrary partial-crowd viewer delivery lists emitted
 *   strictly after group packets (entities can only transition verified &rarr; non-verified mid-tick,
 *   never reverse, preserving 100% per-entity FIFO parity, {@code S-001}).</li>
 * </ul></p>
 *
 * <p>Because each viewer receives an unshared {@link ByteBuf} ({@code refCnt == 1}), downstream
 * in-place {@link net.minecraft.network.CipherEncoder} AES-CFB8 encryption never aliases shared
 * memory ({@code S-001}). All allocated buffers are released in {@code finally} on inactive
 * channels or exceptional exit paths ({@code S-002}, {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-039
 * @trace S-001, S-002, S-004
 */
final class EventLoopBroadcastWave implements Runnable {

    private static final Logger LOGGER = LoggerFactory.getLogger(EventLoopBroadcastWave.class);
    static final int[] EMPTY_INTS = new int[0];
    static final int[][] EMPTY_INT_MATRIX = new int[0][];

    final byte[] framedSlab;
    final Channel[] channels;
    final ChannelHandlerContext[] writeCtxs;
    final @Nullable ChannelHandlerContext @Nullable [] encryptCtxs;
    final int[] viewerTotalBytes;
    final int[] packetOffsets;
    final int[] packetLengths;
    final int[] packetViewerEnd;
    final int[] viewerIds;
    final int viewerCount;
    final int packetCount;

    final int[][] groupMembers;
    final int[] groupTotalBytes;
    final int[] viewerExcludedBytes;
    final int[] groupPacketGroup;
    final int[] groupPacketOffsets;
    final int[] groupPacketLengths;
    final int[] groupPacketExclude;
    final int groupCount;
    final int groupPacketCount;

    EventLoopBroadcastWave(
        final byte[] framedSlab,
        final Channel[] channels,
        final ChannelHandlerContext[] writeCtxs,
        final int[] viewerTotalBytes,
        final int[] packetOffsets,
        final int[] packetLengths,
        final int[] packetViewerEnd,
        final int[] viewerIds
    ) {
        this(
            framedSlab,
            channels,
            writeCtxs,
            viewerTotalBytes,
            packetOffsets,
            packetLengths,
            packetViewerEnd,
            viewerIds,
            EMPTY_INT_MATRIX,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS
        );
    }

    EventLoopBroadcastWave(
        final byte[] framedSlab,
        final Channel[] channels,
        final ChannelHandlerContext[] writeCtxs,
        final int[] viewerTotalBytes,
        final int[] packetOffsets,
        final int[] packetLengths,
        final int[] packetViewerEnd,
        final int[] viewerIds,
        final int[][] groupMembers,
        final int[] groupTotalBytes,
        final int[] viewerExcludedBytes,
        final int[] groupPacketGroup,
        final int[] groupPacketOffsets,
        final int[] groupPacketLengths,
        final int[] groupPacketExclude
    ) {
        this(
            framedSlab,
            channels,
            writeCtxs,
            null,
            viewerTotalBytes,
            packetOffsets,
            packetLengths,
            packetViewerEnd,
            viewerIds,
            groupMembers,
            groupTotalBytes,
            viewerExcludedBytes,
            groupPacketGroup,
            groupPacketOffsets,
            groupPacketLengths,
            groupPacketExclude
        );
    }

    EventLoopBroadcastWave(
        final byte[] framedSlab,
        final Channel[] channels,
        final ChannelHandlerContext[] writeCtxs,
        final @Nullable ChannelHandlerContext @Nullable [] encryptCtxs,
        final int[] viewerTotalBytes,
        final int[] packetOffsets,
        final int[] packetLengths,
        final int[] packetViewerEnd,
        final int[] viewerIds,
        final int[][] groupMembers,
        final int[] groupTotalBytes,
        final int[] viewerExcludedBytes,
        final int[] groupPacketGroup,
        final int[] groupPacketOffsets,
        final int[] groupPacketLengths,
        final int[] groupPacketExclude
    ) {
        this.framedSlab = Objects.requireNonNull(framedSlab, "framedSlab");
        this.channels = Objects.requireNonNull(channels, "channels");
        this.writeCtxs = Objects.requireNonNull(writeCtxs, "writeCtxs");
        this.encryptCtxs = encryptCtxs;
        this.viewerTotalBytes = Objects.requireNonNull(viewerTotalBytes, "viewerTotalBytes");
        this.packetOffsets = Objects.requireNonNull(packetOffsets, "packetOffsets");
        this.packetLengths = Objects.requireNonNull(packetLengths, "packetLengths");
        this.packetViewerEnd = Objects.requireNonNull(packetViewerEnd, "packetViewerEnd");
        this.viewerIds = Objects.requireNonNull(viewerIds, "viewerIds");
        this.viewerCount = channels.length;
        this.packetCount = packetOffsets.length;
        this.groupMembers = Objects.requireNonNull(groupMembers, "groupMembers");
        this.groupTotalBytes = Objects.requireNonNull(groupTotalBytes, "groupTotalBytes");
        this.viewerExcludedBytes = Objects.requireNonNull(viewerExcludedBytes, "viewerExcludedBytes");
        this.groupPacketGroup = Objects.requireNonNull(groupPacketGroup, "groupPacketGroup");
        this.groupPacketOffsets = Objects.requireNonNull(groupPacketOffsets, "groupPacketOffsets");
        this.groupPacketLengths = Objects.requireNonNull(groupPacketLengths, "groupPacketLengths");
        this.groupPacketExclude = Objects.requireNonNull(groupPacketExclude, "groupPacketExclude");
        this.groupCount = groupMembers.length;
        this.groupPacketCount = groupPacketOffsets.length;
    }

    @Override
    public void run() {
        if (this.viewerCount == 0 || (this.packetCount == 0 && this.groupPacketCount == 0)) {
            return;
        }
        final int[] exactBytes;
        if (this.groupPacketCount > 0) {
            exactBytes = Arrays.copyOf(this.viewerTotalBytes, this.viewerCount);
            for (int g = 0; g < this.groupCount; g++) {
                final int gt = this.groupTotalBytes[g];
                if (gt <= 0) {
                    continue;
                }
                final int[] members = this.groupMembers[g];
                for (int m = 0; m < members.length; m++) {
                    exactBytes[members[m]] += gt;
                }
            }
            if (this.viewerExcludedBytes.length >= this.viewerCount) {
                for (int v = 0; v < this.viewerCount; v++) {
                    exactBytes[v] -= this.viewerExcludedBytes[v];
                }
            }
        } else {
            exactBytes = this.viewerTotalBytes;
        }

        final ByteBuf[] viewerBufs = new ByteBuf[this.viewerCount];
        try {
            // Allocate one unshared (refCnt == 1) direct ByteBuf per active viewer on this EventLoop thread.
            for (int v = 0; v < this.viewerCount; v++) {
                final int totalBytes = exactBytes[v];
                if (totalBytes <= 0) {
                    continue;
                }
                final Channel ch = this.channels[v];
                final ChannelHandlerContext ctx = this.writeCtxs[v];
                if (ch == null || ctx == null || !ch.isActive() || ctx.isRemoved()) {
                    continue;
                }
                viewerBufs[v] = ch.alloc().directBuffer(totalBytes, totalBytes);
            }

            // 1. Emit group-exclude packets via bulk contiguous runs (strictly ascending packet order).
            if (this.groupPacketCount > 0) {
                this.copyGroupPackets(viewerBufs);
            }

            // 2. Copy individual partial-crowd packet slices from the read-only tick slab in FIFO order.
            int deliveryIdx = 0;
            for (int p = 0; p < this.packetCount; p++) {
                final int off = this.packetOffsets[p];
                final int len = this.packetLengths[p];
                final int end = this.packetViewerEnd[p];
                while (deliveryIdx < end) {
                    final ByteBuf buf = viewerBufs[this.viewerIds[deliveryIdx++]];
                    if (buf != null) {
                        buf.writeBytes(this.framedSlab, off, len);
                    }
                }
            }

            // 2b. Interleaved 8-way AES-NI batch encryption on this EventLoop for eligible encrypted viewers.
            boolean[] preEncrypted = null;
            if (this.encryptCtxs != null) {
                int encCount = 0;
                int[] encViewerSlots = null;
                long[] encCtxAddrs = null;
                long[] encBufAddrs = null;
                int[] encLens = null;
                for (int v = 0; v < this.viewerCount; v++) {
                    final ByteBuf buf = viewerBufs[v];
                    if (buf == null || !buf.isReadable() || !buf.hasMemoryAddress()) {
                        continue;
                    }
                    final ChannelHandlerContext encCtx = v < this.encryptCtxs.length ? this.encryptCtxs[v] : null;
                    if (encCtx == null || encCtx.isRemoved() || !(encCtx.handler() instanceof CipherEncoder cipherEnc)) {
                        continue;
                    }
                    final long ctxAddr = cipherEnc.paper$nativeEncryptContextAddress();
                    if (ctxAddr == 0L) {
                        continue;
                    }
                    if (encViewerSlots == null) {
                        final int cap = this.viewerCount - v;
                        encViewerSlots = new int[cap];
                        encCtxAddrs = new long[cap];
                        encBufAddrs = new long[cap];
                        encLens = new int[cap];
                    }
                    encViewerSlots[encCount] = v;
                    encCtxAddrs[encCount] = ctxAddr;
                    encBufAddrs[encCount] = buf.memoryAddress() + buf.readerIndex();
                    encLens[encCount] = buf.readableBytes();
                    encCount++;
                }
                if (encCount > 0) {
                    final int rc = GoldLeafNativeBridge.aes128Cfb8EncryptBatch(
                        encCtxAddrs, encBufAddrs, encLens, encCount
                    );
                    if (rc == GoldLeafNativeBridge.GL_OK) {
                        preEncrypted = new boolean[this.viewerCount];
                        for (int i = 0; i < encCount; i++) {
                            preEncrypted[encViewerSlots[i]] = true;
                        }
                    }
                }
            }

            // 3. Emit one coalesced write + flush per viewer (at encryptCtx if pre-encrypted, else prependerCtx).
            for (int v = 0; v < this.viewerCount; v++) {
                final ByteBuf buf = viewerBufs[v];
                if (buf == null) {
                    continue;
                }
                viewerBufs[v] = null;
                final Channel ch = this.channels[v];
                final ChannelHandlerContext ctx = (preEncrypted != null && preEncrypted[v] && this.encryptCtxs != null)
                    ? this.encryptCtxs[v]
                    : this.writeCtxs[v];
                if (ch == null || ctx == null || !ch.isActive() || ctx.isRemoved() || !buf.isReadable()) {
                    ReferenceCountUtil.safeRelease(buf);
                    continue;
                }
                try {
                    ctx.write(buf, ch.voidPromise());
                    ctx.flush();
                } catch (final Throwable t) {
                    if (buf.refCnt() > 0) {
                        ReferenceCountUtil.safeRelease(buf);
                    }
                    if (t instanceof Error err) {
                        throw err;
                    }
                    LOGGER.warn("EventLoopBroadcastWave failed to write coalesced buffer for channel", t);
                }
            }
        } finally {
            for (int v = 0; v < this.viewerCount; v++) {
                final ByteBuf remaining = viewerBufs[v];
                if (remaining != null) {
                    viewerBufs[v] = null;
                    if (remaining.refCnt() > 0) {
                        ReferenceCountUtil.safeRelease(remaining);
                    }
                }
            }
        }
    }

    /**
     * Copies all group-exclude packets into member viewer buffers using at most {@code exclusions + 1}
     * bulk {@link ByteBuf#writeBytes(byte[], int, int)} calls per viewer per group.
     */
    private void copyGroupPackets(final ByteBuf[] viewerBufs) {
        final int[] headExcl = new int[this.viewerCount];
        final int[] nextExcl = new int[this.groupPacketCount];
        final int[] relStart = new int[this.groupPacketCount];
        final int[] relLen = new int[this.groupPacketCount];

        // Single-pass O(groupCount + groupPacketCount) bucket links in ascending packet order (avoids O(G*P) scans).
        final int[] groupHead;
        final int[] groupNext;
        if (this.groupCount > 1) {
            groupHead = new int[this.groupCount];
            java.util.Arrays.fill(groupHead, -1);
            groupNext = new int[this.groupPacketCount];
            for (int k = this.groupPacketCount - 1; k >= 0; k--) {
                final int grp = this.groupPacketGroup[k];
                groupNext[k] = groupHead[grp];
                groupHead[grp] = k;
            }
        } else {
            groupHead = null;
            groupNext = null;
        }

        for (int g = 0; g < this.groupCount; g++) {
            final int totalGroupBytes = this.groupTotalBytes[g];
            if (totalGroupBytes <= 0) {
                continue;
            }
            final int[] members = this.groupMembers[g];
            if (members.length == 0) {
                continue;
            }

            // Determine if all packets for group g are already contiguous in framedSlab (common 1-group case).
            int firstOff = -1;
            int expectedOff = -1;
            boolean contiguous = true;
            int gPktCount = 0;
            if (this.groupCount == 1) {
                for (int k = 0; k < this.groupPacketCount; k++) {
                    final int off = this.groupPacketOffsets[k];
                    final int len = this.groupPacketLengths[k];
                    if (firstOff < 0) {
                        firstOff = off;
                        expectedOff = off + len;
                    } else {
                        if (off != expectedOff) {
                            contiguous = false;
                        }
                        expectedOff = off + len;
                    }
                    gPktCount++;
                }
            } else {
                for (int k = groupHead[g]; k >= 0; k = groupNext[k]) {
                    final int off = this.groupPacketOffsets[k];
                    final int len = this.groupPacketLengths[k];
                    if (firstOff < 0) {
                        firstOff = off;
                        expectedOff = off + len;
                    } else {
                        if (off != expectedOff) {
                            contiguous = false;
                        }
                        expectedOff = off + len;
                    }
                    gPktCount++;
                }
            }
            if (gPktCount == 0) {
                continue;
            }

            final byte[] src;
            final int srcBase;
            if (contiguous) {
                src = this.framedSlab;
                srcBase = firstOff;
            } else {
                src = new byte[totalGroupBytes];
                srcBase = 0;
            }

            // Clear headExcl for members of group g.
            for (int m = 0; m < members.length; m++) {
                headExcl[members[m]] = -1;
            }

            // Compact into src (if non-contiguous) and build ascending per-viewer exclusion lists.
            int writePos = 0;
            int localIdx = 0;
            if (this.groupCount == 1) {
                // Fast path: every entry k in 0..groupPacketCount-1 belongs to group 0.
                for (int k = 0; k < this.groupPacketCount; k++) {
                    final int off = this.groupPacketOffsets[k];
                    final int len = this.groupPacketLengths[k];
                    if (!contiguous) {
                        System.arraycopy(this.framedSlab, off, src, writePos, len);
                    }
                    relStart[k] = srcBase + writePos;
                    relLen[k] = len;
                    writePos += len;
                }
                // Build ascending per-viewer exclusion list by iterating backwards.
                for (int k = this.groupPacketCount - 1; k >= 0; k--) {
                    final int excl = this.groupPacketExclude[k];
                    if (excl >= 0) {
                        nextExcl[k] = headExcl[excl];
                        headExcl[excl] = k;
                    }
                }
            } else {
                // Multi-group O(gPktCount) path via pre-built ascending bucket list.
                final int[] localExcl = new int[gPktCount];
                for (int k = groupHead[g]; k >= 0; k = groupNext[k]) {
                    final int off = this.groupPacketOffsets[k];
                    final int len = this.groupPacketLengths[k];
                    if (!contiguous) {
                        System.arraycopy(this.framedSlab, off, src, writePos, len);
                    }
                    relStart[localIdx] = srcBase + writePos;
                    relLen[localIdx] = len;
                    localExcl[localIdx] = this.groupPacketExclude[k];
                    writePos += len;
                    localIdx++;
                }
                for (int i = gPktCount - 1; i >= 0; i--) {
                    final int excl = localExcl[i];
                    if (excl >= 0) {
                        nextExcl[i] = headExcl[excl];
                        headExcl[excl] = i;
                    }
                }
            }

            final int srcEnd = srcBase + writePos;
            for (int m = 0; m < members.length; m++) {
                final int v = members[m];
                final ByteBuf buf = viewerBufs[v];
                if (buf == null) {
                    continue;
                }
                int exclNode = headExcl[v];
                if (exclNode < 0) {
                    buf.writeBytes(src, srcBase, writePos);
                    continue;
                }
                int cursor = srcBase;
                while (exclNode >= 0) {
                    final int eStart = relStart[exclNode];
                    if (eStart > cursor) {
                        buf.writeBytes(src, cursor, eStart - cursor);
                    }
                    cursor = eStart + relLen[exclNode];
                    exclNode = nextExcl[exclNode];
                }
                if (srcEnd > cursor) {
                    buf.writeBytes(src, cursor, srcEnd - cursor);
                }
            }
        }
    }
}
