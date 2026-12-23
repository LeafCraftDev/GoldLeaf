package io.papermc.paper.spi;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.jspecify.annotations.Nullable;

/**
 * Tick-scoped per-chunk viewer snapshot cache owned explicitly by {@code RegionizedWorldData}
 * ({@code goldleaf-ADR-009} §1.1, {@code goldleaf-ADR-039}).
 *
 * <p>Eliminates redundant per-entity evaluations of {@code ChunkMap.isChunkTracked}
 * ({@code LongOpenHashSet.contains}), {@code TickThread.isTickThreadFor},
 * {@code getSendViewDistance}, and {@code CraftPlayer.canSee} when many entities share a chunk
 * during {@code ChunkMap.newTrackerTick()}. Also computes a viewer AABB and minimum view distance
 * enabling an {@code O(1)} unchanged-crowd visibility skip.</p>
 *
 * <p>Lifecycle confinement ({@code S-002}, {@code F-001}..{@code F-003}): owned exclusively by a
 * single Folia region on its {@code TickThread}. {@link #clear()} must be called in
 * {@code ChunkMap.newTrackerTick()}'s {@code finally} block so zero {@link ServerPlayer} or
 * {@link ServerPlayerConnection} references survive past the tracker tick, and
 * {@link #resetForPool()} must be called from {@code RegionizedWorldData.resetForPool()}.</p>
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-039
 * @trace S-001, S-002, S-003, F-001
 */
public final class TrackerChunkViewerCache {

    /** Viewer is null, a shard replica, or has a null connection — skipped by {@code updatePlayer}. */
    public static final byte FLAG_SKIP = 0;

    /** Viewer failed {@code isChunkTracked} or {@code TickThread.isTickThreadFor} — force hide. */
    public static final byte FLAG_FORCE_HIDE = 1;

    /** Viewer passed chunk-sent and tick-thread guards and is eligible for distance/vanish checks. */
    public static final byte FLAG_ELIGIBLE = 2;

    /** Bitmask combined with {@link #FLAG_ELIGIBLE}: viewer has non-empty vanish overrides. */
    public static final byte FLAG_HAS_INVERTED_VIS = 4;

    /** Bitmask combined with {@link #FLAG_ELIGIBLE}: viewer is in spectator mode. */
    public static final byte FLAG_SPECTATOR = 8;

    // O(P) 2D spatial cell index (32x32-block cells) for O(local_cells) tracker scans (ADR-051, S-001, S-002).
    public static final int SPATIAL_CELL_SHIFT = 5;
    public static final int SPATIAL_CELL_SIZE = 1 << SPATIAL_CELL_SHIFT;

    private static final int INITIAL_POOL_CAPACITY = 16;
    private static final int MAX_RETAINED_SNAPSHOTS = 512;
    private static final int MAX_RETAINED_VIEWER_ARRAY = 2048;
    private static final int INITIAL_PLAYER_TABLE_CAP = 64;
    private static final int MAX_TRACKER_PLAYER_SLOT = 8192;
    private static final int MAX_SPATIAL_CELLS = 256;
    private static final int MIN_SPATIAL_GRID_PLAYERS = 16;

    /**
     * Reusable flat primitive snapshot of all {@code VIEW_DISTANCE} players observing a single
     * chunk during the current {@code newTrackerTick()}.
     */
    public static final class ChunkViewerSnapshot {
        public int count;
        public int eligibleCount;
        public int minViewDistBlocks;
        public boolean allSimpleVisible;
        public double minX;
        public double maxX;
        public double minY;
        public double maxY;
        public double minZ;
        public double maxZ;
        public double[] x = new double[16];
        public double[] y = new double[16];
        public double[] z = new double[16];
        public int[] viewDistBlocks = new int[16];
        public int[] viewerSlots = new int[16];
        public byte[] flags = new byte[16];
        public @Nullable ServerPlayer[] players = new ServerPlayer[16];
        public @Nullable ServerPlayerConnection[] connections = new ServerPlayerConnection[16];

        void ensureCapacity(final int needed) {
            if (needed > this.x.length) {
                final int next = Math.max(needed, this.x.length << 1);
                this.x = new double[next];
                this.y = new double[next];
                this.z = new double[next];
                this.viewDistBlocks = new int[next];
                this.viewerSlots = new int[next];
                this.flags = new byte[next];
                this.players = new ServerPlayer[next];
                this.connections = new ServerPlayerConnection[next];
            }
        }

        void beginBuild(final int playerCount) {
            this.ensureCapacity(playerCount);
            this.count = playerCount;
            this.eligibleCount = 0;
            this.minViewDistBlocks = Integer.MAX_VALUE;
            this.allSimpleVisible = true;
            this.minX = Double.POSITIVE_INFINITY;
            this.maxX = Double.NEGATIVE_INFINITY;
            this.minY = Double.POSITIVE_INFINITY;
            this.maxY = Double.NEGATIVE_INFINITY;
            this.minZ = Double.POSITIVE_INFINITY;
            this.maxZ = Double.NEGATIVE_INFINITY;
        }

        /**
         * Records a single viewer slot into this snapshot and updates the viewer AABB and
         * {@link #allSimpleVisible} invariant.
         *
         * @param idx                viewer slot index within the chunk player array
         * @param player             viewer player reference, or {@code null} when skipped
         * @param connection         viewer connection reference, or {@code null} when skipped
         * @param flag               viewer classification bitmask
         * @param px                 viewer X coordinate
         * @param py                 viewer Y coordinate
         * @param pz                 viewer Z coordinate
         * @param viewDistanceBlocks viewer send view distance in blocks
         */
        public void recordViewer(
            final int idx,
            final @Nullable ServerPlayer player,
            final @Nullable ServerPlayerConnection connection,
            final byte flag,
            final double px,
            final double py,
            final double pz,
            final int viewDistanceBlocks
        ) {
            this.players[idx] = player;
            this.connections[idx] = connection;
            this.viewerSlots[idx] = player != null ? player.goldleaf$trackerDenseSlot : -1;
            this.flags[idx] = flag;
            if (flag == FLAG_SKIP) {
                return;
            }
            if ((flag & FLAG_ELIGIBLE) == 0) {
                this.allSimpleVisible = false;
                return;
            }
            if ((flag & (FLAG_HAS_INVERTED_VIS | FLAG_SPECTATOR)) != 0) {
                this.allSimpleVisible = false;
            }
            this.x[idx] = px;
            this.y[idx] = py;
            this.z[idx] = pz;
            this.viewDistBlocks[idx] = viewDistanceBlocks;
            if (viewDistanceBlocks < this.minViewDistBlocks) {
                this.minViewDistBlocks = viewDistanceBlocks;
            }
            if (px < this.minX) {
                this.minX = px;
            }
            if (px > this.maxX) {
                this.maxX = px;
            }
            if (py < this.minY) {
                this.minY = py;
            }
            if (py > this.maxY) {
                this.maxY = py;
            }
            if (pz < this.minZ) {
                this.minZ = pz;
            }
            if (pz > this.maxZ) {
                this.maxZ = pz;
            }
            this.eligibleCount++;
        }

