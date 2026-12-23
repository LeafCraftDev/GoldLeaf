package dev.leafcraft.goldleaf.config;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Comment;
import org.spongepowered.configurate.objectmapping.meta.Setting;
import org.spongepowered.configurate.yaml.NodeStyle;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

/**
 * Global configuration loader and holder for {@code config/goldleaf.yml}.
 * Fails closed on malformed YAML or I/O faults rather than silently discarding errors.
 */
@ConfigSerializable
public final class GoldLeafConfig {

    public static final String FILE_NAME = "goldleaf.yml";
    public static final String SHARDING_FILE_NAME = "goldleaf-sharding.yml";
    public static final String HISTORY_FILE_NAME = "goldleaf-history.yml";
    public static final int CURRENT_VERSION = 1;

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final String HEADER = """
        GoldLeaf global configuration.
        GoldLeaf preserves vanilla redstone and technical farm mechanics by default.
        Only core operator settings are written here; internal engine defaults remain automatic
        unless explicitly overridden. Cluster settings live in goldleaf-sharding.yml when sharding.enabled is true,
        and history retention/policy settings live in goldleaf-history.yml.""";
    private static final String SHARDING_HEADER = """
        GoldLeaf multi-node sharding configuration (goldleaf-ADR-001 Stage 4, ADR-034, ADR-036).
        Enable or disable sharding via sharding.enabled in goldleaf.yml.""";
    private static final String HISTORY_HEADER = """
        GoldLeaf 4D snapshot (goldleaf-ADR-054) and causal action audit (goldleaf-ADR-055) configuration.
        4D snapshots are always active as part of GoldLeaf's storage layer (standalone or storage-daemon);
        enable or disable causal action audit via history.actions.enabled in goldleaf.yml.""";
    private static final java.util.Set<java.util.List<String>> CURATED_YAML_PATHS = java.util.Set.of(
        java.util.List.of("config-version"),
        java.util.List.of("storage", "format"),
        java.util.List.of("storage", "auto-migrate-mca"),
        java.util.List.of("storage", "skip-save-unmodified-cold-chunks"),
        java.util.List.of("threading", "auto-tune-workstation"),
        java.util.List.of("threading", "max-auto-threads"),
        java.util.List.of("threading", "dynamic-simulation-distance-enabled"),
        java.util.List.of("worldgen", "opencl-gpu-enabled"),
        java.util.List.of("worldgen", "parity-mode"),
        java.util.List.of("worldgen", "secure-seed", "enabled"),
        java.util.List.of("entities", "protect-mob-farms"),
        java.util.List.of("entities", "throttle-distant-ai-under-load"),
        java.util.List.of("entities", "fast-pathfinding"),
        java.util.List.of("network", "lca-net-v1-enabled"),
        java.util.List.of("anti-exploit", "chunk-gen-backpressure-enabled"),
        java.util.List.of("anti-exploit", "packet-hardening-enabled"),
        java.util.List.of("protocols", "servux-enabled"),
        java.util.List.of("protocols", "syncmatica-enabled"),
        java.util.List.of("protocols", "jade-enabled"),
        java.util.List.of("protocols", "appleskin-enabled"),
        java.util.List.of("protocols", "map-world-id-enabled"),
        java.util.List.of("lod", "enabled"),
        java.util.List.of("bots", "enabled"),
        java.util.List.of("security", "disable-chat-signing"),
        java.util.List.of("sharding", "enabled"),
        java.util.List.of("history", "actions", "enabled")
    );

    private static volatile GoldLeafConfig instance = defaults();

    @Setting("config-version")
    @Comment("Internal configuration schema version. Do not modify manually.")
    public int configVersion = CURRENT_VERSION;

    @Setting("threading")
    @Comment("Mechanics-neutral Folia region tick-thread auto-tuning settings.")
    public Threading threading = new Threading();

    @Setting("diagnostics")
    @Comment("Startup diagnostics and hardware-envelope logging.")
    public Diagnostics diagnostics = new Diagnostics();

    @Setting("storage")
    @Comment("Region disk storage format selection and codec settings.")
    public Storage storage = new Storage();

    @Setting("network")
    @Comment("LCA_NET_V1 negotiated chunk streaming and LeafShard RPC settings.")
    public Network network = new Network();

    @Setting("worldgen")
    @Comment("Worldgen acceleration SPI, section-batched doFill, wave coalescer, and worker pacing.")
    public Worldgen worldgen = new Worldgen();

    @Setting("entities")
    @Comment("Entity simulation acceleration, fast pathfinding, and overload protection settings.")
    public Entities entities = new Entities();

    @Setting("protocols")
    @Comment("Opt-in region-safe technical client protocol SPI settings (all protocols default false).")
    public Protocols protocols = new Protocols();

    @Setting("lod")
    @Comment("Opt-in direct .lca LOD supply pipeline (goldleaf:lod_v1) for Voxy and Distant Horizons\n"
        + "companion clients (default false).")
    public Lod lod = new Lod();

    @Setting("anti-exploit")
    @Comment("Adaptive per-player chunk-gen backpressure and decode-time packet/NBT hardening.")
    public AntiExploit antiExploit = new AntiExploit();

    @Setting("bots")
    @Comment("Opt-in region-safe fake player / bot SPI guardrails (default false).")
    public Bots bots = new Bots();

    @Setting("security")
    @Comment("Opt-in chat-signing disable and security settings (default false).")
    public Security security = new Security();

    @Setting("compute")
    @Comment("Public ComputeService off-tick GPU/CPU compute SPI settings.")
    public Compute compute = new Compute();

    @Setting("native-accel")
    @Comment("Native C11/SIMD accelerator settings via JDK 25 FFM.")
    public NativeAccel nativeAccel = new NativeAccel();

    @Setting("sharding")
    @Comment("Native multi-node Folia region sharding engine settings (opt-in, default false).")
    public Sharding sharding = new Sharding();

    @Setting("history")
    @Comment("Built-in 4D spatiotemporal snapshots (always active) and Causal Action DAG action history\n"
        + "(history.actions.enabled defaults true).")
    public History history = new History();

    @Setting("telemetry")
    @Comment("Opt-in generalized off-heap kinematic telemetry, combat rewind, and local voxel-delta SPI\n"
        + "settings (default false).")
    public Telemetry telemetry = new Telemetry();

    @ConfigSerializable
    public static final class Telemetry {

        @Setting("kinematics")
        @Comment("Off-heap kinematic flight-recorder ring, hitbox rewind, and clip-trigger settings.")
        public Kinematics kinematics = new Kinematics();

        @ConfigSerializable
        public static final class Kinematics {

            @Setting("enabled")
            @Comment("Opt-in default-off toggle; when false or unsubscribed, hooks execute a single volatile read\n"
                + "(~0 ns).")
            public boolean enabled = false;

            @Setting("ring-slots")
            @Comment("Power-of-two per-actor kinematic ring capacity in [128, 4096] (1024 = 51.2 s @ 20 Hz, 64-tick\n"
                + "slabs).")
            public int ringSlots = 1024;

            @Setting("lossless-residuals")
            @Comment("True => single-plane 80 B exact IEEE-754 frame; false => 64 B Q12 quantized frame.")
            public boolean losslessResiduals = true;

            @Setting("slab-pool-max-mb")
            @Comment("Hard off-heap direct ByteBuffer pool cap in [4, 512] MiB.")
            public int slabPoolMaxMb = 32;

            @Setting("combat-ring-slots")
            @Comment("Power-of-two combat exchange ring capacity in [64, 2048].")
            public int combatRingSlots = 256;

            @Setting("combat-rewind-max-ms")
            @Comment("Clamped hitbox rewind ceiling in [0, 200] ms (aligned with sharding rewind limit).")
            public int combatRewindMaxMs = 200;

            @Setting("transaction-watermark-ring-slots")
            @Comment("Power-of-two per-player outbound txSeq -> regionMutationSeq ring slots in [64, 1024].")
            public int transactionWatermarkRingSlots = 256;

            @Setting("impulse-ring-slots")
            @Comment("Power-of-two per-actor non-combat impulse & teleport ring slots in [32, 512].")
            public int impulseRingSlots = 64;

            @Setting("voxel-delta-ring-slots")
            @Comment("Power-of-two standalone voxel-delta ring slots in [512, 16384].")
            public int voxelDeltaRingSlots = 2048;

            @Setting("max-published-aabb-read-voxels")
            @Comment("Bounded [64, 16384] cap on off-tick readPublishedBlockBox volume.")
            public int maxPublishedAabbReadVoxels = 4096;

            @Setting("max-tracked-non-player-actors")
            @Comment("Hard cap [0, 4096] on tracked non-player actors; players are never evicted.")
            public int maxTrackedNonPlayerActors = 256;

            @Setting("auto-track-hard-colliding-vehicles")
            @Comment("Auto-enrolls nearby boats/shulkers/minecarts within max-tracked-non-player-actors.")
            public boolean autoTrackHardCollidingVehicles = true;

            @Setting("hard-colliding-vehicle-radius-blocks")
            @Comment("Proximity radius [4, 48] blocks for auto-enrolling hard-colliding vehicles.")
            public int hardCollidingVehicleRadiusBlocks = 16;

            @Setting("max-sync-observers")
            @Comment("Maximum synchronous read-only region-thread observers in [1, 8].")
            public int maxSyncObservers = 4;

            @Setting("max-async-consumers")
            @Comment("Maximum off-tick SPMC async stream consumers in [1, 16].")
            public int maxAsyncConsumers = 8;

            @Setting("clip-triggers-per-minute-per-consumer")
            @Comment("Per-consumer clip trigger token bucket rate in [1, 600] per minute.")
            public int clipTriggersPerMinutePerConsumer = 30;

            @Setting("max-concurrent-active-clips")
            @Comment("Global cap [1, 512] on concurrent active clip recordings.")
            public int maxConcurrentActiveClips = 64;
        }
    }

    @ConfigSerializable
    public static final class History {

        @Setting("commands")
        @Comment("Unified /goldleaf history (shorthand /goldleaf h) command surface, preview token, and\n"
            + "multi-shard policy settings.")
        public Commands commands = new Commands();

        @Setting("snapshots")
        @Comment("Lossless 4D spatiotemporal PITR snapshot archive (.lcp).")
        public Snapshots snapshots = new Snapshots();

        @Setting("actions")
        @Comment("Native structured Causal Action DAG attributed action history.")
        public Actions actions = new Actions();

        @Setting("storage-daemon")
        @Comment("Clustered host :GoldLeaf:storage-daemon loopback IPC settings (opt-in, default false).")
        public StorageDaemon storageDaemon = new StorageDaemon();

        @Setting("recovery")
        @Comment("Opt-in off-tick combinatorial cross-plane recovery settings (default false).")
        public Recovery recovery = new Recovery();

        @Setting("clips")
        @Comment("Opt-in native structured kinematic clip data plane archival settings (default false).")
        public Clips clips = new Clips();

        @ConfigSerializable
        public static final class Clips {

            @Setting("enabled")
            @Comment("Opt-in default-off toggle; requires telemetry.kinematics.enabled = true for live capture.")
            public boolean enabled = false;

            @Setting("recording-mode")
            @Comment("Clip archival trigger policy: triggered | policy-continuous.")
            public String recordingMode = "triggered";

            @Setting("default-fidelity")
            @Comment("Default clip fidelity mode: quantized-replay | lossless-forensic.")
            public String defaultFidelity = "lossless-forensic";

            @Setting("default-world-mode")
            @Comment("Default clip world linkage mode: linked | baked-on-capture.")
            public String defaultWorldMode = "linked";

            @Setting("gop-ticks")
            @Comment("Power-of-two GOP length in {32, 64} ticks (default 64 = 3.2 s).")
            public int gopTicks = 64;

            @Setting("retention-days")
            @Comment("Auto-clip retention in [1, 365] days.")
            public int retentionDays = 7;

            @Setting("pinned-retention-days")
            @Comment("Pinned clip retention ceiling in [1, 3650] days.")
            public int pinnedRetentionDays = 90;

            @Setting("max-archive-gb")
            @Comment("Hard clip archive disk cap in GiB (>= 1).")
            public int maxArchiveGb = 16;

            @Setting("max-write-mbps")
            @Comment("Off-tick clip write token bucket ceiling in MiB/s (>= 1).")
            public int maxWriteMbps = 8;

            @Setting("flush-batch-kb")
            @Comment("Coalesced fdatasync flush batch size in KiB (>= 256, write-amplification guard).")
            public int flushBatchKb = 1024;

            @Setting("max-bake-chunk-radius")
            @Comment("Maximum chunk radius [1, 8] for verbatim bake-on-pin arena baking (3 => 7x7 chunks).")
            public int maxBakeChunkRadius = 3;
        }

        @ConfigSerializable
        public static final class Recovery {

            @Setting("live-cross-plane-heal")
            @Comment("Enables opt-in off-tick cross-plane reconstruction when a live .lca chunk section fails\n"
                + "multi-bit payload verification (default false).")
            public boolean liveCrossPlaneHeal = false;

            @Setting("allow-bounded-stale-fallback")
            @Comment("Allows read-only fallback to BOUNDED_STALE_ANCHOR if strict audit continuity is broken; never\n"
                + "overwrites authoritative .lca files on disk (default false).")
            public boolean allowBoundedStaleFallback = false;

            @Setting("max-live-replays-per-minute")
            @Comment("Per-minute rate cap for off-tick live recovery attempts ([1, 6000], default 60).")
            public int maxLiveReplaysPerMinute = 60;
        }

        @ConfigSerializable
        public static final class StorageDaemon {

            @Setting("enabled")
            @Comment("Delegates history archival and non-waking history queries to local :GoldLeaf:storage-daemon\n"
                + "over Unix socket (disables duplicate standalone local writes, default false).")
            public boolean enabled = false;

            @Setting("ipc-socket")
            @Comment("Loopback Unix domain socket path for local :GoldLeaf:storage-daemon IPC (default\n"
                + "'.goldleaf-storage.sock').")
            public String ipcSocket = ".goldleaf-storage.sock";

            @Setting("target-node-id")
            @Comment("Target storage-daemon node-id matching storage-daemon.toml [daemon].node-id (default\n"
                + "'shard-1').")
            public String targetNodeId = "shard-1";

            @Setting("cluster-secret")
            @Comment("Shared HMAC-SHA256 secret for local storage-daemon IPC (falls back to sharding.cluster-secret\n"
                + "when blank; required when enabled).")
            public String clusterSecret = "";
        }

        @ConfigSerializable
        public static final class Commands {

            @Setting("aliases")
            @Comment("Opt-in top-level aliases (e.g. [\"glh\"]); /goldleaf h is built-in and zero top-level aliases\n"
                + "are claimed by default.")
            public java.util.List<String> aliases = new java.util.ArrayList<>();

            @Setting("preview-ttl-seconds")
            @Comment("Sender-bound preview confirmation token TTL in seconds ([10, 600], default 60).")
            public int previewTtlSeconds = 60;

            @Setting("require-preview-above-blocks")
            @Comment("Mutations exceeding this block count require preview -> confirm <token> (>= 0, default 4096; 0\n"
                + "requires preview for all mutations).")
            public int requirePreviewAboveBlocks = 4_096;

            @Setting("offline-region-policy")
            @Comment("Policy for unleased or hibernated regions during live rewind/rollback: reject |\n"
                + "acquire-temp-lease | storage-daemon-offline-patch (default reject).")
            public String offlineRegionPolicy = "reject";

            @Setting("messages")
            @Comment("Configurable operator feedback messages for /goldleaf history.")
            public Messages messages = new Messages();
        }

        @ConfigSerializable
        public static final class Messages {

            @Setting("snapshots-disabled")
            @Comment("Message shown when standalone snapshot commands run while snapshot ownership is delegated or uninitialized.")
            public String snapshotsDisabled = "GoldLeaf standalone snapshots are inactive (delegated to storage-daemon or uninitialized).";

            @Setting("actions-disabled")
            @Comment("Message shown when action history commands run while history.actions.enabled is false.")
            public String actionsDisabled = "GoldLeaf action history is disabled (enable history.actions.enabled in goldleaf.yml).";

            @Setting("busy")
            @Comment("Message shown when the background history worker queue is saturated.")
            public String busy = "GoldLeaf history worker queue is busy; retry shortly.";

            @Setting("invalid-syntax")
            @Comment("Message shown for malformed /goldleaf history arguments. Placeholder: {detail}.")
            public String invalidSyntax = "Invalid /goldleaf history syntax: {detail}";

            @Setting("no-permission")
            @Comment("Message shown when a sender lacks a required permission node. Placeholder: {permission}.")
            public String noPermission = "You lack permission '{permission}' for this history operation.";

            @Setting("token-missing-or-expired")
            @Comment("Message shown when a preview confirm token is invalid or expired. Placeholder: {token}.")
            public String tokenMissingOrExpired = "Preview token '{token}' is unknown, expired, or bound to another sender.";

            @Setting("region-offline")
            @Comment("Message shown when a target region is offline or hibernated. Placeholder: {policy}.")
            public String regionOffline = "Target region is unleased or hibernated and history.commands.offline-region-policy is '{policy}'.";

            @Setting("lease-fenced")
            @Comment("Message shown when a cross-shard operation aborts due to a region lease change.")
            public String leaseFenced = "Operation aborted fail-closed due to region lease cutover or remote shard fence.";

            @Setting("container-quarantine")
            @Comment("Message shown when modified containers are quarantined. Placeholders: {count}, {policy}.")
            public String containerQuarantine = "Quarantined {count} modified container(s) under policy '{policy}'.";
        }

        @ConfigSerializable
        public static final class Snapshots {

            @Deprecated
            @Setting("enabled")
            @Comment("Deprecated: 4D PITR snapshots are always active as part of GoldLeaf's storage layer (retained for legacy YAML compatibility).")
            public boolean enabled = true;

            @Setting("archive-dir")
            @Comment("Standalone snapshot archive directory relative to server root (default 'history/snapshots').")
            public String archiveDir = "history/snapshots";

            @Setting("hot-epoch-interval-seconds")
            @Comment("Hot ring epoch coalescing window in seconds ([60, 900], default 300).")
            public int hotEpochIntervalSeconds = 300;

            @Setting("hot-retention-hours")
            @Comment("Hot ring retention span in hours ([1, 168], default 24).")
            public int hotRetentionHours = 24;

            @Setting("warm-epoch-interval-minutes")
            @Comment("Warm ring epoch boundary interval in minutes ([15, 360], warm*60 >=\n"
                + "hot-epoch-interval-seconds, default 60).")
            public int warmEpochIntervalMinutes = 60;

            @Setting("warm-retention-days")
            @Comment("Warm ring retention span in days ([0, 90], default 14).")
            public int warmRetentionDays = 14;

            @Setting("cold-retention-days")
            @Comment("Cold tier retention span in days ([0, 365], 0 disables Cold tier, default 30).")
            public int coldRetentionDays = 30;

            @Setting("max-archive-gb")
            @Comment("Hard snapshot archive disk cap in GiB ([1, 4096], default 8).")
            public int maxArchiveGb = 8;

            @Setting("max-write-mbps")
            @Comment("Token-bucket background write/compaction ceiling in MiB/s ([1, 512], default 16).")
            public int maxWriteMbps = 16;

            @Setting("flush-batch-kb")
            @Comment("Coalesced fdatasync batch floor in KiB ([256, 8192], default 1024; write-amplification guard).")
            public int flushBatchKb = 1_024;

            @Setting("segment-max-mb")
            @Comment("Unpreallocated pool segment rotation ceiling in MiB ([16, 1024], default 128).")
            public int segmentMaxMb = 128;

            @Setting("compact-dead-ratio")
            @Comment("Dead-byte ratio triggering atomic mark-and-sweep segment compaction ([0.10, 0.85], default\n"
                + "0.40).")
            public double compactDeadRatio = 0.40D;

            @Setting("include-playerdata")
            @Comment("Includes Layer 3 lossless dictionary-coded playerdata snapshots (default true).")
            public boolean includePlayerdata = true;

            @Setting("live-rewind-max-blocks")
            @Comment("Maximum changed blocks allowed per live /goldleaf history rewind ([1024, 4194304], default\n"
                + "262144).")
            public int liveRewindMaxBlocks = 262_144;

            @Setting("default-container-policy")
            @Comment("Default container anti-dupe policy: quarantine-diff | skip-containers | paired-playerdata |\n"
                + "force-with-audit.")
            public String defaultContainerPolicy = "quarantine-diff";

            @Setting("copy-on-first-edit")
            @Comment("Copy-on-first-edit .lcp anchoring against live .lca (0 B baseline for untouched chunks,\n"
                + "default true).")
            public boolean copyOnFirstEdit = true;

            @Setting("hot-elision-with-strict-audit")
            @Comment("Hot-tier strict-.lcau elision skipping Merkle slabs for sparse edits (<=\n"
                + "hot-elision-max-voxels-per-section) while enabling 50 ms single-tick PITR (default true).")
            public boolean hotElisionWithStrictAudit = true;

            @Setting("hot-elision-max-voxels-per-section")
            @Comment("Maximum mutated voxels per 16x16x16 section eligible for Hot-tier strict-.lcau elision ([1,\n"
                + "256], default 16).")
            public int hotElisionMaxVoxelsPerSection = 16;
        }

        @ConfigSerializable
        public static final class Actions {

            @Setting("enabled")
            @Comment("Enables native structured Causal Action DAG attributed action history (default true).")
            public boolean enabled = true;

            @Setting("archive-dir")
            @Comment("Standalone action archive directory relative to server root (default 'history/actions').")
            public String archiveDir = "history/actions";

            @Setting("capture-mode")
            @Comment("Causal capture mode: strict (SHA-256 exact) | coalesced (epoch-net hopper/osc fold).")
            public String captureMode = "strict";

            @Setting("link-snapshots")
            @Comment("Automatically links to Merkle snapshots for state-linked elision and 0 B Merkle skipping when\n"
                + "snapshots are enabled (default true).")
            public boolean linkSnapshots = true;

            @Setting("epoch-interval-seconds")
            @Comment("Region-epoch slab commit interval in seconds ([60, 900], default 300).")
            public int epochIntervalSeconds = 300;

            @Setting("retention-days")
            @Comment("Action segment retention span in days ([1, 365], default 30; O(1) whole-segment purge).")
            public int retentionDays = 30;

            @Setting("max-archive-gb")
            @Comment("Hard action archive disk cap in GiB ([1, 4096], default 4).")
            public int maxArchiveGb = 4;

            @Setting("max-write-mbps")
            @Comment("Token-bucket background write ceiling in MiB/s ([1, 512], default 16).")
            public int maxWriteMbps = 16;

            @Setting("flush-batch-kb")
            @Comment("Coalesced fdatasync floor in KiB ([256, 8192], default 1024; write-amplification guard).")
            public int flushBatchKb = 1_024;

            @Setting("region-ring-slots")
            @Comment("Per-region fixed-size primitive long[] ring slot count (power of two in [1024, 65536], default\n"
                + "4096).")
            public int regionRingSlots = 4_096;

            @Setting("sidecar-mode")
            @Comment("External rebuildable .lcax sidecar index mode: none | bloom-hot | bloom-full | exact-full\n"
                + "(default bloom-full).")
            public String sidecarMode = "bloom-full";

            @Setting("sidecar-hot-epochs")
            @Comment("Number of recent epochs indexed when sidecar-mode is bloom-hot ([1, 288], default 24).")
            public int sidecarHotEpochs = 24;

            @Setting("conflict-policy")
            @Comment("Selective rollback conflict policy: preserve-newer | overwrite-with-audit (default\n"
                + "preserve-newer).")
            public String conflictPolicy = "preserve-newer";

            @Setting("default-container-policy")
            @Comment("Default container anti-dupe policy: quarantine-diff | skip-containers | paired-playerdata |\n"
                + "force-with-audit.")
            public String defaultContainerPolicy = "quarantine-diff";

            @Setting("rollback-max-blocks")
            @Comment("Maximum blocks allowed per live /goldleaf history rollback ([1024, 4194304], default 262144).")
            public int rollbackMaxBlocks = 262_144;

            @Setting("coreprotect-api-compat")
            @Comment("Opt-in CoreProtectAPI Java compatibility bridge backed by (no external SQL database, default\n"
                + "false).")
            public boolean coreProtectApiCompat = false;

            @Setting("redact-commands")
            @Comment("Command names whose arguments are masked before logging to keep passwords and tokens out of\n"
                + "the action archive. Case-insensitive; leading '/' is optional.")
            public java.util.List<String> redactCommands = new java.util.ArrayList<>(
                java.util.List.of(
                    "login", "l", "register", "reg", "changepassword", "changepw",
                    "passwd", "2fa", "totp", "auth", "email", "recovery"
                )
            );

            @Setting("compaction")
            @Comment("Time-scaled action history compaction, anti-flood burst coalescing, and pressure pruning.\n"
                + "Enabled by default when history.actions.enabled is true.")
            public Compaction compaction = new Compaction();

            @ConfigSerializable
            public static final class Compaction {

                @Setting("enabled")
                @Comment("Enables tiered action compaction and pressure-triggered pruning (default true when\n"
                    + "history.actions.enabled is true).")
                public boolean enabled = true;

                @Setting("hot-strict-hours")
                @Comment("Hours kept at full per-event granularity before hourly Warm compaction ([1, 168], default 24).")
                public int hotStrictHours = 24;

                @Setting("warm-bucket-minutes")
                @Comment("Time bucket width in minutes for Warm net-delta compaction ([15, 360], default 60).")
                public int warmBucketMinutes = 60;

                @Setting("warm-retention-days")
                @Comment("Days kept in Warm hourly compaction before daily Cold compaction ([1, 90], default 7).")
                public int warmRetentionDays = 7;

                @Setting("cold-bucket-hours")
                @Comment("Time bucket width in hours for Cold day-scale net-delta compaction ([6, 168], default 24).")
                public int coldBucketHours = 24;

                @Setting("drop-cold-sidecars")
                @Comment("Drops per-chunk Bloom sidecar indexes on Cold segments to save disk space while keeping the\n"
                    + "ZoneMap index active (default true).")
                public boolean dropColdSidecars = true;

                @Setting("adaptive-burst-coalesce")
                @Comment("Folds only burst-flooding (actor, chunk) streams in Hot staging to prevent storage-flood\n"
                    + "macros while keeping normal players strictly logged (default true).")
                public boolean adaptiveBurstCoalesce = true;

                @Setting("burst-actor-chunk-threshold")
                @Comment("Events per (actor, chunk) in one flush window before adaptive anti-flood folding activates\n"
                    + "([64, 16384], default 256).")
                public int burstActorChunkThreshold = 256;

                @Setting("prune-pressure-ratio")
                @Comment("Fraction of max-archive-gb that triggers proactive aggressive compaction before oldest\n"
                    + "segments are unlinked ([0.50, 0.95], default 0.80).")
                public double prunePressureRatio = 0.80D;
            }
        }
    }

    @ConfigSerializable
    public static final class Sharding {

        @Setting("enabled")
        @Comment("Enables GoldLeaf's native multi-node sharding engine (default false). Cluster settings are\n"
            + "stored in config/goldleaf-sharding.yml when enabled.")
        public boolean enabled = false;

        @Setting("node-id")
        @Comment("Unique identifier for this GoldLeaf shard node within the cluster (must be non-blank).")
        public String nodeId = "goldleaf-node-0";

        @Setting("locale-group")
        @Comment("Normalized lowercase geographic PoP identifier for affinity routing (default 'global').")
        public String localeGroup = "global";

        @Setting("server-group")
        @Comment("Normalized lowercase multi-realm server group / pool identifier isolating leases and routing\n"
            + "(default 'default').")
        public String serverGroup = "default";

        @Setting("cluster-secret")
        @Comment("Shared secret authenticating control frames via HMAC-SHA256 (required when join is non-empty;\n"
            + "empty permitted only for static loopback clusters).")
        public String clusterSecret = "";

        @Setting("join")
        @Comment("Optional Quicksilver seed endpoints (host:port) for automatic dynamic join (requires non-empty\n"
            + "cluster-secret).")
        public java.util.List<String> join = new java.util.ArrayList<>();

        @Setting("clock-skew-max-ms")
        @Comment("Maximum tolerated wall-clock skew in milliseconds for authenticated anti-replay verification\n"
            + "(must be > 0, default 30000).")
        public long clockSkewMaxMs = 30_000L;

        @Setting("mc-advertise-host")
        @Comment("Optional Minecraft TCP host advertised in heartbeats (empty defaults to bind-host).")
        public String mcAdvertiseHost = "";

        @Setting("mc-advertise-port")
        @Comment("Optional Minecraft TCP port advertised in heartbeats (0 defaults to 25565).")
        public int mcAdvertisePort = 0;

        @Setting("lshd-advertise-host")
        @Comment("Optional UDP host advertised in heartbeats (empty defaults to bind-host).")
        public String lshdAdvertiseHost = "";

        @Setting("lshd-advertise-port")
        @Comment("Optional UDP port advertised in heartbeats (0 defaults to bound UDP port).")
        public int lshdAdvertisePort = 0;

        @Setting("bind-host")
        @Comment("Local bind address for the non-blocking UDP peer mesh transport.")
        public String bindHost = "127.0.0.1";

        @Setting("bind-port")
        @Comment("Local UDP port for the non-blocking peer mesh transport ([1024, 65535], or 0 for ephemeral in\n"
            + "tests).")
        public int bindPort = 25590;

        @Setting("peers")
        @Comment("Map of peer shard node IDs to host:port endpoints (e.g., goldleaf-node-1: 10.0.0.2:25590).")
        public java.util.Map<String, String> peers = new java.util.LinkedHashMap<>();

        @Setting("lease-ttl-ms")
        @Comment("Default lease TTL in milliseconds for locally acquired region sections (must be >= 1000).")
        public long leaseTtlMs = 15_000L;

        @Setting("handoff-cooldown-ms")
        @Comment("Cooldown/lock window in milliseconds per player during cross-shard handoff to prevent\n"
            + "duplicate switches or container dupes (must be >= 100).")
        public long handoffCooldownMs = 1_500L;

        @Setting("handoff-hysteresis-blocks")
        @Comment("Minimum distance in blocks a player must travel past a shard seam into a remotely leased\n"
            + "section before triggering handoff (0 disables, range [0, 128], default 32 = 2 chunks).")
        public int handoffHysteresisBlocks = 32;

        @Setting("enforce-single-owner-containers")
        @Comment("Blocks container opens targeting remotely leased sections or while a player handoff is in\n"
            + "flight.")
        public boolean enforceSingleOwnerContainers = true;

        @Setting("arbitrate-cross-seam-combat")
        @Comment("Defers/arbitrates damage on players in active cross-shard handoff or remotely leased sections.")
        public boolean arbitrateCrossSeamCombat = true;

