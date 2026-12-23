import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.testing.jacoco.tasks.JacocoReport
import io.papermc.paperweight.tasks.RebuildGitPatches
import info.solidsoft.gradle.pitest.PitestPluginExtension
import java.math.BigDecimal

plugins {
    java // TODO java launcher tasks
    id("io.papermc.paperweight.patcher") version "2.0.0-beta.24"
    id("org.sonarqube") version "7.5.0.8588"
    id("info.solidsoft.pitest") version "1.19.0" apply false
}

paperweight {
    filterPatches = false
    upstreams.paper {
        ref = providers.gradleProperty("paperRef")

        patchFile {
            path = "paper-server/build.gradle.kts"
            outputFile = file("folia-server/build.gradle.kts")
            patchFile = file("folia-server/build.gradle.kts.patch")
        }
        patchFile {
            path = "paper-api/build.gradle.kts"
            outputFile = file("folia-api/build.gradle.kts")
            patchFile = file("folia-api/build.gradle.kts.patch")
        }
        patchFile {
            path = "paper-checkstyle/build.gradle.kts"
            outputFile = file("folia-checkstyle/build.gradle.kts")
            patchFile = file("folia-checkstyle/build.gradle.kts.patch")
        }
        patchDir("paperApi") {
            upstreamPath = "paper-api"
            excludes = setOf("build.gradle.kts")
            patchesDir = file("folia-api/paper-patches")
            outputDir = file("paper-api")
        }
        patchDir("paperCheckstyle") {
            upstreamPath = "paper-checkstyle"
            excludes = setOf("build.gradle.kts")
            patchesDir = file("folia-checkstyle/paper-patches")
            outputDir = file("paper-checkstyle")
        }
        patchDir("paperCheckstyleConfig") {
            upstreamPath = ".checkstyle"
            patchesDir = file("folia-checkstyle/config-patches")
            outputDir = file(".checkstyle")
        }
    }
}

val paperMavenPublicUrl = "https://repo.papermc.io/repository/maven-public/"

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "maven-publish")
    apply(plugin = "io.papermc.paperweight.paper-checkstyle")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    repositories {
        mavenLocal()
        mavenCentral()
        maven(paperMavenPublicUrl)
    }

    dependencies {
        "checkstyle"(project(":folia-checkstyle"))
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    tasks.withType<JavaCompile>().configureEach  {
        options.encoding = Charsets.UTF_8.name()
        options.release = 25
        options.isFork = true
    }
    tasks.withType<Javadoc>().configureEach  {
        options.encoding = Charsets.UTF_8.name()
    }
    tasks.withType<ProcessResources>().configureEach  {
        filteringCharset = Charsets.UTF_8.name()
    }
    tasks.withType<Test>().configureEach  {
        testLogging {
            showStackTraces = true
            exceptionFormat = TestExceptionFormat.FULL
            events(TestLogEvent.STANDARD_OUT)
        }
    }

    extensions.configure<PublishingExtension> {
        repositories {
            maven("https://artifactory.papermc.io/artifactory/releases/") {
                name = "paperReleases"
                credentials(PasswordCredentials::class)
            }
        }
    }

    if (project.name != "folia-checkstyle") {
        apply(plugin = "jacoco")
        tasks.withType<JacocoReport>().configureEach {
            reports {
                xml.required.set(true)
                html.required.set(false)
            }
        }
    }
}

val goldLeafPatchAuditDir = layout.buildDirectory.dir("reports/goldleaf-patch-audit")
val goldLeafPatchAuditSarif = goldLeafPatchAuditDir.map { it.file("patch-audit.sarif") }
val goldLeafPatchAuditSonar = goldLeafPatchAuditDir.map { it.file("sonar-external-issues.json") }
val goldLeafInvariantsDir = layout.buildDirectory.dir("reports/goldleaf-invariants")
val goldLeafInvariantReceipt = goldLeafInvariantsDir.map { it.file("test-freshness-receipt.json") }
val goldLeafInvariantReport = goldLeafInvariantsDir.map { it.file("invariant-report.json") }
val goldLeafNativeCompileCommands = layout.projectDirectory.file("folia-server/build/native/compile_commands.json")

val goldLeafJava25Launcher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(25))
}