        void finishBuild() {
            if (this.eligibleCount == 0) {
                this.minViewDistBlocks = 0;
                this.minX = 0.0d;
                this.maxX = 0.0d;
                this.minY = 0.0d;
                this.maxY = 0.0d;
                this.minZ = 0.0d;
                this.maxZ = 0.0d;
            }
        }

        /**
         * Conservative {@code O(1)} AABB containment test proving that EVERY eligible viewer in
         * this snapshot lies within both horizontal tracking range {@code min(effectiveRange, viewDistBlocks)}
         * and optional Y-axis range {@code rangeYSq} of entity position {@code (ex, ey, ez)}.
         *
         * <p>Returns {@code true} only when the furthest corner of the viewer AABB satisfies the
         * strictest tracking radius; never produces false positives ({@code S-001}).</p>
         *
         * @param ex             entity X coordinate
         * @param ey             entity Y coordinate
         * @param ez             entity Z coordinate
         * @param effectiveRange entity effective horizontal tracking range in blocks
         * @param rangeYSq       squared Y-axis tracking range, or negative when Y range is disabled
         * @return {@code true} if every eligible viewer is provably within range
         */
        public boolean isEntityWithinAllViewersRange(
            final double ex,
            final double ey,
            final double ez,
            final int effectiveRange,
            final double rangeYSq
        ) {
            if (this.eligibleCount == 0) {
                return true;
            }
            final double minRange = Math.min(effectiveRange, this.minViewDistBlocks);
            if (minRange < 0.0d) {
                return false;
            }
            final double dxMin = Math.abs(ex - this.minX);
            final double dxMax = Math.abs(this.maxX - ex);
            final double maxDx = dxMin >= dxMax ? dxMin : dxMax;
            final double dzMin = Math.abs(ez - this.minZ);
            final double dzMax = Math.abs(this.maxZ - ez);
            final double maxDz = dzMin >= dzMax ? dzMin : dzMax;
            if ((maxDx * maxDx + maxDz * maxDz) > (minRange * minRange)) {
                return false;
            }
            if (rangeYSq >= 0.0d) {
                final double dyMin = Math.abs(ey - this.minY);
                final double dyMax = Math.abs(this.maxY - ey);
                final double maxDy = dyMin >= dyMax ? dyMin : dyMax;
                if ((maxDy * maxDy) > rangeYSq) {
                    return false;
                }
            }
            return true;
        }

        void clearRefs() {
            final int n = this.count;
            if (n > 0) {
                Arrays.fill(this.players, 0, n, null);
                Arrays.fill(this.connections, 0, n, null);
            }
            this.count = 0;
            this.eligibleCount = 0;
            this.minViewDistBlocks = 0;
            this.allSimpleVisible = false;
            if (this.x.length > MAX_RETAINED_VIEWER_ARRAY) {
                this.x = new double[16];
                this.y = new double[16];
                this.z = new double[16];
                this.viewDistBlocks = new int[16];
                this.viewerSlots = new int[16];
                this.flags = new byte[16];
                this.players = new ServerPlayer[16];
                this.connections = new ServerPlayerConnection[16];
            }
        }
    }

    /**
     * Testable probe callback used by {@link #getOrBuildWithProbe} to populate a snapshot without
     * requiring a booted {@code MinecraftServer}.
     */
    @FunctionalInterface
    public interface ViewerProbe {
        void inspectViewer(int idx, int chunkX, int chunkZ, ChunkViewerSnapshot out);
    }

    private long mruChunkKey = Long.MIN_VALUE;
    private @Nullable ChunkViewerSnapshot mruSnapshot;
    private final Long2ObjectOpenHashMap<ChunkViewerSnapshot> activeByChunk = new Long2ObjectOpenHashMap<>(64);
    private @Nullable ChunkViewerSnapshot[] pool = new ChunkViewerSnapshot[INITIAL_POOL_CAPACITY];
    private int activeCount;
    private long totalO1Skips;
    private long totalDeltaPatches;
    private long totalFullScans;

    // O(P) per-tick player metadata table indexed by ServerPlayer#goldleaf$trackerDenseSlot (zero object refs, S-002).
    private int playerTableStamp;
    private int[] playerSlotStamp = new int[INITIAL_PLAYER_TABLE_CAP];
    private double[] playerX = new double[INITIAL_PLAYER_TABLE_CAP];
    private double[] playerY = new double[INITIAL_PLAYER_TABLE_CAP];
    private double[] playerZ = new double[INITIAL_PLAYER_TABLE_CAP];
    private int[] playerVdBlocks = new int[INITIAL_PLAYER_TABLE_CAP];
    private byte[] playerBaseFlags = new byte[INITIAL_PLAYER_TABLE_CAP];
    private boolean regionTableActive;
    private boolean regionAllSimpleVisible;
    private int regionTableTotalPlayers;
    private int regionTableEligibleCount;
    private double regionMinX;
    private double regionMaxX;
    private double regionMinY;
    private double regionMaxY;
    private double regionMinZ;
    private double regionMaxZ;
    private int regionMinVdBlocks;

    // O(P) 2D spatial cell index (32x32-block cells) for O(local_cells) tracker scans (ADR-051, S-001, S-002).
    private @Nullable ServerPlayer[] playerBySlot = new ServerPlayer[INITIAL_PLAYER_TABLE_CAP];
    private @Nullable ServerPlayerConnection[] connBySlot = new ServerPlayerConnection[INITIAL_PLAYER_TABLE_CAP];
    private int maxActiveSlot = -1;
    private long[] eligibleSlotBits = new long[2];
    private long[] scratchInRangeBits = new long[2];
    private int eligibleSlotWords;
    private boolean spatialGridActive;
    private int spatialMinCellX;
    private int spatialMaxCellX;
    private int spatialMinCellZ;
    private int spatialMaxCellZ;
    private int spatialGridW;
    private int spatialGridH;
    private int spatialPlayerCount;
    private final int[] spatialCellOffsets = new int[MAX_SPATIAL_CELLS + 1];
    private final int[] spatialCellCursor = new int[MAX_SPATIAL_CELLS];
    private int[] tempEligibleSlots = new int[INITIAL_PLAYER_TABLE_CAP];
    private int[] tempEligibleCellIdx = new int[INITIAL_PLAYER_TABLE_CAP];
    private int[] gridSlots = new int[INITIAL_PLAYER_TABLE_CAP];
    private double[] gridX = new double[INITIAL_PLAYER_TABLE_CAP];
    private double[] gridY = new double[INITIAL_PLAYER_TABLE_CAP];
    private double[] gridZ = new double[INITIAL_PLAYER_TABLE_CAP];
    private int[] gridVdBlocks = new int[INITIAL_PLAYER_TABLE_CAP];
    private @Nullable ServerPlayer[] gridPlayers = new ServerPlayer[INITIAL_PLAYER_TABLE_CAP];
    private @Nullable ServerPlayerConnection[] gridConns = new ServerPlayerConnection[INITIAL_PLAYER_TABLE_CAP];
    private long totalSpatialScans;