        @Setting("forward-cross-seam-ticks")
        @Comment("Forwards scheduled block/fluid ticks targeting remotely leased sections over the peer mesh.")
        public boolean forwardCrossSeamTicks = true;

        @Setting("storage")
        @Comment("Disaggregated sharded storage settings: lease-gated .lca writes, async cold origin store, LRU\n"
            + "local NVMe eviction, and inline player-state handoff.")
        public Storage storage = new Storage();

        @Setting("visibility")
        @Comment("Cross-shard resident replica ServerPlayer visibility, tab-list sync, and\n"
            + "promote/demote-in-place settings.")
        public Visibility visibility = new Visibility();

        @Setting("placement")
        @Comment("Spatial placement, heartbeat telemetry, and 0x20 Pre-Warm Atomic Cutover warm-reboot settings.")
        public Placement placement = new Placement();

        @Setting("crowd-offload")
        @Comment("Same-area Shared-World Crowd Offload spillover (0x1E), 3-plane netcode, and 3-ring kinematic\n"
            + "LOD settings.")
        public CrowdOffload crowdOffload = new CrowdOffload();

        @ConfigSerializable
        public static final class CrowdOffload {

            @Setting("enabled")
            @Comment("Opt-in same-area Shared-World Crowd Offload spillover via 0x1E (default false).")
            public boolean enabled = false;

            @Setting("player-threshold")
            @Comment("Section player count triggering crowd offload scale-up (must be >= 2, default 80).")
            public int playerThreshold = 80;

            @Setting("release-threshold")
            @Comment("Combined section occupancy below which offload shards drain down (must be >= 0 and <\n"
                + "player-threshold, default 55).")
            public int releaseThreshold = 55;

            @Setting("mspt-threshold")
            @Comment("Sustained primary MSPT threshold in milliseconds triggering crowd offload scale-up (must be >\n"
                + "0.0, default 35.0).")
            public double msptThreshold = 35.0D;

            @Setting("hold-sec")
            @Comment("Sustained pressure window in seconds before adding an offload shard (must be >= 1, default\n"
                + "15).")
            public int holdSec = 15;

            @Setting("cooldown-sec")
            @Comment("Sustained low-load window in seconds before draining an offload shard back to primary (must be\n"
                + ">= 1, default 60).")
            public int cooldownSec = 60;

            @Setting("max-offload-shards-per-section")
            @Comment("Upper bound on concurrent offload shards per hot 16x16 section in [1, 16] (default 4).")
            public int maxOffloadShardsPerSection = 4;

            @Setting("same-pop-preferred")
            @Comment("Prefer same-PoP offload shards so high-rate 0x10/0x1C traffic stays on local LAN (default\n"
                + "true).")
            public boolean samePopPreferred = true;

            @Setting("kinematics-topology")
            @Comment("Crowd-offload 0x1C fanout topology: STAR_AGGREGATOR | LAN_MULTICAST (default STAR_AGGREGATOR).")
            public String kinematicsTopology = "STAR_AGGREGATOR";

            @Setting("multicast-group")
            @Comment("IPv4/IPv6 multicast group used only when kinematics-topology == LAN_MULTICAST.")
            public String multicastGroup = "239.255.76.83";

            @Setting("multicast-port")
            @Comment("Multicast UDP port in [1, 65535] used only when kinematics-topology == LAN_MULTICAST.")
            public int multicastPort = 25586;

            @Setting("max-proximate-peer-shards")
            @Comment("Cap on high-rate peer fanout per hot section (must be >= 1, default 4).")
            public int maxProximatePeerShards = 4;

            @Setting("ring1-max-live-replicas")
            @Comment("Maximum 20 Hz resident ServerPlayer replicas per observer (tapered by local same-shard\n"
                + "players, must be >= 0, default 40).")
            public int ring1MaxLiveReplicas = 40;

            @Setting("ring2-max-decimated-players")
            @Comment("Maximum mid-range decimated virtual players before Ring 3 culling (must be >= 0, default 120).")
            public int ring2MaxDecimatedPlayers = 120;

            @Setting("ring2-update-hz")
            @Comment("Decimated update rate in Hz for Ring 2 crowd players in [1, 20] (default 4).")
            public int ring2UpdateHz = 4;

            @Setting("per-observer-max-bytes-per-sec")
            @Comment("Hard per-observer kinematics/halo bandwidth ceiling in bytes/sec (must be >= 1024, default\n"
                + "32768).")
            public int perObserverMaxBytesPerSec = 32_768;

            @Setting("world-delta-coalesce-ticks")
            @Comment("Bulk 0x10 v1.1 world-delta coalescing window in ticks in [1, 20] (default 2).")
            public int worldDeltaCoalesceTicks = 2;

            @Setting("combat-rewind-max-ms")
            @Comment("Hard clamp on Stage-1 attacker-shard hitbox rewind in milliseconds in [0, 500] (default 200).")
            public int combatRewindMaxMs = 200;

            @Setting("combat-history-window-ms")
            @Comment("Per-player remote hitbox ring-buffer retention window in milliseconds (must be >=\n"
                + "combat-rewind-max-ms, default 350).")
            public int combatHistoryWindowMs = 350;

            @Setting("lca-wire-dict-enabled")
            @Comment("Enables dynamic .lca ODCT/LCD2 wire dictionary encoding on chunk-sync payloads (no Zlib or\n"
                + "static dicts, default true).")
            public boolean lcaWireDictEnabled = true;
        }

        @ConfigSerializable
        public static final class Placement {

            @Setting("policy")
            @Comment("Spatial placement and declustered RAID-1 policy: NONE | STATIC | SPATIAL_DECLUSTERED_RAID1.")
            public String policy = "SPATIAL_DECLUSTERED_RAID1";

            @Setting("capacity-weight")
            @Comment("Shard capacity weight in [0.0, 16.0] (0.0 = auto-derive from CPU cores, heap, and free NVMe\n"
                + "per A.3.3).")
            public double capacityWeight = 0.0D;

            @Setting("replication-factor")
            @Comment("Hot/warm local .lca replication factor in [1, 4] (1 = primary only, 2 = primary + 1 RAID-1\n"
                + "mirror; default 2).")
            public int replicationFactor = 2;

            @Setting("overlap-as-replica")
            @Comment("Reuses adjacent border neighbor safety-ring copies as RAID-1 mirrors with zero extra NVMe\n"
                + "duplication (default true).")
            public boolean overlapAsReplica = true;

            @Setting("offload-as-replica")
            @Comment("Reuses active crowd-offload shard copies as RAID-1 mirrors with zero extra NVMe duplication\n"
                + "(default true).")
            public boolean offloadAsReplica = true;

            @Setting("auto-failover-enabled")
            @Comment("Opt-in automatic epoch+1 takeover by designated RAID-1 backups when a primary misses\n"
                + "heartbeats and its leases expire (default false).")
            public boolean autoFailoverEnabled = false;

            @Setting("mirror-sync-interval-sec")
            @Comment("Off-tick 0x19/0x1A chunk-hash delta sync interval in seconds for designated RAID-1 backup\n"
                + "regions (must be >= 5, default 30).")
            public int mirrorSyncIntervalSec = 30;

            @Setting("static-territories")
            @Comment("Optional pinned static territory bounding boxes [{ world, min-region-x, max-region-x,\n"
                + "min-region-z, max-region-z, primary-shard }].")
            public java.util.List<StaticTerritory> staticTerritories = new java.util.ArrayList<>();

            @Setting("heartbeat-interval-ms")
            @Comment("Off-tick heartbeat/load broadcast interval in milliseconds (must be >= 250, default 2000).")
            public long heartbeatIntervalMs = 2_000L;

            @Setting("heartbeat-miss-threshold")
            @Comment("Number of missed heartbeat intervals before a peer shard is marked suspect (must be >= 1,\n"
                + "default 3).")
            public int heartbeatMissThreshold = 3;

            @Setting("soft-player-cap")
            @Comment("Active player count triggering +100.0 saturation penalty in composite load score (must be > 0,\n"
                + "default 100).")
            public int softPlayerCap = 100;

            @Setting("mspt-soft-ceiling")
            @Comment("Mean MSPT ceiling in milliseconds triggering +100.0 saturation penalty (must be > 0.0, default\n"
                + "40.0).")
            public double msptSoftCeiling = 40.0D;

            @Setting("lease-transfer-prewarm-timeout-ms")
            @Comment("Maximum PRE_WARM window in milliseconds for 0x20 Pre-Warm Atomic Cutover before fail-closed\n"
                + "abort (must be >= 200, default 10000).")
            public long leaseTransferPrewarmTimeoutMs = 10_000L;

            @Setting("lease-transfer-quiesce-timeout-ms")
            @Comment("Maximum QUIESCE mutation-freeze window in milliseconds for 0x20 Pre-Warm Atomic Cutover before\n"
                + "rollback (must be >= 100, default 1500).")
            public long leaseTransferQuiesceTimeoutMs = 1_500L;

            @Setting("locale-migration-enabled")
            @Comment("Enables cooldown-gated, combat-frozen majority-locale lease migration via 0x20 cutover\n"
                + "(leafshard-).")
            public boolean localeMigrationEnabled = true;

            @Setting("locale-migration-majority-ratio")
            @Comment("Minimum dominant-locale player share in [0.50, 1.00] required to trigger majority-locale lease\n"
                + "migration (default 0.75).")
            public double localeMigrationMajorityRatio = 0.75D;

            @Setting("locale-migration-cooldown-sec")
            @Comment("Continuous dominance window in seconds before migrating a region lease to a dominant locale\n"
                + "(must be >= 1, default 60).")
            public int localeMigrationCooldownSec = 60;

            @Setting("locale-migration-combat-freeze-ms")
            @Comment("Freeze window in milliseconds after cross-shard 0x12 combat during which locale lease\n"
                + "migration is suppressed (must be >= 0, default 10000).")
            public long localeMigrationCombatFreezeMs = 10_000L;

            @Setting("rebalance-enabled")
            @Comment("Opt-in perimeter-penalized dynamic load rebalancing via 0x20 Pre-Warm Atomic Cutover (default\n"
                + "false).")
            public boolean rebalanceEnabled = false;

            @Setting("rebalance-mspt-delta")
            @Comment("Minimum MSPT delta (> 0.0) between overloaded local shard and underloaded peer to consider\n"
                + "boundary migration (default 12.0).")
            public double rebalanceMsptDelta = 12.0D;

            @Setting("rebalance-hold-sec")
            @Comment("Sustained imbalance window in seconds (>= 1) before migrating a boundary section (default 30).")
            public int rebalanceHoldSec = 30;

            @Setting("rebalance-cooldown-sec")
            @Comment("Minimum per-section cooldown in seconds (>= 1) between load-driven migrations (default 120).")
            public int rebalanceCooldownSec = 120;

            @Setting("seam-perimeter-weight")
            @Comment("Beta penalty weight (>= 0.0) on SeamPerimeter in Cost = alpha * LoadImbalance + beta *\n"
                + "SeamPerimeter (default 1.5).")
            public double seamPerimeterWeight = 1.5D;

            @ConfigSerializable
            public static final class StaticTerritory {

                @Setting("world")
                @Comment("Dimension identifier for this static territory band (default 'minecraft:overworld').")
                public String world = "minecraft:overworld";

                @Setting("min-region-x")
                @Comment("Inclusive minimum 512x512 region X coordinate assigned to this territory.")
                public int minRegionX = 0;

                @Setting("max-region-x")
                @Comment("Inclusive maximum 512x512 region X coordinate assigned to this territory.")
                public int maxRegionX = 0;

                @Setting("min-region-z")
                @Comment("Inclusive minimum 512x512 region Z coordinate assigned to this territory.")
                public int minRegionZ = 0;

                @Setting("max-region-z")
                @Comment("Inclusive maximum 512x512 region Z coordinate assigned to this territory.")
                public int maxRegionZ = 0;

                @Setting("primary-shard")
                @Comment("Shard node-id that owns this region band as primary.")
                public String primaryShard = "";
            }
        }

        @ConfigSerializable
        public static final class Visibility {

            @Setting("enabled")
            @Comment("Enables cross-shard resident replica ServerPlayer visibility and promote/demote-in-place\n"
                + "handoffs when sharding is enabled (default true).")
            public boolean enabled = true;

            @Setting("view-distance-blocks")
            @Comment("Maximum horizontal distance in blocks at which a remote player is materialized as a resident\n"
                + "replica ServerPlayer near local viewers ([16, 512], default 128).")
            public int viewDistanceBlocks = 128;

            @Setting("max-visible-shadow-players")
            @Comment("Maximum concurrent resident replica ServerPlayer entities materialized per shard ([0, 256],\n"
                + "default 40).")
            public int maxVisibleShadowPlayers = 40;

            @Setting("sync-tab-list")
            @Comment("Synchronizes remote players into local clients' tab-list across shards (default true).")
            public boolean syncTabList = true;

            @Setting("broadcast-interval-ms")
            @Comment("Off-tick interval in milliseconds for batched 0x1C player kinematic broadcasts ([50, 1000],\n"
                + "default 100).")
            public int broadcastIntervalMs = 100;
        }

        @ConfigSerializable
        public static final class Storage {

            @Setting("enforce-lease-write-fence")
            @Comment("When sharding is enabled, refuses local .lca disk writes for chunks in remotely leased\n"
                + "sections so halo chunks never amplify local disk or SSD TBW (default true).")
            public boolean enforceLeaseWriteFence = true;

            @Setting("cold-store-dir")
            @Comment("Optional shared POSIX/NFS/CephFS/local directory backing the cold durable .lca origin store\n"
                + "(blank disables cold store).")
            public String coldStoreDir = "";

            @Setting("local-nvme-cache-max-mb")
            @Comment("Maximum local NVMe .lca cache size in MiB before fail-closed LRU eviction removes closed,\n"
                + "unowned, cold-synced regions (0 = unlimited).")
            public long localNvmeCacheMaxMb = 0L;

            @Setting("cold-sync-interval-sec")
            @Comment("Background off-tick interval in seconds for flushing dirty .lca regions to the cold store and\n"
                + "running LRU eviction (must be >= 5).")
            public int coldSyncIntervalSec = 60;

            @Setting("inline-player-state-handoff")
            @Comment("Transfers compressed player NBT snapshots inline over 0x15 during cross-shard handoffs so\n"
                + "inventory and position carry over atomically (default true).")
            public boolean inlinePlayerStateHandoff = true;

            @Setting("shared-playerdata-dir")
            @Comment("Optional shared POSIX/NFS directory for authoritative playerdata/<uuid>.dat across shards\n"
                + "(blank uses each server's local world/playerdata).")
            public String sharedPlayerdataDir = "";

            @Setting("cold-upload-max-mbps")
            @Comment("Maximum off-tick bandwidth in Mbps for uploading dirty .lca regions to the cold store (0 =\n"
                + "unlimited, default 240 Mbps / 30 MiB/s).")
            public int coldUploadMaxMbps = 240;

            @Setting("overlap-ring-regions")
            @Comment("Number of 32x32 .lca region rings around active remote leases or live subscriptions pinned on\n"
                + "local NVMe against LRU eviction (0..4, default 1).")
            public int overlapRingRegions = 1;

            @Setting("peer-delta-sync-enabled")
            @Comment("When true, prefers peer-to-peer chunk-hash manifest delta sync (0x19/0x1A) before falling back\n"
                + "to cold-store region fetches (default true).")
            public boolean peerDeltaSyncEnabled = true;

            @Setting("cold-store-mode")
            @Comment("Cold archive backend mode: FILESYSTEM (shared POSIX/NFS cold-store-dir, default) or\n"
                + "ERASURE_CODED_PEER (NAS-less RAID-5/6 Reed-Solomon peer archive).")
            public String coldStoreMode = "FILESYSTEM";

            @Setting("erasure-shard-dir")
            @Comment("Local NVMe directory storing GLEC erasure-coded cold fragments when cold-store-mode is\n"
                + "ERASURE_CODED_PEER (blank defaults to./goldleaf-cold-ec).")
            public String erasureShardDir = "";

            @Setting("erasure-data-shards")
            @Comment("Reed-Solomon data shard count k for ERASURE_CODED_PEER cold archiving ([1, 16], default 2 for\n"
                + "3-node RAID-5).")
            public int erasureDataShards = 2;

            @Setting("erasure-parity-shards")
            @Comment("Reed-Solomon parity shard count m for ERASURE_CODED_PEER cold archiving ([1, 8], default 1;\n"
                + "use 2 for RAID-6 on 6+ nodes).")
            public int erasureParityShards = 1;

            @Setting("erasure-rpc-timeout-ms")
            @Comment("Per-operation timeout in milliseconds for erasure-coded fragment peer RPCs (must be > 0,\n"
                + "default 5000).")
            public long erasureRpcTimeoutMs = 5_000L;
        }
    }

    @ConfigSerializable
    public static final class NativeAccel {

        @Setting("enabled")
        @Comment("Enables native C11/SIMD acceleration via JDK 25 FFM when libgoldleaf_native passes ABI\n"
            + "verification.")
        public boolean enabled = true;

        @Setting("offheap-slab-max-mb")
        @Comment("Hard cap in MiB for pooled off-heap MemorySegment scratch slabs (must be in [4, 512]).")
        public int offheapSlabMaxMb = 64;

        @Setting("lca-codec")
        @Comment("Enables native flat-bitpack and Delta-Roaring codec acceleration in anvil-api via\n"
            + "LcaNativeCodecSpi.")
        public boolean lcaCodec = true;

        @Setting("pitr-codec")
        @Comment("Enables native octant/section bitpack and SEC-DED (72,64) acceleration in anvil-api via\n"
            + "LcpNativeCodecSpi.")
        public boolean pitrCodec = true;

        @Setting("audit-codec")
        @Comment("Enables native zero-LZ causal AST SoA chunk encode acceleration in anvil-api via\n"
            + "LcauNativeCodecSpi.")
        public boolean auditCodec = true;

        @Setting("anti-xray")
        @Comment("Enables native 4,096-voxel Anti-Xray 6-neighbor occlusion acceleration in LcaAntiXrayFastPath.")
        public boolean antiXray = true;

        @Setting("starlight-stencil")
        @Comment("Enables native intra-section Starlight nibble light stencil acceleration when available.")
        public boolean starlightStencil = true;

        @Setting("pathtype-bake")
        @Comment("Enables native static PathType section baking when available.")
        public boolean pathtypeBake = true;

        @Setting("tracker-sweep")
        @Comment("Enables native SoA entity-tracker distance sweep acceleration when available.")
        public boolean trackerSweep = true;

        @Setting("explosion-raycast")
        @Comment("Enables native small-batch explosion raycast acceleration when available.")
        public boolean explosionRaycast = true;

        @Setting("page-cache-advisor-enabled")
        @Comment("JDK 25 FFM posix_fadvise(POSIX_FADV_DONTNEED) off-thread page-cache eviction for flushed .lca\n"
            + "region files, auto-gated to Linux cgroup v2 containers when\n"
            + "page-cache-advisor-auto-detect-cgroup-v2 is true (default true).")
        public boolean pageCacheAdvisorEnabled = true;

        @Setting("page-cache-advisor-auto-detect-cgroup-v2")
        @Comment("When page-cache-advisor-enabled is true, inspects /sys/fs/cgroup/memory.max so page-cache\n"
            + "eviction targets memory-capped containers (default true).")
        public boolean pageCacheAdvisorAutoDetectCgroupV2 = true;

        @Setting("page-cache-advisor-min-file-bytes")
        @Comment("Minimum .lca region file size in bytes before advising POSIX_FADV_DONTNEED (>= 0, default\n"
            + "65536).")
        public long pageCacheAdvisorMinFileBytes = 65_536L;
    }

    @ConfigSerializable
    public static final class Threading {

        @Setting("auto-tune-workstation")
        @Comment("When true and paper-global.yml threaded-regions.threads <= 0, unlocks multi-region tick\n"
            + "parallelism on 4-8+ core machines instead of collapsing to 1 tick thread.")
        public boolean autoTuneWorkstation = true;

        @Setting("min-auto-threads")
        @Comment("Lower bound applied when auto-tuning tick threads (must be >= 1).")
        public int minAutoThreads = 1;

        @Setting("max-auto-threads")
        @Comment("Optional upper bound applied when auto-tuning tick threads (-1 disables the cap).")
        public int maxAutoThreads = -1;

        @Setting("max-chunk-task-drain-ms")
        @Comment("Soft per-tick time budget in milliseconds for draining queued chunk tasks in\n"
            + "RegionizedTaskQueue#drainTasks (overflow drains in inter-tick slack; 0 disables, default 12).")
        public int maxChunkTaskDrainMs = 12;

        @Setting("region-chunk-pacer-enabled")
        @Comment("Enables per-region predict-api closed-loop chunk pacing, tickingQueue simultaneity damping,\n"
            + "and multi-player water-filling fairness (default true).")
        public boolean regionChunkPacerEnabled = true;

        @Setting("region-pacer-target-mspt-ms")
        @Comment("Per-region MSPT target in milliseconds for AimdLimiter and BudgetPacer headroom gating (valid\n"
            + "range [15.0, 48.0], default 38.0).")
        public double regionPacerTargetMsptMs = 38.0D;

        @Setting("region-pacer-min-scale")
        @Comment("Lower floor for per-region AimdLimiter pacing scale (valid range [0.05, 1.0], default 0.15).")
        public double regionPacerMinScale = 0.15D;

        @Setting("region-pacer-base-ticking-promotions")
        @Comment("Base per-player tickingQueue promotions per tick when region pacing is active (valid range [1,\n"
            + "64], default 8).")
        public int regionPacerBaseTickingPromotions = 8;

        @Setting("region-pacer-min-ticking-promotions")
        @Comment("Guaranteed minimum tickingQueue promotions per tick per player with ready chunks (valid range\n"
            + "[1, 16], default 1).")
        public int regionPacerMinTickingPromotions = 1;

        @Setting("scratch-pool-enabled")
        @Comment("Enables TickThread-scoped reusable scratch pools for pathfinding, collision, and entity push\n"
            + "queries (default true).")
        public boolean scratchPoolEnabled = true;

        @Setting("scratch-pool-shrink-interval-ticks")
        @Comment("Tick interval between high-water-mark trimming passes on TickThread scratch pools (must be >=\n"
            + "20, default 1200).")
        public int scratchPoolShrinkIntervalTicks = 1_200;

        @Setting("dynamic-simulation-distance-enabled")
        @Comment("Opt-in per-region closed-loop dynamic simulation distance clamped to\n"
            + "[dynamic-sim-min-distance, configured simulation-distance] without shrinking view-distance\n"
            + "(default false).")
        public boolean dynamicSimulationDistanceEnabled = false;

        @Setting("dynamic-sim-min-distance")
        @Comment("Minimum effective simulation distance floor when dynamic simulation distance is active (>= 2,\n"
            + "default 4).")
        public int dynamicSimMinDistance = 4;

        @Setting("dynamic-sim-pressure-mspt-ms")
        @Comment("Region EWMA MSPT threshold in milliseconds triggering dynamic simulation-distance step-down\n"
            + "([15.0, 48.0], default 40.0).")
        public double dynamicSimPressureMsptMs = 40.0D;

        @Setting("dynamic-sim-heap-trigger-ratio")
        @Comment("JVM heap occupancy ratio triggering dynamic simulation-distance step-down ((0.0, 1.0], default\n"
            + "0.75).")
        public double dynamicSimHeapTriggerRatio = 0.75D;

        @Setting("dynamic-sim-slab-trigger-ratio")
        @Comment("Off-heap ActiveSlab occupancy ratio triggering dynamic simulation-distance step-down ((0.0,\n"
            + "1.0], default 0.80).")
        public double dynamicSimSlabTriggerRatio = 0.80D;

        @Setting("dynamic-sim-step-down-hold-ticks")
        @Comment("Consecutive pressured ticks required before stepping dynamic simulation distance down by 1 (>=\n"
            + "1, default 40).")
        public int dynamicSimStepDownHoldTicks = 40;

        @Setting("dynamic-sim-step-up-calm-ticks")
        @Comment("Consecutive calm ticks required before stepping dynamic simulation distance up by 1 (>= 1,\n"
            + "default 200).")
        public int dynamicSimStepUpCalmTicks = 200;

        @Setting("dynamic-sim-pin-contraptions")
        @Comment("Retains TICK_TICKET_LEVEL on outer chunks satisfying the 4-rule non-sticky mechanical\n"
            + "contraption predicate when dynamic simulation distance shrinks (default true).")
        public boolean dynamicSimPinContraptions = true;

        @Setting("dynamic-sim-pin-emergency-mspt-ms")
        @Comment("Region EWMA MSPT ceiling at or above which automatic contraption pinning yields to protect\n"
            + "tick stability (> 0.0, default 48.0).")
        public double dynamicSimPinEmergencyMsptMs = 48.0D;

        @Setting("dynamic-sim-max-pinned-chunks")
        @Comment("Hard cap on simultaneously pinned contraption chunks per region (>= 1, default 64).")
        public int dynamicSimMaxPinnedChunks = 64;

        @Setting("defer-unloaded-regionizer-stubs")
        @Comment("Defers empty INACCESSIBLE level 34..44 NewChunkHolder stubs from ThreadedRegionizer until\n"
            + "ticketLevel <= 33 or chunk/entity/POI data attaches, with Global Region stub drain (default\n"
            + "true).")
        public boolean deferUnloadedRegionizerStubs = true;

        @Setting("simulation-only-regionizer-admission")
        @Comment("Admits only simulation chunks (ticketLevel <= 32), their 1-chunk collision/fluid neighbor\n"
            + "halo, and chunks holding non-visual tickets into ThreadedRegionizer, demoting pure player\n"
            + "visual-ring Level 33 chunks once clean and read-only (default true).")
        public boolean simulationOnlyRegionizerAdmission = true;

        @Setting("intra-region-read-fanout-enabled")
        @Comment("Phase-Split Read-Only dynamic intra-region parallelism borrowing idle tick threads for\n"
            + "zero-event NaturalSpawner pre-filtering and parallel off-heap EntityComputeSlab slices\n"
            + "(default true).")
        public boolean intraRegionReadFanoutEnabled = true;

        @Setting("intra-region-read-fanout-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage read-only intra-region fan-out ([5.0, 200.0],\n"
            + "default 35.0).")
        public double intraRegionReadFanoutEnterMspt = 35.0D;

        @Setting("intra-region-read-fanout-exit-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to disengage read-only intra-region fan-out ([1.0,\n"
            + "enter-mspt], default 25.0).")
        public double intraRegionReadFanoutExitMspt = 25.0D;

        @Setting("intra-region-read-fanout-max-workers")
        @Comment("Maximum background daemon workers borrowed from idle tick-thread headroom for read-only\n"
            + "intra-region fan-out (0 = auto-scale to idle tick threads up to 16, [0, 32], default 0).")
        public int intraRegionReadFanoutMaxWorkers = 0;

        @Setting("contextual-region-splitting-enabled")
        @Comment("Load- and idle-thread-gated Empty-Halo Seam Split heuristics in ThreadedRegionizer (default\n"
            + "true).")
        public boolean contextualRegionSplittingEnabled = true;

        @Setting("contextual-region-split-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage contextual Empty-Halo Seam Split ([5.0,\n"
            + "200.0], default 35.0).")
        public double contextualRegionSplitEnterMspt = 35.0D;

        @Setting("contextual-region-split-cooldown-seconds")
        @Comment("Per-region split/merge hysteresis cooldown in seconds preventing repeated oscillation ([5,\n"
            + "300], default 20).")
        public int contextualRegionSplitCooldownSeconds = 20;
    }

    @ConfigSerializable
    public static final class Diagnostics {

        @Setting("log-hardware-envelope-on-startup")
        @Comment("Logs the detected hardware envelope and resolved tick-thread count on initialization.")
        public boolean logHardwareEnvelopeOnStartup = true;

        @Setting("chunk-telemetry-spi")
        @Comment("Exposes read-only region tick-phase and chunk activity telemetry SPI (idle cost ~0 ns).")
        public boolean chunkTelemetrySpi = true;

        @Setting("chunk-telemetry-max-listeners")
        @Comment("Bounded listener cap for ChunkTickTelemetry to prevent runaway plugin fan-out (must be >= 1).")
        public int chunkTelemetryMaxListeners = 4;

        @Setting("plugin-safety-preflight")
        @Comment("Runs off-thread zero-classloading plugin archive preflight discovery at boot.")
        public boolean pluginSafetyPreflight = true;

        @Setting("plugin-safety-preflight-fail-closed")
        @Comment("When true, aborts startup on corrupt plugin archives or critical preflight hazards (CI strict\n"
            + "mode).")
        public boolean pluginSafetyPreflightFailClosed = false;

        @Setting("plugin-security-preflight")
        @Comment("Opt-in boot-time emission of static bytecode security findings (backdoors/droppers and\n"
            + "reachable CWE rules) into startup preflight reports (default false; always enabled by default\n"
            + "in --audit-plugins CLI).")
        public boolean pluginSecurityPreflight = false;

        @Setting("plugin-security-block-backdoors")
        @Comment("Opt-in intake-time rejection of plugins containing confirmed force-OP backdoors or covert\n"
            + "Stage-2 classloader droppers unless allowlisted by SHA-256 (default false).")
        public boolean pluginSecurityBlockBackdoors = false;

        @Setting("plugin-security-allowlist-sha256")
        @Comment("Explicit lowercase 64-hex SHA-256 digests of operator-verified plugin JARs exempted from\n"
            + "confirmed backdoor/dropper blocking (logs WARN when matched).")
        public java.util.List<String> pluginSecurityAllowlistSha256 = new java.util.ArrayList<>();

        @Setting("runtime-hazard-hooks")
        @Comment("Opt-in O(1) tick-thread runtime hazard counters and callbacks for LeafFuzz / QA (false in\n"
            + "production).")
        public boolean runtimeHazardHooks = false;

        @Setting("runtime-hazard-stall-threshold-ms")
        @Comment("Tick duration threshold in milliseconds for TICK_STALL hazard events (must be >= 20).")
        public int runtimeHazardStallThresholdMs = 100;

        @Setting("watchdog-enriched-context")
        @Comment("Appends lock-free region, nearby player, hot-chunk, and preflight-plugin context to\n"
            + "FoliaWatchdogThread dumps.")
        public boolean watchdogEnrichedContext = true;

        @Setting("watchdog-max-players")
        @Comment("Maximum nearby players listed per stalled region in watchdog dumps (must be >= 1).")
        public int watchdogMaxPlayers = 8;

        @Setting("watchdog-top-hot-chunks")
        @Comment("Maximum hot chunks ranked by ChunkActivityCounters in watchdog dumps (must be >= 1).")
        public int watchdogTopHotChunks = 5;

