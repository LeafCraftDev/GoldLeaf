import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.testing.jacoco.tasks.JacocoReport
import io.papermc.paperweight.tasks.RebuildGitPatches

plugins {
    java // TODO java launcher tasks
    id("io.papermc.paperweight.patcher") version "2.0.0-beta.24"
    id("org.sonarqube") version "7.5.0.8588"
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
        val coreSrc = nativeDir.resolve("goldleaf_native_core.c")
        if (coreSrc.isFile) {
            entries += coreSrc.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-c", coreSrc.absolutePath, "-o", "goldleaf_native_core.o"
            )
        }
        val avx2Src = nativeDir.resolve("goldleaf_native_avx2.c")
        if (avx2Src.isFile) {
            entries += avx2Src.absolutePath to listOf(
                cc, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-fPIC", "-fvisibility=hidden",
                "-mavx2", "-mbmi2", "-mfma",
                "-c", avx2Src.absolutePath, "-o", "goldleaf_native_avx2.o"
            )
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
                "**/GpuChunkWirePipeline.java",
                "**/GpuAntiXrayCoordinator.java",
                "**/GpuPathTypeBakeCoordinator.java",
                "**/GpuTrackerBroadPhaseCoordinator.java",
                "**/EntityComputeSlab.java",
                "**/PinnedComputeBufferPool.java",
                "**/NativeCpuTerrainAccelerator.java",
                "**/NativeCpuCarverAccelerator.java",
                "**/MultiGpuTerrainAccelerator.java",
                "**/NativeCpuAotCompiler.java",
                "**/NativeLibraryFallbackCompiler.java",
                "**/GoldLeafNativeBridge.java",
                "**/NativeCpuWorldgenBridge.java",
                "**/GoldLeafComputeServiceImpl.java",
                "**/GoldLeafActivePinnedArena.java",
                // Live Minecraft/Folia server runtime adapters, NMS backings, commands, CLIs & bootstrap wiring
                "**/*WritebackApplier.java",
                "**/AbstractCompactWritebackBuffer.java",
                "**/*BootstrapRegistrar.java",
                "**/*Cli.java",
                "**/LcaDirectSectionSerializer.java",
                "**/LcaNativeChunkDescriptor.java",
                "**/GoldLeafSectionLifecycleManager.java",
                "**/GoldLeafOffHeapBlockSectionBacking.java",
                "**/GoldLeafBlockSectionBacking.java",
                "**/GoldLeafFlatBlockSectionBacking.java",
                "**/GoldLeafDirectBlockSectionBacking.java",
                "**/LcaRegionStorageProvider.java",
                "**/DirectLcaVisualStreamer.java",
                "**/AutosaveLcaPackCoordinator.java",
                "**/EntitySlabTickCoordinator.java",
                "**/RegionEntitySlabState.java",
                "**/RegionEntityTrackerSlab.java",
                "**/EntityOverflowGovernor.java",
                "**/AcquirePoiReachabilityCache.java",
                "**/RegionPoiSpatialIndex.java",
                "**/SectionVoxelTileArena.java",
                "**/ParallelMobEngineCoordinator.java",
                "**/ParallelMobEligibility.java",
                "**/ParallelBrainSensorCoordinator.java",
                "**/ParallelPathfindingCoordinator.java",
                "**/K4PathPlanner.java",
                "**/K4PathMlpModel.java",
                "**/PluginIoPrefetcher.java",
                "**/GoldLeafPrioritizedLcaDictionary.java",
                "**/GoldLeafExplosionTickBatcher.java",
                "**/BrainBitmaskCompiler.java",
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
                "**/StarLightReloadVerifier.java",
                "**/DeferredChunkSectionCodec.java"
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
    tasks.withType<Test>().configureEach {
        finalizedBy(writeInvariantTestReceipt)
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
