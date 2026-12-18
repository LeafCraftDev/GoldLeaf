package dev.leafcraft.goldleaf.lod;

import dev.leafcraft.goldleaf.protocol.ClientProtocolHandler;
import java.util.Set;
import java.util.UUID;

/**
 * {@link ClientProtocolHandler} adapter binding {@code goldleaf:lod_v1} into
 * {@code TechnicalProtocolRegistry} ({@code goldleaf-ADR-010}, {@code goldleaf-ADR-052}).
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
public final class GoldLeafLodProtocolHandler implements ClientProtocolHandler {

    private static final Set<String> CHANNELS = Set.of(GoldLeafLodWireCodec.CHANNEL_ID);
    private static final int MAX_C2S_PAYLOAD_BYTES = 64 * 1024;
    private static final int MAX_C2S_PACKETS_PER_SECOND = 120;

    private final GoldLeafLodService service;

    public GoldLeafLodProtocolHandler(final GoldLeafLodService service) {
        this.service = service;
    }

    @Override
    public String namespace() {
        return "goldleaf_lod";
    }

    @Override
    public Set<String> channelIds() {
        return CHANNELS;
    }

    @Override
    public int maxPayloadBytes() {
        return MAX_C2S_PAYLOAD_BYTES;
    }

    @Override
    public int maxPacketsPerSecond() {
        return MAX_C2S_PACKETS_PER_SECOND;
    }

    @Override
    public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
        return this.service.handleIncomingPayload(playerId, payload);
    }

    @Override
    public void onPlayerTick(final UUID playerId) {
        this.service.onPlayerTick(playerId);
    }

    @Override
    public void onPlayerQuit(final UUID playerId) {
        this.service.onPlayerQuit(playerId);
    }
}