    private void ensurePlayerTableCapacity(final int slot) {
        if (slot >= this.playerSlotStamp.length) {
            int newCap = this.playerSlotStamp.length;
            while (newCap <= slot) {
                newCap <<= 1;
            }
            this.playerSlotStamp = Arrays.copyOf(this.playerSlotStamp, newCap);
            this.playerX = Arrays.copyOf(this.playerX, newCap);
            this.playerY = Arrays.copyOf(this.playerY, newCap);
            this.playerZ = Arrays.copyOf(this.playerZ, newCap);
            this.playerVdBlocks = Arrays.copyOf(this.playerVdBlocks, newCap);
            this.playerBaseFlags = Arrays.copyOf(this.playerBaseFlags, newCap);
            this.playerBySlot = Arrays.copyOf(this.playerBySlot, newCap);
            this.connBySlot = Arrays.copyOf(this.connBySlot, newCap);
        }
        final int word = slot >>> 6;
        if (word >= this.eligibleSlotBits.length) {
            int nextWords = this.eligibleSlotBits.length;
            while (nextWords <= word) {
                nextWords <<= 1;
            }
            this.eligibleSlotBits = Arrays.copyOf(this.eligibleSlotBits, nextWords);
            this.scratchInRangeBits = Arrays.copyOf(this.scratchInRangeBits, nextWords);
        }
    }

    private void ensureSpatialGridCapacity(final int needed) {
        if (needed <= this.gridSlots.length) {
            return;
        }
        int newCap = this.gridSlots.length;
        while (newCap < needed) {
            newCap <<= 1;
        }
        this.tempEligibleSlots = Arrays.copyOf(this.tempEligibleSlots, newCap);
        this.tempEligibleCellIdx = Arrays.copyOf(this.tempEligibleCellIdx, newCap);
        this.gridSlots = Arrays.copyOf(this.gridSlots, newCap);
        this.gridX = Arrays.copyOf(this.gridX, newCap);
        this.gridY = Arrays.copyOf(this.gridY, newCap);
        this.gridZ = Arrays.copyOf(this.gridZ, newCap);
        this.gridVdBlocks = Arrays.copyOf(this.gridVdBlocks, newCap);
        this.gridPlayers = Arrays.copyOf(this.gridPlayers, newCap);
        this.gridConns = Arrays.copyOf(this.gridConns, newCap);
    }

    /**
     * Populates the per-tick {@code O(P)} primitive player metadata table and conservative
     * region-wide viewer bounding box once at the start of {@code ChunkMap.newTrackerTick()}.
     * Eliminates repeated {@code O(C * P)} per-chunk calls to {@code isSpectator()},
     * {@code getBukkitEntityRaw()}, {@code getSendViewDistance()}, and coordinates ({@code goldleaf-ADR-051}).
     *
     * @param localPlayers     region-local players active during the current tracker tick
     * @param currentWorldData owning region world data for fast tick-thread checks, or {@code null}
     */
    public void prepareTickPlayerTable(
        final List<ServerPlayer> localPlayers,
        final @Nullable RegionizedWorldData currentWorldData
    ) {
        int nextStamp = this.playerTableStamp + 1;
        if (nextStamp == 0) {
            Arrays.fill(this.playerSlotStamp, 0);
            nextStamp = 1;
        }
        this.playerTableStamp = nextStamp;
        this.regionTableActive = true;
        this.regionAllSimpleVisible = true;
        this.regionTableTotalPlayers = 0;
        this.regionTableEligibleCount = 0;
        this.spatialGridActive = false;
        this.spatialPlayerCount = 0;
        if (this.maxActiveSlot >= 0) {
            final int prevLimit = Math.min(this.maxActiveSlot + 1, this.playerBySlot.length);
            Arrays.fill(this.playerBySlot, 0, prevLimit, null);
            Arrays.fill(this.connBySlot, 0, prevLimit, null);
            if (this.eligibleSlotWords > 0) {
                Arrays.fill(this.eligibleSlotBits, 0, Math.min(this.eligibleSlotWords, this.eligibleSlotBits.length), 0L);
            }
            this.maxActiveSlot = -1;
            this.eligibleSlotWords = 0;
        }
        int localMaxSlot = -1;
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        int minVd = Integer.MAX_VALUE;

        final PlatformHooks hooks = PlatformHooks.get();
        final int localLen = localPlayers.size();
        this.ensureSpatialGridCapacity(localLen);
        int eligibleListIdx = 0;
        for (int i = 0; i < localLen; i++) {
            final ServerPlayer player = localPlayers.get(i);
            if (player == null) {
                continue;
            }
            this.regionTableTotalPlayers++;
            if (player.isShardReplica || player.connection == null) {
                continue;
            }
            final boolean onTickThread = currentWorldData != null
                ? (player.goldleaf$owningWorldData == currentWorldData)
                : TickThread.isTickThreadFor(player);
            if (!onTickThread) {
                this.regionAllSimpleVisible = false;
                continue;
            }
            final int slot = player.goldleaf$getOrAssignTrackerDenseSlot();
            if (slot < 0 || slot >= MAX_TRACKER_PLAYER_SLOT) {
                this.regionAllSimpleVisible = false;
                continue;
            }
            this.ensurePlayerTableCapacity(slot);
            byte flag = FLAG_ELIGIBLE;
            if (player.isSpectator()) {
                flag |= FLAG_SPECTATOR;
            }
            final Object rawBukkit = player.getBukkitEntityRaw();
            if (rawBukkit instanceof CraftPlayer cp && cp.goldleaf$hasInvertedVisibility()) {
                flag |= FLAG_HAS_INVERTED_VIS;
            }
            if (flag != FLAG_ELIGIBLE) {
                this.regionAllSimpleVisible = false;
            }
            final double px = player.getX();
            final double py = player.getY();
            final double pz = player.getZ();
            final int vdBlocks = hooks.getSendViewDistance(player) << 4;
            this.playerSlotStamp[slot] = nextStamp;
            this.playerX[slot] = px;
            this.playerY[slot] = py;
            this.playerZ[slot] = pz;
            this.playerVdBlocks[slot] = vdBlocks;
            this.playerBaseFlags[slot] = flag;
            this.playerBySlot[slot] = player;
            this.connBySlot[slot] = player.connection;
            this.eligibleSlotBits[slot >>> 6] |= (1L << slot);
            if (slot > localMaxSlot) {
                localMaxSlot = slot;
            }
            this.tempEligibleSlots[eligibleListIdx++] = slot;
            this.regionTableEligibleCount++;
            if (px < minX) minX = px;
            if (px > maxX) maxX = px;
            if (py < minY) minY = py;
            if (py > maxY) maxY = py;
            if (pz < minZ) minZ = pz;
            if (pz > maxZ) maxZ = pz;
            if (vdBlocks < minVd) minVd = vdBlocks;
        }
        this.maxActiveSlot = localMaxSlot;
        this.eligibleSlotWords = localMaxSlot >= 0 ? ((localMaxSlot >>> 6) + 1) : 0;
        this.regionMinX = minX;
        this.regionMaxX = maxX;
        this.regionMinY = minY;
        this.regionMaxY = maxY;
        this.regionMinZ = minZ;
        this.regionMaxZ = maxZ;
        this.regionMinVdBlocks = minVd == Integer.MAX_VALUE ? 0 : minVd;

        // O(P) counting sort into 32x32-block spatial cells for simple-visible crowds (ADR-051).
        if (this.regionAllSimpleVisible && eligibleListIdx >= MIN_SPATIAL_GRID_PLAYERS) {
            final int cMinX = Math.floorDiv((int) Math.floor(minX), SPATIAL_CELL_SIZE);
            final int cMaxX = Math.floorDiv((int) Math.floor(maxX), SPATIAL_CELL_SIZE);
            final int cMinZ = Math.floorDiv((int) Math.floor(minZ), SPATIAL_CELL_SIZE);
            final int cMaxZ = Math.floorDiv((int) Math.floor(maxZ), SPATIAL_CELL_SIZE);
            final long wLong = (long) cMaxX - (long) cMinX + 1L;
            final long hLong = (long) cMaxZ - (long) cMinZ + 1L;
            if (wLong > 0L && hLong > 0L && wLong * hLong <= MAX_SPATIAL_CELLS) {
                final int w = (int) wLong;
                final int h = (int) hLong;
                final int cellCount = w * h;
                Arrays.fill(this.spatialCellOffsets, 0, cellCount + 1, 0);
                for (int i = 0; i < eligibleListIdx; i++) {
                    final int slot = this.tempEligibleSlots[i];
                    final int cx = Math.floorDiv((int) Math.floor(this.playerX[slot]), SPATIAL_CELL_SIZE) - cMinX;
                    final int cz = Math.floorDiv((int) Math.floor(this.playerZ[slot]), SPATIAL_CELL_SIZE) - cMinZ;
                    final int cellIdx = cz * w + cx;
                    this.tempEligibleCellIdx[i] = cellIdx;
                    this.spatialCellOffsets[cellIdx + 1]++;
                }
                int sum = 0;
                for (int c = 0; c < cellCount; c++) {
                    sum += this.spatialCellOffsets[c + 1];
                    this.spatialCellOffsets[c + 1] = sum;
                    this.spatialCellCursor[c] = this.spatialCellOffsets[c];
                }
                for (int i = 0; i < eligibleListIdx; i++) {
                    final int slot = this.tempEligibleSlots[i];
                    final int cellIdx = this.tempEligibleCellIdx[i];
                    final int dst = this.spatialCellCursor[cellIdx]++;
                    this.gridSlots[dst] = slot;
                    this.gridX[dst] = this.playerX[slot];
                    this.gridY[dst] = this.playerY[slot];
                    this.gridZ[dst] = this.playerZ[slot];
                    this.gridVdBlocks[dst] = this.playerVdBlocks[slot];
                    this.gridPlayers[dst] = this.playerBySlot[slot];
                    this.gridConns[dst] = this.connBySlot[slot];
                }
                this.spatialMinCellX = cMinX;
                this.spatialMaxCellX = cMaxX;
                this.spatialMinCellZ = cMinZ;
                this.spatialMaxCellZ = cMaxZ;
                this.spatialGridW = w;
                this.spatialGridH = h;
                this.spatialPlayerCount = eligibleListIdx;
                this.spatialGridActive = true;
            }
        }
    }

