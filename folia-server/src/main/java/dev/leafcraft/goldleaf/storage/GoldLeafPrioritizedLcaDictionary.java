package dev.leafcraft.goldleaf.storage;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Dynamic, declarative prioritized integer dictionary mapping observed runtime block states and
 * biomes to dense {@code 0}-based dictionary IDs for zero-allocation {@code .lca} Mode A gather
 * writes ({@code goldleaf-ADR-030}, {@code anvil-api-ADR-007}).
 *
 * <p>Zero vanilla block or biome catalogs are hardcoded. Slot {@code 0} is seeded solely with
 * {@code .lca} ICD v3's wire-spec sentinels ({@code "minecraft:air"} / {@code "minecraft:plains"});
 * all remaining slots are populated dynamically from live runtime registries and observed chunks
 * (vanilla, modded, or datapack-defined) up to configurable caps. Novel entries beyond the cap fall
 * back cleanly to canonical strings and dynamically extend on-disk {@code dictSegments}.</p>
 *
 * @governedBy goldleaf-ADR-030, anvil-api-ADR-007
 * @trace S-004, S-005
 */
public final class GoldLeafPrioritizedLcaDictionary {

    public static final int DEFAULT_MAX_PRIORITIZED_BLOCKS =
        Integer.getInteger("goldleaf.lca.prioritizedBlockCap", 512);
    public static final int DEFAULT_MAX_PRIORITIZED_BIOMES =
        Integer.getInteger("goldleaf.lca.prioritizedBiomeCap", 128);

    private static volatile @Nullable GoldLeafPrioritizedLcaDictionary INSTANCE;

    private final int maxBlocks;
    private final int maxBiomes;
    private final Object growthLock = new Object();

    private final List<String> blockList = new ArrayList<>(64);
    private final List<String> biomeList = new ArrayList<>(32);
    private final ConcurrentHashMap<String, Integer> blockCanonToDictId = new ConcurrentHashMap<>(128);
    private final ConcurrentHashMap<String, Integer> biomeKeyToDictId = new ConcurrentHashMap<>(64);
    private final AtomicInteger version = new AtomicInteger(1);

    private volatile int[] runtimeIdToDictId;
    private volatile Snapshot snapshot;