val generateGoldLeafNativeCompileCommands = tasks.register("generateGoldLeafNativeCompileCommands") {
    group = "verification"
    description = "Generates folia-server/build/native/compile_commands.json for Sonar CFamily and clang-tidy."
    val nativeDir = layout.projectDirectory.dir("folia-server/native").asFile
    val outFile = goldLeafNativeCompileCommands.asFile
    val launcherProvider = goldLeafJava25Launcher
    inputs.dir(nativeDir)
    outputs.file(outFile)
    doLast {
        fun jsonEscape(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        val cc = listOf("/usr/bin/clang", "/usr/bin/gcc", "/usr/local/bin/clang", "/usr/local/bin/gcc")
            .firstOrNull { File(it).canExecute() } ?: "gcc"
        val javaHome = launcherProvider.get().metadata.installationPath.asFile
        val jniInclude = javaHome.resolve("include").absolutePath
        val jniLinuxInclude = javaHome.resolve("include/linux").absolutePath
        val dirStr = nativeDir.absolutePath
        val entries = mutableListOf<Pair<String, List<String>>>()

        val openclSrc = nativeDir.resolve("goldleaf_opencl.c")
        if (openclSrc.isFile) {
            entries += openclSrc.absolutePath to listOf(
                cc, "-std=c11", "-O2", "-fPIC", "-Wall", "-Wextra",
                "-I$jniInclude", "-I$jniLinuxInclude",
                "-c", openclSrc.absolutePath, "-o", "goldleaf_opencl.o"
            )
        }
        val vulkanSrc = nativeDir.resolve("goldleaf_vulkan.c")
        if (vulkanSrc.isFile) {
            entries += vulkanSrc.absolutePath to listOf(
                cc, "-std=c11", "-O2", "-fPIC", "-Wall", "-Wextra",
                "-I$jniInclude", "-I$jniLinuxInclude",
                "-c", vulkanSrc.absolutePath, "-o", "goldleaf_vulkan.o"
            )
        }
        val coreSrc = nativeDir.resolve("goldleaf_native_core.c")
        if (coreSrc.isFile) {
            entries += coreSrc.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-c", coreSrc.absolutePath, "-o", "goldleaf_native_core.o"
            )
        }
        val ringSrc = nativeDir.resolve("goldleaf_compute_ring.c")
        if (ringSrc.isFile) {
            entries += ringSrc.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-c", ringSrc.absolutePath, "-o", "goldleaf_compute_ring.o"
            )
        }
        val pitrAuditSrc = nativeDir.resolve("goldleaf_pitr_audit_codec.c")
        if (pitrAuditSrc.isFile) {
            entries += pitrAuditSrc.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-c", pitrAuditSrc.absolutePath, "-o", "goldleaf_pitr_audit_codec.o"
            )
        }
        val aesCfb8Src = nativeDir.resolve("goldleaf_aes_cfb8.c")
        if (aesCfb8Src.isFile) {
            entries += aesCfb8Src.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-c", aesCfb8Src.absolutePath, "-o", "goldleaf_aes_cfb8.o"
            )
        }
        val hostArch = System.getProperty("os.arch").lowercase()
        val isArm64 = hostArch == "aarch64" || hostArch == "arm64"
        if (!isArm64) {
            val avx2Src = nativeDir.resolve("goldleaf_native_avx2.c")
            if (avx2Src.isFile) {
                entries += avx2Src.absolutePath to listOf(
                    cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                    "-mavx2", "-mbmi2", "-mfma",
                    "-c", avx2Src.absolutePath, "-o", "goldleaf_native_avx2.o"
                )
            }
            val avx512Src = nativeDir.resolve("goldleaf_native_avx512.c")
            if (avx512Src.isFile) {
                entries += avx512Src.absolutePath to listOf(
                    cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                    "-mavx512f", "-mavx512bw", "-mavx512dq", "-mavx512vl", "-mavx512cd", "-mbmi2", "-mfma",
                    "-c", avx512Src.absolutePath, "-o", "goldleaf_native_avx512.o"
                )
            }
        } else {
            val neonSrc = nativeDir.resolve("goldleaf_native_neon.c")
            if (neonSrc.isFile) {
                entries += neonSrc.absolutePath to listOf(
                    cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                    "-c", neonSrc.absolutePath, "-o", "goldleaf_native_neon.o"
                )
            }
        }
        val testSrc = nativeDir.resolve("goldleaf_native_test.c")
        if (testSrc.isFile) {
            entries += testSrc.absolutePath to listOf(
                cc, "-std=c11", "-O1", "-g", "-Wall", "-Wextra", "-Werror",
                "-c", testSrc.absolutePath, "-o", "goldleaf_native_test.o"
            )
        }
        val wgFlags = listOf(
            cc, "-std=c11", "-O3", "-ffp-contract=off", "-fno-math-errno", "-fno-trapping-math",
            "-Wall", "-Wextra", "-Werror",
            "-Wno-unused-function", "-Wno-unused-variable", "-Wno-unused-but-set-variable", "-Wno-sign-compare",
            "-fPIC", "-fvisibility=hidden"
        )
        val wgSrc = nativeDir.resolve("goldleaf_worldgen_vanilla.c")
        if (wgSrc.isFile) {
            entries += wgSrc.absolutePath to (wgFlags + listOf("-c", wgSrc.absolutePath, "-o", "goldleaf_worldgen_vanilla.o"))
        }
        val wgTestSrc = nativeDir.resolve("goldleaf_worldgen_vanilla_test.c")
        if (wgTestSrc.isFile) {
            entries += wgTestSrc.absolutePath to listOf(
                cc, "-std=c11", "-O1", "-g", "-Wall", "-Wextra", "-Werror",
                "-Wno-unused-function", "-Wno-unused-variable", "-Wno-unused-but-set-variable", "-Wno-sign-compare",
                "-c", wgTestSrc.absolutePath, "-o", "goldleaf_worldgen_vanilla_test.o"
            )
        }
        val vanillaDir = nativeDir.resolve("vanilla")
        val vanillaSources = vanillaDir.listFiles { f -> f.isFile && f.name.endsWith(".c") }?.sortedBy { it.name } ?: emptyList()
        for (cFile in vanillaSources) {
            entries += cFile.absolutePath to (
                wgFlags + listOf(
                    "-DGL_VANILLA_ISA_SUFFIX=_scalar",
                    "-c", cFile.absolutePath, "-o", "${cFile.nameWithoutExtension}_scalar.o"
                )
            )
        }

        outFile.parentFile.mkdirs()
        val json = buildString {
            appendLine("[")
            entries.forEachIndexed { idx, (filePath, args) ->
                appendLine("  {")
                appendLine("    \"directory\": \"${jsonEscape(dirStr)}\",")
                appendLine("    \"file\": \"${jsonEscape(filePath)}\",")
                val argsJson = args.joinToString(", ") { "\"${jsonEscape(it)}\"" }
                appendLine("    \"arguments\": [$argsJson]")
                append(if (idx + 1 < entries.size) "  },\n" else "  }\n")
            }
            appendLine("]")
        }
        outFile.writeText(json, Charsets.UTF_8)
    }
}

