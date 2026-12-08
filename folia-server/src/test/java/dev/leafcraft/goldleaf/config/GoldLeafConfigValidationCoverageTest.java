package dev.leafcraft.goldleaf.config;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GoldLeafConfigValidationCoverageTest {

    @FunctionalInterface
    private interface ConfigMutator {
        void mutate(GoldLeafConfig cfg);
    }

    private static void assertInvalid(final ConfigMutator mutator) {
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        mutator.mutate(cfg);
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void validateRestoresNullSectionsAndClampsRegionPacerBounds() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        cfg.threading = null;
        cfg.diagnostics = null;
        cfg.storage = null;
        cfg.network = null;
        cfg.worldgen = null;
        cfg.protocols = null;
        cfg.antiExploit = null;
        cfg.bots = null;
        cfg.security = null;
        cfg.compute = null;
        cfg.nativeAccel = null;
        cfg.sharding = null;
        assertDoesNotThrow(cfg::validate);
        assertNotNull(cfg.threading);
        assertNotNull(cfg.diagnostics);
        assertNotNull(cfg.storage);
        assertNotNull(cfg.network);
        assertNotNull(cfg.worldgen);
        assertNotNull(cfg.protocols);
        assertNotNull(cfg.antiExploit);
        assertNotNull(cfg.bots);
        assertNotNull(cfg.security);
        assertNotNull(cfg.compute);
        assertNotNull(cfg.nativeAccel);
        assertNotNull(cfg.sharding);

        final GoldLeafConfig subNulls = GoldLeafConfig.defaults();
        subNulls.worldgen.secureSeed = null;
        subNulls.worldgen.directionalChunkPriority = null;
        subNulls.compute.customKernelAllowlist = null;
        subNulls.compute.arbiter = null;
        subNulls.entities.advanced.fastPathWeightsFile = null;
        subNulls.sharding.storage = null;
        subNulls.sharding.visibility = null;
        subNulls.sharding.localeGroup = "   ";
        subNulls.sharding.serverGroup = "   ";
        subNulls.sharding.clusterSecret = null;
        subNulls.sharding.join = null;
        subNulls.sharding.placement.staticTerritories = null;
        subNulls.sharding.crowdOffload = null;
        assertDoesNotThrow(subNulls::validate);
        assertEquals("global", subNulls.sharding.localeGroup);
        assertEquals("default", subNulls.sharding.serverGroup);
        assertEquals("", subNulls.sharding.clusterSecret);
        assertEquals("", subNulls.entities.advanced.fastPathWeightsFile);

        final GoldLeafConfig clampNan = GoldLeafConfig.defaults();
        clampNan.threading.regionPacerTargetMsptMs = Double.NaN;
        clampNan.threading.regionPacerMinScale = Double.POSITIVE_INFINITY;
        clampNan.threading.regionPacerBaseTickingPromotions = 0;
        clampNan.threading.regionPacerMinTickingPromotions = 99;
        clampNan.validate();
        assertEquals(38.0D, clampNan.threading.regionPacerTargetMsptMs);
        assertEquals(0.15D, clampNan.threading.regionPacerMinScale);
        assertEquals(1, clampNan.threading.regionPacerBaseTickingPromotions);
        assertEquals(1, clampNan.threading.regionPacerMinTickingPromotions);

        final GoldLeafConfig clampBounds = GoldLeafConfig.defaults();
        clampBounds.threading.regionPacerTargetMsptMs = 100.0D;
        clampBounds.threading.regionPacerMinScale = 2.0D;
        clampBounds.threading.regionPacerBaseTickingPromotions = 200;
        clampBounds.threading.regionPacerMinTickingPromotions = 0;
        clampBounds.validate();
        assertEquals(48.0D, clampBounds.threading.regionPacerTargetMsptMs);
        assertEquals(1.0D, clampBounds.threading.regionPacerMinScale);
        assertEquals(64, clampBounds.threading.regionPacerBaseTickingPromotions);
        assertEquals(1, clampBounds.threading.regionPacerMinTickingPromotions);

        final GoldLeafConfig clampLow = GoldLeafConfig.defaults();
        clampLow.threading.regionPacerTargetMsptMs = 1.0D;
        clampLow.threading.regionPacerMinScale = 0.001D;
        clampLow.threading.regionPacerBaseTickingPromotions = 4;
        clampLow.threading.regionPacerMinTickingPromotions = 10;
        clampLow.validate();
        assertEquals(15.0D, clampLow.threading.regionPacerTargetMsptMs);
        assertEquals(0.05D, clampLow.threading.regionPacerMinScale);
        assertEquals(4, clampLow.threading.regionPacerMinTickingPromotions);
    }

    @Test
    void validateRejectsInvalidStorageAndThreadingSettings() throws Exception {
        assertInvalid(c -> c.storage.format = null);
        assertInvalid(c -> c.storage.format = "bogus");
        assertInvalid(c -> c.storage.lcaMode = null);
        assertInvalid(c -> c.storage.lcaMode = "invalid");
        assertInvalid(c -> c.storage.maxOpenRegions = 0);
        assertInvalid(c -> c.storage.regionFileIdleTimeoutSeconds = -1);
        assertInvalid(c -> c.storage.coldChunkMinInhabitedTicks = -1L);
        assertInvalid(c -> c.storage.coldChunkMinRevisits = -1);
        assertInvalid(c -> c.storage.offheapReadCacheSlots = 2);
        assertInvalid(c -> c.storage.maxOffheapSlabMb = 8);
        assertInvalid(c -> c.storage.slabPoolIdleTtlSeconds = -1);
        assertInvalid(c -> c.storage.slabDefragOccupancyThreshold = Double.NaN);
        assertInvalid(c -> c.storage.slabDefragOccupancyThreshold = -0.1);
        assertInvalid(c -> c.storage.slabDefragOccupancyThreshold = 0.9);
        assertInvalid(c -> c.storage.residencyCacheMaxMb = -2);
        assertInvalid(c -> c.storage.lcaCompactGeneratedOuterRingMode = null);
        assertInvalid(c -> c.storage.lcaCompactGeneratedOuterRingMode = "weird");
        assertInvalid(c -> c.threading.minAutoThreads = 0);
        assertInvalid(c -> {
            c.threading.minAutoThreads = 4;
            c.threading.maxAutoThreads = 2;
        });
        assertInvalid(c -> c.threading.maxChunkTaskDrainMs = -1);

        final GoldLeafConfig valid = GoldLeafConfig.defaults();
        valid.storage.format = "MCA";
        valid.storage.lcaMode = "ARCHIVAL";
        valid.storage.offheapReadCacheSlots = 0;
        valid.storage.maxOffheapSlabMb = 0;
        valid.storage.lcaCompactGeneratedOuterRingMode = "always";
        valid.threading.maxAutoThreads = 8;
        valid.validate();
        assertEquals("mca", valid.storage.format);
        assertEquals("archival", valid.storage.lcaMode);
        assertEquals("always", valid.storage.lcaCompactGeneratedOuterRingMode);
    }

    @Test
    void validateRejectsInvalidWorldgenNetworkDiagnosticsProtocolsAndAntiExploitSettings() {
        assertInvalid(c -> c.diagnostics.chunkTelemetryMaxListeners = 0);
        assertInvalid(c -> c.diagnostics.runtimeHazardStallThresholdMs = 10);
        assertInvalid(c -> c.worldgen.parityMode = null);
        assertInvalid(c -> c.worldgen.parityMode = "turbo");
        assertInvalid(c -> c.worldgen.waveMaxSize = 0);
        assertInvalid(c -> c.worldgen.waveMaxSize = 65);
        assertInvalid(c -> c.worldgen.waveFlushDeadlineMs = 0);
        assertInvalid(c -> c.worldgen.waveFlushDeadlineMs = 11);
        assertInvalid(c -> c.worldgen.openclDeviceIndex = -2);
        assertInvalid(c -> c.worldgen.applyPoolThreads = -1);
        assertInvalid(c -> c.worldgen.applyPoolThreads = 65);
        assertInvalid(c -> c.worldgen.gpuMinWaveSize = 0);
        assertInvalid(c -> c.worldgen.igpuMinWaveSize = 0);
        assertInvalid(c -> c.worldgen.nativeCpuAotTimeoutSec = 4);
        assertInvalid(c -> c.worldgen.nativeCpuAotTimeoutSec = 121);
        assertInvalid(c -> c.worldgen.nativeCpuAotMaxMemMb = 64);
        assertInvalid(c -> c.worldgen.nativeCpuAotMaxMemMb = 4096);
        assertInvalid(c -> c.worldgen.nativeCpuAotMaxLoadedLibs = 0);
        assertInvalid(c -> c.worldgen.nativeCpuAotMaxLoadedLibs = 33);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.lookBias = Double.NaN);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.lookBias = -0.1);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.lookBias = 0.9);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.velocityBias = Double.NaN);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.velocityBias = -0.1);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.velocityBias = 0.95);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.innerRadialRadius = -1);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.innerRadialRadius = 9);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.yawReprioritizeDegrees = Double.NaN);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.yawReprioritizeDegrees = 2.0);
        assertInvalid(c -> c.worldgen.directionalChunkPriority.yawReprioritizeDegrees = 181.0);

        assertInvalid(c -> c.network.lcaNetMaxSessionCacheChunks = 32);
        assertInvalid(c -> c.network.leafShardTier4RpcTimeoutMs = 1);
        assertInvalid(c -> c.network.leafShardTier4MaxInFlightRpcs = 0);
        assertInvalid(c -> c.network.entityTrackerSharedBroadcastThreshold = 1);

        assertInvalid(c -> c.diagnostics.watchdogMaxPlayers = 0);
        assertInvalid(c -> c.diagnostics.watchdogTopHotChunks = 0);
        assertInvalid(c -> c.diagnostics.liveRegionHudIntervalTicks = 0);
        assertInvalid(c -> c.diagnostics.bootTelemetrySlowPluginMs = 0);
        assertInvalid(c -> c.diagnostics.pluginIoPrefetchThreads = 0);
        assertInvalid(c -> c.diagnostics.pluginIoPrefetchThreads = 17);
        assertInvalid(c -> c.diagnostics.pluginIoPrefetchMaxFileBytes = 1024L);
        assertInvalid(c -> c.diagnostics.pluginIoPrefetchMaxTotalBytes = c.diagnostics.pluginIoPrefetchMaxFileBytes - 1);

        assertInvalid(c -> c.protocols.servuxMaxStructureRadius = 0);
        assertInvalid(c -> c.protocols.syncmaticaMaxFileBytes = 512);
        assertInvalid(c -> c.protocols.maxPayloadBytes = 128);
        assertInvalid(c -> c.protocols.maxPacketsPerSecond = 0);

        assertInvalid(c -> c.antiExploit.chunkGenSaturationWatermark = 0);
        assertInvalid(c -> c.antiExploit.chunkGenMinSendDistance = 1);
        assertInvalid(c -> c.antiExploit.chunkGenDebtDecaySeconds = 0);
        assertInvalid(c -> c.antiExploit.chunkGenHeapSoftRatio = Double.NaN);
        assertInvalid(c -> c.antiExploit.chunkGenHeapSoftRatio = 0.2);
        assertInvalid(c -> c.antiExploit.chunkGenHeapSoftRatio = 0.99);
        assertInvalid(c -> c.antiExploit.serverboundNbtMaxDepth = 4);
        assertInvalid(c -> c.antiExploit.serverboundNbtMaxDepth = 1024);
        assertInvalid(c -> c.antiExploit.maxBookPages = 0);
        assertInvalid(c -> c.antiExploit.maxBookPageUtf8Bytes = 16);
        assertInvalid(c -> c.antiExploit.maxMalformedPacketsPerSecond = 0);
    }

    @Test
    void validateRejectsInvalidBotsComputeEntitiesNativeAndShardingSettings() throws Exception {
        assertInvalid(c -> c.bots.maxTotal = 0);
        assertInvalid(c -> c.bots.maxPerPlayer = 0);
        assertInvalid(c -> {
            c.bots.maxTotal = 2;
            c.bots.maxPerPlayer = 3;
        });

        assertInvalid(c -> c.compute.maxVramBytesPerOwner = 1024L);
        assertInvalid(c -> c.compute.maxTotalVramBytes = c.compute.maxVramBytesPerOwner - 1);
        assertInvalid(c -> c.compute.maxGpuBudgetMsPerTick = 0);
        assertInvalid(c -> c.compute.maxGpuBudgetMsPerTick = 41);
        assertInvalid(c -> c.compute.workerThreads = 0);
        assertInvalid(c -> c.compute.workerThreads = 17);
        assertInvalid(c -> c.compute.arbiter.worldgenQuietWindowMs = 10);
        assertInvalid(c -> c.compute.arbiter.steadyStateMaxVramSharePct = 5);
        assertInvalid(c -> c.compute.arbiter.steadyStateMaxVramSharePct = 95);
        assertInvalid(c -> c.compute.arbiter.p2MaxDispatchMs = 0);
        assertInvalid(c -> c.compute.arbiter.p2MaxDispatchMs = 11);
        assertInvalid(c -> c.compute.arbiter.pacerMaxLendPct = -1);
        assertInvalid(c -> c.compute.arbiter.pacerMaxLendPct = 81);
        assertInvalid(c -> c.compute.arbiter.autosaveLcaPackMinSections = 0);
        assertInvalid(c -> c.compute.arbiter.wireUnpackMinSections = 0);
        assertInvalid(c -> c.compute.arbiter.wireUnpackIgpuMinSections = 0);
        assertInvalid(c -> c.compute.arbiter.antiXrayMinSections = 0);
        assertInvalid(c -> c.compute.arbiter.dynamicLightMinChunks = 0);
        assertInvalid(c -> c.compute.arbiter.massExplosionMinBatch = 0);

        assertInvalid(c -> c.entities.advanced.minEntities = 0);
        assertInvalid(c -> c.entities.advanced.maxEntitiesPerRegion = 100);
        assertInvalid(c -> c.entities.advanced.maxEntitiesPerRegion = 70000);
        assertInvalid(c -> c.entities.advanced.backend = null);
        assertInvalid(c -> c.entities.advanced.backend = "tpu");
        assertInvalid(c -> c.entities.advanced.fastPathEnterMspt = Double.NaN);
        assertInvalid(c -> c.entities.advanced.fastPathEnterMspt = 0.5);
        assertInvalid(c -> c.entities.advanced.fastPathEnterMspt = 250.0);
        assertInvalid(c -> c.entities.advanced.fastPathExitMspt = Double.NaN);
        assertInvalid(c -> c.entities.advanced.fastPathExitMspt = 0.1);
        assertInvalid(c -> c.entities.advanced.fastPathExitMspt = c.entities.advanced.fastPathEnterMspt);
        assertInvalid(c -> c.entities.advanced.fastPathMaxSteps = 0);
        assertInvalid(c -> c.entities.advanced.fastPathMaxSteps = 33);
        assertInvalid(c -> c.entities.advanced.fastPathRetryCooldownTicks = 5);
        assertInvalid(c -> c.entities.advanced.fastPathRetryCooldownTicks = 500);
        assertInvalid(c -> c.entities.advanced.throttleEnterMspt = Double.NaN);
        assertInvalid(c -> c.entities.advanced.throttleEnterMspt = 0.5);
        assertInvalid(c -> c.entities.advanced.throttleEnterMspt = 250.0);
        assertInvalid(c -> c.entities.advanced.throttleExitMspt = Double.NaN);
        assertInvalid(c -> c.entities.advanced.throttleExitMspt = 0.1);
        assertInvalid(c -> c.entities.advanced.throttleExitMspt = c.entities.advanced.throttleEnterMspt);
        assertInvalid(c -> c.entities.advanced.throttleEmergencyMspt = Double.NaN);
        assertInvalid(c -> c.entities.advanced.throttleEmergencyMspt = c.entities.advanced.throttleEnterMspt - 1.0);
        assertInvalid(c -> c.entities.advanced.throttleEmergencyMspt = 300.0);
        assertInvalid(c -> c.entities.advanced.throttleStartDistance = -1);
        assertInvalid(c -> c.entities.advanced.throttleStartDistance = 200);
        assertInvalid(c -> c.entities.advanced.throttleMaxInterval = 1);
        assertInvalid(c -> c.entities.advanced.throttleMaxInterval = 25);
        assertInvalid(c -> c.entities.advanced.unreachablePoiCacheTtlTicks = 10);
        assertInvalid(c -> c.entities.advanced.unreachablePoiCacheTtlTicks = 500);

        assertInvalid(c -> c.nativeAccel.offheapSlabMaxMb = 2);
        assertInvalid(c -> c.nativeAccel.offheapSlabMaxMb = 1024);

        assertInvalid(c -> c.sharding.nodeId = "  ");
        assertInvalid(c -> c.sharding.bindHost = "  ");
        assertInvalid(c -> c.sharding.bindPort = 80);
        assertInvalid(c -> c.sharding.bindPort = 70000);
        assertInvalid(c -> c.sharding.storage.localNvmeCacheMaxMb = -1L);
        assertInvalid(c -> c.sharding.storage.coldSyncIntervalSec = 1);
        assertInvalid(c -> c.sharding.storage.coldUploadMaxMbps = -1);
        assertInvalid(c -> c.sharding.storage.overlapRingRegions = -1);
        assertInvalid(c -> c.sharding.storage.overlapRingRegions = 5);
        assertInvalid(c -> c.sharding.storage.coldStoreMode = "S3_BOGUS");
        assertInvalid(c -> c.sharding.storage.erasureDataShards = 0);
        assertInvalid(c -> c.sharding.storage.erasureDataShards = 17);
        assertInvalid(c -> c.sharding.storage.erasureParityShards = 0);
        assertInvalid(c -> c.sharding.storage.erasureParityShards = 9);
        assertInvalid(c -> c.sharding.storage.erasureRpcTimeoutMs = 0L);
        assertInvalid(c -> c.sharding.visibility.viewDistanceBlocks = 8);
        assertInvalid(c -> c.sharding.visibility.viewDistanceBlocks = 600);
        assertInvalid(c -> c.sharding.visibility.maxVisibleShadowPlayers = -1);
        assertInvalid(c -> c.sharding.visibility.maxVisibleShadowPlayers = 300);
        assertInvalid(c -> c.sharding.visibility.broadcastIntervalMs = 10);
        assertInvalid(c -> c.sharding.visibility.broadcastIntervalMs = 2000);
        assertInvalid(c -> c.sharding.serverGroup = "a".repeat(33));
        assertInvalid(c -> {
            c.sharding.join = new java.util.ArrayList<>(List.of("127.0.0.1:25665"));
            c.sharding.clusterSecret = "";
        });
        assertInvalid(c -> {
            c.sharding.enabled = true;
            c.sharding.bindHost = "0.0.0.0";
            c.sharding.clusterSecret = "";
        });
        assertInvalid(c -> {
            c.sharding.enabled = true;
            c.sharding.bindHost = "192.168.1.50";
            c.sharding.clusterSecret = "   ";
        });
        assertInvalid(c -> c.sharding.clockSkewMaxMs = 0L);

        // Loopback bind-host with blank secret and non-loopback with non-blank secret remain valid
        final GoldLeafConfig loopbackSharding = GoldLeafConfig.defaults();
        loopbackSharding.sharding.enabled = true;
        loopbackSharding.sharding.bindHost = "localhost";
        loopbackSharding.sharding.clusterSecret = "";
        loopbackSharding.validate();

        final GoldLeafConfig ipv6Loopback = GoldLeafConfig.defaults();
        ipv6Loopback.sharding.enabled = true;
        ipv6Loopback.sharding.bindHost = "::1";
        ipv6Loopback.sharding.clusterSecret = "";
        ipv6Loopback.validate();

        final GoldLeafConfig lanAuthed = GoldLeafConfig.defaults();
        lanAuthed.sharding.enabled = true;
        lanAuthed.sharding.bindHost = "0.0.0.0";
        lanAuthed.sharding.clusterSecret = "lan-secret-123";
        lanAuthed.validate();

        assertInvalid(c -> c.sharding.placement.policy = "RANDOM");
        assertInvalid(c -> c.sharding.placement.capacityWeight = Double.NaN);
        assertInvalid(c -> c.sharding.placement.capacityWeight = -1.0);
        assertInvalid(c -> c.sharding.placement.capacityWeight = 20.0);
        assertInvalid(c -> c.sharding.placement.replicationFactor = 0);
        assertInvalid(c -> c.sharding.placement.replicationFactor = 5);
        assertInvalid(c -> c.sharding.placement.mirrorSyncIntervalSec = 1);
        assertInvalid(c -> {
            final GoldLeafConfig.Sharding.Placement.StaticTerritory bad = new GoldLeafConfig.Sharding.Placement.StaticTerritory();
            bad.world = "world";
            bad.primaryShard = "shard-a";
            bad.minRegionX = 5;
            bad.maxRegionX = 2;
            c.sharding.placement.staticTerritories = new java.util.ArrayList<>(List.of(bad));
        });
        assertInvalid(c -> c.sharding.placement.heartbeatIntervalMs = 100L);
        assertInvalid(c -> c.sharding.placement.heartbeatMissThreshold = 0);
        assertInvalid(c -> c.sharding.placement.softPlayerCap = 0);
        assertInvalid(c -> c.sharding.placement.msptSoftCeiling = Double.NaN);
        assertInvalid(c -> c.sharding.placement.msptSoftCeiling = 0.0);
        assertInvalid(c -> c.sharding.placement.leaseTransferPrewarmTimeoutMs = 100L);
        assertInvalid(c -> c.sharding.placement.leaseTransferQuiesceTimeoutMs = 50L);
        assertInvalid(c -> c.sharding.placement.localeMigrationMajorityRatio = Double.NaN);
        assertInvalid(c -> c.sharding.placement.localeMigrationMajorityRatio = 0.25);
        assertInvalid(c -> c.sharding.placement.localeMigrationMajorityRatio = 1.5);
        assertInvalid(c -> c.sharding.placement.localeMigrationCooldownSec = 0);
        assertInvalid(c -> c.sharding.placement.localeMigrationCombatFreezeMs = -1L);
        assertInvalid(c -> c.sharding.placement.rebalanceMsptDelta = Double.NaN);
        assertInvalid(c -> c.sharding.placement.rebalanceMsptDelta = 0.0);
        assertInvalid(c -> c.sharding.placement.rebalanceHoldSec = 0);
        assertInvalid(c -> c.sharding.placement.rebalanceCooldownSec = 0);
        assertInvalid(c -> c.sharding.placement.seamPerimeterWeight = Double.NaN);
        assertInvalid(c -> c.sharding.placement.seamPerimeterWeight = -0.1);

        // CrowdOffload validation
        assertInvalid(c -> c.sharding.crowdOffload.playerThreshold = 1);
        assertInvalid(c -> c.sharding.crowdOffload.releaseThreshold = -1);
        assertInvalid(c -> c.sharding.crowdOffload.releaseThreshold = c.sharding.crowdOffload.playerThreshold);
        assertInvalid(c -> c.sharding.crowdOffload.msptThreshold = Double.NaN);
        assertInvalid(c -> c.sharding.crowdOffload.msptThreshold = 0.0);
        assertInvalid(c -> c.sharding.crowdOffload.holdSec = 0);
        assertInvalid(c -> c.sharding.crowdOffload.cooldownSec = 0);
        assertInvalid(c -> c.sharding.crowdOffload.maxOffloadShardsPerSection = 0);
        assertInvalid(c -> c.sharding.crowdOffload.maxOffloadShardsPerSection = 17);
        assertInvalid(c -> c.sharding.crowdOffload.kinematicsTopology = "MESH");
        assertInvalid(c -> c.sharding.crowdOffload.multicastPort = 0);
        assertInvalid(c -> c.sharding.crowdOffload.multicastPort = 70000);
        assertInvalid(c -> c.sharding.crowdOffload.maxProximatePeerShards = 0);
        assertInvalid(c -> c.sharding.crowdOffload.ring1MaxLiveReplicas = -1);
        assertInvalid(c -> c.sharding.crowdOffload.ring2MaxDecimatedPlayers = -1);
        assertInvalid(c -> c.sharding.crowdOffload.ring2UpdateHz = 0);
        assertInvalid(c -> c.sharding.crowdOffload.ring2UpdateHz = 21);
        assertInvalid(c -> c.sharding.crowdOffload.perObserverMaxBytesPerSec = 512);
        assertInvalid(c -> c.sharding.crowdOffload.worldDeltaCoalesceTicks = 0);
        assertInvalid(c -> c.sharding.crowdOffload.worldDeltaCoalesceTicks = 21);
        assertInvalid(c -> c.sharding.crowdOffload.combatRewindMaxMs = -1);
        assertInvalid(c -> c.sharding.crowdOffload.combatRewindMaxMs = 501);
        assertInvalid(c -> {
            c.sharding.crowdOffload.combatRewindMaxMs = 150;
            c.sharding.crowdOffload.combatHistoryWindowMs = 100;
        });

        // Normalization edge cases
        final GoldLeafConfig norm = GoldLeafConfig.defaults();
        norm.sharding.storage.coldStoreDir = null;
        norm.sharding.storage.sharedPlayerdataDir = null;
        norm.sharding.storage.erasureShardDir = null;
        norm.sharding.storage.coldStoreMode = "  ";
        norm.sharding.crowdOffload.kinematicsTopology = "  ";
        norm.sharding.crowdOffload.multicastGroup = null;
        norm.sharding.localeGroup = " EU-WEST ";
        norm.sharding.serverGroup = " Lobby-1 ";
        norm.sharding.join = new java.util.ArrayList<>(List.of(" ", "127.0.0.1:25665"));
        norm.sharding.clusterSecret = "s3cr3t";
        norm.validate();
        assertEquals("FILESYSTEM", norm.sharding.storage.coldStoreMode);
        assertEquals("STAR_AGGREGATOR", norm.sharding.crowdOffload.kinematicsTopology);
        assertEquals("239.255.76.83", norm.sharding.crowdOffload.multicastGroup);
        assertEquals("eu-west", norm.sharding.localeGroup);
        assertEquals("lobby-1", norm.sharding.serverGroup);
        assertEquals(1, norm.sharding.join.size());
    }
}