    public boolean isSpatialGridActive() {
        return this.spatialGridActive;
    }

    public int spatialMinCellX() {
        return this.spatialMinCellX;
    }

    public int spatialMaxCellX() {
        return this.spatialMaxCellX;
    }

    public int spatialMinCellZ() {
        return this.spatialMinCellZ;
    }

    public int spatialMaxCellZ() {
        return this.spatialMaxCellZ;
    }

    public int regionTableTotalPlayers() {
        return this.regionTableTotalPlayers;
    }

    public int regionTableEligibleCount() {
        return this.regionTableEligibleCount;
    }

    public int spatialGridW() {
        return this.spatialGridW;
    }

    public int regionMinVdBlocks() {
        return this.regionMinVdBlocks;
    }

    public int eligibleSlotWords() {
        return this.eligibleSlotWords;
    }

    public int[] spatialCellOffsets() {
        return this.spatialCellOffsets;
    }

    public int[] gridSlots() {
        return this.gridSlots;
    }

    public double[] gridX() {
        return this.gridX;
    }

    public double[] gridY() {
        return this.gridY;
    }

    public double[] gridZ() {
        return this.gridZ;
    }

    public int[] gridVdBlocks() {
        return this.gridVdBlocks;
    }

    public @Nullable ServerPlayer[] gridPlayers() {
        return this.gridPlayers;
    }

    public @Nullable ServerPlayerConnection[] gridConns() {
        return this.gridConns;
    }

    public @Nullable ServerPlayer[] playerBySlot() {
        return this.playerBySlot;
    }

    public @Nullable ServerPlayerConnection[] connBySlot() {
        return this.connBySlot;
    }

    double[] playerXBySlot() {
        return this.playerX;
    }

    double[] playerYBySlot() {
        return this.playerY;
    }

    double[] playerZBySlot() {
        return this.playerZ;
    }

    int[] playerVdBySlot() {
        return this.playerVdBlocks;
    }

    long[] eligibleSlotBits() {
        return this.eligibleSlotBits;
    }

    public long[] acquireZeroedScratchInRangeBits() {
        final int words = this.eligibleSlotWords;
        if (words > 0) {
            Arrays.fill(this.scratchInRangeBits, 0, words, 0L);
        }
        return this.scratchInRangeBits;
    }

    public boolean allSeenBitsInEligibleTable(final long @Nullable [] seenBits, final int seenSize) {
        if (seenSize == 0) {
            return true;
        }
        if (seenBits == null) {
            return false;
        }
        final long[] elig = this.eligibleSlotBits;
        final int eligWords = this.eligibleSlotWords;
        int matched = 0;
        for (int w = 0, len = seenBits.length; w < len; w++) {
            final long bits = seenBits[w];
            if (bits == 0L) {
                continue;
            }
            final long allowed = w < eligWords ? elig[w] : 0L;
            if ((bits & ~allowed) != 0L) {
                return false;
            }
            matched += Long.bitCount(bits);
        }
        return matched == seenSize;
    }

    public void recordSpatialScan() {
        this.totalSpatialScans++;
    }

