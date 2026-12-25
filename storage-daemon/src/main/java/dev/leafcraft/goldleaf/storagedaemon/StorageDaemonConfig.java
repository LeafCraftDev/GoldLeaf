package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.PitrConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Zero-dependency TOML loader and fail-closed validator for {@code storage-daemon.toml} covering
 * {@code [daemon]}, {@code [wal]}, {@code [raid]}, {@code [peers]}, {@code [history.snapshots]}
 * ({@code goldleaf-ADR-054} §7.2), and {@code [history.actions]} ({@code goldleaf-ADR-055} §5.2).
 *
 * <p>Enforces every locked bound fail-closed ({@code S-004}), including the {@code ADR-043}
 * {@code E3-A} {@code flush-batch-kb >= 256} OS write-amplification guard and unpreallocated WAL
 * defaults.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-004
 */
public record StorageDaemonConfig(
    DaemonSection daemon,
    WalSection wal,
    RaidSection raid,
    PeersSection peers,
    SnapshotsSection snapshots,
    ActionsSection actions,
    ClipsSection clips
) {

    public StorageDaemonConfig {
        Objects.requireNonNull(daemon, "daemon");
        Objects.requireNonNull(wal, "wal");
        Objects.requireNonNull(raid, "raid");
        Objects.requireNonNull(peers, "peers");
        Objects.requireNonNull(snapshots, "snapshots");
        Objects.requireNonNull(actions, "actions");
        clips = clips == null ? ClipsSection.defaults() : clips;
    }

    /** Backward-compatible constructor defaulting {@code [history.clips]} disabled. */
    public StorageDaemonConfig(
        final DaemonSection daemon,
        final WalSection wal,
        final RaidSection raid,
        final PeersSection peers,
        final SnapshotsSection snapshots,
        final ActionsSection actions
    ) {
        this(daemon, wal, raid, peers, snapshots, actions, ClipsSection.defaults());
    }

    /** {@code [history.clips]} section settings ({@code goldleaf-ADR-057} §3, {@code LCTK-03}, {@code LCTK-05}). */
    public record ClipsSection(
        boolean enabled,
        String archiveRoot,
        int maxArchiveGb,
        int maxWriteMbps,
        int flushBatchKb,
        int retentionDays,
        int pinnedRetentionDays
    ) {
        public ClipsSection {
            if (archiveRoot == null || archiveRoot.isBlank()) {
                throw new IllegalArgumentException("history.clips.archive-root must be non-blank");
            }
            if (maxArchiveGb < 1) {
                throw new IllegalArgumentException("history.clips.max-archive-gb must be >= 1, got: " + maxArchiveGb);
            }
            if (maxWriteMbps < 1) {
                throw new IllegalArgumentException("history.clips.max-write-mbps must be >= 1, got: " + maxWriteMbps);
            }
            if (flushBatchKb < 256 || flushBatchKb > 8192) {
                throw new IllegalArgumentException(
                    "history.clips.flush-batch-kb must be in [256, 8192] (ADR-043 E3-A WAF guard), got: " + flushBatchKb
                );
            }
            if (retentionDays < 1 || retentionDays > 365) {
                throw new IllegalArgumentException("history.clips.retention-days must be in [1, 365], got: " + retentionDays);
            }
            if (pinnedRetentionDays < 1 || pinnedRetentionDays > 3650) {
                throw new IllegalArgumentException(
                    "history.clips.pinned-retention-days must be in [1, 3650], got: " + pinnedRetentionDays
                );
            }
        }

        public static ClipsSection defaults() {
            return new ClipsSection(false, "history/clips", 16, 8, 1024, 7, 90);
        }

        public long maxArchiveBytes() {
            return (long) this.maxArchiveGb * 1024L * 1024L * 1024L;
        }
    }

    /** {@code [daemon]} section settings ({@code goldleaf-ADR-043} §5). */
    public record DaemonSection(
        String nodeId,
        String localeGroup,
        String clusterSecretEnv,
        String clusterSecret,
        String bindHost,
        int storagePort,
        String localIpcSocket,
        String storageRoot,
        String offlineRegionPolicy,
        long clockSkewMaxMs
    ) {
        public DaemonSection {
            if (nodeId == null || nodeId.isBlank() || nodeId.length() > 64) {
                throw new IllegalArgumentException("daemon.node-id must be 1..64 non-blank chars");
            }
            localeGroup = localeGroup == null || localeGroup.isBlank() ? "default" : localeGroup.trim();
            clusterSecretEnv = clusterSecretEnv == null ? "GOLDLEAF_CLUSTER_SECRET" : clusterSecretEnv.trim();
            if (clusterSecret == null || clusterSecret.isBlank()) {
                throw new IllegalArgumentException(
                    "daemon cluster secret must be non-blank (set cluster-secret or env " + clusterSecretEnv + ", S-004)"
                );
            }
            bindHost = bindHost == null || bindHost.isBlank() ? "127.0.0.1" : bindHost.trim();
            if (storagePort < 1024 || storagePort > 65535) {
                throw new IllegalArgumentException("daemon.storage-port must be in [1024, 65535], got: " + storagePort);
            }
            if (localIpcSocket == null || localIpcSocket.isBlank()) {
                throw new IllegalArgumentException("daemon.local-ipc-socket must be non-blank");
            }
            if (storageRoot == null || storageRoot.isBlank()) {
                throw new IllegalArgumentException("daemon.storage-root must be non-blank");
            }
            offlineRegionPolicy = normalizeOfflinePolicy(offlineRegionPolicy);
            if (clockSkewMaxMs < 1_000L || clockSkewMaxMs > 300_000L) {
                throw new IllegalArgumentException("daemon.clock-skew-max-ms must be in [1000, 300000]");
            }
        }
    }

    /** {@code [wal]} section settings ({@code goldleaf-ADR-043} §5, {@code STORAGE-04}, {@code STORAGE-05}). */
    public record WalSection(
        int segmentMaxMb,
        boolean preallocateSegments,
        int flushBatchKb,
        int replicaSyncIntervalSec,
        double compactRegionMb,
        boolean deduplicateOnCompact,
        int maxRetainedSegments
    ) {
        public WalSection {
            if (segmentMaxMb < 1 || segmentMaxMb > 1024) {
                throw new IllegalArgumentException("wal.segment-max-mb must be in [1, 1024], got: " + segmentMaxMb);
            }
            if (flushBatchKb < 256 || flushBatchKb > 8192) {
                throw new IllegalArgumentException(
                    "wal.flush-batch-kb must be in [256, 8192] (ADR-043 E3-A WAF guard), got: " + flushBatchKb
                );
            }
            if (replicaSyncIntervalSec < 1 || replicaSyncIntervalSec > 600) {
                throw new IllegalArgumentException(
                    "wal.replica-sync-interval-sec must be in [1, 600], got: " + replicaSyncIntervalSec
                );
            }
            if (Double.isNaN(compactRegionMb) || compactRegionMb < 1.0D || compactRegionMb > 512.0D) {
                throw new IllegalArgumentException("wal.compact-region-mb must be in [1.0, 512.0], got: " + compactRegionMb);
            }
            if (maxRetainedSegments < 1 || maxRetainedSegments > 64) {
                throw new IllegalArgumentException(
                    "wal.max-retained-segments must be in [1, 64], got: " + maxRetainedSegments
                );
            }
        }

        public long segmentMaxBytes() {
            return (long) this.segmentMaxMb * 1024L * 1024L;
        }

        public long flushBatchBytes() {
            return (long) this.flushBatchKb * 1024L;
        }
    }

    /** {@code [raid]} section settings ({@code goldleaf-ADR-043} §5, {@code STORAGE-06}, {@code goldleaf-ADR-059} {@code BAL-07}). */
    public record RaidSection(
        String mode,
        int replicationFactor,
        int ecDataShards,
        int ecParityShards,
        int replicaWriteMaxMbps,
        int storageHeartbeatIntervalMs,
        int storageSuspectTimeoutMs,
        int storageHealGraceSec,
        boolean storageRebalanceEnabled,
        double storageRebalanceSkewThreshold,
        int storageRebalanceHoldSec,
        int storageRebalanceMaxMbps
    ) {
        /** Backward-compatible 8-arg constructor defaulting opt-in skew rebalancing off. */
        public RaidSection(
            final String mode,
            final int replicationFactor,
            final int ecDataShards,
            final int ecParityShards,
            final int replicaWriteMaxMbps,
            final int storageHeartbeatIntervalMs,
            final int storageSuspectTimeoutMs,
            final int storageHealGraceSec
        ) {
            this(
                mode,
                replicationFactor,
                ecDataShards,
                ecParityShards,
                replicaWriteMaxMbps,
                storageHeartbeatIntervalMs,
                storageSuspectTimeoutMs,
                storageHealGraceSec,
                false,
                0.15D,
                300,
                Math.max(1, replicaWriteMaxMbps / 2)
            );
        }

        public RaidSection {
            final String norm = mode == null ? "raid1" : mode.trim().toLowerCase(Locale.ROOT);
            if (!"raid1".equals(norm) && !"erasure".equals(norm) && !"hybrid".equals(norm)) {
                throw new IllegalArgumentException("raid.mode must be raid1 | erasure | hybrid, got: " + mode);
            }
            mode = norm;
            if (replicationFactor < 1 || replicationFactor > 8) {
                throw new IllegalArgumentException("raid.replication-factor must be in [1, 8]");
            }
            if (ecDataShards < 1 || ecParityShards < 1) {
                throw new IllegalArgumentException("raid.ec-data-shards and ec-parity-shards must be >= 1");
            }
            if (replicaWriteMaxMbps < 1 || replicaWriteMaxMbps > 2048) {
                throw new IllegalArgumentException("raid.replica-write-max-mbps must be in [1, 2048]");
            }
            if (storageHeartbeatIntervalMs < 500 || storageHeartbeatIntervalMs > 60_000) {
                throw new IllegalArgumentException("raid.storage-heartbeat-interval-ms must be in [500, 60000]");
            }
            if (storageSuspectTimeoutMs < 2 * storageHeartbeatIntervalMs) {
                throw new IllegalArgumentException(
                    "raid.storage-suspect-timeout-ms must be >= 2 * storage-heartbeat-interval-ms"
                );
            }
            if (storageHealGraceSec < 60) {
                throw new IllegalArgumentException("raid.storage-heal-grace-sec must be >= 60");
            }
            if (!Double.isFinite(storageRebalanceSkewThreshold)
                || storageRebalanceSkewThreshold < 0.05D
                || storageRebalanceSkewThreshold > 0.50D) {
                throw new IllegalArgumentException(
                    "raid.storage-rebalance-skew-threshold must be in [0.05, 0.50], got: " + storageRebalanceSkewThreshold
                );
            }
            if (storageRebalanceHoldSec < 60) {
                throw new IllegalArgumentException("raid.storage-rebalance-hold-sec must be >= 60, got: " + storageRebalanceHoldSec);
            }
            if (storageRebalanceMaxMbps < 1 || storageRebalanceMaxMbps > Math.max(1, replicaWriteMaxMbps / 2)) {
                throw new IllegalArgumentException(
                    "raid.storage-rebalance-max-mbps (" + storageRebalanceMaxMbps
                        + ") must be in [1, " + Math.max(1, replicaWriteMaxMbps / 2) + "] (<= 50% of replica-write-max-mbps, BAL-07, S-004)"
                );
            }
        }
    }

    /** {@code [peers]} section settings ({@code goldleaf-ADR-043} §5). */
    public record PeersSection(Map<String, String> staticPeers, List<String> quicksilverSeeds) {
        public PeersSection {
            staticPeers = staticPeers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(staticPeers));
            quicksilverSeeds = quicksilverSeeds == null ? List.of() : List.copyOf(quicksilverSeeds);
        }
    }

    /** {@code [history.snapshots]} section settings ({@code goldleaf-ADR-054} §7.2). */
    public record SnapshotsSection(
        boolean enabled,
        String archiveRoot,
        int hotEpochIntervalSeconds,
        int hotRetentionHours,
        int warmEpochIntervalMinutes,
        int warmRetentionDays,
        int coldRetentionDays,
        int maxArchiveGb,
        int maxWriteMbps,
        int flushBatchKb,
        int segmentMaxMb,
        double compactDeadRatio,
        boolean includePlayerdata,
        boolean coldErasureExport
    ) {
        public SnapshotsSection {
            if (archiveRoot == null || archiveRoot.isBlank()) {
                throw new IllegalArgumentException("history.snapshots.archive-root must be non-blank");
            }
            // Delegate exact bound validation to anvil-api PitrConfig (S-004).
            new PitrConfig(
                hotEpochIntervalSeconds,
                hotRetentionHours,
                warmEpochIntervalMinutes,
                warmRetentionDays,
                coldRetentionDays,
                maxArchiveGb,
                maxWriteMbps,
                flushBatchKb,
                segmentMaxMb,
                compactDeadRatio,
                ContainerPolicy.QUARANTINE_DIFF
            );
        }

        public PitrConfig toPitrConfig() {
            return new PitrConfig(
                this.hotEpochIntervalSeconds,
                this.hotRetentionHours,
                this.warmEpochIntervalMinutes,
                this.warmRetentionDays,
                this.coldRetentionDays,
                this.maxArchiveGb,
                this.maxWriteMbps,
                this.flushBatchKb,
                this.segmentMaxMb,
                this.compactDeadRatio,
                ContainerPolicy.QUARANTINE_DIFF
            );
        }

        public Path resolveArchiveDir(final Path storageRootPath) {
            return storageRootPath.resolve(this.archiveRoot).normalize();
        }
    }

    /** {@code [history.actions]} section settings ({@code goldleaf-ADR-055} §5.2). */
    public record ActionsSection(
        boolean enabled,
        String archiveRoot,
        CaptureMode captureMode,
        boolean linkSnapshots,
        int epochIntervalSeconds,
        int retentionDays,
        int maxArchiveGb,
        int maxWriteMbps,
        int flushBatchKb,
        SidecarMode sidecarMode,
        int sidecarHotEpochs
    ) {
        public ActionsSection {
            if (archiveRoot == null || archiveRoot.isBlank()) {
                throw new IllegalArgumentException("history.actions.archive-root must be non-blank");
            }
            Objects.requireNonNull(captureMode, "captureMode");
            Objects.requireNonNull(sidecarMode, "sidecarMode");
            if (epochIntervalSeconds < 60 || epochIntervalSeconds > 900) {
                throw new IllegalArgumentException(
                    "history.actions.epoch-interval-seconds must be in [60, 900], got: " + epochIntervalSeconds
                );
            }
            if (retentionDays < 1 || retentionDays > 365) {
                throw new IllegalArgumentException(
                    "history.actions.retention-days must be in [1, 365], got: " + retentionDays
                );
            }
            if (maxArchiveGb < 1 || maxArchiveGb > 4096) {
                throw new IllegalArgumentException("history.actions.max-archive-gb must be in [1, 4096]");
            }
            if (maxWriteMbps < 1 || maxWriteMbps > 512) {
                throw new IllegalArgumentException("history.actions.max-write-mbps must be in [1, 512]");
            }
            if (flushBatchKb < 256 || flushBatchKb > 8192) {
                throw new IllegalArgumentException(
                    "history.actions.flush-batch-kb must be in [256, 8192] (ADR-043 E3-A WAF guard)"
                );
            }
            if (sidecarHotEpochs < 1 || sidecarHotEpochs > 288) {
                throw new IllegalArgumentException("history.actions.sidecar-hot-epochs must be in [1, 288]");
            }
        }

        public AuditConfig toAuditConfig() {
            return new AuditConfig(
                this.captureMode,
                this.linkSnapshots,
                4096,
                this.flushBatchKb,
                this.retentionDays,
                this.sidecarMode,
                ConflictPolicy.PRESERVE_NEWER,
                false
            );
        }

        public Path resolveArchiveDir(final Path storageRootPath) {
            return storageRootPath.resolve(this.archiveRoot).normalize();
        }
    }

    /** Creates a valid default configuration anchored at {@code storageRoot} for tests and defaults. */
    public static StorageDaemonConfig defaults(
        final String nodeId,
        final String clusterSecret,
        final Path storageRoot
    ) {
        return new StorageDaemonConfig(
            new DaemonSection(
                nodeId,
                "default",
                "GOLDLEAF_CLUSTER_SECRET",
                clusterSecret,
                "127.0.0.1",
                25586,
                storageRoot.resolve(".goldleaf-storage.sock").toString(),
                storageRoot.toString(),
                "reject",
                30_000L
            ),
            new WalSection(64, false, 1024, 30, 4.0D, true, 4),
            new RaidSection("raid1", 2, 2, 1, 16, 5000, 30000, 600),
            new PeersSection(Map.of(), List.of()),
            new SnapshotsSection(false, "history/snapshots", 300, 24, 60, 14, 30, 64, 16, 1024, 128, 0.40D, true, false),
            new ActionsSection(false, "history/actions", CaptureMode.STRICT, true, 300, 30, 64, 16, 1024, SidecarMode.BLOOM_4B, 24)
        );
    }

    /** Loads and validates {@code storage-daemon.toml} using {@link System#getenv(String)}. */
    public static StorageDaemonConfig load(final Path tomlPath) throws IOException {
        return load(tomlPath, System::getenv);
    }

    /** Loads and validates {@code storage-daemon.toml} with an injectable environment lookup. */
    public static StorageDaemonConfig load(
        final Path tomlPath,
        final Function<String, @Nullable String> envLookup
    ) throws IOException {
        Objects.requireNonNull(tomlPath, "tomlPath");
        Objects.requireNonNull(envLookup, "envLookup");
        final String raw = Files.readString(tomlPath, StandardCharsets.UTF_8);
        return parse(raw, envLookup);
    }

    /** Parses and validates TOML content fail-closed ({@code S-004}). */
    public static StorageDaemonConfig parse(
        final String tomlContent,
        final Function<String, @Nullable String> envLookup
    ) {
        Objects.requireNonNull(tomlContent, "tomlContent");
        Objects.requireNonNull(envLookup, "envLookup");

        final Map<String, Map<String, Object>> sections = parseToml(tomlContent);
        final Map<String, Object> daemonMap = sections.getOrDefault("daemon", Map.of());
        final Map<String, Object> walMap = sections.getOrDefault("wal", Map.of());
        final Map<String, Object> raidMap = sections.getOrDefault("raid", Map.of());
        final Map<String, Object> peersMap = sections.getOrDefault("peers", Map.of());
        final Map<String, Object> snapMap = sections.getOrDefault("history.snapshots", Map.of());
        final Map<String, Object> actMap = sections.getOrDefault("history.actions", Map.of());
        final Map<String, Object> clipsMap = sections.getOrDefault("history.clips", Map.of());

        final String secretEnv = str(daemonMap, "cluster-secret-env", "GOLDLEAF_CLUSTER_SECRET");
        final String inlineSecret = str(daemonMap, "cluster-secret", "");
        final String resolvedSecret = !inlineSecret.isBlank()
            ? inlineSecret
            : Objects.requireNonNullElse(envLookup.apply(secretEnv), "");

        final DaemonSection daemon = new DaemonSection(
            str(daemonMap, "node-id", "shard-1"),
            str(daemonMap, "locale-group", "default"),
            secretEnv,
            resolvedSecret,
            str(daemonMap, "bind-host", "0.0.0.0"),
            intVal(daemonMap, "storage-port", 25586),
            str(daemonMap, "local-ipc-socket", ".goldleaf-storage.sock"),
            str(daemonMap, "storage-root", "storage-daemon-data"),
            str(daemonMap, "offline-region-policy", "reject"),
            longVal(daemonMap, "clock-skew-max-ms", 30_000L)
        );

        final WalSection wal = new WalSection(
            intVal(walMap, "segment-max-mb", 64),
            boolVal(walMap, "preallocate-segments", false),
            intVal(walMap, "flush-batch-kb", 1024),
            intVal(walMap, "replica-sync-interval-sec", 30),
            doubleVal(walMap, "compact-region-mb", 4.0D),
            boolVal(walMap, "deduplicate-on-compact", true),
            intVal(walMap, "max-retained-segments", 4)
        );

        final int replicaMaxMbps = intVal(raidMap, "replica-write-max-mbps", 16);
        final RaidSection raid = new RaidSection(
            str(raidMap, "mode", "raid1"),
            intVal(raidMap, "replication-factor", 2),
            intVal(raidMap, "ec-data-shards", 2),
            intVal(raidMap, "ec-parity-shards", 1),
            replicaMaxMbps,
            intVal(raidMap, "storage-heartbeat-interval-ms", 5000),
            intVal(raidMap, "storage-suspect-timeout-ms", 30000),
            intVal(raidMap, "storage-heal-grace-sec", 600),
            boolVal(raidMap, "storage-rebalance-enabled", false),
            doubleVal(raidMap, "storage-rebalance-skew-threshold", 0.15D),
            intVal(raidMap, "storage-rebalance-hold-sec", 300),
            intVal(raidMap, "storage-rebalance-max-mbps", Math.max(1, replicaMaxMbps / 2))
        );

        final Map<String, String> staticPeers = new LinkedHashMap<>();
        List<String> seeds = List.of();
        for (final Map.Entry<String, Object> entry : peersMap.entrySet()) {
            if ("quicksilver-seeds".equals(entry.getKey())) {
                seeds = strList(entry.getValue());
            } else if (entry.getValue() instanceof String s) {
                staticPeers.put(entry.getKey(), s);
            }
        }
        final PeersSection peers = new PeersSection(staticPeers, seeds);

        final SnapshotsSection snapshots = new SnapshotsSection(
            boolVal(snapMap, "enabled", false),
            str(snapMap, "archive-root", "history/snapshots"),
            intVal(snapMap, "hot-epoch-interval-seconds", 300),
            intVal(snapMap, "hot-retention-hours", 24),
            intVal(snapMap, "warm-epoch-interval-minutes", 60),
            intVal(snapMap, "warm-retention-days", 14),
            intVal(snapMap, "cold-retention-days", 30),
            intVal(snapMap, "max-archive-gb", 64),
            intVal(snapMap, "max-write-mbps", 16),
            intVal(snapMap, "flush-batch-kb", 1024),
            intVal(snapMap, "segment-max-mb", 128),
            doubleVal(snapMap, "compact-dead-ratio", 0.40D),
            boolVal(snapMap, "include-playerdata", true),
            boolVal(snapMap, "cold-erasure-export", false)
        );

        final ActionsSection actions = new ActionsSection(
            boolVal(actMap, "enabled", false),
            str(actMap, "archive-root", "history/actions"),
            parseCaptureMode(str(actMap, "capture-mode", "strict")),
            boolVal(actMap, "link-snapshots", true),
            intVal(actMap, "epoch-interval-seconds", 300),
            intVal(actMap, "retention-days", 30),
            intVal(actMap, "max-archive-gb", 64),
            intVal(actMap, "max-write-mbps", 16),
            intVal(actMap, "flush-batch-kb", 1024),
            parseSidecarMode(str(actMap, "sidecar-mode", "bloom-full")),
            intVal(actMap, "sidecar-hot-epochs", 24)
        );

        final ClipsSection clips = new ClipsSection(
            boolVal(clipsMap, "enabled", false),
            str(clipsMap, "archive-root", "history/clips"),
            intVal(clipsMap, "max-archive-gb", 16),
            intVal(clipsMap, "max-write-mbps", 8),
            intVal(clipsMap, "flush-batch-kb", 1024),
            intVal(clipsMap, "retention-days", 7),
            intVal(clipsMap, "pinned-retention-days", 90)
        );

        return new StorageDaemonConfig(daemon, wal, raid, peers, snapshots, actions, clips);
    }

    public Path resolvedStorageRoot() {
        return Path.of(this.daemon.storageRoot()).toAbsolutePath().normalize();
    }

    public Path resolvedIpcSocketPath() {
        final Path sock = Path.of(this.daemon.localIpcSocket());
        if (sock.isAbsolute()) {
            return sock.normalize();
        }
        return resolvedStorageRoot().resolve(sock).normalize();
    }

    public static CaptureMode parseCaptureMode(final String raw) {
        final String norm = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "strict" -> CaptureMode.STRICT;
            case "coalesced" -> CaptureMode.COALESCED;
            default -> throw new IllegalArgumentException(
                "history.actions.capture-mode must be strict | coalesced, got: " + raw
            );
        };
    }

    public static SidecarMode parseSidecarMode(final String raw) {
        final String norm = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "none" -> SidecarMode.NONE;
            case "bloom-full", "bloom-hot", "bloom4" -> SidecarMode.BLOOM_4B;
            case "bloom6" -> SidecarMode.BLOOM_6B;
            case "bloom10" -> SidecarMode.BLOOM_10B;
            case "exact-full", "exact" -> SidecarMode.EXACT_HASH;
            default -> throw new IllegalArgumentException(
                "history.actions.sidecar-mode must be none | bloom-hot | bloom-full | exact-full, got: " + raw
            );
        };
    }

    private static String normalizeOfflinePolicy(final @Nullable String raw) {
        final String norm = raw == null ? "reject" : raw.trim().toLowerCase(Locale.ROOT);
        if (!"reject".equals(norm)
            && !"acquire-temp-lease".equals(norm)
            && !"storage-daemon-offline-patch".equals(norm)) {
            throw new IllegalArgumentException(
                "daemon.offline-region-policy must be reject | acquire-temp-lease | storage-daemon-offline-patch, got: "
                    + raw
            );
        }
        return norm;
    }

    private static Map<String, Map<String, Object>> parseToml(final String content) {
        final Map<String, Map<String, Object>> sections = new LinkedHashMap<>();
        String currentSection = "";
        final String[] lines = content.split("\r?\n");
        for (int idx = 0; idx < lines.length; idx++) {
            final String stripped = stripInlineComment(lines[idx]).trim();
            if (stripped.isEmpty()) {
                continue;
            }
            if (stripped.startsWith("[") && stripped.endsWith("]")) {
                currentSection = stripped.substring(1, stripped.length() - 1).trim();
                if (currentSection.isEmpty()) {
                    throw new IllegalArgumentException("Empty TOML section header at line " + (idx + 1));
                }
                sections.computeIfAbsent(currentSection, ignored -> new LinkedHashMap<>());
                continue;
            }
            final int eq = stripped.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Malformed TOML assignment at line " + (idx + 1) + ": " + stripped);
            }
            final String key = stripped.substring(0, eq).trim();
            final String valStr = stripped.substring(eq + 1).trim();
            sections.computeIfAbsent(currentSection, ignored -> new LinkedHashMap<>())
                .put(key, parseTomlValue(valStr, idx + 1));
        }
        return sections;
    }

    private static String stripInlineComment(final String line) {
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inQuotes) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == '#' && !inQuotes) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static Object parseTomlValue(final String raw, final int lineNo) {
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
            return raw.substring(1, raw.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        if (raw.startsWith("[") && raw.endsWith("]")) {
            final String inner = raw.substring(1, raw.length() - 1).trim();
            if (inner.isEmpty()) {
                return List.of();
            }
            final List<String> items = new ArrayList<>();
            for (final String part : inner.split(",")) {
                final String p = part.trim();
                if (p.startsWith("\"") && p.endsWith("\"") && p.length() >= 2) {
                    items.add(p.substring(1, p.length() - 1));
                } else if (!p.isEmpty()) {
                    items.add(p);
                }
            }
            return items;
        }
        if ("true".equalsIgnoreCase(raw)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(raw)) {
            return Boolean.FALSE;
        }
        final String cleanNum = raw.replace("_", "");
        try {
            if (cleanNum.indexOf('.') >= 0) {
                return Double.parseDouble(cleanNum);
            }
            return Long.parseLong(cleanNum);
        } catch (final NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid TOML value at line " + lineNo + ": " + raw, ex);
        }
    }

    private static String str(final Map<String, Object> map, final String key, final String def) {
        final Object v = map.get(key);
        return v == null ? def : String.valueOf(v);
    }

    private static int intVal(final Map<String, Object> map, final String key, final int def) {
        final Object v = map.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(v));
    }

    private static long longVal(final Map<String, Object> map, final String key, final long def) {
        final Object v = map.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(v));
    }

    private static double doubleVal(final Map<String, Object> map, final String key, final double def) {
        final Object v = map.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return Double.parseDouble(String.valueOf(v));
    }

    private static boolean boolVal(final Map<String, Object> map, final String key, final boolean def) {
        final Object v = map.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(final Object val) {
        if (val instanceof List<?> list) {
            final List<String> out = new ArrayList<>(list.size());
            for (final Object o : list) {
                out.add(String.valueOf(o));
            }
            return out;
        }
        return List.of(String.valueOf(val));
    }
}
