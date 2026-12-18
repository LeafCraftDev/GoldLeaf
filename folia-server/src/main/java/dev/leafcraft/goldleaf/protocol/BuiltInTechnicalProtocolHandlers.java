package dev.leafcraft.goldleaf.protocol;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 config-gated built-in {@link ClientProtocolHandler} implementations for
 * {@code Servux}, {@code Syncmatica}, {@code Jade}, {@code AppleSkin}, and {@code Map World-ID}
 * ({@code goldleaf-ADR-001} Stage 5, {@code goldleaf-ADR-010}).
 *
 * <p>All handlers default to disabled when {@code goldleaf.yml protocols.*-enabled} is {@code false}.
 * Every handler validates payloads fail-closed via {@link TechnicalProtocolCodecs} ({@code S-004})
 * and evicts per-player state on {@link #onPlayerQuit(UUID)} ({@code S-002}).</p>
 */
public final class BuiltInTechnicalProtocolHandlers {

    @FunctionalInterface
    public interface PayloadSender {
        boolean send(UUID playerId, String channelId, byte[] payload);
    }

    public record PlayerProtocolState(@Nullable UUID worldUuid, float saturation, float exhaustion) {
    }

    @FunctionalInterface
    public interface PlayerStateProvider {
        @Nullable PlayerProtocolState lookup(UUID playerId);
    }

    @FunctionalInterface
    public interface ServuxQueryResponder {
        byte @Nullable [] respond(UUID playerId, TechnicalProtocolCodecs.ServuxStructureQuery query);
    }

    @FunctionalInterface
    public interface ServuxNbtResponder {
        byte @Nullable [] respond(UUID playerId, TechnicalProtocolCodecs.ServuxNbtPacket packet);
    }

    @FunctionalInterface
    public interface SyncmaticaHeaderResponder {
        byte @Nullable [] respond(UUID playerId, TechnicalProtocolCodecs.SyncmaticaPlacementHeader header);
    }

    @FunctionalInterface
    public interface JadeInspectResponder {
        byte @Nullable [] respond(UUID playerId, TechnicalProtocolCodecs.JadeInspectRequest request);
    }

    private static volatile @Nullable PayloadSender payloadSender;
    private static volatile @Nullable PlayerStateProvider playerStateProvider;
    private static volatile @Nullable ServuxQueryResponder servuxResponder;
    private static volatile @Nullable ServuxNbtResponder servuxNbtResponder;
    private static volatile @Nullable SyncmaticaHeaderResponder syncmaticaResponder;
    private static volatile @Nullable JadeInspectResponder jadeResponder;

    private static final ServuxHandler SERVUX = new ServuxHandler();
    private static final SyncmaticaHandler SYNCMATICA = new SyncmaticaHandler();
    private static final JadeHandler JADE = new JadeHandler();
    private static final AppleSkinHandler APPLESKIN = new AppleSkinHandler();
    private static final MapWorldIdHandler MAP_WORLD_ID = new MapWorldIdHandler();
    private static final dev.leafcraft.goldleaf.lod.GoldLeafLodProtocolHandler GOLDLEAF_LOD =
        new dev.leafcraft.goldleaf.lod.GoldLeafLodProtocolHandler(dev.leafcraft.goldleaf.lod.GoldLeafLodService.global());

    private BuiltInTechnicalProtocolHandlers() {
    }

    public static void setPayloadSender(final @Nullable PayloadSender sender) {
        payloadSender = sender;
    }

    public static boolean sendPayload(final UUID playerId, final String channelId, final byte[] payload) {
        final PayloadSender sender = payloadSender;
        return sender != null && sender.send(playerId, channelId, payload);
    }

    public static void setPlayerStateProvider(final @Nullable PlayerStateProvider provider) {
        playerStateProvider = provider;
    }

    public static void setServuxResponder(final @Nullable ServuxQueryResponder responder) {
        servuxResponder = responder;
    }

    public static void setServuxNbtResponder(final @Nullable ServuxNbtResponder responder) {
        servuxNbtResponder = responder;
    }

    public static void setSyncmaticaResponder(final @Nullable SyncmaticaHeaderResponder responder) {
        syncmaticaResponder = responder;
    }

    public static void setJadeResponder(final @Nullable JadeInspectResponder responder) {
        jadeResponder = responder;
    }

    /**
     * Synchronizes built-in protocol handler registrations in {@code registry} against the active
     * {@link GoldLeafConfig.Protocols} toggles (safe on initial boot and config reload).
     */
    public static void syncFromConfig(
        final TechnicalProtocolRegistry registry,
        final GoldLeafConfig.@Nullable Protocols config
    ) {
        Objects.requireNonNull(registry, "registry");
        syncSingle(registry, SERVUX, config != null && config.servuxEnabled);
        syncSingle(registry, SYNCMATICA, config != null && config.syncmaticaEnabled);
        syncSingle(registry, JADE, config != null && config.jadeEnabled);
        syncSingle(registry, APPLESKIN, config != null && config.appleskinEnabled);
        syncSingle(registry, MAP_WORLD_ID, config != null && config.mapWorldIdEnabled);
    }

    public static void syncLodFromConfig(
        final TechnicalProtocolRegistry registry,
        final GoldLeafConfig.@Nullable Lod config
    ) {
        Objects.requireNonNull(registry, "registry");
        syncSingle(registry, GOLDLEAF_LOD, config != null && config.enabled);
    }

    private static void syncSingle(
        final TechnicalProtocolRegistry registry,
        final ClientProtocolHandler handler,
        final boolean enabled
    ) {
        if (enabled) {
            if (!registry.registeredChannelsView().containsValue(handler)) {
                registry.register(handler);
            }
        } else {
            registry.unregister(handler);
        }
    }

    public static ServuxHandler servux() {
        return SERVUX;
    }

    public static SyncmaticaHandler syncmatica() {
        return SYNCMATICA;
    }

    public static JadeHandler jade() {
        return JADE;
    }

    public static AppleSkinHandler appleskin() {
        return APPLESKIN;
    }

    public static MapWorldIdHandler mapWorldId() {
        return MAP_WORLD_ID;
    }

    public static dev.leafcraft.goldleaf.lod.GoldLeafLodProtocolHandler goldleafLod() {
        return GOLDLEAF_LOD;
    }

    private abstract static class AbstractQueryProtocolHandler<Q> implements ClientProtocolHandler {
        private final String namespace;
        private final Set<String> channels;
        private final String permission;
        private final ConcurrentHashMap<UUID, Q> lastEntries = new ConcurrentHashMap<>();
        private final AtomicLong validEntries = new AtomicLong();
        private final AtomicLong outboundPackets = new AtomicLong();

        AbstractQueryProtocolHandler(final String namespace, final String channelId, final String permission) {
            this.namespace = namespace;
            this.channels = Set.of(channelId);
            this.permission = permission;
        }

        @Override
        public String namespace() {
            return this.namespace;
        }

        @Override
        public Set<String> channelIds() {
            return this.channels;
        }

        @Override
        public String requiredPermission() {
            return this.permission;
        }

        protected final boolean handleQuery(
            final UUID playerId,
            final String channelId,
            final @Nullable Q decoded,
            final java.util.function.Function<Q, byte @Nullable []> responder
        ) {
            if (decoded == null) {
                return false;
            }
            this.lastEntries.put(playerId, decoded);
            this.validEntries.incrementAndGet();
            final PayloadSender sender = payloadSender;
            if (sender != null) {
                final byte[] response = responder.apply(decoded);
                if (response != null && sender.send(playerId, channelId, response)) {
                    this.outboundPackets.incrementAndGet();
                }
            }
            return true;
        }

        @Override
        public void onPlayerQuit(final UUID playerId) {
            this.lastEntries.remove(playerId);
        }

        protected final @Nullable Q lastEntry(final UUID playerId) {
            return this.lastEntries.get(playerId);
        }

        protected final long validCount() {
            return this.validEntries.get();
        }

        public long outboundPackets() {
            return this.outboundPackets.get();
        }

        protected final void recordRawValidEntry() {
            this.validEntries.incrementAndGet();
        }

        protected final void recordRawOutboundPacket() {
            this.outboundPackets.incrementAndGet();
        }
    }

    public static final class ServuxHandler extends AbstractQueryProtocolHandler<TechnicalProtocolCodecs.ServuxStructureQuery> {
        ServuxHandler() {
            super("servux", TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, "goldleaf.protocol.servux");
        }

        @Override
        public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final int maxRadius = (cfg != null && cfg.protocols != null) ? Math.max(1, cfg.protocols.servuxMaxStructureRadius) : 128;
            final TechnicalProtocolCodecs.ServuxStructureQuery query =
                TechnicalProtocolCodecs.decodeServuxStructureQuery(payload, maxRadius);
            if (query != null) {
                final ServuxQueryResponder responder = servuxResponder;
                return handleQuery(
                    playerId,
                    TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES,
                    query,
                    responder != null ? q -> responder.respond(playerId, q) : q -> null
                );
            }
            final TechnicalProtocolCodecs.ServuxNbtPacket nbtPacket =
                TechnicalProtocolCodecs.decodeServuxNbtPacket(payload);
            if (nbtPacket != null) {
                final ServuxNbtResponder nbtResponder = servuxNbtResponder;
                final PayloadSender sender = payloadSender;
                if (sender != null && nbtResponder != null) {
                    final byte[] response = nbtResponder.respond(playerId, nbtPacket);
                    if (response != null && sender.send(playerId, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, response)) {
                        recordRawOutboundPacket();
                    }
                }
                recordRawValidEntry();
                return true;
            }
            return false;
        }

        public TechnicalProtocolCodecs.@Nullable ServuxStructureQuery lastQuery(final UUID playerId) {
            return lastEntry(playerId);
        }

        public long validQueries() {
            return validCount();
        }
    }

    public static final class SyncmaticaHandler extends AbstractQueryProtocolHandler<TechnicalProtocolCodecs.SyncmaticaPlacementHeader> {
        SyncmaticaHandler() {
            super("syncmatica", TechnicalProtocolCodecs.CHANNEL_SYNCMATICA_MAIN, "goldleaf.protocol.syncmatica");
        }

        @Override
        public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final int maxBytes = (cfg != null && cfg.protocols != null) ? Math.max(1024, cfg.protocols.syncmaticaMaxFileBytes) : 2 * 1024 * 1024;
            final SyncmaticaHeaderResponder responder = syncmaticaResponder;
            return handleQuery(
                playerId,
                TechnicalProtocolCodecs.CHANNEL_SYNCMATICA_MAIN,
                TechnicalProtocolCodecs.decodeSyncmaticaHeader(payload, maxBytes),
                responder != null ? h -> responder.respond(playerId, h) : h -> null
            );
        }

        public TechnicalProtocolCodecs.@Nullable SyncmaticaPlacementHeader lastHeader(final UUID playerId) {
            return lastEntry(playerId);
        }

        public long validHeaders() {
            return validCount();
        }
    }

    public static final class JadeHandler extends AbstractQueryProtocolHandler<TechnicalProtocolCodecs.JadeInspectRequest> {
        JadeHandler() {
            super("jade", TechnicalProtocolCodecs.CHANNEL_JADE_REQUEST, "goldleaf.protocol.jade");
        }

        @Override
        public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
            final JadeInspectResponder responder = jadeResponder;
            return handleQuery(
                playerId,
                TechnicalProtocolCodecs.CHANNEL_JADE_REQUEST,
                TechnicalProtocolCodecs.decodeJadeInspectRequest(payload),
                responder != null ? r -> responder.respond(playerId, r) : r -> null
            );
        }

        public TechnicalProtocolCodecs.@Nullable JadeInspectRequest lastRequest(final UUID playerId) {
            return lastEntry(playerId);
        }

        public long validRequests() {
            return validCount();
        }
    }

    public static final class AppleSkinHandler implements ClientProtocolHandler {
        private static final Set<String> CHANNELS = Set.of(
            TechnicalProtocolCodecs.CHANNEL_APPLESKIN_SATURATION,
            TechnicalProtocolCodecs.CHANNEL_APPLESKIN_EXHAUSTION
        );
        private final ConcurrentHashMap<UUID, TechnicalProtocolCodecs.AppleSkinTracker> trackers = new ConcurrentHashMap<>();
        private final AtomicLong validUpdates = new AtomicLong();
        private final AtomicLong outboundPackets = new AtomicLong();

        @Override
        public String namespace() {
            return "appleskin";
        }

        @Override
        public Set<String> channelIds() {
            return CHANNELS;
        }

        @Override
        public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
            final Float value = TechnicalProtocolCodecs.decodeFloat(payload);
            if (value == null) {
                return false;
            }
            final TechnicalProtocolCodecs.AppleSkinTracker tracker =
                this.trackers.computeIfAbsent(playerId, ignored -> new TechnicalProtocolCodecs.AppleSkinTracker());
            if (TechnicalProtocolCodecs.CHANNEL_APPLESKIN_SATURATION.equals(channelId)) {
                tracker.encodeSaturationDelta(value);
            } else {
                tracker.encodeExhaustionDelta(value);
            }
            this.validUpdates.incrementAndGet();
            return true;
        }

        @Override
        public void onPlayerTick(final UUID playerId) {
            final PayloadSender sender = payloadSender;
            final PlayerStateProvider provider = playerStateProvider;
            if (sender == null || provider == null) {
                return;
            }
            final PlayerProtocolState state = provider.lookup(playerId);
            if (state == null) {
                return;
            }
            final TechnicalProtocolCodecs.AppleSkinTracker tracker =
                this.trackers.computeIfAbsent(playerId, ignored -> new TechnicalProtocolCodecs.AppleSkinTracker());
            final byte[] satDelta = tracker.encodeSaturationDelta(state.saturation());
            if (satDelta != null && sender.send(playerId, TechnicalProtocolCodecs.CHANNEL_APPLESKIN_SATURATION, satDelta)) {
                this.outboundPackets.incrementAndGet();
            }
            final byte[] exhDelta = tracker.encodeExhaustionDelta(state.exhaustion());
            if (exhDelta != null && sender.send(playerId, TechnicalProtocolCodecs.CHANNEL_APPLESKIN_EXHAUSTION, exhDelta)) {
                this.outboundPackets.incrementAndGet();
            }
        }

        @Override
        public void onPlayerQuit(final UUID playerId) {
            this.trackers.remove(playerId);
        }

        public int trackedPlayers() {
            return this.trackers.size();
        }

        public long validUpdates() {
            return this.validUpdates.get();
        }

        public long outboundPackets() {
            return this.outboundPackets.get();
        }
    }

    public static final class MapWorldIdHandler implements ClientProtocolHandler {
        private static final Set<String> CHANNELS = Set.of(TechnicalProtocolCodecs.CHANNEL_XAERO_WORLD_ID);
        private final ConcurrentHashMap<UUID, Integer> lastWorldIds = new ConcurrentHashMap<>();
        private final AtomicLong outboundPackets = new AtomicLong();

        @Override
        public String namespace() {
            return "xaerominimap";
        }

        @Override
        public Set<String> channelIds() {
            return CHANNELS;
        }

        @Override
        public void onPlayerJoin(final UUID playerId) {
            this.emitWorldIdIfAvailable(playerId, false);
        }

        @Override
        public void onChannelRegister(final UUID playerId, final String channelId) {
            if (TechnicalProtocolCodecs.CHANNEL_XAERO_WORLD_ID.equals(channelId)) {
                this.emitWorldIdIfAvailable(playerId, true);
            }
        }

        @Override
        public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
            final Integer id = TechnicalProtocolCodecs.decodeXaeroWorldId(payload);
            if (id == null) {
                return false;
            }
            this.lastWorldIds.put(playerId, id);
            return true;
        }

        @Override
        public void onPlayerQuit(final UUID playerId) {
            this.lastWorldIds.remove(playerId);
        }

        private void emitWorldIdIfAvailable(final UUID playerId, final boolean force) {
            final PayloadSender sender = payloadSender;
            final PlayerStateProvider provider = playerStateProvider;
            if (sender == null || provider == null) {
                return;
            }
            final PlayerProtocolState state = provider.lookup(playerId);
            if (state == null || state.worldUuid() == null) {
                return;
            }
            final int worldId = TechnicalProtocolCodecs.deterministicWorldId(state.worldUuid(), null);
            final Integer prev = this.lastWorldIds.put(playerId, worldId);
            if (force || !Integer.valueOf(worldId).equals(prev)) {
                final byte[] wire = TechnicalProtocolCodecs.encodeXaeroWorldId(worldId);
                if (sender.send(playerId, TechnicalProtocolCodecs.CHANNEL_XAERO_WORLD_ID, wire)) {
                    this.outboundPackets.incrementAndGet();
                }
            }
        }

        public @Nullable Integer lastWorldId(final UUID playerId) {
            return this.lastWorldIds.get(playerId);
        }

        public long outboundPackets() {
            return this.outboundPackets.get();
        }
    }
}