    public long totalSpatialScans() {
        return this.totalSpatialScans;
    }

    /**
     * Headless test helper populating the conservative region simple bounding box directly.
     *
     * @param totalPlayers     total region player count
     * @param eligibleCount    eligible viewer count
     * @param allSimpleVisible whether every eligible viewer has simple visibility
     * @param minX             minimum viewer X coordinate
     * @param maxX             maximum viewer X coordinate
     * @param minY             minimum viewer Y coordinate
     * @param maxY             maximum viewer Y coordinate
     * @param minZ             minimum viewer Z coordinate
     * @param maxZ             maximum viewer Z coordinate
     * @param minVdBlocks      minimum viewer send view distance in blocks
     */
    public void configureRegionSimpleBoxForTest(
        final int totalPlayers,
        final int eligibleCount,
        final boolean allSimpleVisible,
        final double minX,
        final double maxX,
        final double minY,
        final double maxY,
        final double minZ,
        final double maxZ,
        final int minVdBlocks
    ) {
        this.regionTableActive = true;
        this.regionTableTotalPlayers = totalPlayers;
        this.regionTableEligibleCount = eligibleCount;
        this.regionAllSimpleVisible = allSimpleVisible;
        this.regionMinX = minX;
        this.regionMaxX = maxX;
        this.regionMinY = minY;
        this.regionMaxY = maxY;
        this.regionMinZ = minZ;
        this.regionMaxZ = maxZ;
        this.regionMinVdBlocks = minVdBlocks;
    }

    /**
     * Conservative {@code O(1)} region-wide simple-visibility and range check allowing unchanged
     * tracked entities in verified all-tracked chunks to skip {@link #getOrBuild} completely
     * ({@code S-001}: never produces false positives; misses fall back to exact per-chunk snapshot).
     *
     * @param chunkPlayerCount number of nearby players observing the entity's chunk
     * @param ex               entity X coordinate
     * @param ey               entity Y coordinate
     * @param ez               entity Z coordinate
     * @param effectiveRange   effective horizontal tracking range in blocks
     * @param rangeYSq         squared vertical tracking range in blocks, or negative if unbounded
     * @return {@code true} if the entity is provably visible to all eligible viewers in the region box
     */
    public boolean isEntityWithinRegionSimpleBox(
        final int chunkPlayerCount,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq
    ) {
        if (!this.regionTableActive
            || !this.regionAllSimpleVisible
            || this.regionTableEligibleCount == 0
            || chunkPlayerCount > this.regionTableTotalPlayers) {
            return false;
        }
        final double minRange = Math.min(effectiveRange, this.regionMinVdBlocks);
        if (minRange < 0.0d) {
            return false;
        }
        final double dxMin = Math.abs(ex - this.regionMinX);
        final double dxMax = Math.abs(this.regionMaxX - ex);
        final double maxDx = dxMin >= dxMax ? dxMin : dxMax;
        final double dzMin = Math.abs(ez - this.regionMinZ);
        final double dzMax = Math.abs(this.regionMaxZ - ez);
        final double maxDz = dzMin >= dzMax ? dzMin : dzMax;
        if ((maxDx * maxDx + maxDz * maxDz) > (minRange * minRange)) {
            return false;
        }
        if (rangeYSq >= 0.0d) {
            final double dyMin = Math.abs(ey - this.regionMinY);
            final double dyMax = Math.abs(this.regionMaxY - ey);
            final double maxDy = dyMin >= dyMax ? dyMin : dyMax;
            if ((maxDy * maxDy) > rangeYSq) {
                return false;
            }
        }
        return true;
    }

    public void recordO1Skip() {
        this.totalO1Skips++;
    }

    public void recordDeltaPatch() {
        this.totalDeltaPatches++;
    }

    public void recordFullScan() {
        this.totalFullScans++;
    }

    public long totalO1Skips() {
        return this.totalO1Skips;
    }

    public long totalDeltaPatches() {
        return this.totalDeltaPatches;
    }

    public long totalFullScans() {
        return this.totalFullScans;
    }

    /**
     * Checks whether {@code trackedChunk} already has a valid {@code cachedAllTracked == true}
     * entry for {@code playerCount}, or advances it in {@code O(delta_P)} by probing only
     * {@code GOLDLEAF_DELTA_ENTER} viewers before callers allocate or populate a
     * {@link ChunkViewerSnapshot} ({@code goldleaf-ADR-051}, {@code S-001}, {@code S-004}).
     *
     * @param trackedChunk     owning chunk carrying cached bitset and delta log
     * @param chunkX           chunk X coordinate
     * @param chunkZ           chunk Z coordinate
     * @param playerCount      current viewer count in {@code VIEW_DISTANCE}
     * @param chunkMap         owning {@link ChunkMap} for live entering-viewer checks
     * @param currentWorldData owning region world data for fast tick-thread checks, or {@code null}
     * @return {@code true} if every non-skip viewer in {@code trackedChunk} is proven tracked on this tick thread
     */
    public boolean ensureAllTrackedOrDeltaAdvance(
        final NearbyPlayers.@Nullable TrackedChunk trackedChunk,
        final int chunkX,
        final int chunkZ,
        final int playerCount,
        final ChunkMap chunkMap,
        final @Nullable RegionizedWorldData currentWorldData
    ) {
        if (trackedChunk == null) {
            return false;
        }
        if (trackedChunk.goldleaf$isTrackedCacheValid(playerCount)) {
            return trackedChunk.goldleaf$isCachedAllTracked();
        }
        if (!trackedChunk.goldleaf$canDeltaAdvanceAllTracked()) {
            return false;
        }
        final ServerPlayer[] dPlayers = trackedChunk.goldleaf$getDeltaPlayersRaw();
        final byte[] dOps = trackedChunk.goldleaf$getDeltaOpsRaw();
        final int dCount = trackedChunk.goldleaf$getDeltaCount();
        for (int di = 0; di < dCount; di++) {
            if (dOps[di] != NearbyPlayers.TrackedChunk.GOLDLEAF_DELTA_ENTER) {
                continue;
            }
            final ServerPlayer dp = dPlayers[di];
            if (dp == null || dp.isShardReplica || dp.connection == null) {
                continue;
            }
            final boolean dpOnTickThread = currentWorldData != null
                ? (dp.goldleaf$owningWorldData == currentWorldData)
                : TickThread.isTickThreadFor(dp);
            if (!dpOnTickThread || !chunkMap.isChunkTracked(dp, chunkX, chunkZ)) {
                return false;
            }
        }
        trackedChunk.goldleaf$storeTrackedCache(playerCount, true, null);
        return true;
    }