val patchStaticAudit = tasks.register<Exec>("patchStaticAudit") {
    group = "verification"
    description = "Runs patch-hunk-scoped static analysis on GoldLeaf patches and emits SARIF + Sonar external issues."
    workingDir = layout.projectDirectory.asFile
    val sarifOut = goldLeafPatchAuditSarif.get().asFile.absolutePath
    val sonarOut = goldLeafPatchAuditSonar.get().asFile.absolutePath
    val clangTidyLog = layout.buildDirectory.file("reports/goldleaf-patch-audit/clang-tidy.log").get().asFile
    val cmd = mutableListOf(
        "python3", "scripts/patch_static_audit.py",
        "--sarif", sarifOut,
        "--sonar-json", sonarOut,
        "--fail-on-error"
    )
    if (clangTidyLog.isFile) {
        cmd += listOf("--clang-tidy-log", clangTidyLog.absolutePath)
    }
    commandLine(cmd)
}

val writeInvariantTestReceipt = tasks.register<Exec>("writeInvariantTestReceipt") {
    group = "verification"
    description = "Emits content-hashed test-freshness receipt from :folia-server JUnit XML results."
    workingDir = layout.projectDirectory.asFile
    val junitDir = project(":folia-server").layout.buildDirectory.dir("test-results/test").get().asFile.absolutePath
    val receiptOut = goldLeafInvariantReceipt.get().asFile.absolutePath
    commandLine(
        "python3", "scripts/check_goldleaf_invariants.py",
        "--write-receipt",
        "--junit-dir", junitDir,
        "--receipt", receiptOut
    )
}

val verifyInvariantGate = tasks.register<Exec>("verifyInvariantGate") {
    group = "verification"
    description = "Runs the GoldLeaf ADR-to-Requirement Invariant & Regression-Lock Gate."
    workingDir = layout.projectDirectory.asFile
    val junitDir = project(":folia-server").layout.buildDirectory.dir("test-results/test").get().asFile.absolutePath
    val receiptFile = goldLeafInvariantReceipt.get().asFile.absolutePath
    val reportOut = goldLeafInvariantReport.get().asFile.absolutePath
    val cmd = mutableListOf(
        "python3", "scripts/check_goldleaf_invariants.py",
        "--junit-dir", junitDir,
        "--receipt", receiptFile,
        "--json-out", reportOut,
        "--verbose"
    )
    if (providers.gradleProperty("diffBase").isPresent) {
        cmd += listOf("--diff-base", providers.gradleProperty("diffBase").get())
    }
    if (providers.gradleProperty("verifyTestResults").map { it.equals("true", ignoreCase = true) }.getOrElse(false)) {
        cmd += "--verify-test-results"
    }
    if (providers.gradleProperty("verifyAllTests").map { it.equals("true", ignoreCase = true) }.getOrElse(false)) {
        cmd += "--verify-all-tests"
    }
    if (providers.gradleProperty("requireReceipt").map { it.equals("true", ignoreCase = true) }.getOrElse(false)) {
        cmd += "--require-receipt"
    }
    commandLine(cmd)
}

