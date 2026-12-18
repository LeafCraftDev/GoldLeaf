package dev.leafcraft.goldleaf.threading;

import java.util.ArrayList;
import java.util.Arrays;
import net.minecraft.server.level.ServerPlayer;

/**
 * Per-region short-term natural spawn-rate budget and per-tick fast-travel chunk cache stored in
 * {@link GoldLeafRegionLocals#SPAWN_RATE_BUDGET} ({@code F-001}, {@code goldleaf-ADR-046}).
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-008
 * @trace REGION-01, REGION-06, F-001, S-002
 */
public final class SpawnRateBudget {

    private static final int FAST_TRAVEL_CACHE_SLOTS = 512;
    private static final int FAST_TRAVEL_CACHE_MASK = FAST_TRAVEL_CACHE_SLOTS - 1;

    public long windowTick = Long.MIN_VALUE;
    public int spawnedInWindow;
    public int spawnedThisTick;
    public long travelDampingGateTick = Long.MIN_VALUE;
    public boolean travelDampingActiveThisTick;

    private long fastTravelCacheTick = Long.MIN_VALUE;
    private final long[] fastTravelChunkKeys = new long[FAST_TRAVEL_CACHE_SLOTS];
    /** {@code 0 = miss, 1 = false, 2 = true}. */
    private final byte[] fastTravelChunkVals = new byte[FAST_TRAVEL_CACHE_SLOTS];
    private long tickFastTravelersGameTime = Long.MIN_VALUE;
    private final ArrayList<ServerPlayer> tickFastTravelers = new ArrayList<>(8);

    public ArrayList<ServerPlayer> tickFastTravelersForUpdate(final long gameTime) {
        this.tickFastTravelers.clear();
        this.tickFastTravelersGameTime = gameTime;
        return this.tickFastTravelers;
    }

    public ArrayList<ServerPlayer> tickFastTravelersIfCurrent(final long gameTime) {
        return this.tickFastTravelersGameTime == gameTime ? this.tickFastTravelers : null;
    }

    public byte lookupChunkFastTravel(final long gameTime, final long chunkKey) {
        if (this.fastTravelCacheTick != gameTime) {
            return 0;
        }
        final int slot = mixSlot(chunkKey);
        return this.fastTravelChunkKeys[slot] == chunkKey ? this.fastTravelChunkVals[slot] : 0;
    }

    public void storeChunkFastTravel(final long gameTime, final long chunkKey, final boolean allFastTraveling) {
        if (this.fastTravelCacheTick != gameTime) {
            Arrays.fill(this.fastTravelChunkVals, (byte) 0);
            this.fastTravelCacheTick = gameTime;
        }
        final int slot = mixSlot(chunkKey);
        this.fastTravelChunkKeys[slot] = chunkKey;
        this.fastTravelChunkVals[slot] = allFastTraveling ? (byte) 2 : (byte) 1;
    }

    private static int mixSlot(final long chunkKey) {
        final long h = (chunkKey ^ (chunkKey >>> 32)) * 0x9E3779B97F4A7C15L;
        return (int) (h >>> 55) & FAST_TRAVEL_CACHE_MASK;
    }

    public void mergeFrom(final SpawnRateBudget from) {
        this.windowTick = Long.MIN_VALUE;
        this.spawnedInWindow = Math.max(from.spawnedInWindow, this.spawnedInWindow);
        this.spawnedThisTick = 0;
        this.travelDampingGateTick = Long.MIN_VALUE;
        this.travelDampingActiveThisTick = false;
        this.fastTravelCacheTick = Long.MIN_VALUE;
        this.tickFastTravelersGameTime = Long.MIN_VALUE;
        this.tickFastTravelers.clear();
        from.reset();
    }

    public void reset() {
        this.windowTick = Long.MIN_VALUE;
        this.spawnedInWindow = 0;
        this.spawnedThisTick = 0;
        this.travelDampingGateTick = Long.MIN_VALUE;
        this.travelDampingActiveThisTick = false;
        this.fastTravelCacheTick = Long.MIN_VALUE;
        this.tickFastTravelersGameTime = Long.MIN_VALUE;
        this.tickFastTravelers.clear();
        Arrays.fill(this.fastTravelChunkVals, (byte) 0);
    }
}