    public record Snapshot(
        int version,
        String[] canonicalBlockStates,
        String[] canonicalBiomes
    ) {
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof Snapshot other
                && this.version == other.version
                && Arrays.equals(this.canonicalBlockStates, other.canonicalBlockStates)
                && Arrays.equals(this.canonicalBiomes, other.canonicalBiomes));
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.version);
            result = 31 * result + Arrays.hashCode(this.canonicalBlockStates);
            return 31 * result + Arrays.hashCode(this.canonicalBiomes);
        }

        @Override
        public String toString() {
            return "Snapshot[version=" + this.version
                + ", canonicalBlockStates=" + Arrays.toString(this.canonicalBlockStates)
                + ", canonicalBiomes=" + Arrays.toString(this.canonicalBiomes) + "]";
        }
    }

    private GoldLeafPrioritizedLcaDictionary(final int maxBlocks, final int maxBiomes) {
        this.maxBlocks = Math.max(16, maxBlocks);
        this.maxBiomes = Math.max(8, maxBiomes);

        // Slot 0 matches .lca ICD v3 pre-seeded sentinels in LcaRegionWriter.
        this.blockList.add("minecraft:air");
        this.blockCanonToDictId.put("minecraft:air", 0);
        this.biomeList.add("minecraft:plains");
        this.biomeKeyToDictId.put("minecraft:plains", 0);

        int airRid = 0;
        if (Block.BLOCK_STATE_REGISTRY.size() > 0) {
            airRid = Block.getId(Blocks.AIR.defaultBlockState());
        }
        final int[] rtMap = new int[Math.max(256, airRid + 1)];
        Arrays.fill(rtMap, -1);
        if (airRid >= 0 && airRid < rtMap.length) {
            rtMap[airRid] = 0;
        }
        this.runtimeIdToDictId = rtMap;
        this.snapshot = new Snapshot(
            this.version.get(),
            this.blockList.toArray(new String[0]),
            this.biomeList.toArray(new String[0])
        );
    }

    public static GoldLeafPrioritizedLcaDictionary get() {
        GoldLeafPrioritizedLcaDictionary inst = INSTANCE;
        if (inst != null) {
            return inst;
        }
        synchronized (GoldLeafPrioritizedLcaDictionary.class) {
            inst = INSTANCE;
            if (inst == null) {
                inst = new GoldLeafPrioritizedLcaDictionary(
                    DEFAULT_MAX_PRIORITIZED_BLOCKS,
                    DEFAULT_MAX_PRIORITIZED_BIOMES
                );
                INSTANCE = inst;
            }
            return inst;
        }
    }

    public Snapshot snapshot() {
        return this.snapshot;
    }

    public int version() {
        return this.snapshot.version();
    }

    public String[] canonicalBlockStates() {
        return this.snapshot.canonicalBlockStates();
    }

    public String[] canonicalBiomes() {
        return this.snapshot.canonicalBiomes();
    }

    /**
     * Looks up or dynamically registers a runtime block-state ID into the prioritized table.
     * Returns {@code -1} if the prioritized block cap has been reached (caller falls back to
     * canonical strings so on-disk {@code dictSegments} still extend losslessly).
     */
    // Defensive null guard for unmapped Block.stateById runtime IDs.
    @SuppressWarnings("java:S2583")
    public int getOrRegisterBlockDictId(final int runtimeStateId, final @Nullable BlockState state) {
        if (runtimeStateId < 0) {
            return -1;
        }
        final int[] table = this.runtimeIdToDictId;
        if (runtimeStateId < table.length) {
            final int existing = table[runtimeStateId];
            if (existing >= 0) {
                return existing;
            }
        }
        final BlockState resolved = state != null ? state : Block.stateById(runtimeStateId);
        if (resolved == null) {
            return -1;
        }
        synchronized (this.growthLock) {
            final int[] curTable = this.runtimeIdToDictId;
            if (runtimeStateId < curTable.length && curTable[runtimeStateId] >= 0) {
                return curTable[runtimeStateId];
            }
            final String canon = LcaDirectSectionSerializer.canonicalBlockStateString(resolved);
            final Integer byCanon = this.blockCanonToDictId.get(canon);
            final int assigned;
            if (byCanon != null) {
                assigned = byCanon;
            } else {
                if (this.blockList.size() >= this.maxBlocks) {
                    return -1;
                }
                assigned = this.blockList.size();
                this.blockList.add(canon);
                this.blockCanonToDictId.put(canon, assigned);
            }
            int[] nextTable = curTable;
            if (runtimeStateId >= nextTable.length) {
                int newLen = Math.max(runtimeStateId + 1, nextTable.length << 1);
                nextTable = Arrays.copyOf(nextTable, newLen);
                Arrays.fill(nextTable, curTable.length, newLen, -1);
            }
            // Publish snapshot before exposing runtimeIdToDictId so no reader can observe
            // a newly assigned dictId before snapshot() includes its canonical block state.
            publishSnapshotLocked();
            nextTable[runtimeStateId] = assigned;
            this.runtimeIdToDictId = nextTable;
            return assigned;
        }
    }

    /**
     * Resolves (and dynamically registers on first sight) a section's runtime block-state IDs to
     * prioritized dictionary IDs. Returns {@code null} only if a state exceeds the prioritized cap.
     */
    public int @Nullable [] tryResolveBlockPaletteDictIds(final int[] paletteRuntimeIds) {
        if (paletteRuntimeIds == null || paletteRuntimeIds.length == 0) {
            return null;
        }
        final int len = paletteRuntimeIds.length;
        final int[] out = new int[len];
        final int[] table = this.runtimeIdToDictId;
        for (int i = 0; i < len; i++) {
            final int rid = paletteRuntimeIds[i];
            int did = (rid >= 0 && rid < table.length) ? table[rid] : -1;
            if (did < 0) {
                did = getOrRegisterBlockDictId(rid, null);
                if (did < 0) {
                    return null;
                }
            }
            out[i] = did;
        }
        return out;
    }

    public int @Nullable [] tryResolveBlockPaletteDictIds(final BlockState[] palette) {
        if (palette == null || palette.length == 0) {
            return null;
        }
        final int len = palette.length;
        final int[] out = new int[len];
        final int[] table = this.runtimeIdToDictId;
        for (int i = 0; i < len; i++) {
            final BlockState st = palette[i];
            if (st == null) {
                return null;
            }
            final int rid = Block.getId(st);
            int did = (rid >= 0 && rid < table.length) ? table[rid] : -1;
            if (did < 0) {
                did = getOrRegisterBlockDictId(rid, st);
                if (did < 0) {
                    return null;
                }
            }
            out[i] = did;
        }
        return out;
    }

    /**
     * Looks up or dynamically registers a biome resource key (vanilla or datapack) into the
     * prioritized biome table. Returns {@code -1} if the prioritized biome cap has been reached.
     */
    public int getOrRegisterBiomeDictId(final @Nullable String canonicalBiomeKey) {
        if (canonicalBiomeKey == null || canonicalBiomeKey.isEmpty()) {
            return 0;
        }
        final Integer existing = this.biomeKeyToDictId.get(canonicalBiomeKey);
        if (existing != null) {
            return existing;
        }
        synchronized (this.growthLock) {
            final Integer recheck = this.biomeKeyToDictId.get(canonicalBiomeKey);
            if (recheck != null) {
                return recheck;
            }
            if (this.biomeList.size() >= this.maxBiomes) {
                return -1;
            }
            final int assigned = this.biomeList.size();
            this.biomeList.add(canonicalBiomeKey);
            publishSnapshotLocked();
            this.biomeKeyToDictId.put(canonicalBiomeKey, assigned);
            return assigned;
        }
    }

    /**
     * Resolves (and dynamically registers on first sight) a biome {@link PalettedContainer.Data}'s
     * palette into prioritized biome dictionary IDs. Works uniformly for vanilla and datapack biomes.
     */
    // Defensive null guard for sparse/uninitialized biome palette entries.
    @SuppressWarnings("java:S2583")
    public int @Nullable [] tryResolveBiomePaletteDictIds(final PalettedContainer.Data<Holder<Biome>> biomeData) {
        final int palSize = biomeData.palette().getSize();
        if (palSize <= 0) {
            return null;
        }
        final int[] out = new int[palSize];
        for (int i = 0; i < palSize; i++) {
            final Holder<Biome> holder = biomeData.palette().valueFor(i);
            final String key = holder != null
                ? holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains")
                : "minecraft:plains";
            final int did = getOrRegisterBiomeDictId(key);
            if (did < 0) {
                return null;
            }
            out[i] = did;
        }
        return out;
    }

    private void publishSnapshotLocked() {
        final int nextVer = this.version.incrementAndGet();
        this.snapshot = new Snapshot(
            nextVer,
            this.blockList.toArray(new String[0]),
            this.biomeList.toArray(new String[0])
        );
    }

    /**
     * Binds the current prioritized dictionary snapshot to {@code storage} if {@code storage} is
     * behind {@code lastBoundVersion}. Returns the bound version.
     */
    public int syncTo(final LcaRegionFileStorage storage, final int lastBoundVersion) {
        if (storage == null || storage.storageKind() != 0) {
            return lastBoundVersion;
        }
        final Snapshot snap = this.snapshot;
        if (snap.version() == lastBoundVersion) {
            return lastBoundVersion;
        }
        storage.bindPrioritizedDictionary(snap.canonicalBlockStates(), snap.canonicalBiomes());
        return snap.version();
    }
}
