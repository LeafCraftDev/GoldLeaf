package dev.leafcraft.goldleaf.compat.intake;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Bytecode-verifiable sentinel member anchor for {@link GoldLeafReflectionIntake}
 * ({@code goldleaf-ADR-044} §4.2, {@code COMPAT-04}, {@code Gate 3A}).
 *
 * <p>Because {@link Field} and {@link Method} are {@code final} JDK classes, mapped Paper/NMS
 * reflective lookups return genuine {@link Field}/{@link Method} instances declared on this
 * non-instantiable anchor class. Rewritten plugin call sites recognize these sentinel handles in
 * {@code O(1)} and dispatch them onto {@code GlobalStatusPlane} or {@code CompatCompletionCoordinator}.
 * If a plugin passes a sentinel handle into an untransformed external library that invokes
 * {@code Field#get}/{@code set} or {@code Method#invoke} directly against a non-anchor receiver,
 * the JVM rejects the receiver type mismatch with {@link IllegalArgumentException} fail-closed
 * rather than silently mutating anchor state ({@code S-004}).</p>
 */
public final class GoldLeafVirtualMemberAnchor {

    // Instance (non-static) sentinel fields so external Field#get(serverLevel) fails closed with IllegalArgumentException.
    @SuppressWarnings("unused")
    private Object serverLevelEntityTickList;

    @SuppressWarnings("unused")
    private Object minecraftServerProcessQueue;

    @SuppressWarnings("unused")
    private Object chunkMapEntityMap;

    @SuppressWarnings("unused")
    private Object craftServerInternalQueue;

    private GoldLeafVirtualMemberAnchor() {
        throw new AssertionError("GoldLeafVirtualMemberAnchor must never be instantiated");
    }

    @SuppressWarnings("unused")
    private Object invokeVirtualServerTps() {
        throw new IllegalStateException("Virtual sentinel method must be invoked via GoldLeafReflectionIntake");
    }

    @SuppressWarnings("unused")
    private Object invokeVirtualOnlinePlayers() {
        throw new IllegalStateException("Virtual sentinel method must be invoked via GoldLeafReflectionIntake");
    }

    public static final Field SENTINEL_ENTITY_TICK_LIST = findField("serverLevelEntityTickList");
    public static final Field SENTINEL_PROCESS_QUEUE = findField("minecraftServerProcessQueue");
    public static final Field SENTINEL_CHUNK_MAP_ENTITY_MAP = findField("chunkMapEntityMap");
    public static final Field SENTINEL_CRAFT_SERVER_QUEUE = findField("craftServerInternalQueue");

    public static final Method SENTINEL_SERVER_TPS = findMethod("invokeVirtualServerTps");
    public static final Method SENTINEL_ONLINE_PLAYERS = findMethod("invokeVirtualOnlinePlayers");

    private static Field findField(final String name) {
        try {
            final Field f = GoldLeafVirtualMemberAnchor.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (final NoSuchFieldException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static Method findMethod(final String name) {
        try {
            final Method m = GoldLeafVirtualMemberAnchor.class.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (final NoSuchMethodException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }
}
