package dev.leafcraft.goldleaf.lodclient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-fork runtime bridge feeding decoded {@code goldleaf:lod_v1} sections directly into
 * unmodified Voxy's {@code VoxelIngestService.rawIngest(...)} ({@code goldleaf-ADR-052}).
 *
 * <p>Uses cached reflection handles so this companion mod has zero compile-time dependency on Voxy
 * and degrades cleanly if Voxy is absent or updates its internal package layout.</p>
 */
public final class VoxyLodSink implements LodChunkSink {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxyLodSink.class);

    private static final String[] WORLD_IDENTIFIER_CLASSES = {
        "me.cortex.voxy.client.core.VoxyClientInstance",
        "me.cortex.voxy.commonImpl.WorldIdentifier"
    };
    private static final String[] INGEST_SERVICE_CLASSES = {
        "me.cortex.voxy.common.world.service.VoxelIngestService",
        "me.cortex.voxy.commonImpl.VoxyCommon"
    };

    private static final int CELL_LOCK_STRIPES = 64;

    private final Object[] cellLocks = createCellLocks();
    private volatile boolean initialized;
    private volatile boolean bound;
    private @Nullable Method resolveWorldEngineMethod;
    private @Nullable Method rawIngestMethod;
    private @Nullable Method worldEngineIsLiveMethod;
    private @Nullable Field worldEngineInstanceField;
    private @Nullable Method voxyInstanceGetIngestServiceMethod;
    private @Nullable Method ingestServiceGetTaskCountMethod;
    private volatile boolean backlogProbeWarned;
    private volatile boolean liveProbeWarned;

    private static Object[] createCellLocks() {
        final Object[] locks = new Object[CELL_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object lockForVoxyCell(final int chunkX, final int chunkZ) {
        final int cellX = chunkX >> 1;
        final int cellZ = chunkZ >> 1;
        final int hash = (cellX * 73856093) ^ (cellZ * 19349663);
        return this.cellLocks[hash & (CELL_LOCK_STRIPES - 1)];
    }

    @Override
    public String name() {
        return "Voxy";
    }

    @Override
    public int capabilityBit() {
        return GoldLeafLodWireCodec.CAP_CLIENT_VOXY;
    }

    @Override
    public boolean isAvailable() {
        if (!FabricLoader.getInstance().isModLoaded("voxy")) {
            return false;
        }
        ensureBound();
        return this.bound;
    }

    @Override
    public void ingest(final ClientLevel level, final LcaV3ClientSectionDecoder.DecodedLodChunk chunk) {
        if (!isAvailable()) {
            return;
        }
        try {
            final Object worldEngine = resolveWorldEngine(level);
            if (worldEngine == null || this.rawIngestMethod == null || !isWorldEngineLive(worldEngine)) {
                return;
            }
            final LevelChunkSection[] sections = chunk.sections();
            final DataLayer[] blk = chunk.blockLight();
            final DataLayer[] sky = chunk.skyLight();
            synchronized (lockForVoxyCell(chunk.chunkX(), chunk.chunkZ())) {
                for (int i = 0; i < sections.length; i++) {
                    final LevelChunkSection sec = sections[i];
                    if (sec == null) {
                        continue;
                    }
                    final int sy = chunk.minSectionY() + i;
                    this.rawIngestMethod.invoke(
                        null,
                        worldEngine,
                        sec,
                        chunk.chunkX(),
                        sy,
                        chunk.chunkZ(),
                        blk[i],
                        sky[i]
                    );
                }
            }
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Lod] Voxy section ingestion failed for ({}, {})", chunk.chunkX(), chunk.chunkZ(), t);
        }
    }

    @Override
    public int pendingBacklog(final ClientLevel level) {
        if (level == null || !isAvailable()) {
            return 0;
        }
        final Field instField = this.worldEngineInstanceField;
        final Method getIngest = this.voxyInstanceGetIngestServiceMethod;
        final Method getCount = this.ingestServiceGetTaskCountMethod;
        if (instField == null || getIngest == null || getCount == null) {
            return 0;
        }
        try {
            final Object worldEngine = resolveWorldEngine(level);
            if (worldEngine == null || !isWorldEngineLive(worldEngine)) {
                return 0;
            }
            final Object voxyInstance = instField.get(worldEngine);
            if (voxyInstance == null) {
                return 0;
            }
            final Object ingestService = getIngest.invoke(voxyInstance);
            if (ingestService == null) {
                return 0;
            }
            final Object count = getCount.invoke(ingestService);
            return count instanceof Integer i ? Math.max(0, i) : 0;
        } catch (final Throwable t) {
            if (!this.backlogProbeWarned) {
                this.backlogProbeWarned = true;
                LOGGER.warn("[GoldLeaf-Lod S-004] Voxy pendingBacklog probe failed; disabling backlog query", t);
            }
            return 0;
        }
    }

    private boolean isWorldEngineLive(final Object worldEngine) {
        final Method isLive = this.worldEngineIsLiveMethod;
        if (isLive == null) {
            return true;
        }
        try {
            final Object res = isLive.invoke(worldEngine);
            return !(res instanceof Boolean b) || b;
        } catch (final Throwable t) {
            if (!this.liveProbeWarned) {
                this.liveProbeWarned = true;
                LOGGER.warn("[GoldLeaf-Lod S-004] Voxy WorldEngine#isLive probe failed; treating engine as closed", t);
            }
            return false;
        }
    }

    private void ensureBound() {
        if (this.initialized) {
            return;
        }
        synchronized (this) {
            if (this.initialized) {
                return;
            }
            this.initialized = true;
            try {
                final Class<?> worldEngineClass = Class.forName("me.cortex.voxy.common.world.WorldEngine");
                // Locate static rawIngest(WorldEngine, LevelChunkSection, int, int, int, DataLayer, DataLayer)
                for (final String clsName : INGEST_SERVICE_CLASSES) {
                    try {
                        final Class<?> cls = Class.forName(clsName);
                        for (final Method m : cls.getDeclaredMethods()) {
                            if (m.getName().equals("rawIngest") && m.getParameterCount() == 7
                                && m.getParameterTypes()[0].isAssignableFrom(worldEngineClass)
                                && m.getParameterTypes()[1] == LevelChunkSection.class) {
                                m.setAccessible(true);
                                this.rawIngestMethod = m;
                                break;
                            }
                        }
                        if (this.rawIngestMethod != null) {
                            break;
                        }
                    } catch (final ClassNotFoundException ignored) {
                    }
                }
                // Locate WorldIdentifier.ofEngine(Level) or VoxyCommon.getInstance().getWorldEngine(Level)
                for (final String clsName : WORLD_IDENTIFIER_CLASSES) {
                    try {
                        final Class<?> cls = Class.forName(clsName);
                        for (final Method m : cls.getMethods()) {
                            if (m.getParameterCount() == 1
                                && m.getParameterTypes()[0].isAssignableFrom(ClientLevel.class)
                                && worldEngineClass.isAssignableFrom(m.getReturnType())) {
                                m.setAccessible(true);
                                this.resolveWorldEngineMethod = m;
                                break;
                            }
                        }
                        if (this.resolveWorldEngineMethod != null) {
                            break;
                        }
                    } catch (final ClassNotFoundException ignored) {
                    }
                }
                this.bound = this.rawIngestMethod != null && this.resolveWorldEngineMethod != null;
                if (this.bound) {
                    bindLifecycleAndBacklogHandles(worldEngineClass);
                    LOGGER.info("[GoldLeaf-Lod] Bound directly to unmodified Voxy VoxelIngestService.rawIngest");
                } else {
                    LOGGER.warn("[GoldLeaf-Lod] Voxy detected but VoxelIngestService/WorldEngine bridge methods were not found");
                }
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-Lod] Failed to bind Voxy runtime bridge", t);
                this.bound = false;
            }
        }
    }

    private void bindLifecycleAndBacklogHandles(final Class<?> worldEngineClass) {
        try {
            final Method isLive = worldEngineClass.getMethod("isLive");
            isLive.setAccessible(true);
            this.worldEngineIsLiveMethod = isLive;
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Lod S-004] Voxy WorldEngine#isLive not available; skipping live guard", t);
        }
        try {
            final Field instField = worldEngineClass.getField("instanceIn");
            instField.setAccessible(true);
            final Method getIngest = instField.getType().getMethod("getIngestService");
            getIngest.setAccessible(true);
            final Method getCount = getIngest.getReturnType().getMethod("getTaskCount");
            getCount.setAccessible(true);
            this.worldEngineInstanceField = instField;
            this.voxyInstanceGetIngestServiceMethod = getIngest;
            this.ingestServiceGetTaskCountMethod = getCount;
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Lod S-004] Voxy VoxelIngestService#getTaskCount not available; disabling backlog probe", t);
        }
    }

    private @Nullable Object resolveWorldEngine(final ClientLevel level) throws Exception {
        final Method m = this.resolveWorldEngineMethod;
        if (m == null) {
            return null;
        }
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
            return m.invoke(null, level);
        }
        final Class<?> voxyCommon = Class.forName("me.cortex.voxy.commonImpl.VoxyCommon");
        final Object inst = voxyCommon.getMethod("getInstance").invoke(null);
        return inst != null ? m.invoke(inst, level) : null;
    }
}
