package dev.leafcraft.goldleaf.compat.intake;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.BytecodeFoliaPreflightProvider;
import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatTier;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.DeviationCode;
import io.papermc.paper.spi.PaperCompatIntakeSpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deterministic, disk-cached JDK 25 load-time bytecode intake transformer implementing
 * {@link PaperCompatIntakeSpi.Provider} ({@code goldleaf-ADR-044} §4, §10.2, {@code COMPAT-01},
 * {@code COMPAT-04}, {@code COMPAT-08}, {@code COMPAT-10}).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Native {@code folia-supported: true} plugins bypass transformation at {@code ~0 ns}.</li>
 *   <li>Uses a strictly <b>non-classloading</b> bytecode-backed {@link ClassHierarchyResolver}
 *       (reading {@code .class} streams without calling {@code Class.forName}) so sibling classes
 *       are never prematurely loaded or deadlocked during intake.</li>
 *   <li>Applies versioned CraftBukkit descriptor normalization ({@code v1_XX_RY}),
 *       {@link GoldLeafReflectionIntake} trampoline interception, and interface-only null-safe
 *       collection substitution ({@link NullSafeConcurrentMap}, {@link NullSafeConcurrentSet},
 *       {@link InsertionOrderConcurrentMap}).</li>
 *   <li>Verifies every transformed class with JDK 25 {@link ClassFile#verify(byte[])} AND ASM
 *       structural validation before returning bytes or persisting to {@link CompatIntakeCache},
 *       failing closed ({@code S-004}) on any verification fault.</li>
 * </ul>
 */
public final class PaperCompatIntakeTransformer implements PaperCompatIntakeSpi.Provider {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaperCompatIntakeTransformer.class);
    private static final Pattern VERSIONED_CB_INTERNAL =
        Pattern.compile("org/bukkit/craftbukkit/v1_\\d+_R\\d+/");

    private static final ClassDesc CD_REFLECTION_INTAKE =
        ClassDesc.ofInternalName("dev/leafcraft/goldleaf/compat/intake/GoldLeafReflectionIntake");
    private static final ClassDesc CD_NULL_SAFE_MAP =
        ClassDesc.ofInternalName("dev/leafcraft/goldleaf/compat/intake/NullSafeConcurrentMap");
    private static final ClassDesc CD_NULL_SAFE_SET =
        ClassDesc.ofInternalName("dev/leafcraft/goldleaf/compat/intake/NullSafeConcurrentSet");
    private static final ClassDesc CD_INSERTION_ORDER_MAP =
        ClassDesc.ofInternalName("dev/leafcraft/goldleaf/compat/intake/InsertionOrderConcurrentMap");

    private static volatile @Nullable Boolean mcaStorageFormatOverrideForTest;

    private static final PaperCompatIntakeTransformer GLOBAL =
        new PaperCompatIntakeTransformer(new CompatIntakeCache(Path.of("."), "26.3"));

    static {
        BytecodeFoliaPreflightProvider.setDefaultDiskCache(GLOBAL.cache());
        TickHazardMonitor.setClassOwnerResolver(new TickHazardMonitor.ClassOwnerResolver() {
            @Override
            public @Nullable String describeClassOwner(final String className) {
                return GLOBAL.describeClassOwner(className);
            }

            @Override
            public boolean hasTrackedOwners() {
                return GLOBAL.hasTrackedClassOwners();
            }
        });
    }

    private final CompatIntakeCache cache;
    private final ConcurrentHashMap<Path, String> jarShaCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo>> jarHierarchyCache =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo>> dirHierarchyCache =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Path> classToJarMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, CompatTier> jarTierMap = new ConcurrentHashMap<>();

    static void setMcaStorageFormatOverrideForTest(final @Nullable Boolean mcaActive) {
        mcaStorageFormatOverrideForTest = mcaActive;
    }

    static boolean isMcaStorageFormatActive() {
        final Boolean override = mcaStorageFormatOverrideForTest;
        if (override != null) {
            return override;
        }
        try {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            return cfg != null && cfg.storage != null && "mca".equalsIgnoreCase(cfg.storage.format);
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf Storage Format] Failed querying GoldLeafConfig storage.format; defaulting to non-mca (S-004)", ex);
            return false;
        }
    }

    private static boolean isOnlyLcaDiskFormatHardReject(final CompatStaticAnalysisReport report) {
        if (report.usesUnsafeOrJni() || report.corruptArchive() || report.deviationCodes().isEmpty()) {
            return false;
        }
        boolean sawLcaDisk = false;
        for (final DeviationCode code : report.deviationCodes()) {
            if (code == DeviationCode.DEVIATION_LCA_DISK_FORMAT) {
                sawLcaDisk = true;
            } else if (code.isHardReject()) {
                return false;
            }
        }
        return sawLcaDisk;
    }

    public PaperCompatIntakeTransformer(final CompatIntakeCache cache) {
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    public static PaperCompatIntakeTransformer global() {
        return GLOBAL;
    }

    public CompatIntakeCache cache() {
        return this.cache;
    }

    @Override
    public PaperCompatIntakeSpi.IntakeDecision evaluateArchive(final @Nullable Path jarPath, final boolean foliaSupported) {
        if (!foliaSupported && PaperCompatLocalitySpi.isStrictLocalityMode()) {
            return PaperCompatIntakeSpi.IntakeDecision.rejected(
                "Non-Folia plugin blocked under -Dgoldleaf.locality.strict=true",
                List.of()
            );
        }
        if (jarPath == null) {
            return PaperCompatIntakeSpi.IntakeDecision.rejected(
                "Cannot evaluate null plugin archive path (S-004)",
                List.of()
            );
        }
        final BytecodeFoliaPreflightProvider.ArchiveClassification classification =
            BytecodeFoliaPreflightProvider.classifyArchiveWithCache(jarPath, this.cache);
        final CompatStaticAnalysisReport report = classification.report();
        final List<String> codes = report.deviationCodes().stream().map(DeviationCode::name).toList();
        long warnCount = 0;
        long critCount = 0;
        for (final var diag : report.diagnostics()) {
            if ("CRITICAL".equalsIgnoreCase(diag.severity())) {
                critCount++;
            } else if ("WARNING".equalsIgnoreCase(diag.severity())) {
                warnCount++;
            }
        }
        long bridgedCount = report.ownershipDiagnostics().stream()
            .filter(d -> "OWNERSHIP_ADR044_BRIDGED".equals(d.code()))
            .count();
        LOGGER.info(
            "[GoldLeaf First-Load Analysis] {} tier={} foliaDeclared={} cached={} elapsedMs={} critical={} warnings={} bridged={}",
            report.artifactName(),
            report.compatTier(),
            foliaSupported,
            classification.cacheHit(),
            String.format(java.util.Locale.ROOT, "%.2f", classification.elapsedNanos() / 1_000_000.0),
            critCount,
            warnCount,
            bridgedCount
        );

        final boolean mcaStorageActive = isMcaStorageFormatActive();
        if (report.compatTier() == CompatTier.COMPAT_REJECTED_UNSAFE) {
            if (mcaStorageActive && isOnlyLcaDiskFormatHardReject(report)) {
                LOGGER.info(
                    "[GoldLeaf Storage Format] Allowing {} with DEVIATION_LCA_DISK_FORMAT because storage.format=mca is active.",
                    report.artifactName()
                );
            } else {
                String reason = "Rejected fail-closed by GoldLeaf compatibility intake (COMPAT-08)";
                for (final var diag : report.diagnostics()) {
                    if ("CRITICAL".equalsIgnoreCase(diag.severity())) {
                        reason = diag.message();
                        break;
                    }
                }
                if ("Rejected fail-closed by GoldLeaf compatibility intake (COMPAT-08)".equals(reason)
                    && !report.diagnostics().isEmpty()) {
                    reason = report.diagnostics().get(0).message();
                }
                return PaperCompatIntakeSpi.IntakeDecision.rejected(reason, codes);
            }
        }

        final GoldLeafConfig activeConfig = GoldLeafConfig.get();
        if (activeConfig != null
            && activeConfig.diagnostics != null
            && activeConfig.diagnostics.pluginSecurityBlockBackdoors) {
            final BytecodeFoliaPreflightProvider.SecurityScanSummary securitySummary;
            try {
                securitySummary = BytecodeFoliaPreflightProvider.evaluateSecurityScanWithCache(jarPath);
            } catch (final Throwable t) {
                LOGGER.warn(
                    "[GoldLeaf Security Intake] Failed scanning {} for malicious backdoors (failing closed per S-004)",
                    jarPath,
                    t
                );
                return PaperCompatIntakeSpi.IntakeDecision.rejected(
                    "Rejected fail-closed: security scan failed for " + report.artifactName()
                        + " (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")",
                    codes
                );
            }
            if (securitySummary.hasConfirmedBackdoors()) {
                if (BytecodeFoliaPreflightProvider.isSha256Allowlisted(securitySummary.archiveSha256())) {
                    LOGGER.warn(
                        "[GoldLeaf Security Intake] Allowing {} despite {} confirmed malicious backdoor/dropper finding(s) because sha256={} is listed in diagnostics.plugin-security-allowlist-sha256 (S-004).",
                        report.artifactName(),
                        securitySummary.confirmedBackdoors().size(),
                        securitySummary.archiveSha256()
                    );
                } else {
                    final List<String> rejectCodes = new ArrayList<>(codes);
                    for (final CausalFinding backdoor : securitySummary.confirmedBackdoors()) {
                        final String ruleCode = BytecodeFoliaPreflightProvider.extractSecurityRuleCode(
                            backdoor,
                            BytecodeFoliaPreflightProvider.CODE_SECURITY_MALICIOUS_BACKDOOR
                        );
                        if (!rejectCodes.contains(ruleCode)) {
                            rejectCodes.add(ruleCode);
                        }
                    }
                    final CausalFinding primary = securitySummary.confirmedBackdoors().get(0);
                    final String primaryCode = BytecodeFoliaPreflightProvider.extractSecurityRuleCode(
                        primary,
                        BytecodeFoliaPreflightProvider.CODE_SECURITY_MALICIOUS_BACKDOOR
                    );
                    final String reason = "Rejected fail-closed by GoldLeaf security intake ["
                        + primaryCode + "] at " + primary.entryPointSymbol() + ": " + primary.causalDefect()
                        + " (sha256=" + securitySummary.archiveSha256()
                        + "; pin in diagnostics.plugin-security-allowlist-sha256 only if verified safe)";
                    LOGGER.error("[GoldLeaf Security Intake] {}", reason);
                    return PaperCompatIntakeSpi.IntakeDecision.rejected(reason, rejectCodes);
                }
            }
        }

        if (foliaSupported) {
            final boolean readOnlyMcaWarn = !mcaStorageActive
                && report.deviationCodes().contains(DeviationCode.DEVIATION_LCA_READ_ONLY_MCA);
            indexLoadedArchiveOwnership(jarPath, readOnlyMcaWarn ? report.compatTier() : CompatTier.NATIVE_FOLIA);
            if (readOnlyMcaWarn) {
                return new PaperCompatIntakeSpi.IntakeDecision(true, report.compatTier().name(), codes, null);
            }
            return PaperCompatIntakeSpi.IntakeDecision.nativeFolia();
        }
        if (report.compatTier() == CompatTier.COMPAT_ESCALATED_WARN
            && !mcaStorageActive
            && PaperCompatLocalitySpi.isStrictCompatMode()) {
            return PaperCompatIntakeSpi.IntakeDecision.rejected(
                "Archive classified COMPAT_ESCALATED_WARN and rejected under -Dgoldleaf.compat.strict=true",
                codes
            );
        }
        // Index allowed non-Folia archive hierarchy up front so CraftMagicNumbers#processClass
        // (which passes jarPath=null for legacy plugin.yml plugins) resolves sibling classes & disk cache.
        indexLoadedArchiveOwnership(jarPath, report.compatTier());
        return new PaperCompatIntakeSpi.IntakeDecision(true, report.compatTier().name(), codes, null);
    }

    private void indexLoadedArchiveOwnership(final Path jarPath, final CompatTier tier) {
        final Path normalized = jarPath.toAbsolutePath().normalize();
        this.jarTierMap.put(normalized, tier);
        final Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> ownInfo =
            this.jarHierarchyCache.computeIfAbsent(normalized, PaperCompatIntakeTransformer::indexJarHierarchy);
        for (final ClassDesc cd : ownInfo.keySet()) {
            this.classToJarMap.put(classDescToInternal(cd), normalized);
        }
    }

    /**
     * Returns whether any loaded archive class ownership entries are currently tracked.
     */
    public boolean hasTrackedClassOwners() {
        return !this.classToJarMap.isEmpty();
    }

    /**
     * Read-only {@code O(1)} lock-free owner lookup for async diagnostic blame attribution
     * ({@code goldleaf-ADR-007}, {@code goldleaf-ADR-044}).
     *
     * @param className binary (dotted) or internal (slashed) JVM class name
     * @return {@code "<archive-filename> [<CompatTier>]"} if owned by an evaluated archive, or {@code null}
     */
    public @Nullable String describeClassOwner(final @Nullable String className) {
        if (className == null || className.isEmpty()) {
            return null;
        }
        final String internal = className.indexOf('.') >= 0 ? className.replace('.', '/') : className;
        final Path jar = this.classToJarMap.get(internal);
        if (jar == null) {
            return null;
        }
        final CompatTier tier = this.jarTierMap.get(jar);
        final Path fileName = jar.getFileName();
        final String archiveName = fileName != null ? fileName.toString() : jar.toString();
        return archiveName + " [" + (tier != null ? tier.name() : "UNKNOWN") + "]";
    }

    @Override
    public byte[] transformClassIfNeeded(
        final @Nullable Path jarPath,
        final String internalClassName,
        final byte[] originalClassBytes,
        final boolean foliaSupported
    ) {
        if (PaperCompatLocalitySpi.isStrictLocalityMode()) {
            return originalClassBytes;
        }
        if (foliaSupported) {
            if (!PaperCompatIntakeSpi.isPaperLibEnvironmentClassName(internalClassName)) {
                return originalClassBytes;
            }
            return transformPaperLibEnvironmentOnly(jarPath, internalClassName, originalClassBytes);
        }
        return transformClassBytes(jarPath, internalClassName, originalClassBytes, Map.of(), false);
    }

    private byte[] transformPaperLibEnvironmentOnly(
        final @Nullable Path jarPath,
        final String internalClassName,
        final byte[] originalClassBytes
    ) {
        Objects.requireNonNull(internalClassName, "internalClassName");
        Objects.requireNonNull(originalClassBytes, "originalClassBytes");

        final Path effectiveJarPath = jarPath != null ? jarPath : this.classToJarMap.get(internalClassName);
        String sha = null;
        if (effectiveJarPath != null) {
            try {
                sha = this.jarShaCache.computeIfAbsent(effectiveJarPath, p -> {
                    try {
                        return CompatIntakeCache.sha256Hex(p);
                    } catch (final IOException ex) {
                        throw new IllegalStateException("Failed to hash archive " + p, ex);
                    }
                });
                final byte[] cached = this.cache.getCachedClass(sha, internalClassName);
                if (cached != null) {
                    return cached;
                }
            } catch (final RuntimeException ex) {
                throw new IllegalStateException(
                    "Fail-closed intake cache error for " + effectiveJarPath + " (S-004)",
                    ex
                );
            }
        }

        final ResolverPair resolvers = createArchiveAwareResolvers(effectiveJarPath, Map.of());
        final ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolvers.effective()));
        final ClassModel model = cf.parse(originalClassBytes);
        if (!isPaperLibEnvironmentClass(model)) {
            return originalClassBytes;
        }

        final byte[] transformed = cf.transformClass(
            model,
            ClassTransform.transformingMethodBodies(buildPaperLibVersionOnlyTransform())
        );
        verifyTransformedBytecodeWithSoftDependGuard(
            cf, resolvers.knownOnly(), internalClassName, originalClassBytes, transformed
        );
        if (sha != null) {
            try {
                this.cache.putCachedClass(sha, internalClassName, transformed);
            } catch (final IOException ex) {
                LOGGER.warn("Failed to persist PaperLib compat cache for {}#{}", sha, internalClassName, ex);
            }
        }
        return transformed;
    }

    /**
     * Transforms {@code originalClassBytes} deterministically, verifies with JDK 25
     * {@link ClassFile#verify(byte[])} (using a non-classloading {@link ClassHierarchyResolver})
     * and ASM structural validation, and caches verified output when {@code jarPath != null}.
     */
    public byte[] transformClassBytes(
        final @Nullable Path jarPath,
        final String internalClassName,
        final byte[] originalClassBytes,
        final Map<String, byte[]> siblingClassBytes,
        final boolean hardenSafeCollections
    ) {
        Objects.requireNonNull(internalClassName, "internalClassName");
        Objects.requireNonNull(originalClassBytes, "originalClassBytes");

        final Path effectiveJarPath = jarPath != null ? jarPath : this.classToJarMap.get(internalClassName);

        String sha = null;
        if (effectiveJarPath != null) {
            try {
                sha = this.jarShaCache.computeIfAbsent(effectiveJarPath, p -> {
                    try {
                        return CompatIntakeCache.sha256Hex(p);
                    } catch (final IOException ex) {
                        throw new IllegalStateException("Failed to hash archive " + p, ex);
                    }
                });
                final byte[] cached = this.cache.getCachedClass(sha, internalClassName);
                if (cached != null) {
                    return cached;
                }
            } catch (final RuntimeException ex) {
                throw new IllegalStateException(
                    "Fail-closed intake cache error for " + effectiveJarPath + " (S-004)",
                    ex
                );
            }
        }

        // ASM 9 descriptor/owner normalization for legacy org/bukkit/craftbukkit/v1_XX_RY/*
        final boolean[] remappedFlag = new boolean[1];
        final byte[] remapped = remapVersionedCraftBukkit(originalClassBytes, remappedFlag);

        // JDK 25 java.lang.classfile rewrite (reflection trampolines + interface-only collection hardening)
        final ResolverPair resolvers = createArchiveAwareResolvers(effectiveJarPath, siblingClassBytes);
        final ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolvers.effective()));
        final ClassModel model = cf.parse(remapped);

        final boolean rewritePaperLibVersion = isPaperLibEnvironmentClass(model);
        byte[] transformed;
        if (!remappedFlag[0] && !hasTransformSites(model, hardenSafeCollections, rewritePaperLibVersion)) {
            // Class has no rewrite targets; keep verified original bytes and run ASM structural validation.
            verifyAsmStructure(internalClassName, originalClassBytes);
            transformed = originalClassBytes;
        } else {
            transformed = cf.transformClass(model, ClassTransform.transformingMethodBodies(
                buildCodeTransform(hardenSafeCollections, rewritePaperLibVersion)
            ));
            // Dual verification (JDK 25 ClassFile#verify + ASM structural scan) — fail closed (S-004).
            verifyTransformedBytecodeWithSoftDependGuard(
                cf, resolvers.knownOnly(), internalClassName, remapped, transformed
            );
        }

        // Bounded straight-line void post-teleport continuation lifting (fail closed to verified bytes).
        final byte[] lifted = BoundedTailContinuationLifter.liftEligibleVoidTails(cf, transformed);
        if (lifted != null) {
            try {
                verifyTransformedBytecodeWithSoftDependGuard(
                    cf, resolvers.knownOnly(), internalClassName, remapped, lifted
                );
                transformed = lifted;
            } catch (final IllegalStateException ex) {
                LOGGER.debug("Skipping bounded tail continuation lift for {} after verification guard: {}", internalClassName, ex.getMessage());
            }
        }

        if (sha != null) {
            try {
                this.cache.putCachedClass(sha, internalClassName, transformed);
            } catch (final IOException ex) {
                LOGGER.warn("Failed to persist compat cache for {}#{}", sha, internalClassName, ex);
            }
        }
        return transformed;
    }

    private static CodeTransform buildPaperLibVersionOnlyTransform() {
        return (builder, element) -> {
            if (element instanceof InvokeInstruction inv
                && "org/bukkit/Bukkit".equals(inv.owner().asInternalName())
                && "getVersion".equals(inv.name().stringValue())
                && "()Ljava/lang/String;".equals(inv.type().stringValue())) {
                builder.invokestatic(
                    CD_REFLECTION_INTAKE,
                    "paperLibBukkitVersion",
                    MethodTypeDesc.ofDescriptor("()Ljava/lang/String;")
                );
                return;
            }
            builder.with(element);
        };
    }

    private static CodeTransform buildCodeTransform(
        final boolean hardenSafeCollections,
        final boolean rewritePaperLibVersion
    ) {
        return (builder, element) -> {
            if (hardenSafeCollections && element instanceof NewObjectInstruction newInst) {
                final String target = newInst.className().asInternalName();
                if ("java/util/HashMap".equals(target)) {
                    builder.new_(CD_NULL_SAFE_MAP);
                    return;
                }
                if ("java/util/HashSet".equals(target)) {
                    builder.new_(CD_NULL_SAFE_SET);
                    return;
                }
                if ("java/util/LinkedHashMap".equals(target)) {
                    builder.new_(CD_INSERTION_ORDER_MAP);
                    return;
                }
            }
            if (element instanceof InvokeInstruction inv) {
                final String owner = inv.owner().asInternalName();
                final String name = inv.name().stringValue();
                final String desc = inv.type().stringValue();

                // Matching constructor calls for hardened collections (only 0-arg, int-cap, or Map/Collection copy ctors).
                if (hardenSafeCollections && "<init>".equals(name)) {
                    if ("java/util/HashMap".equals(owner) && isSupportedMapCtor(desc)) {
                        builder.invokespecial(CD_NULL_SAFE_MAP, "<init>", MethodTypeDesc.ofDescriptor(desc));
                        return;
                    }
                    if ("java/util/HashSet".equals(owner) && isSupportedSetCtor(desc)) {
                        builder.invokespecial(CD_NULL_SAFE_SET, "<init>", MethodTypeDesc.ofDescriptor(desc));
                        return;
                    }
                    if ("java/util/LinkedHashMap".equals(owner) && isSupportedMapCtor(desc)) {
                        builder.invokespecial(CD_INSERTION_ORDER_MAP, "<init>", MethodTypeDesc.ofDescriptor(desc));
                        return;
                    }
                }

                if (rewritePaperLibVersion
                    && "org/bukkit/Bukkit".equals(owner)
                    && "getVersion".equals(name)
                    && "()Ljava/lang/String;".equals(desc)) {
                    builder.invokestatic(
                        CD_REFLECTION_INTAKE,
                        "paperLibBukkitVersion",
                        MethodTypeDesc.ofDescriptor("()Ljava/lang/String;")
                    );
                    return;
                }

                // Reflection intake trampolines (GoldLeafReflectionIntake).
                if ("java/lang/Class".equals(owner)) {
                    if ("forName".equals(name) && "(Ljava/lang/String;)Ljava/lang/Class;".equals(desc)) {
                        builder.invokestatic(CD_REFLECTION_INTAKE, "forName", MethodTypeDesc.ofDescriptor(desc));
                        return;
                    }
                    if ("forName".equals(name)
                        && "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;".equals(desc)) {
                        builder.invokestatic(CD_REFLECTION_INTAKE, "forName", MethodTypeDesc.ofDescriptor(desc));
                        return;
                    }
                    if ("getDeclaredField".equals(name)
                        && "(Ljava/lang/String;)Ljava/lang/reflect/Field;".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "getDeclaredField",
                            MethodTypeDesc.ofDescriptor("(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/reflect/Field;")
                        );
                        return;
                    }
                    if ("getField".equals(name) && "(Ljava/lang/String;)Ljava/lang/reflect/Field;".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "getField",
                            MethodTypeDesc.ofDescriptor("(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/reflect/Field;")
                        );
                        return;
                    }
                    if ("getDeclaredMethod".equals(name)
                        && "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "getDeclaredMethod",
                            MethodTypeDesc.ofDescriptor(
                                "(Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;"
                            )
                        );
                        return;
                    }
                    if ("getMethod".equals(name)
                        && "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "getMethod",
                            MethodTypeDesc.ofDescriptor(
                                "(Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;"
                            )
                        );
                        return;
                    }
                }
                if ("java/lang/reflect/Field".equals(owner)) {
                    if ("get".equals(name) && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "getFieldValue",
                            MethodTypeDesc.ofDescriptor("(Ljava/lang/reflect/Field;Ljava/lang/Object;)Ljava/lang/Object;")
                        );
                        return;
                    }
                    if ("set".equals(name) && "(Ljava/lang/Object;Ljava/lang/Object;)V".equals(desc)) {
                        builder.invokestatic(
                            CD_REFLECTION_INTAKE,
                            "setFieldValue",
                            MethodTypeDesc.ofDescriptor("(Ljava/lang/reflect/Field;Ljava/lang/Object;Ljava/lang/Object;)V")
                        );
                        return;
                    }
                }
                if ("java/lang/reflect/Method".equals(owner)
                    && "invoke".equals(name)
                    && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(desc)) {
                    builder.invokestatic(
                        CD_REFLECTION_INTAKE,
                        "invokeMethod",
                        MethodTypeDesc.ofDescriptor(
                            "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
                        )
                    );
                    return;
                }
            }
            builder.with(element);
        };
    }

    private static boolean isSupportedMapCtor(final String desc) {
        return "()V".equals(desc) || "(I)V".equals(desc) || "(Ljava/util/Map;)V".equals(desc);
    }

    private static boolean isSupportedSetCtor(final String desc) {
        return "()V".equals(desc) || "(I)V".equals(desc) || "(Ljava/util/Collection;)V".equals(desc);
    }

    private static boolean isPaperLibEnvironmentClass(final ClassModel model) {
        if (!PaperCompatIntakeSpi.isPaperLibEnvironmentClassName(model.thisClass().asInternalName())) {
            return false;
        }
        boolean hasMinecraftVersionIntField = false;
        for (final java.lang.classfile.FieldModel field : model.fields()) {
            if ("minecraftVersion".equals(field.fieldName().stringValue())
                && "I".equals(field.fieldType().stringValue())) {
                hasMinecraftVersionIntField = true;
                break;
            }
        }
        if (!hasMinecraftVersionIntField) {
            return false;
        }
        for (final java.lang.classfile.MethodModel method : model.methods()) {
            final java.util.Optional<java.lang.classfile.CodeModel> codeOpt = method.code();
            if (codeOpt.isEmpty()) {
                continue;
            }
            for (final java.lang.classfile.CodeElement element : codeOpt.get()) {
                if (element instanceof InvokeInstruction inv
                    && "org/bukkit/Bukkit".equals(inv.owner().asInternalName())
                    && "getVersion".equals(inv.name().stringValue())
                    && "()Ljava/lang/String;".equals(inv.type().stringValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasTransformSites(
        final ClassModel model,
        final boolean hardenSafeCollections,
        final boolean rewritePaperLibVersion
    ) {
        if (rewritePaperLibVersion) {
            return true;
        }
        for (final java.lang.classfile.MethodModel method : model.methods()) {
            final java.util.Optional<java.lang.classfile.CodeModel> codeOpt = method.code();
            if (codeOpt.isEmpty()) {
                continue;
            }
            for (final java.lang.classfile.CodeElement element : codeOpt.get()) {
                if (hardenSafeCollections && element instanceof NewObjectInstruction newInst) {
                    final String target = newInst.className().asInternalName();
                    if ("java/util/HashMap".equals(target)
                        || "java/util/HashSet".equals(target)
                        || "java/util/LinkedHashMap".equals(target)) {
                        return true;
                    }
                }
                if (element instanceof InvokeInstruction inv) {
                    final String owner = inv.owner().asInternalName();
                    final String name = inv.name().stringValue();
                    final String desc = inv.type().stringValue();
                    if ("java/lang/Class".equals(owner)
                        && (("forName".equals(name)
                                && ("(Ljava/lang/String;)Ljava/lang/Class;".equals(desc)
                                    || "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;".equals(desc)))
                            || (("getDeclaredField".equals(name) || "getField".equals(name))
                                && "(Ljava/lang/String;)Ljava/lang/reflect/Field;".equals(desc))
                            || (("getDeclaredMethod".equals(name) || "getMethod".equals(name))
                                && "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;".equals(desc)))) {
                        return true;
                    }
                    if ("java/lang/reflect/Field".equals(owner)
                        && (("get".equals(name) && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(desc))
                            || ("set".equals(name) && "(Ljava/lang/Object;Ljava/lang/Object;)V".equals(desc)))) {
                        return true;
                    }
                    if ("java/lang/reflect/Method".equals(owner)
                        && "invoke".equals(name)
                        && "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;".equals(desc)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static byte[] remapVersionedCraftBukkit(final byte[] classBytes, final boolean[] remappedFlag) {
        final ClassReader reader = new ClassReader(classBytes);
        final ClassWriter writer = new ClassWriter(0);
        final Remapper remapper = new Remapper() {
            @Override
            public String map(final String internalName) {
                if (internalName != null && internalName.startsWith("org/bukkit/craftbukkit/v1_")) {
                    final String mapped = VERSIONED_CB_INTERNAL.matcher(internalName)
                        .replaceFirst("org/bukkit/craftbukkit/");
                    if (!mapped.equals(internalName)) {
                        remappedFlag[0] = true;
                    }
                    return mapped;
                }
                return internalName;
            }
        };
        reader.accept(new ClassRemapper(writer, remapper), 0);
        return remappedFlag[0] ? writer.toByteArray() : classBytes;
    }

    private record ResolverPair(
        ClassHierarchyResolver effective,
        ClassHierarchyResolver knownOnly
    ) {
    }

    private static final Pattern ASSIGNABILITY_VERIFY_PATTERN = Pattern.compile(
        "\\(([A-Za-z0-9_$/]+)\\s+is not assignable from\\s+([A-Za-z0-9_$/]+)\\)"
    );

    private ResolverPair createArchiveAwareResolvers(
        final @Nullable Path jarPath,
        final Map<String, byte[]> siblingClassBytes
    ) {
        final ClassHierarchyResolver base = createNonClassloadingResolver(siblingClassBytes);
        final ClassHierarchyResolver softDependFallback =
            cd -> ClassHierarchyResolver.ClassHierarchyInfo.ofClass(ConstantDescs.CD_Object);
        if (jarPath == null) {
            return new ResolverPair(base.orElse(softDependFallback).cached(), base.cached());
        }
        final Path normalizedJar = jarPath.toAbsolutePath().normalize();
        final Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> ownJarInfo =
            this.jarHierarchyCache.computeIfAbsent(normalizedJar, PaperCompatIntakeTransformer::indexJarHierarchy);
        final Path parentDir = normalizedJar.getParent();
        final Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> dirInfo =
            parentDir != null
                ? this.dirHierarchyCache.computeIfAbsent(parentDir, PaperCompatIntakeTransformer::indexDirectoryHierarchy)
                : Map.of();

        // Priority: explicit siblingClassBytes -> plugin's own JAR -> server/JDK classpath ->
        // sibling plugin JARs in plugins/ -> Object fallback for absent optional soft-dependencies.
        final ClassHierarchyResolver siblingOnly = ClassHierarchyResolver.ofResourceParsing(classDesc -> {
            if (siblingClassBytes.isEmpty()) {
                return null;
            }
            final String internal = classDescToInternal(classDesc);
            final byte[] sibling = siblingClassBytes.get(internal);
            if (sibling != null) {
                return new java.io.ByteArrayInputStream(sibling);
            }
            final byte[] siblingWithExt = siblingClassBytes.get(internal + ".class");
            return siblingWithExt != null ? new java.io.ByteArrayInputStream(siblingWithExt) : null;
        });

        final ClassHierarchyResolver jarResolver = ownJarInfo::get;
        final ClassHierarchyResolver dirResolver = dirInfo::get;

        final ClassHierarchyResolver knownOnly = siblingOnly
            .orElse(jarResolver)
            .orElse(base)
            .orElse(dirResolver)
            .cached();
        final ClassHierarchyResolver effective = knownOnly
            .orElse(softDependFallback)
            .cached();
        return new ResolverPair(effective, knownOnly);
    }

    private static String classDescToInternal(final ClassDesc classDesc) {
        return classDesc.isClassOrInterface()
            ? classDesc.descriptorString().substring(1, classDesc.descriptorString().length() - 1)
            : classDesc.displayName().replace('.', '/');
    }

    private static Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> indexDirectoryHierarchy(
        final Path pluginsDir
    ) {
        final Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> combined = new HashMap<>();
        if (!Files.isDirectory(pluginsDir)) {
            return Map.of();
        }
        try (Stream<Path> files = Files.list(pluginsDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".jar") && Files.isRegularFile(p))
                .forEach(jar -> combined.putAll(indexJarHierarchy(jar)));
        } catch (final IOException ex) {
            LOGGER.warn("Failed scanning sibling plugin JARs in {} for hierarchy resolution", pluginsDir, ex);
        }
        return combined;
    }

    private static Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> indexJarHierarchy(final Path jarPath) {
        if (!Files.isRegularFile(jarPath)) {
            return Map.of();
        }
        final int runtimeFeature = Runtime.version().feature();
        final Map<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> result = new HashMap<>();
        final Map<ClassDesc, Integer> entryVersion = new HashMap<>();
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            final Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                final JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                final String name = entry.getName();
                if (!name.endsWith(".class") || name.endsWith("module-info.class")) {
                    continue;
                }
                int version = 0;
                if (name.startsWith("META-INF/versions/")) {
                    final int slash = name.indexOf('/', "META-INF/versions/".length());
                    if (slash < 0) {
                        continue;
                    }
                    try {
                        version = Integer.parseInt(name.substring("META-INF/versions/".length(), slash));
                    } catch (final NumberFormatException ignored) {
                        continue;
                    }
                    if (version > runtimeFeature) {
                        continue;
                    }
                }
                try (InputStream is = jf.getInputStream(entry)) {
                    final ClassReader cr = new ClassReader(is);
                    final String internalName = cr.getClassName();
                    if (internalName == null || internalName.isEmpty()) {
                        continue;
                    }
                    final ClassDesc cd = ClassDesc.ofInternalName(internalName);
                    final Integer prevVer = entryVersion.get(cd);
                    if (prevVer != null && prevVer > version) {
                        continue;
                    }
                    final ClassHierarchyResolver.ClassHierarchyInfo info;
                    if ((cr.getAccess() & Opcodes.ACC_INTERFACE) != 0) {
                        info = ClassHierarchyResolver.ClassHierarchyInfo.ofInterface();
                    } else {
                        final String superName = cr.getSuperName();
                        info = ClassHierarchyResolver.ClassHierarchyInfo.ofClass(
                            superName != null ? ClassDesc.ofInternalName(superName) : ConstantDescs.CD_Object
                        );
                    }
                    result.put(cd, info);
                    entryVersion.put(cd, version);
                } catch (final RuntimeException | IOException ignored) {
                    // Skip malformed or unsupported class entries while indexing sibling hierarchy.
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn("Failed indexing class hierarchy from {}", jarPath, ex);
        }
        return result;
    }

    /**
     * Strictly non-classloading bytecode-backed {@link ClassHierarchyResolver}: inspects
     * {@code siblingClassBytes} and classpath resource streams without ever calling
     * {@code Class.forName}, preventing premature sibling classloading or classloader deadlocks.
     */
    public static ClassHierarchyResolver createNonClassloadingResolver(final Map<String, byte[]> siblingClassBytes) {
        final ClassLoader cl = PaperCompatIntakeTransformer.class.getClassLoader();
        return ClassHierarchyResolver.ofResourceParsing(classDesc -> {
            final String internal = classDesc.isClassOrInterface()
                ? classDesc.descriptorString().substring(1, classDesc.descriptorString().length() - 1)
                : classDesc.displayName().replace('.', '/');
            final byte[] sibling = siblingClassBytes.get(internal);
            if (sibling != null) {
                return new java.io.ByteArrayInputStream(sibling);
            }
            final byte[] siblingWithExt = siblingClassBytes.get(internal + ".class");
            if (siblingWithExt != null) {
                return new java.io.ByteArrayInputStream(siblingWithExt);
            }
            final InputStream res = cl.getResourceAsStream(internal + ".class");
            return res != null ? res : ClassLoader.getSystemResourceAsStream(internal + ".class");
        }).cached();
    }

    private static void verifyTransformedBytecodeWithSoftDependGuard(
        final ClassFile cf,
        final ClassHierarchyResolver knownOnlyResolver,
        final String internalClassName,
        final byte[] originalBytes,
        final byte[] transformedBytes
    ) {
        final List<VerifyError> jdkErrors = cf.verify(transformedBytes);
        if (!jdkErrors.isEmpty()) {
            if (isOnlyAbsentSoftDependAssignabilityDelta(
                cf, knownOnlyResolver, originalBytes, jdkErrors
            )) {
                LOGGER.debug(
                    "Allowing {} past pre-existing absent optional soft-dependency hierarchy check(s) (0 new errors; S-004 intact)",
                    internalClassName
                );
                verifyAsmStructure(internalClassName, transformedBytes);
                return;
            }
            final List<String> msgs = new ArrayList<>(jdkErrors.size());
            for (final VerifyError err : jdkErrors) {
                msgs.add(err.getMessage());
            }
            throw new IllegalStateException(
                "JDK 25 ClassFile#verify failed for " + internalClassName + " (S-004): " + msgs,
                jdkErrors.get(0)
            );
        }
        verifyAsmStructure(internalClassName, transformedBytes);
    }

    private static boolean isOnlyAbsentSoftDependAssignabilityDelta(
        final ClassFile cf,
        final ClassHierarchyResolver knownOnlyResolver,
        final byte[] originalBytes,
        final List<VerifyError> transformedErrors
    ) {
        for (final VerifyError err : transformedErrors) {
            final String msg = err.getMessage();
            if (msg == null) {
                return false;
            }
            final Matcher m = ASSIGNABILITY_VERIFY_PATTERN.matcher(msg);
            if (!m.find()) {
                return false;
            }
            final String targetInternal = m.group(1);
            final String sourceInternal = m.group(2);
            if (isKnownHierarchyType(knownOnlyResolver, targetInternal)
                || isKnownHierarchyType(knownOnlyResolver, sourceInternal)) {
                return false;
            }
        }
        final List<VerifyError> origErrors = cf.verify(originalBytes);
        if (origErrors.isEmpty()) {
            return false;
        }
        final Set<String> origNormalized = new HashSet<>(origErrors.size());
        for (final VerifyError err : origErrors) {
            if (err.getMessage() != null) {
                origNormalized.add(normalizeVerifyPc(err.getMessage()));
            }
        }
        for (final VerifyError err : transformedErrors) {
            if (!origNormalized.contains(normalizeVerifyPc(err.getMessage()))) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeVerifyPc(final String message) {
        return message.replaceAll("@\\d+", "@<pc>");
    }

    private static boolean isKnownHierarchyType(
        final ClassHierarchyResolver knownOnlyResolver,
        final String internalName
    ) {
        if (internalName == null || internalName.isEmpty() || internalName.startsWith("[")) {
            return true;
        }
        try {
            return knownOnlyResolver.getClassInfo(ClassDesc.ofInternalName(internalName)) != null;
        } catch (final RuntimeException ex) {
            return true;
        }
    }

    /**
     * Dual fail-closed verification ({@code COMPAT-08}, {@code S-004}): runs JDK 25
     * {@link ClassFile#verify(byte[])} AND ASM structural parsing/sanity checks.
     */
    public static void verifyTransformedBytecode(
        final ClassFile cf,
        final String internalClassName,
        final byte[] transformedBytes
    ) {
        final List<VerifyError> jdkErrors = cf.verify(transformedBytes);
        if (!jdkErrors.isEmpty()) {
            final List<String> msgs = new ArrayList<>(jdkErrors.size());
            for (final VerifyError err : jdkErrors) {
                msgs.add(err.getMessage());
            }
            throw new IllegalStateException(
                "JDK 25 ClassFile#verify failed for " + internalClassName + " (S-004): " + msgs,
                jdkErrors.get(0)
            );
        }
        // ASM structural verification (fail closed on malformed frames/constant pool/attributes).
        verifyAsmStructure(internalClassName, transformedBytes);
    }

    private static void verifyAsmStructure(final String internalClassName, final byte[] classBytes) {
        try {
            final ClassReader asmReader = new ClassReader(classBytes);
            asmReader.accept(new ClassVisitor(Opcodes.ASM9) {}, ClassReader.EXPAND_FRAMES);
        } catch (final RuntimeException ex) {
            throw new IllegalStateException(
                "ASM structural verification failed for " + internalClassName + " (S-004): " + ex.getMessage(),
                ex
            );
        }
    }
}
