package dev.leafcraft.goldleaf.compat.intake;

import io.papermc.paper.spi.PaperCompatStatusSpi;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Type-safe dynamic reflection and {@link MethodHandle} intake trampoline
 * ({@code goldleaf-ADR-044} §4.2, {@code COMPAT-04}, {@code COMPAT-08}, {@code S-004}).
 *
 * <p>Intercepts {@code Class#forName}, {@code Class#getDeclaredField}/{@code getField},
 * {@code Class#getDeclaredMethod}/{@code getMethod}, {@code Field#get}/{@code set},
 * {@code Method#invoke}, and {@code MethodHandles.Lookup#find*} inside transformed non-Folia
 * plugin classes:</p>
 * <ul>
 *   <li>Normalizes legacy versioned CraftBukkit names ({@code org.bukkit.craftbukkit.v1_XX_RY.*})
 *       to unobfuscated {@code 26.3+} names.</li>
 *   <li>Returns bytecode-verifiable sentinel {@link Field}/{@link Method} handles anchored on
 *       {@link GoldLeafVirtualMemberAnchor} for mapped single-threaded Paper internals, dispatching
 *       them onto {@link PaperCompatStatusSpi} or non-blocking queues in {@code O(1)}.</li>
 *   <li>Fails closed ({@link SecurityException}, {@code S-004}) on reflective access targeting
 *       protected Folia regionizer, sparse {@code .lca}, or zero-alloc {@code Connection} internals.</li>
 * </ul>
 */
public final class GoldLeafReflectionIntake {

    private static final Pattern VERSIONED_CB_PATTERN =
        Pattern.compile("org\\.bukkit\\.craftbukkit\\.v1_\\d+_R\\d+\\.");
    private static final Pattern PAPERLIB_YEAR_MC_VERSION = Pattern.compile(
        "(\\(MC:\\s*)(\\d{2,})\\.(\\d+)(?:\\.\\d+)?((?:\\s+(?:Pre-Release|Release Candidate)\\s+\\d+)?\\))",
        Pattern.CASE_INSENSITIVE
    );

    private static final StackWalker CALLER_WALKER =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static final Set<String> FORBIDDEN_INTERNAL_CLASSES = Set.of(
        "ca.spottedleaf.moonrise.common.util.TickThread",
        "io.papermc.paper.threadedregions.ThreadedRegionizer",
        "io.papermc.paper.threadedregions.RegionizedWorldData",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder",
        "net.minecraft.world.level.chunk.PalettedContainer",
        "net.minecraft.network.Connection"
    );

    private static final Set<String> FORBIDDEN_INTERNAL_FIELDS = Set.of(
        "pendingActions",
        "packetRing",
        "sections",
        "states",
        "data"
    );

    private static final Map<Field, String> SENTINEL_FIELD_KEYS = new IdentityHashMap<>();
    private static final Map<Method, String> SENTINEL_METHOD_KEYS = new IdentityHashMap<>();

    static {
        SENTINEL_FIELD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_ENTITY_TICK_LIST, "ServerLevel#entityTickList");
        SENTINEL_FIELD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_PROCESS_QUEUE, "MinecraftServer#processQueue");
        SENTINEL_FIELD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_CHUNK_MAP_ENTITY_MAP, "ChunkMap#entityMap");
        SENTINEL_FIELD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_CRAFT_SERVER_QUEUE, "CraftServer#processQueue");

        SENTINEL_METHOD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_SERVER_TPS, "Server#getTPS");
        SENTINEL_METHOD_KEYS.put(GoldLeafVirtualMemberAnchor.SENTINEL_ONLINE_PLAYERS, "Server#getOnlinePlayers");
    }

    private GoldLeafReflectionIntake() {
    }

    /**
     * Normalizes versioned CraftBukkit class names ({@code org.bukkit.craftbukkit.v1_20_R3.CraftServer}
     * -&gt; {@code org.bukkit.craftbukkit.CraftServer}).
     */
    public static String normalizeClassName(final String className) {
        Objects.requireNonNull(className, "className");
        return VERSIONED_CB_PATTERN.matcher(className).replaceFirst("org.bukkit.craftbukkit.");
    }

    /**
     * Returns a version string compatible with legacy shaded {@code PaperLib}
     * {@code Environment} regex parsers ({@code \(MC: (\d)\.(\d+)...\)}) on year-based
     * Minecraft {@code 26.x+} servers while leaving global {@link org.bukkit.Bukkit#getVersion()}
     * untouched everywhere else ({@code goldleaf-ADR-044} {@code COMPAT-04}).
     */
    public static String paperLibBukkitVersion() {
        return normalizePaperLibVersion(org.bukkit.Bukkit.getVersion());
    }

    public static @Nullable String normalizePaperLibVersion(final @Nullable String rawVersion) {
        if (rawVersion == null || rawVersion.isEmpty()) {
            return rawVersion;
        }
        final Matcher matcher = PAPERLIB_YEAR_MC_VERSION.matcher(rawVersion);
        if (!matcher.find()) {
            return rawVersion;
        }
        final StringBuilder out = new StringBuilder(rawVersion.length() + 4);
        matcher.appendReplacement(
            out,
            Matcher.quoteReplacement(
                matcher.group(1) + "1." + matcher.group(2) + "." + matcher.group(3) + matcher.group(4)
            )
        );
        matcher.appendTail(out);
        return out.toString();
    }

    public static Class<?> forName(final String className) throws ClassNotFoundException {
        final String normalized = normalizeClassName(className);
        checkForbiddenClass(normalized, "Class#forName");
        final ClassLoader callerLoader = CALLER_WALKER.walk(frames -> frames
            .map(StackWalker.StackFrame::getDeclaringClass)
            .filter(cls -> cls != GoldLeafReflectionIntake.class)
            .findFirst()
            .map(Class::getClassLoader)
            .orElse(null));
        if (callerLoader != null) {
            try {
                return Class.forName(normalized, true, callerLoader);
            } catch (final ClassNotFoundException ignored) {
                // Fall through to TCCL and server classloader.
            }
        }
        final ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null && tccl != callerLoader) {
            try {
                return Class.forName(normalized, true, tccl);
            } catch (final ClassNotFoundException ignored) {
                // Fall through to server classloader.
            }
        }
        return Class.forName(normalized);
    }

    public static Class<?> forName(
        final String className,
        final boolean initialize,
        final @Nullable ClassLoader loader
    ) throws ClassNotFoundException {
        final String normalized = normalizeClassName(className);
        checkForbiddenClass(normalized, "Class#forName");
        return Class.forName(normalized, initialize, loader);
    }

    public static Field getDeclaredField(final Class<?> target, final String fieldName)
        throws NoSuchFieldException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(fieldName, "fieldName");
        final Field sentinel = resolveMappedField(target.getName(), fieldName);
        if (sentinel != null) {
            return sentinel;
        }
        checkForbiddenMember(target.getName(), fieldName, "Class#getDeclaredField");
        return target.getDeclaredField(fieldName);
    }

    public static Field getField(final Class<?> target, final String fieldName) throws NoSuchFieldException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(fieldName, "fieldName");
        final Field sentinel = resolveMappedField(target.getName(), fieldName);
        if (sentinel != null) {
            return sentinel;
        }
        checkForbiddenMember(target.getName(), fieldName, "Class#getField");
        return target.getField(fieldName);
    }

    public static Method getDeclaredMethod(
        final Class<?> target,
        final String methodName,
        final Class<?>... parameterTypes
    ) throws NoSuchMethodException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(methodName, "methodName");
        final Method sentinel = resolveMappedMethod(target.getName(), methodName, parameterTypes);
        if (sentinel != null) {
            return sentinel;
        }
        checkForbiddenClass(target.getName(), "Class#getDeclaredMethod");
        return target.getDeclaredMethod(methodName, parameterTypes);
    }

    public static Method getMethod(
        final Class<?> target,
        final String methodName,
        final Class<?>... parameterTypes
    ) throws NoSuchMethodException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(methodName, "methodName");
        final Method sentinel = resolveMappedMethod(target.getName(), methodName, parameterTypes);
        if (sentinel != null) {
            return sentinel;
        }
        checkForbiddenClass(target.getName(), "Class#getMethod");
        return target.getMethod(methodName, parameterTypes);
    }

    public static @Nullable Object getFieldValue(final Field field, final @Nullable Object receiver)
        throws IllegalAccessException {
        Objects.requireNonNull(field, "field");
        final String mappedKey = SENTINEL_FIELD_KEYS.get(field);
        if (mappedKey != null) {
            return readMappedVirtualField(mappedKey);
        }
        return field.get(receiver);
    }

    public static void setFieldValue(
        final Field field,
        final @Nullable Object receiver,
        final @Nullable Object value
    ) throws IllegalAccessException {
        Objects.requireNonNull(field, "field");
        final String mappedKey = SENTINEL_FIELD_KEYS.get(field);
        if (mappedKey != null) {
            throw new SecurityException(
                "GoldLeafReflectionIntake blocked reflective mutation of virtualized internal field "
                    + mappedKey + " (COMPAT-04, S-004)"
            );
        }
        checkForbiddenMember(field.getDeclaringClass().getName(), field.getName(), "Field#set");
        field.set(receiver, value);
    }

    public static @Nullable Object invokeMethod(
        final Method method,
        final @Nullable Object receiver,
        final Object... args
    ) throws IllegalAccessException, InvocationTargetException {
        Objects.requireNonNull(method, "method");
        final String mappedKey = SENTINEL_METHOD_KEYS.get(method);
        if (mappedKey != null) {
            return invokeMappedVirtualMethod(mappedKey);
        }
        return method.invoke(receiver, args);
    }

    public static MethodHandle findVirtual(
        final MethodHandles.Lookup lookup,
        final Class<?> refc,
        final String name,
        final MethodType type
    ) throws NoSuchMethodException, IllegalAccessException {
        Objects.requireNonNull(lookup, "lookup");
        Objects.requireNonNull(refc, "refc");
        checkForbiddenClass(refc.getName(), "MethodHandles.Lookup#findVirtual");
        final Method sentinel = resolveMappedMethod(refc.getName(), name, type.parameterArray());
        if (sentinel != null) {
            final String key = SENTINEL_METHOD_KEYS.get(sentinel);
            final MethodHandle bound = MethodHandles.lookup().findStatic(
                GoldLeafReflectionIntake.class,
                "invokeMappedVirtualMethod",
                MethodType.methodType(Object.class, String.class)
            ).bindTo(key);
            return MethodHandles.dropArguments(bound, 0, refc);
        }
        return lookup.findVirtual(refc, name, type);
    }

    public static boolean isSentinelField(final Field field) {
        return SENTINEL_FIELD_KEYS.containsKey(field);
    }

    public static boolean isSentinelMethod(final Method method) {
        return SENTINEL_METHOD_KEYS.containsKey(method);
    }

    private static String simpleTypeName(final String className) {
        final int lastDot = className.lastIndexOf('.');
        final int lastDollar = className.lastIndexOf('$');
        final int cut = Math.max(lastDot, lastDollar);
        return cut >= 0 ? className.substring(cut + 1) : className;
    }

    private static @Nullable Field resolveMappedField(final String className, final String fieldName) {
        final String simple = simpleTypeName(className);
        if ("ServerLevel".equals(simple) && "entityTickList".equals(fieldName)) {
            return GoldLeafVirtualMemberAnchor.SENTINEL_ENTITY_TICK_LIST;
        }
        if ("MinecraftServer".equals(simple) && "processQueue".equals(fieldName)) {
            return GoldLeafVirtualMemberAnchor.SENTINEL_PROCESS_QUEUE;
        }
        if ("ChunkMap".equals(simple) && "entityMap".equals(fieldName)) {
            return GoldLeafVirtualMemberAnchor.SENTINEL_CHUNK_MAP_ENTITY_MAP;
        }
        if ("CraftServer".equals(simple) && "processQueue".equals(fieldName)) {
            return GoldLeafVirtualMemberAnchor.SENTINEL_CRAFT_SERVER_QUEUE;
        }
        return null;
    }

    private static @Nullable Method resolveMappedMethod(
        final String className,
        final String methodName,
        final Class<?>... parameterTypes
    ) {
        final String simple = simpleTypeName(className);
        if (parameterTypes.length == 0
            && ("CraftServer".equals(simple) || "MinecraftServer".equals(simple))) {
            if ("getTPS".equals(methodName)) {
                return GoldLeafVirtualMemberAnchor.SENTINEL_SERVER_TPS;
            }
            if ("getOnlinePlayers".equals(methodName)) {
                return GoldLeafVirtualMemberAnchor.SENTINEL_ONLINE_PLAYERS;
            }
        }
        return null;
    }

    private static Object readMappedVirtualField(final String mappedKey) {
        return switch (mappedKey) {
            case "ServerLevel#entityTickList", "ChunkMap#entityMap" ->
                Collections.unmodifiableList(PaperCompatStatusSpi.getOnlinePlayerIds());
            case "MinecraftServer#processQueue", "CraftServer#processQueue" -> {
                final Queue<Runnable> view = new ConcurrentLinkedQueue<>();
                yield view;
            }
            default -> List.of();
        };
    }

    public static Object invokeMappedVirtualMethod(final String mappedKey) {
        return switch (mappedKey) {
            case "Server#getTPS" -> {
                final PaperCompatStatusSpi.ServerMetricsSnapshot m = PaperCompatStatusSpi.getServerMetrics();
                yield new double[] {m.tps1m(), m.tps5m(), m.tps15m()};
            }
            case "Server#getOnlinePlayers" -> PaperCompatStatusSpi.getOnlinePlayerIds();
            default -> throw new IllegalStateException("Unknown mapped virtual method: " + mappedKey);
        };
    }

    private static void checkForbiddenClass(final String className, final String site) {
        if (FORBIDDEN_INTERNAL_CLASSES.contains(className)) {
            throw new SecurityException(
                "GoldLeafReflectionIntake blocked reflective access to protected internal class "
                    + className + " via " + site + " (COMPAT-04, COMPAT-10, S-004)"
            );
        }
    }

    private static void checkForbiddenMember(final String className, final String fieldName, final String site) {
        checkForbiddenClass(className, site);
        if (FORBIDDEN_INTERNAL_FIELDS.contains(fieldName)
            && (className.startsWith("net.minecraft.") || className.startsWith("ca.spottedleaf."))) {
            throw new SecurityException(
                "GoldLeafReflectionIntake blocked reflective access to protected internal field "
                    + className + "#" + fieldName + " via " + site + " (COMPAT-04, COMPAT-10, S-004)"
            );
        }
    }
}
