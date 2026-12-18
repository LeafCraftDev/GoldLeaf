package dev.leafcraft.goldleaf.lodclient;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-fork runtime bridge feeding decoded {@code goldleaf:lod_v1} chunks into unmodified Distant
 * Horizons via {@code SharedApi.INSTANCE.applyChunkUpdate(IChunkWrapper, ILevelWrapper, true)}
 * (or legacy {@code ClientApi.INSTANCE.chunkLoadEvent}) using a lightweight off-cache synthetic
 * {@link LevelChunk} ({@code goldleaf-ADR-052}).
 *
 * <p>All 64x64 column-RLE collapse, occlusion culling, quadtree mipmap propagation, and SQLite
 * persistence execute on Distant Horizons' own client worker pool, keeping server CPU near zero.</p>
 */
public final class DistantHorizonsLodSink implements LodChunkSink {

    private static final Logger LOGGER = LoggerFactory.getLogger(DistantHorizonsLodSink.class);
    private static final int SECTIONS_PER_CHUNK_SCALE = 24;
    private static final String[] CLIENT_LEVEL_WRAPPER_CLASSES = {
        "com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper",
        "loaderCommon.fabric.com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper"
    };
    private static final String[] CHUNK_WRAPPER_CLASSES = {
        "com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper",
        "loaderCommon.fabric.com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper"
    };

    private volatile boolean initialized;
    private volatile boolean bound;
    private final AtomicBoolean backlogErrorLogged = new AtomicBoolean(false);
    private @Nullable Object apiInstance;
    private @Nullable Method chunkUpdateMethod;
    private boolean chunkUpdateTakesBoolean;
    private @Nullable Object worldChunkUpdateManager;
    private @Nullable Method getTotalQueuedCountMethod;
    private @Nullable Method getClientLevelWrapperMethod;
    private @Nullable Method getDhLevelMethod;
    private @Nullable Constructor<?> chunkWrapperCtor;
    private @Nullable MethodHandle createSkyLightStorageHandle;
    private @Nullable MethodHandle createBlockLightStorageHandle;
    private @Nullable MethodHandle lightStorageSetHandle;
    private @Nullable MethodHandle setSkyLightStorageHandle;
    private @Nullable MethodHandle setBlockLightStorageHandle;
    private @Nullable MethodHandle setDhSkyLightHandle;
    private @Nullable MethodHandle setDhBlockLightHandle;
    private @Nullable Method setIsDhSkyLightCorrectMethod;
    private @Nullable Method setIsDhBlockLightCorrectMethod;

    @Override
    public String name() {
        return "DistantHorizons";
    }

    @Override
    public int capabilityBit() {
        return GoldLeafLodWireCodec.CAP_CLIENT_DH;
    }

    @Override
    public boolean isAvailable() {
        if (!FabricLoader.getInstance().isModLoaded("distanthorizons")) {
            return false;
        }
        ensureBound();
        return this.bound;
    }

    @Override
    public int pendingBacklog(final ClientLevel level) {
        if (!isAvailable()) {
            return 0;
        }
        try {
            if (this.getClientLevelWrapperMethod != null && this.getDhLevelMethod != null) {
                final Object levelWrapper = this.getClientLevelWrapperMethod.invoke(null, level);
                if (levelWrapper == null || this.getDhLevelMethod.invoke(levelWrapper) == null) {
                    // Hold outbound LOD requests until DH finishes opening SQLite and binding IDhLevel.
                    return Integer.MAX_VALUE;
                }
            }
            if (this.worldChunkUpdateManager != null && this.getTotalQueuedCountMethod != null) {
                final Object queued = this.getTotalQueuedCountMethod.invoke(this.worldChunkUpdateManager);
                if (queued instanceof Integer queuedChunks) {
                    return Math.max(0, queuedChunks) * SECTIONS_PER_CHUNK_SCALE;
                }
            }
        } catch (final Throwable t) {
            if (this.backlogErrorLogged.compareAndSet(false, true)) {
                LOGGER.warn("[GoldLeaf-Lod S-004] Distant Horizons backlog probe failed", t);
            }
        }
        return 0;
    }

