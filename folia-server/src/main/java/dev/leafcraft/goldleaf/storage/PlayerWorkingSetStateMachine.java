package dev.leafcraft.goldleaf.storage;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.Objects;
import java.util.function.LongPredicate;

/**
 * Orthogonal 2-axis PTE-style per-player chunk working-set state machine
 * ({@code ServerResidencyState x ClientMirrorState}, {@code goldleaf-ADR-047} {@code PAGER-01},
 * {@code PAGER-02}, {@code PAGER-06}).
 *
 * <p>Decouples server chunk residency from client packet mirror state into one packed byte per
 * tracked chunk coordinate and routes every state mutation through a single transition table
 * enforcing:
 * <ul>
 *   <li><strong>Client-Forget Invariant ({@code S-001}, {@code S-002}):</strong>
 *       {@code ClientboundForgetLevelChunkPacket} is emitted if and only if
 *       {@link ClientMirrorState} transitions from {@code != NOT_SENT} to {@code NOT_SENT}.</li>
 *   <li><strong>Clean Ghost-Recall Skip Invariant:</strong> chunk packet resend is skipped if and
 *       only if {@code client == CLIENT_CLEAN}, {@code recalledDigest} is neither
 *       {@link GhostViewRingTracker#INVALIDATED_OR_ABSENT} nor
 *       {@link GhostViewRingTracker#INVALIDATED_SENTINEL}, and
 *       {@code recalledDigest == GhostViewRingTracker.normalizeDigest(currentDigest)}.</li>
 *   <li><strong>Session-Generation Fence:</strong> stale async completions whose
 *       {@code sessionGen != currentSessionGen} are discarded idempotently with explicit resource
 *       release ({@code S-002}).</li>
 * </ul>
 * </p>
 *
 * <p>Owned exclusively by one player's region-local chunk loader and mutated strictly on the
 * player's owning Folia region tick thread ({@code F-001}..{@code F-003}, zero blocking I/O
 * {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-047, goldleaf-ADR-038, goldleaf-ADR-040, goldleaf-ADR-045
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class PlayerWorkingSetStateMachine {

    private static final int SERVER_MASK = 0x07;
    private static final int CLIENT_SHIFT = 4;
    private static final int CLIENT_MASK = 0x03;
    private static final int INITIAL_CAPACITY = 64;

    /**
     * Server-side per-player ticket/residency axis (low 3 bits of packed state byte).
     */
    public enum ServerResidencyState {
        UNLOADED_DISK(0),
        DIRECT_IO_INFLIGHT(1),
        GHOST_DIGEST(2),
        LOAD_OR_GEN_INFLIGHT(3),
        FULL_COLD(4),
        SIM_TICKING(5);

        private static final ServerResidencyState[] BY_CODE = values();
        private final int code;

        ServerResidencyState(final int code) {
            this.code = code;
        }

        public int code() {
            return this.code;
        }

        public static ServerResidencyState fromCode(final int code) {
            if (code < 0 || code >= BY_CODE.length) {
                throw new IllegalArgumentException("Invalid ServerResidencyState code: " + code);
            }
            return BY_CODE[code];
        }
    }

    /**
     * Client-side chunk packet mirror axis (bits 4..5 of packed state byte).
     */
    public enum ClientMirrorState {
        NOT_SENT(0),
        SEND_INFLIGHT(1),
        CLIENT_CLEAN(2),
        CLIENT_DIRTY(3);

        private static final ClientMirrorState[] BY_CODE = values();
        private final int code;

        ClientMirrorState(final int code) {
            this.code = code;
        }

        public int code() {
            return this.code;
        }

        public static ClientMirrorState fromCode(final int code) {
            if (code < 0 || code >= BY_CODE.length) {
                throw new IllegalArgumentException("Invalid ClientMirrorState code: " + code);
            }
            return BY_CODE[code];
        }
    }

    /**
     * Exhaustive coordinate events handled by the 2-axis state table ({@code goldleaf-ADR-047} §2).
     */
    public enum Event {
        ENTER_VISUAL_DIRECT_LCA,
        ENTER_VISUAL_LIVE_LEASE,
        ENTER_VISUAL_UNGEN,
        DIRECT_LCA_SENT,
        DIRECT_LCA_FAILED,
        ENTER_SIM_RING,
        RECALL_OR_GEN_COMPLETE,
        SEND_COMPLETE,
        LEAVE_SIM_RING_TO_GHOST,
        DEMOTE_SIM_TO_COLD,
        CHUNK_MUTATED_INVALIDATE,
        LEAVE_VISUAL_RING,
        TELEPORT_OR_DISCONNECT
    }

    /**
     * Immutable outcome of a single state-machine transition with mechanically checkable side-effect flags.
     */
    public record TransitionResult(
        byte before,
        byte after,
        boolean emitForgetPacket,
        boolean scheduleFreshSend,
        boolean skipResend,
        boolean releasePlayerSimTicket,
        boolean releaseInFlightResource,
        boolean discardedStaleSession
    ) {
        public ServerResidencyState beforeServer() {
            return serverState(this.before);
        }

        public ClientMirrorState beforeClient() {
            return clientState(this.before);
        }

        public ServerResidencyState afterServer() {
            return serverState(this.after);
        }

        public ClientMirrorState afterClient() {
            return clientState(this.after);
        }
    }

    public static final byte INITIAL_PACKED_STATE = pack(
        ServerResidencyState.UNLOADED_DISK,
        ClientMirrorState.NOT_SENT
    );

    private final Long2ByteOpenHashMap states = new Long2ByteOpenHashMap(INITIAL_CAPACITY);
    private final Long2LongOpenHashMap clientDigests = new Long2LongOpenHashMap(INITIAL_CAPACITY);
    private long sessionGen = 1L;

    public PlayerWorkingSetStateMachine() {
        this.states.defaultReturnValue(INITIAL_PACKED_STATE);
        this.clientDigests.defaultReturnValue(GhostViewRingTracker.INVALIDATED_OR_ABSENT);
    }

    public static byte pack(final ServerResidencyState server, final ClientMirrorState client) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(client, "client");
        return (byte) ((client.code() << CLIENT_SHIFT) | (server.code() & SERVER_MASK));
    }

    public static ServerResidencyState serverState(final byte packed) {
        return ServerResidencyState.fromCode(packed & SERVER_MASK);
    }

    public static ClientMirrorState clientState(final byte packed) {
        return ClientMirrorState.fromCode((packed >>> CLIENT_SHIFT) & CLIENT_MASK);
    }

    public long currentSessionGen() {
        return this.sessionGen;
    }

    /**
     * Bumps the player session generation on teleport, dimension change, halo transfer, or
     * disconnect so any in-flight async completions are idempotently fenced ({@code PAGER-02}).
     */
    public long bumpSessionGen() {
        this.sessionGen++;
        return this.sessionGen;
    }

    public byte stateOf(final long chunkKey) {
        return this.states.get(chunkKey);
    }

    public long clientDigestOf(final long chunkKey) {
        return this.clientDigests.get(chunkKey);
    }

    public int trackedCount() {
        return this.states.size();
    }

    /**
     * Pure deterministic transition function over any {@code (packedBefore, event)} cell for
     * exhaustive verification and zero-allocation execution ({@code PAGER-02}).
     */
    public static TransitionResult evaluatePure(
        final byte before,
        final Event event,
        final boolean sessionMatches,
        final long recalledDigest,
        final long currentDigest
    ) {
        Objects.requireNonNull(event, "event");
        final ServerResidencyState sBefore = serverState(before);
        final ClientMirrorState cBefore = clientState(before);

        // Async completion events are strictly fenced by sessionGen (PAGER-02).
        if (!sessionMatches && isAsyncCompletionEvent(event)) {
            return new TransitionResult(
                before,
                before,
                false,
                false,
                false,
                false,
                true,
                true
            );
        }

        return switch (event) {
            case ENTER_VISUAL_DIRECT_LCA -> {
                if (sBefore == ServerResidencyState.UNLOADED_DISK && cBefore == ClientMirrorState.NOT_SENT) {
                    yield result(
                        before,
                        pack(ServerResidencyState.DIRECT_IO_INFLIGHT, ClientMirrorState.SEND_INFLIGHT),
                        false,
                        false,
                        false,
                        false
                    );
                }
                yield noOp(before);
            }
            case ENTER_VISUAL_LIVE_LEASE -> {
                // Live LevelChunk precedence before .lca disk read (S-001).
                if (sBefore == ServerResidencyState.UNLOADED_DISK && cBefore == ClientMirrorState.NOT_SENT) {
                    yield result(
                        before,
                        pack(ServerResidencyState.FULL_COLD, ClientMirrorState.SEND_INFLIGHT),
                        true,
                        false,
                        false,
                        false
                    );
                }
                if (cBefore == ClientMirrorState.CLIENT_DIRTY || cBefore == ClientMirrorState.NOT_SENT) {
                    final ServerResidencyState targetServer =
                        sBefore == ServerResidencyState.SIM_TICKING ? ServerResidencyState.SIM_TICKING : ServerResidencyState.FULL_COLD;
                    yield result(
                        before,
                        pack(targetServer, ClientMirrorState.SEND_INFLIGHT),
                        true,
                        false,
                        false,
                        false
                    );
                }
                yield noOp(before);
            }
            case ENTER_VISUAL_UNGEN -> {
                if (sBefore == ServerResidencyState.UNLOADED_DISK && cBefore == ClientMirrorState.NOT_SENT) {
                    yield result(
                        before,
                        pack(ServerResidencyState.LOAD_OR_GEN_INFLIGHT, ClientMirrorState.NOT_SENT),
                        false,
                        false,
                        false,
                        false
                    );
                }
                yield noOp(before);
            }
            case DIRECT_LCA_SENT -> {
                if (sBefore == ServerResidencyState.DIRECT_IO_INFLIGHT) {
                    yield result(
                        before,
                        pack(ServerResidencyState.GHOST_DIGEST, ClientMirrorState.CLIENT_CLEAN),
                        false,
                        false,
                        false,
                        false
                    );
                }
                // Chunk already left visual ring or transitioned before completion arrived.
                yield new TransitionResult(before, before, false, false, false, false, true, false);
            }
            case DIRECT_LCA_FAILED -> {
                if (sBefore == ServerResidencyState.DIRECT_IO_INFLIGHT) {
                    // Direct stream failed before bytes reached client; revert cleanly with resource release.
                    yield new TransitionResult(
                        before,
                        pack(ServerResidencyState.UNLOADED_DISK, ClientMirrorState.NOT_SENT),
                        cBefore != ClientMirrorState.NOT_SENT && cBefore != ClientMirrorState.SEND_INFLIGHT,
                        false,
                        false,
                        false,
                        true,
                        false
                    );
                }
                yield new TransitionResult(before, before, false, false, false, false, true, false);
            }
            case ENTER_SIM_RING -> switch (sBefore) {
                case GHOST_DIGEST, UNLOADED_DISK, DIRECT_IO_INFLIGHT -> result(
                    before,
                    pack(ServerResidencyState.LOAD_OR_GEN_INFLIGHT, cBefore),
                    false,
                    false,
                    false,
                    sBefore == ServerResidencyState.DIRECT_IO_INFLIGHT
                );
                case FULL_COLD -> {
                    final boolean needSend = (cBefore == ClientMirrorState.NOT_SENT || cBefore == ClientMirrorState.CLIENT_DIRTY);
                    final ClientMirrorState cAfter = needSend ? ClientMirrorState.SEND_INFLIGHT : cBefore;
                    yield result(
                        before,
                        pack(ServerResidencyState.SIM_TICKING, cAfter),
                        needSend,
                        cBefore == ClientMirrorState.CLIENT_CLEAN,
                        false,
                        false
                    );
                }
                case LOAD_OR_GEN_INFLIGHT, SIM_TICKING -> noOp(before);
            };
            case RECALL_OR_GEN_COMPLETE -> {
                if (sBefore != ServerResidencyState.LOAD_OR_GEN_INFLIGHT) {
                    yield new TransitionResult(before, before, false, false, false, false, true, false);
                }
                final boolean validDigest = recalledDigest != GhostViewRingTracker.INVALIDATED_OR_ABSENT
                    && recalledDigest != GhostViewRingTracker.INVALIDATED_SENTINEL;
                final boolean canSkipResend = cBefore == ClientMirrorState.CLIENT_CLEAN
                    && validDigest
                    && recalledDigest == GhostViewRingTracker.normalizeDigest(currentDigest);
                if (canSkipResend) {
                    yield result(
                        before,
                        pack(ServerResidencyState.SIM_TICKING, ClientMirrorState.CLIENT_CLEAN),
                        false,
                        true,
                        false,
                        false
                    );
                }
                yield result(
                    before,
                    pack(ServerResidencyState.SIM_TICKING, ClientMirrorState.SEND_INFLIGHT),
                    true,
                    false,
                    false,
                    false
                );
            }
            case SEND_COMPLETE -> {
                if (cBefore == ClientMirrorState.SEND_INFLIGHT) {
                    yield result(
                        before,
                        pack(sBefore, ClientMirrorState.CLIENT_CLEAN),
                        false,
                        false,
                        false,
                        false
                    );
                }
                yield noOp(before);
            }
            case DEMOTE_SIM_TO_COLD -> {
                if (sBefore == ServerResidencyState.SIM_TICKING) {
                    yield result(
                        before,
                        pack(ServerResidencyState.FULL_COLD, cBefore),
                        false,
                        false,
                        true,
                        false
                    );
                }
                yield noOp(before);
            }
            case LEAVE_SIM_RING_TO_GHOST -> {
                if ((sBefore == ServerResidencyState.SIM_TICKING || sBefore == ServerResidencyState.FULL_COLD)
                    && (cBefore == ClientMirrorState.CLIENT_CLEAN || cBefore == ClientMirrorState.CLIENT_DIRTY)) {
                    // Never emit ForgetLevelChunkPacket on server eviction to ghost (PAGER-02).
                    yield result(
                        before,
                        pack(ServerResidencyState.GHOST_DIGEST, cBefore),
                        false,
                        false,
                        true,
                        false
                    );
                }
                yield noOp(before);
            }
            case CHUNK_MUTATED_INVALIDATE -> {
                if (cBefore == ClientMirrorState.CLIENT_CLEAN) {
                    yield result(
                        before,
                        pack(sBefore, ClientMirrorState.CLIENT_DIRTY),
                        false,
                        false,
                        false,
                        false
                    );
                }
                yield noOp(before);
            }
            case LEAVE_VISUAL_RING, TELEPORT_OR_DISCONNECT -> {
                final boolean hadInFlight = sBefore == ServerResidencyState.DIRECT_IO_INFLIGHT
                    || sBefore == ServerResidencyState.LOAD_OR_GEN_INFLIGHT
                    || cBefore == ClientMirrorState.SEND_INFLIGHT;
                final boolean hadSimTicket = sBefore == ServerResidencyState.SIM_TICKING
                    || sBefore == ServerResidencyState.FULL_COLD;
                final byte after = INITIAL_PACKED_STATE;
                // Client-Forget Invariant: emit exactly one forget iff beforeClient != NOT_SENT.
                final boolean emitForget = (cBefore != ClientMirrorState.NOT_SENT);
                yield new TransitionResult(
                    before,
                    after,
                    emitForget,
                    false,
                    false,
                    hadSimTicket,
                    hadInFlight,
                    false
                );
            }
        };
    }

    /**
     * Applies {@code event} to {@code chunkKey}, updating the compact 2-axis state table and
     * client digest cache while preserving all {@code PAGER-02} invariants.
     */
    public TransitionResult apply(
        final long chunkKey,
        final Event event,
        final long eventSessionGen,
        final long recalledDigest,
        final long currentDigest
    ) {
        final byte before = this.states.get(chunkKey);
        final long effectiveRecallDigest = recalledDigest != GhostViewRingTracker.INVALIDATED_OR_ABSENT
            ? recalledDigest
            : this.clientDigests.get(chunkKey);
        final TransitionResult res = evaluatePure(
            before,
            event,
            eventSessionGen == this.sessionGen,
            effectiveRecallDigest,
            currentDigest
        );
        if (res.discardedStaleSession()) {
            return res;
        }
        if (res.after() == INITIAL_PACKED_STATE) {
            this.states.remove(chunkKey);
            this.clientDigests.remove(chunkKey);
        } else {
            this.states.put(chunkKey, res.after());
            if (event == Event.DIRECT_LCA_SENT || event == Event.SEND_COMPLETE) {
                this.clientDigests.put(chunkKey, GhostViewRingTracker.normalizeDigest(currentDigest));
            } else if (event == Event.CHUNK_MUTATED_INVALIDATE) {
                this.clientDigests.put(chunkKey, GhostViewRingTracker.INVALIDATED_SENTINEL);
            } else if (event == Event.RECALL_OR_GEN_COMPLETE && !res.skipResend()) {
                this.clientDigests.remove(chunkKey);
            }
        }
        return res;
    }

    /**
     * Records a direct client-sent chunk (e.g., normal server chunk send path) into the 2-axis
     * table with its normalized {@code sectionEpochDigest}.
     */
    public void recordServerChunkSent(
        final long chunkKey,
        final ServerResidencyState serverResidency,
        final long sectionEpochDigest
    ) {
        this.states.put(chunkKey, pack(serverResidency, ClientMirrorState.CLIENT_CLEAN));
        this.clientDigests.put(chunkKey, GhostViewRingTracker.normalizeDigest(sectionEpochDigest));
    }

    /**
     * Transfers preserved client-mirrored chunks seamlessly across a region or shard halo transfer
     * ({@code PAGER-06}) without emitting phantom forget packets or losing clean client digests.
     *
     * @return number of preserved entries handed off to {@code target}
     */
    public int transferPreservedTo(
        final PlayerWorkingSetStateMachine target,
        final LongPredicate isPreservedInOverlap
    ) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(isPreservedInOverlap, "isPreservedInOverlap");
        int transferred = 0;
        for (final Long2ByteMap.Entry entry : this.states.long2ByteEntrySet()) {
            final long chunkKey = entry.getLongKey();
            final byte packed = entry.getByteValue();
            final ClientMirrorState client = clientState(packed);
            if (client != ClientMirrorState.NOT_SENT && isPreservedInOverlap.test(chunkKey)) {
                final ServerResidencyState server = serverState(packed);
                final ServerResidencyState handoffServer =
                    (server == ServerResidencyState.DIRECT_IO_INFLIGHT || server == ServerResidencyState.LOAD_OR_GEN_INFLIGHT)
                        ? ServerResidencyState.GHOST_DIGEST
                        : server;
                target.states.put(chunkKey, pack(handoffServer, client));
                final long digest = this.clientDigests.get(chunkKey);
                if (digest != GhostViewRingTracker.INVALIDATED_OR_ABSENT) {
                    target.clientDigests.put(chunkKey, digest);
                }
                transferred++;
            }
        }
        return transferred;
    }

    /**
     * Clears all tracked chunk entries and bumps {@code sessionGen} on disconnect / dimension swap
     * ({@code S-002}).
     */
    public int clearAll() {
        final int count = this.states.size();
        this.states.clear();
        this.states.trim(INITIAL_CAPACITY);
        this.clientDigests.clear();
        this.clientDigests.trim(INITIAL_CAPACITY);
        bumpSessionGen();
        return count;
    }

    private static boolean isAsyncCompletionEvent(final Event event) {
        return event == Event.DIRECT_LCA_SENT
            || event == Event.DIRECT_LCA_FAILED
            || event == Event.RECALL_OR_GEN_COMPLETE
            || event == Event.SEND_COMPLETE;
    }

    private static TransitionResult noOp(final byte state) {
        return new TransitionResult(state, state, false, false, false, false, false, false);
    }

    private static TransitionResult result(
        final byte before,
        final byte after,
        final boolean scheduleFreshSend,
        final boolean skipResend,
        final boolean releasePlayerSimTicket,
        final boolean releaseInFlightResource
    ) {
        final boolean emitForget = clientState(before) != ClientMirrorState.NOT_SENT
            && clientState(after) == ClientMirrorState.NOT_SENT;
        return new TransitionResult(
            before,
            after,
            emitForget,
            scheduleFreshSend,
            skipResend,
            releasePlayerSimTicket,
            releaseInFlightResource,
            false
        );
    }
}