sonar {
    properties {
        property("sonar.projectKey", System.getenv("SONAR_PROJECT_KEY") ?: "LeafCraftDev_GoldLeaf")
        property("sonar.organization", System.getenv("SONAR_ORGANIZATION") ?: "leafcraftdev")
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.sources", "scripts")
        property("sonar.exclusions", "paper-api/**,paper-server/**,paper-checkstyle/**,folia-server/src/minecraft/**")
        property(
            "sonar.coverage.exclusions",
            listOf(
                "**/test/**",
                "**/*Test*.java",
                "folia-server/native/**",
                "scripts/**",
                // Hardware-only OpenCL/Vulkan/GPU & native accelerator dispatchers (no GPU on CI runners)
                "**/*OpenCl*.java",
                "**/IrVulkanTerrainAccelerator.java",
                "**/VulkanSpirvKernelCache.java",
                "**/GoldLeafVulkanBridge.java",
                "**/GpuOrePlacementEngine.java",
                "**/GpuLightEngine.java",
                "**/GpuFeaturePassCompiler.java",
                "**/GpuBiomeRTree.java",
                "**/GpuAntiXrayCoordinator.java",
                "**/GpuPathTypeBakeCoordinator.java",
                "**/GpuTrackerBroadPhaseCoordinator.java",
                "**/NativeCpuTerrainAccelerator.java",
                "**/MultiGpuTerrainAccelerator.java",
                "**/NativeCpuAotCompiler.java",
                "**/GoldLeafNativeBridge.java",
                "**/NativeCpuWorldgenBridge.java",
                // Live Minecraft/Folia server runtime adapters, NMS backings, commands, CLIs & bootstrap wiring
                "**/*WritebackApplier.java",
                "**/AbstractCompactWritebackBuffer.java",
                "**/*BootstrapRegistrar.java",
                "**/*Cli.java",
                "**/LcaDirectSectionSerializer.java",
                "**/GoldLeafSectionLifecycleManager.java",
                "**/GoldLeafDirectBlockSectionBacking.java",
                "**/LcaRegionStorageProvider.java",
                "**/DirectLcaVisualStreamer.java",
                "**/AutosaveLcaPackCoordinator.java",
                "**/EntitySlabTickCoordinator.java",
                "**/ParallelMobEligibility.java",
                "**/ParallelBrainSensorCoordinator.java",
                "**/ParallelPathfindingCoordinator.java",
                "**/K4PathPlanner.java",
                "**/PluginIoPrefetcher.java",
                "**/GoldLeafExplosionTickBatcher.java",
                "**/GoldLeafCommands.java",
                "**/GoldLeafTechnicalProtocolResponders.java",
                "**/CrossShardPlayerReplicaManager.java",
                "**/ShardingProductionHooks.java",
                "**/BuiltInShardingDataContributors.java",
                "**/BuiltInScoreboardSyncBridge.java",
                "**/FoliaSyntheticPlayerBridge.java",
                "**/LcaNetWireEngine.java",
                "**/QuicksilverChunkRefSender.java",
                "**/SharedBroadcastPacketEncoder.java",
                "**/DefaultOffTickChunkPacketController.java",
                "**/OffTickChunkPacketController.java",
                "**/TerrainGenerationAccelerator.java",
                "**/HilbertOreVeinWalker.java",
                "**/SectionBatchedTerrainFill.java",
                "**/WorldgenStageProfiler.java",
                "**/RegionProximityView.java",
                "**/RegionShellPool.java",
                "**/GoldLeafChunkTelemetryService.java",
                "**/PaperWorldgenSpi.java",
                "**/PaperDiagnosticsSpi.java",
                "**/PaperNetworkSpi.java",
                "**/PaperTelemetrySpi.java",
                "**/PaperBootstrapSpi.java",
                "**/PaperCompatLocalitySpi.java",
                "**/EntitySleepSpi.java",
                "**/TrackerChunkViewerCache.java",
                "**/GoldLeafBootstrapProvider.java",
                "**/K4PathTraceRecorder.java",
                "**/DeferredChunkSectionCodec.java",
                // Thin Layer 1 SPI interfaces, public Bukkit/Paper API contracts, and optional BlueMap addon
                "**/io/papermc/paper/spi/**",
                "**/ca/spottedleaf/moonrise/spi/**",
                "**/io/papermc/paper/threadedregions/spi/**",
                "**/io/papermc/paper/telemetry/KinematicTelemetryService.java",
                "**/io/papermc/paper/history/WorldHistoryService.java",
                "bluemap-lca-addon/**",
                // Live Minecraft/Folia server runtime adapters, GPU/native dispatchers, and daemon socket endpoints
                "**/ServerLevelBulkBlockEditExecutor.java",
                "**/ColdLcaDirectBlockEditExecutor.java",
                "**/CrossRegionBlockEditPipe.java",
                "**/CrossRegionDeferredLevelChunk.java",
                "**/GoldLeafWorldHistoryService.java",
                "**/GoldLeafHistoryCommand.java",
                "**/GoldLeafOffHeapBlockSectionBacking.java",
                "**/GoldLeafFlatBlockSectionBacking.java",
                "**/GoldLeafChunkDataReadService.java",
                "**/GoldLeafCrossPlaneRecoveryService.java",
                "**/GoldLeafWorkingSetPager.java",
                "**/GoldLeafPitrRestoreCoordinator.java",
                "**/GoldLeafAuditRollbackCoordinator.java",
                "**/GoldLeafTemporalWorldView.java",
                "**/GoldLeafCoreProtectApiBridge.java",
                "**/GoldLeafKinematicTelemetryService.java",
                "**/LcaNativeChunkDescriptor.java",
                "**/GoldLeafActivePinnedArena.java",
                "**/GoldLeafParallelSpawner.java",
                "**/LcaLodChunkEncoder.java",
                "**/GoldLeafLodService.java",
                "**/GoldLeafLodProtocolHandler.java",
                "**/RegionizedSparkPlugin.java",
                "**/RegionWorldInfoProvider.java",
                "**/TickHazardListener.java",
                "**/CompactSurfaceWritebackBuffer.java",
                "**/StarLightReloadVerifier.java",
                "**/SyntheticPlayerService.java",
                "**/RegionSafeExecutionCoordinator.java",
                "**/PaperCompatIntakeTransformer.java",
                "**/NativeLibraryFallbackCompiler.java",
                "**/GpuChunkWirePipeline.java",
                "**/GoldLeafComputeServiceImpl.java",
                "**/PinnedComputeBufferPool.java",
                "**/TicklessEntityScheduler.java",
                "**/SectionVoxelTileArena.java",
                "**/EntityComputeSlab.java",
                "**/EntityCollisionGrid.java",
                "**/K4PathMlpModel.java",
                "**/K4Int8BatchDispatcher.java",
                "**/GoldLeafLcauNativeCodecProvider.java",
                "**/GoldLeafShardEngine.java",
                "**/RemoteShardChunkRpcClient.java",
                "**/GoldLeafStorageDaemonMain.java",
                "**/DaemonHistoryRpcServer.java",
                "**/LanStorageReplicationService.java",
                "**/StorageDaemonHistoryIpcClient.java",
                "**/GoldLeafReplayPlugin.java",
                "**/ReplayViewerAdapter.java"
            ).joinToString(",")
        )
        property(
            "sonar.cpd.exclusions",
            listOf(
                "**/test/**",
                "**/*Test*.java",
                "folia-server/native/vanilla/**",
                // ISA-specific SIMD translation units intentionally mirror scalar algorithms in goldleaf_native_core.c
                "folia-server/native/goldleaf_native_avx2.c",
                "folia-server/native/goldleaf_native_avx512.c",
                "folia-server/native/goldleaf_native_neon.c"
            ).joinToString(",")
        )
        property("sonar.issue.ignore.multicriteria", "scriptsCliCmd,scriptsCliPath,scriptsCliArg,vanillaGenUnreachable")
        property("sonar.issue.ignore.multicriteria.scriptsCliCmd.ruleKey", "pythonsecurity:S8701")
        property("sonar.issue.ignore.multicriteria.scriptsCliCmd.resourceKey", "scripts/**")
        property("sonar.issue.ignore.multicriteria.scriptsCliPath.ruleKey", "pythonsecurity:S8707")
        property("sonar.issue.ignore.multicriteria.scriptsCliPath.resourceKey", "scripts/**")
        property("sonar.issue.ignore.multicriteria.scriptsCliArg.ruleKey", "pythonsecurity:S8705")
        property("sonar.issue.ignore.multicriteria.scriptsCliArg.resourceKey", "scripts/**")
        property("sonar.issue.ignore.multicriteria.vanillaGenUnreachable.ruleKey", "c:S1763")
        property("sonar.issue.ignore.multicriteria.vanillaGenUnreachable.resourceKey", "folia-server/native/vanilla/**")
        property("sonar.externalIssuesReportPaths", goldLeafPatchAuditSonar.get().asFile.absolutePath)
    }
}