    /**
     * Returns the cached tick-scoped {@link ChunkViewerSnapshot} for {@code chunkKey}, or builds
     * and caches it once on first entity access in this tick.
     *
     * @param chunkKey    packed chunk coordinates key
     * @param chunkX      chunk X coordinate
     * @param chunkZ      chunk Z coordinate
     * @param playersRaw  backing array of {@code VIEW_DISTANCE} nearby players
     * @param playerCount number of valid elements in {@code playersRaw}
     * @param chunkMap    owning {@link ChunkMap} for chunk-sent checks
     * @return cached or newly populated {@link ChunkViewerSnapshot} for the current tick
     */
    public ChunkViewerSnapshot getOrBuild(
        final long chunkKey,
        final int chunkX,
        final int chunkZ,
        final ServerPlayer[] playersRaw,
        final int playerCount,
        final ChunkMap chunkMap
    ) {
        return this.getOrBuild(chunkKey, chunkX, chunkZ, null, playersRaw, playerCount, chunkMap);
    }

    /**
     * Returns the cached tick-scoped {@link ChunkViewerSnapshot} for {@code chunkKey}, using
     * {@code trackedChunk}'s per-chunk {@code isChunkTracked} cache when valid to eliminate
     * per-tick {@code LongOpenHashSet.contains} probes across multi-chunk crowds.
     *
     * <p>Fail-closed guard ({@code S-001}, {@code S-004}): if any viewer fails
     * {@code TickThread.isTickThreadFor(player)}, the chunk cache is not populated so cross-region
     * seam chunks always run live {@code isChunkTracked} checks.</p>
     *
     * @param chunkKey     packed chunk coordinates key
     * @param chunkX       chunk X coordinate
     * @param chunkZ       chunk Z coordinate
     * @param trackedChunk optional owning {@link NearbyPlayers.TrackedChunk} carrying per-chunk cache
     * @param playersRaw   backing array of {@code VIEW_DISTANCE} nearby players
     * @param playerCount  number of valid elements in {@code playersRaw}
     * @param chunkMap     owning {@link ChunkMap} for live chunk-sent checks on cache miss
     * @return cached or newly populated {@link ChunkViewerSnapshot} for the current tick
     */
    public ChunkViewerSnapshot getOrBuild(
        final long chunkKey,
        final int chunkX,
        final int chunkZ,
        final NearbyPlayers.@Nullable TrackedChunk trackedChunk,
        final ServerPlayer[] playersRaw,
        final int playerCount,
        final ChunkMap chunkMap
    ) {
        return this.getOrBuild(chunkKey, chunkX, chunkZ, trackedChunk, playersRaw, playerCount, chunkMap, null);
    }

    public ChunkViewerSnapshot getOrBuild(
        final long chunkKey,
        final int chunkX,
        final int chunkZ,
        final NearbyPlayers.@Nullable TrackedChunk trackedChunk,
        final ServerPlayer[] playersRaw,
        final int playerCount,
        final ChunkMap chunkMap,
        final @Nullable RegionizedWorldData currentWorldData
    ) {
        if (this.mruSnapshot != null && this.mruChunkKey == chunkKey) {
            return this.mruSnapshot;
        }
        ChunkViewerSnapshot snap = this.activeByChunk.get(chunkKey);
        if (snap != null) {
            this.mruChunkKey = chunkKey;
            this.mruSnapshot = snap;
            return snap;
        }

        boolean trackedCacheHit = trackedChunk != null && trackedChunk.goldleaf$isTrackedCacheValid(playerCount);
        boolean cachedAllTracked = trackedCacheHit && trackedChunk.goldleaf$isCachedAllTracked();
        if (!trackedCacheHit && trackedChunk != null && trackedChunk.goldleaf$canDeltaAdvanceAllTracked()) {
            final ServerPlayer[] dPlayers = trackedChunk.goldleaf$getDeltaPlayersRaw();
            final byte[] dOps = trackedChunk.goldleaf$getDeltaOpsRaw();
            final int dCount = trackedChunk.goldleaf$getDeltaCount();
            boolean deltaAllTracked = true;
            for (int di = 0; di < dCount; di++) {
                if (dOps[di] != NearbyPlayers.TrackedChunk.GOLDLEAF_DELTA_ENTER) {
                    continue;
                }
                final ServerPlayer dp = dPlayers[di];
                if (dp == null || dp.isShardReplica || dp.connection == null) {
                    continue;
                }
                final boolean dpOnTickThread = currentWorldData != null
                    ? (dp.goldleaf$owningWorldData == currentWorldData)
                    : TickThread.isTickThreadFor(dp);
                if (!dpOnTickThread || !chunkMap.isChunkTracked(dp, chunkX, chunkZ)) {
                    deltaAllTracked = false;
                    break;
                }
            }
            if (deltaAllTracked) {
                trackedChunk.goldleaf$storeTrackedCache(playerCount, true, null);
                trackedCacheHit = true;
                cachedAllTracked = true;
            }
        }
        boolean canStoreCache = !trackedCacheHit && trackedChunk != null;
        boolean allTracked = true;
        long[] trackedBits = null;

        snap = this.acquireSnapshot();
        snap.beginBuild(playerCount);
        final PlatformHooks hooks = PlatformHooks.get();
        final int tableStamp = this.regionTableActive ? this.playerTableStamp : 0;
        final int[] slotStamps = this.playerSlotStamp;
        final int slotStampLen = slotStamps.length;
        for (int i = 0; i < playerCount; i++) {
            final ServerPlayer player = playersRaw[i];
            if (player == null || player.isShardReplica || player.connection == null) {
                snap.recordViewer(i, player, null, FLAG_SKIP, 0.0d, 0.0d, 0.0d, 0);
                continue;
            }
            final int denseSlot = tableStamp != 0 ? player.goldleaf$trackerDenseSlot : -1;
            final boolean tableHit = tableStamp != 0
                && denseSlot >= 0
                && denseSlot < slotStampLen
                && slotStamps[denseSlot] == tableStamp;
            final boolean onTickThread = tableHit || (currentWorldData != null
                ? (player.goldleaf$owningWorldData == currentWorldData)
                : TickThread.isTickThreadFor(player));
            if (!onTickThread) {
                canStoreCache = false;
                snap.recordViewer(i, player, player.connection, FLAG_FORCE_HIDE, 0.0d, 0.0d, 0.0d, 0);
                continue;
            }
            final boolean chunkTracked;
            if (trackedCacheHit) {
                chunkTracked = cachedAllTracked || trackedChunk.goldleaf$isCachedViewerTracked(i);
            } else {
                chunkTracked = chunkMap.isChunkTracked(player, chunkX, chunkZ);
                if (canStoreCache) {
                    if (chunkTracked) {
                        if (trackedBits != null) {
                            trackedBits[i >>> 6] |= (1L << i);
                        }
                    } else if (allTracked) {
                        allTracked = false;
                        trackedBits = new long[(playerCount + 63) >>> 6];
                        setPrefixBits(trackedBits, i);
                    }
                }
            }
            if (!chunkTracked) {
                snap.recordViewer(i, player, player.connection, FLAG_FORCE_HIDE, 0.0d, 0.0d, 0.0d, 0);
                continue;
            }
            if (tableHit) {
                snap.recordViewer(
                    i,
                    player,
                    player.connection,
                    this.playerBaseFlags[denseSlot],
                    this.playerX[denseSlot],
                    this.playerY[denseSlot],
                    this.playerZ[denseSlot],
                    this.playerVdBlocks[denseSlot]
                );
            } else {
                byte flag = FLAG_ELIGIBLE;
                if (player.isSpectator()) {
                    flag |= FLAG_SPECTATOR;
                }
                final Object rawBukkit = player.getBukkitEntityRaw();
                if (rawBukkit instanceof CraftPlayer cp && cp.goldleaf$hasInvertedVisibility()) {
                    flag |= FLAG_HAS_INVERTED_VIS;
                }
                final int vdBlocks = hooks.getSendViewDistance(player) << 4;
                snap.recordViewer(
                    i,
                    player,
                    player.connection,
                    flag,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    vdBlocks
                );
            }
        }
        if (canStoreCache) {
            trackedChunk.goldleaf$storeTrackedCache(playerCount, allTracked, trackedBits);
        }
        snap.finishBuild();
        this.activeByChunk.put(chunkKey, snap);
        this.mruChunkKey = chunkKey;
        this.mruSnapshot = snap;
        return snap;
    }

