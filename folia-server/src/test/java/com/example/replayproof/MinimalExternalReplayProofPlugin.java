package com.example.replayproof;

import io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkPlaybackCursor;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Minimal standalone proof-of-viability external replay playback plugin ({@code goldleaf-ADR-057}
 * {@code LCTK-07}).
 *
 * <p>Compiled strictly against public {@code :GoldLeaf:folia-api} ({@link KinematicTelemetryService},
 * {@link WorldHistoryService}) and pure-Java 17 {@code :anvil-api} ({@link LctkClipReader},
 * {@link LctkPlaybackCursor}) with <b>zero</b> {@code net.minecraft.*},
 * {@code dev.leafcraft.goldleaf.*}, {@code org.bukkit.craftbukkit.*}, or reflection imports.</p>
 */
public final class MinimalExternalReplayProofPlugin {

    /**
     * Rendered packet-level ghost actor state emitted to a spectator viewer.
     *
     * @param virtualEntityId        reserved virtual entity ID
     * @param serverTick             server tick of the rendered frame
     * @param x                      actor X coordinate
     * @param y                      actor Y coordinate
     * @param z                      actor Z coordinate
     * @param yaw                    actor yaw angle
     * @param pitch                  actor pitch angle
     * @param bedrockDegradedOverlay whether the viewer uses the Bedrock degraded overlay
     */
    public record VirtualActorRenderEvent(
        int virtualEntityId,
        long serverTick,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        boolean bedrockDegradedOverlay
    ) {
    }

    /**
     * Rendered historical block delta emitted to a spectator viewer.
     *
     * @param tick    server tick of the block delta
     * @param x       block X coordinate
     * @param y       block Y coordinate
     * @param z       block Z coordinate
     * @param stateId post-change block state ID
     */
    public record VirtualBlockDeltaEvent(long tick, int x, int y, int z, int stateId) {
    }

    /** Viewer sink abstracting standard Paper/packet output with zero NMS imports. */
    public interface SpectatorPacketSink {
        void onSpawnVirtualActor(int virtualEntityId, UUID originalActorUuid, String displayName);

        void onMoveVirtualActor(VirtualActorRenderEvent event);

        void onBlockDelta(VirtualBlockDeltaEvent event);

        void onDespawnVirtualActor(int virtualEntityId);
    }

    /** Active replay session owned completely by the external plugin with deterministic S-002 teardown. */
    public static final class ReplaySession implements AutoCloseable {
        private final LctkClipReader reader;
        private final LctkPlaybackCursor cursor;
        private final SpectatorPacketSink sink;
        private final boolean viewerIsBedrock;
        private final Map<Integer, Integer> actorSlotToVirtualEntityId = new HashMap<>();
        private final List<VirtualActorRenderEvent> renderedFrames = new ArrayList<>();
        private final List<VirtualBlockDeltaEvent> renderedBlocks = new ArrayList<>();
        private final KinematicFrameCursor frameScratch = new KinematicFrameCursor();
        private boolean closed;

        ReplaySession(
            final LctkClipReader reader,
            final SpectatorPacketSink sink,
            final int virtualIdMin,
            final int virtualIdMax,
            final boolean viewerIsBedrock
        ) {
            this.reader = Objects.requireNonNull(reader, "reader");
            this.cursor = new LctkPlaybackCursor(reader);
            this.sink = Objects.requireNonNull(sink, "sink");
            this.viewerIsBedrock = viewerIsBedrock;

            int nextVirtualId = virtualIdMin;
            for (final var actor : reader.actors()) {
                if (nextVirtualId > virtualIdMax) {
                    throw new IllegalStateException("Exhausted reserved virtual entity ID range");
                }
                final int vid = nextVirtualId++;
                this.actorSlotToVirtualEntityId.put(actor.actorSlotId(), vid);
                sink.onSpawnVirtualActor(vid, actor.actorUuid(), actor.displayName());
            }
        }

        public Map<Integer, Integer> virtualEntityIds() {
            return Map.copyOf(this.actorSlotToVirtualEntityId);
        }

        public List<VirtualActorRenderEvent> renderedFrames() {
            return List.copyOf(this.renderedFrames);
        }