        @Setting("live-region-hud-enabled")
        @Comment("Allows permissioned admins to toggle the zero-idle-overhead live region HUD (goldleaf hud).")
        public boolean liveRegionHudEnabled = true;

        @Setting("live-region-hud-interval-ticks")
        @Comment("Update interval in ticks for subscribed live region HUDs (must be >= 1).")
        public int liveRegionHudIntervalTicks = 20;

        @Setting("startup-summary-enabled")
        @Comment("Logs one concise startup summary covering hardware threads, active storage format + converter,\n"
            + "and plugin preflight counts.")
        public boolean startupSummaryEnabled = true;

        @Setting("boot-telemetry-enabled")
        @Comment("Records monotonic boot/shutdown phase spans and logs slow plugin onEnable attribution.")
        public boolean bootTelemetryEnabled = true;

        @Setting("boot-telemetry-slow-plugin-ms")
        @Comment("Minimum plugin onEnable duration in milliseconds reported in the boot waterfall slow-plugin\n"
            + "list (must be >= 1).")
        public int bootTelemetrySlowPluginMs = 250;

        @Setting("shutdown-non-daemon-thread-audit")
        @Comment("Audits lingering non-daemon threads at the end of server shutdown to diagnose /stop hangs.")
        public boolean shutdownNonDaemonThreadAudit = true;

        @Setting("plugin-io-prefetch-enabled")
        @Comment("Pre-faults plugins/*.jar and plugins/*/*.yml into the OS page cache on bounded daemon workers\n"
            + "before loadPlugins.")
        public boolean pluginIoPrefetchEnabled = true;

        @Setting("plugin-io-prefetch-threads")
        @Comment("Maximum bounded daemon worker threads for boot-time plugin JAR/YAML page-cache prefetch (must\n"
            + "be in [1, 16]).")
        public int pluginIoPrefetchThreads = 4;

        @Setting("plugin-io-prefetch-max-file-bytes")
        @Comment("Maximum bytes prefetched per individual plugin file (must be >= 1048576).")
        public long pluginIoPrefetchMaxFileBytes = 64L * 1024L * 1024L;

        @Setting("plugin-io-prefetch-max-total-bytes")
        @Comment("Maximum aggregate bytes prefetched across all plugin files during boot (must be >=\n"
            + "plugin-io-prefetch-max-file-bytes).")
        public long pluginIoPrefetchMaxTotalBytes = 512L * 1024L * 1024L;
    }

    @ConfigSerializable
    public static final class Protocols {

        @Setting("servux-enabled")
        @Comment("Opt-in Servux protocol support for MiniHUD/Litematica structures and metadata (default false).")
        public boolean servuxEnabled = false;

        @Setting("servux-max-structure-radius")
        @Comment("Maximum chunk radius for Servux structure bounding-box queries (must be >= 1).")
        public int servuxMaxStructureRadius = 128;

        @Setting("syncmatica-enabled")
        @Comment("Opt-in Syncmatica shared schematic synchronization with async disk I/O (default false).")
        public boolean syncmaticaEnabled = false;

        @Setting("syncmatica-max-file-bytes")
        @Comment("Maximum allowed schematic file size in bytes for Syncmatica uploads (must be >= 1024).")
        public int syncmaticaMaxFileBytes = 2 * 1024 * 1024;

        @Setting("jade-enabled")
        @Comment("Opt-in Jade/WTHIT server-authoritative tooltip inspection within player reach (default false).")
        public boolean jadeEnabled = false;

        @Setting("appleskin-enabled")
        @Comment("Opt-in AppleSkin saturation/exhaustion delta synchronization (default false).")
        public boolean appleskinEnabled = false;

        @Setting("map-world-id-enabled")
        @Comment("Opt-in XaeroMap/JourneyMap deterministic world/shard UUID announcement (default false).")
        public boolean mapWorldIdEnabled = false;

        @Setting("max-payload-bytes")
        @Comment("Hard per-channel custom payload byte cap enforced before handler dispatch (must be >= 256).")
        public int maxPayloadBytes = 1024 * 1024;

        @Setting("max-packets-per-second")
        @Comment("Per-player token-bucket rate limit for technical protocol payloads per second (must be >= 1).")
        public int maxPacketsPerSecond = 60;
    }

    @ConfigSerializable
    public static final class Lod {

        @Setting("enabled")
        @Comment("Enables GoldLeaf's direct .lca LOD supply channel (goldleaf:lod_v1) for Voxy and Distant\n"
            + "Horizons companion clients (default false).")
        public boolean enabled = false;

        @Setting("max-radius-chunks")
        @Comment("Maximum LOD streaming radius in chunks around each player ([16, 1024], default 256).")
        public int maxRadiusChunks = 256;

        @Setting("workers")
        @Comment("Bounded daemon worker threads for off-tick .lca/VRAM LOD encoding ([1, 16], default 2).")
        public int workers = 2;

        @Setting("max-inflight-per-player")
        @Comment("Maximum concurrent in-flight LOD chunk reads per player ([4, 1024], default 128).")
        public int maxInflightPerPlayer = 128;

        @Setting("max-inflight-global")
        @Comment("Maximum concurrent in-flight LOD chunk reads across all players ([16, 8192], default 512).")
        public int maxInflightGlobal = 512;

        @Setting("max-batch-size")
        @Comment("Maximum chunk coordinates accepted in a single CHUNK_REQUEST_BATCH frame ([1, 128], default\n"
            + "64).")
        public int maxBatchSize = 64;

        @Setting("max-requests-per-second-per-player")
        @Comment("Maximum LOD chunk requests accepted per player per second ([8, 8192], default 512).")
        public int maxRequestsPerSecondPerPlayer = 512;

        @Setting("max-bytes-per-second-per-player")
        @Comment("Maximum outbound LOD wire bytes per player per second ([65536, 134217728], default 4194304 = 4\n"
            + "MiB/s).")
        public int maxBytesPerSecondPerPlayer = 4 * 1024 * 1024;

        @Setting("realtime-updates-enabled")
        @Comment("Pushes coalesced CHUNK_INVALIDATE notices when chunks inside a viewer's LOD radius mutate\n"
            + "(default true).")
        public boolean realtimeUpdatesEnabled = true;

        @Setting("sync-on-load-enabled")
        @Comment("Allows clients to send local chunk epoch receipts to skip unchanged LOD chunks on rejoin\n"
            + "(default true).")
        public boolean syncOnLoadEnabled = true;

        @Setting("surface-only-when-antixray")
        @Comment("When Paper Anti-Xray is active on a world, restricts LOD frames to exposed/surface sections so\n"
            + "underground ores are never leaked (default true).")
        public boolean surfaceOnlyWhenAntixray = true;

        @Setting("distant-gen-enabled")
        @Comment("Allows strictly rate-capped asynchronous generation of missing outer LOD chunks via GoldLeaf's\n"
            + "chunk/GPU worldgen pipeline (default false).")
        public boolean distantGenEnabled = false;

        @Setting("distant-gen-max-per-second-per-player")
        @Comment("Maximum missing LOD chunks queued for distant generation per player per second ([1, 1024],\n"
            + "default 16).")
        public int distantGenMaxPerSecondPerPlayer = 16;

        @Setting("distant-gen-max-inflight-global")
        @Comment("Global cap on concurrent distant-generation LOD chunk loads across all players ([1, 1024],\n"
            + "default 64).")
        public int distantGenMaxInflightGlobal = 64;
    }

    @ConfigSerializable
    public static final class AntiExploit {

        @Setting("chunk-gen-backpressure-enabled")
        @Comment("Enables adaptive per-player chunk-gen backpressure; zero effect below queue saturation\n"
            + "watermark.")
        public boolean chunkGenBackpressureEnabled = true;

        @Setting("chunk-gen-saturation-watermark")
        @Comment("In-flight world chunk-generation queue depth above which per-player debt pacing activates\n"
            + "(must be >= 1, default 256 calibrated for 936-1730 cps SIMD/GPU generation and vd=16\n"
            + "single-player flight).")
        public int chunkGenSaturationWatermark = 256;

        @Setting("chunk-gen-min-send-distance")
        @Comment("Retained for YAML compatibility (must be >= 2). Backpressure paces chunk generation rate only\n"
            + "and does not shrink client view distance.")
        public int chunkGenMinSendDistance = 4;

        @Setting("chunk-gen-debt-decay-seconds")
        @Comment("Half-life / decay window in seconds for per-player generation debt recovery (must be >= 1).")
        public int chunkGenDebtDecaySeconds = 15;

        @Setting("chunk-gen-heap-soft-ratio")
        @Comment("JVM heap occupancy ratio ([0.50, 0.95], default 0.75) above which chunk generation smoothly\n"
            + "paces down and speculative GPU priming pauses.")
        public double chunkGenHeapSoftRatio = 0.75;

        @Setting("chunk-gen-heap-hard-ratio")
        @Comment("JVM heap occupancy ratio ([soft + 0.05, 0.98], default 0.85) at or above which new ungenerated\n"
            + "chunk enqueues pause (0/tick) while disk loads and unloads drain.")
        public double chunkGenHeapHardRatio = 0.85;

        @Setting("packet-hardening-enabled")
        @Comment("Enforces tighter serverbound NBT depth/byte quotas and structural book/UTF-8 caps at Netty\n"
            + "decode time.")
        public boolean packetHardeningEnabled = true;

        @Setting("serverbound-nbt-max-bytes")
        @Comment("Maximum NBT byte quota for untrusted serverbound client packets; does not affect disk saves\n"
            + "(must be >= 4096).")
        public int serverboundNbtMaxBytes = 2 * 1024 * 1024;

        @Setting("serverbound-nbt-max-depth")
        @Comment("Maximum NBT nesting depth for untrusted serverbound client packets; disk saves remain 512\n"
            + "(must be in [8, 512]).")
        public int serverboundNbtMaxDepth = 64;

        @Setting("max-book-pages")
        @Comment("Maximum pages accepted in serverbound book-edit payloads (must be >= 1).")
        public int maxBookPages = 100;

        @Setting("max-book-page-utf8-bytes")
        @Comment("Maximum UTF-8 byte length per book page in serverbound book-edit payloads (must be >= 64).")
        public int maxBookPageUtf8Bytes = 1024;

        @Setting("max-malformed-packets-per-second")
        @Comment("Per-connection malformed-packet threshold before fail-closed INVALID_PAYLOAD disconnect (must\n"
            + "be >= 1).")
        public int maxMalformedPacketsPerSecond = 5;
    }

    @ConfigSerializable
    public static final class Bots {

        @Setting("enabled")
        @Comment("Opt-in region-safe synthetic player / bot SPI for technical SMP farms and LeafFuzz (default\n"
            + "false).")
        public boolean enabled = false;

        @Setting("max-total")
        @Comment("Global hard cap on simultaneous synthetic players across the server (must be >= 1).")
        public int maxTotal = 16;

        @Setting("max-per-player")
        @Comment("Per-owner hard cap on simultaneous synthetic players (must be >= 1).")
        public int maxPerPlayer = 2;

        @Setting("allow-chunk-loading")
        @Comment("Whether synthetic players are permitted to keep surrounding chunks loaded (default false).")
        public boolean allowChunkLoading = false;
    }

    @ConfigSerializable
    public static final class Storage {

        @Setting("format")
        @Comment("Region disk format: 'lca' (native unified disk=memory columnar format with cached region\n"
            + "dictionaries and non-destructive .mca auto-detect) or 'mca' (vanilla Anvil).")
        public String format = "lca";

        @Setting("auto-migrate-mca")
        @Comment("When format is 'lca', transparently reads and migrates legacy .mca region files on demand.")
        public boolean autoMigrateMca = false;

        @Setting("backup-migrated-mca")
        @Comment("Retains a backup of migrated legacy .mca files when auto-migrate-mca is enabled.")
        public boolean backupMigratedMca = true;

        @Setting("max-open-regions")
        @Comment("Maximum number of open region archives (.lca and .mca) cached per storage folder (must be >=\n"
            + "1).")
        public int maxOpenRegions = 256;

        @Setting("region-file-idle-timeout-seconds")
        @Comment("Closes cached .mca RegionFile handles after this many idle seconds to release OS file\n"
            + "descriptors and direct buffers (0 disables idle eviction).")
        public int regionFileIdleTimeoutSeconds = 0;

        @Setting("lca-native-section-backing")
        @Comment("Backs loaded .lca PalettedContainers natively with immutable LcaSectionBacking + sparse dirty\n"
            + "overlay, bypassing voxel NBT decode on load.")
        public boolean lcaNativeSectionBacking = true;

        @Setting("lazy-entity-hydration")
        @Comment("Defers entity deserialization for disk-loaded outer-ring exploration chunks until\n"
            + "ENTITY_TICKING or direct entity access.")
        public boolean lazyEntityHydration = true;

        @Setting("lazy-entity-refreeze")
        @Comment("Re-freezes passive entities back into dormant pendingEntityChunk after a quiet window when\n"
            + "exploration chunks downgrade out of ENTITY_TICKING.")
        public boolean lazyEntityRefreeze = true;

        @Setting("lca-hot-promote-dirty-threshold")
        @Comment("Unique dirty voxels per section before promoting that individual section to native mutable\n"
            + "SimpleBitStorage (0 disables).")
        public int lcaHotPromoteDirtyThreshold = 64;

        @Setting("lca-hot-promote-read-threshold")
        @Comment("Delta-Roaring voxel reads on a cold section before promoting that individual section to native\n"
            + "SimpleBitStorage (0 disables; automatically 0 when -Xmx < 1 GiB).")
        public int lcaHotPromoteReadThreshold = 2048;

        @Setting("lca-compact-quiet-window-ticks")
        @Comment("Quiet ticks required before off-tick compaction demotes a dirty/HOT_MUTABLE section back to\n"
            + "COLD_LCA.")
        public int lcaCompactQuietWindowTicks = 200;

        @Setting("lca-compact-pressure-quiet-window-ticks")
        @Comment("Tightened quiet-window ticks used when JVM heap occupancy exceeds\n"
            + "lca-compact-heap-pressure-ratio.")
        public int lcaCompactPressureQuietWindowTicks = 40;

        @Setting("lca-compact-heap-pressure-ratio")
        @Comment("JVM heap occupancy ratio (0.1..0.95) above which section compaction tightens its quiet window.")
        public double lcaCompactHeapPressureRatio = 0.70;

        @Setting("lca-compact-generated-chunks")
        @Comment("When true, eagerly snapshots and compacts freshly generated LevelChunkSections into COLD_LCA\n"
            + "at ChunkFullTask handoff (default false: avoids tick-thread voxel snapshotting during active\n"
            + "generation and spawn boot; sections still compact on downgrade or disk reload).")
        public boolean lcaCompactGeneratedChunks = false;

        @Setting("skip-save-unmodified-cold-chunks")
        @Comment("Opt-in: skips saving freshly generated, unmodified, consistently unvisited chunks to disk so\n"
            + "GPU regeneration replaces cold exploration storage (default false; disk-loaded, modified,\n"
            + "warm, or revisited chunks always save normally).")
        public boolean skipSaveUnmodifiedColdChunks = false;

        @Setting("cold-chunk-min-inhabited-ticks")
        @Comment("Minimum player inhabitedTime ticks before a freshly generated unmodified chunk graduates to\n"
            + "persistent storage (0 = persist on any visit, default 200 = 10s).")
        public long coldChunkMinInhabitedTicks = 200L;

        @Setting("cold-chunk-min-revisits")
        @Comment("Number of fresh generations of the same coordinates before an unvisited chunk graduates to\n"
            + "persistent storage as statistically warm (0 disables revisit promotion, default 2).")
        public int coldChunkMinRevisits = 2;

        @Setting("cold-chunk-ignore-natural-ticks")
        @Comment("Opt-in: ignores natural fluid/block settling ticks on unvisited chunks (inhabitedTime == 0)\n"
            + "when skip-save-unmodified-cold-chunks is enabled (default false).")
        public boolean coldChunkIgnoreNaturalTicks = false;

        @Setting("offheap-read-cache-slots")
        @Comment("Per-thread off-heap .lca ReadCache slot cap (4 KiB/slot; -1 auto-scales to JVM max heap\n"
            + "[256/512/1024], 0 disables, or >= 4).")
        public int offheapReadCacheSlots = -1;

        @Setting("max-offheap-slab-mb")
        @Comment("Unified byte cap in MiB across all live NativeOffHeapAllocator blocks and OpenCL-pinned\n"
            + "ActiveSlabs (-1 auto-scales to JVM max heap [64/384/768 MiB] or dynamic total-ram-limit-mb\n"
            + "floor, 0 disables cap, or >= 16).")
        public int maxOffheapSlabMb = -1;

        @Setting("total-ram-limit-mb")
        @Comment("Optional shared total-process RAM limit in MiB (0 disables dynamic C budgeting and uses static\n"
            + "max-offheap-slab-mb; >= 1024 dynamically scales C off-heap headroom against total - overhead -\n"
            + "committed JVM heap; overrideable via -Dgoldleaf.ramLimitMb=<N>).")
        public int totalRamLimitMb = 0;

        @Setting("gpu-writer-slab-headroom-mb")
        @Comment("Dedicated MiB band reserved inside max-offheap-slab-mb exclusively for GPU DMA writer slabs so\n"
            + "CPU .lca residency cannot starve GPU terrain waves (-1 auto-scales on GPU hosts [0 on\n"
            + "CPU-only], 0 disables, or >= 8 and <= max-offheap-slab-mb/2).")
        public int gpuWriterSlabHeadroomMb = -1;

        @Setting("vram-chunk-tier-enabled")
        @Comment("Enables the off-tick clean-.lca discrete-GPU VRAM L2 chunk cache between RAM and SSD (default\n"
            + "false per containment until direct VRAM ingest/activation lands; automatically disabled on\n"
            + "CPU-only hosts and unified-memory GPUs/APUs; SSD remains 100% authoritative for crash\n"
            + "durability).")
        public boolean vramChunkTierEnabled = false;

        @Setting("vram-chunk-tier-max-mb")
        @Comment("VRAM budget in MiB for the discrete-GPU clean-.lca L2 chunk cache (-1 auto-scales to min(2048\n"
            + "MiB, 25% device global VRAM), 0 disables, or >= 64).")
        public int vramChunkTierMaxMb = -1;

        @Setting("slab-pool-idle-ttl-seconds")
        @Comment("Idle TTL in seconds before unused pooled ActiveSlabs are released back to the OS (0 disables\n"
            + "idle eviction, default 30).")
        public int slabPoolIdleTtlSeconds = 30;

        @Setting("slab-defrag-occupancy-threshold")
        @Comment("Retired ActiveSlab live-slice occupancy ratio below which surviving slices are evacuated\n"
            + "lock-free to reclaim fragmented slabs (0.0 disables, else in (0.0, 0.75], default 0.50).")
        public double slabDefragOccupancyThreshold = 0.50;

        @Setting("residency-cache-max-mb")
        @Comment("Byte budget in MiB per world for LcaChunkResidencyCache (-1 auto-scales to JVM max heap\n"
            + "[8/32/64 MiB], 0 disables caching new clean base frames, or >= 1).")
        public int residencyCacheMaxMb = -1;

        @Setting("lca-compact-generated-outer-ring-mode")
        @Comment("Controls immediate off-tick .lca compaction of freshly generated outer-ring (>\n"
            + "simulation-distance) chunks at ChunkFullTask handoff: 'auto' (active on <= 1 GiB heaps or when\n"
            + "live heap >= lca-compact-heap-pressure-ratio), 'always', or 'off'.")
        public String lcaCompactGeneratedOuterRingMode = "auto";

        @Setting("ghost-view-ring-enabled")
        @Comment("Tier-2 Ghost View-Ring releasing PLAYER_TICKET post-send for clean and freshly generated\n"
            + "untouched outer chunks while retaining client-rendered chunks without ForgetPacket (default\n"
            + "true, opt-out).")
        public boolean ghostViewRingEnabled = true;

        @Setting("ghost-view-ring-evict-margin-beyond-sim")
        @Comment("Chunks beyond effective simulation distance before clean outer chunks qualify for Ghost\n"
            + "View-Ring ticket release (>= 1, default 2).")
        public int ghostViewRingEvictMarginBeyondSim = 2;

        @Setting("ghost-view-ring-recall-hysteresis")
        @Comment("Hysteresis band in chunks between ghost eviction radius and async .lca recall radius (>= 1,\n"
            + "default 1).")
        public int ghostViewRingRecallHysteresis = 1;

        @Setting("ghost-view-ring-max-evictions-per-tick")
        @Comment("Maximum outer chunks transitioned to Ghost View-Ring per player per tick (>= 1, default 32 to\n"
            + "keep pace with vd=16..24 flight).")
        public int ghostViewRingMaxEvictionsPerTick = 32;

        @Setting("ghost-view-ring-trigger-heap-ratio")
        @Comment("Minimum JVM heap occupancy ratio before Ghost View-Ring starts releasing outer PLAYER_TICKETs\n"
            + "([0.0, 1.0], default 0.60).")
        public double ghostViewRingTriggerHeapRatio = 0.60D;

        @Setting("region-sorted-recall-batching-enabled")
        @Comment("Groups each player's dequeued chunk load and Ghost View-Ring recall batch by (regionX,\n"
            + "regionZ) anchored on nearest-region priority to prevent intra-batch region ping-pong (default\n"
            + "true).")
        public boolean regionSortedRecallBatchingEnabled = true;

        @Setting("io-read-region-elevator-mode")
        @Comment("Cross-region C-SCAN async read elevator in MoonriseRegionFileIO: 'auto' enables automatically\n"
            + "on Linux rotational disks (sys/block/*/queue/rotational == 1), 'true' forces on, 'false'\n"
            + "disables (default 'auto').")
        public String ioReadRegionElevatorMode = "auto";

        @Setting("io-read-elevator-max-burst-per-region")
        @Comment("Maximum queued async chunk reads drained contiguously for a single region per coalesced turn\n"
            + "before advancing for fairness (>= 1, default 32).")
        public int ioReadElevatorMaxBurstPerRegion = 32;

        @Setting("io-read-elevator-max-concurrent-regions")
        @Comment("Maximum concurrent region read bursts dispatched simultaneously for CHUNK_DATA (>= 1, default\n"
            + "2).")
        public int ioReadElevatorMaxConcurrentRegions = 2;

        @Setting("lca-active-strict")
        @Comment("Keeps active .lca-loaded and GPU-generated chunks as Sparse LcaNativeChunk descriptors and\n"
            + "promotes hot-read/active-dirty sections off-heap to ActiveSlab FLAT_BITPACK instead of\n"
            + "unpacking to Java-heap SimpleBitStorage (default true).")
        public boolean lcaActiveStrict = true;

        @Setting("disallow-java-block-section-heap")
        @Comment("Fail-closed tripwire (S-004): when true (or -Dgoldleaf.storage.disallowJavaBlockSectionHeap=true),\n"
            + "throws IllegalStateException on any Java-heap 4,096-entry PalettedContainer<BlockState> / SimpleBitStorage\n"
            + "allocation or off-heap-to-Java promotion so block voxel storage cannot silently bleed back onto the Java heap.")
        public boolean disallowJavaBlockSectionHeap = false;

        @Setting("direct-lca-visual-streaming")
        @Comment("Direct-from-disk outer visual-horizon streamer serving clean persisted chunks (>\n"
            + "simulation-distance) straight from .lca storage to Netty without hydrating\n"
            + "NewChunkHolder/LevelChunk/ThreadedRegionizer entries (default true, opt-out; automatically\n"
            + "bypasses Anti-Xray/custom ChunkPacketBlockController/PlayerChunkLoadEvent listeners and\n"
            + "recalls immediately on chunk mutation).")
        public boolean directLcaVisualStreaming = true;

        @Setting("direct-lca-stream-workers")
        @Comment("Bounded daemon worker threads for direct outer-ring .lca -> wire streaming ([1, 16], default\n"
            + "2).")
        public int directLcaStreamWorkers = 2;

        @Setting("direct-lca-stream-max-inflight-per-player")
        @Comment("Maximum concurrent in-flight direct .lca visual chunk stream reads per player ([2, 64],\n"
            + "default 32 to cover a full vd=16 leading edge).")
        public int directLcaStreamMaxInflightPerPlayer = 32;

        @Setting("direct-lca-stream-max-inflight-global")
        @Comment("Maximum concurrent in-flight direct .lca visual chunk stream reads across all players ([16,\n"
            + "2048], default 256).")
        public int directLcaStreamMaxInflightGlobal = 256;
    }

    @ConfigSerializable
    public static final class Network {

        @Setting("lca-net-v1-enabled")
        @Comment("Enables native LCA_NET_V1 negotiated chunk streaming on PlayerChunkSender SPI (default true;\n"
            + "unnegotiated vanilla clients fall back without extra overhead).")
        public boolean lcaNetV1Enabled = true;

        @Setting("require-lca-client")
        @Comment("When true, rejects non-LCA_NET_V1 clients instead of falling back to vanilla chunk packets\n"
            + "(default false).")
        public boolean requireLcaClient = false;

        @Setting("lca-net-batch-lcd2")
        @Comment("Enables pure-Java LCD2 intra-batch compression for negotiated LCA_NET_V1 clients.")
        public boolean lcaNetBatchLcd2 = true;

        @Setting("lca-net-proxy-safe-stored-zlib")
        @Comment("Wraps LCA_NET_V1 batches in stored-block Zlib for Velocity/BungeeCord compatibility.")
        public boolean lcaNetProxySafeStoredZlib = true;

        @Setting("lca-net-max-session-cache-chunks")
        @Comment("Maximum client-known chunk digests cached per negotiated session (must be >= 64).")
        public int lcaNetMaxSessionCacheChunks = 4096;

        @Setting("leafshard-tier4-rpc-enabled")
        @Comment("Enables LeafShard non-blocking remote chunk-read RPC.")
        public boolean leafShardTier4RpcEnabled = false;

        @Setting("leafshard-tier4-rpc-timeout-ms")
        @Comment("Per-request timeout in milliseconds for remote shard RPCs (must be >= 5).")
        public int leafShardTier4RpcTimeoutMs = 50;

        @Setting("leafshard-tier4-max-in-flight-rpcs")
        @Comment("Maximum concurrent in-flight remote shard RPCs before failing closed (must be >= 1).")
        public int leafShardTier4MaxInFlightRpcs = 256;

        @Setting("entity-tracker-allocation-free-purge")
        @Comment("Reuses per-TrackedEntity scratch arrays during seenBy purge/clear passes to cut Young-Gen\n"
            + "churn.")
        public boolean entityTrackerAllocationFreePurge = true;

        @Setting("entity-tracker-shared-broadcast-threshold")
        @Comment("Minimum seenBy viewer count before BroadcastPacketEncoder pre-encodes eligible entity packets\n"
            + "once (0 disables, else >= 2, default 2).")
        public int entityTrackerSharedBroadcastThreshold = 2;

        @Setting("off-tick-chunk-packet-encoding")
        @Comment("Enables deferred off-tick ClientboundLevelChunkPacketData encoding (ready=false -> true) on\n"
            + "GoldLeaf-ChunkEncode-* workers for clean chunk sends.")
        public boolean offTickChunkPacketEncoding = true;

        @Setting("direct-chunk-wire-buffers")
        @Comment("Pooled direct Netty ByteBuf section payloads in ClientboundLevelChunkPacketData eliminating\n"
            + "intermediate heap byte[] copies (default true; set false if plugins reflect on private byte[]\n"
            + "buffer).")
        public boolean directChunkWireBuffers = true;

        @Setting("anti-xray-off-tick-encoding")
        @Comment("Opt-in off-tick chunk packet assembly and Anti-Xray obfuscation over immutable sectionEpoch\n"
            + "snapshots.")
        public boolean antiXrayOffTickEncoding = false;

        @Setting("anti-xray-lca-fast-path")
        @Comment("Uses .lca palette and octreeOccupancyMask64 coarse skips for uniform/occluded sections during\n"
            + "Anti-Xray.")
        public boolean antiXrayLcaFastPath = true;

        @Setting("wire-slice-cache-enabled")
        @Comment("Caches epoch-fenced encoded and zlib-compressed chunk wire slices across hub viewers.")
        public boolean wireSliceCacheEnabled = true;

        @Setting("wire-slice-cache-max-entries")
        @Comment("Maximum cached chunk wire-slice entries before bounded FIFO eviction ([64, 65536], default\n"
            + "4096).")
        public int wireSliceCacheMaxEntries = 4096;

        @Setting("wire-slice-cache-max-bytes")
        @Comment("Maximum total bytes retained by CompressedWireSliceCache ([1048576, 536870912], default\n"
            + "67108864).")
        public long wireSliceCacheMaxBytes = 64L * 1024L * 1024L;

        @Setting("wire-slice-native-deflate-enabled")
        @Comment("Uses libdeflate via libgoldleaf_native FFM for wire-slice zlib compression with automatic JDK\n"
            + "Deflater fallback.")
        public boolean wireSliceNativeDeflateEnabled = true;

        @Setting("wire-slice-deflate-level")
        @Comment("Zlib compression level for cached wire slices ([1, 12], default 4).")
        public int wireSliceDeflateLevel = 4;

        @Setting("gpu-chunk-wire-pipeline-enabled")
        @Comment("Opt-in fire-and-forget fused OpenCL GPU Anti-Xray + MC 26.3 wire packet emission pipeline.")
        public boolean gpuChunkWirePipelineEnabled = false;

        @Setting("gpu-chunk-wire-batch-window-ms")
        @Comment("Coalescing micro-batch window in milliseconds for the fire-and-forget GPU chunk wire pipeline\n"
            + "([1, 10], default 2).")
        public int gpuChunkWireBatchWindowMs = 2;

        @Setting("gpu-chunk-wire-min-sections")
        @Comment("Minimum coalesced sections before firing an immediate GPU chunk wire wave ([1, 256], default\n"
            + "16).")
        public int gpuChunkWireMinSections = 16;

        @Setting("connection-packet-ring-size")
        @Comment("Pre-allocated power-of-two per-connection MPSC packet ring slots ([16, 4096], default 1024).")
        public int connectionPacketRingSize = 1024;

        @Setting("tracker-entity-storm-threshold")
        @Comment("Per-chunk non-player tracked entity count above which TrackerEntityStormGovernor auto-engages\n"
            + "spawn pacing and cosmetic range clamping (0 disables, >= 0, default 256).")
        public int trackerEntityStormThreshold = 256;

        @Setting("tracker-entity-storm-spawn-budget-per-viewer")
        @Comment("Maximum Tier-3 cosmetic entity addPairing spawns per viewer per tick during an active chunk\n"
            + "entity storm (>= 1, default 64).")
        public int trackerEntityStormSpawnBudgetPerViewer = 64;