    /**
     * Headless helper exercising the exact {@link NearbyPlayers.TrackedChunk} per-chunk
     * {@code isChunkTracked} caching, bitset prefix-fill, invalidation, and cross-region
     * fail-closed logic for deterministic {@code Gate 1} unit tests.
     *
     * @param trackedChunk     owning chunk carrying cached bitset state
     * @param playerCount      number of viewers in the chunk's {@code VIEW_DISTANCE} list
     * @param isSkipped        returns {@code true} for {@link #FLAG_SKIP} viewers
     * @param isOnTickThread   returns {@code true} when viewer belongs to this region's tick thread
     * @param liveChunkTracked evaluates live {@code isChunkTracked} on cache miss
     * @param outTracked       output array (length {@code >= playerCount}) populated with tracked status
     * @return {@code true} if the per-chunk cache hit and skipped live {@code isChunkTracked} probes
     */
    public static boolean resolveTrackedStatusWithChunkCache(
        final NearbyPlayers.TrackedChunk trackedChunk,
        final int playerCount,
        final IntPredicate isSkipped,
        final IntPredicate isOnTickThread,
        final IntPredicate liveChunkTracked,
        final boolean[] outTracked
    ) {
        final boolean trackedCacheHit = trackedChunk.goldleaf$isTrackedCacheValid(playerCount);
        final boolean cachedAllTracked = trackedCacheHit && trackedChunk.goldleaf$isCachedAllTracked();
        boolean canStoreCache = !trackedCacheHit;
        boolean allTracked = true;
        long[] trackedBits = null;

        for (int i = 0; i < playerCount; i++) {
            if (isSkipped.test(i)) {
                outTracked[i] = false;
                continue;
            }
            if (!isOnTickThread.test(i)) {
                canStoreCache = false;
                outTracked[i] = false;
                continue;
            }
            final boolean chunkTracked;
            if (trackedCacheHit) {
                chunkTracked = cachedAllTracked || trackedChunk.goldleaf$isCachedViewerTracked(i);
            } else {
                chunkTracked = liveChunkTracked.test(i);
                if (canStoreCache) {
                    if (chunkTracked) {
                        if (trackedBits != null) {
                            trackedBits[i >>> 6] |= (1L << i);
                        }
                    } else if (allTracked) {
                        allTracked = false;
                        trackedBits = new long[(playerCount + 63) >>> 6];
                        setPrefixBits(trackedBits, i);
                    }
                }
            }
            outTracked[i] = chunkTracked;
        }
        if (canStoreCache) {
            trackedChunk.goldleaf$storeTrackedCache(playerCount, allTracked, trackedBits);
        }
        return trackedCacheHit;
    }

    /**
     * Headless helper exercising {@link NearbyPlayers.TrackedChunk#goldleaf$canDeltaAdvanceAllTracked()}
     * so {@code Gate 1} unit tests verify {@code O(delta_P)} cache advancement and fail-closed
     * fallback when entering viewers are untracked or off-tick-thread ({@code S-001}, {@code S-004}).
     *
     * @param trackedChunk          owning chunk carrying cached bitset and delta log
     * @param playerCount           current viewer count in the chunk's {@code VIEW_DISTANCE} list
     * @param isSkipped             returns {@code true} for {@link #FLAG_SKIP} entering viewers
     * @param isOnTickThread        returns {@code true} when entering viewer belongs to this region's tick thread
     * @param liveChunkTracked      evaluates live {@code isChunkTracked} for entering viewers
     * @param fullIndexSkipped      index predicate returning {@code true} for skipped viewers on full scan
     * @param fullIndexOnTickThread index predicate returning {@code true} for tick-thread viewers on full scan
     * @param fullIndexLiveTracked  index predicate evaluating live {@code isChunkTracked} on full scan
     * @param outTracked            output array (length {@code >= playerCount}) populated with tracked status
     * @return {@code true} if the cache hit directly or advanced via {@code O(delta_P)} delta check
     */
    public static boolean resolveTrackedStatusWithDeltaChunkCache(
        final NearbyPlayers.TrackedChunk trackedChunk,
        final int playerCount,
        final Predicate<ServerPlayer> isSkipped,
        final Predicate<ServerPlayer> isOnTickThread,
        final Predicate<ServerPlayer> liveChunkTracked,
        final IntPredicate fullIndexSkipped,
        final IntPredicate fullIndexOnTickThread,
        final IntPredicate fullIndexLiveTracked,
        final boolean[] outTracked
    ) {
        if (!trackedChunk.goldleaf$isTrackedCacheValid(playerCount)
            && trackedChunk.goldleaf$canDeltaAdvanceAllTracked()) {
            final ServerPlayer[] dPlayers = trackedChunk.goldleaf$getDeltaPlayersRaw();
            final byte[] dOps = trackedChunk.goldleaf$getDeltaOpsRaw();
            final int dCount = trackedChunk.goldleaf$getDeltaCount();
            boolean deltaAllTracked = true;
            for (int di = 0; di < dCount; di++) {
                if (dOps[di] != NearbyPlayers.TrackedChunk.GOLDLEAF_DELTA_ENTER) {
                    continue;
                }
                final ServerPlayer dp = dPlayers[di];
                if (dp == null || isSkipped.test(dp)) {
                    continue;
                }
                if (!isOnTickThread.test(dp) || !liveChunkTracked.test(dp)) {
                    deltaAllTracked = false;
                    break;
                }
            }
            if (deltaAllTracked) {
                trackedChunk.goldleaf$storeTrackedCache(playerCount, true, null);
            }
        }
        return resolveTrackedStatusWithChunkCache(
            trackedChunk, playerCount, fullIndexSkipped, fullIndexOnTickThread, fullIndexLiveTracked, outTracked
        );
    }