    @Override
    public void ingest(final ClientLevel level, final LcaV3ClientSectionDecoder.DecodedLodChunk chunk) {
        if (!isAvailable()) {
            return;
        }
        if (this.getClientLevelWrapperMethod == null || this.chunkWrapperCtor == null || this.chunkUpdateMethod == null) {
            return;
        }
        try {
            final Object levelWrapper = this.getClientLevelWrapperMethod.invoke(null, level);
            if (levelWrapper == null) {
                throw new IllegalStateException("Distant Horizons ClientLevelWrapper unavailable");
            }
            if (this.getDhLevelMethod != null && this.getDhLevelMethod.invoke(levelWrapper) == null) {
                // Fail closed so GoldLeafLodClientSession removes the chunk from settledKeys instead of dropping it.
                throw new IllegalStateException("Distant Horizons IDhLevel not yet initialized");
            }
            // Off-cache synthetic LevelChunk (never inserted into ClientChunkCache!)
            final LevelChunk syntheticChunk = new LevelChunk(
                level,
                new ChunkPos(chunk.chunkX(), chunk.chunkZ()),
                UpgradeData.EMPTY,
                new LevelChunkTicks<>(),
                new LevelChunkTicks<>(),
                0L,
                chunk.sections(),
                null,
                null
            );
            final Object chunkWrapper = this.chunkWrapperCtor.newInstance(syntheticChunk, levelWrapper);
            populateChunkLighting(chunkWrapper, chunk);
            if (this.chunkUpdateTakesBoolean) {
                this.chunkUpdateMethod.invoke(this.apiInstance, chunkWrapper, levelWrapper, Boolean.TRUE);
            } else {
                this.chunkUpdateMethod.invoke(this.apiInstance, chunkWrapper, levelWrapper);
            }
        } catch (final IllegalStateException notReady) {
            throw notReady;
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Lod] Distant Horizons ingestion failed for ({}, {})", chunk.chunkX(), chunk.chunkZ(), t);
        }
    }

    private void populateChunkLighting(
        final Object chunkWrapper,
        final LcaV3ClientSectionDecoder.DecodedLodChunk chunk
    ) {
        try {
            applyLightLayers(
                chunkWrapper,
                chunk.minSectionY(),
                chunk.skyLight(),
                this.createSkyLightStorageHandle,
                this.setSkyLightStorageHandle,
                this.setDhSkyLightHandle,
                this.setIsDhSkyLightCorrectMethod
            );
            applyLightLayers(
                chunkWrapper,
                chunk.minSectionY(),
                chunk.blockLight(),
                this.createBlockLightStorageHandle,
                this.setBlockLightStorageHandle,
                this.setDhBlockLightHandle,
                this.setIsDhBlockLightCorrectMethod
            );
        } catch (final Throwable t) {
            LOGGER.debug("[GoldLeaf-Lod] Optional DH pre-lighting skipped for ({}, {})", chunk.chunkX(), chunk.chunkZ(), t);
        }
    }

    private void applyLightLayers(
        final Object chunkWrapper,
        final int minSectionY,
        final DataLayer @Nullable [] layers,
        final @Nullable MethodHandle createStorageHandle,
        final @Nullable MethodHandle attachStorageHandle,
        final @Nullable MethodHandle fallbackSetHandle,
        final @Nullable Method setCorrectMethod
    ) throws Throwable {
        if (layers == null) {
            return;
        }
        final boolean useDirectStorage = createStorageHandle != null
            && attachStorageHandle != null
            && this.lightStorageSetHandle != null;
        if (!useDirectStorage && fallbackSetHandle == null) {
            return;
        }
        final Object target = useDirectStorage ? createStorageHandle.invokeExact(chunkWrapper) : chunkWrapper;
        final MethodHandle setter = useDirectStorage ? this.lightStorageSetHandle : fallbackSetHandle;
        boolean anyLayer = false;
        for (int s = 0; s < layers.length; s++) {
            final DataLayer layer = layers[s];
            if (layer == null) {
                continue;
            }
            anyLayer = true;
            if (layer.isEmpty()) {
                continue;
            }
            final int baseY = (minSectionY + s) << 4;
            for (int ly = 0; ly < 16; ly++) {
                final int wy = baseY + ly;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int val = layer.get(lx, ly, lz);
                        if (val > 0) {
                            setter.invokeExact(target, lx, wy, lz, val);
                        }
                    }
                }
            }
        }
        if (anyLayer) {
            if (useDirectStorage) {
                attachStorageHandle.invokeExact(chunkWrapper, target);
            }
            if (setCorrectMethod != null) {
                setCorrectMethod.invoke(chunkWrapper, Boolean.TRUE);
            }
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
                final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                final Class<?> iChunkWrapper = Class.forName("com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper");
                final Class<?> iLevelWrapper = Class.forName("com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper");
                final Class<?> iClientLevelWrapper = Class.forName("com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper");

                // Prefer DH 3.4+ SharedApi.INSTANCE.applyChunkUpdate(IChunkWrapper, ILevelWrapper, boolean)
                try {
                    final Class<?> sharedApiClass = Class.forName("com.seibel.distanthorizons.core.api.internal.SharedApi");
                    final Field instField = sharedApiClass.getField("INSTANCE");
                    this.apiInstance = instField.get(null);
                    this.chunkUpdateMethod = sharedApiClass.getMethod(
                        "applyChunkUpdate",
                        iChunkWrapper,
                        iLevelWrapper,
                        boolean.class
                    );
                    this.chunkUpdateTakesBoolean = true;
                    try {
                        final Field mgrField = sharedApiClass.getField("WORLD_CHUNK_UPDATE_MANAGER");
                        this.worldChunkUpdateManager = mgrField.get(null);
                        if (this.worldChunkUpdateManager != null) {
                            this.getTotalQueuedCountMethod = this.worldChunkUpdateManager.getClass().getMethod("getTotalQueuedCount");
                        }
                    } catch (final Throwable ignoredMgr) {
                        LOGGER.debug("[GoldLeaf-Lod] Optional DH WORLD_CHUNK_UPDATE_MANAGER absent: {}", ignoredMgr.getMessage());
                    }
                } catch (final Throwable ignored) {
                    final Class<?> clientApiClass = Class.forName("com.seibel.distanthorizons.core.api.internal.ClientApi");
                    final Field instField = clientApiClass.getField("INSTANCE");
                    this.apiInstance = instField.get(null);
                    this.chunkUpdateMethod = clientApiClass.getMethod("chunkLoadEvent", iChunkWrapper, iClientLevelWrapper);
                    this.chunkUpdateTakesBoolean = false;
                }

                final Class<?> clientLevelWrapperImpl = firstPresentClass(CLIENT_LEVEL_WRAPPER_CLASSES);
                if (clientLevelWrapperImpl != null) {
                    this.getClientLevelWrapperMethod = clientLevelWrapperImpl.getMethod("getWrapper", ClientLevel.class);
                    this.getDhLevelMethod = findOptionalMethod(clientLevelWrapperImpl, "getDhLevel");
                }

                final Class<?> chunkWrapperImpl = firstPresentClass(CHUNK_WRAPPER_CLASSES);
                if (chunkWrapperImpl != null) {
                    for (final Constructor<?> ctor : chunkWrapperImpl.getConstructors()) {
                        if (ctor.getParameterCount() == 2
                            && ctor.getParameterTypes()[0].isAssignableFrom(LevelChunk.class)
                            && ctor.getParameterTypes()[1].isAssignableFrom(iClientLevelWrapper)) {
                            this.chunkWrapperCtor = ctor;
                            break;
                        }
                    }
                    final MethodType voxelSetType = MethodType.methodType(
                        void.class, Object.class, int.class, int.class, int.class, int.class
                    );
                    try {
                        final Class<?> lightStorageClass = Class.forName(
                            "com.seibel.distanthorizons.core.wrapperInterfaces.chunk.ChunkLightStorage"
                        );
                        final Method createSky = lightStorageClass.getMethod("createSkyLightStorage", iChunkWrapper);
                        final Method createBlock = lightStorageClass.getMethod("createBlockLightStorage", iChunkWrapper);
                        final Method storageSet = lightStorageClass.getMethod("set", int.class, int.class, int.class, int.class);
                        final Method attachSky = chunkWrapperImpl.getMethod("setSkyLightStorage", lightStorageClass);
                        final Method attachBlock = chunkWrapperImpl.getMethod("setBlockLightStorage", lightStorageClass);
                        final MethodType createType = MethodType.methodType(Object.class, Object.class);
                        final MethodType attachType = MethodType.methodType(void.class, Object.class, Object.class);
                        this.createSkyLightStorageHandle = lookup.unreflect(createSky).asType(createType);
                        this.createBlockLightStorageHandle = lookup.unreflect(createBlock).asType(createType);
                        this.lightStorageSetHandle = lookup.unreflect(storageSet).asType(voxelSetType);
                        this.setSkyLightStorageHandle = lookup.unreflect(attachSky).asType(attachType);
                        this.setBlockLightStorageHandle = lookup.unreflect(attachBlock).asType(attachType);
                    } catch (final Throwable lightStorageErr) {
                        LOGGER.debug("[GoldLeaf-Lod] Optional DH ChunkLightStorage fast path absent: {}", lightStorageErr.getMessage());
                    }
                    final Method setSky = findOptionalMethod(chunkWrapperImpl, "setDhSkyLight", int.class, int.class, int.class, int.class);
                    if (setSky != null) {
                        this.setDhSkyLightHandle = lookup.unreflect(setSky).asType(voxelSetType);
                    }
                    final Method setBlock = findOptionalMethod(chunkWrapperImpl, "setDhBlockLight", int.class, int.class, int.class, int.class);
                    if (setBlock != null) {
                        this.setDhBlockLightHandle = lookup.unreflect(setBlock).asType(voxelSetType);
                    }
                    this.setIsDhSkyLightCorrectMethod = findOptionalMethod(chunkWrapperImpl, "setIsDhSkyLightCorrect", boolean.class);
                    this.setIsDhBlockLightCorrectMethod = findOptionalMethod(chunkWrapperImpl, "setIsDhBlockLightCorrect", boolean.class);
                }

                this.bound = this.apiInstance != null
                    && this.chunkUpdateMethod != null
                    && this.getClientLevelWrapperMethod != null
                    && this.chunkWrapperCtor != null;
                if (this.bound) {
                    LOGGER.info(
                        "[GoldLeaf-Lod] Bound directly to unmodified Distant Horizons ({}, fastLight={})",
                        this.chunkUpdateMethod.getDeclaringClass().getSimpleName() + "." + this.chunkUpdateMethod.getName(),
                        this.lightStorageSetHandle != null
                    );
                } else {
                    LOGGER.warn("[GoldLeaf-Lod] Distant Horizons detected but wrapper bridge constructors were not found");
                }
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-Lod] Failed to bind Distant Horizons runtime bridge", t);
                this.bound = false;
            }
        }
    }

    private static @Nullable Class<?> firstPresentClass(final String[] names) {
        for (final String name : names) {
            if (!name.startsWith("com.seibel.distanthorizons.")
                && !name.startsWith("loaderCommon.fabric.com.seibel.distanthorizons.")) {
                continue;
            }
            try {
                return Class.forName(name);
            } catch (final ClassNotFoundException e) {
                LOGGER.debug("[GoldLeaf-Lod] Optional Distant Horizons class '{}' absent: {}", name, e.getMessage());
            }
        }
        return null;
    }

    private static @Nullable Method findOptionalMethod(
        final Class<?> cls,
        final String name,
        final Class<?>... params
    ) {
        try {
            return cls.getMethod(name, params);
        } catch (final NoSuchMethodException e) {
            LOGGER.debug("[GoldLeaf-Lod] Optional Distant Horizons method '{}#{}' absent: {}", cls.getName(), name, e.getMessage());
            return null;
        }
    }
}