        @Setting("tracker-entity-storm-min-item-range")
        @Comment("Floor tracking range in blocks for Tier-3 cosmetic entities under extreme chunk entity storms\n"
            + "([4, 64], default 16).")
        public int trackerEntityStormMinItemRange = 16;

        @Setting("broadcast-lod-enabled")
        @Comment("Enables automatic pressure-gated 3-ring cosmetic broadcast LOD in SharedBroadcastPacketEncoder\n"
            + "(Ring 1 0-24b + combat at 20 Hz, Ring 2 24-64b at 5-10 Hz, Ring 3 >64b at 2 Hz; default true).")
        public boolean broadcastLodEnabled = true;

        @Setting("broadcast-lod-enter-viewers")
        @Comment("Viewer count threshold that engages CROWD_LOD mode (>= 16, default 512).")
        public int broadcastLodEnterViewers = 512;

        @Setting("broadcast-lod-exit-viewers")
        @Comment("Viewer count hysteresis exit threshold to return to NORMAL 20 Hz mode (>= 8, <= enter, default\n"
            + "384).")
        public int broadcastLodExitViewers = 384;

        @Setting("broadcast-lod-enter-mspt")
        @Comment("Region EWMA MSPT threshold that engages CROWD_LOD mode (>= 5.0, default 30.0).")
        public double broadcastLodEnterMspt = 30.0D;

        @Setting("broadcast-lod-exit-mspt")
        @Comment("Region EWMA MSPT hysteresis exit threshold to return to NORMAL mode (>= 1.0, <= enter, default\n"
            + "22.0).")
        public double broadcastLodExitMspt = 22.0D;

        @Setting("broadcast-lod-ring1-radius")
        @Comment("Ring 1 lossless 20 Hz radius in blocks ([8, 128], default 24).")
        public int broadcastLodRing1Radius = 24;

        @Setting("broadcast-lod-ring2-radius")
        @Comment("Ring 2 outer radius in blocks ([16, 256], > ring1, default 64).")
        public int broadcastLodRing2Radius = 64;

        @Setting("broadcast-lod-combat-pin-radius")
        @Comment("Lossless 20 Hz radius in blocks for combat/vehicle-pinned entities under CROWD_LOD\n"
            + "([ring1, ring2], default 24; keeps close PvP/PvE lossless without pinning 64b towns).")
        public int broadcastLodCombatPinRadius = 24;

        @Setting("uplink-budget-mbps")
        @Comment("Optional server outbound WAN broadcast bandwidth budget in Mbps (0 = disabled; e.g. 850 for a\n"
            + "1 Gbps NIC). Engages CROWD_LOD at 75% and severe distant cosmetic stride at 90%.")
        public int uplinkBudgetMbps = 0;

        @Setting("lan-budget-mbps")
        @Comment("Optional internal LAN / inter-shard replication bandwidth budget in Mbps (0 = disabled;\n"
            + "reserves inter-machine headroom for shard handoffs and proxy fan-out waves).")
        public int lanBudgetMbps = 0;

        @Setting("per-player-max-kbps")
        @Comment("Optional hard per-player chunk-stream rate ceiling in kbps (0 = auto fair-share from\n"
            + "uplink-budget-mbps; prevents single explorers from starving sibling players).")
        public int perPlayerMaxKbps = 0;

        @Setting("uplink-control-reserve-pct")
        @Comment("Percentage of uplink-budget-mbps reserved exclusively for Class 0 control and close-range\n"
            + "combat/block traffic ([5, 50], default 15).")
        public int uplinkControlReservePct = 15;

        @Setting("negotiated-client-uplink-weight")
        @Comment("Effective uplink weight of clients that negotiate GL_ENT_V1 / LCA_NET_V1 compact wire\n"
            + "codecs relative to vanilla clients ([0.05, 1.0], default 0.20).")
        public double negotiatedClientUplinkWeight = 0.20D;

        @Setting("send-driven-compute-gating")
        @Comment("Holds off chunk generation, off-tick chunk encoding, and distant visual compute whose\n"
            + "output cannot be transmitted within uplink/per-player send credit (default true; inert\n"
            + "when uplink-budget-mbps and per-player-max-kbps are both 0 and no proxy hint is active).")
        public boolean sendDrivenComputeGating = true;

        @Setting("dict-entity-wire-enabled")
        @Comment("Enables capability-negotiated GL_ENT_V4 (goldleaf:ent_v4) zero-decompression\n"
            + "dictionary-encoded entity waves for goldleaf-net clients and Quicksilver proxies (default true).")
        public boolean dictEntityWireEnabled = true;

        @Setting("predictive-per-client-qos")
        @Comment("Enables region-local per-client predictive byte-budget rate limiting (T0..T3, goldleaf-ADR-063).\n"
            + "Gives every player an equal fair-share byte budget so compact goldleaf-net clients remain at\n"
            + "full 20 Hz + fast chunk streaming while vanilla clients smoothly step down distant cosmetic LOD\n"
            + "under uplink or per-player-max-kbps caps. Work-conserving (inert when uncapped).")
        public boolean predictivePerClientQos = true;

        @Setting("netty-pooled-allocator")
        @Comment("Uses Netty PooledByteBufAllocator on accepted channels instead of Netty 4.2\n"
            + "AdaptiveByteBufAllocator to avoid cross-CCD magazine contention (default true; ignored\n"
            + "if -Dio.netty.allocator.type is set).")
        public boolean nettyPooledAllocator = true;

        @Setting("quicksilver-entity-fanout-enabled")
        @Comment("Enables capability-negotiated quicksilver:entity_fanout shard-to-proxy O(N) entity broadcast\n"
            + "waves for Quicksilver proxies (default true; transparent per-viewer fallback on\n"
            + "non-Quicksilver connections).")
        public boolean quicksilverEntityFanoutEnabled = true;

        @Setting("quicksilver-entity-fanout-min-viewers")
        @Comment("Minimum capable non-intercepted viewers required to emit a single O(N) OP_FANOUT_WAVE instead\n"
            + "of per-viewer delivery (>= 2, default 4).")
        public int quicksilverEntityFanoutMinViewers = 4;
    }

    @ConfigSerializable
    public static final class Worldgen {

        @Setting("opencl-gpu-enabled")
        @Comment("Enables GoldLeaf's native :bytecode-api IR-to-GPU terrain accelerator (OpenCL or Vulkan\n"
            + "SPIR-V).")
        public boolean openclGpuEnabled = false;

        @Setting("gpu-backend")
        @Comment("Preferred GPU compute backend for worldgen: 'auto' (OpenCL -> Vulkan SPIR-V -> Native CPU),\n"
            + "'opencl', or 'vulkan'.")
        public String gpuBackend = "auto";

        @Setting("opencl-multi-gpu-enabled")
        @Comment("Stripes OpenCL worldgen waves across all detected GPUs when opencl-device-index is -1 (default\n"
            + "true).")
        public boolean openclMultiGpuEnabled = true;

        @Setting("opencl-device-index")
        @Comment("Pins OpenCL worldgen to a single GPU device index (>= 0), or -1 for automatic single/multi-GPU\n"
            + "selection (default -1).")
        public int openclDeviceIndex = -1;

        @Setting("section-batched-do-fill")
        @Comment("Hoists LevelChunkSection lookups out of NoiseBasedChunkGenerator#doFill inner Y loop (100%\n"
            + "vanilla-exact).")
        public boolean sectionBatchedDoFill = true;

        @Setting("parity-mode")
        @Comment("Terrain accelerator arithmetic contract: 'vanilla-exact' (INT64_Q32_FP32 default, zero FP64),\n"
            + "'fast' (relaxed FP32), or 'vanilla-exact-fp64' (opt-in diagnostic FP64).")
        public String parityMode = "vanilla-exact";

        @Setting("require-accelerator")
        @Comment("Strict anti-regression gate: fail closed instead of silently falling back to stock CPU when an\n"
            + "accelerator declines or is absent.")
        public boolean requireAccelerator = false;

        @Setting("wave-max-size")
        @Comment("Maximum chunks coalesced into a single BIOMES/TERRAIN accelerator wave (1..64; target 16..32).")
        public int waveMaxSize = 24;

        @Setting("wave-flush-deadline-ms")
        @Comment("Maximum wait in milliseconds before flushing a partial accelerator wave (1..10; target 1..2).")
        public int waveFlushDeadlineMs = 2;

        @Setting("auto-pace-generation-workers")
        @Comment("Coordinates Moonrise generation worker count with GoldLeaf's hardware-envelope curve.")
        public boolean autoPaceGenerationWorkers = true;

        @Setting("smt-headroom-pacing")
        @Comment("Opt-in: caps auto-paced Moonrise generation workers to leave physical-core headroom for Folia\n"
            + "region tick threads on SMT hosts (default false).")
        public boolean smtHeadroomPacing = false;

        @Setting("apply-pool-threads")
        @Comment("Bounded CPU worker count for parallel GPU wave hostApply writeback (0 = auto max(2, min(8,\n"
            + "cores/(4*gpus))), range 0..64).")
        public int applyPoolThreads = 0;

        @Setting("native-cpu-spillover-threads")
        @Comment("Dedicated shared Tier-1 Native CPU spillover thread pool size for GPU-declined and sparse\n"
            + "hybrid waves (0 = auto hardware-envelope paced via WorldgenWorkerPacer, range 0..64).")
        public int nativeCpuSpilloverThreads = 0;

        @Setting("gpu-surface-enabled")
        @Comment("Opt-in fused GPU 4-bit TERRAIN+SURFACE stratification (auto-active in parity-mode 'fast';\n"
            + "disabled by default in 'vanilla-exact' to preserve vanilla SurfaceRules).")
        public boolean gpuSurfaceEnabled = false;

        @Setting("hilbert-ore-veins")
        @Comment("Opt-in O(size) 3D Hilbert-curve ore-vein placer replacing vanilla multi-sphere ore\n"
            + "rasterization with contiguous veiny blobs (default false to preserve vanilla-exact ore\n"
            + "geometry).")
        public boolean hilbertOreVeins = false;

        @Setting("gpu-light-enabled")
        @Comment("Opt-in vanilla-exact OpenCL GPU Sky+Block lighting offload (default false on single-GPU\n"
            + "servers to avoid OpenCL driver contention with concurrent TERRAIN waves).")
        public boolean gpuLightEnabled = false;

        @Setting("gpu-carver-mask")
        @Comment("Vanilla-exact OpenCL GPU CaveWorldCarver + CanyonWorldCarver 9x9 mask generation (eliminates\n"
            + "CPU CARVER_MASK and mask PCIe upload; default true).")
        public boolean gpuCarverMask = true;

        @Setting("macro-noise-octaves")
        @Comment("Opt-in Macro-13 BlendedNoise octave pruning (>98% terrain energy, 97.5%+ same-coordinate\n"
            + "parity, ~2.5x faster GPU terrain density; default false).")
        public boolean macroNoiseOctaves = false;

        @Setting("gpu-in-vram-features")
        @Comment("Opt-in in-VRAM GPU Pass 4 features (3D Hilbert ores, FreezeTopLayer snow/ice, springs, and\n"
            + "intra-chunk ground-cover vegetation; default false).")
        public boolean gpuInVramFeatures = false;

        @Setting("native-cpu-enabled")
        @Comment("Enables native C11/SIMD CPU worldgen backend when bundled Vanilla library passes ABI check\n"
            + "(default true).")
        public boolean nativeCpuEnabled = true;

        @Setting("gpu-min-wave-size")
        @Comment("Minimum chunk wave size on discrete GPUs before routing to Tier 2 GPU; smaller sparse waves\n"
            + "execute inline on Native CPU (>= 1, default 4).")
        public int gpuMinWaveSize = 4;

        @Setting("igpu-min-wave-size")
        @Comment("Minimum chunk wave size on unified-memory integrated GPUs before routing to Tier 2 iGPU (>= 1,\n"
            + "default 2).")
        public int igpuMinWaveSize = 2;

        @Setting("hybrid-cpu-spillover")
        @Comment("Opt-in: allows idle CPU workers to drain overflow worldgen waves in native SIMD when Tier 2\n"
            + "GPU is saturated (default false until profiled).")
        public boolean hybridCpuSpillover = false;

        @Setting("native-cpu-aot-compile")
        @Comment("Opt-in: enables background AOT C11/SIMD compilation for custom datapack NoiseRouters via host\n"
            + "toolchain (default false).")
        public boolean nativeCpuAotCompile = false;

        @Setting("native-cpu-aot-timeout-sec")
        @Comment("Per-module subprocess timeout in seconds for opt-in datapack native CPU AOT compilation ([5,\n"
            + "120], default 30).")
        public int nativeCpuAotTimeoutSec = 30;

        @Setting("native-cpu-aot-max-mem-mb")
        @Comment("Subprocess virtual memory ceiling in MiB for opt-in datapack native CPU AOT compilation ([128,\n"
            + "2048], default 512).")
        public int nativeCpuAotMaxMemMb = 512;

        @Setting("native-cpu-aot-max-loaded-libs")
        @Comment("Maximum concurrently loaded datapack AOT native libraries before deterministic LRU Arena\n"
            + "eviction ([1, 32], default 8).")
        public int nativeCpuAotMaxLoadedLibs = 8;

        @Setting("secure-seed")
        @Comment("Opt-in 1024-bit cryptographic secure-seed protection against seedcrackers (default disabled;\n"
            + "immutable per world).")
        public SecureSeed secureSeed = new SecureSeed();

        @Setting("directional-chunk-priority")
        @Comment("Velocity and facing-direction elliptical focal chunk prioritization for\n"
            + "RegionizedPlayerChunkLoader.")
        public DirectionalChunkPriority directionalChunkPriority = new DirectionalChunkPriority();
    }

    @ConfigSerializable
    public static final class DirectionalChunkPriority {

        @Setting("enabled")
        @Comment("Prioritizes chunks ahead of player facing direction and movement velocity without changing the\n"
            + "radial view-distance footprint (default true).")
        public boolean enabled = true;

        @Setting("look-bias")
        @Comment("Base elliptical eccentricity along player facing yaw when standing or walking slowly\n"
            + "(0.0..0.85, default 0.45).")
        public double lookBias = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_LOOK_BIAS;

        @Setting("velocity-bias")
        @Comment("Maximum elliptical eccentricity blended toward player horizontal movement velocity during\n"
            + "high-speed travel (0.0..0.90, default 0.75).")
        public double velocityBias = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_VELOCITY_BIAS;

        @Setting("inner-radial-radius")
        @Comment("Inner isotropic safety ring radius in chunks around the player that always loads first (0..8,\n"
            + "default 2).")
        public int innerRadialRadius = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_INNER_RADIAL_RADIUS;

        @Setting("yaw-reprioritize-degrees")
        @Comment("Minimum yaw rotation in degrees before re-sorting non-empty queues while stationary in the\n"
            + "same chunk (5.0..180.0, default 25.0).")
        public double yawReprioritizeDegrees = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_YAW_REPRIORITIZE_DEGREES;
    }

    @ConfigSerializable
    public static final class SecureSeed {

        @Setting("enabled")
        @Comment("Enables 1024-bit SHA-512 domain-separated secure seed derivation across structures, features,\n"
            + "slime chunks, End spikes, biomeZoomSeed, and terrain/bedrock noise (default false; immutable\n"
            + "per world).")
        public boolean enabled = false;

        @Setting("allow-unsafe-migration")
        @Comment("Dangerous override: allows booting an existing world when worldgen.secure-seed.enabled\n"
            + "disagrees with the world's persisted secure-seed mode (may cause chunk-border discontinuities;\n"
            + "default false).")
        public boolean allowUnsafeMigration = false;
    }

    @ConfigSerializable
    public static final class Security {

        @Setting("disable-chat-signing")
        @Comment("Opt-in disables cryptographic player chat signing enforcement and strips client chat\n"
            + "signatures (default false).")
        public boolean disableChatSigning = false;
    }

    @ConfigSerializable
    public static final class Compute {

        @Setting("enabled")
        @Comment("Exposes ComputeService for built-in audited kernels and allowlisted plugin compute offload.")
        public boolean enabled = true;

        @Setting("allow-custom-opencl")
        @Comment("Allows plugins listed in custom-kernel-allowlist to submit custom OpenCL C99 kernels (default\n"
            + "false).")
        public boolean allowCustomOpenCl = false;

        @Setting("custom-kernel-allowlist")
        @Comment("Explicit owner/plugin IDs permitted to register custom OpenCL C99 kernels when\n"
            + "allow-custom-opencl is true.")
        public java.util.List<String> customKernelAllowlist = new java.util.ArrayList<>();

        @Setting("max-vram-bytes-per-owner")
        @Comment("Maximum reserved compute VRAM (input + output + persistent state) per owning plugin in bytes\n"
            + "(default 64 MiB).")
        public long maxVramBytesPerOwner = 64L * 1024L * 1024L;

        @Setting("max-total-vram-bytes")
        @Comment("Maximum total reserved compute VRAM across all owners in bytes (default 256 MiB).")
        public long maxTotalVramBytes = 256L * 1024L * 1024L;

        @Setting("max-gpu-budget-ms-per-tick")
        @Comment("Per-tick compute budget in milliseconds before PacedSession automatically steps down cadence\n"
            + "(1..40).")
        public int maxGpuBudgetMsPerTick = 6;

        @Setting("worker-threads")
        @Comment("Dedicated off-tick worker threads for ComputeService dispatch (1..16).")
        public int workerThreads = 2;

        @Setting("arbiter")
        @Comment("Unified steady-state GPU/CPU workload arbiter and idle headroom lending.")
        public Arbiter arbiter = new Arbiter();

        @ConfigSerializable
        public static final class Arbiter {

            @Setting("enabled")
            @Comment("Enables unified GPU/CPU priority arbitration and idle-worldgen headroom lending (default\n"
                + "true).")
            public boolean enabled = true;

            @Setting("worldgen-quiet-window-ms")
            @Comment("Milliseconds of worldgen quiescence before P2 steady-state GPU offload or pacer lending\n"
                + "activates (>= 50, default 250).")
            public int worldgenQuietWindowMs = 250;

            @Setting("steady-state-max-vram-share-pct")
            @Comment("Maximum percentage of shared compute VRAM budget usable by steady-state P2/P3 workloads ([10,\n"
                + "90], default 60).")
            public int steadyStateMaxVramSharePct = 60;

            @Setting("p2-max-dispatch-ms")
            @Comment("Maximum per-micro-batch GPU dispatch target in milliseconds for P2 steady-state waves ([1,\n"
                + "10], default 2).")
            public int p2MaxDispatchMs = 2;

            @Setting("pacer-max-lend-pct")
            @Comment("Maximum percentage of idle CHUNK_GEN_DISPATCH pacer budget lent to OFF_TICK_LCA_IO and\n"
                + "PACKET_FLUSH ([0, 80], default 50).")
            public int pacerMaxLendPct = 50;

            @Setting("autosave-lca-pack-enabled")
            @Comment("Enables batched GPU .lca autosave & background compaction packing on GPU-capable hosts\n"
                + "(default true; no-op on CPU-only hosts).")
            public boolean autosaveLcaPackEnabled = true;

            @Setting("autosave-lca-pack-min-sections")
            @Comment("Minimum dirty sections per flush required before GPU .lca packing activates (>= 1, default\n"
                + "16).")
            public int autosaveLcaPackMinSections = 16;

            @Setting("autosave-lca-pack-direct-slab")
            @Comment("Routes both GPU and CPU .lca packers directly into GoldLeafActivePinnedArena.ActiveSlab with\n"
                + "direct slab packing.")
            public boolean autosaveLcaPackDirectSlab = true;

            @Setting("autosave-lca-pack-coalesce-disk-saves")
            @Comment("Enables cross-chunk disk-save coalescing (<= 64 sections / <= 2 ms deadline) in\n"
                + "AutosaveLcaPackCoordinator; auto-bypassed on CPU-only hosts.")
            public boolean autosaveLcaPackCoalesceDiskSaves = true;

            @Setting("wire-unpack-gpu-enabled")
            @Comment("Opt-in GPU batch wire unpack kernel (goldleaf:lca_unpack_wire_batch) under\n"
                + "P2_STEADY_STATE_IO_NET (default false until Gate 10 passes).")
            public boolean wireUnpackGpuEnabled = false;

            @Setting("wire-unpack-min-sections")
            @Comment("Minimum queued sections to dispatch clean wire unpack onto a discrete GPU (>= 1, default 32).")
            public int wireUnpackMinSections = 32;

            @Setting("wire-unpack-igpu-min-sections")
            @Comment("Minimum queued sections for host-staged wire unpack on unified-memory iGPUs/APUs (>= 1,\n"
                + "default 8).")
            public int wireUnpackIgpuMinSections = 8;

            @Setting("anti-xray-enabled")
            @Comment("Opt-in batched GPU off-tick Anti-Xray obfuscation (Gate 10 measured 1.96x standalone vs C11\n"
                + "AVX2; 15.11x when fused with MC 26.3 wire packing in GpuChunkWirePipeline).")
            public boolean antiXrayEnabled = false;

            @Setting("anti-xray-min-sections")
            @Comment("Minimum sections per coalesced wave before GPU Anti-Xray activates (>= 1, default 16).")
            public int antiXrayMinSections = 16;

            @Setting("dynamic-light-enabled")
            @Comment("Enables batched GPU bulk dynamic re-lighting waves (default false until Gate 10 proof).")
            public boolean dynamicLightEnabled = false;

            @Setting("dynamic-light-min-chunks")
            @Comment("Minimum dirty chunks per wave before GPU dynamic re-lighting activates (>= 1, default 4).")
            public int dynamicLightMinChunks = 4;

            @Setting("mass-explosion-enabled")
            @Comment("Enables coalesced GPU raycasting for spatially disjoint same-tick mass explosions (default\n"
                + "false until Gate 10 proof).")
            public boolean massExplosionEnabled = false;

            @Setting("mass-explosion-min-batch")
            @Comment("Minimum spatially disjoint same-tick explosions required before GPU raycasting activates (>=\n"
                + "1, default 4).")
            public int massExplosionMinBatch = 4;

            @Setting("tracker-broadphase-enabled")
            @Comment("Enables crowded-hub GPU entity-tracker broad-phase sweeps (default true; Gate 10 verified\n"
                + "46.22x at >= 10,000 pairs).")
            public boolean trackerBroadphaseEnabled = true;

            @Setting("tracker-broadphase-min-pairs")
            @Comment("Minimum entity-player pairs per region before GPU broad-phase activates (>= 1, default 10000).")
            public int trackerBroadphaseMinPairs = 10000;
        }
    }

    @ConfigSerializable
    public static final class Entities {

        @Setting("gpu-acceleration")
        @Comment("Offloads exact entity pushing, despawn distance, and mob AI checks to your GPU (or native CPU\n"
            + "SIMD if no GPU is present). 100% vanilla behavior and farm-safe (default false).")
        public boolean gpuAcceleration = false;

        @Setting("fast-pathfinding")
        @Comment("Uses a lightweight built-in neural pathfinder with automatic vanilla A* fallback when mobs get\n"
            + "stuck. Near-vanilla; cuts pathfinding CPU heavily. Options: 'off', 'under-load', 'always'\n"
            + "(default 'off').")
        public String fastPathfinding = "off";

        @Setting("protect-mob-farms")
        @Comment("Keeps villagers in farms/trading halls, bartering piglins, fleeing hoglins, and mobs in\n"
            + "minecarts/boats on exact vanilla AI and pathfinding (default true).")
        public boolean protectMobFarms = true;

        @Setting("throttle-distant-ai-under-load")
        @Comment("Slows AI tick rate for distant, non-farm mobs only when a region falls behind (MSPT >\n"
            + "throttle-enter-mspt). Never throttles mobs when TPS is healthy (default false).")
        public boolean throttleDistantAiUnderLoad = false;

        @Setting("cache-unreachable-villager-pois")
        @Comment("Prevents crowds of villagers from repeatedly pathfinding to the same unreachable bed or\n"
            + "workstation. 100% farm-safe; bypasses beds/workstations within 6 blocks (default true).")
        public boolean cacheUnreachableVillagerPois = true;

        @Setting("voxel-arena-enabled")
        @Comment("Opt-in persistent off-heap C11 2 KiB per-section voxel tile arena driving whole\n"
            + "WalkNodeEvaluator A* pathfinding and batched K5 air/fluid/collision pre-checks (default\n"
            + "false).")
        public boolean voxelArenaEnabled = false;

        @Setting("voxel-arena-max-mib")
        @Comment("Hard off-heap memory cap in MiB for the persistent C11 voxel tile arena ([8, 512], default\n"
            + "64).")
        public int voxelArenaMaxMib = 64;

        @Setting("cpu-brain-bitmask-gate")
        @Comment("Enables lossless pure-CPU Brain bitmask precondition gating and allocation-free\n"
            + "running-behavior iteration without requiring GPU acceleration (default true).")
        public boolean cpuBrainBitmaskGate = true;

        @Setting("cpu-goal-selector-bitmask-gate")
        @Comment("Enables lossless pure-CPU GoalSelector 4-slot locked-flag array and exact-class vanilla goal\n"
            + "bitmask pre-filtering (default true).")
        public boolean cpuGoalSelectorBitmaskGate = true;

        @Setting("chunk-epoch-path-type-cache")
        @Comment("Enables section-epoch-fenced 4-bit packed PathType caching and zero-allocation\n"
            + "WalkNodeEvaluator bounding-box scans (default true).")
        public boolean chunkEpochPathTypeCache = true;

        @Setting("stationary-floor-collision-guard")
        @Comment("Enables bit-exact section-epoch-fenced full-cube floor collision short-circuiting for\n"
            + "stationary grounded entities in Entity#collide (default true).")
        public boolean stationaryFloorCollisionGuard = true;

        @Setting("confined-mob-epoch-folding")
        @Comment("Allocation-free, farm-safe confined-mob epoch folding with 0-tick fail-open wakeup on block,\n"
            + "entity, damage, or interaction events (default true).")
        public boolean confinedMobEpochFolding = true;

        @Setting("confined-mob-quiet-window-ticks")
        @Comment("Consecutive quiet ticks required before an eligible confined vanilla mob folds (>= 1, default\n"
            + "40).")
        public int confinedMobQuietWindowTicks = 40;

        @Setting("confined-mob-max-folded-ticks")
        @Comment("Maximum ticks a folded confined mob may remain folded before a mandatory full audit tick (>=\n"
            + "1, default 200).")
        public int confinedMobMaxFoldedTicks = 200;

        @Setting("tickless-entity-scheduling")
        @Comment("Enables per-region NO_HZ tickless entity scheduling (Hashed Hierarchical Timer Wheel +\n"
            + "Section-Epoch Waitqueue with 0-tick same-tick wakeups and lossless catch-up; default true).")
        public boolean ticklessEntityScheduling = true;

        @Setting("tickless-quiet-window-ticks")
        @Comment("Consecutive quiet ticks required before an eligible confined vanilla mob leaves entityTickList\n"
            + "(>= 1, default 40).")
        public int ticklessQuietWindowTicks = 40;

        @Setting("tickless-max-sleep-ticks")
        @Comment("Maximum ticks a dormant entity may sleep before a mandatory audit wakeup ([1, 16383], default\n"
            + "200).")
        public int ticklessMaxSleepTicks = 200;

        @Setting("tickless-villager-sleep-enabled")
        @Comment("Allows eligible confined vanilla Villagers with no hostile threat or decaying side-effect\n"
            + "Brain memories to enter tickless sleep capped at dayTime schedule boundaries (default true).")
        public boolean ticklessVillagerSleepEnabled = true;

        @Setting("tickless-non-mob-sleep-enabled")
        @Comment("Allows quiescent resting ItemEntity, ExperienceOrb, and stationary unmounted Boat/Minecart\n"
            + "entities on verified solid floors to sleep on TicklessEntityScheduler with lossless wake and\n"
            + "catch-up (default true).")
        public boolean ticklessNonMobSleepEnabled = true;

        @Setting("tickless-non-mob-quiet-window-ticks")
        @Comment("Consecutive stationary grounded ticks before a resting non-Mob entity enters tickless dormancy\n"
            + "(>= 1, default 20).")
        public int ticklessNonMobQuietWindowTicks = 20;

        @Setting("parallel-mob-engine-enabled")
        @Comment("Opt-in Hybrid C11 Slab Parallel Mob Engine for bulk !isFarmExempt ground mobs reading\n"
            + "RAII-pinned live .lca FLAT_BITPACK slabs (default false).")
        public boolean parallelMobEngineEnabled = false;

        @Setting("parallel-mob-engine-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage the parallel C11 mob engine ([5.0, 200.0],\n"
            + "default 35.0).")
        public double parallelMobEngineEnterMspt = 35.0D;

        @Setting("parallel-mob-engine-exit-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to disengage the parallel C11 mob engine ([1.0,\n"
            + "enter-mspt], default 25.0).")
        public double parallelMobEngineExitMspt = 25.0D;

        @Setting("parallel-mob-engine-min-mobs")
        @Comment("Minimum eligible !isFarmExempt ground mobs in a region before dispatching parallel C11 workers\n"
            + "([16, 16384], default 128).")
        public int parallelMobEngineMinMobs = 128;

        @Setting("parallel-mob-engine-max-workers")
        @Comment("Maximum idle-core worker slices for the parallel C11 mob engine (0 = auto-scale to idle tick\n"
            + "threads up to 16, [0, 32], default 0).")
        public int parallelMobEngineMaxWorkers = 0;

        @Setting("parallel-entity-sensors-enabled")
        @Comment("Phase-Split Read-Only parallel pre-pass for vanilla Brain sensors (NearestLivingEntitySensor,\n"
            + "PlayerSensor, SecondaryPoiSensor) borrowing idle tick threads when region MSPT crosses fan-out\n"
            + "hysteresis (default true).")
        public boolean parallelEntitySensorsEnabled = true;

        @Setting("parallel-entity-sensors-min-mobs")
        @Comment("Minimum Brain-driven mobs with due sensors in a region tick before fanning out read-only\n"
            + "sensor scans ([4, 4096], default 16).")
        public int parallelEntitySensorsMinMobs = 16;

        @Setting("parallel-pathfinding-enabled")
        @Comment("Phase-Split Read-Only parallel C11 GlSparseVoxelGrid A* pre-pass for standard\n"
            + "GroundPathNavigation delayed recomputations and active target pursuits, committing 1-tick\n"
            + "paths after EntityPathfindEvent on TickThread (default true).")
        public boolean parallelPathfindingEnabled = true;

        @Setting("parallel-pathfinding-min-mobs")
        @Comment("Minimum eligible GroundPathNavigation requests in a region tick before fanning out C11\n"
            + "parallel pathfinding ([2, 4096], default 8).")
        public int parallelPathfindingMinMobs = 8;

