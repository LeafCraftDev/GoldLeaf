package dev.leafcraft.goldleaf.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void createsDefaultsFileOnFirstLoad() throws Exception {
        final Path configFile = this.tempDir.resolve("config").resolve(GoldLeafConfig.FILE_NAME);
        final GoldLeafConfig config = GoldLeafConfig.load(configFile);

        assertTrue(Files.exists(configFile));
        assertEquals(GoldLeafConfig.CURRENT_VERSION, config.configVersion);
        assertTrue(config.threading.autoTuneWorkstation);
        assertEquals(1, config.threading.minAutoThreads);
        assertEquals(-1, config.threading.maxAutoThreads);
        assertTrue(config.diagnostics.logHardwareEnvelopeOnStartup);
        assertTrue(config.network.lcaNetV1Enabled);
        assertTrue(config.network.lcaNetBatchLcd2);
        assertTrue(config.network.lcaNetProxySafeStoredZlib);
        assertEquals(4096, config.network.lcaNetMaxSessionCacheChunks);
        assertFalse(config.network.leafShardTier4RpcEnabled);
        assertEquals(50, config.network.leafShardTier4RpcTimeoutMs);
        assertEquals(256, config.network.leafShardTier4MaxInFlightRpcs);
        assertTrue(config.worldgen.sectionBatchedDoFill);
        assertEquals("vanilla-exact", config.worldgen.parityMode);
        assertFalse(config.worldgen.requireAccelerator);
        assertEquals(24, config.worldgen.waveMaxSize);
        assertEquals(2, config.worldgen.waveFlushDeadlineMs);
        assertTrue(config.worldgen.autoPaceGenerationWorkers);
        assertEquals(0, config.worldgen.applyPoolThreads);
        assertEquals(0, config.worldgen.nativeCpuSpilloverThreads);
        assertFalse(config.worldgen.gpuSurfaceEnabled);
        assertFalse(config.worldgen.hilbertOreVeins);
        assertFalse(config.worldgen.gpuLightEnabled);
        assertFalse(config.storage.skipSaveUnmodifiedColdChunks);
        assertEquals(200L, config.storage.coldChunkMinInhabitedTicks);
        assertEquals(2, config.storage.coldChunkMinRevisits);
        assertTrue(config.storage.directLcaVisualStreaming);
        assertTrue(config.storage.ghostViewRingEnabled);
        assertFalse(config.storage.vramChunkTierEnabled);
        assertEquals(32, config.storage.ghostViewRingMaxEvictionsPerTick);
        assertEquals(32, config.storage.directLcaStreamMaxInflightPerPlayer);
        assertEquals(256, config.antiExploit.chunkGenSaturationWatermark);
        assertTrue(config.diagnostics.bootTelemetryEnabled);
        assertEquals(250, config.diagnostics.bootTelemetrySlowPluginMs);
        assertTrue(config.diagnostics.shutdownNonDaemonThreadAudit);
        assertTrue(config.diagnostics.pluginIoPrefetchEnabled);
        assertEquals(4, config.diagnostics.pluginIoPrefetchThreads);
        assertEquals(64L * 1024L * 1024L, config.diagnostics.pluginIoPrefetchMaxFileBytes);
        assertEquals(512L * 1024L * 1024L, config.diagnostics.pluginIoPrefetchMaxTotalBytes);
    }

    @Test
    void loadsAndPreservesCustomValues() throws Exception {
        final Path configFile = this.tempDir.resolve(GoldLeafConfig.FILE_NAME);
        Files.writeString(
            configFile,
            """
                config-version: 1
                threading:
                  auto-tune-workstation: false
                  min-auto-threads: 2
                  max-auto-threads: 6
                diagnostics:
                  log-hardware-envelope-on-startup: false
                """,
            StandardCharsets.UTF_8
        );

        final GoldLeafConfig config = GoldLeafConfig.load(configFile);
        assertFalse(config.threading.autoTuneWorkstation);
        assertEquals(2, config.threading.minAutoThreads);
        assertEquals(6, config.threading.maxAutoThreads);
        assertFalse(config.diagnostics.logHardwareEnvelopeOnStartup);
    }

    @Test
    void failsClosedOnInvalidBounds() throws Exception {
        final Path configFile = this.tempDir.resolve(GoldLeafConfig.FILE_NAME);
        Files.writeString(
            configFile,
            """
                threading:
                  min-auto-threads: 4
                  max-auto-threads: 2
                """,
            StandardCharsets.UTF_8
        );

        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));
    }

    @Test
    void failsClosedOnMalformedYaml() throws Exception {
        final Path configFile = this.tempDir.resolve(GoldLeafConfig.FILE_NAME);
        Files.writeString(configFile, "threading:\n  auto-tune-workstation: [unterminated\n", StandardCharsets.UTF_8);

        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));
    }

    @Test
    void failsClosedOnInvalidNetworkBounds() throws Exception {
        final Path configFile = this.tempDir.resolve(GoldLeafConfig.FILE_NAME);
        Files.writeString(
            configFile,
            """
                network:
                  leafshard-tier4-rpc-timeout-ms: 1
                """,
            StandardCharsets.UTF_8
        );

        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));
    }

    @Test
    void failsClosedOnInvalidWorldgenBounds() throws Exception {
        final Path badParity = this.tempDir.resolve("bad-parity.yml");
        Files.writeString(
            badParity,
            """
                worldgen:
                  parity-mode: invalid-mode
                """,
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badParity));

        final Path badWaveSize = this.tempDir.resolve("bad-wave-size.yml");
        Files.writeString(
            badWaveSize,
            """
                worldgen:
                  wave-max-size: 0
                """,
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badWaveSize));

        final Path badDeadline = this.tempDir.resolve("bad-deadline.yml");
        Files.writeString(
            badDeadline,
            """
                worldgen:
                  wave-flush-deadline-ms: 25
                """,
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badDeadline));
    }

    @Test
    void loadsSupportedWorldgenParityModesIncludingOptInFp64() throws Exception {
        for (final String mode : new String[]{"vanilla-exact", "vanilla-exact-fp64", "fast"}) {
            final Path cfg = this.tempDir.resolve("parity-" + mode + ".yml");
            Files.writeString(
                cfg,
                "worldgen:\n  parity-mode: " + mode + "\n",
                StandardCharsets.UTF_8
            );
            final GoldLeafConfig loaded = GoldLeafConfig.load(cfg);
            assertEquals(mode, loaded.worldgen.parityMode);
        }
        assertEquals(
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.VANILLA_EXACT,
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.fromConfig("vanilla-exact")
        );
        assertEquals(
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.VANILLA_EXACT_FP64,
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.fromConfig("vanilla-exact-fp64")
        );
        assertEquals(
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.FAST,
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.ParityMode.fromConfig("fast")
        );
    }

    @Test
    void validatesApplyPoolThreadsBounds() throws Exception {
        final Path valid = this.tempDir.resolve("valid-apply-threads.yml");
        Files.writeString(valid, "worldgen:\n  apply-pool-threads: 6\n", StandardCharsets.UTF_8);
        assertEquals(6, GoldLeafConfig.load(valid).worldgen.applyPoolThreads);

        final Path badNegative = this.tempDir.resolve("bad-apply-neg.yml");
        Files.writeString(badNegative, "worldgen:\n  apply-pool-threads: -1\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badNegative));

        final Path badTooLarge = this.tempDir.resolve("bad-apply-max.yml");
        Files.writeString(badTooLarge, "worldgen:\n  apply-pool-threads: 65\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badTooLarge));
    }

    @Test
    void validatesColdChunkSkipSavePolicyAndBounds() throws Exception {
        final Path badInhabited = this.tempDir.resolve("bad-cold-inhabited.yml");
        Files.writeString(badInhabited, "storage:\n  cold-chunk-min-inhabited-ticks: -1\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badInhabited));

        final Path badRevisits = this.tempDir.resolve("bad-cold-revisits.yml");
        Files.writeString(badRevisits, "storage:\n  cold-chunk-min-revisits: -1\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badRevisits));

        final var policy = new dev.leafcraft.goldleaf.storage.ColdChunkSavePolicy();
        final long key = 0x0000_000A_0000_0014L;
        // Disabled -> never skips
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 0L, key, false, 200L, 2));
        // Disk-loaded chunk -> never skips
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, false, false, false, 0L, key, true, 200L, 2));
        // Fresh unmodified cold ProtoChunk -> skips
        assertTrue(policy.shouldSkipSave("minecraft:overworld", false, true, false, false, 0L, key, true, 200L, 2));
        assertEquals(1L, policy.skippedProtoChunkSaves());
        // Fresh unmodified cold LevelChunk (visit 1 < minRevisits=2) -> skips
        assertEquals(1, policy.recordFreshGeneration("minecraft:overworld", key));
        assertTrue(policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 0L, key, true, 200L, 2));
        assertEquals(1L, policy.skippedLevelChunkSaves());
        // Post-gen modified -> persists
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, true, false, 0L, key, true, 200L, 2));
        assertEquals(1L, policy.persistedModified());
        // PDC dirty -> persists
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, false, true, 0L, key, true, 200L, 2));
        assertEquals(2L, policy.persistedModified());
        // Warm (inhabitedTime >= threshold) -> persists
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 200L, key, true, 200L, 2));
        assertEquals(1L, policy.persistedWarm());
        // Revisited (visit 2 >= minRevisits=2) -> graduates to persistent
        assertEquals(2, policy.recordFreshGeneration("minecraft:overworld", key));
        assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 0L, key, true, 200L, 2));
        assertEquals(1L, policy.persistedRevisited());

        // Verify explicit opt-in defaults
        final GoldLeafConfig defaults = new GoldLeafConfig();
        assertTrue(defaults.worldgen.gpuCarverMask);
        assertFalse(defaults.worldgen.macroNoiseOctaves);
        assertFalse(defaults.worldgen.gpuInVramFeatures);
        assertFalse(defaults.storage.coldChunkIgnoreNaturalTicks);
        assertTrue(defaults.worldgen.directionalChunkPriority.enabled);
        assertEquals(0.45D, defaults.worldgen.directionalChunkPriority.lookBias);
        assertEquals(0.75D, defaults.worldgen.directionalChunkPriority.velocityBias);
        assertEquals(2, defaults.worldgen.directionalChunkPriority.innerRadialRadius);

        final Path badDirBias = this.tempDir.resolve("bad-dir-bias.yml");
        Files.writeString(
            badDirBias,
            "worldgen:\n  directional-chunk-priority:\n    velocity-bias: 0.95\n",
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badDirBias));
    }

    @Test
    void yamlUnquotedOffAndDisabledAliasesNormalizeOuterRingModeToOffRoundTrip() throws Exception {
        // YAML 1.1 (SnakeYAML) parses unquoted `off` as boolean `false`, coerced to "false".
        for (final String rawYamlValue : new String[] { "off", "'off'", "false", "disabled", "none" }) {
            final Path yml = this.tempDir.resolve("goldleaf-outer-ring-" + rawYamlValue.replace("'", "q") + ".yml");
            Files.writeString(
                yml,
                """
                    storage:
                      lca-compact-generated-outer-ring-mode: %s
                    """.formatted(rawYamlValue),
                StandardCharsets.UTF_8
            );
            final GoldLeafConfig loaded = GoldLeafConfig.load(yml);
            assertEquals("off", loaded.storage.lcaCompactGeneratedOuterRingMode, "raw=" + rawYamlValue);

            // Second load verifies the persisted file round-trips cleanly.
            final GoldLeafConfig reloaded = GoldLeafConfig.load(yml);
            assertEquals("off", reloaded.storage.lcaCompactGeneratedOuterRingMode, "reloaded raw=" + rawYamlValue);
        }

        // Ambiguous truthy values must still fail closed.
        final Path badYml = this.tempDir.resolve("goldleaf-outer-ring-on.yml");
        Files.writeString(
            badYml,
            """
                storage:
                  lca-compact-generated-outer-ring-mode: on
                """,
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badYml));
    }

    @Test
    void initReusesOpenClAcceleratorWhenConfigUnchangedAndRecreatesOnChange() throws Exception {
        if (!dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.isAvailable()) {
            return;
        }
        final Path configDir = this.tempDir.resolve("config");
        Files.createDirectories(configDir);
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        try {
            Files.writeString(
                configFile,
                """
                    worldgen:
                      opencl-gpu-enabled: true
                      wave-max-size: 16
                    """,
                StandardCharsets.UTF_8
            );
            GoldLeafConfig.init(configDir);
            final var first = dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
            assertTrue(first instanceof dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator);

            // Second init with identical config (Paper ServerMain + Server thread) must reuse instance
            GoldLeafConfig.init(configDir);
            final var second = dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
            org.junit.jupiter.api.Assertions.assertSame(first, second);

            // Changing accelerator construction parameter must recreate cleanly
            Files.writeString(
                configFile,
                """
                    worldgen:
                      opencl-gpu-enabled: true
                      wave-max-size: 24
                    """,
                StandardCharsets.UTF_8
            );
            GoldLeafConfig.init(configDir);
            final var third = dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
            assertTrue(third instanceof dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator);
            org.junit.jupiter.api.Assertions.assertNotSame(first, third);
        } finally {
            final var active = dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.get();
            dev.leafcraft.goldleaf.worldgen.TerrainGenerationAccelerator.resetDefault();
            if (active instanceof dev.leafcraft.goldleaf.worldgen.IrOpenClTerrainAccelerator openCl) {
                openCl.close();
            }
        }
    }

    private static java.util.Set<String> collectYamlLeafPaths(final Path yamlFile) throws Exception {
        final var loader = org.spongepowered.configurate.yaml.YamlConfigurationLoader.builder()
            .path(yamlFile)
            .build();
        final var root = loader.load();
        final java.util.Set<String> leaves = new java.util.LinkedHashSet<>();
        collectYamlLeafPaths(root, "", leaves);
        return leaves;
    }

    private static void collectYamlLeafPaths(
        final org.spongepowered.configurate.ConfigurationNode node,
        final String prefix,
        final java.util.Set<String> out
    ) {
        if (node.isMap()) {
            if (node.childrenMap().isEmpty() && !prefix.isEmpty()) {
                out.add(prefix);
                return;
            }
            for (final var entry : node.childrenMap().entrySet()) {
                final String key = String.valueOf(entry.getKey());
                final String next = prefix.isEmpty() ? key : prefix + "." + key;
                collectYamlLeafPaths(entry.getValue(), next, out);
            }
            return;
        }
        if (!prefix.isEmpty()) {
            out.add(prefix);
        }
    }

    @Test
    void createsSlimCuratedDefaultsFileOnFirstLoadWithoutShardingFile() throws Exception {
        final Path configDir = this.tempDir.resolve("slim-defaults");
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        GoldLeafConfig.load(configFile);

        final java.util.Set<String> leaves = collectYamlLeafPaths(configFile);
        final java.util.Set<String> expected = java.util.Set.of(
            "config-version",
            "storage.format",
            "storage.auto-migrate-mca",
            "storage.skip-save-unmodified-cold-chunks",
            "threading.auto-tune-workstation",
            "threading.max-auto-threads",
            "threading.dynamic-simulation-distance-enabled",
            "worldgen.opencl-gpu-enabled",
            "worldgen.parity-mode",
            "worldgen.secure-seed.enabled",
            "entities.protect-mob-farms",
            "entities.throttle-distant-ai-under-load",
            "entities.fast-pathfinding",
            "network.lca-net-v1-enabled",
            "anti-exploit.chunk-gen-backpressure-enabled",
            "anti-exploit.packet-hardening-enabled",
            "protocols.servux-enabled",
            "protocols.syncmatica-enabled",
            "protocols.jade-enabled",
            "protocols.appleskin-enabled",
            "protocols.map-world-id-enabled",
            "lod.enabled",
            "bots.enabled",
            "security.disable-chat-signing",
            "sharding.enabled",
            "history.snapshots.enabled",
            "history.actions.enabled"
        );
        assertEquals(27, expected.size());
        assertEquals(expected, leaves);
        assertFalse(Files.exists(configDir.resolve(GoldLeafConfig.SHARDING_FILE_NAME)));
        assertFalse(Files.exists(configDir.resolve(GoldLeafConfig.HISTORY_FILE_NAME)));
    }

    @Test
    void preservesExplicitAdvancedOverridesWithoutDumpingUntouchedDefaults() throws Exception {
        final Path configFile = this.tempDir.resolve("advanced-overrides").resolve(GoldLeafConfig.FILE_NAME);
        Files.createDirectories(configFile.getParent());
        Files.writeString(
            configFile,
            """
                threading:
                  max-chunk-task-drain-ms: 8
                diagnostics:
                  boot-telemetry-slow-plugin-ms: 400
                """,
            StandardCharsets.UTF_8
        );

        final GoldLeafConfig loaded = GoldLeafConfig.load(configFile);
        assertEquals(8, loaded.threading.maxChunkTaskDrainMs);
        assertEquals(400, loaded.diagnostics.bootTelemetrySlowPluginMs);

        final java.util.Set<String> leaves = collectYamlLeafPaths(configFile);
        assertEquals(29, leaves.size(), "Expected 27 curated keys + 2 explicit overrides, got " + leaves);
        assertTrue(leaves.contains("threading.max-chunk-task-drain-ms"));
        assertTrue(leaves.contains("diagnostics.boot-telemetry-slow-plugin-ms"));
        assertFalse(leaves.contains("threading.region-pacer-min-scale"));
        assertFalse(leaves.contains("compute.enabled"));
        assertFalse(leaves.contains("native-accel.enabled"));

        final GoldLeafConfig reloaded = GoldLeafConfig.load(configFile);
        assertEquals(8, reloaded.threading.maxChunkTaskDrainMs);
        assertEquals(400, reloaded.diagnostics.bootTelemetrySlowPluginMs);
    }

    @Test
    void createsAndLoadsSeparateShardingFileWhenShardingEnabled() throws Exception {
        final Path configDir = this.tempDir.resolve("sharding-split");
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        final Path shardingFile = configDir.resolve(GoldLeafConfig.SHARDING_FILE_NAME);
        Files.createDirectories(configDir);
        Files.writeString(
            configFile,
            """
                sharding:
                  enabled: true
                """,
            StandardCharsets.UTF_8
        );

        final GoldLeafConfig first = GoldLeafConfig.load(configFile);
        assertTrue(first.sharding.enabled);
        assertTrue(Files.isRegularFile(shardingFile));
        assertEquals(27, collectYamlLeafPaths(configFile).size());
        final java.util.Set<String> shardingLeaves = collectYamlLeafPaths(shardingFile);
        assertFalse(shardingLeaves.contains("enabled"), "enabled toggle must live only in goldleaf.yml");
        assertTrue(shardingLeaves.contains("node-id"));
        assertTrue(shardingLeaves.contains("bind-port"));

        Files.writeString(
            shardingFile,
            """
                node-id: shard-alpha
                bind-host: 127.0.0.1
                bind-port: 25610
                """,
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig second = GoldLeafConfig.load(configFile);
        assertTrue(second.sharding.enabled);
        assertEquals("shard-alpha", second.sharding.nodeId);
        assertEquals(25610, second.sharding.bindPort);

        // Disabling sharding in goldleaf.yml keeps goldleaf-sharding.yml intact while disabling the engine.
        Files.writeString(
            configFile,
            """
                sharding:
                  enabled: false
                """,
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig disabled = GoldLeafConfig.load(configFile);
        assertFalse(disabled.sharding.enabled);
        assertEquals("shard-alpha", disabled.sharding.nodeId);
        assertTrue(Files.isRegularFile(shardingFile));
    }

    @Test
    void preservesInlineShardingOverridesWhenNoSeparateShardingFileExists() throws Exception {
        final Path configDir = this.tempDir.resolve("sharding-inline");
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        final Path shardingFile = configDir.resolve(GoldLeafConfig.SHARDING_FILE_NAME);
        Files.createDirectories(configDir);
        Files.writeString(
            configFile,
            """
                sharding:
                  enabled: true
                  node-id: inline-node-1
                  bind-host: 127.0.0.1
                  bind-port: 25620
                  peers:
                    inline-node-2: 127.0.0.1:25621
                """,
            StandardCharsets.UTF_8
        );

        final GoldLeafConfig loaded = GoldLeafConfig.load(configFile);
        assertTrue(loaded.sharding.enabled);
        assertEquals("inline-node-1", loaded.sharding.nodeId);
        assertEquals(25620, loaded.sharding.bindPort);
        assertEquals("127.0.0.1:25621", loaded.sharding.peers.get("inline-node-2"));
        assertFalse(Files.exists(shardingFile));

        final GoldLeafConfig reloaded = GoldLeafConfig.load(configFile);
        assertEquals("inline-node-1", reloaded.sharding.nodeId);
        assertEquals("127.0.0.1:25621", reloaded.sharding.peers.get("inline-node-2"));
    }

    @Test
    void failsClosedOnInvalidSeparateShardingFile() throws Exception {
        final Path configDir = this.tempDir.resolve("sharding-invalid");
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        final Path shardingFile = configDir.resolve(GoldLeafConfig.SHARDING_FILE_NAME);
        Files.createDirectories(configDir);
        Files.writeString(configFile, "sharding:\n  enabled: true\n", StandardCharsets.UTF_8);
        Files.writeString(shardingFile, "bind-port: 99999\n", StandardCharsets.UTF_8);

        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));

        Files.writeString(shardingFile, "peers: [unterminated\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));
    }

    @Test
    void validatesNativeCpuSpilloverThreadsBoundsFailClosed() throws Exception {
        final Path validFile = this.tempDir.resolve("spillover-valid.yml");
        Files.writeString(validFile, "worldgen:\n  native-cpu-spillover-threads: 16\n", StandardCharsets.UTF_8);
        final GoldLeafConfig loaded = GoldLeafConfig.load(validFile);
        assertEquals(16, loaded.worldgen.nativeCpuSpilloverThreads);

        final Path negFile = this.tempDir.resolve("spillover-neg.yml");
        Files.writeString(negFile, "worldgen:\n  native-cpu-spillover-threads: -1\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(negFile));

        final Path tooHighFile = this.tempDir.resolve("spillover-high.yml");
        Files.writeString(tooHighFile, "worldgen:\n  native-cpu-spillover-threads: 65\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(tooHighFile));
    }

    @Test
    void validatesGpuWriterSlabHeadroomBoundsFailClosed() throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertEquals(-1, defaults.storage.gpuWriterSlabHeadroomMb);

        final Path disabledFile = this.tempDir.resolve("gpu-headroom-disabled.yml");
        Files.writeString(disabledFile, "storage:\n  gpu-writer-slab-headroom-mb: 0\n", StandardCharsets.UTF_8);
        assertEquals(0, GoldLeafConfig.load(disabledFile).storage.gpuWriterSlabHeadroomMb);

        final Path validHalfFile = this.tempDir.resolve("gpu-headroom-valid-half.yml");
        Files.writeString(
            validHalfFile,
            "storage:\n  max-offheap-slab-mb: 128\n  gpu-writer-slab-headroom-mb: 64\n",
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig valid = GoldLeafConfig.load(validHalfFile);
        assertEquals(128, valid.storage.maxOffheapSlabMb);
        assertEquals(64, valid.storage.gpuWriterSlabHeadroomMb);

        final Path tooLowNeg = this.tempDir.resolve("gpu-headroom-neg.yml");
        Files.writeString(tooLowNeg, "storage:\n  gpu-writer-slab-headroom-mb: -2\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(tooLowNeg));

        final Path tooSmallPos = this.tempDir.resolve("gpu-headroom-small.yml");
        Files.writeString(tooSmallPos, "storage:\n  gpu-writer-slab-headroom-mb: 4\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(tooSmallPos));

        final Path overHalfCap = this.tempDir.resolve("gpu-headroom-over-half.yml");
        Files.writeString(
            overHalfCap,
            "storage:\n  max-offheap-slab-mb: 128\n  gpu-writer-slab-headroom-mb: 65\n",
            StandardCharsets.UTF_8
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(overHalfCap));
    }

    @Test
    void validatesTotalRamLimitMbBoundsFailClosed() throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertEquals(0, defaults.storage.totalRamLimitMb);

        final Path validFile = this.tempDir.resolve("total-ram-valid.yml");
        Files.writeString(validFile, "storage:\n  total-ram-limit-mb: 8192\n", StandardCharsets.UTF_8);
        assertEquals(8192, GoldLeafConfig.load(validFile).storage.totalRamLimitMb);

        final Path disabledFile = this.tempDir.resolve("total-ram-zero.yml");
        Files.writeString(disabledFile, "storage:\n  total-ram-limit-mb: 0\n", StandardCharsets.UTF_8);
        assertEquals(0, GoldLeafConfig.load(disabledFile).storage.totalRamLimitMb);

        final Path tooLowNeg = this.tempDir.resolve("total-ram-neg.yml");
        Files.writeString(tooLowNeg, "storage:\n  total-ram-limit-mb: -1\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(tooLowNeg));

        final Path tooSmallPos = this.tempDir.resolve("total-ram-small.yml");
        Files.writeString(tooSmallPos, "storage:\n  total-ram-limit-mb: 512\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(tooSmallPos));
    }
}
