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
    public static final int CURRENT_VERSION = 1;

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final String HEADER = """
        GoldLeaf global configuration.
        GoldLeaf preserves vanilla redstone and technical farm mechanics by default.
        Only core operator settings are written here; internal engine defaults remain automatic
        unless explicitly overridden. Cluster settings live in goldleaf-sharding.yml when sharding.enabled is true.""";
    private static final String SHARDING_HEADER = """
        GoldLeaf multi-node sharding configuration (goldleaf-ADR-001 Stage 4, ADR-034, ADR-036).
        Enable or disable sharding via sharding.enabled in goldleaf.yml.""";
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
        java.util.List.of("sharding", "enabled")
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
    @Comment("Region disk storage format selection and LCA-ICD-3.0 codec settings (ADR-005).")
    public Storage storage = new Storage();

    @Setting("network")
    @Comment("Layer 2 LCA_NET_V1 negotiated chunk streaming and LeafShard Tier 4 RPC settings (ADR-002, ADR-005).")
    public Network network = new Network();

    @Setting("worldgen")
    @Comment("Layer 1 worldgen acceleration SPI, section-batched doFill, wave coalescer, and worker pacing (ADR-004).")
    public Worldgen worldgen = new Worldgen();

    @Setting("entities")
    @Comment("Entity simulation acceleration, fast pathfinding, and overload protection settings.")
    public Entities entities = new Entities();

    @Setting("protocols")
    @Comment("Opt-in region-safe technical client protocol SPI settings (all protocols default false; ADR-010).")
    public Protocols protocols = new Protocols();

    @Setting("lod")
    @Comment("Opt-in zero-copy .lca LOD supply pipeline (goldleaf:lod_v1) for Voxy and Distant Horizons companion clients (default false; goldleaf-ADR-052).")
    public Lod lod = new Lod();

    @Setting("anti-exploit")
    @Comment("Adaptive per-player chunk-gen backpressure and decode-time packet/NBT hardening (ADR-012).")
    public AntiExploit antiExploit = new AntiExploit();

    @Setting("bots")
    @Comment("Opt-in region-safe fake player / bot SPI guardrails (default false; ADR-015).")
    public Bots bots = new Bots();

    @Setting("security")
    @Comment("Opt-in chat-signing disable and security settings (default false; ADR-018).")
    public Security security = new Security();

    @Setting("compute")
    @Comment("Public ComputeService off-tick GPU/CPU compute SPI settings (ADR-004, ADR-017).")
    public Compute compute = new Compute();

    @Setting("native-accel")
    @Comment("Tier 1 native C11/SIMD accelerator settings via JDK 25 FFM (goldleaf-ADR-028).")
    public NativeAccel nativeAccel = new NativeAccel();

    @Setting("sharding")
    @Comment("Native Layer 2 multi-node Folia region sharding engine settings (opt-in, default false; goldleaf-ADR-001 Stage 4).")
    public Sharding sharding = new Sharding();

    @ConfigSerializable
    public static final class Sharding {

        @Setting("enabled")
        @Comment("Enables GoldLeaf's native Layer 2 multi-node sharding engine (default false). Cluster settings are stored in config/goldleaf-sharding.yml when enabled.")
        public boolean enabled = false;

        @Setting("node-id")
        @Comment("Unique identifier for this GoldLeaf shard node within the cluster (must be non-blank).")
        public String nodeId = "goldleaf-node-0";

        @Setting("locale-group")
        @Comment("Normalized lowercase geographic PoP identifier for affinity routing (default 'global'; goldleaf-ADR-036).")
        public String localeGroup = "global";

        @Setting("server-group")
        @Comment("Normalized lowercase multi-realm server group / pool identifier isolating leases and routing (default 'default'; goldleaf-ADR-036 §3.10).")
        public String serverGroup = "default";

        @Setting("cluster-secret")
        @Comment("Shared secret authenticating LSHD 0x1D/0x1F/0x20 control frames via HMAC-SHA256 (required when join is non-empty; empty permitted only for static loopback clusters; S-004).")
        public String clusterSecret = "";

        @Setting("join")
        @Comment("Optional Quicksilver LSHD seed endpoints (host:port) for zero-touch dynamic join (goldleaf-ADR-036 §3.8; requires non-empty cluster-secret).")
        public java.util.List<String> join = new java.util.ArrayList<>();

        @Setting("clock-skew-max-ms")
        @Comment("Maximum tolerated wall-clock skew in milliseconds for authenticated 0x1D/0x20 anti-replay verification (must be > 0, default 30000; S-004).")
        public long clockSkewMaxMs = 30_000L;

        @Setting("mc-advertise-host")
        @Comment("Optional Minecraft TCP host advertised in 0x1D heartbeats (empty defaults to bind-host).")
        public String mcAdvertiseHost = "";

        @Setting("mc-advertise-port")
        @Comment("Optional Minecraft TCP port advertised in 0x1D heartbeats (0 defaults to 25565).")
        public int mcAdvertisePort = 0;

        @Setting("lshd-advertise-host")
        @Comment("Optional LSHD UDP host advertised in 0x1D heartbeats (empty defaults to bind-host).")
        public String lshdAdvertiseHost = "";

        @Setting("lshd-advertise-port")
        @Comment("Optional LSHD UDP port advertised in 0x1D heartbeats (0 defaults to bound LSHD UDP port).")
        public int lshdAdvertisePort = 0;

        @Setting("bind-host")
        @Comment("Local bind address for the non-blocking LSHD UDP peer mesh transport.")
        public String bindHost = "127.0.0.1";

        @Setting("bind-port")
        @Comment("Local UDP port for the non-blocking LSHD peer mesh transport ([1024, 65535], or 0 for ephemeral in tests).")
        public int bindPort = 25590;

        @Setting("peers")
        @Comment("Map of peer shard node IDs to host:port endpoints (e.g., goldleaf-node-1: 10.0.0.2:25590).")
        public java.util.Map<String, String> peers = new java.util.LinkedHashMap<>();

        @Setting("lease-ttl-ms")
        @Comment("Default lease TTL in milliseconds for locally acquired region sections (must be >= 1000).")
        public long leaseTtlMs = 15_000L;

        @Setting("handoff-cooldown-ms")
        @Comment("Cooldown/lock window in milliseconds per player during cross-shard handoff to prevent duplicate switches or container dupes (must be >= 100).")
        public long handoffCooldownMs = 1_500L;

        @Setting("handoff-hysteresis-blocks")
        @Comment("Minimum distance in blocks a player must travel past a shard seam into a remotely leased section before triggering handoff (0 disables, range [0, 128], default 32 = 2 chunks).")
        public int handoffHysteresisBlocks = 32;

        @Setting("enforce-single-owner-containers")
        @Comment("Blocks container opens targeting remotely leased sections or while a player handoff is in flight.")
        public boolean enforceSingleOwnerContainers = true;

        @Setting("arbitrate-cross-seam-combat")
        @Comment("Defers/arbitrates damage on players in active cross-shard handoff or remotely leased sections.")
        public boolean arbitrateCrossSeamCombat = true;

        @Setting("forward-cross-seam-ticks")
        @Comment("Forwards scheduled block/fluid ticks targeting remotely leased sections over the LSHD peer mesh.")
        public boolean forwardCrossSeamTicks = true;

        @Setting("storage")
        @Comment("Disaggregated sharded storage settings: lease-gated .lca writes, async cold origin store, LRU local NVMe eviction, and inline player-state handoff (goldleaf-ADR-034).")
        public Storage storage = new Storage();

        @Setting("visibility")
        @Comment("Cross-shard resident replica ServerPlayer visibility, tab-list sync, and promote/demote-in-place settings.")
        public Visibility visibility = new Visibility();

        @Setting("placement")
        @Comment("Spatial placement, 0x1D heartbeat telemetry, and 0x20 Pre-Warm Atomic Cutover warm-reboot settings (goldleaf-ADR-036).")
        public Placement placement = new Placement();

        @Setting("crowd-offload")
        @Comment("Same-area Shared-World Crowd Offload spillover (0x1E), 3-plane netcode, and 3-ring kinematic LOD settings (goldleaf-ADR-036 §3.3).")
        public CrowdOffload crowdOffload = new CrowdOffload();

        @ConfigSerializable
        public static final class CrowdOffload {

            @Setting("enabled")
            @Comment("Opt-in same-area Shared-World Crowd Offload spillover via LSHD 0x1E (default false).")
            public boolean enabled = false;

            @Setting("player-threshold")
            @Comment("Section player count triggering crowd offload scale-up (must be >= 2, default 80).")
            public int playerThreshold = 80;

            @Setting("release-threshold")
            @Comment("Combined section occupancy below which offload shards drain down (must be >= 0 and < player-threshold, default 55).")
            public int releaseThreshold = 55;

            @Setting("mspt-threshold")
            @Comment("Sustained primary MSPT threshold in milliseconds triggering crowd offload scale-up (must be > 0.0, default 35.0).")
            public double msptThreshold = 35.0D;

            @Setting("hold-sec")
            @Comment("Sustained pressure window in seconds before adding an offload shard (must be >= 1, default 15).")
            public int holdSec = 15;

            @Setting("cooldown-sec")
            @Comment("Sustained low-load window in seconds before draining an offload shard back to primary (must be >= 1, default 60).")
            public int cooldownSec = 60;

            @Setting("max-offload-shards-per-section")
            @Comment("Upper bound on concurrent offload shards per hot 16x16 section in [1, 16] (default 4).")
            public int maxOffloadShardsPerSection = 4;

            @Setting("same-pop-preferred")
            @Comment("Prefer same-PoP offload shards so high-rate 0x10/0x1C traffic stays on local LAN (default true).")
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
            @Comment("Maximum 20 Hz resident ServerPlayer replicas per observer (tapered by local same-shard players, must be >= 0, default 40).")
            public int ring1MaxLiveReplicas = 40;

            @Setting("ring2-max-decimated-players")
            @Comment("Maximum mid-range decimated virtual players before Ring 3 culling (must be >= 0, default 120).")
            public int ring2MaxDecimatedPlayers = 120;

            @Setting("ring2-update-hz")
            @Comment("Decimated update rate in Hz for Ring 2 crowd players in [1, 20] (default 4).")
            public int ring2UpdateHz = 4;

            @Setting("per-observer-max-bytes-per-sec")
            @Comment("Hard per-observer kinematics/halo bandwidth ceiling in bytes/sec (must be >= 1024, default 32768).")
            public int perObserverMaxBytesPerSec = 32_768;

            @Setting("world-delta-coalesce-ticks")
            @Comment("Bulk 0x10 v1.1 world-delta coalescing window in ticks in [1, 20] (default 2).")
            public int worldDeltaCoalesceTicks = 2;

            @Setting("combat-rewind-max-ms")
            @Comment("Hard clamp on Stage-1 attacker-shard hitbox rewind in milliseconds in [0, 500] (default 200).")
            public int combatRewindMaxMs = 200;

            @Setting("combat-history-window-ms")
            @Comment("Per-player remote hitbox ring-buffer retention window in milliseconds (must be >= combat-rewind-max-ms, default 350).")
            public int combatHistoryWindowMs = 350;

            @Setting("lca-wire-dict-enabled")
            @Comment("Enables dynamic .lca ODCT/LCD2 wire dictionary encoding on 0x10 v1.1 payloads (zero Zlib/static dicts, default true).")
            public boolean lcaWireDictEnabled = true;
        }

        @ConfigSerializable
        public static final class Placement {

            @Setting("policy")
            @Comment("Spatial placement and declustered RAID-1 policy: NONE | STATIC | SPATIAL_DECLUSTERED_RAID1 (goldleaf-ADR-036 §4.2).")
            public String policy = "SPATIAL_DECLUSTERED_RAID1";

            @Setting("capacity-weight")
            @Comment("Shard capacity weight in [0.0, 16.0] (0.0 = auto-derive from CPU cores, heap, and free NVMe per ADR-036 A.3.3).")
            public double capacityWeight = 0.0D;

            @Setting("replication-factor")
            @Comment("Hot/warm local .lca replication factor in [1, 4] (1 = primary only, 2 = primary + 1 RAID-1 mirror; default 2).")
            public int replicationFactor = 2;

            @Setting("overlap-as-replica")
            @Comment("Reuses adjacent border neighbor safety-ring copies as RAID-1 mirrors with zero extra NVMe duplication (default true).")
            public boolean overlapAsReplica = true;

            @Setting("offload-as-replica")
            @Comment("Reuses active crowd-offload shard copies as RAID-1 mirrors with zero extra NVMe duplication (default true).")
            public boolean offloadAsReplica = true;

            @Setting("auto-failover-enabled")
            @Comment("Opt-in automatic epoch+1 takeover by designated RAID-1 backups when a primary misses heartbeats and its leases expire (default false).")
            public boolean autoFailoverEnabled = false;

            @Setting("mirror-sync-interval-sec")
            @Comment("Off-tick 0x19/0x1A chunk-hash delta sync interval in seconds for designated RAID-1 backup regions (must be >= 5, default 30; S-005).")
            public int mirrorSyncIntervalSec = 30;

            @Setting("static-territories")
            @Comment("Optional pinned static territory bounding boxes [{ world, min-region-x, max-region-x, min-region-z, max-region-z, primary-shard }].")
            public java.util.List<StaticTerritory> staticTerritories = new java.util.ArrayList<>();

            @Setting("heartbeat-interval-ms")
            @Comment("Off-tick LSHD 0x1D heartbeat/load broadcast interval in milliseconds (must be >= 250, default 2000; S-005).")
            public long heartbeatIntervalMs = 2_000L;

            @Setting("heartbeat-miss-threshold")
            @Comment("Number of missed 0x1D heartbeat intervals before a peer shard is marked suspect (must be >= 1, default 3).")
            public int heartbeatMissThreshold = 3;

            @Setting("soft-player-cap")
            @Comment("Active player count triggering +100.0 saturation penalty in composite load score (must be > 0, default 100).")
            public int softPlayerCap = 100;

            @Setting("mspt-soft-ceiling")
            @Comment("Mean MSPT ceiling in milliseconds triggering +100.0 saturation penalty (must be > 0.0, default 40.0).")
            public double msptSoftCeiling = 40.0D;

            @Setting("lease-transfer-prewarm-timeout-ms")
            @Comment("Maximum PRE_WARM window in milliseconds for 0x20 Pre-Warm Atomic Cutover before fail-closed abort (must be >= 200, default 10000).")
            public long leaseTransferPrewarmTimeoutMs = 10_000L;

            @Setting("lease-transfer-quiesce-timeout-ms")
            @Comment("Maximum QUIESCE mutation-freeze window in milliseconds for 0x20 Pre-Warm Atomic Cutover before rollback (must be >= 100, default 1500).")
            public long leaseTransferQuiesceTimeoutMs = 1_500L;

            @Setting("locale-migration-enabled")
            @Comment("Enables cooldown-gated, combat-frozen majority-locale lease migration via 0x20 cutover (goldleaf-ADR-036 §3.9.5, leafshard-ADR-005).")
            public boolean localeMigrationEnabled = true;

            @Setting("locale-migration-majority-ratio")
            @Comment("Minimum dominant-locale player share in [0.50, 1.00] required to trigger majority-locale lease migration (default 0.75).")
            public double localeMigrationMajorityRatio = 0.75D;

            @Setting("locale-migration-cooldown-sec")
            @Comment("Continuous dominance window in seconds before migrating a region lease to a dominant locale (must be >= 1, default 60).")
            public int localeMigrationCooldownSec = 60;

            @Setting("locale-migration-combat-freeze-ms")
            @Comment("Freeze window in milliseconds after cross-shard 0x12 combat during which locale lease migration is suppressed (must be >= 0, default 10000).")
            public long localeMigrationCombatFreezeMs = 10_000L;

            @Setting("rebalance-enabled")
            @Comment("Opt-in perimeter-penalized dynamic load rebalancing via 0x20 Pre-Warm Atomic Cutover (goldleaf-ADR-036 §3.1.2, default false).")
            public boolean rebalanceEnabled = false;

            @Setting("rebalance-mspt-delta")
            @Comment("Minimum MSPT delta (> 0.0) between overloaded local shard and underloaded peer to consider boundary migration (default 12.0).")
            public double rebalanceMsptDelta = 12.0D;

            @Setting("rebalance-hold-sec")
            @Comment("Sustained imbalance window in seconds (>= 1) before migrating a boundary section (default 30).")
            public int rebalanceHoldSec = 30;

            @Setting("rebalance-cooldown-sec")
            @Comment("Minimum per-section cooldown in seconds (>= 1) between load-driven migrations (default 120).")
            public int rebalanceCooldownSec = 120;

            @Setting("seam-perimeter-weight")
            @Comment("Beta penalty weight (>= 0.0) on SeamPerimeter in Cost = alpha * LoadImbalance + beta * SeamPerimeter (default 1.5).")
            public double seamPerimeterWeight = 1.5D;

            @ConfigSerializable
            public static final class StaticTerritory {

                @Setting("world")
                public String world = "minecraft:overworld";

                @Setting("min-region-x")
                public int minRegionX = 0;

                @Setting("max-region-x")
                public int maxRegionX = 0;

                @Setting("min-region-z")
                public int minRegionZ = 0;

                @Setting("max-region-z")
                public int maxRegionZ = 0;

                @Setting("primary-shard")
                public String primaryShard = "";
            }
        }

        @ConfigSerializable
        public static final class Visibility {

            @Setting("enabled")
            @Comment("Enables cross-shard resident replica ServerPlayer visibility and promote/demote-in-place handoffs when sharding is enabled (default true).")
            public boolean enabled = true;

            @Setting("view-distance-blocks")
            @Comment("Maximum horizontal distance in blocks at which a remote player is materialized as a resident replica ServerPlayer near local viewers ([16, 512], default 128).")
            public int viewDistanceBlocks = 128;

            @Setting("max-visible-shadow-players")
            @Comment("Maximum concurrent resident replica ServerPlayer entities materialized per shard ([0, 256], default 40).")
            public int maxVisibleShadowPlayers = 40;

            @Setting("sync-tab-list")
            @Comment("Synchronizes remote players into local clients' tab-list across shards (default true).")
            public boolean syncTabList = true;

            @Setting("broadcast-interval-ms")
            @Comment("Off-tick interval in milliseconds for batched 0x1C player kinematic broadcasts ([50, 1000], default 100).")
            public int broadcastIntervalMs = 100;
        }

        @ConfigSerializable
        public static final class Storage {

            @Setting("enforce-lease-write-fence")
            @Comment("When sharding is enabled, refuses local .lca disk writes for chunks in remotely leased sections so halo chunks never amplify local disk or SSD TBW (default true).")
            public boolean enforceLeaseWriteFence = true;

            @Setting("cold-store-dir")
            @Comment("Optional shared POSIX/NFS/CephFS/local directory backing the cold durable .lca origin store (blank disables cold store).")
            public String coldStoreDir = "";

            @Setting("local-nvme-cache-max-mb")
            @Comment("Maximum local NVMe .lca cache size in MiB before fail-closed LRU eviction removes closed, unowned, cold-synced regions (0 = unlimited).")
            public long localNvmeCacheMaxMb = 0L;

            @Setting("cold-sync-interval-sec")
            @Comment("Background off-tick interval in seconds for flushing dirty .lca regions to the cold store and running LRU eviction (must be >= 5).")
            public int coldSyncIntervalSec = 60;

            @Setting("inline-player-state-handoff")
            @Comment("Transfers compressed player NBT snapshots inline over LSHD 0x15 during cross-shard handoffs so inventory and position carry over atomically (default true).")
            public boolean inlinePlayerStateHandoff = true;

            @Setting("shared-playerdata-dir")
            @Comment("Optional shared POSIX/NFS directory for authoritative playerdata/<uuid>.dat across shards (blank uses each server's local world/playerdata).")
            public String sharedPlayerdataDir = "";

            @Setting("cold-upload-max-mbps")
            @Comment("Maximum off-tick bandwidth in Mbps for uploading dirty .lca regions to the cold store (0 = unlimited, default 240 Mbps / 30 MB/s; S-005).")
            public int coldUploadMaxMbps = 240;

            @Setting("overlap-ring-regions")
            @Comment("Number of 32x32 .lca region rings around active remote leases or live subscriptions pinned on local NVMe against LRU eviction (0..4, default 1).")
            public int overlapRingRegions = 1;

            @Setting("peer-delta-sync-enabled")
            @Comment("When true, prefers peer-to-peer chunk-hash manifest delta sync (0x19/0x1A) before falling back to cold-store region fetches (default true).")
            public boolean peerDeltaSyncEnabled = true;

            @Setting("cold-store-mode")
            @Comment("Cold archive backend mode: FILESYSTEM (shared POSIX/NFS cold-store-dir, default) or ERASURE_CODED_PEER (NAS-less RAID-5/6 Reed-Solomon peer archive, goldleaf-ADR-036 §3.7).")
            public String coldStoreMode = "FILESYSTEM";

            @Setting("erasure-shard-dir")
            @Comment("Local NVMe directory storing GLEC erasure-coded cold fragments when cold-store-mode is ERASURE_CODED_PEER (blank defaults to ./goldleaf-cold-ec).")
            public String erasureShardDir = "";

            @Setting("erasure-data-shards")
            @Comment("Reed-Solomon data shard count k for ERASURE_CODED_PEER cold archiving ([1, 16], default 2 for 3-node RAID-5).")
            public int erasureDataShards = 2;

            @Setting("erasure-parity-shards")
            @Comment("Reed-Solomon parity shard count m for ERASURE_CODED_PEER cold archiving ([1, 8], default 1; use 2 for RAID-6 on 6+ nodes).")
            public int erasureParityShards = 1;

            @Setting("erasure-rpc-timeout-ms")
            @Comment("Per-operation timeout in milliseconds for 0x21 erasure-coded fragment peer RPCs (must be > 0, default 5000).")
            public long erasureRpcTimeoutMs = 5_000L;
        }
    }

    @ConfigSerializable
    public static final class NativeAccel {

        @Setting("enabled")
        @Comment("Enables Tier 1 native C11/SIMD acceleration via JDK 25 FFM when libgoldleaf_native passes ABI verification.")
        public boolean enabled = true;

        @Setting("offheap-slab-max-mb")
        @Comment("Hard cap in MiB for pooled off-heap MemorySegment scratch slabs (must be in [4, 512]).")
        public int offheapSlabMaxMb = 64;

        @Setting("lca-codec")
        @Comment("Enables native flat-bitpack and Delta-Roaring codec acceleration in anvil-api via LcaNativeCodecSpi.")
        public boolean lcaCodec = true;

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
        @Comment("JDK 25 FFM posix_fadvise(POSIX_FADV_DONTNEED) off-thread page-cache eviction for flushed .lca region files, auto-gated to Linux cgroup v2 containers when page-cache-advisor-auto-detect-cgroup-v2 is true (default true; goldleaf-ADR-038).")
        public boolean pageCacheAdvisorEnabled = true;

        @Setting("page-cache-advisor-auto-detect-cgroup-v2")
        @Comment("When page-cache-advisor-enabled is true, inspects /sys/fs/cgroup/memory.max so page-cache eviction targets memory-capped containers (default true; goldleaf-ADR-038).")
        public boolean pageCacheAdvisorAutoDetectCgroupV2 = true;

        @Setting("page-cache-advisor-min-file-bytes")
        @Comment("Minimum .lca region file size in bytes before advising POSIX_FADV_DONTNEED (>= 0, default 65536; goldleaf-ADR-038).")
        public long pageCacheAdvisorMinFileBytes = 65_536L;
    }

    @ConfigSerializable
    public static final class Threading {

        @Setting("auto-tune-workstation")
        @Comment(
            "When true and paper-global.yml threaded-regions.threads <= 0, unlocks multi-region\n"
                + "tick parallelism on 4-8+ core machines instead of collapsing to 1 tick thread."
        )
        public boolean autoTuneWorkstation = true;

        @Setting("min-auto-threads")
        @Comment("Lower bound applied when auto-tuning tick threads (must be >= 1).")
        public int minAutoThreads = 1;

        @Setting("max-auto-threads")
        @Comment("Optional upper bound applied when auto-tuning tick threads (-1 disables the cap).")
        public int maxAutoThreads = -1;

        @Setting("max-chunk-task-drain-ms")
        @Comment("Soft per-tick time budget in milliseconds for draining queued chunk tasks in RegionizedTaskQueue#drainTasks() (overflow drains in inter-tick slack; 0 disables, default 12).")
        public int maxChunkTaskDrainMs = 12;

        @Setting("region-chunk-pacer-enabled")
        @Comment("Enables per-region predict-api closed-loop chunk pacing, tickingQueue simultaneity damping, and multi-player water-filling fairness (goldleaf-ADR-033, default true).")
        public boolean regionChunkPacerEnabled = true;

        @Setting("region-pacer-target-mspt-ms")
        @Comment("Per-region MSPT target in milliseconds for AimdLimiter and BudgetPacer headroom gating (valid range [15.0, 48.0], default 38.0; goldleaf-ADR-033).")
        public double regionPacerTargetMsptMs = 38.0D;

        @Setting("region-pacer-min-scale")
        @Comment("Lower floor for per-region AimdLimiter pacing scale (valid range [0.05, 1.0], default 0.15; goldleaf-ADR-033).")
        public double regionPacerMinScale = 0.15D;

        @Setting("region-pacer-base-ticking-promotions")
        @Comment("Base per-player tickingQueue promotions per tick when region pacing is active (valid range [1, 64], default 8; goldleaf-ADR-033).")
        public int regionPacerBaseTickingPromotions = 8;

        @Setting("region-pacer-min-ticking-promotions")
        @Comment("Guaranteed minimum tickingQueue promotions per tick per player with ready chunks (valid range [1, 16], default 1; goldleaf-ADR-033).")
        public int regionPacerMinTickingPromotions = 1;

        @Setting("scratch-pool-enabled")
        @Comment("Enables TickThread-scoped reusable scratch pools for pathfinding, collision, and entity push queries (goldleaf-ADR-037, default true).")
        public boolean scratchPoolEnabled = true;

        @Setting("scratch-pool-shrink-interval-ticks")
        @Comment("Tick interval between high-water-mark trimming passes on TickThread scratch pools (must be >= 20, default 1200; goldleaf-ADR-037).")
        public int scratchPoolShrinkIntervalTicks = 1_200;

        @Setting("dynamic-simulation-distance-enabled")
        @Comment("Opt-in per-region closed-loop dynamic simulation distance clamped to [dynamic-sim-min-distance, configured simulation-distance] without shrinking view-distance (default false; goldleaf-ADR-038).")
        public boolean dynamicSimulationDistanceEnabled = false;

        @Setting("dynamic-sim-min-distance")
        @Comment("Minimum effective simulation distance floor when dynamic simulation distance is active (>= 2, default 4; goldleaf-ADR-038).")
        public int dynamicSimMinDistance = 4;

        @Setting("dynamic-sim-pressure-mspt-ms")
        @Comment("Region EWMA MSPT threshold in milliseconds triggering dynamic simulation-distance step-down ([15.0, 48.0], default 40.0; goldleaf-ADR-038).")
        public double dynamicSimPressureMsptMs = 40.0D;

        @Setting("dynamic-sim-heap-trigger-ratio")
        @Comment("JVM heap occupancy ratio triggering dynamic simulation-distance step-down ((0.0, 1.0], default 0.75; goldleaf-ADR-038).")
        public double dynamicSimHeapTriggerRatio = 0.75D;

        @Setting("dynamic-sim-slab-trigger-ratio")
        @Comment("Off-heap ActiveSlab occupancy ratio triggering dynamic simulation-distance step-down ((0.0, 1.0], default 0.80; goldleaf-ADR-038).")
        public double dynamicSimSlabTriggerRatio = 0.80D;

        @Setting("dynamic-sim-step-down-hold-ticks")
        @Comment("Consecutive pressured ticks required before stepping dynamic simulation distance down by 1 (>= 1, default 40; goldleaf-ADR-038).")
        public int dynamicSimStepDownHoldTicks = 40;

        @Setting("dynamic-sim-step-up-calm-ticks")
        @Comment("Consecutive calm ticks required before stepping dynamic simulation distance up by 1 (>= 1, default 200; goldleaf-ADR-038).")
        public int dynamicSimStepUpCalmTicks = 200;

        @Setting("dynamic-sim-pin-contraptions")
        @Comment("Retains TICK_TICKET_LEVEL on outer chunks satisfying the 4-rule non-sticky mechanical contraption predicate when dynamic simulation distance shrinks (default true; goldleaf-ADR-038).")
        public boolean dynamicSimPinContraptions = true;

        @Setting("dynamic-sim-pin-emergency-mspt-ms")
        @Comment("Region EWMA MSPT ceiling at or above which automatic contraption pinning yields to protect tick stability (> 0.0, default 48.0; goldleaf-ADR-038).")
        public double dynamicSimPinEmergencyMsptMs = 48.0D;

        @Setting("dynamic-sim-max-pinned-chunks")
        @Comment("Hard cap on simultaneously pinned contraption chunks per region (>= 1, default 64; goldleaf-ADR-038, S-002).")
        public int dynamicSimMaxPinnedChunks = 64;

        @Setting("defer-unloaded-regionizer-stubs")
        @Comment("Defers empty INACCESSIBLE level 34..44 NewChunkHolder stubs from ThreadedRegionizer until ticketLevel <= 33 or chunk/entity/POI data attaches, with Global Region stub drain (default true; goldleaf-ADR-039).")
        public boolean deferUnloadedRegionizerStubs = true;

        @Setting("simulation-only-regionizer-admission")
        @Comment("Admits only simulation chunks (ticketLevel <= 32), their 1-chunk collision/fluid neighbor halo, and chunks holding non-visual tickets into ThreadedRegionizer, cleanly demoting pure player visual-ring Level 33 chunks once clean and read-only (default true; goldleaf-ADR-046, REGION-04, REGION-05).")
        public boolean simulationOnlyRegionizerAdmission = true;

        @Setting("intra-region-read-fanout-enabled")
        @Comment("Phase-Split Read-Only dynamic intra-region parallelism borrowing idle tick threads for zero-event NaturalSpawner pre-filtering and parallel off-heap EntityComputeSlab slices (default true; goldleaf-ADR-039, goldleaf-ADR-041).")
        public boolean intraRegionReadFanoutEnabled = true;

        @Setting("intra-region-read-fanout-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage read-only intra-region fan-out ([5.0, 200.0], default 35.0; goldleaf-ADR-039).")
        public double intraRegionReadFanoutEnterMspt = 35.0D;

        @Setting("intra-region-read-fanout-exit-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to disengage read-only intra-region fan-out ([1.0, enter-mspt], default 25.0; goldleaf-ADR-039).")
        public double intraRegionReadFanoutExitMspt = 25.0D;

        @Setting("intra-region-read-fanout-max-workers")
        @Comment("Maximum background daemon workers borrowed from idle tick-thread headroom for read-only intra-region fan-out (0 = auto-scale to idle tick threads up to 16, [0, 32], default 0; goldleaf-ADR-039).")
        public int intraRegionReadFanoutMaxWorkers = 0;

        @Setting("contextual-region-splitting-enabled")
        @Comment("Load- and idle-thread-gated Empty-Halo Seam Split heuristics in ThreadedRegionizer (default true; goldleaf-ADR-041).")
        public boolean contextualRegionSplittingEnabled = true;

        @Setting("contextual-region-split-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage contextual Empty-Halo Seam Split ([5.0, 200.0], default 35.0; goldleaf-ADR-041).")
        public double contextualRegionSplitEnterMspt = 35.0D;

        @Setting("contextual-region-split-cooldown-seconds")
        @Comment("Per-region split/merge hysteresis cooldown in seconds preventing repeated oscillation ([5, 300], default 20; goldleaf-ADR-041).")
        public int contextualRegionSplitCooldownSeconds = 20;
    }

    @ConfigSerializable
    public static final class Diagnostics {

        @Setting("log-hardware-envelope-on-startup")
        @Comment("Logs the detected hardware envelope and resolved tick-thread count on initialization.")
        public boolean logHardwareEnvelopeOnStartup = true;

        @Setting("chunk-telemetry-spi")
        @Comment("Exposes Layer 1 chunk telemetry and ChunkExecutionMask SPI (idle cost ~0 ns, ADR-006).")
        public boolean chunkTelemetrySpi = true;

        @Setting("chunk-telemetry-max-listeners")
        @Comment("Bounded listener cap for ChunkTickTelemetry to prevent runaway plugin fan-out (must be >= 1).")
        public int chunkTelemetryMaxListeners = 4;

        @Setting("plugin-safety-preflight")
        @Comment("Runs off-thread zero-classloading plugin archive preflight discovery at boot (ADR-007).")
        public boolean pluginSafetyPreflight = true;

        @Setting("plugin-safety-preflight-fail-closed")
        @Comment("When true, aborts startup on corrupt plugin archives or critical preflight hazards (CI strict mode).")
        public boolean pluginSafetyPreflightFailClosed = false;

        @Setting("runtime-hazard-hooks")
        @Comment("Opt-in O(1) tick-thread runtime hazard counters and callbacks for LeafFuzz / QA (false in production).")
        public boolean runtimeHazardHooks = false;

        @Setting("runtime-hazard-stall-threshold-ms")
        @Comment("Tick duration threshold in milliseconds for TICK_STALL hazard events (must be >= 20).")
        public int runtimeHazardStallThresholdMs = 100;

        @Setting("watchdog-enriched-context")
        @Comment("Appends lock-free region, nearby player, hot-chunk (ADR-006), and preflight-plugin (ADR-007) context to FoliaWatchdogThread dumps (ADR-011).")
        public boolean watchdogEnrichedContext = true;

        @Setting("watchdog-max-players")
        @Comment("Maximum nearby players listed per stalled region in watchdog dumps (must be >= 1; ADR-011).")
        public int watchdogMaxPlayers = 8;

        @Setting("watchdog-top-hot-chunks")
        @Comment("Maximum hot chunks ranked by ChunkActivityCounters in watchdog dumps (must be >= 1; ADR-011).")
        public int watchdogTopHotChunks = 5;

        @Setting("live-region-hud-enabled")
        @Comment("Allows permissioned admins to toggle the zero-idle-overhead live region HUD (/goldleaf hud; ADR-011).")
        public boolean liveRegionHudEnabled = true;

        @Setting("live-region-hud-interval-ticks")
        @Comment("Update interval in ticks for subscribed live region HUDs (must be >= 1; ADR-011).")
        public int liveRegionHudIntervalTicks = 20;

        @Setting("startup-summary-enabled")
        @Comment("Logs one concise startup summary covering hardware threads, active storage format + converter, and plugin preflight counts (ADR-011).")
        public boolean startupSummaryEnabled = true;

        @Setting("boot-telemetry-enabled")
        @Comment("Records monotonic boot/shutdown phase spans and logs slow plugin onEnable attribution (ADR-016).")
        public boolean bootTelemetryEnabled = true;

        @Setting("boot-telemetry-slow-plugin-ms")
        @Comment("Minimum plugin onEnable duration in milliseconds reported in the boot waterfall slow-plugin list (must be >= 1; ADR-016).")
        public int bootTelemetrySlowPluginMs = 250;

        @Setting("shutdown-non-daemon-thread-audit")
        @Comment("Audits lingering non-daemon threads at the end of server shutdown to diagnose /stop hangs (ADR-016).")
        public boolean shutdownNonDaemonThreadAudit = true;

        @Setting("plugin-io-prefetch-enabled")
        @Comment("Pre-faults plugins/*.jar and plugins/*/*.yml into the OS page cache on bounded daemon workers before loadPlugins (ADR-016).")
        public boolean pluginIoPrefetchEnabled = true;

        @Setting("plugin-io-prefetch-threads")
        @Comment("Maximum bounded daemon worker threads for boot-time plugin JAR/YAML page-cache prefetch (must be in [1, 16]; ADR-016).")
        public int pluginIoPrefetchThreads = 4;

        @Setting("plugin-io-prefetch-max-file-bytes")
        @Comment("Maximum bytes prefetched per individual plugin file (must be >= 1048576; ADR-016).")
        public long pluginIoPrefetchMaxFileBytes = 64L * 1024L * 1024L;

        @Setting("plugin-io-prefetch-max-total-bytes")
        @Comment("Maximum aggregate bytes prefetched across all plugin files during boot (must be >= plugin-io-prefetch-max-file-bytes; ADR-016).")
        public long pluginIoPrefetchMaxTotalBytes = 512L * 1024L * 1024L;
    }

    @ConfigSerializable
    public static final class Protocols {

        @Setting("servux-enabled")
        @Comment("Opt-in Servux protocol support for MiniHUD/Litematica structures and metadata (default false; ADR-010).")
        public boolean servuxEnabled = false;

        @Setting("servux-max-structure-radius")
        @Comment("Maximum chunk radius for Servux structure bounding-box queries (must be >= 1; ADR-010).")
        public int servuxMaxStructureRadius = 128;

        @Setting("syncmatica-enabled")
        @Comment("Opt-in Syncmatica shared schematic synchronization with async disk I/O (default false; ADR-010).")
        public boolean syncmaticaEnabled = false;

        @Setting("syncmatica-max-file-bytes")
        @Comment("Maximum allowed schematic file size in bytes for Syncmatica uploads (must be >= 1024; ADR-010).")
        public int syncmaticaMaxFileBytes = 2 * 1024 * 1024;

        @Setting("jade-enabled")
        @Comment("Opt-in Jade/WTHIT server-authoritative tooltip inspection within player reach (default false; ADR-010).")
        public boolean jadeEnabled = false;

        @Setting("appleskin-enabled")
        @Comment("Opt-in AppleSkin saturation/exhaustion delta synchronization (default false; ADR-010).")
        public boolean appleskinEnabled = false;

        @Setting("map-world-id-enabled")
        @Comment("Opt-in XaeroMap/JourneyMap deterministic world/shard UUID announcement (default false; ADR-010).")
        public boolean mapWorldIdEnabled = false;

        @Setting("max-payload-bytes")
        @Comment("Hard per-channel custom payload byte cap enforced before handler dispatch (must be >= 256; ADR-010).")
        public int maxPayloadBytes = 1024 * 1024;

        @Setting("max-packets-per-second")
        @Comment("Per-player token-bucket rate limit for technical protocol payloads per second (must be >= 1; ADR-010).")
        public int maxPacketsPerSecond = 60;
    }

    @ConfigSerializable
    public static final class Lod {

        @Setting("enabled")
        @Comment("Enables GoldLeaf's zero-copy .lca LOD supply channel (goldleaf:lod_v1) for Voxy and Distant Horizons companion clients (default false; goldleaf-ADR-052).")
        public boolean enabled = false;

        @Setting("max-radius-chunks")
        @Comment("Maximum LOD streaming radius in chunks around each player ([16, 1024], default 256; goldleaf-ADR-052).")
        public int maxRadiusChunks = 256;

        @Setting("workers")
        @Comment("Bounded daemon worker threads for off-tick .lca/VRAM LOD encoding ([1, 16], default 2; goldleaf-ADR-052, S-002).")
        public int workers = 2;

        @Setting("max-inflight-per-player")
        @Comment("Maximum concurrent in-flight LOD chunk reads per player ([4, 1024], default 128; goldleaf-ADR-052).")
        public int maxInflightPerPlayer = 128;

        @Setting("max-inflight-global")
        @Comment("Maximum concurrent in-flight LOD chunk reads across all players ([16, 8192], default 512; goldleaf-ADR-052).")
        public int maxInflightGlobal = 512;

        @Setting("max-batch-size")
        @Comment("Maximum chunk coordinates accepted in a single CHUNK_REQUEST_BATCH frame ([1, 128], default 64; goldleaf-ADR-052).")
        public int maxBatchSize = 64;

        @Setting("max-requests-per-second-per-player")
        @Comment("Maximum LOD chunk requests accepted per player per second ([8, 8192], default 512; goldleaf-ADR-052).")
        public int maxRequestsPerSecondPerPlayer = 512;

        @Setting("max-bytes-per-second-per-player")
        @Comment("Maximum outbound LOD wire bytes per player per second ([65536, 134217728], default 4194304 = 4 MiB/s; goldleaf-ADR-052).")
        public int maxBytesPerSecondPerPlayer = 4 * 1024 * 1024;

        @Setting("realtime-updates-enabled")
        @Comment("Pushes coalesced CHUNK_INVALIDATE notices when chunks inside a viewer's LOD radius mutate (default true; goldleaf-ADR-052).")
        public boolean realtimeUpdatesEnabled = true;

        @Setting("sync-on-load-enabled")
        @Comment("Allows clients to send local chunk epoch receipts to skip unchanged LOD chunks on rejoin (default true; goldleaf-ADR-052).")
        public boolean syncOnLoadEnabled = true;

        @Setting("surface-only-when-antixray")
        @Comment("When Paper Anti-Xray is active on a world, restricts LOD frames to exposed/surface sections so underground ores are never leaked (default true; goldleaf-ADR-052).")
        public boolean surfaceOnlyWhenAntixray = true;

        @Setting("distant-gen-enabled")
        @Comment("Allows strictly rate-capped asynchronous generation of missing outer LOD chunks via GoldLeaf's chunk/GPU worldgen pipeline (default false; goldleaf-ADR-052).")
        public boolean distantGenEnabled = false;

        @Setting("distant-gen-max-per-second-per-player")
        @Comment("Maximum missing LOD chunks queued for distant generation per player per second ([1, 1024], default 16; goldleaf-ADR-052).")
        public int distantGenMaxPerSecondPerPlayer = 16;

        @Setting("distant-gen-max-inflight-global")
        @Comment("Global cap on concurrent distant-generation LOD chunk loads across all players ([1, 1024], default 64; goldleaf-ADR-052).")
        public int distantGenMaxInflightGlobal = 64;
    }

    @ConfigSerializable
    public static final class AntiExploit {

        @Setting("chunk-gen-backpressure-enabled")
        @Comment("Enables adaptive per-player chunk-gen backpressure; zero effect below queue saturation watermark (ADR-012).")
        public boolean chunkGenBackpressureEnabled = true;

        @Setting("chunk-gen-saturation-watermark")
        @Comment("In-flight world chunk-generation queue depth above which per-player debt pacing activates (must be >= 1, default 256 calibrated for 936-1730 cps SIMD/GPU generation and vd=16 single-player flight; ADR-012).")
        public int chunkGenSaturationWatermark = 256;

        @Setting("chunk-gen-min-send-distance")
        @Comment("Retained for YAML compatibility (must be >= 2; ADR-012). Backpressure paces chunk generation rate only and does not shrink client view distance.")
        public int chunkGenMinSendDistance = 4;

        @Setting("chunk-gen-debt-decay-seconds")
        @Comment("Half-life / decay window in seconds for per-player generation debt recovery (must be >= 1; ADR-012).")
        public int chunkGenDebtDecaySeconds = 15;

        @Setting("chunk-gen-heap-soft-ratio")
        @Comment("JVM heap occupancy ratio ([0.50, 0.95], default 0.75) above which chunk generation smoothly paces down and speculative GPU priming pauses.")
        public double chunkGenHeapSoftRatio = 0.75;

        @Setting("chunk-gen-heap-hard-ratio")
        @Comment("JVM heap occupancy ratio ([soft + 0.05, 0.98], default 0.85) at or above which new ungenerated chunk enqueues pause (0/tick) while disk loads and unloads drain.")
        public double chunkGenHeapHardRatio = 0.85;

        @Setting("packet-hardening-enabled")
        @Comment("Enforces tighter serverbound NBT depth/byte quotas and structural book/UTF-8 caps at Netty decode time (ADR-012).")
        public boolean packetHardeningEnabled = true;

        @Setting("serverbound-nbt-max-bytes")
        @Comment("Maximum NBT byte quota for untrusted serverbound client packets; does not affect disk saves (must be >= 4096; ADR-012).")
        public int serverboundNbtMaxBytes = 2 * 1024 * 1024;

        @Setting("serverbound-nbt-max-depth")
        @Comment("Maximum NBT nesting depth for untrusted serverbound client packets; disk saves remain 512 (must be in [8, 512]; ADR-012).")
        public int serverboundNbtMaxDepth = 64;

        @Setting("max-book-pages")
        @Comment("Maximum pages accepted in serverbound book-edit payloads (must be >= 1; ADR-012).")
        public int maxBookPages = 100;

        @Setting("max-book-page-utf8-bytes")
        @Comment("Maximum UTF-8 byte length per book page in serverbound book-edit payloads (must be >= 64; ADR-012).")
        public int maxBookPageUtf8Bytes = 1024;

        @Setting("max-malformed-packets-per-second")
        @Comment("Per-connection malformed-packet threshold before fail-closed INVALID_PAYLOAD disconnect (must be >= 1; ADR-012).")
        public int maxMalformedPacketsPerSecond = 5;
    }

    @ConfigSerializable
    public static final class Bots {

        @Setting("enabled")
        @Comment("Opt-in region-safe synthetic player / bot SPI for technical SMP farms and LeafFuzz (default false; ADR-015).")
        public boolean enabled = false;

        @Setting("max-total")
        @Comment("Global hard cap on simultaneous synthetic players across the server (must be >= 1; ADR-015).")
        public int maxTotal = 16;

        @Setting("max-per-player")
        @Comment("Per-owner hard cap on simultaneous synthetic players (must be >= 1; ADR-015).")
        public int maxPerPlayer = 2;

        @Setting("allow-chunk-loading")
        @Comment("Whether synthetic players are permitted to keep surrounding chunks loaded (default false; ADR-015).")
        public boolean allowChunkLoading = false;
    }

    @ConfigSerializable
    public static final class Storage {

        @Setting("format")
        @Comment("Region disk format: 'lca' (native LCA-ICD-3.0 unified disk=memory columnar format with cached region dictionaries and non-destructive .mca auto-detect) or 'mca' (vanilla Anvil).")
        public String format = "lca";

        @Setting("auto-migrate-mca")
        @Comment("When format is 'lca', transparently reads and migrates legacy .mca region files on demand.")
        public boolean autoMigrateMca = false;

        @Setting("backup-migrated-mca")
        @Comment("Retains a backup of migrated legacy .mca files when auto-migrate-mca is enabled.")
        public boolean backupMigratedMca = true;

        @Setting("max-open-regions")
        @Comment("Maximum number of open region archives (.lca and .mca) cached per storage folder (must be >= 1).")
        public int maxOpenRegions = 256;

        @Setting("region-file-idle-timeout-seconds")
        @Comment("Closes cached .mca RegionFile handles after this many idle seconds to release OS file descriptors and direct buffers (0 disables idle eviction).")
        public int regionFileIdleTimeoutSeconds = 0;

        @Setting("lca-native-section-backing")
        @Comment("Backs loaded .lca PalettedContainers natively with immutable LcaSectionBacking + sparse dirty overlay, bypassing voxel NBT decode on load (ADR-005 Stage 4).")
        public boolean lcaNativeSectionBacking = true;

        @Setting("lazy-entity-hydration")
        @Comment("Defers entity deserialization for disk-loaded outer-ring exploration chunks until ENTITY_TICKING or direct entity access (ADR-005).")
        public boolean lazyEntityHydration = true;

        @Setting("lazy-entity-refreeze")
        @Comment("Re-freezes passive entities back into dormant pendingEntityChunk after a quiet window when exploration chunks downgrade out of ENTITY_TICKING (ADR-005).")
        public boolean lazyEntityRefreeze = true;

        @Setting("lca-hot-promote-dirty-threshold")
        @Comment("Unique dirty voxels per section before promoting that individual section to native mutable SimpleBitStorage (0 disables; ADR-005 Stage 4).")
        public int lcaHotPromoteDirtyThreshold = 64;

        @Setting("lca-hot-promote-read-threshold")
        @Comment("Delta-Roaring voxel reads on a cold section before promoting that individual section to native SimpleBitStorage (0 disables; automatically 0 when -Xmx < 1 GiB).")
        public int lcaHotPromoteReadThreshold = 2048;

        @Setting("lca-compact-quiet-window-ticks")
        @Comment("Quiet ticks required before off-tick compaction demotes a dirty/HOT_MUTABLE section back to COLD_LCA (ADR-005 Stage 4).")
        public int lcaCompactQuietWindowTicks = 200;

        @Setting("lca-compact-pressure-quiet-window-ticks")
        @Comment("Tightened quiet-window ticks used when JVM heap occupancy exceeds lca-compact-heap-pressure-ratio.")
        public int lcaCompactPressureQuietWindowTicks = 40;

        @Setting("lca-compact-heap-pressure-ratio")
        @Comment("JVM heap occupancy ratio (0.1..0.95) above which section compaction tightens its quiet window.")
        public double lcaCompactHeapPressureRatio = 0.70;

        @Setting("lca-compact-generated-chunks")
        @Comment("When true, eagerly snapshots and compacts freshly generated LevelChunkSections into COLD_LCA at ChunkFullTask handoff (default false: avoids tick-thread voxel snapshotting during active generation and spawn boot; sections still compact on downgrade or disk reload).")
        public boolean lcaCompactGeneratedChunks = false;

        @Setting("skip-save-unmodified-cold-chunks")
        @Comment("Opt-in: skips saving freshly generated, unmodified, consistently unvisited chunks to disk so GPU regeneration replaces cold exploration storage (default false; disk-loaded, modified, warm, or revisited chunks always save normally).")
        public boolean skipSaveUnmodifiedColdChunks = false;

        @Setting("cold-chunk-min-inhabited-ticks")
        @Comment("Minimum player inhabitedTime ticks before a freshly generated unmodified chunk graduates to persistent storage (0 = persist on any visit, default 200 = 10s).")
        public long coldChunkMinInhabitedTicks = 200L;

        @Setting("cold-chunk-min-revisits")
        @Comment("Number of fresh generations of the same coordinates before an unvisited chunk graduates to persistent storage as statistically warm (0 disables revisit promotion, default 2).")
        public int coldChunkMinRevisits = 2;

        @Setting("cold-chunk-ignore-natural-ticks")
        @Comment("Opt-in: ignores natural fluid/block settling ticks on unvisited chunks (inhabitedTime == 0) when skip-save-unmodified-cold-chunks is enabled (default false).")
        public boolean coldChunkIgnoreNaturalTicks = false;

        @Setting("offheap-read-cache-slots")
        @Comment("Per-thread off-heap `.lca` ReadCache slot cap (4 KiB/slot; -1 auto-scales to JVM max heap [256/512/1024], 0 disables, or >= 4).")
        public int offheapReadCacheSlots = -1;

        @Setting("max-offheap-slab-mb")
        @Comment("Unified byte cap in MiB across all live NativeOffHeapAllocator blocks and OpenCL-pinned ActiveSlabs (-1 auto-scales to JVM max heap [64/384/768 MiB] or dynamic total-ram-limit-mb floor, 0 disables cap, or >= 16).")
        public int maxOffheapSlabMb = -1;

        @Setting("total-ram-limit-mb")
        @Comment("Optional shared total-process RAM limit in MiB (0 disables dynamic C budgeting and uses static max-offheap-slab-mb; >= 1024 dynamically scales C off-heap headroom against total - overhead - committed JVM heap; overrideable via -Dgoldleaf.ramLimitMb=<N>; goldleaf-ADR-053).")
        public int totalRamLimitMb = 0;

        @Setting("gpu-writer-slab-headroom-mb")
        @Comment("Dedicated MiB band reserved inside max-offheap-slab-mb exclusively for GPU DMA writer slabs so CPU .lca residency cannot starve GPU terrain waves (-1 auto-scales on GPU hosts [0 on CPU-only], 0 disables, or >= 8 and <= max-offheap-slab-mb/2; goldleaf-ADR-053).")
        public int gpuWriterSlabHeadroomMb = -1;

        @Setting("vram-chunk-tier-enabled")
        @Comment("Enables the off-tick clean-.lca discrete-GPU VRAM L2 chunk cache between RAM and SSD (default false per goldleaf-ADR-053 STATICMEM-03 containment until zero-copy VRAM ingest/activation lands; automatically disabled on CPU-only hosts and unified-memory GPUs/APUs; SSD remains 100% authoritative for crash durability; goldleaf-ADR-038, goldleaf-ADR-045, goldleaf-ADR-053).")
        public boolean vramChunkTierEnabled = false;

        @Setting("vram-chunk-tier-max-mb")
        @Comment("VRAM budget in MiB for the discrete-GPU clean-.lca L2 chunk cache (-1 auto-scales to min(2048 MiB, 25% device global VRAM), 0 disables, or >= 64; goldleaf-ADR-038, goldleaf-ADR-045).")
        public int vramChunkTierMaxMb = -1;

        @Setting("slab-pool-idle-ttl-seconds")
        @Comment("Idle TTL in seconds before unused pooled ActiveSlabs are released back to the OS (0 disables idle eviction, default 30).")
        public int slabPoolIdleTtlSeconds = 30;

        @Setting("slab-defrag-occupancy-threshold")
        @Comment("Retired ActiveSlab live-slice occupancy ratio below which surviving slices are evacuated lock-free to reclaim fragmented slabs (0.0 disables, else in (0.0, 0.75], default 0.25).")
        public double slabDefragOccupancyThreshold = 0.25;

        @Setting("residency-cache-max-mb")
        @Comment("Byte budget in MiB per world for LcaChunkResidencyCache (-1 auto-scales to JVM max heap [8/32/64 MiB], 0 disables caching new clean base frames, or >= 1).")
        public int residencyCacheMaxMb = -1;

        @Setting("lca-compact-generated-outer-ring-mode")
        @Comment("Controls immediate off-tick `.lca` compaction of freshly generated outer-ring (> simulation-distance) chunks at ChunkFullTask handoff: 'auto' (active on <= 1 GiB heaps or when live heap >= lca-compact-heap-pressure-ratio), 'always', or 'off'.")
        public String lcaCompactGeneratedOuterRingMode = "auto";

        @Setting("ghost-view-ring-enabled")
        @Comment("Tier-2 Ghost View-Ring releasing PLAYER_TICKET post-send for clean and freshly generated untouched outer chunks while retaining client-rendered chunks without ForgetPacket (default true, opt-out; goldleaf-ADR-038, goldleaf-ADR-040).")
        public boolean ghostViewRingEnabled = true;

        @Setting("ghost-view-ring-evict-margin-beyond-sim")
        @Comment("Chunks beyond effective simulation distance before clean outer chunks qualify for Ghost View-Ring ticket release (>= 1, default 2; goldleaf-ADR-038).")
        public int ghostViewRingEvictMarginBeyondSim = 2;

        @Setting("ghost-view-ring-recall-hysteresis")
        @Comment("Hysteresis band in chunks between ghost eviction radius and async .lca recall radius (>= 1, default 1; goldleaf-ADR-038).")
        public int ghostViewRingRecallHysteresis = 1;

        @Setting("ghost-view-ring-max-evictions-per-tick")
        @Comment("Maximum outer chunks transitioned to Ghost View-Ring per player per tick (>= 1, default 32 to keep pace with vd=16..24 flight; goldleaf-ADR-038).")
        public int ghostViewRingMaxEvictionsPerTick = 32;

        @Setting("ghost-view-ring-trigger-heap-ratio")
        @Comment("Minimum JVM heap occupancy ratio before Ghost View-Ring starts releasing outer PLAYER_TICKETs ([0.0, 1.0], default 0.60; goldleaf-ADR-038).")
        public double ghostViewRingTriggerHeapRatio = 0.60D;

        @Setting("region-sorted-recall-batching-enabled")
        @Comment("Groups each player's dequeued chunk load and Ghost View-Ring recall batch by (regionX, regionZ) anchored on nearest-region priority to prevent intra-batch region ping-pong (default true; goldleaf-ADR-038).")
        public boolean regionSortedRecallBatchingEnabled = true;

        @Setting("io-read-region-elevator-mode")
        @Comment("Cross-region C-SCAN async read elevator in MoonriseRegionFileIO: 'auto' enables automatically on Linux rotational disks (/sys/block/*/queue/rotational == 1), 'true' forces on, 'false' disables (default 'auto'; goldleaf-ADR-038).")
        public String ioReadRegionElevatorMode = "auto";

        @Setting("io-read-elevator-max-burst-per-region")
        @Comment("Maximum queued async chunk reads drained contiguously for a single region per coalesced turn before advancing for fairness (>= 1, default 32; goldleaf-ADR-038).")
        public int ioReadElevatorMaxBurstPerRegion = 32;

        @Setting("io-read-elevator-max-concurrent-regions")
        @Comment("Maximum concurrent region read bursts dispatched simultaneously for CHUNK_DATA (>= 1, default 2; goldleaf-ADR-038).")
        public int ioReadElevatorMaxConcurrentRegions = 2;

        @Setting("lca-active-strict")
        @Comment("Keeps active .lca-loaded and GPU-generated chunks as Sparse LcaNativeChunk descriptors and promotes hot-read/active-dirty sections off-heap to ActiveSlab FLAT_BITPACK instead of unpacking to Java-heap SimpleBitStorage (default true; goldleaf-ADR-040).")
        public boolean lcaActiveStrict = true;

        @Setting("direct-lca-visual-streaming")
        @Comment("Zero-hydration outer visual-horizon streamer serving clean persisted chunks (> simulation-distance) straight from .lca storage to Netty without hydrating NewChunkHolder/LevelChunk/ThreadedRegionizer entries (default true, opt-out; automatically bypasses Anti-Xray/custom ChunkPacketBlockController/PlayerChunkLoadEvent listeners and recalls immediately on chunk mutation; goldleaf-ADR-040).")
        public boolean directLcaVisualStreaming = true;

        @Setting("direct-lca-stream-workers")
        @Comment("Bounded daemon worker threads for direct outer-ring .lca -> wire streaming ([1, 16], default 2; goldleaf-ADR-040).")
        public int directLcaStreamWorkers = 2;

        @Setting("direct-lca-stream-max-inflight-per-player")
        @Comment("Maximum concurrent in-flight direct .lca visual chunk stream reads per player ([2, 64], default 32 to cover a full vd=16 leading edge; goldleaf-ADR-040).")
        public int directLcaStreamMaxInflightPerPlayer = 32;

        @Setting("direct-lca-stream-max-inflight-global")
        @Comment("Maximum concurrent in-flight direct .lca visual chunk stream reads across all players ([16, 2048], default 256; goldleaf-ADR-040).")
        public int directLcaStreamMaxInflightGlobal = 256;
    }

    @ConfigSerializable
    public static final class Network {

        @Setting("lca-net-v1-enabled")
        @Comment("Enables native Layer 2 LCA_NET_V1 negotiated chunk streaming on PlayerChunkSender SPI (default true; unnegotiated vanilla clients fall back with zero overhead; ADR-005 Stage 3).")
        public boolean lcaNetV1Enabled = true;

        @Setting("require-lca-client")
        @Comment("When true, rejects non-LCA_NET_V1 clients instead of falling back to vanilla chunk packets (default false; ADR-005).")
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
        @Comment("Enables Layer 2 LeafShard Tier 4 non-blocking LSHD remote chunk-read RPC (ADR-002).")
        public boolean leafShardTier4RpcEnabled = false;

        @Setting("leafshard-tier4-rpc-timeout-ms")
        @Comment("Per-request timeout in milliseconds for Tier 4 remote shard RPCs (must be >= 5).")
        public int leafShardTier4RpcTimeoutMs = 50;

        @Setting("leafshard-tier4-max-in-flight-rpcs")
        @Comment("Maximum concurrent in-flight Tier 4 remote shard RPCs before failing closed (must be >= 1).")
        public int leafShardTier4MaxInFlightRpcs = 256;

        @Setting("entity-tracker-allocation-free-purge")
        @Comment("Reuses per-TrackedEntity scratch arrays during seenBy purge/clear passes to cut Young-Gen churn (ADR-009).")
        public boolean entityTrackerAllocationFreePurge = true;

        @Setting("entity-tracker-shared-broadcast-threshold")
        @Comment("Minimum seenBy viewer count before BroadcastPacketEncoder pre-encodes eligible entity packets once (0 disables, else >= 2, default 2; ADR-009).")
        public int entityTrackerSharedBroadcastThreshold = 2;

        @Setting("off-tick-chunk-packet-encoding")
        @Comment("Enables deferred off-tick ClientboundLevelChunkPacketData encoding (ready=false -> true) on GoldLeaf-ChunkEncode-* workers for clean chunk sends (goldleaf-ADR-031).")
        public boolean offTickChunkPacketEncoding = true;

        @Setting("direct-chunk-wire-buffers")
        @Comment("Pooled direct Netty ByteBuf section payloads in ClientboundLevelChunkPacketData eliminating intermediate heap byte[] copies (default true; set false if plugins reflect on private byte[] buffer; goldleaf-ADR-045 ZCR-06).")
        public boolean directChunkWireBuffers = true;

        @Setting("anti-xray-off-tick-encoding")
        @Comment("Opt-in off-tick chunk packet assembly and Anti-Xray obfuscation over immutable sectionEpoch snapshots (ADR-009).")
        public boolean antiXrayOffTickEncoding = false;

        @Setting("anti-xray-lca-fast-path")
        @Comment("Uses .lca palette and octreeOccupancyMask64 coarse skips for uniform/occluded sections during Anti-Xray (ADR-009).")
        public boolean antiXrayLcaFastPath = true;

        @Setting("wire-slice-cache-enabled")
        @Comment("Caches epoch-fenced encoded and zlib-compressed chunk wire slices across hub viewers (goldleaf-ADR-031).")
        public boolean wireSliceCacheEnabled = true;

        @Setting("wire-slice-cache-max-entries")
        @Comment("Maximum cached chunk wire-slice entries before bounded FIFO eviction ([64, 65536], default 4096; goldleaf-ADR-031).")
        public int wireSliceCacheMaxEntries = 4096;

        @Setting("wire-slice-cache-max-bytes")
        @Comment("Maximum total bytes retained by CompressedWireSliceCache ([1048576, 536870912], default 67108864; goldleaf-ADR-031).")
        public long wireSliceCacheMaxBytes = 64L * 1024L * 1024L;

        @Setting("wire-slice-native-deflate-enabled")
        @Comment("Uses libdeflate via libgoldleaf_native FFM for wire-slice zlib compression with automatic JDK Deflater fallback (goldleaf-ADR-031).")
        public boolean wireSliceNativeDeflateEnabled = true;

        @Setting("wire-slice-deflate-level")
        @Comment("Zlib compression level for cached wire slices ([1, 12], default 4; goldleaf-ADR-031).")
        public int wireSliceDeflateLevel = 4;

        @Setting("gpu-chunk-wire-pipeline-enabled")
        @Comment("Opt-in fire-and-forget fused OpenCL GPU Anti-Xray + MC 26.3 wire packet emission pipeline (goldleaf-ADR-027/ADR-031).")
        public boolean gpuChunkWirePipelineEnabled = false;

        @Setting("gpu-chunk-wire-batch-window-ms")
        @Comment("Coalescing micro-batch window in milliseconds for the fire-and-forget GPU chunk wire pipeline ([1, 10], default 2).")
        public int gpuChunkWireBatchWindowMs = 2;

        @Setting("gpu-chunk-wire-min-sections")
        @Comment("Minimum coalesced sections before firing an immediate GPU chunk wire wave ([1, 256], default 16).")
        public int gpuChunkWireMinSections = 16;

        @Setting("connection-packet-ring-size")
        @Comment("Pre-allocated power-of-two per-connection MPSC packet ring slots ([16, 4096], default 256; goldleaf-ADR-050 NETVFS-01).")
        public int connectionPacketRingSize = 256;

        @Setting("tracker-entity-storm-threshold")
        @Comment("Per-chunk non-player tracked entity count above which TrackerEntityStormGovernor auto-engages spawn pacing and cosmetic range clamping (0 disables, >= 0, default 256).")
        public int trackerEntityStormThreshold = 256;

        @Setting("tracker-entity-storm-spawn-budget-per-viewer")
        @Comment("Maximum Tier-3 cosmetic entity addPairing spawns per viewer per tick during an active chunk entity storm (>= 1, default 64).")
        public int trackerEntityStormSpawnBudgetPerViewer = 64;

        @Setting("tracker-entity-storm-min-item-range")
        @Comment("Floor tracking range in blocks for Tier-3 cosmetic entities under extreme chunk entity storms ([4, 64], default 16).")
        public int trackerEntityStormMinItemRange = 16;

        @Setting("broadcast-lod-enabled")
        @Comment("Enables automatic pressure-gated 3-ring cosmetic broadcast LOD in SharedBroadcastPacketEncoder (Ring 1 0-24b + combat at 20 Hz, Ring 2 24-64b at 5-10 Hz, Ring 3 >64b at 2 Hz; default true; goldleaf-ADR-036, ADR-051).")
        public boolean broadcastLodEnabled = true;

        @Setting("broadcast-lod-enter-viewers")
        @Comment("Viewer count threshold that engages CROWD_LOD mode (>= 16, default 512; goldleaf-ADR-051).")
        public int broadcastLodEnterViewers = 512;

        @Setting("broadcast-lod-exit-viewers")
        @Comment("Viewer count hysteresis exit threshold to return to NORMAL 20 Hz mode (>= 8, <= enter, default 384; goldleaf-ADR-051).")
        public int broadcastLodExitViewers = 384;

        @Setting("broadcast-lod-enter-mspt")
        @Comment("Region EWMA MSPT threshold that engages CROWD_LOD mode (>= 5.0, default 30.0).")
        public double broadcastLodEnterMspt = 30.0D;

        @Setting("broadcast-lod-exit-mspt")
        @Comment("Region EWMA MSPT hysteresis exit threshold to return to NORMAL mode (>= 1.0, <= enter, default 22.0).")
        public double broadcastLodExitMspt = 22.0D;

        @Setting("broadcast-lod-ring1-radius")
        @Comment("Ring 1 lossless 20 Hz radius in blocks ([8, 128], default 24).")
        public int broadcastLodRing1Radius = 24;

        @Setting("broadcast-lod-ring2-radius")
        @Comment("Ring 2 outer radius in blocks ([16, 256], > ring1, default 64).")
        public int broadcastLodRing2Radius = 64;

        @Setting("quicksilver-entity-fanout-enabled")
        @Comment("Enables capability-negotiated quicksilver:entity_fanout shard-to-proxy O(N) entity broadcast waves for Quicksilver proxies (default true; transparent per-viewer fallback on non-Quicksilver connections).")
        public boolean quicksilverEntityFanoutEnabled = true;

        @Setting("quicksilver-entity-fanout-min-viewers")
        @Comment("Minimum capable non-intercepted viewers required to emit a single O(N) OP_FANOUT_WAVE instead of per-viewer delivery (>= 2, default 4).")
        public int quicksilverEntityFanoutMinViewers = 4;
    }

    @ConfigSerializable
    public static final class Worldgen {

        @Setting("opencl-gpu-enabled")
        @Comment("Enables GoldLeaf's native :bytecode-api IR-to-GPU terrain accelerator (OpenCL or Vulkan SPIR-V; ADR-004/ADR-017/ADR-029).")
        public boolean openclGpuEnabled = false;

        @Setting("gpu-backend")
        @Comment("Preferred GPU compute backend for worldgen: 'auto' (OpenCL -> Vulkan SPIR-V -> Native CPU), 'opencl', or 'vulkan' (goldleaf-ADR-029 §3).")
        public String gpuBackend = "auto";

        @Setting("opencl-multi-gpu-enabled")
        @Comment("Stripes OpenCL worldgen waves across all detected GPUs when opencl-device-index is -1 (default true).")
        public boolean openclMultiGpuEnabled = true;

        @Setting("opencl-device-index")
        @Comment("Pins OpenCL worldgen to a single GPU device index (>= 0), or -1 for automatic single/multi-GPU selection (default -1).")
        public int openclDeviceIndex = -1;

        @Setting("section-batched-do-fill")
        @Comment("Hoists LevelChunkSection lookups out of NoiseBasedChunkGenerator#doFill inner Y loop (100% vanilla-exact).")
        public boolean sectionBatchedDoFill = true;

        @Setting("parity-mode")
        @Comment("Terrain accelerator arithmetic contract: 'vanilla-exact' (INT64_Q32_FP32 default, zero FP64), 'fast' (relaxed FP32), or 'vanilla-exact-fp64' (opt-in diagnostic FP64).")
        public String parityMode = "vanilla-exact";

        @Setting("require-accelerator")
        @Comment("Strict anti-regression gate: fail closed instead of silently falling back to stock CPU when an accelerator declines or is absent.")
        public boolean requireAccelerator = false;

        @Setting("wave-max-size")
        @Comment("Maximum chunks coalesced into a single BIOMES/TERRAIN accelerator wave (1..64; ADR-004 target 16..32).")
        public int waveMaxSize = 24;

        @Setting("wave-flush-deadline-ms")
        @Comment("Maximum wait in milliseconds before flushing a partial accelerator wave (1..10; ADR-004 target 1..2).")
        public int waveFlushDeadlineMs = 2;

        @Setting("auto-pace-generation-workers")
        @Comment("Coordinates Moonrise generation worker count with GoldLeaf's hardware-envelope curve (ADR-003/ADR-004).")
        public boolean autoPaceGenerationWorkers = true;

        @Setting("smt-headroom-pacing")
        @Comment("Opt-in: caps auto-paced Moonrise generation workers to leave physical-core headroom for Folia region tick threads on SMT hosts (default false).")
        public boolean smtHeadroomPacing = false;

        @Setting("apply-pool-threads")
        @Comment("Bounded CPU worker count for parallel GPU wave hostApply writeback (0 = auto max(2, min(8, cores/(4*gpus))), range 0..64).")
        public int applyPoolThreads = 0;

        @Setting("native-cpu-spillover-threads")
        @Comment("Dedicated shared Tier-1 Native CPU spillover thread pool size for GPU-declined and sparse hybrid waves (0 = auto hardware-envelope paced via WorldgenWorkerPacer, range 0..64; goldleaf-ADR-029, goldleaf-ADR-053).")
        public int nativeCpuSpilloverThreads = 0;

        @Setting("gpu-surface-enabled")
        @Comment("Opt-in fused GPU 4-bit TERRAIN+SURFACE stratification (auto-active in parity-mode 'fast'; disabled by default in 'vanilla-exact' to preserve vanilla SurfaceRules).")
        public boolean gpuSurfaceEnabled = false;

        @Setting("hilbert-ore-veins")
        @Comment("Opt-in O(size) 3D Hilbert-curve ore-vein placer replacing vanilla multi-sphere ore rasterization with contiguous veiny blobs (default false to preserve vanilla-exact ore geometry).")
        public boolean hilbertOreVeins = false;

        @Setting("gpu-light-enabled")
        @Comment("Opt-in vanilla-exact OpenCL GPU Sky+Block lighting offload (default false on single-GPU servers to avoid OpenCL driver contention with concurrent TERRAIN waves).")
        public boolean gpuLightEnabled = false;

        @Setting("gpu-carver-mask")
        @Comment("Vanilla-exact OpenCL GPU CaveWorldCarver + CanyonWorldCarver 9x9 mask generation (eliminates CPU CARVER_MASK and mask PCIe upload; default true).")
        public boolean gpuCarverMask = true;

        @Setting("macro-noise-octaves")
        @Comment("Opt-in Macro-13 BlendedNoise octave pruning (>98% terrain energy, 97.5%+ same-coordinate parity, ~2.5x faster GPU terrain density; default false).")
        public boolean macroNoiseOctaves = false;

        @Setting("gpu-in-vram-features")
        @Comment("Opt-in in-VRAM GPU Pass 4 features (3D Hilbert ores, FreezeTopLayer snow/ice, springs, and intra-chunk ground-cover vegetation; default false).")
        public boolean gpuInVramFeatures = false;

        @Setting("native-cpu-enabled")
        @Comment("Enables Tier 1 native C11/SIMD CPU worldgen backend when bundled Vanilla library passes ABI check (default true; goldleaf-ADR-029).")
        public boolean nativeCpuEnabled = true;

        @Setting("gpu-min-wave-size")
        @Comment("Minimum chunk wave size on discrete GPUs before routing to Tier 2 GPU; smaller sparse waves execute inline on Tier 1 Native CPU (>= 1, default 4; goldleaf-ADR-029).")
        public int gpuMinWaveSize = 4;

        @Setting("igpu-min-wave-size")
        @Comment("Minimum chunk wave size on unified-memory integrated GPUs before routing to Tier 2 iGPU (>= 1, default 2; goldleaf-ADR-029).")
        public int igpuMinWaveSize = 2;

        @Setting("hybrid-cpu-spillover")
        @Comment("Opt-in: allows idle CPU workers to drain overflow worldgen waves in native SIMD when Tier 2 GPU is saturated (default false until profiled; goldleaf-ADR-029).")
        public boolean hybridCpuSpillover = false;

        @Setting("native-cpu-aot-compile")
        @Comment("Opt-in: enables background AOT C11/SIMD compilation for custom datapack NoiseRouters via host toolchain (default false; goldleaf-ADR-029).")
        public boolean nativeCpuAotCompile = false;

        @Setting("native-cpu-aot-timeout-sec")
        @Comment("Per-module subprocess timeout in seconds for opt-in datapack native CPU AOT compilation ([5, 120], default 30; goldleaf-ADR-029).")
        public int nativeCpuAotTimeoutSec = 30;

        @Setting("native-cpu-aot-max-mem-mb")
        @Comment("Subprocess virtual memory ceiling in MiB for opt-in datapack native CPU AOT compilation ([128, 2048], default 512; goldleaf-ADR-029).")
        public int nativeCpuAotMaxMemMb = 512;

        @Setting("native-cpu-aot-max-loaded-libs")
        @Comment("Maximum concurrently loaded datapack AOT native libraries before deterministic LRU Arena eviction ([1, 32], default 8; goldleaf-ADR-029, S-002).")
        public int nativeCpuAotMaxLoadedLibs = 8;

        @Setting("secure-seed")
        @Comment("Opt-in 1024-bit cryptographic secure-seed protection against seedcrackers (default disabled; immutable per world; ADR-018).")
        public SecureSeed secureSeed = new SecureSeed();

        @Setting("directional-chunk-priority")
        @Comment("Velocity and facing-direction elliptical focal chunk prioritization for RegionizedPlayerChunkLoader (ADR-020).")
        public DirectionalChunkPriority directionalChunkPriority = new DirectionalChunkPriority();
    }

    @ConfigSerializable
    public static final class DirectionalChunkPriority {

        @Setting("enabled")
        @Comment("Prioritizes chunks ahead of player facing direction and movement velocity without changing the radial view-distance footprint (default true; ADR-020).")
        public boolean enabled = true;

        @Setting("look-bias")
        @Comment("Base elliptical eccentricity along player facing yaw when standing or walking slowly (0.0..0.85, default 0.45).")
        public double lookBias = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_LOOK_BIAS;

        @Setting("velocity-bias")
        @Comment("Maximum elliptical eccentricity blended toward player horizontal movement velocity during high-speed travel (0.0..0.90, default 0.75).")
        public double velocityBias = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_VELOCITY_BIAS;

        @Setting("inner-radial-radius")
        @Comment("Inner isotropic safety ring radius in chunks around the player that always loads first (0..8, default 2).")
        public int innerRadialRadius = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_INNER_RADIAL_RADIUS;

        @Setting("yaw-reprioritize-degrees")
        @Comment("Minimum yaw rotation in degrees before re-sorting non-empty queues while stationary in the same chunk (5.0..180.0, default 25.0).")
        public double yawReprioritizeDegrees = ca.spottedleaf.moonrise.spi.PlayerChunkPrioritySpi.DEFAULT_YAW_REPRIORITIZE_DEGREES;
    }

    @ConfigSerializable
    public static final class SecureSeed {

        @Setting("enabled")
        @Comment("Enables 1024-bit SHA-512 domain-separated secure seed derivation across structures, features, slime chunks, End spikes, biomeZoomSeed, and terrain/bedrock noise (default false; immutable per world; ADR-018).")
        public boolean enabled = false;

        @Setting("allow-unsafe-migration")
        @Comment("Dangerous override: allows booting an existing world when worldgen.secure-seed.enabled disagrees with the world's persisted secure-seed mode (may cause chunk-border discontinuities; default false; S-004).")
        public boolean allowUnsafeMigration = false;
    }

    @ConfigSerializable
    public static final class Security {

        @Setting("disable-chat-signing")
        @Comment("Opt-in disables cryptographic player chat signing enforcement and strips client chat signatures (default false; ADR-018).")
        public boolean disableChatSigning = false;
    }

    @ConfigSerializable
    public static final class Compute {

        @Setting("enabled")
        @Comment("Exposes ComputeService for built-in audited kernels and allowlisted plugin compute offload.")
        public boolean enabled = true;

        @Setting("allow-custom-opencl")
        @Comment("Allows plugins listed in custom-kernel-allowlist to submit custom OpenCL C99 kernels (default false).")
        public boolean allowCustomOpenCl = false;

        @Setting("custom-kernel-allowlist")
        @Comment("Explicit owner/plugin IDs permitted to register custom OpenCL C99 kernels when allow-custom-opencl is true.")
        public java.util.List<String> customKernelAllowlist = new java.util.ArrayList<>();

        @Setting("max-vram-bytes-per-owner")
        @Comment("Maximum reserved compute VRAM (input + output + persistent state) per owning plugin in bytes (default 64 MiB).")
        public long maxVramBytesPerOwner = 64L * 1024L * 1024L;

        @Setting("max-total-vram-bytes")
        @Comment("Maximum total reserved compute VRAM across all owners in bytes (default 256 MiB).")
        public long maxTotalVramBytes = 256L * 1024L * 1024L;

        @Setting("max-gpu-budget-ms-per-tick")
        @Comment("Per-tick compute budget in milliseconds before PacedSession automatically steps down cadence (1..40).")
        public int maxGpuBudgetMsPerTick = 6;

        @Setting("worker-threads")
        @Comment("Dedicated off-tick worker threads for ComputeService dispatch (1..16).")
        public int workerThreads = 2;

        @Setting("arbiter")
        @Comment("Unified steady-state GPU/CPU workload arbiter and idle headroom lending (goldleaf-ADR-027).")
        public Arbiter arbiter = new Arbiter();

        @ConfigSerializable
        public static final class Arbiter {

            @Setting("enabled")
            @Comment("Enables unified GPU/CPU priority arbitration and idle-worldgen headroom lending (default true).")
            public boolean enabled = true;

            @Setting("worldgen-quiet-window-ms")
            @Comment("Milliseconds of worldgen quiescence before P2 steady-state GPU offload or pacer lending activates (>= 50, default 250).")
            public int worldgenQuietWindowMs = 250;

            @Setting("steady-state-max-vram-share-pct")
            @Comment("Maximum percentage of shared compute VRAM budget usable by steady-state P2/P3 workloads ([10, 90], default 60).")
            public int steadyStateMaxVramSharePct = 60;

            @Setting("p2-max-dispatch-ms")
            @Comment("Maximum per-micro-batch GPU dispatch target in milliseconds for P2 steady-state waves ([1, 10], default 2).")
            public int p2MaxDispatchMs = 2;

            @Setting("pacer-max-lend-pct")
            @Comment("Maximum percentage of idle CHUNK_GEN_DISPATCH pacer budget lent to OFF_TICK_LCA_IO and PACKET_FLUSH ([0, 80], default 50).")
            public int pacerMaxLendPct = 50;

            @Setting("autosave-lca-pack-enabled")
            @Comment("Enables batched GPU .lca `.lca` autosave & background compaction packing on GPU-capable hosts (default true; zero-overhead no-op on CPU-only hosts).")
            public boolean autosaveLcaPackEnabled = true;

            @Setting("autosave-lca-pack-min-sections")
            @Comment("Minimum dirty sections per flush required before GPU .lca packing activates (>= 1, default 16).")
            public int autosaveLcaPackMinSections = 16;

            @Setting("autosave-lca-pack-direct-slab")
            @Comment("Routes both GPU and CPU `.lca` packers directly into GoldLeafActivePinnedArena.ActiveSlab with zero heap LcaBlockSection copy (goldleaf-ADR-031).")
            public boolean autosaveLcaPackDirectSlab = true;

            @Setting("autosave-lca-pack-coalesce-disk-saves")
            @Comment("Enables cross-chunk disk-save coalescing (<= 64 sections / <= 2 ms deadline) in AutosaveLcaPackCoordinator; auto-bypassed on CPU-only hosts (goldleaf-ADR-031).")
            public boolean autosaveLcaPackCoalesceDiskSaves = true;

            @Setting("wire-unpack-gpu-enabled")
            @Comment("Opt-in GPU batch wire unpack kernel (goldleaf:lca_unpack_wire_batch) under P2_STEADY_STATE_IO_NET (default false until Gate 10 passes; goldleaf-ADR-031).")
            public boolean wireUnpackGpuEnabled = false;

            @Setting("wire-unpack-min-sections")
            @Comment("Minimum queued sections to dispatch clean wire unpack onto a discrete GPU (>= 1, default 32; goldleaf-ADR-031).")
            public int wireUnpackMinSections = 32;

            @Setting("wire-unpack-igpu-min-sections")
            @Comment("Minimum queued sections for host-staged wire unpack on unified-memory iGPUs/APUs (>= 1, default 8; goldleaf-ADR-031).")
            public int wireUnpackIgpuMinSections = 8;

            @Setting("anti-xray-enabled")
            @Comment("Opt-in batched GPU off-tick Anti-Xray obfuscation (Gate 10 measured 1.96x standalone vs C11 AVX2; 15.11x when fused with MC 26.3 wire packing in GpuChunkWirePipeline).")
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
            @Comment("Enables coalesced GPU raycasting for spatially disjoint same-tick mass explosions (default false until Gate 10 proof).")
            public boolean massExplosionEnabled = false;

            @Setting("mass-explosion-min-batch")
            @Comment("Minimum spatially disjoint same-tick explosions required before GPU raycasting activates (>= 1, default 4).")
            public int massExplosionMinBatch = 4;

            @Setting("tracker-broadphase-enabled")
            @Comment("Enables crowded-hub GPU entity-tracker broad-phase sweeps (default true; Gate 10 verified 46.22x at >= 10,000 pairs; goldleaf-ADR-027).")
            public boolean trackerBroadphaseEnabled = true;

            @Setting("tracker-broadphase-min-pairs")
            @Comment("Minimum entity-player pairs per region before GPU broad-phase activates (>= 1, default 10000).")
            public int trackerBroadphaseMinPairs = 10000;
        }
    }

    @ConfigSerializable
    public static final class Entities {

        @Setting("gpu-acceleration")
        @Comment("Offloads exact entity pushing, despawn distance, and mob AI checks to your GPU (or native CPU SIMD if no GPU is present). 100% vanilla behavior and farm-safe (default false).")
        public boolean gpuAcceleration = false;

        @Setting("fast-pathfinding")
        @Comment("Uses a lightweight built-in neural pathfinder with automatic vanilla A* fallback when mobs get stuck. Near-vanilla; cuts pathfinding CPU heavily. Options: 'off', 'under-load', 'always' (default 'off').")
        public String fastPathfinding = "off";

        @Setting("protect-mob-farms")
        @Comment("Keeps villagers in farms/trading halls, bartering piglins, fleeing hoglins, and mobs in minecarts/boats on exact vanilla AI and pathfinding (default true).")
        public boolean protectMobFarms = true;

        @Setting("throttle-distant-ai-under-load")
        @Comment("Slows AI tick rate for distant, non-farm mobs only when a region falls behind (MSPT > throttle-enter-mspt). Never throttles mobs when TPS is healthy (default false).")
        public boolean throttleDistantAiUnderLoad = false;

        @Setting("cache-unreachable-villager-pois")
        @Comment("Prevents crowds of villagers from repeatedly pathfinding to the same unreachable bed or workstation. 100% farm-safe; bypasses beds/workstations within 6 blocks (default true).")
        public boolean cacheUnreachableVillagerPois = true;

        @Setting("voxel-arena-enabled")
        @Comment("Opt-in persistent off-heap C11 2 KiB per-section voxel tile arena driving whole WalkNodeEvaluator A* pathfinding and batched K5 air/fluid/collision pre-checks (default false; goldleaf-ADR-039).")
        public boolean voxelArenaEnabled = false;

        @Setting("voxel-arena-max-mib")
        @Comment("Hard off-heap memory cap in MiB for the persistent C11 voxel tile arena ([8, 512], default 64; goldleaf-ADR-039, S-002).")
        public int voxelArenaMaxMib = 64;

        @Setting("cpu-brain-bitmask-gate")
        @Comment("Enables lossless pure-CPU Brain bitmask precondition gating and allocation-free running-behavior iteration without requiring GPU acceleration (default true; goldleaf-ADR-038).")
        public boolean cpuBrainBitmaskGate = true;

        @Setting("cpu-goal-selector-bitmask-gate")
        @Comment("Enables lossless pure-CPU GoalSelector 4-slot locked-flag array and exact-class vanilla goal bitmask pre-filtering (default true; goldleaf-ADR-038).")
        public boolean cpuGoalSelectorBitmaskGate = true;

        @Setting("chunk-epoch-path-type-cache")
        @Comment("Enables section-epoch-fenced 4-bit packed PathType caching and zero-allocation WalkNodeEvaluator bounding-box scans (default true; goldleaf-ADR-038).")
        public boolean chunkEpochPathTypeCache = true;

        @Setting("stationary-floor-collision-guard")
        @Comment("Enables bit-exact section-epoch-fenced full-cube floor collision short-circuiting for stationary grounded entities in Entity#collide (default true; goldleaf-ADR-038).")
        public boolean stationaryFloorCollisionGuard = true;

        @Setting("confined-mob-epoch-folding")
        @Comment("ADR-131 Regime 2 zero-alloc, farm-safe confined-mob epoch folding with 0-tick fail-open wakeup on block, entity, damage, or interaction events (default true; goldleaf-ADR-038).")
        public boolean confinedMobEpochFolding = true;

        @Setting("confined-mob-quiet-window-ticks")
        @Comment("Consecutive quiet ticks required before an eligible confined vanilla mob folds (>= 1, default 40; goldleaf-ADR-038).")
        public int confinedMobQuietWindowTicks = 40;

        @Setting("confined-mob-max-folded-ticks")
        @Comment("Maximum ticks a folded confined mob may remain folded before a mandatory full audit tick (>= 1, default 200; goldleaf-ADR-038).")
        public int confinedMobMaxFoldedTicks = 200;

        @Setting("tickless-entity-scheduling")
        @Comment("Enables per-region NO_HZ tickless entity scheduling (Hashed Hierarchical Timer Wheel + Section-Epoch Waitqueue with 0-tick same-tick wakeups and lossless catch-up; default true; goldleaf-ADR-049).")
        public boolean ticklessEntityScheduling = true;

        @Setting("tickless-quiet-window-ticks")
        @Comment("Consecutive quiet ticks required before an eligible confined vanilla mob leaves entityTickList (>= 1, default 40; goldleaf-ADR-049).")
        public int ticklessQuietWindowTicks = 40;

        @Setting("tickless-max-sleep-ticks")
        @Comment("Maximum ticks a dormant entity may sleep before a mandatory audit wakeup ([1, 16383], default 200; goldleaf-ADR-049).")
        public int ticklessMaxSleepTicks = 200;

        @Setting("tickless-villager-sleep-enabled")
        @Comment("Allows eligible confined vanilla Villagers with no hostile threat or decaying side-effect Brain memories to enter tickless sleep capped at dayTime schedule boundaries (default true; goldleaf-ADR-049, goldleaf-ADR-008).")
        public boolean ticklessVillagerSleepEnabled = true;

        @Setting("tickless-non-mob-sleep-enabled")
        @Comment("Allows quiescent resting ItemEntity, ExperienceOrb, and stationary unmounted Boat/Minecart entities on verified solid floors to sleep on TicklessEntityScheduler with lossless wake and catch-up (default true; goldleaf-ADR-049).")
        public boolean ticklessNonMobSleepEnabled = true;

        @Setting("tickless-non-mob-quiet-window-ticks")
        @Comment("Consecutive stationary grounded ticks before a resting non-Mob entity enters tickless dormancy (>= 1, default 20; goldleaf-ADR-049).")
        public int ticklessNonMobQuietWindowTicks = 20;

        @Setting("parallel-mob-engine-enabled")
        @Comment("Opt-in Hybrid C11 Slab Parallel Mob Engine for bulk !isFarmExempt ground mobs reading RAII-pinned live .lca FLAT_BITPACK slabs (default false; goldleaf-ADR-041).")
        public boolean parallelMobEngineEnabled = false;

        @Setting("parallel-mob-engine-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to engage the parallel C11 mob engine ([5.0, 200.0], default 35.0; goldleaf-ADR-041).")
        public double parallelMobEngineEnterMspt = 35.0D;

        @Setting("parallel-mob-engine-exit-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) to disengage the parallel C11 mob engine ([1.0, enter-mspt], default 25.0; goldleaf-ADR-041).")
        public double parallelMobEngineExitMspt = 25.0D;

        @Setting("parallel-mob-engine-min-mobs")
        @Comment("Minimum eligible !isFarmExempt ground mobs in a region before dispatching parallel C11 workers ([16, 16384], default 128; goldleaf-ADR-041).")
        public int parallelMobEngineMinMobs = 128;

        @Setting("parallel-mob-engine-max-workers")
        @Comment("Maximum idle-core worker slices for the parallel C11 mob engine (0 = auto-scale to idle tick threads up to 16, [0, 32], default 0; goldleaf-ADR-041).")
        public int parallelMobEngineMaxWorkers = 0;

        @Setting("parallel-entity-sensors-enabled")
        @Comment("Phase-Split Read-Only parallel pre-pass for vanilla Brain sensors (NearestLivingEntitySensor, PlayerSensor, SecondaryPoiSensor) borrowing idle tick threads when region MSPT crosses fan-out hysteresis (default true; goldleaf-ADR-039, goldleaf-ADR-041).")
        public boolean parallelEntitySensorsEnabled = true;

        @Setting("parallel-entity-sensors-min-mobs")
        @Comment("Minimum Brain-driven mobs with due sensors in a region tick before fanning out read-only sensor scans ([4, 4096], default 16; goldleaf-ADR-041).")
        public int parallelEntitySensorsMinMobs = 16;

        @Setting("parallel-pathfinding-enabled")
        @Comment("Phase-Split Read-Only parallel C11 GlSparseVoxelGrid A* pre-pass for standard GroundPathNavigation delayed recomputations and active target pursuits, committing 1-tick paths after EntityPathfindEvent on TickThread (default true; goldleaf-ADR-039, goldleaf-ADR-041).")
        public boolean parallelPathfindingEnabled = true;

        @Setting("parallel-pathfinding-min-mobs")
        @Comment("Minimum eligible GroundPathNavigation requests in a region tick before fanning out C11 parallel pathfinding ([2, 4096], default 8; goldleaf-ADR-041).")
        public int parallelPathfindingMinMobs = 8;

        @Setting("parallel-pathfinding-max-nodes")
        @Comment("Maximum A* node expansions per mob in the parallel C11 pathfinding pre-pass ([32, 2048], default 256; goldleaf-ADR-041).")
        public int parallelPathfindingMaxNodes = 256;

        @Setting("travel-spawn-damping-enabled")
        @Comment("Pressure-gated fast-travel spawn damping: when region 5s rolling MSPT >= enter-mspt OR region loaded entities >= enter-entities, suppresses transient natural mob spawns in chunks where every non-spectator player within 128 blocks is sustained fast-traveling; 0% effect on healthy 20 TPS regions and around any stationary/walking/AFK player (default true; goldleaf-ADR-008).")
        public boolean travelSpawnDampingEnabled = true;

        @Setting("travel-spawn-damping-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) above which travel spawn damping engages ([0.0, 200.0], default 30.0; 0.0 = always active when enabled; goldleaf-ADR-008).")
        public double travelSpawnDampingEnterMspt = 30.0D;

        @Setting("travel-spawn-damping-enter-entities")
        @Comment("Region loaded entity count threshold above which travel spawn damping engages ([0, 100000], default 400; 0 = disable entity-count trigger; goldleaf-ADR-008).")
        public int travelSpawnDampingEnterEntities = 400;

        @Setting("travel-spawn-damping-speed-bps")
        @Comment("Horizontal speed EMA threshold (blocks/second) classifying a player as fast-traveling ([2.0, 100.0], default 7.0; walking is ~4.3, sprinting ~5.6, elytra 20-33).")
        public double travelSpawnDampingSpeedBps = 7.0D;

        @Setting("travel-spawn-damping-sustain-ticks")
        @Comment("Consecutive fast-travel ticks required before travel spawn damping engages for a player ([1, 400], default 20 = 1.0 s).")
        public int travelSpawnDampingSustainTicks = 20;

        @Setting("travel-spawn-damping-animals")
        @Comment("When true, also damps persistent CREATURE animal spawns around sustained fast-traveling players (default false: only damps transient monsters/ambient).")
        public boolean travelSpawnDampingAnimals = false;

        @Setting("region-spawn-rate-limit-enabled")
        @Comment("MSPT-gated short-term per-region natural mob spawn rate limiter smoothing burst spawns when region 5s rolling MSPT >= enter-mspt; 0% effect on healthy regions (default true; goldleaf-ADR-008, goldleaf-ADR-033).")
        public boolean regionSpawnRateLimitEnabled = true;

        @Setting("region-spawn-rate-limit-enter-mspt")
        @Comment("Region rolling 5s MSPT threshold (ms) above which the short-term natural spawn rate limiter engages ([5.0, 200.0], default 30.0).")
        public double regionSpawnRateLimitEnterMspt = 30.0D;

        @Setting("region-spawn-rate-limit-max-per-tick")
        @Comment("Maximum natural mob spawns committed per region tick when above enter-mspt ([1, 1024], default 16).")
        public int regionSpawnRateLimitMaxPerTick = 16;

        @Setting("region-spawn-rate-limit-max-per-second")
        @Comment("Maximum natural mob spawns committed per 20-tick rolling window per region when above enter-mspt ([1, 4096], default 64).")
        public int regionSpawnRateLimitMaxPerSecond = 64;

        @Setting("advanced")
        @Comment("Optional power-user tuning for entity acceleration, fast pathfinding, and overload throttling.")
        public Advanced advanced = new Advanced();

        @ConfigSerializable
        public static final class Advanced {

            @Setting("backend")
            @Comment("Compute backend for entity acceleration: 'auto' (GPU with native CPU fallback), 'gpu', or 'cpu' (default 'auto').")
            public String backend = "auto";

            @Setting("min-entities")
            @Comment("Minimum active entities in a region before entity acceleration dispatches (>= 1, default 256).")
            public int minEntities = 256;

            @Setting("max-entities-per-region")
            @Comment("Maximum accelerated entity slots per region ([256, 65536], default 16384).")
            public int maxEntitiesPerRegion = 16384;

            @Setting("fast-path-enter-mspt")
            @Comment("Region MSPT threshold to activate fast pathfinding when fast-pathfinding is 'under-load' ([1.0, 200.0], default 35.0).")
            public double fastPathEnterMspt = 35.0D;

            @Setting("fast-path-exit-mspt")
            @Comment("Region MSPT threshold to return to vanilla pathfinding after load subsides (< fast-path-enter-mspt, [0.5, 199.0], default 30.0).")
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
            @Comment("Dense INT8 K4 MLP backend ('auto', 'npu', 'vnni', 'cpu', 'gpu', 'vulkan', 'java'; default 'auto').")
            public String k4Backend = "auto";

            @Setting("throttle-enter-mspt")
            @Comment("Region MSPT threshold to start throttling distant non-farm mob AI ([1.0, 200.0], default 42.0).")
            public double throttleEnterMspt = 42.0D;

            @Setting("throttle-exit-mspt")
            @Comment("Region MSPT threshold to stop throttling distant mob AI (< throttle-enter-mspt, [0.5, 199.0], default 36.0).")
            public double throttleExitMspt = 36.0D;

            @Setting("throttle-emergency-mspt")
            @Comment("Region MSPT emergency threshold allowing close-range non-farm throttling (>= throttle-enter-mspt, [2.0, 250.0], default 48.0).")
            public double throttleEmergencyMspt = 48.0D;

            @Setting("throttle-start-distance")
            @Comment("Minimum distance in blocks from the nearest player before a non-farm mob can be throttled ([0, 128], default 16).")
            public int throttleStartDistance = 16;

            @Setting("throttle-max-interval")
            @Comment("Maximum AI tick interval for distant non-farm mobs under load ([2, 20], default 8).")
            public int throttleMaxInterval = 8;

            @Setting("unreachable-poi-cache-ttl-ticks")
            @Comment("How long (in ticks) to remember an unreachable distant villager bed/workstation ([20, 400], default 80 = 4s).")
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

            config.validate();

            if (useSeparateShardingFile && shardingLoader != null) {
                final CommentedConfigurationNode shardingOut = shardingLoader.createNode();
                shardingOut.set(Sharding.class, config.sharding);
                shardingOut.removeChild("enabled");
                shardingLoader.save(shardingOut);
            }

            final CommentedConfigurationNode outRoot = loader.createNode();
            outRoot.set(GoldLeafConfig.class, config);

            for (final java.util.List<String> explicitPath : explicitPaths) {
                if (useSeparateShardingFile && isInlineNonEnabledShardingPath(explicitPath)) {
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