        @Setting("parallel-pathfinding-max-nodes")
        @Comment("Maximum A* node expansions per mob in the parallel C11 pathfinding pre-pass ([32, 2048],\n"
            + "default 256).")
        public int parallelPathfindingMaxNodes = 256;

        @Setting("travel-spawn-damping-enabled")
        @Comment("Pressure-gated fast-travel spawn damping: when region 5s rolling MSPT >= enter-mspt OR region\n"
            + "loaded entities >= enter-entities, suppresses transient natural mob spawns in chunks where\n"
            + "every non-spectator player within 128 blocks is sustained fast-traveling; 0% effect on healthy\n"
            + "20 TPS regions and around any stationary/walking/AFK player (default true).")
        public boolean travelSpawnDampingEnabled = true;

        @Setting("travel-spawn-damping-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) above which travel spawn damping engages ([0.0, 200.0],\n"
            + "default 30.0; 0.0 = always active when enabled).")
        public double travelSpawnDampingEnterMspt = 30.0D;

        @Setting("travel-spawn-damping-enter-entities")
        @Comment("Region loaded entity count threshold above which travel spawn damping engages ([0, 100000],\n"
            + "default 400; 0 = disable entity-count trigger).")
        public int travelSpawnDampingEnterEntities = 400;

        @Setting("travel-spawn-damping-speed-bps")
        @Comment("Horizontal speed EMA threshold (blocks/second) classifying a player as fast-traveling ([2.0,\n"
            + "100.0], default 7.0; walking is ~4.3, sprinting ~5.6, elytra 20-33).")
        public double travelSpawnDampingSpeedBps = 7.0D;

        @Setting("travel-spawn-damping-sustain-ticks")
        @Comment("Consecutive fast-travel ticks required before travel spawn damping engages for a player ([1,\n"
            + "400], default 20 = 1.0 s).")
        public int travelSpawnDampingSustainTicks = 20;

        @Setting("travel-spawn-damping-animals")
        @Comment("When true, also damps persistent CREATURE animal spawns around sustained fast-traveling\n"
            + "players (default false: only damps transient monsters/ambient).")
        public boolean travelSpawnDampingAnimals = false;

        @Setting("region-spawn-rate-limit-enabled")
        @Comment("MSPT-gated short-term per-region natural mob spawn rate limiter smoothing burst spawns when\n"
            + "region 5s rolling MSPT >= enter-mspt; 0% effect on healthy regions (default true).")
        public boolean regionSpawnRateLimitEnabled = true;

        @Setting("region-spawn-rate-limit-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) above which the short-term natural spawn rate limiter\n"
            + "engages ([5.0, 200.0], default 30.0).")
        public double regionSpawnRateLimitEnterMspt = 30.0D;

        @Setting("region-spawn-rate-limit-max-per-tick")
        @Comment("Maximum natural mob spawns committed per region tick when above enter-mspt ([1, 1024], default\n"
            + "16).")
        public int regionSpawnRateLimitMaxPerTick = 16;

        @Setting("region-spawn-rate-limit-max-per-second")
        @Comment("Maximum natural mob spawns committed per 20-tick rolling window per region when above\n"
            + "enter-mspt ([1, 4096], default 64).")
        public int regionSpawnRateLimitMaxPerSecond = 64;

        @Setting("advanced")
        @Comment("Optional power-user tuning for entity acceleration, fast pathfinding, and overload throttling.")
        public Advanced advanced = new Advanced();

        @ConfigSerializable
        public static final class Advanced {

            @Setting("backend")
            @Comment("Compute backend for entity acceleration: 'auto' (GPU with native CPU fallback), 'gpu', or\n"
                + "'cpu' (default 'auto').")
            public String backend = "auto";

            @Setting("min-entities")
            @Comment("Minimum active entities in a region before entity acceleration dispatches (>= 1, default 256).")
            public int minEntities = 256;

            @Setting("max-entities-per-region")
            @Comment("Maximum accelerated entity slots per region ([256, 65536], default 16384).")
            public int maxEntitiesPerRegion = 16384;

            @Setting("fast-path-enter-mspt")
            @Comment("Region MSPT threshold to activate fast pathfinding when fast-pathfinding is 'under-load'\n"
                + "([1.0, 200.0], default 35.0).")
            public double fastPathEnterMspt = 35.0D;

            @Setting("fast-path-exit-mspt")
            @Comment("Region MSPT threshold to return to vanilla pathfinding after load subsides (<\n"
                + "fast-path-enter-mspt, [0.5, 199.0], default 30.0).")
            public double fastPathExitMspt = 30.0D;

            @Setting("fast-path-max-steps")
            @Comment("Maximum validated steps emitted per fast-pathfinding call ([1, 32], default 12).")
            public int fastPathMaxSteps = 12;

            @Setting("fast-path-retry-cooldown-ticks")
            @Comment("Ticks to stay on vanilla A* after a mob stalls against a wall ([10, 400], default 80).")
            public int fastPathRetryCooldownTicks = 80;

            @Setting("fast-path-weights-file")
            @Comment("Optional external pathfinding weight file; leave empty to use the built-in weights.")
            public String fastPathWeightsFile = "";

            @Setting("k4-backend")
            @Comment("Dense INT8 K4 MLP backend ('auto', 'npu', 'vnni', 'cpu', 'gpu', 'vulkan', 'java'; default\n"
                + "'auto').")
            public String k4Backend = "auto";

            @Setting("throttle-enter-mspt")
            @Comment("Region MSPT threshold to start throttling distant non-farm mob AI ([1.0, 200.0], default\n"
                + "42.0).")
            public double throttleEnterMspt = 42.0D;

            @Setting("throttle-exit-mspt")
            @Comment("Region MSPT threshold to stop throttling distant mob AI (< throttle-enter-mspt, [0.5, 199.0],\n"
                + "default 36.0).")
            public double throttleExitMspt = 36.0D;

            @Setting("throttle-emergency-mspt")
            @Comment("Region MSPT emergency threshold allowing close-range non-farm throttling (>=\n"
                + "throttle-enter-mspt, [2.0, 250.0], default 48.0).")
            public double throttleEmergencyMspt = 48.0D;

            @Setting("throttle-start-distance")
            @Comment("Minimum distance in blocks from the nearest player before a non-farm mob can be throttled ([0,\n"
                + "128], default 16).")
            public int throttleStartDistance = 16;

            @Setting("throttle-max-interval")
            @Comment("Maximum AI tick interval for distant non-farm mobs under load ([2, 20], default 8).")
            public int throttleMaxInterval = 8;

            @Setting("unreachable-poi-cache-ttl-ticks")
            @Comment("How long (in ticks) to remember an unreachable distant villager bed/workstation ([20, 400],\n"
                + "default 80 = 4s).")
            public int unreachablePoiCacheTtlTicks = 80;
        }
    }

    public static GoldLeafConfig defaults() {
        return new GoldLeafConfig();
    }

    public static GoldLeafConfig get() {
        return instance;
    }

    private record ActiveOpenClKey(
        Path cacheDir,
        int applyPoolThreads,
        int nativeCpuSpilloverThreads,
        int waveMaxSize,
        int waveFlushDeadlineMs,
        boolean openclMultiGpuEnabled,
        int openclDeviceIndex
    ) {
    }

    private record ActiveVulkanKey(
        Path cacheDir,
        int applyPoolThreads,
        int nativeCpuSpilloverThreads,
        int waveMaxSize,
        int waveFlushDeadlineMs,
        int deviceIndex
    ) {
    }

    private static volatile @org.jspecify.annotations.Nullable ActiveOpenClKey activeOpenClKey;
    private static volatile @org.jspecify.annotations.Nullable ActiveVulkanKey activeVulkanKey;
    private static volatile boolean hardwareEnvelopeLogged;

    public static GoldLeafConfig init(final Path configDirectory) throws ConfigurateException {
        final GoldLeafConfig loaded = load(configDirectory.resolve(FILE_NAME));
        instance = loaded;
        ca.spottedleaf.moonrise.spi.SectionLifecycleSpi.refreshStrictActiveLcaCache(
            loaded.storage != null && loaded.storage.lcaActiveStrict
        );
        ca.spottedleaf.moonrise.spi.SectionLifecycleSpi.refreshJavaBlockSectionHeapDisallowedCache(
            loaded.storage != null && loaded.storage.disallowJavaBlockSectionHeap
        );
        dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor.refreshFromConfig();
        dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
        if (loaded.diagnostics.logHardwareEnvelopeOnStartup && !hardwareEnvelopeLogged) {
            hardwareEnvelopeLogged = true;
            LOGGER.info("GoldLeaf hardware envelope detected: {}", HardwareEnvelope.detect().describe());
        }
        refreshTerrainAccelerator(configDirectory, loaded);
        return loaded;
    }

