package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.DatagramChannel;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 non-blocking {@code LSHD} v1 ({@code 0x4C534844}) peer mesh transport and binary codec
 * for GoldLeaf's native sharding engine ({@code goldleaf-ADR-001} Stage 4, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Supports either a live UDP {@link DatagramChannel} I/O loop on a dedicated daemon thread
 * (never touching Folia tick threads) or an injectable loopback {@link BiConsumer} for
 * deterministic unit tests. Multiplexes Tier 4 chunk probes ({@code 0x0D}/{@code 0x0E}) alongside
 * native sharding control/data frames ({@code 0x10}..{@code 0x14}).</p>
 */
public final class GoldLeafShardPeerTransport implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafShardPeerTransport.class);

    public static final int PEER_FRAME_MAGIC = LshdRemoteShardRpcClient.PEER_FRAME_MAGIC;
    public static final byte PEER_FRAME_VERSION = LshdRemoteShardRpcClient.PEER_FRAME_VERSION;

    /** Frame {@code 0x10}: Dirty-voxel halo batch flushed from {@code RegionizedWorldData}. */
    public static final byte FRAME_HALO_VOXEL_BATCH = 0x10;
    /** Frame {@code 0x11}: Cross-seam scheduled block/fluid tick forwarded from {@code LevelTicks}. */
    public static final byte FRAME_SEAM_SCHEDULED_TICK = 0x11;
    /** Frame {@code 0x12}: Cross-seam combat damage intent or authoritative resolution. */
    public static final byte FRAME_COMBAT_ARBITRATION = 0x12;
    /** Frame {@code 0x13}: Epoch-fenced region lease announcement / transfer. */
    public static final byte FRAME_LEASE_SYNC = 0x13;
    /** Frame {@code 0x14}: Cross-shard player handoff / proxy switch request. */
    public static final byte FRAME_PLAYER_HANDOFF = 0x14;
    /** Frame {@code 0x15}: MTU-safe fragmented, CRC-32C-verified player-state snapshot ({@code goldleaf-ADR-034}). */
    public static final byte FRAME_PLAYER_STATE_SNAPSHOT = 0x15;
    /** Frame {@code 0x16}: Reliable-UDP ACK confirming reassembly of a {@code 0x15} transfer ({@code goldleaf-ADR-034}). */
    public static final byte FRAME_PLAYER_STATE_ACK = 0x16;
    /** Frame {@code 0x17}: Optimistic cross-shard block break/place intent forwarded to the lease owner. */
    public static final byte FRAME_BLOCK_ACTION_INTENT = 0x17;
    /** Frame {@code 0x18}: Generic region packed-update subscription/unsubscription with TTL heartbeat. */
    public static final byte FRAME_REGION_SUBSCRIPTION = 0x18;
    /** Frame {@code 0x19}: Compact {@code (chunkIndex, contentHash)} region manifest for peer-first delta sync. */
    public static final byte FRAME_LCA_MANIFEST_SYNC = 0x19;
    /** Frame {@code 0x1A}: Deduplicated changed-chunk {@code .lca} payload with CRC-32C integrity check. */
    public static final byte FRAME_LCA_CHUNK_DELTA = 0x1A;
    /** Frame {@code 0x1B}: Replicated shared-server state LWW update with CRC-32C integrity check. */
    public static final byte FRAME_SHARED_STATE_SYNC = 0x1B;
    /** Frame {@code 0x1C}: Batched cross-shard player kinematics & replica state sync with CRC-32C. */
    public static final byte FRAME_PLAYER_KINEMATICS = 0x1C;
    /** Frame {@code 0x1D}: Authenticated peer liveness, geo-locale, load telemetry, and draining status ({@code goldleaf-ADR-036} A.1.2). */
    public static final byte FRAME_SHARD_HEARTBEAT_LOAD = 0x1D;
    /** Frame {@code 0x1E}: Authenticated same-section Shared-World Crowd Offload roster sync ({@code goldleaf-ADR-036} A.1.3). */
    public static final byte FRAME_CROWD_OFFLOAD_SYNC = 0x1E;
    /** Frame {@code 0x1F}: Authenticated cluster membership gossip ({@code goldleaf-ADR-036} A.1.4). */
    public static final byte FRAME_CLUSTER_MEMBERSHIP_SYNC = 0x1F;
    /** Frame {@code 0x20}: Authenticated 4-state Pre-Warm Atomic Cutover lease-transfer control handshake ({@code goldleaf-ADR-036} A.1.5). */
    public static final byte FRAME_LEASE_TRANSFER_CTRL = 0x20;
    /** Frame {@code 0x21}: Authenticated NAS-less RAID-5/6 erasure-coded cold-blob fragment RPC ({@code goldleaf-ADR-036} §3.7). */
    public static final byte FRAME_EC_BLOB_OP = 0x21;
    /** Frame {@code 0x22}: Authenticated NAS-less peer playerdata backup PUT/GET/RESP ({@code goldleaf-ADR-036} §3.7). */
    public static final byte FRAME_PLAYER_DATA_BACKUP = 0x22;
    /** Frame {@code 0x23}: Authenticated cluster-wide world clock and weather synchronization ({@code goldleaf-ADR-036}). */
    public static final byte FRAME_WORLD_CLOCK_SYNC = 0x23;
    /** Frame {@code 0x24}: Authenticated {@code A.1.1} outer envelope wrapping {@code 0x0D}/{@code 0x0E}/{@code 0x10}..{@code 0x1C} peer frames ({@code goldleaf-ADR-036} A.1.1, {@code S-004}). */
    public static final byte FRAME_AUTHENTICATED_ENVELOPE = 0x24;
    /** Frame {@code 0x27}: Authenticated read-only history scatter-gather query RPC ({@code goldleaf-ADR-054} §5.4, {@code goldleaf-ADR-055} §4.3). */
    public static final byte FRAME_HISTORY_QUERY_RPC = 0x27;
    /** Frame {@code 0x28}: Authenticated lease-fenced history apply and maintenance RPC ({@code goldleaf-ADR-054} §5.4, {@code goldleaf-ADR-055} §4.3). */
    public static final byte FRAME_HISTORY_APPLY_RPC = 0x28;

    public static final int PLAYER_DATA_OP_PUT = 0x01;
    public static final int PLAYER_DATA_OP_GET = 0x02;
    public static final int PLAYER_DATA_OP_GET_RESP = 0x03;
    public static final int MAX_PLAYER_DATA_BACKUP_BYTES = 58_000;

    public static final int EC_OP_PUT_CHUNK = 0x01;
    public static final int EC_OP_PUT_ACK = 0x02;
    public static final int EC_OP_GET_REQ = 0x03;
    public static final int EC_OP_GET_CHUNK = 0x04;
    public static final int EC_OP_PROBE_REQ = 0x05;
    public static final int EC_OP_PROBE_RESP = 0x06;

    public static final int EC_STATUS_OK = 0;
    public static final int EC_STATUS_NOT_FOUND = 1;
    public static final int EC_STATUS_ERROR = 2;
    public static final int MAX_EC_CHUNK_PAYLOAD_BYTES = 48_000;
    public static final int MAX_EC_CHUNK_COUNT = 8_192;

    public static final int AUTH_HMAC_TAG_BYTES = 16;
    public static final int NODE_FLAG_DRAINING = 1 << 0;
    public static final int NODE_FLAG_EMPTY_DISK_BOOTSTRAP = 1 << 1;

    public static final int TOPOLOGY_STAR_AGGREGATOR = 0;
    public static final int TOPOLOGY_LAN_MULTICAST = 1;
    public static final int MAX_CROWD_OFFLOAD_SHARDS = 16;

    public static final int HALO_V11_FLAG_LCA_WIRE_ENCODED = 1 << 0;
    public static final int HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS = 1 << 1;
    public static final int MAX_CAUSAL_MICRO_DELTAS = 4_096;
    public static final int MAX_HALO_V11_PAYLOAD_BYTES = 60_000;

    public static final int COMBAT_EXT_VERSION_V11 = 1;
    public static final int COMBAT_FLAG_PRE_VERIFIED_REWIND = 1 << 0;
    public static final int COMBAT_FLAG_DEFENSE_CANCELLED = 1 << 1;

    public static final int KINEMATIC_SUBMODE_DIRECT_QUANTIZED = 0;
    public static final int KINEMATIC_SUBMODE_STAR_AGGREGATED = 1;
    public static final int KINEMATIC_SUBMODE_LAN_MULTICAST = 2;
    public static final int QUANTIZED_KINEMATIC_ENTRY_BYTES = 24;
    public static final int MAX_QUANTIZED_KINEMATIC_ENTRIES = 512;

    public static final int MEMBER_STATE_ACTIVE = 0;
    public static final int MEMBER_STATE_DRAINING = 1;
    public static final int MEMBER_STATE_SUSPECT = 2;
    public static final int MAX_SHARD_MEMBERS = 512;
    public static final int MAX_PROXY_MEMBERS = 64;
    public static final int MAX_DUPLICATE_KICKS = 128;

    public static final int TRANSFER_OP_PRE_WARM_REQ = 0x01;
    public static final int TRANSFER_OP_PRE_WARM_READY = 0x02;
    public static final int TRANSFER_OP_QUIESCE_FLUSH_DONE = 0x03;
    public static final int TRANSFER_OP_QUIESCE_ACK = 0x04;
    public static final int TRANSFER_OP_TRANSFER_ABORT = 0x05;

    public static final int MAX_UDP_DATAGRAM_BYTES = 65_507;
    public static final int MAX_HALO_BATCH_ENTRIES = 16_384;
    public static final int MAX_LCA_MANIFEST_ENTRIES = 1_024;
    public static final int MAX_LCA_CHUNK_DELTA_BYTES = 60_000;
    public static final int MAX_SHARED_STATE_PAYLOAD_BYTES = 32_768;
    public static final int MAX_KINEMATIC_BATCH_ENTRIES = 128;

    public static final byte KINEMATIC_FLAG_ON_GROUND = 1 << 0;
    public static final byte KINEMATIC_FLAG_SNEAKING = 1 << 1;
    public static final byte KINEMATIC_FLAG_SPRINTING = 1 << 2;
    public static final byte KINEMATIC_FLAG_REMOVED = 1 << 3;
    public static final byte KINEMATIC_FLAG_PROMOTE_IN_PLACE = 1 << 4;
    public static final byte KINEMATIC_FLAG_DEMOTE_IN_PLACE = 1 << 5;
    public static final byte KINEMATIC_FLAG_RING2_DECIMATED = 1 << 6;
    public static final byte KINEMATIC_FLAG_SETBACK_PURGE = (byte) (1 << 7);
    /** MTU-safe per-fragment payload size for {@code 0x15} UDP datagrams (stays below 1,280B IPv6/WireGuard/Tailscale MTU with LSHD+IP/UDP headers). */
    public static final int PLAYER_STATE_FRAGMENT_MTU_BYTES = 1_024;
    /** Maximum fragments per {@code 0x15} transfer (512 * 1,024B = 524,288B max compressed reassembled state). */
    public static final int MAX_PLAYER_STATE_FRAGMENTS = 512;
    /** Maximum total reassembled player-state payload bytes ({@code S-004}). */
    public static final int MAX_PLAYER_STATE_SNAPSHOT_BYTES = PLAYER_STATE_FRAGMENT_MTU_BYTES * MAX_PLAYER_STATE_FRAGMENTS;

    public record HaloVoxelBatch(
        String worldId,
        long regionId,
        long[] chunkKeys,
        int[] sectionYs,
        int[] packedCells,
        int count
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final HaloVoxelBatch that)) {
                return false;
            }
            return this.regionId == that.regionId
                && this.count == that.count
                && Objects.equals(this.worldId, that.worldId)
                && Arrays.equals(this.chunkKeys, that.chunkKeys)
                && Arrays.equals(this.sectionYs, that.sectionYs)
                && Arrays.equals(this.packedCells, that.packedCells);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldId, this.regionId, this.count);
            result = 31 * result + Arrays.hashCode(this.chunkKeys);
            result = 31 * result + Arrays.hashCode(this.sectionYs);
            return 31 * result + Arrays.hashCode(this.packedCells);
        }

        @Override
        public String toString() {
            return "HaloVoxelBatch[worldId=" + this.worldId
                + ", regionId=" + this.regionId
                + ", chunkKeys=" + Arrays.toString(this.chunkKeys)
                + ", sectionYs=" + Arrays.toString(this.sectionYs)
                + ", packedCells=" + Arrays.toString(this.packedCells)
                + ", count=" + this.count + "]";
        }
    }

    public record SeamScheduledTick(
        String worldId,
        boolean isBlock,
        int x,
        int y,
        int z,
        long triggerTick,
        int priority,
        String tickTypeId
    ) {
    }

    public record CombatArbitration(
        String worldId,
        UUID victimId,
        @Nullable UUID attackerId,
        float damage,
        String damageType,
        boolean resolution,
        boolean approved,
        int extVersion,
        long fireEpochMs,
        int attackerOneWayLatencyMs,
        long regionMutationSeq,
        int combatFlags
    ) {
        public CombatArbitration(
            final String worldId,
            final UUID victimId,
            final @Nullable UUID attackerId,
            final float damage,
            final String damageType,
            final boolean resolution,
            final boolean approved
        ) {
            this(worldId, victimId, attackerId, damage, damageType, resolution, approved, 0, 0L, 0, 0L, 0);
        }

        public boolean isPreVerifiedRewind() {
            return (this.combatFlags & COMBAT_FLAG_PRE_VERIFIED_REWIND) != 0;
        }

        public boolean isDefenseCancelled() {
            return (this.combatFlags & COMBAT_FLAG_DEFENSE_CANCELLED) != 0;
        }
    }

    /**
     * Extended {@code 0x10} v1.1 halo voxel batch carrying coalesced bulk payloads (optional
     * {@code .lca} {@code ODCT}/{@code LCD2} wire-dictionary encoded) and immediate 4-byte causal
     * micro-deltas ({@code goldleaf-ADR-036} A.1.6).
     */
    public record HaloVoxelBatchV11(
        String worldId,
        long regionId,
        int flags,
        long regionMutationSeq,
        int crc32c,
        byte[] payload,
        int[] causalMicroDeltas
    ) {
        public boolean isLcaWireEncoded() {
            return (this.flags & HALO_V11_FLAG_LCA_WIRE_ENCODED) != 0;
        }

        public boolean hasCausalMicroDeltas() {
            return (this.flags & HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS) != 0
                && this.causalMicroDeltas != null
                && this.causalMicroDeltas.length > 0;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof HaloVoxelBatchV11 that)) {
                return false;
            }
            return this.regionId == that.regionId
                && this.flags == that.flags
                && this.regionMutationSeq == that.regionMutationSeq
                && this.crc32c == that.crc32c
                && Objects.equals(this.worldId, that.worldId)
                && Arrays.equals(this.payload, that.payload)
                && Arrays.equals(this.causalMicroDeltas, that.causalMicroDeltas);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldId, this.regionId, this.flags, this.regionMutationSeq, this.crc32c);
            result = 31 * result + Arrays.hashCode(this.payload);
            return 31 * result + Arrays.hashCode(this.causalMicroDeltas);
        }

        @Override
        public String toString() {
            return "HaloVoxelBatchV11[worldId=" + this.worldId
                + ", regionId=" + this.regionId
                + ", flags=" + this.flags
                + ", regionMutationSeq=" + this.regionMutationSeq
                + ", crc32c=" + this.crc32c
                + ", payload=" + Arrays.toString(this.payload)
                + ", causalMicroDeltas=" + Arrays.toString(this.causalMicroDeltas) + "]";
        }
    }

    /**
     * Unpacked 4-byte causal micro-delta ({@code goldleaf-ADR-036} A.1.6):
     * {@code (chunkOffsetX:4, chunkOffsetZ:4, localX:4, localZ:4, localY:10, solidFlag:1, reserved:5)}.
     */
    public record CausalMicroDelta(
        int chunkOffsetX,
        int chunkOffsetZ,
        int localX,
        int localZ,
        int localY,
        boolean solid
    ) {
    }

    /**
     * Authenticated {@code 0x1E} same-section Shared-World Crowd Offload roster sync
     * ({@code goldleaf-ADR-036} A.1.3).
     */
    public record CrowdOffloadSync(
        String worldId,
        int sectionX,
        int sectionZ,
        String primaryShardId,
        long leaseEpoch,
        int maxPlayersPerOffload,
        long expiresAtMillis,
        List<String> offloadShardIds,
        int topologyMode,
        String multicastGroup,
        int multicastPort,
        long timestampMillis
    ) {
        public CrowdOffloadSync {
            offloadShardIds = offloadShardIds == null ? List.of() : List.copyOf(offloadShardIds);
            multicastGroup = multicastGroup == null ? "" : multicastGroup;
        }
    }

    public record KinematicIdentityEntry(
        int playerSlotId,
        UUID playerId,
        String playerName
    ) {
    }

    /**
     * Exact 24-byte quantized kinematic struct ({@code goldleaf-ADR-036} A.1.6).
     */
    public record QuantizedKinematic24B(
        int playerSlotId,
        int qx,
        int qy,
        int qz,
        byte yRot,
        byte xRot,
        byte yHeadRot,
        byte flags,
        short qvx,
        short qvz
    ) {
        public static QuantizedKinematic24B fromWorldCoords(
            final int playerSlotId,
            final int regionOriginX,
            final int regionOriginZ,
            final double x,
            final double y,
            final double z,
            final float yRotDeg,
            final float xRotDeg,
            final float yHeadRotDeg,
            final byte flags,
            final double vxBlocksPerTick,
            final double vzBlocksPerTick
        ) {
            final int qx = (int) Math.round((x - (regionOriginX << 9)) * 4096.0D);
            final int qy = (int) Math.round(y * 4096.0D);
            final int qz = (int) Math.round((z - (regionOriginZ << 9)) * 4096.0D);
            final byte qYRot = (byte) Math.floor(yRotDeg * 256.0F / 360.0F);
            final byte qXRot = (byte) Math.floor(xRotDeg * 256.0F / 360.0F);
            final byte qYHeadRot = (byte) Math.floor(yHeadRotDeg * 256.0F / 360.0F);
            final short qvx = clampQuantizedVelocity(vxBlocksPerTick);
            final short qvz = clampQuantizedVelocity(vzBlocksPerTick);
            return new QuantizedKinematic24B(playerSlotId, qx, qy, qz, qYRot, qXRot, qYHeadRot, flags, qvx, qvz);
        }

        public double toWorldX(final int regionOriginX) {
            return (regionOriginX << 9) + (this.qx / 4096.0D);
        }

        public double toWorldY() {
            return this.qy / 4096.0D;
        }

        public double toWorldZ(final int regionOriginZ) {
            return (regionOriginZ << 9) + (this.qz / 4096.0D);
        }

        public double toVx() {
            return this.qvx / 4096.0D;
        }

        public double toVz() {
            return this.qvz / 4096.0D;
        }

        public boolean isRing2Decimated() {
            return (this.flags & KINEMATIC_FLAG_RING2_DECIMATED) != 0;
        }

        public boolean isSetbackPurge() {
            return (this.flags & KINEMATIC_FLAG_SETBACK_PURGE) != 0;
        }

        private static short clampQuantizedVelocity(final double blocksPerTick) {
            if (!Double.isFinite(blocksPerTick)) {
                return 0;
            }
            final double clamped = Math.max(-8.0D, Math.min(7.999755859375D, blocksPerTick));
            final long q = Math.round(clamped * 4096.0D);
            return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, q));
        }
    }

    public record QuantizedKinematicBatchV11(
        String originShardId,
        String worldId,
        int subMode,
        long tickSeq,
        int regionOriginX,
        int regionOriginZ,
        List<KinematicIdentityEntry> identities,
        List<QuantizedKinematic24B> samples
    ) {
        public QuantizedKinematicBatchV11 {
            identities = identities == null ? List.of() : List.copyOf(identities);
            samples = samples == null ? List.of() : List.copyOf(samples);
        }
    }

    public record LeaseSync(RegionShardFence.RegionLeaseRecord lease) {
    }

    public record PlayerHandoff(
        String worldId,
        UUID playerId,
        String sourceShardId,
        String targetShardId,
        int targetChunkX,
        int targetChunkZ
    ) {
    }

    public record BlockActionIntent(
        String worldId,
        UUID playerId,
        int x,
        int y,
        int z,
        int faceOrdinal,
        boolean isPlace,
        String itemOrBlockId
    ) {
    }

    public record RegionSubscription(
        String worldId,
        int regionX,
        int regionZ,
        String subscriberShardId,
        boolean subscribe,
        long ttlMs
    ) {
    }

    public record LcaManifestSync(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        String requesterShardId,
        int[] chunkIndices,
        long[] contentHashes
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final LcaManifestSync that)) {
                return false;
            }
            return this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Objects.equals(this.requesterShardId, that.requesterShardId)
                && Arrays.equals(this.chunkIndices, that.chunkIndices)
                && Arrays.equals(this.contentHashes, that.contentHashes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldId, this.storageCategory, this.regionX, this.regionZ, this.requesterShardId);
            result = 31 * result + Arrays.hashCode(this.chunkIndices);
            return 31 * result + Arrays.hashCode(this.contentHashes);
        }

        @Override
        public String toString() {
            return "LcaManifestSync[worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", requesterShardId=" + this.requesterShardId
                + ", chunkIndices=" + Arrays.toString(this.chunkIndices)
                + ", contentHashes=" + Arrays.toString(this.contentHashes) + "]";
        }
    }

    public record LcaChunkDelta(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        int chunkIndex,
        long contentHash,
        int crc32c,
        byte[] chunkPayload
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final LcaChunkDelta that)) {
                return false;
            }
            return this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && this.chunkIndex == that.chunkIndex
                && this.contentHash == that.contentHash
                && this.crc32c == that.crc32c
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Arrays.equals(this.chunkPayload, that.chunkPayload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldId, this.storageCategory, this.regionX, this.regionZ, this.chunkIndex, this.contentHash, this.crc32c);
            return 31 * result + Arrays.hashCode(this.chunkPayload);
        }

        @Override
        public String toString() {
            return "LcaChunkDelta[worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", chunkIndex=" + this.chunkIndex
                + ", contentHash=" + this.contentHash
                + ", crc32c=" + this.crc32c
                + ", chunkPayload=" + Arrays.toString(this.chunkPayload) + "]";
        }
    }

    public record PlayerStateSnapshotFragment(
        String worldId,
        UUID playerId,
        String sourceShardId,
        String targetShardId,
        long transferId,
        int fragmentIndex,
        int totalFragments,
        int crc32c,
        byte[] fragmentBytes
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final PlayerStateSnapshotFragment that)) {
                return false;
            }
            return this.transferId == that.transferId
                && this.fragmentIndex == that.fragmentIndex
                && this.totalFragments == that.totalFragments
                && this.crc32c == that.crc32c
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.playerId, that.playerId)
                && Objects.equals(this.sourceShardId, that.sourceShardId)
                && Objects.equals(this.targetShardId, that.targetShardId)
                && Arrays.equals(this.fragmentBytes, that.fragmentBytes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldId, this.playerId, this.sourceShardId, this.targetShardId, this.transferId, this.fragmentIndex, this.totalFragments, this.crc32c);
            return 31 * result + Arrays.hashCode(this.fragmentBytes);
        }

        @Override
        public String toString() {
            return "PlayerStateSnapshotFragment[worldId=" + this.worldId
                + ", playerId=" + this.playerId
                + ", sourceShardId=" + this.sourceShardId
                + ", targetShardId=" + this.targetShardId
                + ", transferId=" + this.transferId
                + ", fragmentIndex=" + this.fragmentIndex
                + ", totalFragments=" + this.totalFragments
                + ", crc32c=" + this.crc32c
                + ", fragmentBytes=" + Arrays.toString(this.fragmentBytes) + "]";
        }
    }

    public record PlayerStateAck(
        UUID playerId,
        String ackingShardId,
        long transferId
    ) {
    }

    public record SharedStateSync(
        String namespace,
        String key,
        int formatOrdinal,
        long version,
        long timestampMs,
        String originShardId,
        int crc32c,
        byte[] payload
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final SharedStateSync that)) {
                return false;
            }
            return this.formatOrdinal == that.formatOrdinal
                && this.version == that.version
                && this.timestampMs == that.timestampMs
                && this.crc32c == that.crc32c
                && Objects.equals(this.namespace, that.namespace)
                && Objects.equals(this.key, that.key)
                && Objects.equals(this.originShardId, that.originShardId)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.namespace, this.key, this.formatOrdinal, this.version, this.timestampMs, this.originShardId, this.crc32c);
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "SharedStateSync[namespace=" + this.namespace
                + ", key=" + this.key
                + ", formatOrdinal=" + this.formatOrdinal
                + ", version=" + this.version
                + ", timestampMs=" + this.timestampMs
                + ", originShardId=" + this.originShardId
                + ", crc32c=" + this.crc32c
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    private final String localNodeId;
    private final ConcurrentHashMap<String, InetSocketAddress> peerAddresses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<InetSocketAddress, String> addressToPeerId = new ConcurrentHashMap<>();
    private final @Nullable BiConsumer<String, byte[]> customSender;
    private final @Nullable DatagramChannel channel;
    private final @Nullable Thread ioThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile @Nullable BiConsumer<String, byte[]> inboundHandler;
    private volatile String outboundClusterSecret = "";
    private volatile Predicate<String> rawProxyTargetPredicate = peerId -> false;
    private volatile boolean rejectUnknownSources = false;
    private final AtomicLong unknownSourceDatagramsRejected = new AtomicLong();

    private GoldLeafShardPeerTransport(
        final String localNodeId,
        final Map<String, InetSocketAddress> peers,
        final @Nullable BiConsumer<String, byte[]> customSender,
        final @Nullable DatagramChannel channel,
        final @Nullable Thread ioThread
    ) {
        this.localNodeId = localNodeId;
        for (final var entry : peers.entrySet()) {
            this.peerAddresses.put(entry.getKey(), entry.getValue());
            this.addressToPeerId.put(entry.getValue(), entry.getKey());
        }
        this.customSender = customSender;
        this.channel = channel;
        this.ioThread = ioThread;
    }

    /**
     * Creates an in-memory / custom-sender peer transport with no OS socket allocation (ideal for
     * unit tests or embedded transports).
     */
    public static GoldLeafShardPeerTransport createLoopback(
        final String localNodeId,
        final Set<String> peerIds,
        final BiConsumer<String, byte[]> sender
    ) {
        Objects.requireNonNull(localNodeId, "localNodeId");
        Objects.requireNonNull(peerIds, "peerIds");
        Objects.requireNonNull(sender, "sender");
        final Map<String, InetSocketAddress> placeholderPeers = new LinkedHashMap<>();
        int idx = 1;
        for (final String peerId : peerIds) {
            if (peerId != null && !peerId.isBlank() && !peerId.equals(localNodeId)) {
                placeholderPeers.put(peerId, InetSocketAddress.createUnresolved("loopback-" + idx++, 0));
            }
        }
        return new GoldLeafShardPeerTransport(localNodeId, placeholderPeers, sender, null, null);
    }

    /**
     * Opens a live UDP {@link DatagramChannel} bound to {@code bindHost:bindPort} and spawns a
     * single daemon I/O reader thread ({@code S-005}).
     */
    // Ownership of DatagramChannel transfers to the returned AutoCloseable transport; catch closes on failure.
    @SuppressWarnings("java:S2095")
    public static GoldLeafShardPeerTransport openUdp(
        final String localNodeId,
        final String bindHost,
        final int bindPort,
        final Map<String, String> peerEndpoints,
        final BiConsumer<String, byte[]> inboundHandler
    ) throws IOException {
        Objects.requireNonNull(localNodeId, "localNodeId");
        Objects.requireNonNull(bindHost, "bindHost");
        Objects.requireNonNull(peerEndpoints, "peerEndpoints");
        Objects.requireNonNull(inboundHandler, "inboundHandler");

        final Map<String, InetSocketAddress> resolvedPeers = new LinkedHashMap<>();
        for (final var entry : peerEndpoints.entrySet()) {
            if (entry.getKey().equals(localNodeId)) {
                continue;
            }
            resolvedPeers.put(entry.getKey(), parseEndpoint(entry.getValue()));
        }

        final DatagramChannel ch = DatagramChannel.open();
        try {
            ch.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true);
            ch.configureBlocking(true);
            ch.bind(new InetSocketAddress(bindHost, bindPort));

            final GoldLeafShardPeerTransport[] holder = new GoldLeafShardPeerTransport[1];
            final Thread reader = new Thread(() -> {
                final ByteBuffer buf = ByteBuffer.allocate(MAX_UDP_DATAGRAM_BYTES);
                while (!Thread.currentThread().isInterrupted()) {
                    final GoldLeafShardPeerTransport self = holder[0];
                    if (self != null && self.closed.get()) {
                        break;
                    }
                    try {
                        buf.clear();
                        final SocketAddress remote = ch.receive(buf);
                        if (remote == null) {
                            continue;
                        }
                        buf.flip();
                        final byte[] packet = new byte[buf.remaining()];
                        buf.get(packet);
                        final String mappedPeerId = (self != null && remote instanceof InetSocketAddress isa)
                            ? self.addressToPeerId.get(isa)
                            : null;
                        if (self != null && self.rejectUnknownSources && mappedPeerId == null) {
                            self.unknownSourceDatagramsRejected.incrementAndGet();
                            LOGGER.warn(
                                "[GoldLeaf-Shard S-004] Rejected UDP LSHD datagram ({} bytes) from unregistered source {} on node '{}'",
                                packet.length,
                                remote,
                                localNodeId
                            );
                            continue;
                        }
                        final String fromId = mappedPeerId != null
                            ? mappedPeerId
                            : (remote instanceof InetSocketAddress isa ? isa.toString() : String.valueOf(remote));
                        final BiConsumer<String, byte[]> handler = self != null ? self.inboundHandler : inboundHandler;
                        if (handler != null) {
                            handler.accept(fromId, packet);
                        }
                    } catch (final AsynchronousCloseException expected) {
                        break;
                    } catch (final IOException ex) {
                        if (holder[0] != null && holder[0].closed.get()) {
                            break;
                        }
                        LOGGER.warn("[GoldLeaf-Shard S-004] UDP peer receive fault on node {}: {}", localNodeId, ex.getMessage(), ex);
                    } catch (final Throwable t) {
                        LOGGER.warn("[GoldLeaf-Shard S-004] Unhandled exception dispatching inbound peer frame on node {}", localNodeId, t);
                    }
                }
            }, "GoldLeaf-Shard-UDP-IO-" + localNodeId);
            reader.setDaemon(true);

            final GoldLeafShardPeerTransport transport = new GoldLeafShardPeerTransport(
                localNodeId,
                resolvedPeers,
                null,
                ch,
                reader
            );
            transport.inboundHandler = inboundHandler;
            holder[0] = transport;
            reader.start();
            return transport;
        } catch (final Throwable ex) {
            try {
                ch.close();
            } catch (final IOException closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    public void setInboundHandler(final @Nullable BiConsumer<String, byte[]> handler) {
        this.inboundHandler = handler;
    }

    /**
     * Configures outbound {@code 0x24} HMAC-SHA256 peer-frame wrapping when {@code clusterSecret}
     * is non-blank ({@code goldleaf-ADR-036} A.1.1, {@code S-004}).
     *
     * <p>When {@code rawProxyTargetPredicate} matches a target peer ID, {@code 0x13}/{@code 0x14}
     * frames keep raw proxy wire format for Quicksilver compatibility while all shard-to-shard
     * {@code 0x0D}/{@code 0x0E}/{@code 0x10}..{@code 0x1C} frames are wrapped in {@code 0x24}.</p>
     */
    public void configurePeerAuthentication(
        final @Nullable String clusterSecret,
        final @Nullable Predicate<String> rawProxyTargetPredicate
    ) {
        this.outboundClusterSecret = (clusterSecret != null && !clusterSecret.isBlank()) ? clusterSecret : "";
        this.rawProxyTargetPredicate = rawProxyTargetPredicate != null ? rawProxyTargetPredicate : peerId -> false;
    }

    /**
     * Enables or disables fail-closed rejection of UDP datagrams arriving from unregistered source
     * {@link InetSocketAddress}es ({@code S-004}).
     */
    public void setRejectUnknownSources(final boolean rejectUnknownSources) {
        this.rejectUnknownSources = rejectUnknownSources;
    }

    public long unknownSourceDatagramsRejected() {
        return this.unknownSourceDatagramsRejected.get();
    }

    public Set<String> peerIds() {
        return Collections.unmodifiableSet(this.peerAddresses.keySet());
    }

    /**
     * Dynamically registers or updates a peer or proxy UDP endpoint discovered via {@code 0x1F}
     * cluster membership gossip ({@code goldleaf-ADR-036} §3.8, thread-safe).
     */
    public boolean upsertPeer(final String peerId, final InetSocketAddress address) {
        Objects.requireNonNull(peerId, "peerId");
        Objects.requireNonNull(address, "address");
        if (peerId.isBlank() || peerId.equals(this.localNodeId)) {
            return false;
        }
        final InetSocketAddress prev = this.peerAddresses.put(peerId, address);
        if (prev != null && !prev.equals(address)) {
            this.addressToPeerId.remove(prev, peerId);
        }
        this.addressToPeerId.put(address, peerId);
        return !address.equals(prev);
    }

    /**
     * Removes a dynamically registered peer or proxy endpoint from the transport routing map.
     */
    public boolean removePeer(final String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return false;
        }
        final InetSocketAddress prev = this.peerAddresses.remove(peerId);
        if (prev != null) {
            this.addressToPeerId.remove(prev, peerId);
            return true;
        }
        return false;
    }

    /**
     * Sends a raw {@code LSHD} frame directly to a UDP {@link InetSocketAddress} (e.g. a
     * {@code sharding.join} seed proxy before {@code 0x1F} assigns a peer ID; {@code S-004}).
     */
    public boolean sendFrameToAddress(final InetSocketAddress target, final byte[] frameBytes) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(frameBytes, "frameBytes");
        if (this.closed.get()) {
            return false;
        }
        if (this.customSender != null) {
            final String mappedPeer = this.addressToPeerId.getOrDefault(target, target.toString());
            this.customSender.accept(mappedPeer, frameBytes);
            return true;
        }
        if (this.channel == null) {
            return false;
        }
        try {
            this.channel.send(ByteBuffer.wrap(frameBytes), target);
            return true;
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed sending {} byte LSHD frame from '{}' to {}: {}",
                frameBytes.length,
                this.localNodeId,
                target,
                ex.getMessage(),
                ex
            );
            return false;
        }
    }

    public int boundPort() throws IOException {
        if (this.channel != null && this.channel.getLocalAddress() instanceof InetSocketAddress isa) {
            return isa.getPort();
        }
        return -1;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    /**
     * Sends a binary {@code LSHD} frame to {@code targetShardId}. Never throws silently on fault
     * ({@code S-004}).
     */
    public boolean sendFrame(final String targetShardId, final byte[] frameBytes) {
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(frameBytes, "frameBytes");
        if (this.closed.get()) {
            return false;
        }
        final byte[] wireBytes = maybeWrapOutboundFrame(targetShardId, frameBytes);
        if (wireBytes == null) {
            return false;
        }
        if (this.customSender != null) {
            this.customSender.accept(targetShardId, wireBytes);
            return true;
        }
        if (this.channel == null) {
            return false;
        }
        final InetSocketAddress target = this.peerAddresses.get(targetShardId);
        if (target == null) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Unknown peer shard '{}' on node '{}'", targetShardId, this.localNodeId);
            return false;
        }
        try {
            this.channel.send(ByteBuffer.wrap(wireBytes), target);
            return true;
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed sending {} byte LSHD frame from '{}' to '{}': {}",
                wireBytes.length,
                this.localNodeId,
                targetShardId,
                ex.getMessage(),
                ex
            );
            return false;
        }
    }

    private byte @Nullable [] maybeWrapOutboundFrame(final String targetShardId, final byte[] frameBytes) {
        final String secret = this.outboundClusterSecret;
        if (secret.isEmpty() || frameBytes.length < 6) {
            return frameBytes;
        }
        final int magic = ((frameBytes[0] & 0xFF) << 24)
            | ((frameBytes[1] & 0xFF) << 16)
            | ((frameBytes[2] & 0xFF) << 8)
            | (frameBytes[3] & 0xFF);
        if (magic != PEER_FRAME_MAGIC || frameBytes[4] != PEER_FRAME_VERSION) {
            return frameBytes;
        }
        final byte frameType = frameBytes[5];
        if (!requiresOuterAuthEnvelope(frameType)) {
            return frameBytes;
        }
        if ((frameType == FRAME_LEASE_SYNC || frameType == FRAME_PLAYER_HANDOFF)
            && this.rawProxyTargetPredicate.test(targetShardId)) {
            return frameBytes;
        }
        try {
            return wrapPeerFrame(frameBytes, secret);
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed authenticating outbound LSHD frame 0x{} from '{}' to '{}': {}",
                Integer.toHexString(frameType & 0xFF),
                this.localNodeId,
                targetShardId,
                ex.getMessage()
            );
            return null;
        }
    }

    /**
     * Returns {@code true} for legacy {@code LSHD} peer frames ({@code 0x0D}, {@code 0x0E}, and
     * {@code 0x10}..{@code 0x1C}) that do not carry an inline {@code A.1.1} HMAC tag and therefore
     * require {@link #FRAME_AUTHENTICATED_ENVELOPE} ({@code 0x24}) when {@code cluster-secret} is
     * configured ({@code S-004}).
     */
    public static boolean requiresOuterAuthEnvelope(final byte frameType) {
        return frameType == LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_REQ
            || frameType == LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_RESP
            || (frameType >= FRAME_HALO_VOXEL_BATCH && frameType <= FRAME_PLAYER_KINEMATICS);
    }

    /**
     * Wraps a complete {@code LSHD} v1 peer frame inside {@link #FRAME_AUTHENTICATED_ENVELOPE}
     * ({@code 0x24}) with CRC-32C + 128-bit HMAC-SHA256 ({@code goldleaf-ADR-036} A.1.1,
     * {@code S-004}). Rejects nested {@code 0x24} frames fail-closed.
     */
    public static byte[] wrapPeerFrame(
        final byte[] innerFrameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte innerType = peekFrameType(innerFrameBytes);
        if (innerType == FRAME_AUTHENTICATED_ENVELOPE) {
            throw new IOException("Nested 0x24 authenticated LSHD envelope rejected (S-004)");
        }
        return wrapAuthenticatedEnvelope(FRAME_AUTHENTICATED_ENVELOPE, innerFrameBytes, clusterSecret);
    }

    /**
     * Verifies and unwraps a {@link #FRAME_AUTHENTICATED_ENVELOPE} ({@code 0x24}) datagram in
     * constant time, rejecting nested {@code 0x24} envelopes fail-closed ({@code S-004}).
     */
    public static byte[] unwrapPeerFrame(
        final byte[] envelopeBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] inner = unwrapAuthenticatedEnvelope(envelopeBytes, FRAME_AUTHENTICATED_ENVELOPE, clusterSecret);
        final byte innerType = peekFrameType(inner);
        if (innerType == FRAME_AUTHENTICATED_ENVELOPE) {
            throw new IOException("Nested 0x24 authenticated LSHD envelope rejected (S-004)");
        }
        return inner;
    }

    public boolean hasPeerAddress(final InetSocketAddress address) {
        if (address == null) {
            return false;
        }
        return this.peerAddresses.containsValue(address);
    }

    public int broadcastFrame(final byte[] frameBytes) {
        int sent = 0;
        final java.util.Set<InetSocketAddress> sentAddresses = new java.util.HashSet<>();
        for (final Map.Entry<String, InetSocketAddress> entry : this.peerAddresses.entrySet()) {
            final InetSocketAddress target = entry.getValue();
            if (target == null || !sentAddresses.add(target)) {
                continue;
            }
            if (this.sendFrame(entry.getKey(), frameBytes)) {
                sent++;
            }
        }
        return sent;
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (this.channel != null) {
            try {
                this.channel.close();
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Shard S-002] Error closing UDP channel on node {}", this.localNodeId, ex);
            }
        }
        if (this.ioThread != null) {
            this.ioThread.interrupt();
        }
    }

    // =========================================================================
    // LSHD v1 Binary Frame Codecs (0x10..0x14)
    // =========================================================================

    public static byte peekFrameType(final byte[] frameBytes) throws IOException {
        Objects.requireNonNull(frameBytes, "frameBytes");
        if (frameBytes.length < 6) {
            throw new IOException("Truncated LSHD frame header: " + frameBytes.length + " bytes");
        }
        final int magic = ((frameBytes[0] & 0xFF) << 24)
            | ((frameBytes[1] & 0xFF) << 16)
            | ((frameBytes[2] & 0xFF) << 8)
            | (frameBytes[3] & 0xFF);
        if (magic != PEER_FRAME_MAGIC) {
            throw new IOException("Invalid LSHD magic: 0x" + Integer.toHexString(magic));
        }
        if (frameBytes[4] != PEER_FRAME_VERSION) {
            throw new IOException("Unsupported LSHD version: " + frameBytes[4]);
        }
        return frameBytes[5];
    }

    public static byte[] encodeHaloVoxelBatch(
        final String worldId,
        final long regionId,
        final long[] chunkKeys,
        final int[] sectionYs,
        final int[] packedCells,
        final int count
    ) {
        final int clampedCount = Math.min(count, MAX_HALO_BATCH_ENTRIES);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(32 + clampedCount * 16);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_HALO_VOXEL_BATCH);
            out.writeUTF(worldId);
            out.writeLong(regionId);
            out.writeInt(clampedCount);
            for (int i = 0; i < clampedCount; i++) {
                out.writeLong(chunkKeys[i]);
                out.writeInt(sectionYs[i]);
                out.writeInt(packedCells[i]);
            }
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static HaloVoxelBatch decodeHaloVoxelBatch(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_HALO_VOXEL_BATCH)) {
            final String worldId = in.readUTF();
            final long regionId = in.readLong();
            final int count = in.readInt();
            if (count < 0 || count > MAX_HALO_BATCH_ENTRIES) {
                throw new IOException("Invalid halo batch count: " + count);
            }
            final long[] chunkKeys = new long[count];
            final int[] sectionYs = new int[count];
            final int[] packedCells = new int[count];
            for (int i = 0; i < count; i++) {
                chunkKeys[i] = in.readLong();
                sectionYs[i] = in.readInt();
                packedCells[i] = in.readInt();
            }
            return new HaloVoxelBatch(worldId, regionId, chunkKeys, sectionYs, packedCells, count);
        }
    }

    public static byte[] encodeSeamScheduledTick(final SeamScheduledTick tick) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_SEAM_SCHEDULED_TICK);
            out.writeUTF(tick.worldId());
            out.writeBoolean(tick.isBlock());
            out.writeInt(tick.x());
            out.writeInt(tick.y());
            out.writeInt(tick.z());
            out.writeLong(tick.triggerTick());
            out.writeInt(tick.priority());
            out.writeUTF(tick.tickTypeId());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static SeamScheduledTick decodeSeamScheduledTick(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_SEAM_SCHEDULED_TICK)) {
            final String worldId = in.readUTF();
            final boolean isBlock = in.readBoolean();
            final int x = in.readInt();
            final int y = in.readInt();
            final int z = in.readInt();
            final long triggerTick = in.readLong();
            final int priority = in.readInt();
            final String tickTypeId = in.readUTF();
            return new SeamScheduledTick(worldId, isBlock, x, y, z, triggerTick, priority, tickTypeId);
        }
    }

    public static byte[] encodeCombatArbitration(final CombatArbitration msg) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(msg.extVersion() > 0 ? 96 : 72);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_COMBAT_ARBITRATION);
            out.writeUTF(msg.worldId());
            out.writeLong(msg.victimId().getMostSignificantBits());
            out.writeLong(msg.victimId().getLeastSignificantBits());
            out.writeBoolean(msg.attackerId() != null);
            if (msg.attackerId() != null) {
                out.writeLong(msg.attackerId().getMostSignificantBits());
                out.writeLong(msg.attackerId().getLeastSignificantBits());
            }
            out.writeFloat(msg.damage());
            out.writeUTF(msg.damageType());
            out.writeBoolean(msg.resolution());
            out.writeBoolean(msg.approved());
            if (msg.extVersion() >= COMBAT_EXT_VERSION_V11) {
                out.writeByte(COMBAT_EXT_VERSION_V11);
                out.writeLong(msg.fireEpochMs());
                out.writeInt(msg.attackerOneWayLatencyMs());
                out.writeLong(msg.regionMutationSeq());
                out.writeByte(msg.combatFlags() & 0xFF);
            }
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static CombatArbitration decodeCombatArbitration(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_COMBAT_ARBITRATION)) {
            final String worldId = in.readUTF();
            final UUID victimId = new UUID(in.readLong(), in.readLong());
            final UUID attackerId = in.readBoolean() ? new UUID(in.readLong(), in.readLong()) : null;
            final float damage = in.readFloat();
            final String damageType = in.readUTF();
            final boolean resolution = in.readBoolean();
            final boolean approved = in.readBoolean();
            if (in.available() >= 22) {
                final int extVersion = in.readUnsignedByte();
                if (extVersion != COMBAT_EXT_VERSION_V11) {
                    throw new IOException("Unsupported 0x12 v1.1 extVersion: " + extVersion);
                }
                final long fireEpochMs = in.readLong();
                final int attackerOneWayLatencyMs = in.readInt();
                final long regionMutationSeq = in.readLong();
                final int combatFlags = in.readUnsignedByte();
                return new CombatArbitration(
                    worldId,
                    victimId,
                    attackerId,
                    damage,
                    damageType,
                    resolution,
                    approved,
                    extVersion,
                    fireEpochMs,
                    attackerOneWayLatencyMs,
                    regionMutationSeq,
                    combatFlags
                );
            }
            return new CombatArbitration(worldId, victimId, attackerId, damage, damageType, resolution, approved);
        }
    }

    public static byte[] encodeLeaseSync(final RegionShardFence.RegionLeaseRecord lease) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_LEASE_SYNC);
            out.writeUTF(lease.worldName());
            out.writeInt(lease.sectionX());
            out.writeInt(lease.sectionZ());
            out.writeUTF(lease.ownerShardId());
            out.writeLong(lease.leaseEpoch());
            out.writeLong(lease.expiresAtMillis());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static LeaseSync decodeLeaseSync(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_LEASE_SYNC)) {
            final String worldName = in.readUTF();
            final int sectionX = in.readInt();
            final int sectionZ = in.readInt();
            final String ownerShardId = in.readUTF();
            final long leaseEpoch = in.readLong();
            final long expiresAtMillis = in.readLong();
            return new LeaseSync(new RegionShardFence.RegionLeaseRecord(
                worldName, sectionX, sectionZ, ownerShardId, leaseEpoch, expiresAtMillis
            ));
        } catch (final IllegalArgumentException ex) {
            throw new IOException("Invalid lease sync payload: " + ex.getMessage(), ex);
        }
    }

    public static byte[] encodePlayerHandoff(final PlayerHandoff handoff) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_HANDOFF);
            out.writeUTF(handoff.worldId());
            out.writeLong(handoff.playerId().getMostSignificantBits());
            out.writeLong(handoff.playerId().getLeastSignificantBits());
            out.writeUTF(handoff.sourceShardId());
            out.writeUTF(handoff.targetShardId());
            out.writeInt(handoff.targetChunkX());
            out.writeInt(handoff.targetChunkZ());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static PlayerHandoff decodePlayerHandoff(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_HANDOFF)) {
            final String worldId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String sourceShardId = in.readUTF();
            final String targetShardId = in.readUTF();
            final int targetChunkX = in.readInt();
            final int targetChunkZ = in.readInt();
            return new PlayerHandoff(worldId, playerId, sourceShardId, targetShardId, targetChunkX, targetChunkZ);
        }
    }

    public static byte[] encodePlayerStateFragment(final PlayerStateSnapshotFragment fragment) throws IOException {
        Objects.requireNonNull(fragment, "fragment");
        final byte[] payload = Objects.requireNonNull(fragment.fragmentBytes(), "fragmentBytes");
        if (payload.length == 0 || payload.length > PLAYER_STATE_FRAGMENT_MTU_BYTES) {
            throw new IOException(
                "Player state fragment size out of bounds (1.." + PLAYER_STATE_FRAGMENT_MTU_BYTES + "): " + payload.length
            );
        }
        if (fragment.totalFragments() <= 0 || fragment.totalFragments() > MAX_PLAYER_STATE_FRAGMENTS
            || fragment.fragmentIndex() < 0 || fragment.fragmentIndex() >= fragment.totalFragments()) {
            throw new IOException(
                "Invalid fragment bounds: index=" + fragment.fragmentIndex() + ", total=" + fragment.totalFragments()
            );
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(96 + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_STATE_SNAPSHOT);
            out.writeUTF(fragment.worldId());
            out.writeLong(fragment.playerId().getMostSignificantBits());
            out.writeLong(fragment.playerId().getLeastSignificantBits());
            out.writeUTF(fragment.sourceShardId());
            out.writeUTF(fragment.targetShardId());
            out.writeLong(fragment.transferId());
            out.writeShort(fragment.fragmentIndex());
            out.writeShort(fragment.totalFragments());
            out.writeInt(fragment.crc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    public static PlayerStateSnapshotFragment decodePlayerStateFragment(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_STATE_SNAPSHOT)) {
            final String worldId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String sourceShardId = in.readUTF();
            final String targetShardId = in.readUTF();
            final long transferId = in.readLong();
            final int fragmentIndex = in.readUnsignedShort();
            final int totalFragments = in.readUnsignedShort();
            final int expectedCrc = in.readInt();
            final int fragLen = in.readInt();
            if (totalFragments <= 0 || totalFragments > MAX_PLAYER_STATE_FRAGMENTS
                || fragmentIndex >= totalFragments
                || fragLen <= 0 || fragLen > PLAYER_STATE_FRAGMENT_MTU_BYTES) {
                throw new IOException(
                    "Invalid 0x15 fragment header: index=" + fragmentIndex + "/" + totalFragments + ", len=" + fragLen
                );
            }
            final byte[] payload = in.readNBytes(fragLen);
            if (payload.length != fragLen) {
                throw new IOException("Truncated 0x15 fragment: expected " + fragLen + ", got " + payload.length);
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x15 fragment: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            return new PlayerStateSnapshotFragment(
                worldId,
                playerId,
                sourceShardId,
                targetShardId,
                transferId,
                fragmentIndex,
                totalFragments,
                expectedCrc,
                payload
            );
        }
    }

    public static byte[] encodePlayerStateAck(final PlayerStateAck ack) {
        Objects.requireNonNull(ack, "ack");
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_STATE_ACK);
            out.writeLong(ack.playerId().getMostSignificantBits());
            out.writeLong(ack.playerId().getLeastSignificantBits());
            out.writeUTF(ack.ackingShardId());
            out.writeLong(ack.transferId());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static PlayerStateAck decodePlayerStateAck(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_STATE_ACK)) {
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String ackingShardId = in.readUTF();
            final long transferId = in.readLong();
            return new PlayerStateAck(playerId, ackingShardId, transferId);
        }
    }

    public static byte[] encodeBlockActionIntent(final BlockActionIntent intent) {
        Objects.requireNonNull(intent, "intent");
        if (intent.worldId() == null || intent.worldId().isBlank()) {
            throw new IllegalArgumentException("BlockActionIntent worldId must not be blank");
        }
        if (intent.playerId() == null) {
            throw new IllegalArgumentException("BlockActionIntent playerId must not be null");
        }
        if (intent.faceOrdinal() < 0 || intent.faceOrdinal() > 5) {
            throw new IllegalArgumentException("BlockActionIntent faceOrdinal out of range [0, 5]: " + intent.faceOrdinal());
        }
        final String itemOrBlockId = intent.itemOrBlockId() == null ? "" : intent.itemOrBlockId();
        if (itemOrBlockId.length() > 256) {
            throw new IllegalArgumentException("BlockActionIntent itemOrBlockId exceeds 256 chars");
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_BLOCK_ACTION_INTENT);
            out.writeUTF(intent.worldId());
            out.writeLong(intent.playerId().getMostSignificantBits());
            out.writeLong(intent.playerId().getLeastSignificantBits());
            out.writeInt(intent.x());
            out.writeInt(intent.y());
            out.writeInt(intent.z());
            out.writeByte(intent.faceOrdinal());
            out.writeBoolean(intent.isPlace());
            out.writeUTF(itemOrBlockId);
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static BlockActionIntent decodeBlockActionIntent(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_BLOCK_ACTION_INTENT)) {
            final String worldId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final int x = in.readInt();
            final int y = in.readInt();
            final int z = in.readInt();
            final int faceOrdinal = in.readUnsignedByte();
            final boolean isPlace = in.readBoolean();
            final String itemOrBlockId = in.readUTF();
            if (worldId.isBlank() || faceOrdinal > 5 || itemOrBlockId.length() > 256) {
                throw new IOException(
                    "Invalid 0x17 block action intent: worldId='" + worldId + "', face=" + faceOrdinal
                );
            }
            return new BlockActionIntent(worldId, playerId, x, y, z, faceOrdinal, isPlace, itemOrBlockId);
        }
    }

    public static byte[] encodeRegionSubscription(final RegionSubscription subscription) {
        Objects.requireNonNull(subscription, "subscription");
        if (subscription.worldId() == null || subscription.worldId().isBlank()) {
            throw new IllegalArgumentException("RegionSubscription worldId must not be blank");
        }
        if (subscription.subscriberShardId() == null || subscription.subscriberShardId().isBlank()) {
            throw new IllegalArgumentException("RegionSubscription subscriberShardId must not be blank");
        }
        if (subscription.ttlMs() < 0L) {
            throw new IllegalArgumentException("RegionSubscription ttlMs must be >= 0: " + subscription.ttlMs());
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_REGION_SUBSCRIPTION);
            out.writeUTF(subscription.worldId());
            out.writeInt(subscription.regionX());
            out.writeInt(subscription.regionZ());
            out.writeUTF(subscription.subscriberShardId());
            out.writeBoolean(subscription.subscribe());
            out.writeLong(subscription.ttlMs());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static RegionSubscription decodeRegionSubscription(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_REGION_SUBSCRIPTION)) {
            final String worldId = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final String subscriberShardId = in.readUTF();
            final boolean subscribe = in.readBoolean();
            final long ttlMs = in.readLong();
            if (worldId.isBlank() || subscriberShardId.isBlank() || ttlMs < 0L) {
                throw new IOException(
                    "Invalid 0x18 region subscription payload: worldId='" + worldId
                        + "', subscriber='" + subscriberShardId + "', ttlMs=" + ttlMs
                );
            }
            return new RegionSubscription(worldId, regionX, regionZ, subscriberShardId, subscribe, ttlMs);
        }
    }

    public static int computeCrc32c(final byte[] bytes) {
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    /**
     * Computes a deterministic 64-bit content hash over chunk payload bytes for {@code 0x19}/{@code 0x1A}
     * manifest deduplication (zero external dependencies, identical across JVMs).
     */
    public static long computeContentHash64(final byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        long h = 0xcbf29ce484222325L;
        for (final byte b : bytes) {
            h ^= (b & 0xFFL);
            h *= 0x100000001b3L;
        }
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= (h >>> 33);
        return h;
    }

    public static byte[] encodeLcaManifestSync(final LcaManifestSync manifest) throws IOException {
        Objects.requireNonNull(manifest, "manifest");
        if (manifest.worldId() == null || manifest.worldId().isBlank()
            || manifest.storageCategory() == null || manifest.storageCategory().isBlank()
            || manifest.requesterShardId() == null || manifest.requesterShardId().isBlank()) {
            throw new IOException("LcaManifestSync worldId, storageCategory, and requesterShardId must not be blank");
        }
        final int[] indices = manifest.chunkIndices() != null ? manifest.chunkIndices() : new int[0];
        final long[] hashes = manifest.contentHashes() != null ? manifest.contentHashes() : new long[0];
        if (indices.length != hashes.length || indices.length > MAX_LCA_MANIFEST_ENTRIES) {
            throw new IOException("Invalid 0x19 manifest entry count: " + indices.length + " vs " + hashes.length);
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + indices.length * 10);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_LCA_MANIFEST_SYNC);
            out.writeUTF(manifest.worldId());
            out.writeUTF(manifest.storageCategory());
            out.writeInt(manifest.regionX());
            out.writeInt(manifest.regionZ());
            out.writeUTF(manifest.requesterShardId());
            out.writeShort(indices.length);
            for (int i = 0; i < indices.length; i++) {
                final int idx = indices[i];
                if (idx < 0 || idx >= MAX_LCA_MANIFEST_ENTRIES) {
                    throw new IOException("0x19 chunkIndex out of range [0, 1023]: " + idx);
                }
                out.writeShort(idx);
                out.writeLong(hashes[i]);
            }
        }
        return baos.toByteArray();
    }

    public static LcaManifestSync decodeLcaManifestSync(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_LCA_MANIFEST_SYNC)) {
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final String requesterShardId = in.readUTF();
            final int count = in.readUnsignedShort();
            if (worldId.isBlank() || storageCategory.isBlank() || requesterShardId.isBlank()
                || count > MAX_LCA_MANIFEST_ENTRIES) {
                throw new IOException("Invalid 0x19 manifest header: count=" + count);
            }
            final int[] indices = new int[count];
            final long[] hashes = new long[count];
            for (int i = 0; i < count; i++) {
                final int idx = in.readUnsignedShort();
                if (idx >= MAX_LCA_MANIFEST_ENTRIES) {
                    throw new IOException("0x19 chunkIndex out of range [0, 1023]: " + idx);
                }
                indices[i] = idx;
                hashes[i] = in.readLong();
            }
            return new LcaManifestSync(worldId, storageCategory, regionX, regionZ, requesterShardId, indices, hashes);
        }
    }

    public static byte[] encodeLcaChunkDelta(final LcaChunkDelta delta) throws IOException {
        Objects.requireNonNull(delta, "delta");
        final byte[] payload = Objects.requireNonNull(delta.chunkPayload(), "chunkPayload");
        if (delta.worldId() == null || delta.worldId().isBlank()
            || delta.storageCategory() == null || delta.storageCategory().isBlank()) {
            throw new IOException("LcaChunkDelta worldId and storageCategory must not be blank");
        }
        if (delta.chunkIndex() < 0 || delta.chunkIndex() >= MAX_LCA_MANIFEST_ENTRIES) {
            throw new IOException("0x1A chunkIndex out of range [0, 1023]: " + delta.chunkIndex());
        }
        if (payload.length == 0 || payload.length > MAX_LCA_CHUNK_DELTA_BYTES) {
            throw new IOException("0x1A chunkPayload size out of bounds (1.." + MAX_LCA_CHUNK_DELTA_BYTES + "): " + payload.length);
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_LCA_CHUNK_DELTA);
            out.writeUTF(delta.worldId());
            out.writeUTF(delta.storageCategory());
            out.writeInt(delta.regionX());
            out.writeInt(delta.regionZ());
            out.writeShort(delta.chunkIndex());
            out.writeLong(delta.contentHash());
            out.writeInt(delta.crc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    public static LcaChunkDelta decodeLcaChunkDelta(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_LCA_CHUNK_DELTA)) {
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final int chunkIndex = in.readUnsignedShort();
            final long expectedHash = in.readLong();
            final int expectedCrc = in.readInt();
            final int len = in.readInt();
            if (worldId.isBlank() || storageCategory.isBlank()
                || chunkIndex >= MAX_LCA_MANIFEST_ENTRIES
                || len <= 0 || len > MAX_LCA_CHUNK_DELTA_BYTES) {
                throw new IOException("Invalid 0x1A chunk delta header: chunkIndex=" + chunkIndex + ", len=" + len);
            }
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len) {
                throw new IOException("Truncated 0x1A chunk delta: expected " + len + ", got " + payload.length);
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x1A chunk delta: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            final long actualHash = computeContentHash64(payload);
            if (actualHash != expectedHash) {
                throw new IOException(
                    "Content hash mismatch on 0x1A chunk delta: expected=0x" + Long.toHexString(expectedHash)
                        + ", actual=0x" + Long.toHexString(actualHash)
                );
            }
            return new LcaChunkDelta(worldId, storageCategory, regionX, regionZ, chunkIndex, expectedHash, expectedCrc, payload);
        }
    }

    public static byte[] encodeSharedStateSync(final SharedStateSync sync) throws IOException {
        Objects.requireNonNull(sync, "sync");
        final byte[] payload = Objects.requireNonNull(sync.payload(), "payload");
        if (sync.namespace() == null || sync.namespace().isBlank()
            || sync.key() == null || sync.key().isBlank()
            || sync.originShardId() == null || sync.originShardId().isBlank()) {
            throw new IOException("0x1B SharedStateSync namespace, key, and originShardId must not be blank");
        }
        if (sync.formatOrdinal() < 0 || sync.formatOrdinal() > 255) {
            throw new IOException("0x1B formatOrdinal out of range [0, 255]: " + sync.formatOrdinal());
        }
        if (payload.length > MAX_SHARED_STATE_PAYLOAD_BYTES) {
            throw new IOException(
                "0x1B shared state payload exceeds " + MAX_SHARED_STATE_PAYLOAD_BYTES + " bytes: " + payload.length
            );
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(96 + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_SHARED_STATE_SYNC);
            out.writeUTF(sync.namespace());
            out.writeUTF(sync.key());
            out.writeByte(sync.formatOrdinal());
            out.writeLong(sync.version());
            out.writeLong(sync.timestampMs());
            out.writeUTF(sync.originShardId());
            out.writeInt(sync.crc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    public static SharedStateSync decodeSharedStateSync(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_SHARED_STATE_SYNC)) {
            final String namespace = in.readUTF();
            final String key = in.readUTF();
            final int formatOrdinal = in.readUnsignedByte();
            final long version = in.readLong();
            final long timestampMs = in.readLong();
            final String originShardId = in.readUTF();
            final int expectedCrc = in.readInt();
            final int len = in.readInt();
            if (namespace.isBlank() || key.isBlank() || originShardId.isBlank()
                || len < 0 || len > MAX_SHARED_STATE_PAYLOAD_BYTES) {
                throw new IOException(
                    "Invalid 0x1B shared state header: namespace=" + namespace + ", key=" + key + ", len=" + len
                );
            }
            final byte[] payload = len == 0 ? new byte[0] : in.readNBytes(len);
            if (payload.length != len) {
                throw new IOException("Truncated 0x1B shared state payload: expected " + len + ", got " + payload.length);
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x1B shared state sync: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            return new SharedStateSync(namespace, key, formatOrdinal, version, timestampMs, originShardId, expectedCrc, payload);
        }
    }

    public record PlayerKinematicEntry(
        UUID playerId,
        String playerName,
        double x,
        double y,
        double z,
        float yRot,
        float xRot,
        float yHeadRot,
        byte flags
    ) {
        public boolean onGround() {
            return (this.flags & KINEMATIC_FLAG_ON_GROUND) != 0;
        }

        public boolean sneaking() {
            return (this.flags & KINEMATIC_FLAG_SNEAKING) != 0;
        }

        public boolean sprinting() {
            return (this.flags & KINEMATIC_FLAG_SPRINTING) != 0;
        }

        public boolean removed() {
            return (this.flags & KINEMATIC_FLAG_REMOVED) != 0;
        }
    }

    public record PlayerKinematicBatch(
        String originShardId,
        String worldId,
        List<PlayerKinematicEntry> entries
    ) {
    }

    public static byte[] encodePlayerKinematicBatch(final PlayerKinematicBatch batch) throws IOException {
        Objects.requireNonNull(batch, "batch");
        final List<PlayerKinematicEntry> entries = Objects.requireNonNull(batch.entries(), "entries");
        if (batch.originShardId() == null || batch.originShardId().isBlank()
            || batch.worldId() == null || batch.worldId().isBlank()) {
            throw new IOException("0x1C PlayerKinematicBatch originShardId and worldId must not be blank");
        }
        if (entries.isEmpty() || entries.size() > MAX_KINEMATIC_BATCH_ENTRIES) {
            throw new IOException(
                "0x1C kinematic batch count out of range [1, " + MAX_KINEMATIC_BATCH_ENTRIES + "]: " + entries.size()
            );
        }
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(64 + entries.size() * 72);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeUTF(batch.originShardId());
            body.writeUTF(batch.worldId());
            body.writeShort(entries.size());
            for (final PlayerKinematicEntry entry : entries) {
                Objects.requireNonNull(entry, "entry");
                Objects.requireNonNull(entry.playerId(), "entry.playerId");
                final String name = entry.playerName() != null ? entry.playerName() : "";
                body.writeLong(entry.playerId().getMostSignificantBits());
                body.writeLong(entry.playerId().getLeastSignificantBits());
                body.writeUTF(name.length() > 32 ? name.substring(0, 32) : name);
                body.writeDouble(entry.x());
                body.writeDouble(entry.y());
                body.writeDouble(entry.z());
                body.writeFloat(entry.yRot());
                body.writeFloat(entry.xRot());
                body.writeFloat(entry.yHeadRot());
                body.writeByte(entry.flags());
            }
        }
        final byte[] bodyBytes = bodyBuf.toByteArray();
        final int crc = computeCrc32c(bodyBytes);
        final ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(14 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(frameBuf)) {
            writeHeader(out, FRAME_PLAYER_KINEMATICS);
            out.writeInt(crc);
            out.writeInt(bodyBytes.length);
            out.write(bodyBytes);
        }
        return frameBuf.toByteArray();
    }

    public static PlayerKinematicBatch decodePlayerKinematicBatch(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_KINEMATICS)) {
            final int expectedCrc = in.readInt();
            final int bodyLen = in.readInt();
            if (bodyLen <= 0 || bodyLen > MAX_UDP_DATAGRAM_BYTES - 16) {
                throw new IOException("Invalid 0x1C kinematic batch length: " + bodyLen);
            }
            final byte[] bodyBytes = in.readNBytes(bodyLen);
            if (bodyBytes.length != bodyLen) {
                throw new IOException("Truncated 0x1C kinematic batch: expected " + bodyLen + ", got " + bodyBytes.length);
            }
            final int actualCrc = computeCrc32c(bodyBytes);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x1C kinematic batch: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            try (DataInputStream body = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
                final String originShardId = body.readUTF();
                final String worldId = body.readUTF();
                final int count = body.readUnsignedShort();
                if (originShardId.isBlank() || worldId.isBlank()
                    || count <= 0 || count > MAX_KINEMATIC_BATCH_ENTRIES) {
                    throw new IOException(
                        "Invalid 0x1C kinematic batch header: origin=" + originShardId + ", world=" + worldId + ", count=" + count
                    );
                }
                final List<PlayerKinematicEntry> entries = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    final UUID playerId = new UUID(body.readLong(), body.readLong());
                    final String playerName = body.readUTF();
                    final double x = body.readDouble();
                    final double y = body.readDouble();
                    final double z = body.readDouble();
                    final float yRot = body.readFloat();
                    final float xRot = body.readFloat();
                    final float yHeadRot = body.readFloat();
                    final byte flags = body.readByte();
                    entries.add(new PlayerKinematicEntry(playerId, playerName, x, y, z, yRot, xRot, yHeadRot, flags));
                }
                return new PlayerKinematicBatch(originShardId, worldId, List.copyOf(entries));
            }
        }
    }

    /**
     * Decoded {@code 0x1D} ({@link #FRAME_SHARD_HEARTBEAT_LOAD}) payload ({@code goldleaf-ADR-036} A.1.2).
     */
    public record ShardHeartbeatLoad(
        String nodeId,
        String localeGroup,
        String mcHost,
        int mcPort,
        String lshdHost,
        int lshdPort,
        long membershipEpoch,
        long frameSeq,
        int msptMeanMicros,
        int msptP95Micros,
        int activePlayers,
        int localRegionsOwned,
        long nvmeFreeMb,
        int capacityWeightMilli,
        int softPlayerCap,
        int msptSoftCeilingMicros,
        int nodeFlags,
        long timestampMillis,
        String serverGroup
    ) {
        public ShardHeartbeatLoad {
            serverGroup = (serverGroup == null || serverGroup.isBlank())
                ? "default"
                : serverGroup.trim().toLowerCase(Locale.ROOT);
        }

        public ShardHeartbeatLoad(
            final String nodeId,
            final String localeGroup,
            final String mcHost,
            final int mcPort,
            final String lshdHost,
            final int lshdPort,
            final long membershipEpoch,
            final long frameSeq,
            final int msptMeanMicros,
            final int msptP95Micros,
            final int activePlayers,
            final int localRegionsOwned,
            final long nvmeFreeMb,
            final int capacityWeightMilli,
            final int softPlayerCap,
            final int msptSoftCeilingMicros,
            final int nodeFlags,
            final long timestampMillis
        ) {
            this(
                nodeId, localeGroup, mcHost, mcPort, lshdHost, lshdPort,
                membershipEpoch, frameSeq, msptMeanMicros, msptP95Micros,
                activePlayers, localRegionsOwned, nvmeFreeMb, capacityWeightMilli,
                softPlayerCap, msptSoftCeilingMicros, nodeFlags, timestampMillis, "default"
            );
        }
        public boolean isDraining() {
            return (this.nodeFlags & NODE_FLAG_DRAINING) != 0;
        }

        public boolean isEmptyDiskBootstrap() {
            return (this.nodeFlags & NODE_FLAG_EMPTY_DISK_BOOTSTRAP) != 0;
        }

        /**
         * Composite load score per {@code goldleaf-ADR-036} §3.1.3 / {@code leafshard-ADR-005}:
         * {@code msptMean + 0.35 * msptP95 + 0.25 * activePlayers}, plus {@code +100.0} when
         * saturated ({@code activePlayers >= softPlayerCap || msptMean >= msptSoftCeiling}).
         */
        public double computeLoadScore() {
            final double msptMean = this.msptMeanMicros / 1_000.0D;
            final double msptP95 = this.msptP95Micros / 1_000.0D;
            final double msptCeiling = this.msptSoftCeilingMicros / 1_000.0D;
            double score = msptMean + 0.35D * msptP95 + 0.25D * this.activePlayers;
            if (this.activePlayers >= this.softPlayerCap || msptMean >= msptCeiling) {
                score += 100.0D;
            }
            return score;
        }
    }

    /**
     * Decoded {@code 0x20} ({@link #FRAME_LEASE_TRANSFER_CTRL}) handshake payload
     * ({@code goldleaf-ADR-036} A.1.5).
     */
    public record LeaseTransferCtrl(
        UUID transferId,
        String worldId,
        int sectionX,
        int sectionZ,
        String sourceShardId,
        String targetShardId,
        long currentLeaseEpoch,
        int phaseOp,
        long finalVoxelSeq,
        int expectedPlayerCount,
        String reason,
        long timestampMillis
    ) {
    }

    public static byte[] encodeShardHeartbeatLoad(
        final ShardHeartbeatLoad heartbeat,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(heartbeat, "heartbeat");
        validateHeartbeatFields(heartbeat);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(160);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeUTF(heartbeat.nodeId());
            body.writeUTF(heartbeat.localeGroup().toLowerCase(Locale.ROOT));
            body.writeUTF(heartbeat.mcHost());
            body.writeShort(heartbeat.mcPort());
            body.writeUTF(heartbeat.lshdHost());
            body.writeShort(heartbeat.lshdPort());
            body.writeLong(heartbeat.membershipEpoch());
            body.writeLong(heartbeat.frameSeq());
            body.writeInt(heartbeat.msptMeanMicros());
            body.writeInt(heartbeat.msptP95Micros());
            body.writeInt(heartbeat.activePlayers());
            body.writeInt(heartbeat.localRegionsOwned());
            body.writeLong(heartbeat.nvmeFreeMb());
            body.writeInt(heartbeat.capacityWeightMilli());
            body.writeInt(heartbeat.softPlayerCap());
            body.writeInt(heartbeat.msptSoftCeilingMicros());
            body.writeByte(heartbeat.nodeFlags() & 0xFF);
            body.writeLong(heartbeat.timestampMillis());
            if (!"default".equals(heartbeat.serverGroup())) {
                body.writeUTF(heartbeat.serverGroup());
            }
        }
        return wrapAuthenticatedEnvelope(FRAME_SHARD_HEARTBEAT_LOAD, bodyBuf.toByteArray(), clusterSecret);
    }

    public static ShardHeartbeatLoad decodeShardHeartbeatLoad(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_SHARD_HEARTBEAT_LOAD, clusterSecret);
        final ByteArrayInputStream bais = new ByteArrayInputStream(bodyBytes);
        try (DataInputStream body = new DataInputStream(bais)) {
            final String nodeId = body.readUTF();
            final String localeGroup = body.readUTF();
            final String mcHost = body.readUTF();
            final int mcPort = body.readUnsignedShort();
            final String lshdHost = body.readUTF();
            final int lshdPort = body.readUnsignedShort();
            final long membershipEpoch = body.readLong();
            final long frameSeq = body.readLong();
            final int msptMeanMicros = body.readInt();
            final int msptP95Micros = body.readInt();
            final int activePlayers = body.readInt();
            final int localRegionsOwned = body.readInt();
            final long nvmeFreeMb = body.readLong();
            final int capacityWeightMilli = body.readInt();
            final int softPlayerCap = body.readInt();
            final int msptSoftCeilingMicros = body.readInt();
            final int nodeFlags = body.readUnsignedByte();
            final long timestampMillis = body.readLong();
            final String serverGroup = bais.available() > 0 ? body.readUTF() : "default";
            if (bais.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x1D heartbeat: " + bais.available());
            }
            final ShardHeartbeatLoad decoded = new ShardHeartbeatLoad(
                nodeId,
                localeGroup,
                mcHost,
                mcPort,
                lshdHost,
                lshdPort,
                membershipEpoch,
                frameSeq,
                msptMeanMicros,
                msptP95Micros,
                activePlayers,
                localRegionsOwned,
                nvmeFreeMb,
                capacityWeightMilli,
                softPlayerCap,
                msptSoftCeilingMicros,
                nodeFlags,
                timestampMillis,
                serverGroup
            );
            validateHeartbeatFields(decoded);
            return decoded;
        }
    }

    public static byte[] encodeLeaseTransferCtrl(
        final LeaseTransferCtrl ctrl,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(ctrl, "ctrl");
        validateLeaseTransferCtrl(ctrl);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(128);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeLong(ctrl.transferId().getMostSignificantBits());
            body.writeLong(ctrl.transferId().getLeastSignificantBits());
            body.writeUTF(ctrl.worldId());
            body.writeInt(ctrl.sectionX());
            body.writeInt(ctrl.sectionZ());
            body.writeUTF(ctrl.sourceShardId());
            body.writeUTF(ctrl.targetShardId());
            body.writeLong(ctrl.currentLeaseEpoch());
            body.writeByte(ctrl.phaseOp() & 0xFF);
            body.writeLong(ctrl.finalVoxelSeq());
            body.writeInt(ctrl.expectedPlayerCount());
            body.writeUTF(ctrl.reason() != null ? ctrl.reason() : "");
            body.writeLong(ctrl.timestampMillis());
        }
        return wrapAuthenticatedEnvelope(FRAME_LEASE_TRANSFER_CTRL, bodyBuf.toByteArray(), clusterSecret);
    }

    public static LeaseTransferCtrl decodeLeaseTransferCtrl(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_LEASE_TRANSFER_CTRL, clusterSecret);
        final ByteArrayInputStream bais = new ByteArrayInputStream(bodyBytes);
        try (DataInputStream body = new DataInputStream(bais)) {
            final UUID transferId = new UUID(body.readLong(), body.readLong());
            final String worldId = body.readUTF();
            final int sectionX = body.readInt();
            final int sectionZ = body.readInt();
            final String sourceShardId = body.readUTF();
            final String targetShardId = body.readUTF();
            final long currentLeaseEpoch = body.readLong();
            final int phaseOp = body.readUnsignedByte();
            final long finalVoxelSeq = body.readLong();
            final int expectedPlayerCount = body.readInt();
            final String reason = body.readUTF();
            final long timestampMillis = body.readLong();
            if (bais.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x20 lease transfer ctrl: " + bais.available());
            }
            final LeaseTransferCtrl decoded = new LeaseTransferCtrl(
                transferId,
                worldId,
                sectionX,
                sectionZ,
                sourceShardId,
                targetShardId,
                currentLeaseEpoch,
                phaseOp,
                finalVoxelSeq,
                expectedPlayerCount,
                reason,
                timestampMillis
            );
            validateLeaseTransferCtrl(decoded);
            return decoded;
        }
    }

    private static void validateHeartbeatFields(final ShardHeartbeatLoad hb) throws IOException {
        if (hb.nodeId() == null || hb.nodeId().isBlank() || hb.nodeId().length() > 64) {
            throw new IOException("Invalid 0x1D nodeId: " + hb.nodeId());
        }
        if (hb.localeGroup() == null || hb.localeGroup().isBlank() || hb.localeGroup().length() > 32) {
            throw new IOException("Invalid 0x1D localeGroup: " + hb.localeGroup());
        }
        if (hb.mcHost() == null || hb.lshdHost() == null) {
            throw new IOException("0x1D host fields must not be null");
        }
        if (hb.mcPort() < 1 || hb.mcPort() > 65_535) {
            throw new IOException("Invalid 0x1D mcPort: " + hb.mcPort());
        }
        if (hb.lshdPort() < 1 || hb.lshdPort() > 65_535) {
            throw new IOException("Invalid 0x1D lshdPort: " + hb.lshdPort());
        }
        if (hb.membershipEpoch() < 0L || hb.frameSeq() <= 0L) {
            throw new IOException("Invalid 0x1D epoch/seq: epoch=" + hb.membershipEpoch() + ", seq=" + hb.frameSeq());
        }
        if (hb.msptMeanMicros() < 0 || hb.msptP95Micros() < 0 || hb.activePlayers() < 0
            || hb.localRegionsOwned() < 0 || hb.nvmeFreeMb() < 0L) {
            throw new IOException("Invalid 0x1D negative load metric");
        }
        if (hb.capacityWeightMilli() < 250 || hb.capacityWeightMilli() > 16_000) {
            throw new IOException("Invalid 0x1D capacityWeightMilli: " + hb.capacityWeightMilli());
        }
        if (hb.softPlayerCap() <= 0 || hb.msptSoftCeilingMicros() <= 0) {
            throw new IOException("Invalid 0x1D saturation caps");
        }
    }

    private static void validateLeaseTransferCtrl(final LeaseTransferCtrl ctrl) throws IOException {
        if (ctrl.transferId() == null) {
            throw new IOException("0x20 transferId must not be null");
        }
        if (ctrl.worldId() == null || ctrl.worldId().isBlank()) {
            throw new IOException("0x20 worldId must not be blank");
        }
        if (ctrl.sourceShardId() == null || ctrl.sourceShardId().isBlank()
            || ctrl.targetShardId() == null || ctrl.targetShardId().isBlank()) {
            throw new IOException("0x20 sourceShardId and targetShardId must not be blank");
        }
        if (ctrl.sourceShardId().equals(ctrl.targetShardId())) {
            throw new IOException("0x20 sourceShardId and targetShardId must differ");
        }
        if (ctrl.currentLeaseEpoch() < 0L) {
            throw new IOException("0x20 currentLeaseEpoch must be >= 0: " + ctrl.currentLeaseEpoch());
        }
        if (ctrl.phaseOp() < TRANSFER_OP_PRE_WARM_REQ || ctrl.phaseOp() > TRANSFER_OP_TRANSFER_ABORT) {
            throw new IOException("0x20 unknown phaseOp: " + ctrl.phaseOp());
        }
        if (ctrl.expectedPlayerCount() < 0) {
            throw new IOException("0x20 expectedPlayerCount must be >= 0: " + ctrl.expectedPlayerCount());
        }
        if (ctrl.phaseOp() == TRANSFER_OP_TRANSFER_ABORT
            && (ctrl.reason() == null || ctrl.reason().isBlank())) {
            throw new IOException("0x20 TRANSFER_ABORT requires a non-blank diagnostic reason");
        }
    }

    /**
     * Decoded {@code 0x21} ({@link #FRAME_EC_BLOB_OP}) payload for NAS-less RAID-5/6 cold
     * {@code .lca} fragment RPC ({@code goldleaf-ADR-036} §3.7, {@code S-004}, {@code S-005}).
     */
    public record EcBlobOp(
        int op,
        UUID requestId,
        String originShardId,
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        int shardIndex,
        int dataShards,
        int parityShards,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c,
        int chunkIndex,
        int chunkCount,
        int status,
        long timestampMillis,
        byte[] payload
    ) {
        public EcBlobOp {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(originShardId, "originShardId");
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof EcBlobOp that)) {
                return false;
            }
            return this.op == that.op
                && this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && this.shardIndex == that.shardIndex
                && this.dataShards == that.dataShards
                && this.parityShards == that.parityShards
                && this.generation == that.generation
                && this.originalLength == that.originalLength
                && this.originalCrc32c == that.originalCrc32c
                && this.shardCrc32c == that.shardCrc32c
                && this.chunkIndex == that.chunkIndex
                && this.chunkCount == that.chunkCount
                && this.status == that.status
                && this.timestampMillis == that.timestampMillis
                && Objects.equals(this.requestId, that.requestId)
                && Objects.equals(this.originShardId, that.originShardId)
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.op, this.requestId, this.originShardId, this.worldId, this.storageCategory,
                this.regionX, this.regionZ, this.shardIndex, this.dataShards, this.parityShards,
                this.generation, this.originalLength, this.originalCrc32c, this.shardCrc32c,
                this.chunkIndex, this.chunkCount, this.status, this.timestampMillis
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "EcBlobOp[op=" + this.op
                + ", requestId=" + this.requestId
                + ", originShardId=" + this.originShardId
                + ", worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", shardIndex=" + this.shardIndex
                + ", dataShards=" + this.dataShards
                + ", parityShards=" + this.parityShards
                + ", generation=" + this.generation
                + ", originalLength=" + this.originalLength
                + ", originalCrc32c=" + this.originalCrc32c
                + ", shardCrc32c=" + this.shardCrc32c
                + ", chunkIndex=" + this.chunkIndex
                + ", chunkCount=" + this.chunkCount
                + ", status=" + this.status
                + ", timestampMillis=" + this.timestampMillis
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    public static byte[] encodeEcBlobOp(
        final EcBlobOp op,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(op, "op");
        validateEcBlobOp(op);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(128 + op.payload().length);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeByte(op.op());
            body.writeLong(op.requestId().getMostSignificantBits());
            body.writeLong(op.requestId().getLeastSignificantBits());
            body.writeUTF(op.originShardId());
            body.writeUTF(op.worldId());
            body.writeUTF(op.storageCategory());
            body.writeInt(op.regionX());
            body.writeInt(op.regionZ());
            body.writeShort(op.shardIndex());
            body.writeByte(op.dataShards());
            body.writeByte(op.parityShards());
            body.writeLong(op.generation());
            body.writeInt(op.originalLength());
            body.writeInt(op.originalCrc32c());
            body.writeInt(op.shardCrc32c());
            body.writeInt(op.chunkIndex());
            body.writeInt(op.chunkCount());
            body.writeByte(op.status());
            body.writeLong(op.timestampMillis());
            body.writeInt(op.payload().length);
            if (op.payload().length > 0) {
                body.write(op.payload());
            }
        }
        return wrapAuthenticatedEnvelope(FRAME_EC_BLOB_OP, bodyBuf.toByteArray(), clusterSecret);
    }

    public static EcBlobOp decodeEcBlobOp(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_EC_BLOB_OP, clusterSecret);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final int opCode = in.readUnsignedByte();
            final UUID requestId = new UUID(in.readLong(), in.readLong());
            final String originShardId = in.readUTF();
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final int shardIndex = in.readShort();
            final int dataShards = in.readUnsignedByte();
            final int parityShards = in.readUnsignedByte();
            final long generation = in.readLong();
            final int originalLength = in.readInt();
            final int originalCrc32c = in.readInt();
            final int shardCrc32c = in.readInt();
            final int chunkIndex = in.readInt();
            final int chunkCount = in.readInt();
            final int status = in.readUnsignedByte();
            final long timestampMillis = in.readLong();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_EC_CHUNK_PAYLOAD_BYTES) {
                throw new IOException("0x21 payloadLen out of bounds: " + payloadLen);
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                throw new IOException("Truncated 0x21 payload: expected " + payloadLen + ", got " + payload.length);
            }
            if (in.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x21 body: " + in.available());
            }
            final EcBlobOp decoded = new EcBlobOp(
                opCode,
                requestId,
                originShardId,
                worldId,
                storageCategory,
                regionX,
                regionZ,
                shardIndex,
                dataShards,
                parityShards,
                generation,
                originalLength,
                originalCrc32c,
                shardCrc32c,
                chunkIndex,
                chunkCount,
                status,
                timestampMillis,
                payload
            );
            validateEcBlobOp(decoded);
            return decoded;
        }
    }

    private static void validateEcBlobOp(final EcBlobOp op) throws IOException {
        if (op.op() < EC_OP_PUT_CHUNK || op.op() > EC_OP_PROBE_RESP) {
            throw new IOException("0x21 unknown op: " + op.op());
        }
        if (op.originShardId().isBlank() || op.originShardId().length() > 64) {
            throw new IOException("0x21 invalid originShardId");
        }
        if (op.worldId().isBlank() || op.storageCategory().isBlank()) {
            throw new IOException("0x21 worldId and storageCategory must not be blank");
        }
        if (op.shardIndex() < -1 || op.shardIndex() > 255) {
            throw new IOException("0x21 shardIndex out of range [-1, 255]: " + op.shardIndex());
        }
        if (op.originalLength() < 0) {
            throw new IOException("0x21 originalLength must be >= 0: " + op.originalLength());
        }
        if (op.chunkIndex() < 0 || op.chunkCount() < 0 || op.chunkCount() > MAX_EC_CHUNK_COUNT) {
            throw new IOException("0x21 invalid chunk bounds: index=" + op.chunkIndex() + ", count=" + op.chunkCount());
        }
        if (op.chunkCount() > 0 && op.chunkIndex() >= op.chunkCount()) {
            throw new IOException("0x21 chunkIndex >= chunkCount: " + op.chunkIndex() + " >= " + op.chunkCount());
        }
        if (op.status() < EC_STATUS_OK || op.status() > EC_STATUS_ERROR) {
            throw new IOException("0x21 invalid status: " + op.status());
        }
        if (op.payload().length > MAX_EC_CHUNK_PAYLOAD_BYTES) {
            throw new IOException("0x21 payload exceeds MAX_EC_CHUNK_PAYLOAD_BYTES: " + op.payload().length);
        }
    }

    /**
     * Authenticated {@code 0x22} ({@link #FRAME_PLAYER_DATA_BACKUP}) record for NAS-less
     * playerdata replication and failover recovery ({@code goldleaf-ADR-036} §3.7, {@code S-004}).
     */
    public record PlayerDataBackupOp(
        int op,
        UUID requestId,
        String originShardId,
        UUID playerId,
        long savedAtMillis,
        boolean found,
        long timestampMillis,
        byte[] payload
    ) {
        public PlayerDataBackupOp {
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof PlayerDataBackupOp that)) {
                return false;
            }
            return this.op == that.op
                && this.savedAtMillis == that.savedAtMillis
                && this.found == that.found
                && this.timestampMillis == that.timestampMillis
                && Objects.equals(this.requestId, that.requestId)
                && Objects.equals(this.originShardId, that.originShardId)
                && Objects.equals(this.playerId, that.playerId)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.op, this.requestId, this.originShardId, this.playerId,
                this.savedAtMillis, this.found, this.timestampMillis
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "PlayerDataBackupOp[op=" + this.op
                + ", requestId=" + this.requestId
                + ", originShardId=" + this.originShardId
                + ", playerId=" + this.playerId
                + ", savedAtMillis=" + this.savedAtMillis
                + ", found=" + this.found
                + ", timestampMillis=" + this.timestampMillis
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    public static byte[] encodePlayerDataBackupOp(
        final PlayerDataBackupOp op,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(op, "op");
        validatePlayerDataBackupOp(op);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(96 + op.payload().length);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeByte(op.op());
            body.writeLong(op.requestId().getMostSignificantBits());
            body.writeLong(op.requestId().getLeastSignificantBits());
            body.writeUTF(op.originShardId());
            body.writeLong(op.playerId().getMostSignificantBits());
            body.writeLong(op.playerId().getLeastSignificantBits());
            body.writeLong(op.savedAtMillis());
            body.writeBoolean(op.found());
            body.writeLong(op.timestampMillis());
            body.writeInt(op.payload().length);
            if (op.payload().length > 0) {
                body.write(op.payload());
            }
        }
        return wrapAuthenticatedEnvelope(FRAME_PLAYER_DATA_BACKUP, bodyBuf.toByteArray(), clusterSecret);
    }

    public static PlayerDataBackupOp decodePlayerDataBackupOp(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_PLAYER_DATA_BACKUP, clusterSecret);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final int opType = in.readUnsignedByte();
            final UUID requestId = new UUID(in.readLong(), in.readLong());
            final String originShardId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final long savedAtMillis = in.readLong();
            final boolean found = in.readBoolean();
            final long timestampMillis = in.readLong();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_PLAYER_DATA_BACKUP_BYTES) {
                throw new IOException("0x22 payload length out of bounds: " + payloadLen);
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                throw new IOException("Truncated 0x22 payload: expected " + payloadLen + ", got " + payload.length);
            }
            if (in.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x22 frame: " + in.available());
            }
            final PlayerDataBackupOp decoded = new PlayerDataBackupOp(
                opType, requestId, originShardId, playerId, savedAtMillis, found, timestampMillis, payload
            );
            validatePlayerDataBackupOp(decoded);
            return decoded;
        }
    }

    private static void validatePlayerDataBackupOp(final PlayerDataBackupOp op) throws IOException {
        if (op.op() < PLAYER_DATA_OP_PUT || op.op() > PLAYER_DATA_OP_GET_RESP) {
            throw new IOException("0x22 unknown op: " + op.op());
        }
        if (op.requestId() == null || op.playerId() == null) {
            throw new IOException("0x22 requestId and playerId must be non-null");
        }
        if (op.originShardId() == null || op.originShardId().isBlank()) {
            throw new IOException("0x22 originShardId must not be blank");
        }
        if (op.payload().length > MAX_PLAYER_DATA_BACKUP_BYTES) {
            throw new IOException("0x22 payload exceeds MAX_PLAYER_DATA_BACKUP_BYTES: " + op.payload().length);
        }
    }

    /**
     * Wraps {@code bodyBytes} in the {@code goldleaf-ADR-036} A.1.1 authenticated envelope:
     * {@code [6B LSHD header] [int32 crc32c] [byte[16] hmacTag] [int32 bodyLen] [bodyBytes]}.
     */
    static byte[] wrapAuthenticatedEnvelope(
        final byte frameType,
        final byte[] bodyBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        if (bodyBytes.length > MAX_UDP_DATAGRAM_BYTES - 30) {
            throw new IOException("Authenticated LSHD body exceeds UDP datagram limit: " + bodyBytes.length);
        }
        final byte[] header = buildHeaderBytes(frameType);
        final int crc = computeCrc32c(bodyBytes);
        final byte[] hmacTag = computeTruncatedHmac(header, bodyBytes, clusterSecret);
        final ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(30 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(frameBuf)) {
            out.write(header);
            out.writeInt(crc);
            out.write(hmacTag);
            out.writeInt(bodyBytes.length);
            out.write(bodyBytes);
        }
        return frameBuf.toByteArray();
    }

    /**
     * Shard member record carried in {@code 0x1F} ({@code goldleaf-ADR-036} A.1.4).
     */
    public record ShardMemberRecord(
        String nodeId,
        String localeGroup,
        String mcHost,
        int mcPort,
        String lshdHost,
        int lshdPort,
        int capacityWeightMilli,
        int state,
        long lastHeartbeatMillis
    ) {
    }

    /**
     * Proxy member record carried in {@code 0x1F} ({@code goldleaf-ADR-036} A.1.4).
     */
    public record ProxyMemberRecord(
        String proxyId,
        String localeGroup,
        String lshdHost,
        int lshdPort,
        String publicHost,
        int publicPort,
        int activePlayers,
        int state,
        long lastHeartbeatMillis
    ) {
    }

    /**
     * Duplicate login kick notice carried in {@code 0x1F} ({@code goldleaf-ADR-036} A.1.4).
     */
    public record DuplicateKickNotice(
        UUID playerId,
        String winningProxyId,
        long loginEpochMs
    ) {
    }

    /**
     * Decoded {@code 0x1F} ({@link #FRAME_CLUSTER_MEMBERSHIP_SYNC}) payload
     * ({@code goldleaf-ADR-036} A.1.4).
     */
    public record ClusterMembershipSync(
        String originProxyId,
        long membershipEpoch,
        long frameSeq,
        int globalPlayerCount,
        long timestampMillis,
        List<ShardMemberRecord> activeShards,
        List<ProxyMemberRecord> activeProxies,
        List<DuplicateKickNotice> duplicateKicks
    ) {
        public ClusterMembershipSync {
            activeShards = activeShards == null ? List.of() : List.copyOf(activeShards);
            activeProxies = activeProxies == null ? List.of() : List.copyOf(activeProxies);
            duplicateKicks = duplicateKicks == null ? List.of() : List.copyOf(duplicateKicks);
        }
    }

    public static byte[] encodeClusterMembershipSync(
        final ClusterMembershipSync sync,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(sync, "sync");
        validateClusterMembershipSync(sync);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(256);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeUTF(sync.originProxyId());
            body.writeLong(sync.membershipEpoch());
            body.writeLong(sync.frameSeq());
            body.writeInt(sync.globalPlayerCount());
            body.writeLong(sync.timestampMillis());
            body.writeShort(sync.activeShards().size());
            for (final ShardMemberRecord shard : sync.activeShards()) {
                body.writeUTF(shard.nodeId());
                body.writeUTF(shard.localeGroup().toLowerCase(Locale.ROOT));
                body.writeUTF(shard.mcHost());
                body.writeShort(shard.mcPort());
                body.writeUTF(shard.lshdHost());
                body.writeShort(shard.lshdPort());
                body.writeInt(shard.capacityWeightMilli());
                body.writeByte(shard.state() & 0xFF);
                body.writeLong(shard.lastHeartbeatMillis());
            }
            body.writeShort(sync.activeProxies().size());
            for (final ProxyMemberRecord proxy : sync.activeProxies()) {
                body.writeUTF(proxy.proxyId());
                body.writeUTF(proxy.localeGroup().toLowerCase(Locale.ROOT));
                body.writeUTF(proxy.lshdHost());
                body.writeShort(proxy.lshdPort());
                body.writeUTF(proxy.publicHost());
                body.writeShort(proxy.publicPort());
                body.writeInt(proxy.activePlayers());
                body.writeByte(proxy.state() & 0xFF);
                body.writeLong(proxy.lastHeartbeatMillis());
            }
            body.writeShort(sync.duplicateKicks().size());
            for (final DuplicateKickNotice kick : sync.duplicateKicks()) {
                body.writeLong(kick.playerId().getMostSignificantBits());
                body.writeLong(kick.playerId().getLeastSignificantBits());
                body.writeUTF(kick.winningProxyId());
                body.writeLong(kick.loginEpochMs());
            }
        }
        return wrapAuthenticatedEnvelope(FRAME_CLUSTER_MEMBERSHIP_SYNC, bodyBuf.toByteArray(), clusterSecret);
    }

    public static ClusterMembershipSync decodeClusterMembershipSync(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(
            frameBytes, FRAME_CLUSTER_MEMBERSHIP_SYNC, clusterSecret
        );
        final ByteArrayInputStream bais = new ByteArrayInputStream(bodyBytes);
        try (DataInputStream body = new DataInputStream(bais)) {
            final String originProxyId = body.readUTF();
            final long membershipEpoch = body.readLong();
            final long frameSeq = body.readLong();
            final int globalPlayerCount = body.readInt();
            final long timestampMillis = body.readLong();

            final int shardCount = body.readUnsignedShort();
            if (shardCount > MAX_SHARD_MEMBERS) {
                throw new IOException("0x1F shardCount exceeds max: " + shardCount);
            }
            final List<ShardMemberRecord> shards = new ArrayList<>(shardCount);
            for (int i = 0; i < shardCount; i++) {
                shards.add(new ShardMemberRecord(
                    body.readUTF(),
                    body.readUTF(),
                    body.readUTF(),
                    body.readUnsignedShort(),
                    body.readUTF(),
                    body.readUnsignedShort(),
                    body.readInt(),
                    body.readUnsignedByte(),
                    body.readLong()
                ));
            }

            final int proxyCount = body.readUnsignedShort();
            if (proxyCount > MAX_PROXY_MEMBERS) {
                throw new IOException("0x1F proxyCount exceeds max: " + proxyCount);
            }
            final List<ProxyMemberRecord> proxies = new ArrayList<>(proxyCount);
            for (int i = 0; i < proxyCount; i++) {
                proxies.add(new ProxyMemberRecord(
                    body.readUTF(),
                    body.readUTF(),
                    body.readUTF(),
                    body.readUnsignedShort(),
                    body.readUTF(),
                    body.readUnsignedShort(),
                    body.readInt(),
                    body.readUnsignedByte(),
                    body.readLong()
                ));
            }

            final int kickCount = body.readUnsignedShort();
            if (kickCount > MAX_DUPLICATE_KICKS) {
                throw new IOException("0x1F kickCount exceeds max: " + kickCount);
            }
            final List<DuplicateKickNotice> kicks = new ArrayList<>(kickCount);
            for (int i = 0; i < kickCount; i++) {
                kicks.add(new DuplicateKickNotice(
                    new UUID(body.readLong(), body.readLong()),
                    body.readUTF(),
                    body.readLong()
                ));
            }

            if (bais.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x1F membership sync: " + bais.available());
            }
            final ClusterMembershipSync decoded = new ClusterMembershipSync(
                originProxyId,
                membershipEpoch,
                frameSeq,
                globalPlayerCount,
                timestampMillis,
                shards,
                proxies,
                kicks
            );
            validateClusterMembershipSync(decoded);
            return decoded;
        }
    }

    private static void validateClusterMembershipSync(final ClusterMembershipSync sync) throws IOException {
        if (sync.originProxyId() == null || sync.originProxyId().isBlank() || sync.originProxyId().length() > 64) {
            throw new IOException("Invalid 0x1F originProxyId: " + sync.originProxyId());
        }
        if (sync.membershipEpoch() < 1L || sync.frameSeq() <= 0L) {
            throw new IOException("Invalid 0x1F epoch/seq: epoch=" + sync.membershipEpoch() + ", seq=" + sync.frameSeq());
        }
        if (sync.globalPlayerCount() < 0) {
            throw new IOException("Invalid 0x1F globalPlayerCount: " + sync.globalPlayerCount());
        }
        if (sync.activeShards().size() > MAX_SHARD_MEMBERS) {
            throw new IOException("0x1F shardCount exceeds max: " + sync.activeShards().size());
        }
        if (sync.activeProxies().size() > MAX_PROXY_MEMBERS) {
            throw new IOException("0x1F proxyCount exceeds max: " + sync.activeProxies().size());
        }
        if (sync.duplicateKicks().size() > MAX_DUPLICATE_KICKS) {
            throw new IOException("0x1F kickCount exceeds max: " + sync.duplicateKicks().size());
        }
        for (final ShardMemberRecord shard : sync.activeShards()) {
            if (shard.nodeId() == null || shard.nodeId().isBlank() || shard.nodeId().length() > 64) {
                throw new IOException("Invalid 0x1F shard nodeId: " + shard.nodeId());
            }
            if (shard.localeGroup() == null || shard.localeGroup().isBlank() || shard.localeGroup().length() > 32) {
                throw new IOException("Invalid 0x1F shard localeGroup: " + shard.localeGroup());
            }
            if (shard.mcHost() == null || shard.lshdHost() == null) {
                throw new IOException("0x1F shard host fields must not be null");
            }
            if (shard.mcPort() < 1 || shard.mcPort() > 65_535 || shard.lshdPort() < 1 || shard.lshdPort() > 65_535) {
                throw new IOException("Invalid 0x1F shard port");
            }
            if (shard.capacityWeightMilli() < 250 || shard.capacityWeightMilli() > 16_000) {
                throw new IOException("Invalid 0x1F shard capacityWeightMilli: " + shard.capacityWeightMilli());
            }
            if (shard.state() < MEMBER_STATE_ACTIVE || shard.state() > MEMBER_STATE_SUSPECT) {
                throw new IOException("Invalid 0x1F shard state: " + shard.state());
            }
        }
        for (final ProxyMemberRecord proxy : sync.activeProxies()) {
            if (proxy.proxyId() == null || proxy.proxyId().isBlank() || proxy.proxyId().length() > 64) {
                throw new IOException("Invalid 0x1F proxyId: " + proxy.proxyId());
            }
            if (proxy.localeGroup() == null || proxy.localeGroup().isBlank() || proxy.localeGroup().length() > 32) {
                throw new IOException("Invalid 0x1F proxy localeGroup: " + proxy.localeGroup());
            }
            if (proxy.lshdHost() == null || proxy.publicHost() == null) {
                throw new IOException("0x1F proxy host fields must not be null");
            }
            if (proxy.lshdPort() < 1 || proxy.lshdPort() > 65_535 || proxy.publicPort() < 0 || proxy.publicPort() > 65_535) {
                throw new IOException("Invalid 0x1F proxy port");
            }
            if (proxy.activePlayers() < 0) {
                throw new IOException("Invalid 0x1F proxy activePlayers: " + proxy.activePlayers());
            }
            if (proxy.state() < MEMBER_STATE_ACTIVE || proxy.state() > MEMBER_STATE_SUSPECT) {
                throw new IOException("Invalid 0x1F proxy state: " + proxy.state());
            }
        }
        for (final DuplicateKickNotice kick : sync.duplicateKicks()) {
            if (kick.playerId() == null || kick.winningProxyId() == null || kick.winningProxyId().isBlank()) {
                throw new IOException("Invalid 0x1F duplicate kick notice");
            }
        }
    }

    // =========================================================================
    // LSHD v1.1 Extensions (0x10 v1.1, 0x1C v1.1) & 0x1E Crowd Offload Codec
    // =========================================================================

    public static int packCausalMicroDelta(
        final int chunkOffsetX,
        final int chunkOffsetZ,
        final int localX,
        final int localZ,
        final int localY,
        final boolean solid
    ) {
        return ((chunkOffsetX & 0xF) << 28)
            | ((chunkOffsetZ & 0xF) << 24)
            | ((localX & 0xF) << 20)
            | ((localZ & 0xF) << 16)
            | ((localY & 0x3FF) << 6)
            | (solid ? (1 << 5) : 0);
    }

    public static CausalMicroDelta unpackCausalMicroDelta(final int packed) {
        return new CausalMicroDelta(
            (packed >>> 28) & 0xF,
            (packed >>> 24) & 0xF,
            (packed >>> 20) & 0xF,
            (packed >>> 16) & 0xF,
            (packed >>> 6) & 0x3FF,
            ((packed >>> 5) & 0x1) != 0
        );
    }

    public static boolean isHaloVoxelBatchV11(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_HALO_VOXEL_BATCH)) {
            in.readUTF();
            in.readLong();
            return in.readInt() == -1;
        }
    }

    public static byte[] encodeHaloVoxelBatchV11(final HaloVoxelBatchV11 batch) throws IOException {
        Objects.requireNonNull(batch, "batch");
        if (batch.worldId() == null || batch.worldId().isBlank()) {
            throw new IOException("0x10 v1.1 worldId must not be blank");
        }
        final byte[] payload = batch.payload() != null ? batch.payload() : new byte[0];
        if (payload.length > MAX_HALO_V11_PAYLOAD_BYTES) {
            throw new IOException("0x10 v1.1 payload exceeds max bytes: " + payload.length);
        }
        final int[] microDeltas = batch.causalMicroDeltas() != null ? batch.causalMicroDeltas() : new int[0];
        if (microDeltas.length > MAX_CAUSAL_MICRO_DELTAS) {
            throw new IOException("0x10 v1.1 causalMicroDeltas exceeds max count: " + microDeltas.length);
        }
        final int effectiveFlags = microDeltas.length > 0
            ? (batch.flags() | HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS)
            : (batch.flags() & ~HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS);
        final int crc = computeCrc32c(payload);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(48 + payload.length + microDeltas.length * 4);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_HALO_VOXEL_BATCH);
            out.writeUTF(batch.worldId());
            out.writeLong(batch.regionId());
            out.writeInt(-1); // v1.1 sentinel
            out.writeByte(effectiveFlags & 0xFF);
            out.writeLong(batch.regionMutationSeq());
            out.writeInt(crc);
            out.writeInt(payload.length);
            out.write(payload);
            out.writeShort(microDeltas.length);
            for (final int delta : microDeltas) {
                out.writeInt(delta);
            }
        }
        return baos.toByteArray();
    }

    public static HaloVoxelBatchV11 decodeHaloVoxelBatchV11(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_HALO_VOXEL_BATCH)) {
            final String worldId = in.readUTF();
            final long regionId = in.readLong();
            final int sentinel = in.readInt();
            if (sentinel != -1) {
                throw new IOException("Expected 0x10 v1.1 sentinel -1, got " + sentinel);
            }
            if (worldId.isBlank()) {
                throw new IOException("0x10 v1.1 worldId must not be blank");
            }
            final int flags = in.readUnsignedByte();
            final long regionMutationSeq = in.readLong();
            final int expectedCrc = in.readInt();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_HALO_V11_PAYLOAD_BYTES) {
                throw new IOException("Invalid 0x10 v1.1 payloadLen: " + payloadLen);
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                throw new IOException("Truncated 0x10 v1.1 payload: expected " + payloadLen + ", got " + payload.length);
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x10 v1.1 halo batch: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            final int microDeltaCount = in.readUnsignedShort();
            if (microDeltaCount > MAX_CAUSAL_MICRO_DELTAS) {
                throw new IOException("Invalid 0x10 v1.1 microDeltaCount: " + microDeltaCount);
            }
            final int[] microDeltas = new int[microDeltaCount];
            for (int i = 0; i < microDeltaCount; i++) {
                microDeltas[i] = in.readInt();
            }
            return new HaloVoxelBatchV11(worldId, regionId, flags, regionMutationSeq, expectedCrc, payload, microDeltas);
        }
    }

    public static boolean isPlayerKinematicBatchV11(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_KINEMATICS)) {
            final int expectedCrc = in.readInt();
            final int bodyLen = in.readInt();
            if (bodyLen <= 0 || bodyLen > MAX_UDP_DATAGRAM_BYTES - 16) {
                throw new IOException("Invalid 0x1C kinematic batch length: " + bodyLen);
            }
            final byte[] bodyBytes = in.readNBytes(bodyLen);
            if (bodyBytes.length != bodyLen || computeCrc32c(bodyBytes) != expectedCrc) {
                throw new IOException("Invalid or corrupt 0x1C kinematic batch");
            }
            try (DataInputStream body = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
                body.readUTF();
                body.readUTF();
                return body.readShort() == (short) -1;
            }
        }
    }

    public static byte[] encodeQuantizedKinematicBatchV11(final QuantizedKinematicBatchV11 batch) throws IOException {
        Objects.requireNonNull(batch, "batch");
        if (batch.originShardId() == null || batch.originShardId().isBlank()
            || batch.worldId() == null || batch.worldId().isBlank()) {
            throw new IOException("0x1C v1.1 originShardId and worldId must not be blank");
        }
        if (batch.subMode() < KINEMATIC_SUBMODE_DIRECT_QUANTIZED || batch.subMode() > KINEMATIC_SUBMODE_LAN_MULTICAST) {
            throw new IOException("Invalid 0x1C v1.1 subMode: " + batch.subMode());
        }
        if (batch.identities().size() > MAX_QUANTIZED_KINEMATIC_ENTRIES
            || batch.samples().size() > MAX_QUANTIZED_KINEMATIC_ENTRIES) {
            throw new IOException("0x1C v1.1 entry count exceeds max " + MAX_QUANTIZED_KINEMATIC_ENTRIES);
        }
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(
            64 + batch.identities().size() * 36 + batch.samples().size() * QUANTIZED_KINEMATIC_ENTRY_BYTES
        );
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeUTF(batch.originShardId());
            body.writeUTF(batch.worldId());
            body.writeShort((short) -1); // 0xFFFF v1.1 sentinel
            body.writeByte(batch.subMode() & 0xFF);
            body.writeLong(batch.tickSeq());
            body.writeInt(batch.regionOriginX());
            body.writeInt(batch.regionOriginZ());
            body.writeShort(batch.identities().size());
            for (final KinematicIdentityEntry id : batch.identities()) {
                Objects.requireNonNull(id, "identity");
                Objects.requireNonNull(id.playerId(), "identity.playerId");
                final String name = id.playerName() != null ? id.playerName() : "";
                body.writeInt(id.playerSlotId());
                body.writeLong(id.playerId().getMostSignificantBits());
                body.writeLong(id.playerId().getLeastSignificantBits());
                body.writeUTF(name.length() > 32 ? name.substring(0, 32) : name);
            }
            body.writeShort(batch.samples().size());
            for (final QuantizedKinematic24B sample : batch.samples()) {
                Objects.requireNonNull(sample, "sample");
                body.writeInt(sample.playerSlotId());
                body.writeInt(sample.qx());
                body.writeInt(sample.qy());
                body.writeInt(sample.qz());
                body.writeByte(sample.yRot());
                body.writeByte(sample.xRot());
                body.writeByte(sample.yHeadRot());
                body.writeByte(sample.flags());
                body.writeShort(sample.qvx());
                body.writeShort(sample.qvz());
            }
        }
        final byte[] bodyBytes = bodyBuf.toByteArray();
        final int crc = computeCrc32c(bodyBytes);
        final ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(14 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(frameBuf)) {
            writeHeader(out, FRAME_PLAYER_KINEMATICS);
            out.writeInt(crc);
            out.writeInt(bodyBytes.length);
            out.write(bodyBytes);
        }
        return frameBuf.toByteArray();
    }

    public static QuantizedKinematicBatchV11 decodeQuantizedKinematicBatchV11(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_KINEMATICS)) {
            final int expectedCrc = in.readInt();
            final int bodyLen = in.readInt();
            if (bodyLen <= 0 || bodyLen > MAX_UDP_DATAGRAM_BYTES - 16) {
                throw new IOException("Invalid 0x1C v1.1 kinematic batch length: " + bodyLen);
            }
            final byte[] bodyBytes = in.readNBytes(bodyLen);
            if (bodyBytes.length != bodyLen) {
                throw new IOException("Truncated 0x1C v1.1 kinematic batch");
            }
            final int actualCrc = computeCrc32c(bodyBytes);
            if (actualCrc != expectedCrc) {
                throw new IOException("CRC-32C mismatch on 0x1C v1.1 kinematic batch");
            }
            try (DataInputStream body = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
                final String originShardId = body.readUTF();
                final String worldId = body.readUTF();
                final short sentinel = body.readShort();
                if (originShardId.isBlank() || worldId.isBlank() || sentinel != (short) -1) {
                    throw new IOException("Invalid 0x1C v1.1 header or sentinel: " + sentinel);
                }
                final int subMode = body.readUnsignedByte();
                if (subMode > KINEMATIC_SUBMODE_LAN_MULTICAST) {
                    throw new IOException("Invalid 0x1C v1.1 subMode: " + subMode);
                }
                final long tickSeq = body.readLong();
                final int regionOriginX = body.readInt();
                final int regionOriginZ = body.readInt();
                final int identityCount = body.readUnsignedShort();
                if (identityCount > MAX_QUANTIZED_KINEMATIC_ENTRIES) {
                    throw new IOException("Invalid 0x1C v1.1 identityCount: " + identityCount);
                }
                final List<KinematicIdentityEntry> identities = new ArrayList<>(identityCount);
                for (int i = 0; i < identityCount; i++) {
                    final int slotId = body.readInt();
                    final UUID uuid = new UUID(body.readLong(), body.readLong());
                    final String name = body.readUTF();
                    identities.add(new KinematicIdentityEntry(slotId, uuid, name));
                }
                final int sampleCount = body.readUnsignedShort();
                if (sampleCount > MAX_QUANTIZED_KINEMATIC_ENTRIES) {
                    throw new IOException("Invalid 0x1C v1.1 sampleCount: " + sampleCount);
                }
                final List<QuantizedKinematic24B> samples = new ArrayList<>(sampleCount);
                for (int i = 0; i < sampleCount; i++) {
                    samples.add(new QuantizedKinematic24B(
                        body.readInt(),
                        body.readInt(),
                        body.readInt(),
                        body.readInt(),
                        body.readByte(),
                        body.readByte(),
                        body.readByte(),
                        body.readByte(),
                        body.readShort(),
                        body.readShort()
                    ));
                }
                return new QuantizedKinematicBatchV11(
                    originShardId,
                    worldId,
                    subMode,
                    tickSeq,
                    regionOriginX,
                    regionOriginZ,
                    identities,
                    samples
                );
            }
        }
    }

    public static byte[] encodeCrowdOffloadSync(
        final CrowdOffloadSync sync,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(sync, "sync");
        validateCrowdOffloadSync(sync);
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(96 + sync.offloadShardIds().size() * 24);
        try (DataOutputStream out = new DataOutputStream(bodyBuf)) {
            out.writeUTF(sync.worldId());
            out.writeInt(sync.sectionX());
            out.writeInt(sync.sectionZ());
            out.writeUTF(sync.primaryShardId());
            out.writeLong(sync.leaseEpoch());
            out.writeInt(sync.maxPlayersPerOffload());
            out.writeLong(sync.expiresAtMillis());
            out.writeByte(sync.offloadShardIds().size());
            for (final String offloadId : sync.offloadShardIds()) {
                out.writeUTF(offloadId);
            }
            out.writeByte(sync.topologyMode());
            out.writeUTF(sync.topologyMode() == TOPOLOGY_LAN_MULTICAST ? sync.multicastGroup() : "");
            out.writeShort(sync.topologyMode() == TOPOLOGY_LAN_MULTICAST ? sync.multicastPort() : 0);
            out.writeLong(sync.timestampMillis());
        }
        return wrapAuthenticatedEnvelope(FRAME_CROWD_OFFLOAD_SYNC, bodyBuf.toByteArray(), clusterSecret);
    }

    public static CrowdOffloadSync decodeCrowdOffloadSync(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_CROWD_OFFLOAD_SYNC, clusterSecret);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final String worldId = in.readUTF();
            final int sectionX = in.readInt();
            final int sectionZ = in.readInt();
            final String primaryShardId = in.readUTF();
            final long leaseEpoch = in.readLong();
            final int maxPlayersPerOffload = in.readInt();
            final long expiresAtMillis = in.readLong();
            final int offloadCount = in.readUnsignedByte();
            if (offloadCount > MAX_CROWD_OFFLOAD_SHARDS) {
                throw new IOException("Invalid 0x1E offloadCount: " + offloadCount);
            }
            final List<String> offloadShardIds = new ArrayList<>(offloadCount);
            for (int i = 0; i < offloadCount; i++) {
                offloadShardIds.add(in.readUTF());
            }
            final int topologyMode = in.readUnsignedByte();
            final String multicastGroup = in.readUTF();
            final int multicastPort = in.readUnsignedShort();
            final long timestampMillis = in.readLong();
            final CrowdOffloadSync sync = new CrowdOffloadSync(
                worldId,
                sectionX,
                sectionZ,
                primaryShardId,
                leaseEpoch,
                maxPlayersPerOffload,
                expiresAtMillis,
                offloadShardIds,
                topologyMode,
                multicastGroup,
                multicastPort,
                timestampMillis
            );
            validateCrowdOffloadSync(sync);
            return sync;
        }
    }

    private static void validateCrowdOffloadSync(final CrowdOffloadSync sync) throws IOException {
        if (sync.worldId() == null || sync.worldId().isBlank()
            || sync.primaryShardId() == null || sync.primaryShardId().isBlank()) {
            throw new IOException("0x1E worldId and primaryShardId must not be blank");
        }
        if (sync.leaseEpoch() <= 0L) {
            throw new IOException("0x1E leaseEpoch must be > 0, got " + sync.leaseEpoch());
        }
        if (sync.maxPlayersPerOffload() <= 0) {
            throw new IOException("0x1E maxPlayersPerOffload must be > 0, got " + sync.maxPlayersPerOffload());
        }
        if (sync.offloadShardIds().size() > MAX_CROWD_OFFLOAD_SHARDS) {
            throw new IOException("0x1E offloadShardIds exceeds max " + MAX_CROWD_OFFLOAD_SHARDS);
        }
        for (final String offloadId : sync.offloadShardIds()) {
            if (offloadId == null || offloadId.isBlank() || offloadId.equals(sync.primaryShardId())) {
                throw new IOException("0x1E invalid offloadShardId: " + offloadId);
            }
        }
        if (sync.topologyMode() != TOPOLOGY_STAR_AGGREGATOR && sync.topologyMode() != TOPOLOGY_LAN_MULTICAST) {
            throw new IOException("0x1E invalid topologyMode: " + sync.topologyMode());
        }
        if (sync.topologyMode() == TOPOLOGY_LAN_MULTICAST
            && (sync.multicastGroup().isBlank() || sync.multicastPort() < 1 || sync.multicastPort() > 65_535)) {
            throw new IOException("0x1E LAN_MULTICAST requires valid multicastGroup and multicastPort");
        }
    }

    /**
     * Decoded {@code 0x23} ({@link #FRAME_WORLD_CLOCK_SYNC}) payload carrying authoritative
     * world clock and weather state from the cluster clock leader.
     */
    public record WorldClockSync(
        String leaderNodeId,
        String serverGroup,
        String worldId,
        long dayTicks,
        long gameTime,
        float rainLevel,
        float thunderLevel,
        boolean raining,
        boolean thundering,
        long timestampMillis
    ) {
        public WorldClockSync {
            serverGroup = (serverGroup == null || serverGroup.isBlank())
                ? "default"
                : serverGroup.trim().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public static byte[] encodeWorldClockSync(
        final WorldClockSync sync,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(sync, "sync");
        if (sync.leaderNodeId() == null || sync.leaderNodeId().isBlank() || sync.leaderNodeId().length() > 64) {
            throw new IOException("0x23 invalid leaderNodeId: " + sync.leaderNodeId());
        }
        if (sync.worldId() == null || sync.worldId().isBlank() || sync.worldId().length() > 128) {
            throw new IOException("0x23 invalid worldId: " + sync.worldId());
        }
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(bodyBuf)) {
            out.writeUTF(sync.leaderNodeId());
            out.writeUTF(sync.serverGroup());
            out.writeUTF(sync.worldId());
            out.writeLong(sync.dayTicks());
            out.writeLong(sync.gameTime());
            out.writeFloat(sync.rainLevel());
            out.writeFloat(sync.thunderLevel());
            out.writeBoolean(sync.raining());
            out.writeBoolean(sync.thundering());
            out.writeLong(sync.timestampMillis());
        }
        return wrapAuthenticatedEnvelope(FRAME_WORLD_CLOCK_SYNC, bodyBuf.toByteArray(), clusterSecret);
    }

    public static WorldClockSync decodeWorldClockSync(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, FRAME_WORLD_CLOCK_SYNC, clusterSecret);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final String leaderNodeId = in.readUTF();
            final String serverGroup = in.readUTF();
            final String worldId = in.readUTF();
            final long dayTicks = in.readLong();
            final long gameTime = in.readLong();
            final float rainLevel = in.readFloat();
            final float thunderLevel = in.readFloat();
            final boolean raining = in.readBoolean();
            final boolean thundering = in.readBoolean();
            final long timestampMillis = in.readLong();
            if (leaderNodeId.isBlank() || leaderNodeId.length() > 64 || worldId.isBlank() || worldId.length() > 128) {
                throw new IOException("0x23 invalid leaderNodeId or worldId");
            }
            if (!Float.isFinite(rainLevel) || !Float.isFinite(thunderLevel)) {
                throw new IOException("0x23 non-finite weather level");
            }
            return new WorldClockSync(
                leaderNodeId,
                serverGroup,
                worldId,
                dayTicks,
                gameTime,
                Math.max(0.0F, Math.min(1.0F, rainLevel)),
                Math.max(0.0F, Math.min(1.0F, thunderLevel)),
                raining,
                thundering,
                timestampMillis
            );
        }
    }

    /**
     * Verifies header, length, CRC-32C, and constant-time HMAC-SHA256 tag (fail-closed per
     * {@code S-004}) and returns the authenticated body bytes.
     */
    static byte[] unwrapAuthenticatedEnvelope(
        final byte[] frameBytes,
        final byte expectedType,
        final @Nullable String clusterSecret
    ) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, expectedType)) {
            final int expectedCrc = in.readInt();
            final byte[] receivedTag = in.readNBytes(AUTH_HMAC_TAG_BYTES);
            if (receivedTag.length != AUTH_HMAC_TAG_BYTES) {
                throw new IOException("Truncated LSHD A.1.1 HMAC tag");
            }
            final int bodyLen = in.readInt();
            if (bodyLen <= 0 || bodyLen > MAX_UDP_DATAGRAM_BYTES - 30) {
                throw new IOException("Invalid LSHD A.1.1 body length: " + bodyLen);
            }
            final byte[] bodyBytes = in.readNBytes(bodyLen);
            if (bodyBytes.length != bodyLen) {
                throw new IOException("Truncated LSHD A.1.1 body: expected " + bodyLen + ", got " + bodyBytes.length);
            }
            if (in.available() != 0) {
                throw new IOException("Unexpected trailing bytes after LSHD A.1.1 body: " + in.available());
            }
            final int actualCrc = computeCrc32c(bodyBytes);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on LSHD frame 0x" + Integer.toHexString(expectedType & 0xFF)
                        + ": expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            final byte[] header = buildHeaderBytes(expectedType);
            final byte[] expectedTag = computeTruncatedHmac(header, bodyBytes, clusterSecret);
            if (!MessageDigest.isEqual(expectedTag, receivedTag)) {
                throw new IOException(
                    "HMAC-SHA256 authentication failed on LSHD frame 0x"
                        + Integer.toHexString(expectedType & 0xFF)
                );
            }
            return bodyBytes;
        }
    }

    private static byte[] buildHeaderBytes(final byte frameType) {
        final byte[] header = new byte[6];
        header[0] = (byte) ((PEER_FRAME_MAGIC >>> 24) & 0xFF);
        header[1] = (byte) ((PEER_FRAME_MAGIC >>> 16) & 0xFF);
        header[2] = (byte) ((PEER_FRAME_MAGIC >>> 8) & 0xFF);
        header[3] = (byte) (PEER_FRAME_MAGIC & 0xFF);
        header[4] = PEER_FRAME_VERSION;
        header[5] = frameType;
        return header;
    }

    private static byte[] computeTruncatedHmac(
        final byte[] header,
        final byte[] bodyBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        if (clusterSecret == null || clusterSecret.isEmpty()) {
            return new byte[AUTH_HMAC_TAG_BYTES];
        }
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clusterSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(header);
            mac.update(bodyBytes);
            final byte[] full = mac.doFinal();
            return Arrays.copyOf(full, AUTH_HMAC_TAG_BYTES);
        } catch (final GeneralSecurityException ex) {
            throw new IOException("Failed to compute LSHD HMAC-SHA256 tag", ex);
        }
    }

    private static void writeHeader(final DataOutputStream out, final byte frameType) throws IOException {
        out.writeInt(PEER_FRAME_MAGIC);
        out.writeByte(PEER_FRAME_VERSION);
        out.writeByte(frameType);
    }

    private static DataInputStream openValidatedStream(final byte[] frameBytes, final byte expectedType) throws IOException {
        final byte actualType = peekFrameType(frameBytes);
        if (actualType != expectedType) {
            throw new IOException(
                "Unexpected LSHD frame type: expected 0x" + Integer.toHexString(expectedType & 0xFF)
                    + ", got 0x" + Integer.toHexString(actualType & 0xFF)
            );
        }
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(frameBytes, 6, frameBytes.length - 6));
        return in;
    }

    private static InetSocketAddress parseEndpoint(final String hostPort) throws IOException {
        final int sep = hostPort.lastIndexOf(':');
        if (sep <= 0 || sep >= hostPort.length() - 1) {
            throw new IOException("Invalid shard peer endpoint (expected host:port): " + hostPort);
        }
        final String host = hostPort.substring(0, sep).trim();
        final int port;
        try {
            port = Integer.parseInt(hostPort.substring(sep + 1).trim());
        } catch (final NumberFormatException ex) {
            throw new IOException("Invalid shard peer port in endpoint: " + hostPort, ex);
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Shard peer port out of range [1, 65535]: " + port);
        }
        return new InetSocketAddress(host, port);
    }
}