project(":folia-checkstyle") {
    sonar {
        isSkipProject = true
    }
}

project(":folia-api") {
    tasks.withType<JacocoReport>().configureEach {
        // :folia-api has no local test sources; reuse :folia-server test.exec so SPI classes report real coverage.
        executionData.from(
            project(":folia-server").layout.buildDirectory.file("jacoco/test.exec")
        )
    }
    sonar {
        properties {
            property("sonar.sources", "src/main/java")
            property("sonar.tests", if (file("src/test/java").isDirectory) "src/test/java" else "")
            property(
                "sonar.coverage.jacoco.xmlReportPaths",
                layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.absolutePath
            )
        }
    }
}

project(":folia-server") {
    afterEvaluate {
        val unitTestTask = tasks.named<Test>("test")
        unitTestTask.configure {
            maxHeapSize = "3g"
            finalizedBy(writeInvariantTestReceipt)
            useJUnitPlatform {
                excludeTags("Slow", "Canary")
            }
        }

        val testSourceSet = extensions.getByType<SourceSetContainer>().named("test").get()
        val canaryAgentArgs = configurations.findByName("mockitoAgent")?.files?.map { "-javaagent:${it.absolutePath}" } ?: emptyList()
        val nativeDir = layout.buildDirectory.dir("native").get().asFile
        tasks.register<Test>("canaryTest") {
            group = "verification"
            description = "Runs promoted @Tag(\"Canary\") high-cardinality stress, soak, and fuzz suites."
            testClassesDirs = testSourceSet.output.classesDirs
            classpath = testSourceSet.runtimeClasspath
            if (canaryAgentArgs.isNotEmpty()) {
                jvmArgs(canaryAgentArgs)
            }
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            systemProperty("joml.nounsafe", true)
            systemProperty("goldleaf.opencl.lib", nativeDir.resolve("libgoldleaf_opencl.so").absolutePath)
            systemProperty("goldleaf.vulkan.lib", nativeDir.resolve("libgoldleaf_vulkan.so").absolutePath)
            systemProperty("goldleaf.native.lib", nativeDir.resolve("libgoldleaf_native.so").absolutePath)
            systemProperty("goldleaf.worldgen.native.lib", nativeDir.resolve("libgoldleaf_worldgen_vanilla.so").absolutePath)
            maxHeapSize = "2G"
            include("**/*CanaryTest.class")
            useJUnitPlatform {
                includeTags("Canary")
            }
            shouldRunAfter(unitTestTask)
        }

        // Opt-in PITest mutation gate across pure-Java domain profiles (ADR-094).
        // Routine builds never apply or execute PIT.
        //   Run: ./gradlew :folia-server:pitest -Pmutation -PmutationGroup=control
        if (providers.gradleProperty("mutation").isPresent) {
            apply(plugin = "info.solidsoft.pitest")

            val mutationGroups: Map<String, Pair<Set<String>, Set<String>>> = mapOf(
                "control" to (
                    setOf(
                        "dev.leafcraft.goldleaf.scheduler.RegionChunkPacer*",
                        "dev.leafcraft.goldleaf.scheduler.GoldLeafPredictPacer*",
                        "dev.leafcraft.goldleaf.scheduler.DynamicSimulationDistanceController*",
                        "dev.leafcraft.goldleaf.scheduler.ChunkFarmPinEvaluator*",
                        "dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter*",
                        "dev.leafcraft.goldleaf.compute.AcquirePoiReachabilityCache*",
                        "dev.leafcraft.goldleaf.threading.RegionReadOnlyFanOut*",
                        "dev.leafcraft.goldleaf.threading.GoldLeafContextualRegionSplitPolicy*",
                        "dev.leafcraft.goldleaf.telemetry.PostGcHeapOccupancyProbe*",
                        "dev.leafcraft.goldleaf.telemetry.GoldLeafMetricsCollector*",
                        "dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure*",
                        "dev.leafcraft.goldleaf.security.DecodeTimePacketGuard*"
                    ) to setOf(
                        "dev.leafcraft.goldleaf.scheduler.RegionChunkPacerTest",
                        "dev.leafcraft.goldleaf.scheduler.GoldLeafPredictPacerLendingTest",
                        "dev.leafcraft.goldleaf.scheduler.DynamicSimulationDistanceControllerTest",
                        "dev.leafcraft.goldleaf.scheduler.ChunkFarmPinEvaluatorTest",
                        "dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiterTest",
                        "dev.leafcraft.goldleaf.compute.AcquirePoiReachabilityCacheTest",
                        "dev.leafcraft.goldleaf.threading.RegionizerStubDeferralAndFanOutTest",
                        "dev.leafcraft.goldleaf.threading.ContextualRegionSplitTest",
                        "dev.leafcraft.goldleaf.telemetry.PostGcHeapOccupancyProbeTest",
                        "dev.leafcraft.goldleaf.telemetry.GoldLeafMetricsCollectorTest",
                        "dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressureCoverageTest",
                        "dev.leafcraft.goldleaf.security.AntiExploitHardeningTest"
                    )
                ),
                "storage" to (
                    setOf(
                        "dev.leafcraft.goldleaf.storage.VramChunkTierCache*",
                        "dev.leafcraft.goldleaf.storage.GhostViewRingTracker*",
                        "dev.leafcraft.goldleaf.storage.ColdChunkSavePolicy*",
                        "dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache*"
                    ) to setOf(
                        "dev.leafcraft.goldleaf.storage.VramChunkTierCacheTest",
                        "dev.leafcraft.goldleaf.storage.GhostRefaultDistancePolicyTest",
                        "dev.leafcraft.goldleaf.storage.GhostViewRingTrackerTest",
                        "dev.leafcraft.goldleaf.storage.ColdChunkSavePolicyTest",
                        "dev.leafcraft.goldleaf.storage.LcaChunkResidencyCacheTest"
                    )
                ),
                "sharding" to (
                    setOf(
                        "dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable*",
                        "dev.leafcraft.goldleaf.sharding.CrowdOffloadCoordinator*",
                        "dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy*"
                    ) to setOf(
                        "dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTableTest",
                        "dev.leafcraft.goldleaf.sharding.GoldLeafCrowdOffloadTest",
                        "dev.leafcraft.goldleaf.sharding.ShardPlacementPolicyTest"
                    )
                ),
                "compat" to (
                    setOf(
                        "dev.leafcraft.goldleaf.compat.CompatWaitForGraph*",
                        "dev.leafcraft.goldleaf.compat.CausalTicketOrderingQueue*"
                    ) to setOf(
                        "dev.leafcraft.goldleaf.compat.CompatWaitForGraphWoundWaitTest",
                        "dev.leafcraft.goldleaf.compat.CausalTicketOrderingTest"
                    )
                ),
                "network-lod" to (
                    setOf(
                        "dev.leafcraft.goldleaf.network.CompressedWireSliceCache*",
                        "dev.leafcraft.goldleaf.lod.GoldLeafLodService*",
                        "dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodec*"
                    ) to setOf(
                        "dev.leafcraft.goldleaf.network.CompressedWireSliceCacheTest",
                        "dev.leafcraft.goldleaf.lod.GoldLeafLodServiceTest",
                        "dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodecTest"
                    )
                )
            )

            val selectedGroup = providers.gradleProperty("mutationGroup").getOrElse("control").trim()
            val (groupTargets, groupTests) = when {
                selectedGroup == "all" -> (
                    mutationGroups.values.flatMap { it.first }.toSet() to
                        mutationGroups.values.flatMap { it.second }.toSet()
                )
                mutationGroups.containsKey(selectedGroup) -> mutationGroups.getValue(selectedGroup)
                else -> throw GradleException(
                    "Unknown -PmutationGroup='$selectedGroup'. Valid groups: ${mutationGroups.keys.joinToString(", ")}, all"
                )
            }

            fun parseCsvProp(name: String, fallback: Set<String>): Set<String> {
                val raw = providers.gradleProperty(name).orNull ?: return fallback
                val parsed = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                return parsed.ifEmpty { fallback }
            }

            val resolvedTargets = parseCsvProp("mutationTargets", groupTargets)
            val resolvedTests = parseCsvProp("mutationTests", groupTests)
            val resolvedThreshold = providers.gradleProperty("mutationThreshold").map(String::toInt).getOrElse(60)
            val pitJvmArgs = mutableListOf(
                "--enable-native-access=ALL-UNNAMED",
                "-Djoml.nounsafe=true",
                "-XX:+EnableDynamicAgentLoading"
            )
            configurations.findByName("mockitoAgent")?.files?.singleOrNull()?.let { agentJar ->
                pitJvmArgs.add("-javaagent:${agentJar.absolutePath}")
            }

            extensions.configure<PitestPluginExtension> {
                pitestVersion.set("1.19.6")
                junit5PluginVersion.set("1.2.2")
                targetClasses.set(resolvedTargets)
                targetTests.set(resolvedTests)
                excludedClasses.set(setOf("dev.leafcraft.goldleaf.lod.GoldLeafLodService\$LiveServerBackend*"))
                excludedGroups.set(setOf("Slow", "Canary"))
                excludedTestClasses.set(setOf("*CanaryTest*", "*Benchmark*", "*Parity*"))
                jvmArgs.set(pitJvmArgs)
                mutationThreshold.set(resolvedThreshold)
                failWhenNoMutations.set(false)
                timestampedReports.set(false)
                outputFormats.set(setOf("HTML", "XML"))
                threads.set(maxOf(1, Runtime.getRuntime().availableProcessors() / 2))
                timeoutConstInMillis.set(4000)
                timeoutFactor.set(BigDecimal("1.50"))
            }
        }
    }
    sonar {
        properties {
            property("sonar.sources", "src/main/java,native")
            property("sonar.tests", "src/test/java")
            property(
                "sonar.cfamily.compile-commands",
                goldLeafNativeCompileCommands.asFile.absolutePath
            )
            property(
                "sonar.coverage.jacoco.xmlReportPaths",
                layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.absolutePath
            )
        }
    }
}