    private static void setPrefixBits(final long[] bits, final int count) {
        final int fullWords = count >>> 6;
        for (int w = 0; w < fullWords; w++) {
            bits[w] = -1L;
        }
        final int rem = count & 63;
        if (rem != 0) {
            bits[fullWords] = (1L << rem) - 1L;
        }
    }

    /**
     * Generic probe-backed variant exercising the exact same MRU/map/pool/AABB logic for
     * deterministic headless unit tests.
     *
     * @param chunkKey    packed chunk coordinates key
     * @param chunkX      chunk X coordinate
     * @param chunkZ      chunk Z coordinate
     * @param playerCount number of viewer slots to inspect
     * @param probe       callback populating each viewer slot
     * @return cached or newly populated {@link ChunkViewerSnapshot}
     */
    public ChunkViewerSnapshot getOrBuildWithProbe(
        final long chunkKey,
        final int chunkX,
        final int chunkZ,
        final int playerCount,
        final ViewerProbe probe
    ) {
        Objects.requireNonNull(probe, "probe");
        if (this.mruSnapshot != null && this.mruChunkKey == chunkKey) {
            return this.mruSnapshot;
        }
        ChunkViewerSnapshot snap = this.activeByChunk.get(chunkKey);
        if (snap != null) {
            this.mruChunkKey = chunkKey;
            this.mruSnapshot = snap;
            return snap;
        }

        snap = this.acquireSnapshot();
        snap.beginBuild(playerCount);
        for (int i = 0; i < playerCount; i++) {
            probe.inspectViewer(i, chunkX, chunkZ, snap);
        }
        snap.finishBuild();
        this.activeByChunk.put(chunkKey, snap);
        this.mruChunkKey = chunkKey;
        this.mruSnapshot = snap;
        return snap;
    }

    private ChunkViewerSnapshot acquireSnapshot() {
        final int idx = this.activeCount;
        if (idx >= this.pool.length) {
            this.pool = Arrays.copyOf(this.pool, this.pool.length << 1);
        }
        ChunkViewerSnapshot snap = this.pool[idx];
        if (snap == null) {
            snap = new ChunkViewerSnapshot();
            this.pool[idx] = snap;
        }
        this.activeCount = idx + 1;
        return snap;
    }

    /**
     * Clears all active chunk entries and nulls every retained {@link ServerPlayer} and
     * {@link ServerPlayerConnection} reference while keeping primitive arrays warm for the next
     * tracker tick ({@code S-002}). Must be invoked in {@code ChunkMap.newTrackerTick()}'s
     * {@code finally} block.
     */
    public void clear() {
        final int count = this.activeCount;
        for (int i = 0; i < count; i++) {
            final ChunkViewerSnapshot snap = this.pool[i];
            if (snap != null) {
                snap.clearRefs();
            }
        }
        if (this.pool.length > MAX_RETAINED_SNAPSHOTS) {
            this.pool = Arrays.copyOf(this.pool, MAX_RETAINED_SNAPSHOTS);
        }
        this.activeCount = 0;
        this.activeByChunk.clear();
        this.mruChunkKey = Long.MIN_VALUE;
        this.mruSnapshot = null;
        this.regionTableActive = false;
        this.regionAllSimpleVisible = false;
        this.regionTableTotalPlayers = 0;
        this.regionTableEligibleCount = 0;
        this.spatialGridActive = false;
        if (this.spatialPlayerCount > 0) {
            Arrays.fill(this.gridPlayers, 0, this.spatialPlayerCount, null);
            Arrays.fill(this.gridConns, 0, this.spatialPlayerCount, null);
            this.spatialPlayerCount = 0;
        }
        if (this.maxActiveSlot >= 0) {
            final int limit = Math.min(this.maxActiveSlot + 1, this.playerBySlot.length);
            Arrays.fill(this.playerBySlot, 0, limit, null);
            Arrays.fill(this.connBySlot, 0, limit, null);
            if (this.eligibleSlotWords > 0) {
                Arrays.fill(this.eligibleSlotBits, 0, Math.min(this.eligibleSlotWords, this.eligibleSlotBits.length), 0L);
            }
            this.maxActiveSlot = -1;
            this.eligibleSlotWords = 0;
        }
    }

    /**
     * Fully releases all pooled snapshot objects and trims backing collections when the owning
     * {@code RegionizedWorldData} is returned to Folia's region pool ({@code S-002}).
     */
    public void resetForPool() {
        this.clear();
        Arrays.fill(this.pool, null);
        this.pool = new ChunkViewerSnapshot[INITIAL_POOL_CAPACITY];
        this.activeByChunk.trim(INITIAL_POOL_CAPACITY);
        this.playerTableStamp = 0;
        if (this.playerSlotStamp.length > INITIAL_PLAYER_TABLE_CAP) {
            this.playerSlotStamp = new int[INITIAL_PLAYER_TABLE_CAP];
            this.playerX = new double[INITIAL_PLAYER_TABLE_CAP];
            this.playerY = new double[INITIAL_PLAYER_TABLE_CAP];
            this.playerZ = new double[INITIAL_PLAYER_TABLE_CAP];
            this.playerVdBlocks = new int[INITIAL_PLAYER_TABLE_CAP];
            this.playerBaseFlags = new byte[INITIAL_PLAYER_TABLE_CAP];
            this.playerBySlot = new ServerPlayer[INITIAL_PLAYER_TABLE_CAP];
            this.connBySlot = new ServerPlayerConnection[INITIAL_PLAYER_TABLE_CAP];
            this.eligibleSlotBits = new long[2];
            this.scratchInRangeBits = new long[2];
        } else {
            Arrays.fill(this.playerSlotStamp, 0);
        }
        if (this.gridSlots.length > INITIAL_PLAYER_TABLE_CAP) {
            this.tempEligibleSlots = new int[INITIAL_PLAYER_TABLE_CAP];
            this.tempEligibleCellIdx = new int[INITIAL_PLAYER_TABLE_CAP];
            this.gridSlots = new int[INITIAL_PLAYER_TABLE_CAP];
            this.gridX = new double[INITIAL_PLAYER_TABLE_CAP];
            this.gridY = new double[INITIAL_PLAYER_TABLE_CAP];
            this.gridZ = new double[INITIAL_PLAYER_TABLE_CAP];
            this.gridVdBlocks = new int[INITIAL_PLAYER_TABLE_CAP];
            this.gridPlayers = new ServerPlayer[INITIAL_PLAYER_TABLE_CAP];
            this.gridConns = new ServerPlayerConnection[INITIAL_PLAYER_TABLE_CAP];
        }
    }

    public int activeSnapshotCount() {
        return this.activeCount;
    }

    public int retainedPoolCapacity() {
        return this.pool.length;
    }
}