        public List<VirtualBlockDeltaEvent> renderedBlocks() {
            return List.copyOf(this.renderedBlocks);
        }

        /**
         * Seeks directly to {@code tick} in O(1) via {@link LctkPlaybackCursor} and emits virtual updates.
         *
         * @param tick target server tick
         * @return {@code true} if the tick exists in the clip and was rendered
         * @throws IOException if clip decoding fails
         * @throws IllegalStateException if this session is already closed
         */
        public boolean renderTick(final long tick) throws IOException {
            if (this.closed) {
                throw new IllegalStateException("ReplaySession is closed");
            }
            if (!this.cursor.seekTick(tick)) {
                return false;
            }
            final LctkOffHeapGopView gop = this.cursor.currentGop();
            for (int a = 0; a < gop.actorCount(); a++) {
                this.cursor.readActorFrame(a, this.frameScratch);
                final int vid =
                    this.actorSlotToVirtualEntityId.getOrDefault(
                        this.frameScratch.actorSlotId,
                        this.actorSlotToVirtualEntityId.values().iterator().next());
                final VirtualActorRenderEvent ev =
                    new VirtualActorRenderEvent(
                        vid,
                        this.frameScratch.serverTick,
                        this.frameScratch.x,
                        this.frameScratch.y,
                        this.frameScratch.z,
                        this.frameScratch.yaw,
                        this.frameScratch.pitch,
                        this.viewerIsBedrock
                    );
                this.renderedFrames.add(ev);
                this.sink.onMoveVirtualActor(ev);
            }
            final int targetTickOffset = (int) (tick - gop.startTick());
            gop.forEachWorldDelta(
                (tickOff, x, y, z, oldId, newId, flags) -> {
                    if (tickOff == targetTickOffset) {
                        final VirtualBlockDeltaEvent bev =
                            new VirtualBlockDeltaEvent(tick, x, y, z, newId);
                        this.renderedBlocks.add(bev);
                        this.sink.onBlockDelta(bev);
                    }
                });
            return true;
        }

        @Override
        public void close() throws IOException {
            if (this.closed) {
                return;
            }
            this.closed = true;
            for (final int vid : this.actorSlotToVirtualEntityId.values()) {
                this.sink.onDespawnVirtualActor(vid);
            }
            this.actorSlotToVirtualEntityId.clear();
            this.reader.close();
        }
    }

    private final KinematicTelemetryService telemetryService;

    public MinimalExternalReplayProofPlugin(final KinematicTelemetryService telemetryService) {
        this.telemetryService = Objects.requireNonNull(telemetryService, "telemetryService");
    }

    /**
     * Discovers and opens {@code clipId} purely via public {@link KinematicTelemetryService#openClipDataAsync}
     * and checks Bedrock viewer capabilities via {@link KinematicTelemetryService#actorMetadata(int)}.
     *
     * @param clipId     clip identifier to open
     * @param viewerUuid spectator viewer UUID
     * @param sink       packet output sink for rendered virtual actor and block updates
     * @return an open replay session bound to the clip
     * @throws IOException if reading the clip fails
     * @throws IllegalArgumentException if {@code clipId} is not found
     */
    public ReplaySession openReplaySession(
        final UUID clipId,
        final UUID viewerUuid,
        final SpectatorPacketSink sink
    ) throws IOException {
        final KinematicTelemetryService.ClipDataHandle handle =
            this.telemetryService.openClipDataAsync(clipId).join();
        if (handle == null) {
            throw new IllegalArgumentException("Clip not found via public KinematicTelemetryService: " + clipId);
        }
        final int viewerSlot = this.telemetryService.actorSlotFor(viewerUuid);
        final KinematicTelemetryService.ActorMetadata viewerMeta =
            viewerSlot > 0 ? this.telemetryService.actorMetadata(viewerSlot) : null;
        final boolean viewerIsBedrock = viewerMeta != null && viewerMeta.isBedrockGeyser();

        final LctkClipReader reader = LctkClipReader.open(handle.filePath());
        return new ReplaySession(
            reader,
            sink,
            this.telemetryService.reservedVirtualReplayEntityIdMin(),
            this.telemetryService.reservedVirtualReplayEntityIdMax(),
            viewerIsBedrock
        );
    }
}