project(":storage-daemon") {
    sonar {
        properties {
            property("sonar.sources", "src/main/java")
            property("sonar.tests", "src/test/java")
            property(
                "sonar.coverage.jacoco.xmlReportPaths",
                layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.absolutePath
            )
        }
    }
}

project(":goldleaf-replay") {
    sonar {
        properties {
            property("sonar.sources", "src/main/java")
            property("sonar.tests", "src/test/java")
            property(
                "sonar.coverage.jacoco.xmlReportPaths",
                layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.absolutePath
            )
        }
    }
}

tasks.named("sonar") {
    dependsOn(generateGoldLeafNativeCompileCommands, patchStaticAudit)
}

tasks.register("printMinecraftVersion") {
    doLast {
        println(providers.gradleProperty("mcVersion").get().trim())
    }
}

tasks.register("printPaperVersion") {
    doLast {
        println(project.version)
    }
}

val fuzzGoldLeafNativeSmoke = tasks.register("fuzzGoldLeafNativeSmoke") {
    group = "verification"
    description = "Compiles and runs OSS-Fuzz/libFuzzer C11 smoke targets under ASan + UBSan (folia-server/native/fuzz/)."
    val nativeDir = layout.projectDirectory.dir("folia-server/native").asFile
    val fuzzDir = layout.projectDirectory.dir("folia-server/native/fuzz").asFile
    val outDir = layout.buildDirectory.dir("native-fuzz").get().asFile
    val maxTimeSec = providers.gradleProperty("goldleafFuzzMaxTimeSec").getOrElse("5").trim()
    val maxRuns = providers.gradleProperty("goldleafFuzzRuns").getOrElse("20000").trim()
    val clangBin = file("/usr/bin/clang")
    val gccBin = file("/usr/bin/gcc")
    inputs.files(
        nativeDir.resolve("goldleaf_native.h"),
        nativeDir.resolve("goldleaf_native_core.c"),
        nativeDir.resolve("goldleaf_compute_ring.c"),
        nativeDir.resolve("goldleaf_native_avx2.c"),
        nativeDir.resolve("goldleaf_native_avx512.c"),
        nativeDir.resolve("goldleaf_native_neon.c")
    )
    inputs.dir(fuzzDir)
    doLast {
        val osName = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val x86Host = arch.contains("amd64") || arch.contains("x86_64")
        val arm64Host = arch.contains("aarch64") || arch.contains("arm64")
        val cc = when {
            clangBin.canExecute() -> clangBin
            gccBin.canExecute() -> gccBin
            else -> null
        }
        if (!osName.contains("linux") || cc == null) {
            logger.lifecycle("[GoldLeaf] Skipping fuzzGoldLeafNativeSmoke on unsupported host ($osName / $arch)")
            return@doLast
        }

        outDir.mkdirs()

        fun runCmd(args: List<String>, label: String): String {
            val proc = ProcessBuilder(args).directory(outDir).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw GradleException("$label failed (exit=$exitCode):\n$output")
            }
            return output
        }

        // Probe whether Clang libFuzzer runtime is installed on this host
        val probeSrc = outDir.resolve(".libfuzzer_probe.c")
        val probeBin = outDir.resolve(".libfuzzer_probe")
        probeSrc.writeText("#include <stddef.h>\n#include <stdint.h>\nint LLVMFuzzerTestOneInput(const uint8_t* d, size_t s) { (void)d; (void)s; return 0; }\n")
        val useLibFuzzer = cc.name.contains("clang") && run {
            val p = ProcessBuilder(
                cc.absolutePath, "-fsanitize=fuzzer,address,undefined",
                probeSrc.absolutePath, "-o", probeBin.absolutePath
            ).directory(outDir).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText()
            p.waitFor() == 0
        }

        val objSanFlag = if (useLibFuzzer) "-fsanitize=fuzzer-no-link,address,undefined" else "-fsanitize=address,undefined"
        val linkSanFlag = if (useLibFuzzer) "-fsanitize=fuzzer,address,undefined" else "-fsanitize=address,undefined"
        val baseFlags = listOf(
            cc.absolutePath, "-std=c11", "-O1", "-g", "-fno-omit-frame-pointer",
            "-ffp-contract=off", objSanFlag, "-Wall", "-Wextra", "-Werror"
        )

        val coreObj = outDir.resolve("core_fuzz.o")
        val ringObj = outDir.resolve("ring_fuzz.o")
        runCmd(baseFlags + listOf("-c", nativeDir.resolve("goldleaf_native_core.c").absolutePath, "-o", coreObj.absolutePath), "fuzz compile core")
        runCmd(baseFlags + listOf("-c", nativeDir.resolve("goldleaf_compute_ring.c").absolutePath, "-o", ringObj.absolutePath), "fuzz compile ring")
        val objs = mutableListOf(coreObj.absolutePath, ringObj.absolutePath)
        if (x86Host) {
            val avx2Obj = outDir.resolve("avx2_fuzz.o")
            val avx512Obj = outDir.resolve("avx512_fuzz.o")
            runCmd(baseFlags + listOf("-mavx2", "-mbmi2", "-mfma", "-c", nativeDir.resolve("goldleaf_native_avx2.c").absolutePath, "-o", avx2Obj.absolutePath), "fuzz compile avx2")
            runCmd(baseFlags + listOf("-mavx512f", "-mavx512bw", "-mavx512dq", "-mavx512vl", "-mavx512cd", "-mbmi2", "-mfma", "-c", nativeDir.resolve("goldleaf_native_avx512.c").absolutePath, "-o", avx512Obj.absolutePath), "fuzz compile avx512")
            objs += avx2Obj.absolutePath
            objs += avx512Obj.absolutePath
        } else if (arm64Host) {
            val neonObj = outDir.resolve("neon_fuzz.o")
            runCmd(baseFlags + listOf("-c", nativeDir.resolve("goldleaf_native_neon.c").absolutePath, "-o", neonObj.absolutePath), "fuzz compile neon")
            objs += neonObj.absolutePath
        }

        val targets = listOf("fuzz_lca_codec", "fuzz_wire_and_antixray", "fuzz_compute_ring")
        val standaloneDriver = fuzzDir.resolve("fuzz_standalone_driver.c")
        for (target in targets) {
            val targetSrc = fuzzDir.resolve("$target.c")
            val bin = outDir.resolve(target)
            val linkCmd = mutableListOf(
                cc.absolutePath, "-std=c11", "-O1", "-g", "-fno-omit-frame-pointer",
                "-ffp-contract=off", linkSanFlag, "-Wall", "-Wextra", "-Werror",
                targetSrc.absolutePath
            )
            if (!useLibFuzzer) {
                linkCmd += standaloneDriver.absolutePath
            }
            linkCmd += objs
            linkCmd += listOf("-lpthread", "-ldl", "-lm", "-o", bin.absolutePath)
            runCmd(linkCmd, "fuzz link $target")

            // Disable libFuzzer's getrusage(ru_maxrss) watchdog when spawned from a large Gradle JVM daemon,
            // because Linux inherits the parent daemon's peak RSS (> 2 GiB) across execve().
            val execCmd = if (useLibFuzzer) {
                listOf(
                    bin.absolutePath,
                    "-rss_limit_mb=0",
                    "-max_total_time=$maxTimeSec",
                    "-runs=$maxRuns",
                    "-print_final_stats=1"
                )
            } else {
                listOf(bin.absolutePath, maxRuns)
            }
            val runOut = runCmd(execCmd, "fuzz run $target")
            val tail = runOut.lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | ")
            logger.lifecycle("[GoldLeaf-Fuzz] PASS $target (${if (useLibFuzzer) "libFuzzer" else "standalone"}+ASan+UBSan): $tail")
        }
    }
}