    private static void refreshTerrainAccelerator(final Path configDirectory, final GoldLeafConfig loaded) throws ConfigurateException {
        final dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator current =
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
        final String gpuBackend = loaded.worldgen.gpuBackend != null
            ? loaded.worldgen.gpuBackend.trim().toLowerCase(java.util.Locale.ROOT)
            : "auto";
        if ("vulkan".equals(gpuBackend)) {
            activeOpenClKey = null;
            if (tryRegisterVulkanAccelerator(configDirectory, loaded, current, true)) {
                return;
            }
            registerOrResetNativeCpuAccelerator(configDirectory, loaded);
            return;
        }
        if (!loaded.worldgen.openclGpuEnabled) {
            activeOpenClKey = null;
            activeVulkanKey = null;
            if (current instanceof dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator
                || current instanceof dev.leafcraft.goldleaf.worldgen.MultiGpuTerrainAccelerator
                || current instanceof dev.leafcraft.goldleaf.worldgen.IrVulkanTerrainAccelerator) {
                dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
                try {
                    ((AutoCloseable) current).close();
                } catch (final Exception ex) {
                    LOGGER.warn("[GoldLeaf-Worldgen S-004] Failed closing previous GPU TerrainGenerationAccelerator", ex);
                }
            }
            registerOrResetNativeCpuAccelerator(configDirectory, loaded);
            return;
        }
        if (!dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.isAvailable()) {
            activeOpenClKey = null;
            if ("auto".equals(gpuBackend) && tryRegisterVulkanAccelerator(configDirectory, loaded, current, false)) {
                return;
            }
            if (loaded.worldgen.requireAccelerator) {
                throw new ConfigurateException(
                    "goldleaf.yml worldgen.opencl-gpu-enabled and worldgen.require-accelerator are true, "
                        + "but no usable OpenCL or Vulkan GPU device is available"
                );
            }
            LOGGER.warn(
                "[GoldLeaf-OpenCL] worldgen.opencl-gpu-enabled is true, but no usable OpenCL (or Vulkan) GPU device was found; falling back to CPU."
            );
            registerOrResetNativeCpuAccelerator(configDirectory, loaded);
            return;
        }
        activeVulkanKey = null;
        final int detectedDevices = dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.deviceCount();
        final int requestedDevice = loaded.worldgen.openclDeviceIndex;
        if (requestedDevice >= detectedDevices) {
            activeOpenClKey = null;
            if (loaded.worldgen.requireAccelerator) {
                throw new ConfigurateException(
                    "goldleaf.yml worldgen.opencl-device-index=" + requestedDevice
                        + " is out of range for " + detectedDevices + " detected OpenCL GPU(s)"
                );
            }
            LOGGER.warn(
                "[GoldLeaf-OpenCL S-004] worldgen.opencl-device-index={} is out of range for {} detected OpenCL GPU(s); falling back to CPU.",
                requestedDevice,
                detectedDevices
            );
            if (current instanceof AutoCloseable existing) {
                dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
                try {
                    existing.close();
                } catch (final Exception ex) {
                    LOGGER.warn("[GoldLeaf-Worldgen S-004] Failed closing previous TerrainGenerationAccelerator", ex);
                }
            }
            registerOrResetNativeCpuAccelerator(configDirectory, loaded);
            return;
        }
        final boolean useMultiGpu = loaded.worldgen.openclMultiGpuEnabled
            && requestedDevice < 0
            && detectedDevices > 1;
        final int targetDeviceIndex = requestedDevice >= 0 ? requestedDevice : 0;
        final Path cacheDir = configDirectory.toAbsolutePath().normalize().getParent() != null
            ? configDirectory.toAbsolutePath().normalize().getParent().resolve("cache").resolve("goldleaf-opencl")
            : configDirectory.resolve("cache").resolve("goldleaf-opencl");
        final ActiveOpenClKey desiredKey = new ActiveOpenClKey(
            cacheDir,
            loaded.worldgen.applyPoolThreads,
            loaded.worldgen.nativeCpuSpilloverThreads,
            loaded.worldgen.waveMaxSize,
            loaded.worldgen.waveFlushDeadlineMs,
            useMultiGpu,
            useMultiGpu ? -1 : targetDeviceIndex
        );
        final boolean currentReady = (current instanceof dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator existingSingle
            && existingSingle.isGpuReady())
            || (current instanceof dev.leafcraft.goldleaf.worldgen.MultiGpuTerrainAccelerator existingMulti
            && existingMulti.isGpuReady());
        if (currentReady && desiredKey.equals(activeOpenClKey)) {
            return;
        }
        if (current instanceof AutoCloseable existing) {
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
            try {
                existing.close();
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-Worldgen S-004] Failed closing previous TerrainGenerationAccelerator", ex);
            }
        }
        if (useMultiGpu) {
            final dev.leafcraft.goldleaf.worldgen.MultiGpuTerrainAccelerator multiAccel =
                dev.leafcraft.goldleaf.worldgen.MultiGpuTerrainAccelerator.createForAllDevices(cacheDir);
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.register(multiAccel);
            activeOpenClKey = desiredKey;
            final StringBuilder names = new StringBuilder();
            for (int i = 0; i < detectedDevices; i++) {
                if (i > 0) {
                    names.append(", ");
                }
                names.append('#').append(i).append('=').append(dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.deviceName(i));
            }
            LOGGER.info(
                "[GoldLeaf-OpenCL] Registered MultiGpuTerrainAccelerator ({} GPUs: [{}], parityMode={}, waveMaxSize={}, waveFlushDeadlineMs={}ms, spilloverThreads={}, cacheDir={})",
                detectedDevices,
                names,
                loaded.worldgen.parityMode,
                loaded.worldgen.waveMaxSize,
                loaded.worldgen.waveFlushDeadlineMs,
                multiAccel.sharedSpilloverThreadCount(),
                cacheDir
            );
            return;
        }
        final dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator accel =
            new dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator(
                new dev.leafcraft.goldleaf.worldgen.OpenClKernelCache(cacheDir),
                targetDeviceIndex
            );
        dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.register(accel);
        activeOpenClKey = desiredKey;
        LOGGER.info(
            "[GoldLeaf-OpenCL] Registered native IR-OpenCL TerrainGenerationAccelerator (deviceIndex={}, device='{}', parityMode={}, waveMaxSize={}, waveFlushDeadlineMs={}ms, spilloverThreads={}, cacheDir={})",
            targetDeviceIndex,
            dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.deviceName(targetDeviceIndex),
            loaded.worldgen.parityMode,
            loaded.worldgen.waveMaxSize,
            loaded.worldgen.waveFlushDeadlineMs,
            accel.nativeCpuSpilloverThreadCount(),
            cacheDir
        );
    }

    private static boolean tryRegisterVulkanAccelerator(
        final Path configDirectory,
        final GoldLeafConfig loaded,
        final dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator current,
        final boolean explicitVulkan
    ) throws ConfigurateException {
        final boolean vkAvail = dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge.isAvailable()
            && io.github.dailystruggle.bytecode.transpile.VulkanSpirvBackendEmitter.isSpirvCompilerAvailable();
        if (!vkAvail) {
            activeVulkanKey = null;
            if (explicitVulkan) {
                if (loaded.worldgen.requireAccelerator) {
                    throw new ConfigurateException(
                        "goldleaf.yml worldgen.gpu-backend='vulkan' and worldgen.require-accelerator=true, "
                            + "but no usable Vulkan compute device or SPIR-V compiler (glslc/glslangValidator) is available"
                    );
                }
                LOGGER.warn(
                    "[GoldLeaf-Vulkan] worldgen.gpu-backend='vulkan', but Vulkan compute or SPIR-V compiler is unavailable; falling back to CPU."
                );
                if (current instanceof AutoCloseable existing) {
                    dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
                    try {
                        existing.close();
                    } catch (final Exception ex) {
                        LOGGER.warn("[GoldLeaf-Worldgen S-004] Failed closing previous TerrainGenerationAccelerator", ex);
                    }
                }
            }
            return false;
        }
        final int detectedDevices = dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge.deviceCount();
        final int requestedDevice = loaded.worldgen.openclDeviceIndex;
        final int targetDeviceIndex = requestedDevice >= 0 && requestedDevice < detectedDevices ? requestedDevice : 0;
        final Path cacheDir = configDirectory.toAbsolutePath().normalize().getParent() != null
            ? configDirectory.toAbsolutePath().normalize().getParent().resolve("cache").resolve("goldleaf-vulkan")
            : configDirectory.resolve("cache").resolve("goldleaf-vulkan");
        final ActiveVulkanKey desiredKey = new ActiveVulkanKey(
            cacheDir,
            loaded.worldgen.applyPoolThreads,
            loaded.worldgen.nativeCpuSpilloverThreads,
            loaded.worldgen.waveMaxSize,
            loaded.worldgen.waveFlushDeadlineMs,
            targetDeviceIndex
        );
        if (current instanceof dev.leafcraft.goldleaf.worldgen.IrVulkanTerrainAccelerator existingVk
            && existingVk.isGpuReady()
            && desiredKey.equals(activeVulkanKey)) {
            return true;
        }
        if (current instanceof AutoCloseable existing) {
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
            try {
                existing.close();
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-Worldgen S-004] Failed closing previous TerrainGenerationAccelerator", ex);
            }
        }
        final dev.leafcraft.goldleaf.worldgen.IrVulkanTerrainAccelerator vkAccel =
            new dev.leafcraft.goldleaf.worldgen.IrVulkanTerrainAccelerator(
                new dev.leafcraft.goldleaf.worldgen.VulkanSpirvKernelCache(cacheDir),
                targetDeviceIndex
            );
        dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.register(vkAccel);
        activeVulkanKey = desiredKey;
        LOGGER.info(
            "[GoldLeaf-Vulkan] Registered native IR-Vulkan SPIR-V TerrainGenerationAccelerator (deviceIndex={}, device='{}', unifiedMemory={}, parityMode={}, waveMaxSize={}, spilloverThreads={}, cacheDir={})",
            targetDeviceIndex,
            dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge.deviceName(targetDeviceIndex),
            dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge.deviceIsUnifiedMemory(targetDeviceIndex),
            loaded.worldgen.parityMode,
            loaded.worldgen.waveMaxSize,
            vkAccel.nativeCpuSpilloverThreadCount(),
            cacheDir
        );
        return true;
    }

    private static void registerOrResetNativeCpuAccelerator(final Path configDirectory, final GoldLeafConfig loaded) {
        final dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator current =
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
        final boolean wantNativeCpu = loaded.worldgen.nativeCpuEnabled
            && !dev.leafcraft.goldleaf.worldgen.NativeCpuWorldgenBridge.isDisabledByProperty()
            && (dev.leafcraft.goldleaf.worldgen.NativeCpuWorldgenBridge.isAvailable()
                || loaded.worldgen.nativeCpuAotCompile);
        if (!wantNativeCpu) {
            if (current instanceof dev.leafcraft.goldleaf.worldgen.NativeCpuTerrainAccelerator existing) {
                dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
                existing.close();
            }
            return;
        }
        if (current instanceof dev.leafcraft.goldleaf.worldgen.NativeCpuTerrainAccelerator) {
            return;
        }
        final Path nativeCacheDir = configDirectory.toAbsolutePath().normalize().getParent() != null
            ? configDirectory.toAbsolutePath().normalize().getParent().resolve("cache").resolve("goldleaf-native-cpu")
            : configDirectory.resolve("cache").resolve("goldleaf-native-cpu");
        final dev.leafcraft.goldleaf.worldgen.NativeCpuTerrainAccelerator cpuAccel =
            new dev.leafcraft.goldleaf.worldgen.NativeCpuTerrainAccelerator(nativeCacheDir);
        dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.register(cpuAccel);
        LOGGER.info(
            "[GoldLeaf-NativeCPU] Registered Tier 1 Native CPU C11/SIMD TerrainGenerationAccelerator (parityMode={}, aotDatapacks={}, cacheDir={})",
            loaded.worldgen.parityMode,
            loaded.worldgen.nativeCpuAotCompile,
            nativeCacheDir
        );
    }

    public static GoldLeafConfig load(final Path configFile) throws ConfigurateException {
        try {
            final Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (final IOException ex) {
            LOGGER.error("Failed to create GoldLeaf config directory for {}", configFile, ex);
            throw new ConfigurateException(ex);
        }

        final YamlConfigurationLoader loader = YamlConfigurationLoader.builder()
            .path(configFile)
            .nodeStyle(NodeStyle.BLOCK)
            .indent(2)
            .defaultOptions(opts -> opts.header(HEADER).shouldCopyDefaults(false))
            .build();

        try {
            final CommentedConfigurationNode loadedRoot = loader.load();
            final java.util.Set<java.util.List<String>> explicitPaths = collectPresentLeafPaths(loadedRoot);
            final GoldLeafConfig config = loadedRoot.get(GoldLeafConfig.class, defaults());
            if (config.sharding == null) {
                config.sharding = new Sharding();
            }
            if (config.history == null) {
                config.history = new History();
            }
            if (config.history.snapshots == null) {
                config.history.snapshots = new History.Snapshots();
            }
            if (config.history.actions == null) {
                config.history.actions = new History.Actions();
            }

            final Path shardingFile = configFile.resolveSibling(SHARDING_FILE_NAME);
            final boolean shardingFileExists = Files.isRegularFile(shardingFile);
            final boolean hasInlineShardingKeys = hasInlineNonEnabledShardingKeys(explicitPaths);
            final boolean shardingMasterEnabled = config.sharding.enabled;
            final boolean useSeparateShardingFile = shardingFileExists
                || (shardingMasterEnabled && !hasInlineShardingKeys);

            YamlConfigurationLoader shardingLoader = null;
            if (useSeparateShardingFile) {
                shardingLoader = YamlConfigurationLoader.builder()
                    .path(shardingFile)
                    .nodeStyle(NodeStyle.BLOCK)
                    .indent(2)
                    .defaultOptions(opts -> opts.header(SHARDING_HEADER).shouldCopyDefaults(false))
                    .build();
                if (shardingFileExists) {
                    final CommentedConfigurationNode shardingRaw = shardingLoader.load();
                    final Sharding externalSharding = shardingRaw.get(Sharding.class, new Sharding());
                    externalSharding.enabled = shardingMasterEnabled;
                    if (hasInlineShardingKeys) {
                        LOGGER.warn(
                            "Ignoring inline sharding.* keys in {} because {} exists; manage cluster settings in {}",
                            configFile,
                            shardingFile.getFileName(),
                            shardingFile
                        );
                    }
                    config.sharding = externalSharding;
                }
            }

            final Path historyFile = configFile.resolveSibling(HISTORY_FILE_NAME);
            final boolean historyFileExists = Files.isRegularFile(historyFile);
            final boolean hasInlineHistoryKeys = hasInlineNonEnabledHistoryKeys(explicitPaths);
            final boolean explicitSnapshotsEnabled = explicitPaths.contains(
                java.util.List.of("history", "snapshots", "enabled")
            );
            if (explicitSnapshotsEnabled && !config.history.snapshots.enabled) {
                LOGGER.warn(
                    "Ignoring legacy history.snapshots.enabled=false in {}; 4D PITR snapshots are always active as part of GoldLeaf's storage layer (configure retention or storage-daemon in {})",
                    configFile,
                    HISTORY_FILE_NAME
                );
            }
            config.history.snapshots.enabled = true;
            final boolean actionsMasterEnabled = config.history.actions.enabled;
            final boolean useSeparateHistoryFile = historyFileExists || !hasInlineHistoryKeys;

            YamlConfigurationLoader historyLoader = null;
            if (useSeparateHistoryFile) {
                historyLoader = YamlConfigurationLoader.builder()
                    .path(historyFile)
                    .nodeStyle(NodeStyle.BLOCK)
                    .indent(2)
                    .defaultOptions(opts -> opts.header(HISTORY_HEADER).shouldCopyDefaults(false))
                    .build();
                if (historyFileExists) {
                    final CommentedConfigurationNode historyRaw = historyLoader.load();
                    final History externalHistory = historyRaw.get(History.class, new History());
                    if (externalHistory.snapshots == null) {
                        externalHistory.snapshots = new History.Snapshots();
                    }
                    if (externalHistory.actions == null) {
                        externalHistory.actions = new History.Actions();
                    }
                    externalHistory.snapshots.enabled = true;
                    externalHistory.actions.enabled = actionsMasterEnabled;
                    if (hasInlineHistoryKeys) {
                        LOGGER.warn(
                            "Ignoring inline history.* keys in {} because {} exists; manage history settings in {}",
                            configFile,
                            historyFile.getFileName(),
                            historyFile
                        );
                    }
                    config.history = externalHistory;
                }
            }

            if (config.history.storageDaemon != null && config.history.storageDaemon.enabled) {
                // 4D snapshots delegate ownership cleanly to storage-daemon when storage-daemon.enabled=true.
                // When the operator did not explicitly set history.actions.enabled in goldleaf.yml,
                // disable the implicit standalone action default so daemon-only configs load cleanly (AUDIT-07, S-004).
                final boolean explicitActionsEnabled = explicitPaths.contains(
                    java.util.List.of("history", "actions", "enabled")
                );
                if (!explicitActionsEnabled && config.history.actions.enabled) {
                    config.history.actions.enabled = false;
                }
            }

            config.validate();

            if (useSeparateShardingFile && shardingLoader != null) {
                final CommentedConfigurationNode shardingOut = shardingLoader.createNode();
                shardingOut.set(Sharding.class, config.sharding);
                shardingOut.removeChild("enabled");
                shardingLoader.save(shardingOut);
            }

            if (useSeparateHistoryFile && historyLoader != null) {
                final CommentedConfigurationNode historyOut = historyLoader.createNode();
                historyOut.set(History.class, config.history);
                historyOut.node("snapshots").removeChild("enabled");
                historyOut.node("actions").removeChild("enabled");
                historyLoader.save(historyOut);
            }

            final CommentedConfigurationNode outRoot = loader.createNode();
            outRoot.set(GoldLeafConfig.class, config);

            for (final java.util.List<String> explicitPath : explicitPaths) {
                if (useSeparateShardingFile && isInlineNonEnabledShardingPath(explicitPath)) {
                    continue;
                }
                if (useSeparateHistoryFile && isInlineNonEnabledHistoryPath(explicitPath)) {
                    continue;
                }
                if (outRoot.node(explicitPath.toArray()).virtual()) {
                    LOGGER.warn(
                        "Unrecognized configuration key '{}' in {}; ignoring unknown setting",
                        String.join(".", explicitPath),
                        configFile
                    );
                }
            }

            final java.util.Set<java.util.List<String>> keptPaths = new java.util.HashSet<>(CURATED_YAML_PATHS);
            for (final java.util.List<String> explicitPath : explicitPaths) {
                if (useSeparateShardingFile && isInlineNonEnabledShardingPath(explicitPath)) {
                    continue;
                }
                if (useSeparateHistoryFile && isInlineNonEnabledHistoryPath(explicitPath)) {
                    continue;
                }
                if (java.util.List.of("history", "snapshots", "enabled").equals(explicitPath)) {
                    continue;
                }
                keptPaths.add(explicitPath);
            }
            pruneNode(outRoot, java.util.List.of(), keptPaths);
            loader.save(outRoot);
            return config;
        } catch (final ConfigurateException ex) {
            LOGGER.error("Failed to load or save GoldLeaf configuration at {}", configFile, ex);
            throw ex;
        }
    }

    private static java.util.Set<java.util.List<String>> collectPresentLeafPaths(
        final CommentedConfigurationNode root
    ) {
        final java.util.Set<java.util.List<String>> paths = new java.util.LinkedHashSet<>();
        if (root.virtual()) {
            return paths;
        }
        collectPresentLeafPaths(root, java.util.List.of(), paths);
        return paths;
    }

    private static void collectPresentLeafPaths(
        final CommentedConfigurationNode node,
        final java.util.List<String> path,
        final java.util.Set<java.util.List<String>> out
    ) {
        if (node.isMap()) {
            final java.util.Map<Object, CommentedConfigurationNode> children = node.childrenMap();
            if (children.isEmpty()) {
                if (!path.isEmpty()) {
                    out.add(java.util.List.copyOf(path));
                }
                return;
            }
            for (final java.util.Map.Entry<Object, CommentedConfigurationNode> entry : children.entrySet()) {
                final java.util.List<String> next = new java.util.ArrayList<>(path.size() + 1);
                next.addAll(path);
                next.add(String.valueOf(entry.getKey()));
                collectPresentLeafPaths(entry.getValue(), next, out);
            }
            return;
        }
        if (!path.isEmpty()) {
            out.add(java.util.List.copyOf(path));
        }
    }

    private static boolean hasInlineNonEnabledShardingKeys(
        final java.util.Set<java.util.List<String>> explicitPaths
    ) {
        for (final java.util.List<String> path : explicitPaths) {
            if (isInlineNonEnabledShardingPath(path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInlineNonEnabledShardingPath(final java.util.List<String> path) {
        return path.size() >= 2
            && "sharding".equals(path.get(0))
            && !"enabled".equals(path.get(1));
    }

    private static boolean hasInlineNonEnabledHistoryKeys(
        final java.util.Set<java.util.List<String>> explicitPaths
    ) {
        for (final java.util.List<String> path : explicitPaths) {
            if (isInlineNonEnabledHistoryPath(path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInlineNonEnabledHistoryPath(final java.util.List<String> path) {
        if (path.isEmpty() || !"history".equals(path.get(0))) {
            return false;
        }
        if (path.size() == 3 && "enabled".equals(path.get(2))
            && ("snapshots".equals(path.get(1)) || "actions".equals(path.get(1)))) {
            return false;
        }
        return true;
    }

    private static boolean pruneNode(
        final CommentedConfigurationNode node,
        final java.util.List<String> path,
        final java.util.Set<java.util.List<String>> keptPaths
    ) {
        if (node.isMap()) {
            final java.util.Map<Object, CommentedConfigurationNode> children = node.childrenMap();
            if (children.isEmpty()) {
                return !path.isEmpty() && keptPaths.contains(path);
            }
            final java.util.List<Object> toRemove = new java.util.ArrayList<>();
            for (final java.util.Map.Entry<Object, CommentedConfigurationNode> entry : children.entrySet()) {
                final java.util.List<String> childPath = new java.util.ArrayList<>(path.size() + 1);
                childPath.addAll(path);
                childPath.add(String.valueOf(entry.getKey()));
                if (!pruneNode(entry.getValue(), childPath, keptPaths)) {
                    toRemove.add(entry.getKey());
                }
            }
            for (final Object key : toRemove) {
                node.removeChild(key);
            }
            return !node.childrenMap().isEmpty() || (!path.isEmpty() && keptPaths.contains(path));
        }
        return keptPaths.contains(path);
    }

    public void validate() throws ConfigurateException {
        if (this.threading == null) {
            this.threading = new Threading();
        }
        if (this.diagnostics == null) {
            this.diagnostics = new Diagnostics();
        }
        if (this.storage == null) {
            this.storage = new Storage();
        }
        if (this.network == null) {
            this.network = new Network();
        }
        if (this.worldgen == null) {
            this.worldgen = new Worldgen();
        }
        if (this.worldgen.secureSeed == null) {
            this.worldgen.secureSeed = new SecureSeed();
        }
        if (this.worldgen.directionalChunkPriority == null) {
            this.worldgen.directionalChunkPriority = new DirectionalChunkPriority();
        }
        if (this.protocols == null) {
            this.protocols = new Protocols();
        }
        if (this.lod == null) {
            this.lod = new Lod();
        }
        if (this.antiExploit == null) {
            this.antiExploit = new AntiExploit();
        }
        if (this.bots == null) {
            this.bots = new Bots();
        }
        if (this.security == null) {
            this.security = new Security();
        }
        if (this.compute == null) {
            this.compute = new Compute();
        }
        if (this.nativeAccel == null) {
            this.nativeAccel = new NativeAccel();
        }
        if (this.compute.customKernelAllowlist == null) {
            this.compute.customKernelAllowlist = new java.util.ArrayList<>();
        }
        if (this.storage.format == null) {
            throw new ConfigurateException("goldleaf.yml storage.format must not be null (expected 'mca' or 'lca')");
        }
        final String normalizedFormat = this.storage.format.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"mca".equals(normalizedFormat) && !"lca".equals(normalizedFormat)) {
            throw new ConfigurateException(
                "goldleaf.yml storage.format must be 'mca' or 'lca', got '" + this.storage.format + "'"
            );
        }
        this.storage.format = normalizedFormat;
        if (this.storage.maxOpenRegions < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.max-open-regions must be >= 1, got " + this.storage.maxOpenRegions
            );
        }
        if (this.storage.regionFileIdleTimeoutSeconds < 0) {
            throw new ConfigurateException(
                "goldleaf.yml storage.region-file-idle-timeout-seconds must be >= 0, got "
                    + this.storage.regionFileIdleTimeoutSeconds
            );
        }
        if (this.storage.coldChunkMinInhabitedTicks < 0L) {
            throw new ConfigurateException(
                "goldleaf.yml storage.cold-chunk-min-inhabited-ticks must be >= 0, got "
                    + this.storage.coldChunkMinInhabitedTicks
            );
        }
        if (this.storage.coldChunkMinRevisits < 0) {
            throw new ConfigurateException(
                "goldleaf.yml storage.cold-chunk-min-revisits must be >= 0, got "
                    + this.storage.coldChunkMinRevisits
            );
        }
        if (this.storage.offheapReadCacheSlots != -1
            && this.storage.offheapReadCacheSlots != 0
            && this.storage.offheapReadCacheSlots < 4) {
            throw new ConfigurateException(
                "goldleaf.yml storage.offheap-read-cache-slots must be -1 (auto), 0 (disabled), or >= 4, got "
                    + this.storage.offheapReadCacheSlots
            );
        }
        if (this.storage.maxOffheapSlabMb != -1
            && this.storage.maxOffheapSlabMb != 0
            && this.storage.maxOffheapSlabMb < 16) {
            throw new ConfigurateException(
                "goldleaf.yml storage.max-offheap-slab-mb must be -1 (auto), 0 (unbounded), or >= 16, got "
                    + this.storage.maxOffheapSlabMb
            );
        }
        if (this.storage.totalRamLimitMb != 0 && this.storage.totalRamLimitMb < 1024) {
            throw new ConfigurateException(
                "goldleaf.yml storage.total-ram-limit-mb must be 0 (disabled) or >= 1024, got "
                    + this.storage.totalRamLimitMb
            );
        }
        if (this.storage.gpuWriterSlabHeadroomMb != -1
            && this.storage.gpuWriterSlabHeadroomMb != 0
            && this.storage.gpuWriterSlabHeadroomMb < 8) {
            throw new ConfigurateException(
                "goldleaf.yml storage.gpu-writer-slab-headroom-mb must be -1 (auto), 0 (disabled), or >= 8, got "
                    + this.storage.gpuWriterSlabHeadroomMb
            );
        }
        if (this.storage.maxOffheapSlabMb >= 16
            && this.storage.gpuWriterSlabHeadroomMb > this.storage.maxOffheapSlabMb / 2) {
            throw new ConfigurateException(
                "goldleaf.yml storage.gpu-writer-slab-headroom-mb ("
                    + this.storage.gpuWriterSlabHeadroomMb
                    + ") must be <= storage.max-offheap-slab-mb / 2 ("
                    + (this.storage.maxOffheapSlabMb / 2)
                    + ")"
            );
        }
        if (this.storage.vramChunkTierMaxMb != -1
            && this.storage.vramChunkTierMaxMb != 0
            && this.storage.vramChunkTierMaxMb < 64) {
            throw new ConfigurateException(
                "goldleaf.yml storage.vram-chunk-tier-max-mb must be -1 (auto), 0 (disabled), or >= 64, got "
                    + this.storage.vramChunkTierMaxMb
            );
        }
        if (this.storage.slabPoolIdleTtlSeconds < 0) {
            throw new ConfigurateException(
                "goldleaf.yml storage.slab-pool-idle-ttl-seconds must be >= 0, got "
                    + this.storage.slabPoolIdleTtlSeconds
            );
        }
        if (!Double.isFinite(this.storage.slabDefragOccupancyThreshold)
            || this.storage.slabDefragOccupancyThreshold < 0.0
            || this.storage.slabDefragOccupancyThreshold > 0.75) {
            throw new ConfigurateException(
                "goldleaf.yml storage.slab-defrag-occupancy-threshold must be in [0.0, 0.75], got "
                    + this.storage.slabDefragOccupancyThreshold
            );
        }
        if (this.storage.residencyCacheMaxMb < -1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.residency-cache-max-mb must be -1 (auto), 0 (disabled), or >= 1, got "
                    + this.storage.residencyCacheMaxMb
            );
        }
        if (this.storage.lcaCompactGeneratedOuterRingMode == null) {
            throw new ConfigurateException(
                "goldleaf.yml storage.lca-compact-generated-outer-ring-mode must not be null (expected 'auto', 'always', or 'off')"
            );
        }
        final String normalizedOuterRingMode = normalizeOffAlias(this.storage.lcaCompactGeneratedOuterRingMode);
        if (!"auto".equals(normalizedOuterRingMode)
            && !"always".equals(normalizedOuterRingMode)
            && !"off".equals(normalizedOuterRingMode)) {
            throw new ConfigurateException(
                "goldleaf.yml storage.lca-compact-generated-outer-ring-mode must be 'auto', 'always', or 'off', got '"
                    + this.storage.lcaCompactGeneratedOuterRingMode + "'"
            );
        }
        this.storage.lcaCompactGeneratedOuterRingMode = normalizedOuterRingMode;
        if (this.threading.minAutoThreads < 1) {
            throw new ConfigurateException(
                "goldleaf.yml threading.min-auto-threads must be >= 1, got " + this.threading.minAutoThreads
            );
        }
        if (this.threading.maxAutoThreads != -1 && this.threading.maxAutoThreads < this.threading.minAutoThreads) {
            throw new ConfigurateException(
                "goldleaf.yml threading.max-auto-threads (" + this.threading.maxAutoThreads
                    + ") must be -1 or >= threading.min-auto-threads (" + this.threading.minAutoThreads + ")"
            );
        }
        if (this.threading.maxChunkTaskDrainMs < 0) {
            throw new ConfigurateException(
                "goldleaf.yml threading.max-chunk-task-drain-ms must be >= 0, got "
                    + this.threading.maxChunkTaskDrainMs
            );
        }
        if (!Double.isFinite(this.threading.regionPacerTargetMsptMs)
            || this.threading.regionPacerTargetMsptMs < 15.0D
            || this.threading.regionPacerTargetMsptMs > 48.0D) {
            LOGGER.warn(
                "goldleaf.yml threading.region-pacer-target-mspt-ms out of range [15.0, 48.0] (got {}), clamping fail-closed",
                this.threading.regionPacerTargetMsptMs
            );
            this.threading.regionPacerTargetMsptMs = !Double.isFinite(this.threading.regionPacerTargetMsptMs)
                ? 38.0D
                : Math.max(15.0D, Math.min(48.0D, this.threading.regionPacerTargetMsptMs));
        }
        if (!Double.isFinite(this.threading.regionPacerMinScale)
            || this.threading.regionPacerMinScale < 0.05D
            || this.threading.regionPacerMinScale > 1.0D) {
            LOGGER.warn(
                "goldleaf.yml threading.region-pacer-min-scale out of range [0.05, 1.0] (got {}), clamping fail-closed",
                this.threading.regionPacerMinScale
            );
            this.threading.regionPacerMinScale = !Double.isFinite(this.threading.regionPacerMinScale)
                ? 0.15D
                : Math.max(0.05D, Math.min(1.0D, this.threading.regionPacerMinScale));
        }
        if (this.threading.regionPacerBaseTickingPromotions < 1 || this.threading.regionPacerBaseTickingPromotions > 64) {
            LOGGER.warn(
                "goldleaf.yml threading.region-pacer-base-ticking-promotions out of range [1, 64] (got {}), clamping fail-closed",
                this.threading.regionPacerBaseTickingPromotions
            );
            this.threading.regionPacerBaseTickingPromotions = Math.max(1, Math.min(64, this.threading.regionPacerBaseTickingPromotions));
        }
        if (this.threading.regionPacerMinTickingPromotions < 1
            || this.threading.regionPacerMinTickingPromotions > 16
            || this.threading.regionPacerMinTickingPromotions > this.threading.regionPacerBaseTickingPromotions) {
            LOGGER.warn(
                "goldleaf.yml threading.region-pacer-min-ticking-promotions out of range [1, min(16, base={})] (got {}), clamping fail-closed",
                this.threading.regionPacerBaseTickingPromotions,
                this.threading.regionPacerMinTickingPromotions
            );
            this.threading.regionPacerMinTickingPromotions = Math.max(
                1,
                Math.min(
                    Math.min(16, this.threading.regionPacerBaseTickingPromotions),
                    this.threading.regionPacerMinTickingPromotions
                )
            );
        }
        if (this.threading.scratchPoolShrinkIntervalTicks < 20) {
            throw new ConfigurateException(
                "goldleaf.yml threading.scratch-pool-shrink-interval-ticks must be >= 20, got "
                    + this.threading.scratchPoolShrinkIntervalTicks
            );
        }
        if (!Double.isFinite(this.threading.intraRegionReadFanoutEnterMspt)
            || this.threading.intraRegionReadFanoutEnterMspt < 5.0D
            || this.threading.intraRegionReadFanoutEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.intra-region-read-fanout-enter-mspt must be in [5.0, 200.0], got "
                    + this.threading.intraRegionReadFanoutEnterMspt
            );
        }
        if (!Double.isFinite(this.threading.intraRegionReadFanoutExitMspt)
            || this.threading.intraRegionReadFanoutExitMspt < 1.0D
            || this.threading.intraRegionReadFanoutExitMspt > this.threading.intraRegionReadFanoutEnterMspt) {
            throw new ConfigurateException(
                "goldleaf.yml threading.intra-region-read-fanout-exit-mspt must be in [1.0, enter-mspt], got "
                    + this.threading.intraRegionReadFanoutExitMspt
            );
        }
        if (this.threading.intraRegionReadFanoutMaxWorkers < 0
            || this.threading.intraRegionReadFanoutMaxWorkers > 32) {
            throw new ConfigurateException(
                "goldleaf.yml threading.intra-region-read-fanout-max-workers must be in [0, 32], got "
                    + this.threading.intraRegionReadFanoutMaxWorkers
            );
        }
        if (!Double.isFinite(this.threading.contextualRegionSplitEnterMspt)
            || this.threading.contextualRegionSplitEnterMspt < 5.0D
            || this.threading.contextualRegionSplitEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.contextual-region-split-enter-mspt must be in [5.0, 200.0], got "
                    + this.threading.contextualRegionSplitEnterMspt
            );
        }
        if (this.threading.contextualRegionSplitCooldownSeconds < 5
            || this.threading.contextualRegionSplitCooldownSeconds > 300) {
            throw new ConfigurateException(
                "goldleaf.yml threading.contextual-region-split-cooldown-seconds must be in [5, 300], got "
                    + this.threading.contextualRegionSplitCooldownSeconds
            );
        }
        if (this.diagnostics.chunkTelemetryMaxListeners < 1) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.chunk-telemetry-max-listeners must be >= 1, got "
                    + this.diagnostics.chunkTelemetryMaxListeners
            );
        }
        if (this.diagnostics.runtimeHazardStallThresholdMs < 20) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.runtime-hazard-stall-threshold-ms must be >= 20, got "
                    + this.diagnostics.runtimeHazardStallThresholdMs
            );
        }
        if (this.diagnostics.pluginSecurityAllowlistSha256 == null) {
            this.diagnostics.pluginSecurityAllowlistSha256 = new java.util.ArrayList<>();
        } else if (!this.diagnostics.pluginSecurityAllowlistSha256.isEmpty()) {
            final java.util.Set<String> normalizedAllowlist = new java.util.LinkedHashSet<>();
            for (final String rawDigest : this.diagnostics.pluginSecurityAllowlistSha256) {
                if (rawDigest == null) {
                    throw new ConfigurateException(
                        "goldleaf.yml diagnostics.plugin-security-allowlist-sha256 must not contain null entries"
                    );
                }
                final String norm = rawDigest.trim().toLowerCase(java.util.Locale.ROOT);
                if (norm.length() != 64 || !norm.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                    throw new ConfigurateException(
                        "goldleaf.yml diagnostics.plugin-security-allowlist-sha256 entries must be 64-hex SHA-256 digests, got '"
                            + rawDigest + "'"
                    );
                }
                normalizedAllowlist.add(norm);
            }
            this.diagnostics.pluginSecurityAllowlistSha256 = new java.util.ArrayList<>(normalizedAllowlist);
        }
        if (this.worldgen.parityMode == null) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.parity-mode must not be null (expected 'vanilla-exact', 'vanilla-exact-fp64', or 'fast')"
            );
        }
        final String normalizedParity = this.worldgen.parityMode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"vanilla-exact".equals(normalizedParity)
            && !"vanilla-exact-fp64".equals(normalizedParity)
            && !"fast".equals(normalizedParity)) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.parity-mode must be 'vanilla-exact', 'vanilla-exact-fp64', or 'fast', got '"
                    + this.worldgen.parityMode + "'"
            );
        }
        this.worldgen.parityMode = normalizedParity;
        if (this.worldgen.waveMaxSize < 1 || this.worldgen.waveMaxSize > 64) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.wave-max-size must be in [1, 64], got " + this.worldgen.waveMaxSize
            );
        }
        if (this.worldgen.waveFlushDeadlineMs < 1 || this.worldgen.waveFlushDeadlineMs > 10) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.wave-flush-deadline-ms must be in [1, 10], got "
                    + this.worldgen.waveFlushDeadlineMs
            );
        }
        if (this.worldgen.openclDeviceIndex < -1) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.opencl-device-index must be -1 (auto) or >= 0, got "
                    + this.worldgen.openclDeviceIndex
            );
        }
        if (this.worldgen.applyPoolThreads < 0 || this.worldgen.applyPoolThreads > 64) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.apply-pool-threads must be in [0, 64], got "
                    + this.worldgen.applyPoolThreads
            );
        }
        if (this.worldgen.nativeCpuSpilloverThreads < 0 || this.worldgen.nativeCpuSpilloverThreads > 64) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.native-cpu-spillover-threads must be in [0, 64], got "
                    + this.worldgen.nativeCpuSpilloverThreads
            );
        }
        if (this.worldgen.gpuMinWaveSize < 1) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.gpu-min-wave-size must be >= 1, got "
                    + this.worldgen.gpuMinWaveSize
            );
        }
        if (this.worldgen.igpuMinWaveSize < 1) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.igpu-min-wave-size must be >= 1, got "
                    + this.worldgen.igpuMinWaveSize
            );
        }
        this.worldgen.gpuBackend = this.worldgen.gpuBackend == null
            ? "auto"
            : this.worldgen.gpuBackend.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"auto".equals(this.worldgen.gpuBackend)
            && !"opencl".equals(this.worldgen.gpuBackend)
            && !"vulkan".equals(this.worldgen.gpuBackend)) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.gpu-backend must be 'auto', 'opencl', or 'vulkan', got '"
                    + this.worldgen.gpuBackend + "'"
            );
        }
        if (this.worldgen.nativeCpuAotTimeoutSec < 5 || this.worldgen.nativeCpuAotTimeoutSec > 120) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.native-cpu-aot-timeout-sec must be in [5, 120], got "
                    + this.worldgen.nativeCpuAotTimeoutSec
            );
        }
        if (this.worldgen.nativeCpuAotMaxMemMb < 128 || this.worldgen.nativeCpuAotMaxMemMb > 2048) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.native-cpu-aot-max-mem-mb must be in [128, 2048], got "
                    + this.worldgen.nativeCpuAotMaxMemMb
            );
        }
        if (this.worldgen.nativeCpuAotMaxLoadedLibs < 1 || this.worldgen.nativeCpuAotMaxLoadedLibs > 32) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.native-cpu-aot-max-loaded-libs must be in [1, 32], got "
                    + this.worldgen.nativeCpuAotMaxLoadedLibs
            );
        }
        final DirectionalChunkPriority dcp = this.worldgen.directionalChunkPriority;
        if (!Double.isFinite(dcp.lookBias) || dcp.lookBias < 0.0D || dcp.lookBias > 0.85D) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.directional-chunk-priority.look-bias must be in [0.0, 0.85], got "
                    + dcp.lookBias
            );
        }
        if (!Double.isFinite(dcp.velocityBias) || dcp.velocityBias < 0.0D || dcp.velocityBias > 0.90D) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.directional-chunk-priority.velocity-bias must be in [0.0, 0.90], got "
                    + dcp.velocityBias
            );
        }
        if (dcp.innerRadialRadius < 0 || dcp.innerRadialRadius > 8) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.directional-chunk-priority.inner-radial-radius must be in [0, 8], got "
                    + dcp.innerRadialRadius
            );
        }
        if (!Double.isFinite(dcp.yawReprioritizeDegrees) || dcp.yawReprioritizeDegrees < 5.0D || dcp.yawReprioritizeDegrees > 180.0D) {
            throw new ConfigurateException(
                "goldleaf.yml worldgen.directional-chunk-priority.yaw-reprioritize-degrees must be in [5.0, 180.0], got "
                    + dcp.yawReprioritizeDegrees
            );
        }
        if (this.network.lcaNetMaxSessionCacheChunks < 64) {
            throw new ConfigurateException(
                "goldleaf.yml network.lca-net-max-session-cache-chunks must be >= 64, got "
                    + this.network.lcaNetMaxSessionCacheChunks
            );
        }
        if (this.network.leafShardTier4RpcTimeoutMs < 5) {
            throw new ConfigurateException(
                "goldleaf.yml network.leafshard-tier4-rpc-timeout-ms must be >= 5, got "
                    + this.network.leafShardTier4RpcTimeoutMs
            );
        }
        if (this.network.leafShardTier4MaxInFlightRpcs < 1) {
            throw new ConfigurateException(
                "goldleaf.yml network.leafshard-tier4-max-in-flight-rpcs must be >= 1, got "
                    + this.network.leafShardTier4MaxInFlightRpcs
            );
        }
        if (this.network.entityTrackerSharedBroadcastThreshold != 0
            && this.network.entityTrackerSharedBroadcastThreshold < 2) {
            throw new ConfigurateException(
                "goldleaf.yml network.entity-tracker-shared-broadcast-threshold must be 0 (disabled) or >= 2, got "
                    + this.network.entityTrackerSharedBroadcastThreshold
            );
        }
        if (this.network.wireSliceCacheMaxEntries < 64 || this.network.wireSliceCacheMaxEntries > 65536) {
            throw new ConfigurateException(
                "goldleaf.yml network.wire-slice-cache-max-entries must be in [64, 65536], got "
                    + this.network.wireSliceCacheMaxEntries
            );
        }
        if (this.network.wireSliceCacheMaxBytes < 1024L * 1024L
            || this.network.wireSliceCacheMaxBytes > 512L * 1024L * 1024L) {
            throw new ConfigurateException(
                "goldleaf.yml network.wire-slice-cache-max-bytes must be in [1048576, 536870912], got "
                    + this.network.wireSliceCacheMaxBytes
            );
        }
        if (this.network.wireSliceDeflateLevel < 1 || this.network.wireSliceDeflateLevel > 12) {
            throw new ConfigurateException(
                "goldleaf.yml network.wire-slice-deflate-level must be in [1, 12], got "
                    + this.network.wireSliceDeflateLevel
            );
        }
        if (!io.papermc.paper.network.ConnectionPacketRing.isValidCapacity(this.network.connectionPacketRingSize)) {
            throw new ConfigurateException(
                "goldleaf.yml network.connection-packet-ring-size must be a power of two in [16, 4096], got "
                    + this.network.connectionPacketRingSize
            );
        }
        if (this.diagnostics.watchdogMaxPlayers < 1) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.watchdog-max-players must be >= 1, got "
                    + this.diagnostics.watchdogMaxPlayers
            );
        }
        if (this.diagnostics.watchdogTopHotChunks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.watchdog-top-hot-chunks must be >= 1, got "
                    + this.diagnostics.watchdogTopHotChunks
            );
        }
        if (this.diagnostics.liveRegionHudIntervalTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.live-region-hud-interval-ticks must be >= 1, got "
                    + this.diagnostics.liveRegionHudIntervalTicks
            );
        }
        if (this.diagnostics.bootTelemetrySlowPluginMs < 1) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.boot-telemetry-slow-plugin-ms must be >= 1, got "
                    + this.diagnostics.bootTelemetrySlowPluginMs
            );
        }
        if (this.diagnostics.pluginIoPrefetchThreads < 1 || this.diagnostics.pluginIoPrefetchThreads > 16) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.plugin-io-prefetch-threads must be in [1, 16], got "
                    + this.diagnostics.pluginIoPrefetchThreads
            );
        }
        if (this.diagnostics.pluginIoPrefetchMaxFileBytes < 1024L * 1024L) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.plugin-io-prefetch-max-file-bytes must be >= 1048576, got "
                    + this.diagnostics.pluginIoPrefetchMaxFileBytes
            );
        }
        if (this.diagnostics.pluginIoPrefetchMaxTotalBytes < this.diagnostics.pluginIoPrefetchMaxFileBytes) {
            throw new ConfigurateException(
                "goldleaf.yml diagnostics.plugin-io-prefetch-max-total-bytes ("
                    + this.diagnostics.pluginIoPrefetchMaxTotalBytes
                    + ") must be >= plugin-io-prefetch-max-file-bytes ("
                    + this.diagnostics.pluginIoPrefetchMaxFileBytes + ")"
            );
        }
        if (this.protocols.servuxMaxStructureRadius < 1) {
            throw new ConfigurateException(
                "goldleaf.yml protocols.servux-max-structure-radius must be >= 1, got "
                    + this.protocols.servuxMaxStructureRadius
            );
        }
        if (this.protocols.syncmaticaMaxFileBytes < 1024) {
            throw new ConfigurateException(
                "goldleaf.yml protocols.syncmatica-max-file-bytes must be >= 1024, got "
                    + this.protocols.syncmaticaMaxFileBytes
            );
        }
        if (this.protocols.maxPayloadBytes < 256) {
            throw new ConfigurateException(
                "goldleaf.yml protocols.max-payload-bytes must be >= 256, got "
                    + this.protocols.maxPayloadBytes
            );
        }
        if (this.protocols.maxPacketsPerSecond < 1) {
            throw new ConfigurateException(
                "goldleaf.yml protocols.max-packets-per-second must be >= 1, got "
                    + this.protocols.maxPacketsPerSecond
            );
        }
        if (this.lod.maxRadiusChunks < 16 || this.lod.maxRadiusChunks > 1024) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-radius-chunks must be in [16, 1024], got "
                    + this.lod.maxRadiusChunks
            );
        }
        if (this.lod.workers < 1 || this.lod.workers > 16) {
            throw new ConfigurateException(
                "goldleaf.yml lod.workers must be in [1, 16], got "
                    + this.lod.workers
            );
        }
        if (this.lod.maxInflightPerPlayer < 4 || this.lod.maxInflightPerPlayer > 1024) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-inflight-per-player must be in [4, 1024], got "
                    + this.lod.maxInflightPerPlayer
            );
        }
        if (this.lod.maxInflightGlobal < 16 || this.lod.maxInflightGlobal > 8192) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-inflight-global must be in [16, 8192], got "
                    + this.lod.maxInflightGlobal
            );
        }
        if (this.lod.maxBatchSize < 1 || this.lod.maxBatchSize > 128) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-batch-size must be in [1, 128], got "
                    + this.lod.maxBatchSize
            );
        }
        if (this.lod.maxRequestsPerSecondPerPlayer < 8 || this.lod.maxRequestsPerSecondPerPlayer > 8192) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-requests-per-second-per-player must be in [8, 8192], got "
                    + this.lod.maxRequestsPerSecondPerPlayer
            );
        }
        if (this.lod.maxBytesPerSecondPerPlayer < 65_536 || this.lod.maxBytesPerSecondPerPlayer > 134_217_728) {
            throw new ConfigurateException(
                "goldleaf.yml lod.max-bytes-per-second-per-player must be in [65536, 134217728], got "
                    + this.lod.maxBytesPerSecondPerPlayer
            );
        }
        if (this.lod.distantGenMaxPerSecondPerPlayer < 1 || this.lod.distantGenMaxPerSecondPerPlayer > 1024) {
            throw new ConfigurateException(
                "goldleaf.yml lod.distant-gen-max-per-second-per-player must be in [1, 1024], got "
                    + this.lod.distantGenMaxPerSecondPerPlayer
            );
        }
        if (this.lod.distantGenMaxInflightGlobal < 1 || this.lod.distantGenMaxInflightGlobal > 1024) {
            throw new ConfigurateException(
                "goldleaf.yml lod.distant-gen-max-inflight-global must be in [1, 1024], got "
                    + this.lod.distantGenMaxInflightGlobal
            );
        }
        if (this.antiExploit.chunkGenSaturationWatermark < 1) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.chunk-gen-saturation-watermark must be >= 1, got "
                    + this.antiExploit.chunkGenSaturationWatermark
            );
        }
        if (this.antiExploit.chunkGenMinSendDistance < 2) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.chunk-gen-min-send-distance must be >= 2, got "
                    + this.antiExploit.chunkGenMinSendDistance
            );
        }
        if (this.antiExploit.chunkGenDebtDecaySeconds < 1) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.chunk-gen-debt-decay-seconds must be >= 1, got "
                    + this.antiExploit.chunkGenDebtDecaySeconds
            );
        }
        if (!Double.isFinite(this.antiExploit.chunkGenHeapSoftRatio)
            || this.antiExploit.chunkGenHeapSoftRatio < 0.50
            || this.antiExploit.chunkGenHeapSoftRatio > 0.95) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.chunk-gen-heap-soft-ratio must be in [0.50, 0.95], got "
                    + this.antiExploit.chunkGenHeapSoftRatio
            );
        }
        if (!Double.isFinite(this.antiExploit.chunkGenHeapHardRatio)
            || this.antiExploit.chunkGenHeapHardRatio < this.antiExploit.chunkGenHeapSoftRatio + 0.05
            || this.antiExploit.chunkGenHeapHardRatio > 0.98) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.chunk-gen-heap-hard-ratio must be in [soft + 0.05, 0.98], got "
                    + this.antiExploit.chunkGenHeapHardRatio
            );
        }
        if (this.antiExploit.serverboundNbtMaxBytes < 4096) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.serverbound-nbt-max-bytes must be >= 4096, got "
                    + this.antiExploit.serverboundNbtMaxBytes
            );
        }
        if (this.antiExploit.serverboundNbtMaxDepth < 8 || this.antiExploit.serverboundNbtMaxDepth > 512) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.serverbound-nbt-max-depth must be in [8, 512], got "
                    + this.antiExploit.serverboundNbtMaxDepth
            );
        }
        if (this.antiExploit.maxBookPages < 1) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.max-book-pages must be >= 1, got "
                    + this.antiExploit.maxBookPages
            );
        }
        if (this.antiExploit.maxBookPageUtf8Bytes < 64) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.max-book-page-utf8-bytes must be >= 64, got "
                    + this.antiExploit.maxBookPageUtf8Bytes
            );
        }
        if (this.antiExploit.maxMalformedPacketsPerSecond < 1) {
            throw new ConfigurateException(
                "goldleaf.yml anti-exploit.max-malformed-packets-per-second must be >= 1, got "
                    + this.antiExploit.maxMalformedPacketsPerSecond
            );
        }
        if (this.bots.maxTotal < 1) {
            throw new ConfigurateException(
                "goldleaf.yml bots.max-total must be >= 1, got " + this.bots.maxTotal
            );
        }
        if (this.bots.maxPerPlayer < 1) {
            throw new ConfigurateException(
                "goldleaf.yml bots.max-per-player must be >= 1, got " + this.bots.maxPerPlayer
            );
        }
        if (this.bots.maxPerPlayer > this.bots.maxTotal) {
            throw new ConfigurateException(
                "goldleaf.yml bots.max-per-player (" + this.bots.maxPerPlayer
                    + ") must be <= bots.max-total (" + this.bots.maxTotal + ")"
            );
        }
        if (this.compute.maxVramBytesPerOwner < 1024L * 1024L) {
            throw new ConfigurateException(
                "goldleaf.yml compute.max-vram-bytes-per-owner must be >= 1048576, got "
                    + this.compute.maxVramBytesPerOwner
            );
        }
        if (this.compute.maxTotalVramBytes < this.compute.maxVramBytesPerOwner) {
            throw new ConfigurateException(
                "goldleaf.yml compute.max-total-vram-bytes (" + this.compute.maxTotalVramBytes
                    + ") must be >= compute.max-vram-bytes-per-owner (" + this.compute.maxVramBytesPerOwner + ")"
            );
        }
        if (this.compute.maxGpuBudgetMsPerTick < 1 || this.compute.maxGpuBudgetMsPerTick > 40) {
            throw new ConfigurateException(
                "goldleaf.yml compute.max-gpu-budget-ms-per-tick must be in [1, 40], got "
                    + this.compute.maxGpuBudgetMsPerTick
            );
        }
        if (this.compute.workerThreads < 1 || this.compute.workerThreads > 16) {
            throw new ConfigurateException(
                "goldleaf.yml compute.worker-threads must be in [1, 16], got "
                    + this.compute.workerThreads
            );
        }
        if (this.compute.arbiter == null) {
            this.compute.arbiter = new Compute.Arbiter();
        }
        if (this.compute.arbiter.worldgenQuietWindowMs < 50) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.worldgen-quiet-window-ms must be >= 50, got "
                    + this.compute.arbiter.worldgenQuietWindowMs
            );
        }
        if (this.compute.arbiter.steadyStateMaxVramSharePct < 10 || this.compute.arbiter.steadyStateMaxVramSharePct > 90) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.steady-state-max-vram-share-pct must be in [10, 90], got "
                    + this.compute.arbiter.steadyStateMaxVramSharePct
            );
        }
        if (this.compute.arbiter.p2MaxDispatchMs < 1 || this.compute.arbiter.p2MaxDispatchMs > 10) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.p2-max-dispatch-ms must be in [1, 10], got "
                    + this.compute.arbiter.p2MaxDispatchMs
            );
        }
        if (this.compute.arbiter.pacerMaxLendPct < 0 || this.compute.arbiter.pacerMaxLendPct > 80) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.pacer-max-lend-pct must be in [0, 80], got "
                    + this.compute.arbiter.pacerMaxLendPct
            );
        }
        if (this.compute.arbiter.autosaveLcaPackMinSections < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.autosave-lca-pack-min-sections must be >= 1, got "
                    + this.compute.arbiter.autosaveLcaPackMinSections
            );
        }
        if (this.compute.arbiter.wireUnpackMinSections < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.wire-unpack-min-sections must be >= 1, got "
                    + this.compute.arbiter.wireUnpackMinSections
            );
        }
        if (this.compute.arbiter.wireUnpackIgpuMinSections < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.wire-unpack-igpu-min-sections must be >= 1, got "
                    + this.compute.arbiter.wireUnpackIgpuMinSections
            );
        }
        if (this.compute.arbiter.antiXrayMinSections < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.anti-xray-min-sections must be >= 1, got "
                    + this.compute.arbiter.antiXrayMinSections
            );
        }
        if (this.compute.arbiter.dynamicLightMinChunks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.dynamic-light-min-chunks must be >= 1, got "
                    + this.compute.arbiter.dynamicLightMinChunks
            );
        }
        if (this.compute.arbiter.massExplosionMinBatch < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.mass-explosion-min-batch must be >= 1, got "
                    + this.compute.arbiter.massExplosionMinBatch
            );
        }
        if (this.compute.arbiter.trackerBroadphaseMinPairs < 1) {
            throw new ConfigurateException(
                "goldleaf.yml compute.arbiter.tracker-broadphase-min-pairs must be >= 1, got "
                    + this.compute.arbiter.trackerBroadphaseMinPairs
            );
        }
        if (this.network.gpuChunkWireBatchWindowMs < 1 || this.network.gpuChunkWireBatchWindowMs > 10) {
            throw new ConfigurateException(
                "goldleaf.yml network.gpu-chunk-wire-batch-window-ms must be in [1, 10], got "
                    + this.network.gpuChunkWireBatchWindowMs
            );
        }
        if (this.network.gpuChunkWireMinSections < 1 || this.network.gpuChunkWireMinSections > 256) {
            throw new ConfigurateException(
                "goldleaf.yml network.gpu-chunk-wire-min-sections must be in [1, 256], got "
                    + this.network.gpuChunkWireMinSections
            );
        }
        if (this.entities == null) {
            this.entities = new Entities();
        }
        if (this.entities.advanced == null) {
            this.entities.advanced = new Entities.Advanced();
        }
        if (this.entities.fastPathfinding == null) {
            throw new ConfigurateException(
                "goldleaf.yml entities.fast-pathfinding must not be null (expected 'off', 'under-load', or 'always')"
            );
        }
        final String normalizedFastPath = normalizeOffAlias(this.entities.fastPathfinding);
        if (!"off".equals(normalizedFastPath)
            && !"under-load".equals(normalizedFastPath)
            && !"always".equals(normalizedFastPath)) {
            throw new ConfigurateException(
                "goldleaf.yml entities.fast-pathfinding must be 'off', 'under-load', or 'always', got '"
                    + this.entities.fastPathfinding + "'"
            );
        }
        this.entities.fastPathfinding = normalizedFastPath;
        final Entities.Advanced entAdv = this.entities.advanced;
        if (entAdv.minEntities < 1) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.min-entities must be >= 1, got " + entAdv.minEntities
            );
        }
        if (entAdv.maxEntitiesPerRegion < 256 || entAdv.maxEntitiesPerRegion > 65536) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.max-entities-per-region must be in [256, 65536], got "
                    + entAdv.maxEntitiesPerRegion
            );
        }
        if (entAdv.backend == null) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.backend must not be null (expected 'auto', 'gpu', or 'cpu')"
            );
        }
        final String normalizedEntityBackend = entAdv.backend.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"auto".equals(normalizedEntityBackend)
            && !"gpu".equals(normalizedEntityBackend)
            && !"cpu".equals(normalizedEntityBackend)) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.backend must be 'auto', 'gpu', or 'cpu', got '"
                    + entAdv.backend + "'"
            );
        }
        entAdv.backend = normalizedEntityBackend;
        if (!Double.isFinite(entAdv.fastPathEnterMspt)
            || entAdv.fastPathEnterMspt < 1.0D
            || entAdv.fastPathEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.fast-path-enter-mspt must be in [1.0, 200.0], got "
                    + entAdv.fastPathEnterMspt
            );
        }
        if (!Double.isFinite(entAdv.fastPathExitMspt)
            || entAdv.fastPathExitMspt < 0.5D
            || entAdv.fastPathExitMspt >= entAdv.fastPathEnterMspt) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.fast-path-exit-mspt must be in [0.5, fast-path-enter-mspt), got "
                    + entAdv.fastPathExitMspt
            );
        }
        if (entAdv.fastPathMaxSteps < 1 || entAdv.fastPathMaxSteps > 32) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.fast-path-max-steps must be in [1, 32], got "
                    + entAdv.fastPathMaxSteps
            );
        }
        if (entAdv.fastPathRetryCooldownTicks < 10 || entAdv.fastPathRetryCooldownTicks > 400) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.fast-path-retry-cooldown-ticks must be in [10, 400], got "
                    + entAdv.fastPathRetryCooldownTicks
            );
        }
        if (entAdv.fastPathWeightsFile == null) {
            entAdv.fastPathWeightsFile = "";
        }
        entAdv.k4Backend = entAdv.k4Backend == null
            ? "auto"
            : entAdv.k4Backend.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"auto".equals(entAdv.k4Backend)
            && !"npu".equals(entAdv.k4Backend)
            && !"vnni".equals(entAdv.k4Backend)
            && !"cpu".equals(entAdv.k4Backend)
            && !"gpu".equals(entAdv.k4Backend)
            && !"vulkan".equals(entAdv.k4Backend)
            && !"java".equals(entAdv.k4Backend)) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.k4-backend must be one of auto|npu|vnni|cpu|gpu|vulkan|java, got '"
                    + entAdv.k4Backend + "'"
            );
        }
        if (!Double.isFinite(entAdv.throttleEnterMspt)
            || entAdv.throttleEnterMspt < 1.0D
            || entAdv.throttleEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.throttle-enter-mspt must be in [1.0, 200.0], got "
                    + entAdv.throttleEnterMspt
            );
        }
        if (this.entities.voxelArenaMaxMib < 8 || this.entities.voxelArenaMaxMib > 512) {
            throw new ConfigurateException(
                "goldleaf.yml entities.voxel-arena-max-mib must be in [8, 512], got "
                    + this.entities.voxelArenaMaxMib
            );
        }
        if (!Double.isFinite(this.entities.parallelMobEngineEnterMspt)
            || this.entities.parallelMobEngineEnterMspt < 5.0D
            || this.entities.parallelMobEngineEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-mob-engine-enter-mspt must be in [5.0, 200.0], got "
                    + this.entities.parallelMobEngineEnterMspt
            );
        }
        if (!Double.isFinite(this.entities.parallelMobEngineExitMspt)
            || this.entities.parallelMobEngineExitMspt < 1.0D
            || this.entities.parallelMobEngineExitMspt > this.entities.parallelMobEngineEnterMspt) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-mob-engine-exit-mspt must be in [1.0, enter-mspt], got "
                    + this.entities.parallelMobEngineExitMspt
            );
        }
        if (this.entities.parallelMobEngineMinMobs < 16 || this.entities.parallelMobEngineMinMobs > 16384) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-mob-engine-min-mobs must be in [16, 16384], got "
                    + this.entities.parallelMobEngineMinMobs
            );
        }
        if (this.entities.parallelMobEngineMaxWorkers < 0 || this.entities.parallelMobEngineMaxWorkers > 32) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-mob-engine-max-workers must be in [0, 32], got "
                    + this.entities.parallelMobEngineMaxWorkers
            );
        }
        if (this.entities.parallelEntitySensorsMinMobs < 4 || this.entities.parallelEntitySensorsMinMobs > 4096) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-entity-sensors-min-mobs must be in [4, 4096], got "
                    + this.entities.parallelEntitySensorsMinMobs
            );
        }
        if (this.entities.parallelPathfindingMinMobs < 2 || this.entities.parallelPathfindingMinMobs > 4096) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-pathfinding-min-mobs must be in [2, 4096], got "
                    + this.entities.parallelPathfindingMinMobs
            );
        }
        if (this.entities.parallelPathfindingMaxNodes < 32 || this.entities.parallelPathfindingMaxNodes > 2048) {
            throw new ConfigurateException(
                "goldleaf.yml entities.parallel-pathfinding-max-nodes must be in [32, 2048], got "
                    + this.entities.parallelPathfindingMaxNodes
            );
        }
        if (!Double.isFinite(this.entities.travelSpawnDampingSpeedBps)
            || this.entities.travelSpawnDampingSpeedBps < 2.0D
            || this.entities.travelSpawnDampingSpeedBps > 100.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.travel-spawn-damping-speed-bps must be in [2.0, 100.0], got "
                    + this.entities.travelSpawnDampingSpeedBps
            );
        }
        if (this.entities.travelSpawnDampingSustainTicks < 1 || this.entities.travelSpawnDampingSustainTicks > 400) {
            throw new ConfigurateException(
                "goldleaf.yml entities.travel-spawn-damping-sustain-ticks must be in [1, 400], got "
                    + this.entities.travelSpawnDampingSustainTicks
            );
        }
        if (!Double.isFinite(this.entities.travelSpawnDampingEnterMspt)
            || this.entities.travelSpawnDampingEnterMspt < 0.0D
            || this.entities.travelSpawnDampingEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.travel-spawn-damping-enter-mspt must be in [0.0, 200.0], got "
                    + this.entities.travelSpawnDampingEnterMspt
            );
        }
        if (this.entities.travelSpawnDampingEnterEntities < 0 || this.entities.travelSpawnDampingEnterEntities > 100_000) {
            throw new ConfigurateException(
                "goldleaf.yml entities.travel-spawn-damping-enter-entities must be in [0, 100000], got "
                    + this.entities.travelSpawnDampingEnterEntities
            );
        }
        if (!Double.isFinite(this.entities.regionSpawnRateLimitEnterMspt)
            || this.entities.regionSpawnRateLimitEnterMspt < 5.0D
            || this.entities.regionSpawnRateLimitEnterMspt > 200.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.region-spawn-rate-limit-enter-mspt must be in [5.0, 200.0], got "
                    + this.entities.regionSpawnRateLimitEnterMspt
            );
        }
        if (this.entities.regionSpawnRateLimitMaxPerTick < 1 || this.entities.regionSpawnRateLimitMaxPerTick > 1024) {
            throw new ConfigurateException(
                "goldleaf.yml entities.region-spawn-rate-limit-max-per-tick must be in [1, 1024], got "
                    + this.entities.regionSpawnRateLimitMaxPerTick
            );
        }
        if (this.entities.regionSpawnRateLimitMaxPerSecond < 1 || this.entities.regionSpawnRateLimitMaxPerSecond > 4096) {
            throw new ConfigurateException(
                "goldleaf.yml entities.region-spawn-rate-limit-max-per-second must be in [1, 4096], got "
                    + this.entities.regionSpawnRateLimitMaxPerSecond
            );
        }
        if (!Double.isFinite(entAdv.throttleExitMspt)
            || entAdv.throttleExitMspt < 0.5D
            || entAdv.throttleExitMspt >= entAdv.throttleEnterMspt) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.throttle-exit-mspt must be in [0.5, throttle-enter-mspt), got "
                    + entAdv.throttleExitMspt
            );
        }
        if (!Double.isFinite(entAdv.throttleEmergencyMspt)
            || entAdv.throttleEmergencyMspt < entAdv.throttleEnterMspt
            || entAdv.throttleEmergencyMspt > 250.0D) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.throttle-emergency-mspt must be in [throttle-enter-mspt, 250.0], got "
                    + entAdv.throttleEmergencyMspt
            );
        }
        if (entAdv.throttleStartDistance < 0 || entAdv.throttleStartDistance > 128) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.throttle-start-distance must be in [0, 128], got "
                    + entAdv.throttleStartDistance
            );
        }
        if (entAdv.throttleMaxInterval < 2 || entAdv.throttleMaxInterval > 20) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.throttle-max-interval must be in [2, 20], got "
                    + entAdv.throttleMaxInterval
            );
        }
        if (entAdv.unreachablePoiCacheTtlTicks < 20 || entAdv.unreachablePoiCacheTtlTicks > 400) {
            throw new ConfigurateException(
                "goldleaf.yml entities.advanced.unreachable-poi-cache-ttl-ticks must be in [20, 400], got "
                    + entAdv.unreachablePoiCacheTtlTicks
            );
        }
        if (this.nativeAccel.offheapSlabMaxMb < 4 || this.nativeAccel.offheapSlabMaxMb > 512) {
            throw new ConfigurateException(
                "goldleaf.yml native-accel.offheap-slab-max-mb must be in [4, 512], got "
                    + this.nativeAccel.offheapSlabMaxMb
            );
        }
        if (this.sharding == null) {
            this.sharding = new Sharding();
        }
        if (this.sharding.nodeId == null || this.sharding.nodeId.isBlank()) {
            throw new ConfigurateException("goldleaf.yml sharding.node-id must not be blank");
        }
        if (this.sharding.bindHost == null || this.sharding.bindHost.isBlank()) {
            throw new ConfigurateException("goldleaf.yml sharding.bind-host must not be blank");
        }
        if (this.sharding.bindPort != 0 && (this.sharding.bindPort < 1024 || this.sharding.bindPort > 65535)) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.bind-port must be 0 or in [1024, 65535], got " + this.sharding.bindPort
            );
        }
        if (this.sharding.leaseTtlMs < 1_000L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.lease-ttl-ms must be >= 1000, got " + this.sharding.leaseTtlMs
            );
        }
        if (this.sharding.handoffCooldownMs < 100L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.handoff-cooldown-ms must be >= 100, got " + this.sharding.handoffCooldownMs
            );
        }
        if (this.sharding.handoffHysteresisBlocks < 0 || this.sharding.handoffHysteresisBlocks > 128) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.handoff-hysteresis-blocks must be in [0, 128], got "
                    + this.sharding.handoffHysteresisBlocks
            );
        }
        if (this.sharding.peers == null) {
            this.sharding.peers = new java.util.LinkedHashMap<>();
        }
        for (final var entry : this.sharding.peers.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new ConfigurateException("goldleaf.yml sharding.peers keys must not be blank");
            }
            if (entry.getValue() == null || entry.getValue().isBlank() || !entry.getValue().contains(":")) {
                throw new ConfigurateException(
                    "goldleaf.yml sharding.peers[" + entry.getKey() + "] must be host:port, got " + entry.getValue()
                );
            }
        }
        if (this.sharding.storage == null) {
            this.sharding.storage = new Sharding.Storage();
        }
        if (this.sharding.storage.localNvmeCacheMaxMb < 0L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.local-nvme-cache-max-mb must be >= 0, got "
                    + this.sharding.storage.localNvmeCacheMaxMb
            );
        }
        if (this.sharding.storage.coldSyncIntervalSec < 5) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.cold-sync-interval-sec must be >= 5, got "
                    + this.sharding.storage.coldSyncIntervalSec
            );
        }
        if (this.sharding.storage.coldStoreDir == null) {
            this.sharding.storage.coldStoreDir = "";
        }
        if (this.sharding.storage.sharedPlayerdataDir == null) {
            this.sharding.storage.sharedPlayerdataDir = "";
        }
        if (this.sharding.storage.coldUploadMaxMbps < 0) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.cold-upload-max-mbps must be >= 0, got "
                    + this.sharding.storage.coldUploadMaxMbps
            );
        }
        if (this.sharding.storage.overlapRingRegions < 0 || this.sharding.storage.overlapRingRegions > 4) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.overlap-ring-regions must be in [0, 4], got "
                    + this.sharding.storage.overlapRingRegions
            );
        }
        if (this.sharding.storage.coldStoreMode == null || this.sharding.storage.coldStoreMode.isBlank()) {
            this.sharding.storage.coldStoreMode = "FILESYSTEM";
        } else {
            this.sharding.storage.coldStoreMode = this.sharding.storage.coldStoreMode.trim().toUpperCase(java.util.Locale.ROOT);
        }
        if (!"FILESYSTEM".equals(this.sharding.storage.coldStoreMode)
            && !"ERASURE_CODED_PEER".equals(this.sharding.storage.coldStoreMode)) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.cold-store-mode must be FILESYSTEM or ERASURE_CODED_PEER, got '"
                    + this.sharding.storage.coldStoreMode + "'"
            );
        }
        if (this.sharding.storage.erasureShardDir == null) {
            this.sharding.storage.erasureShardDir = "";
        }
        if (this.sharding.storage.erasureDataShards < 1 || this.sharding.storage.erasureDataShards > 16) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.erasure-data-shards must be in [1, 16], got "
                    + this.sharding.storage.erasureDataShards
            );
        }
        if (this.sharding.storage.erasureParityShards < 1 || this.sharding.storage.erasureParityShards > 8) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.erasure-parity-shards must be in [1, 8], got "
                    + this.sharding.storage.erasureParityShards
            );
        }
        if (this.sharding.storage.erasureRpcTimeoutMs <= 0L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.storage.erasure-rpc-timeout-ms must be > 0, got "
                    + this.sharding.storage.erasureRpcTimeoutMs
            );
        }
        if (this.sharding.visibility == null) {
            this.sharding.visibility = new Sharding.Visibility();
        }
        if (this.sharding.visibility.viewDistanceBlocks < 16 || this.sharding.visibility.viewDistanceBlocks > 512) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.visibility.view-distance-blocks must be in [16, 512], got "
                    + this.sharding.visibility.viewDistanceBlocks
            );
        }
        if (this.sharding.visibility.maxVisibleShadowPlayers < 0 || this.sharding.visibility.maxVisibleShadowPlayers > 256) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.visibility.max-visible-shadow-players must be in [0, 256], got "
                    + this.sharding.visibility.maxVisibleShadowPlayers
            );
        }
        if (this.sharding.visibility.broadcastIntervalMs < 50 || this.sharding.visibility.broadcastIntervalMs > 1_000) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.visibility.broadcast-interval-ms must be in [50, 1000], got "
                    + this.sharding.visibility.broadcastIntervalMs
            );
        }
        if (this.sharding.localeGroup == null || this.sharding.localeGroup.isBlank()) {
            this.sharding.localeGroup = "global";
        } else {
            this.sharding.localeGroup = this.sharding.localeGroup.trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (this.sharding.serverGroup == null || this.sharding.serverGroup.isBlank()) {
            this.sharding.serverGroup = "default";
        } else {
            this.sharding.serverGroup = this.sharding.serverGroup.trim().toLowerCase(java.util.Locale.ROOT);
            if (this.sharding.serverGroup.length() > 32) {
                throw new ConfigurateException(
                    "goldleaf.yml sharding.server-group must be <= 32 characters (S-004): "
                        + this.sharding.serverGroup
                );
            }
        }
        if (this.sharding.clusterSecret == null) {
            this.sharding.clusterSecret = "";
        }
        if (this.sharding.join == null) {
            this.sharding.join = new java.util.ArrayList<>();
        } else {
            this.sharding.join.removeIf(s -> s == null || s.isBlank());
        }
        if (!this.sharding.join.isEmpty() && this.sharding.clusterSecret.isBlank()) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.cluster-secret must not be blank when sharding.join is non-empty (S-004)"
            );
        }
        if (this.sharding.enabled
            && this.sharding.clusterSecret.isBlank()
            && !isLoopbackBindHost(this.sharding.bindHost)) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.cluster-secret must not be blank when sharding.enabled is true and sharding.bind-host is non-loopback ('"
                    + this.sharding.bindHost + "', S-004)"
            );
        }
        if (this.sharding.clockSkewMaxMs <= 0L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.clock-skew-max-ms must be > 0, got " + this.sharding.clockSkewMaxMs
            );
        }
        if (this.sharding.mcAdvertiseHost == null) {
            this.sharding.mcAdvertiseHost = "";
        }
        if (this.sharding.mcAdvertisePort < 0 || this.sharding.mcAdvertisePort > 65_535) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.mc-advertise-port must be in [0, 65535], got "
                    + this.sharding.mcAdvertisePort
            );
        }
        if (this.sharding.lshdAdvertiseHost == null) {
            this.sharding.lshdAdvertiseHost = "";
        }
        if (this.sharding.lshdAdvertisePort < 0 || this.sharding.lshdAdvertisePort > 65_535) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.lshd-advertise-port must be in [0, 65535], got "
                    + this.sharding.lshdAdvertisePort
            );
        }
        if (this.sharding.placement == null) {
            this.sharding.placement = new Sharding.Placement();
        }
        if (this.sharding.placement.policy == null || this.sharding.placement.policy.isBlank()) {
            this.sharding.placement.policy = "SPATIAL_DECLUSTERED_RAID1";
        } else {
            this.sharding.placement.policy = this.sharding.placement.policy.trim().toUpperCase(java.util.Locale.ROOT);
        }
        if (!"NONE".equals(this.sharding.placement.policy)
            && !"STATIC".equals(this.sharding.placement.policy)
            && !"SPATIAL_DECLUSTERED_RAID1".equals(this.sharding.placement.policy)) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.policy must be NONE, STATIC, or SPATIAL_DECLUSTERED_RAID1, got "
                    + this.sharding.placement.policy
            );
        }
        if (!Double.isFinite(this.sharding.placement.capacityWeight)
            || this.sharding.placement.capacityWeight < 0.0D
            || this.sharding.placement.capacityWeight > 16.0D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.capacity-weight must be in [0.0, 16.0], got "
                    + this.sharding.placement.capacityWeight
            );
        }
        if (this.sharding.placement.replicationFactor < 1 || this.sharding.placement.replicationFactor > 4) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.replication-factor must be in [1, 4], got "
                    + this.sharding.placement.replicationFactor
            );
        }
        if (this.sharding.placement.mirrorSyncIntervalSec < 5) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.mirror-sync-interval-sec must be >= 5, got "
                    + this.sharding.placement.mirrorSyncIntervalSec
            );
        }
        if (this.sharding.placement.staticTerritories == null) {
            this.sharding.placement.staticTerritories = new java.util.ArrayList<>();
        } else {
            for (final Sharding.Placement.StaticTerritory territory : this.sharding.placement.staticTerritories) {
                if (territory == null
                    || territory.world == null || territory.world.isBlank()
                    || territory.primaryShard == null || territory.primaryShard.isBlank()
                    || territory.minRegionX > territory.maxRegionX
                    || territory.minRegionZ > territory.maxRegionZ) {
                    throw new ConfigurateException(
                        "goldleaf.yml sharding.placement.static-territories entry has invalid bounds or blank world/primary-shard"
                    );
                }
            }
        }
        if (this.sharding.placement.heartbeatIntervalMs < 250L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.heartbeat-interval-ms must be >= 250, got "
                    + this.sharding.placement.heartbeatIntervalMs
            );
        }
        if (this.sharding.placement.heartbeatMissThreshold < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.heartbeat-miss-threshold must be >= 1, got "
                    + this.sharding.placement.heartbeatMissThreshold
            );
        }
        if (this.sharding.placement.softPlayerCap <= 0) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.soft-player-cap must be > 0, got "
                    + this.sharding.placement.softPlayerCap
            );
        }
        if (!Double.isFinite(this.sharding.placement.msptSoftCeiling)
            || this.sharding.placement.msptSoftCeiling <= 0.0D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.mspt-soft-ceiling must be finite and > 0, got "
                    + this.sharding.placement.msptSoftCeiling
            );
        }
        if (this.sharding.placement.leaseTransferPrewarmTimeoutMs < 200L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.lease-transfer-prewarm-timeout-ms must be >= 200, got "
                    + this.sharding.placement.leaseTransferPrewarmTimeoutMs
            );
        }
        if (this.sharding.placement.leaseTransferQuiesceTimeoutMs < 100L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.lease-transfer-quiesce-timeout-ms must be >= 100, got "
                    + this.sharding.placement.leaseTransferQuiesceTimeoutMs
            );
        }
        if (!Double.isFinite(this.sharding.placement.localeMigrationMajorityRatio)
            || this.sharding.placement.localeMigrationMajorityRatio < 0.50D
            || this.sharding.placement.localeMigrationMajorityRatio > 1.00D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.locale-migration-majority-ratio must be in [0.50, 1.00], got "
                    + this.sharding.placement.localeMigrationMajorityRatio
            );
        }
        if (this.sharding.placement.localeMigrationCooldownSec < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.locale-migration-cooldown-sec must be >= 1, got "
                    + this.sharding.placement.localeMigrationCooldownSec
            );
        }
        if (this.sharding.placement.localeMigrationCombatFreezeMs < 0L) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.locale-migration-combat-freeze-ms must be >= 0, got "
                    + this.sharding.placement.localeMigrationCombatFreezeMs
            );
        }
        if (!Double.isFinite(this.sharding.placement.rebalanceMsptDelta)
            || this.sharding.placement.rebalanceMsptDelta <= 0.0D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.rebalance-mspt-delta must be finite and > 0, got "
                    + this.sharding.placement.rebalanceMsptDelta
            );
        }
        if (this.sharding.placement.rebalanceHoldSec < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.rebalance-hold-sec must be >= 1, got "
                    + this.sharding.placement.rebalanceHoldSec
            );
        }
        if (this.sharding.placement.rebalanceCooldownSec < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.rebalance-cooldown-sec must be >= 1, got "
                    + this.sharding.placement.rebalanceCooldownSec
            );
        }
        if (!Double.isFinite(this.sharding.placement.seamPerimeterWeight)
            || this.sharding.placement.seamPerimeterWeight < 0.0D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.placement.seam-perimeter-weight must be finite and >= 0, got "
                    + this.sharding.placement.seamPerimeterWeight
            );
        }
        this.validateCrowdOffloadConfig();
        this.validateTieredResidencyAndEntityConfig();
        this.validateHistoryConfig();
        this.validateTelemetryConfig();
        this.configVersion = CURRENT_VERSION;
    }

    private void validateTieredResidencyAndEntityConfig() throws ConfigurateException {
        if (this.nativeAccel.pageCacheAdvisorMinFileBytes < 0L) {
            throw new ConfigurateException(
                "goldleaf.yml native-accel.page-cache-advisor-min-file-bytes must be >= 0, got "
                    + this.nativeAccel.pageCacheAdvisorMinFileBytes
            );
        }
        if (this.threading.dynamicSimMinDistance < 2) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-min-distance must be >= 2, got "
                    + this.threading.dynamicSimMinDistance
            );
        }
        if (!Double.isFinite(this.threading.dynamicSimPressureMsptMs)
            || this.threading.dynamicSimPressureMsptMs < 15.0D
            || this.threading.dynamicSimPressureMsptMs > 48.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-pressure-mspt-ms must be in [15.0, 48.0], got "
                    + this.threading.dynamicSimPressureMsptMs
            );
        }
        if (!Double.isFinite(this.threading.dynamicSimHeapTriggerRatio)
            || this.threading.dynamicSimHeapTriggerRatio <= 0.0D
            || this.threading.dynamicSimHeapTriggerRatio > 1.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-heap-trigger-ratio must be in (0.0, 1.0], got "
                    + this.threading.dynamicSimHeapTriggerRatio
            );
        }
        if (!Double.isFinite(this.threading.dynamicSimSlabTriggerRatio)
            || this.threading.dynamicSimSlabTriggerRatio <= 0.0D
            || this.threading.dynamicSimSlabTriggerRatio > 1.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-slab-trigger-ratio must be in (0.0, 1.0], got "
                    + this.threading.dynamicSimSlabTriggerRatio
            );
        }
        if (this.threading.dynamicSimStepDownHoldTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-step-down-hold-ticks must be >= 1, got "
                    + this.threading.dynamicSimStepDownHoldTicks
            );
        }
        if (this.threading.dynamicSimStepUpCalmTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-step-up-calm-ticks must be >= 1, got "
                    + this.threading.dynamicSimStepUpCalmTicks
            );
        }
        if (!Double.isFinite(this.threading.dynamicSimPinEmergencyMsptMs)
            || this.threading.dynamicSimPinEmergencyMsptMs <= 0.0D) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-pin-emergency-mspt-ms must be finite and > 0, got "
                    + this.threading.dynamicSimPinEmergencyMsptMs
            );
        }
        if (this.threading.dynamicSimMaxPinnedChunks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml threading.dynamic-sim-max-pinned-chunks must be >= 1, got "
                    + this.threading.dynamicSimMaxPinnedChunks
            );
        }
        if (this.storage.ghostViewRingEvictMarginBeyondSim < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.ghost-view-ring-evict-margin-beyond-sim must be >= 1, got "
                    + this.storage.ghostViewRingEvictMarginBeyondSim
            );
        }
        if (this.storage.ghostViewRingRecallHysteresis < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.ghost-view-ring-recall-hysteresis must be >= 1, got "
                    + this.storage.ghostViewRingRecallHysteresis
            );
        }
        if (this.storage.ghostViewRingMaxEvictionsPerTick < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.ghost-view-ring-max-evictions-per-tick must be >= 1, got "
                    + this.storage.ghostViewRingMaxEvictionsPerTick
            );
        }
        if (!Double.isFinite(this.storage.ghostViewRingTriggerHeapRatio)
            || this.storage.ghostViewRingTriggerHeapRatio < 0.0D
            || this.storage.ghostViewRingTriggerHeapRatio > 1.0D) {
            throw new ConfigurateException(
                "goldleaf.yml storage.ghost-view-ring-trigger-heap-ratio must be in [0.0, 1.0], got "
                    + this.storage.ghostViewRingTriggerHeapRatio
            );
        }
        if (this.storage.ioReadRegionElevatorMode == null || this.storage.ioReadRegionElevatorMode.isBlank()) {
            this.storage.ioReadRegionElevatorMode = "auto";
        } else {
            this.storage.ioReadRegionElevatorMode = this.storage.ioReadRegionElevatorMode.trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (!"auto".equals(this.storage.ioReadRegionElevatorMode)
            && !"true".equals(this.storage.ioReadRegionElevatorMode)
            && !"false".equals(this.storage.ioReadRegionElevatorMode)) {
            throw new ConfigurateException(
                "goldleaf.yml storage.io-read-region-elevator-mode must be auto, true, or false, got "
                    + this.storage.ioReadRegionElevatorMode
            );
        }
        if (this.storage.ioReadElevatorMaxBurstPerRegion < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.io-read-elevator-max-burst-per-region must be >= 1, got "
                    + this.storage.ioReadElevatorMaxBurstPerRegion
            );
        }
        if (this.storage.ioReadElevatorMaxConcurrentRegions < 1) {
            throw new ConfigurateException(
                "goldleaf.yml storage.io-read-elevator-max-concurrent-regions must be >= 1, got "
                    + this.storage.ioReadElevatorMaxConcurrentRegions
            );
        }
        if (this.storage.directLcaStreamWorkers < 1 || this.storage.directLcaStreamWorkers > 16) {
            throw new ConfigurateException(
                "goldleaf.yml storage.direct-lca-stream-workers must be in [1, 16], got "
                    + this.storage.directLcaStreamWorkers
            );
        }
        if (this.storage.directLcaStreamMaxInflightPerPlayer < 2 || this.storage.directLcaStreamMaxInflightPerPlayer > 64) {
            throw new ConfigurateException(
                "goldleaf.yml storage.direct-lca-stream-max-inflight-per-player must be in [2, 64], got "
                    + this.storage.directLcaStreamMaxInflightPerPlayer
            );
        }
        if (this.storage.directLcaStreamMaxInflightGlobal < 16 || this.storage.directLcaStreamMaxInflightGlobal > 2048) {
            throw new ConfigurateException(
                "goldleaf.yml storage.direct-lca-stream-max-inflight-global must be in [16, 2048], got "
                    + this.storage.directLcaStreamMaxInflightGlobal
            );
        }
        if (this.entities.confinedMobQuietWindowTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml entities.confined-mob-quiet-window-ticks must be >= 1, got "
                    + this.entities.confinedMobQuietWindowTicks
            );
        }
        if (this.entities.confinedMobMaxFoldedTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml entities.confined-mob-max-folded-ticks must be >= 1, got "
                    + this.entities.confinedMobMaxFoldedTicks
            );
        }
        if (this.entities.ticklessQuietWindowTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml entities.tickless-quiet-window-ticks must be >= 1, got "
                    + this.entities.ticklessQuietWindowTicks
            );
        }
        if (this.entities.ticklessMaxSleepTicks < 1 || this.entities.ticklessMaxSleepTicks > 16383) {
            throw new ConfigurateException(
                "goldleaf.yml entities.tickless-max-sleep-ticks must be in [1, 16383], got "
                    + this.entities.ticklessMaxSleepTicks
            );
        }
        if (this.entities.ticklessNonMobQuietWindowTicks < 1) {
            throw new ConfigurateException(
                "goldleaf.yml entities.tickless-non-mob-quiet-window-ticks must be >= 1, got "
                    + this.entities.ticklessNonMobQuietWindowTicks
            );
        }
        if (this.network.trackerEntityStormThreshold < 0) {
            throw new ConfigurateException(
                "goldleaf.yml network.tracker-entity-storm-threshold must be >= 0, got "
                    + this.network.trackerEntityStormThreshold
            );
        }
        if (this.network.trackerEntityStormSpawnBudgetPerViewer < 1) {
            throw new ConfigurateException(
                "goldleaf.yml network.tracker-entity-storm-spawn-budget-per-viewer must be >= 1, got "
                    + this.network.trackerEntityStormSpawnBudgetPerViewer
            );
        }
        if (this.network.trackerEntityStormMinItemRange < 4 || this.network.trackerEntityStormMinItemRange > 64) {
            throw new ConfigurateException(
                "goldleaf.yml network.tracker-entity-storm-min-item-range must be in [4, 64], got "
                    + this.network.trackerEntityStormMinItemRange
            );
        }
        if (this.network.broadcastLodEnterViewers < 16) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-enter-viewers must be >= 16, got "
                    + this.network.broadcastLodEnterViewers
            );
        }
        if (this.network.broadcastLodExitViewers < 8 || this.network.broadcastLodExitViewers > this.network.broadcastLodEnterViewers) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-exit-viewers must be in [8, broadcast-lod-enter-viewers], got "
                    + this.network.broadcastLodExitViewers
            );
        }
        if (!Double.isFinite(this.network.broadcastLodEnterMspt) || this.network.broadcastLodEnterMspt < 5.0D) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-enter-mspt must be >= 5.0, got "
                    + this.network.broadcastLodEnterMspt
            );
        }
        if (!Double.isFinite(this.network.broadcastLodExitMspt)
            || this.network.broadcastLodExitMspt < 1.0D
            || this.network.broadcastLodExitMspt > this.network.broadcastLodEnterMspt) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-exit-mspt must be in [1.0, broadcast-lod-enter-mspt], got "
                    + this.network.broadcastLodExitMspt
            );
        }
        if (this.network.broadcastLodRing1Radius < 8 || this.network.broadcastLodRing1Radius > 128) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-ring1-radius must be in [8, 128], got "
                    + this.network.broadcastLodRing1Radius
            );
        }
        if (this.network.broadcastLodRing2Radius <= this.network.broadcastLodRing1Radius
            || this.network.broadcastLodRing2Radius > 256) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-ring2-radius must be in (ring1, 256], got "
                    + this.network.broadcastLodRing2Radius
            );
        }
        if (this.network.broadcastLodCombatPinRadius < this.network.broadcastLodRing1Radius
            || this.network.broadcastLodCombatPinRadius > this.network.broadcastLodRing2Radius) {
            throw new ConfigurateException(
                "goldleaf.yml network.broadcast-lod-combat-pin-radius must be in [ring1, ring2], got "
                    + this.network.broadcastLodCombatPinRadius
            );
        }
        if (this.network.uplinkBudgetMbps < 0 || this.network.uplinkBudgetMbps > 100_000) {
            throw new ConfigurateException(
                "goldleaf.yml network.uplink-budget-mbps must be in [0, 100000], got "
                    + this.network.uplinkBudgetMbps
            );
        }
        if (this.network.lanBudgetMbps < 0 || this.network.lanBudgetMbps > 100_000) {
            throw new ConfigurateException(
                "goldleaf.yml network.lan-budget-mbps must be in [0, 100000], got "
                    + this.network.lanBudgetMbps
            );
        }
        if (this.network.perPlayerMaxKbps < 0 || this.network.perPlayerMaxKbps > 1_000_000) {
            throw new ConfigurateException(
                "goldleaf.yml network.per-player-max-kbps must be in [0, 1000000], got "
                    + this.network.perPlayerMaxKbps
            );
        }
        if (this.network.uplinkControlReservePct < 5 || this.network.uplinkControlReservePct > 50) {
            throw new ConfigurateException(
                "goldleaf.yml network.uplink-control-reserve-pct must be in [5, 50], got "
                    + this.network.uplinkControlReservePct
            );
        }
        if (!Double.isFinite(this.network.negotiatedClientUplinkWeight)
            || this.network.negotiatedClientUplinkWeight < 0.05D
            || this.network.negotiatedClientUplinkWeight > 1.0D) {
            throw new ConfigurateException(
                "goldleaf.yml network.negotiated-client-uplink-weight must be in [0.05, 1.0], got "
                    + this.network.negotiatedClientUplinkWeight
            );
        }
        if (this.network.quicksilverEntityFanoutMinViewers < 2) {
            throw new ConfigurateException(
                "goldleaf.yml network.quicksilver-entity-fanout-min-viewers must be >= 2, got "
                    + this.network.quicksilverEntityFanoutMinViewers
            );
        }
    }

    private void validateCrowdOffloadConfig() throws ConfigurateException {
        if (this.sharding.crowdOffload == null) {
            this.sharding.crowdOffload = new Sharding.CrowdOffload();
        }
        final Sharding.CrowdOffload co = this.sharding.crowdOffload;
        if (co.playerThreshold < 2) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.player-threshold must be >= 2, got " + co.playerThreshold
            );
        }
        if (co.releaseThreshold < 0 || co.releaseThreshold >= co.playerThreshold) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.release-threshold must be in [0, player-threshold), got "
                    + co.releaseThreshold + " vs " + co.playerThreshold
            );
        }
        if (!Double.isFinite(co.msptThreshold) || co.msptThreshold <= 0.0D) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.mspt-threshold must be finite and > 0, got " + co.msptThreshold
            );
        }
        if (co.holdSec < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.hold-sec must be >= 1, got " + co.holdSec
            );
        }
        if (co.cooldownSec < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.cooldown-sec must be >= 1, got " + co.cooldownSec
            );
        }
        if (co.maxOffloadShardsPerSection < 1 || co.maxOffloadShardsPerSection > 16) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.max-offload-shards-per-section must be in [1, 16], got "
                    + co.maxOffloadShardsPerSection
            );
        }
        if (co.kinematicsTopology == null || co.kinematicsTopology.isBlank()) {
            co.kinematicsTopology = "STAR_AGGREGATOR";
        } else {
            co.kinematicsTopology = co.kinematicsTopology.trim().toUpperCase(java.util.Locale.ROOT);
        }
        if (!"STAR_AGGREGATOR".equals(co.kinematicsTopology) && !"LAN_MULTICAST".equals(co.kinematicsTopology)) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.kinematics-topology must be STAR_AGGREGATOR or LAN_MULTICAST, got "
                    + co.kinematicsTopology
            );
        }
        if (co.multicastGroup == null) {
            co.multicastGroup = "239.255.76.83";
        }
        if (co.multicastPort < 1 || co.multicastPort > 65_535) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.multicast-port must be in [1, 65535], got " + co.multicastPort
            );
        }
        if (co.maxProximatePeerShards < 1) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.max-proximate-peer-shards must be >= 1, got "
                    + co.maxProximatePeerShards
            );
        }
        if (co.ring1MaxLiveReplicas < 0) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.ring1-max-live-replicas must be >= 0, got "
                    + co.ring1MaxLiveReplicas
            );
        }
        if (co.ring2MaxDecimatedPlayers < 0) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.ring2-max-decimated-players must be >= 0, got "
                    + co.ring2MaxDecimatedPlayers
            );
        }
        if (co.ring2UpdateHz < 1 || co.ring2UpdateHz > 20) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.ring2-update-hz must be in [1, 20], got " + co.ring2UpdateHz
            );
        }
        if (co.perObserverMaxBytesPerSec < 1_024) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.per-observer-max-bytes-per-sec must be >= 1024, got "
                    + co.perObserverMaxBytesPerSec
            );
        }
        if (co.worldDeltaCoalesceTicks < 1 || co.worldDeltaCoalesceTicks > 20) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.world-delta-coalesce-ticks must be in [1, 20], got "
                    + co.worldDeltaCoalesceTicks
            );
        }
        if (co.combatRewindMaxMs < 0 || co.combatRewindMaxMs > 500) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.combat-rewind-max-ms must be in [0, 500], got "
                    + co.combatRewindMaxMs
            );
        }
        if (co.combatHistoryWindowMs < co.combatRewindMaxMs) {
            throw new ConfigurateException(
                "goldleaf.yml sharding.crowd-offload.combat-history-window-ms (" + co.combatHistoryWindowMs
                    + ") must be >= combat-rewind-max-ms (" + co.combatRewindMaxMs + ")"
            );
        }
    }

    private void validateTelemetryConfig() throws ConfigurateException {
        if (this.telemetry == null) {
            this.telemetry = new Telemetry();
        }
        if (this.telemetry.kinematics == null) {
            this.telemetry.kinematics = new Telemetry.Kinematics();
        }
        final Telemetry.Kinematics k = this.telemetry.kinematics;
        validatePowerOfTwoRange("telemetry.kinematics.ring-slots", k.ringSlots, 128, 4096);
        validateIntRange("telemetry.kinematics.slab-pool-max-mb", k.slabPoolMaxMb, 4, 512);
        validatePowerOfTwoRange("telemetry.kinematics.combat-ring-slots", k.combatRingSlots, 64, 2048);
        validateIntRange("telemetry.kinematics.combat-rewind-max-ms", k.combatRewindMaxMs, 0, 200);
        validatePowerOfTwoRange("telemetry.kinematics.transaction-watermark-ring-slots", k.transactionWatermarkRingSlots, 64, 1024);
        validatePowerOfTwoRange("telemetry.kinematics.impulse-ring-slots", k.impulseRingSlots, 32, 512);
        validatePowerOfTwoRange("telemetry.kinematics.voxel-delta-ring-slots", k.voxelDeltaRingSlots, 512, 16384);
        validateIntRange("telemetry.kinematics.max-published-aabb-read-voxels", k.maxPublishedAabbReadVoxels, 64, 16384);
        validateIntRange("telemetry.kinematics.max-tracked-non-player-actors", k.maxTrackedNonPlayerActors, 0, 4096);
        validateIntRange("telemetry.kinematics.hard-colliding-vehicle-radius-blocks", k.hardCollidingVehicleRadiusBlocks, 4, 48);
        validateIntRange("telemetry.kinematics.max-sync-observers", k.maxSyncObservers, 1, 8);
        validateIntRange("telemetry.kinematics.max-async-consumers", k.maxAsyncConsumers, 1, 16);
        validateIntRange("telemetry.kinematics.clip-triggers-per-minute-per-consumer", k.clipTriggersPerMinutePerConsumer, 1, 600);
        validateIntRange("telemetry.kinematics.max-concurrent-active-clips", k.maxConcurrentActiveClips, 1, 512);
    }

    private static void validatePowerOfTwoRange(final String key, final int value, final int min, final int max)
        throws ConfigurateException {
        if (value < min || value > max || Integer.bitCount(value) != 1) {
            throw new ConfigurateException(
                "goldleaf.yml " + key + " must be a power of two in [" + min + ", " + max + "], got " + value
            );
        }
    }

    private static void validateIntRange(final String key, final int value, final int min, final int max)
        throws ConfigurateException {
        if (value < min || value > max) {
            throw new ConfigurateException(
                "goldleaf.yml " + key + " must be in [" + min + ", " + max + "], got " + value
            );
        }
    }

    private static void validateHistoryClipsConfig(final History.Clips c) throws ConfigurateException {
        if (c.recordingMode == null) {
            throw new ConfigurateException("goldleaf.yml history.clips.recording-mode must not be null");
        }
        final String mode = c.recordingMode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"triggered".equals(mode) && !"policy-continuous".equals(mode)) {
            throw new ConfigurateException(
                "goldleaf.yml history.clips.recording-mode must be 'triggered' or 'policy-continuous', got '"
                    + c.recordingMode + "'"
            );
        }
        c.recordingMode = mode;

        if (c.defaultFidelity == null) {
            throw new ConfigurateException("goldleaf.yml history.clips.default-fidelity must not be null");
        }
        final String fidelity = c.defaultFidelity.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"quantized-replay".equals(fidelity) && !"lossless-forensic".equals(fidelity)) {
            throw new ConfigurateException(
                "goldleaf.yml history.clips.default-fidelity must be 'quantized-replay' or 'lossless-forensic', got '"
                    + c.defaultFidelity + "'"
            );
        }
        c.defaultFidelity = fidelity;

        if (c.defaultWorldMode == null) {
            throw new ConfigurateException("goldleaf.yml history.clips.default-world-mode must not be null");
        }
        final String worldMode = c.defaultWorldMode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"linked".equals(worldMode) && !"baked-on-capture".equals(worldMode)) {
            throw new ConfigurateException(
                "goldleaf.yml history.clips.default-world-mode must be 'linked' or 'baked-on-capture', got '"
                    + c.defaultWorldMode + "'"
            );
        }
        c.defaultWorldMode = worldMode;

        if (c.gopTicks != 32 && c.gopTicks != 64) {
            throw new ConfigurateException("goldleaf.yml history.clips.gop-ticks must be 32 or 64, got " + c.gopTicks);
        }
        validateIntRange("history.clips.retention-days", c.retentionDays, 1, 365);
        validateIntRange("history.clips.pinned-retention-days", c.pinnedRetentionDays, 1, 3650);
        if (c.maxArchiveGb < 1) {
            throw new ConfigurateException("goldleaf.yml history.clips.max-archive-gb must be >= 1, got " + c.maxArchiveGb);
        }
        if (c.maxWriteMbps < 1) {
            throw new ConfigurateException("goldleaf.yml history.clips.max-write-mbps must be >= 1, got " + c.maxWriteMbps);
        }
        if (c.flushBatchKb < 256) {
            throw new ConfigurateException(
                "goldleaf.yml history.clips.flush-batch-kb must be >= 256 (ADR-043 E3-A WAF guard), got " + c.flushBatchKb
            );
        }
        validateIntRange("history.clips.max-bake-chunk-radius", c.maxBakeChunkRadius, 1, 8);
    }

    private void validateHistoryConfig() throws ConfigurateException {
        if (this.history == null) {
            this.history = new History();
        }
        if (this.history.commands == null) {
            this.history.commands = new History.Commands();
        }
        if (this.history.commands.aliases == null) {
            this.history.commands.aliases = new java.util.ArrayList<>();
        }
        if (this.history.commands.messages == null) {
            this.history.commands.messages = new History.Messages();
        }
        if (this.history.snapshots == null) {
            this.history.snapshots = new History.Snapshots();
        }
        if (this.history.actions == null) {
            this.history.actions = new History.Actions();
        }
        if (this.history.storageDaemon == null) {
            this.history.storageDaemon = new History.StorageDaemon();
        }
        if (this.history.clips == null) {
            this.history.clips = new History.Clips();
        }
        validateHistoryClipsConfig(this.history.clips);

        final History.StorageDaemon sd = this.history.storageDaemon;
        if (sd.enabled) {
            if (sd.ipcSocket == null || sd.ipcSocket.isBlank()) {
                throw new ConfigurateException("goldleaf.yml history.storage-daemon.ipc-socket must not be blank when enabled");
            }
            if (sd.targetNodeId == null || sd.targetNodeId.isBlank() || sd.targetNodeId.length() > 64) {
                throw new ConfigurateException("goldleaf.yml history.storage-daemon.target-node-id must be 1..64 non-blank chars");
            }
            final String resolvedSecret = (sd.clusterSecret != null && !sd.clusterSecret.isBlank())
                ? sd.clusterSecret
                : (this.sharding != null ? this.sharding.clusterSecret : "");
            if (resolvedSecret == null || resolvedSecret.isBlank()) {
                throw new ConfigurateException(
                    "goldleaf.yml history.storage-daemon requires non-blank cluster-secret (or sharding.cluster-secret) when enabled (S-004)"
                );
            }
            if (this.history.actions.enabled) {
                throw new ConfigurateException(
                    "goldleaf.yml dual-writer conflict: history.storage-daemon.enabled=true cannot coexist with standalone history.actions.enabled (AUDIT-07, S-004)"
                );
            }
        }
        this.history.snapshots.enabled = true;

        final History.Commands cmd = this.history.commands;
        if (cmd.previewTtlSeconds < 10 || cmd.previewTtlSeconds > 600) {
            throw new ConfigurateException(
                "goldleaf.yml history.commands.preview-ttl-seconds must be in [10, 600], got " + cmd.previewTtlSeconds
            );
        }
        if (cmd.requirePreviewAboveBlocks < 0) {
            throw new ConfigurateException(
                "goldleaf.yml history.commands.require-preview-above-blocks must be >= 0, got "
                    + cmd.requirePreviewAboveBlocks
            );
        }
        cmd.offlineRegionPolicy = normalizeHistoryEnum(
            cmd.offlineRegionPolicy,
            "reject",
            "goldleaf.yml history.commands.offline-region-policy",
            "reject",
            "acquire-temp-lease",
            "storage-daemon-offline-patch"
        );

        final History.Snapshots snap = this.history.snapshots;
        if (snap.archiveDir == null || snap.archiveDir.isBlank()) {
            throw new ConfigurateException("goldleaf.yml history.snapshots.archive-dir must not be blank");
        }
        if (snap.hotEpochIntervalSeconds < 60 || snap.hotEpochIntervalSeconds > 900) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.hot-epoch-interval-seconds must be in [60, 900], got "
                    + snap.hotEpochIntervalSeconds
            );
        }
        if (snap.hotRetentionHours < 1 || snap.hotRetentionHours > 168) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.hot-retention-hours must be in [1, 168], got " + snap.hotRetentionHours
            );
        }
        if (snap.warmEpochIntervalMinutes < 15
            || snap.warmEpochIntervalMinutes > 360
            || snap.warmEpochIntervalMinutes * 60 < snap.hotEpochIntervalSeconds) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.warm-epoch-interval-minutes must be in [15, 360] and >= hot-epoch-interval-seconds, got "
                    + snap.warmEpochIntervalMinutes
            );
        }
        if (snap.warmRetentionDays < 0 || snap.warmRetentionDays > 90) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.warm-retention-days must be in [0, 90], got " + snap.warmRetentionDays
            );
        }
        if (snap.coldRetentionDays < 0 || snap.coldRetentionDays > 365) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.cold-retention-days must be in [0, 365], got " + snap.coldRetentionDays
            );
        }
        if (snap.maxArchiveGb < 1 || snap.maxArchiveGb > 4_096) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.max-archive-gb must be in [1, 4096], got " + snap.maxArchiveGb
            );
        }
        if (snap.maxWriteMbps < 1 || snap.maxWriteMbps > 512) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.max-write-mbps must be in [1, 512], got " + snap.maxWriteMbps
            );
        }
        if (snap.flushBatchKb < 256 || snap.flushBatchKb > 8_192) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.flush-batch-kb must be in [256, 8192], got " + snap.flushBatchKb
            );
        }
        if (snap.segmentMaxMb < 16 || snap.segmentMaxMb > 1_024) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.segment-max-mb must be in [16, 1024], got " + snap.segmentMaxMb
            );
        }
        if (!Double.isFinite(snap.compactDeadRatio) || snap.compactDeadRatio < 0.10D || snap.compactDeadRatio > 0.85D) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.compact-dead-ratio must be in [0.10, 0.85], got "
                    + snap.compactDeadRatio
            );
        }
        if (snap.liveRewindMaxBlocks < 1_024 || snap.liveRewindMaxBlocks > 4_194_304) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.live-rewind-max-blocks must be in [1024, 4194304], got "
                    + snap.liveRewindMaxBlocks
            );
        }
        snap.defaultContainerPolicy = normalizeHistoryEnum(
            snap.defaultContainerPolicy,
            "quarantine-diff",
            "goldleaf.yml history.snapshots.default-container-policy",
            "quarantine-diff",
            "skip-containers",
            "paired-playerdata",
            "force-with-audit"
        );
        if (snap.hotElisionMaxVoxelsPerSection < 1 || snap.hotElisionMaxVoxelsPerSection > 256) {
            throw new ConfigurateException(
                "goldleaf.yml history.snapshots.hot-elision-max-voxels-per-section must be in [1, 256], got "
                    + snap.hotElisionMaxVoxelsPerSection
            );
        }

        final History.Actions act = this.history.actions;
        if (act.archiveDir == null || act.archiveDir.isBlank()) {
            throw new ConfigurateException("goldleaf.yml history.actions.archive-dir must not be blank");
        }
        act.captureMode = normalizeHistoryEnum(
            act.captureMode,
            "strict",
            "goldleaf.yml history.actions.capture-mode",
            "strict",
            "coalesced"
        );
        if (act.epochIntervalSeconds < 60 || act.epochIntervalSeconds > 900) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.epoch-interval-seconds must be in [60, 900], got "
                    + act.epochIntervalSeconds
            );
        }
        if (act.retentionDays < 1 || act.retentionDays > 365) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.retention-days must be in [1, 365], got " + act.retentionDays
            );
        }
        if (act.maxArchiveGb < 1 || act.maxArchiveGb > 4_096) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.max-archive-gb must be in [1, 4096], got " + act.maxArchiveGb
            );
        }
        if (act.maxWriteMbps < 1 || act.maxWriteMbps > 512) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.max-write-mbps must be in [1, 512], got " + act.maxWriteMbps
            );
        }
        if (act.flushBatchKb < 256 || act.flushBatchKb > 8_192) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.flush-batch-kb must be in [256, 8192], got " + act.flushBatchKb
            );
        }
        if (act.regionRingSlots < 1_024
            || act.regionRingSlots > 65_536
            || (act.regionRingSlots & (act.regionRingSlots - 1)) != 0) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.region-ring-slots must be a power of two in [1024, 65536], got "
                    + act.regionRingSlots
            );
        }
        act.sidecarMode = normalizeHistoryEnum(
            act.sidecarMode,
            "bloom-full",
            "goldleaf.yml history.actions.sidecar-mode",
            "none",
            "bloom-hot",
            "bloom-full",
            "exact-full"
        );
        if (act.sidecarHotEpochs < 1 || act.sidecarHotEpochs > 288) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.sidecar-hot-epochs must be in [1, 288], got " + act.sidecarHotEpochs
            );
        }
        act.conflictPolicy = normalizeHistoryEnum(
            act.conflictPolicy,
            "preserve-newer",
            "goldleaf.yml history.actions.conflict-policy",
            "preserve-newer",
            "overwrite-with-audit"
        );
        act.defaultContainerPolicy = normalizeHistoryEnum(
            act.defaultContainerPolicy,
            "quarantine-diff",
            "goldleaf.yml history.actions.default-container-policy",
            "quarantine-diff",
            "skip-containers",
            "paired-playerdata",
            "force-with-audit"
        );
        if (act.rollbackMaxBlocks < 1_024 || act.rollbackMaxBlocks > 4_194_304) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.rollback-max-blocks must be in [1024, 4194304], got "
                    + act.rollbackMaxBlocks
            );
        }
        if (act.compaction == null) {
            act.compaction = new History.Actions.Compaction();
        }
        final History.Actions.Compaction comp = act.compaction;
        if (comp.hotStrictHours < 1 || comp.hotStrictHours > 168) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.hot-strict-hours must be in [1, 168], got " + comp.hotStrictHours
            );
        }
        if (comp.warmBucketMinutes < 15 || comp.warmBucketMinutes > 360) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.warm-bucket-minutes must be in [15, 360], got " + comp.warmBucketMinutes
            );
        }
        if (comp.warmRetentionDays < 1 || comp.warmRetentionDays > 90) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.warm-retention-days must be in [1, 90], got " + comp.warmRetentionDays
            );
        }
        if (comp.coldBucketHours < 6 || comp.coldBucketHours > 168) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.cold-bucket-hours must be in [6, 168], got " + comp.coldBucketHours
            );
        }
        if (comp.burstActorChunkThreshold < 64 || comp.burstActorChunkThreshold > 16_384) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.burst-actor-chunk-threshold must be in [64, 16384], got "
                    + comp.burstActorChunkThreshold
            );
        }
        if (!Double.isFinite(comp.prunePressureRatio)
            || comp.prunePressureRatio < 0.50D
            || comp.prunePressureRatio > 0.95D) {
            throw new ConfigurateException(
                "goldleaf.yml history.actions.compaction.prune-pressure-ratio must be in [0.50, 0.95], got "
                    + comp.prunePressureRatio
            );
        }
        if (this.history.recovery == null) {
            this.history.recovery = new History.Recovery();
        }
        final History.Recovery rec = this.history.recovery;
        if (rec.maxLiveReplaysPerMinute < 1 || rec.maxLiveReplaysPerMinute > 6_000) {
            throw new ConfigurateException(
                "goldleaf.yml history.recovery.max-live-replays-per-minute must be in [1, 6000], got "
                    + rec.maxLiveReplaysPerMinute
            );
        }
    }

    private static String normalizeHistoryEnum(
        final @Nullable String raw,
        final String defaultValue,
        final String keyName,
        final String... allowed
    ) throws ConfigurateException {
        final String normalized = raw == null || raw.isBlank()
            ? defaultValue
            : raw.trim().toLowerCase(java.util.Locale.ROOT);
        for (final String candidate : allowed) {
            if (candidate.equals(normalized)) {
                return normalized;
            }
        }
        throw new ConfigurateException(
            keyName + " must be one of " + java.util.Arrays.toString(allowed) + ", got '" + raw + "'"
        );
    }

    static boolean isLoopbackBindHost(final @Nullable String host) {
        if (host == null) {
            return false;
        }
        final String trimmed = host.trim().toLowerCase(java.util.Locale.ROOT);
        if (trimmed.isEmpty()) {
            return false;
        }
        if ("localhost".equals(trimmed)
            || "::1".equals(trimmed)
            || "[::1]".equals(trimmed)
            || "0:0:0:0:0:0:0:1".equals(trimmed)
            || "[0:0:0:0:0:0:0:1]".equals(trimmed)) {
            return true;
        }
        // Pure-literal IPv4 127.0.0.0/8 check without triggering DNS resolution (S-004, S-005).
        final String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4 || !"127".equals(parts[0])) {
            return false;
        }
        for (int i = 1; i < 4; i++) {
            final String octet = parts[i];
            if (octet.isEmpty() || octet.length() > 3) {
                return false;
            }
            int value = 0;
            for (int c = 0; c < octet.length(); c++) {
                final char ch = octet.charAt(c);
                if (ch < '0' || ch > '9') {
                    return false;
                }
                value = value * 10 + (ch - '0');
            }
            if (value > 255) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeOffAlias(final String raw) {
        final String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        // SnakeYAML (YAML 1.1) parses unquoted `off` as boolean `false`, coerced to "false".
        if ("false".equals(normalized)
            || "disabled".equals(normalized)
            || "none".equals(normalized)) {
            return "off";
        }
        return normalized;
    }
}
