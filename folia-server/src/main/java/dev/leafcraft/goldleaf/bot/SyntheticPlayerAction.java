package dev.leafcraft.goldleaf.bot;

import java.util.Objects;

/**
 * Minimal, composable action primitives for region-safe synthetic players
 * ({@code goldleaf-ADR-015} §1.3).
 */
public record SyntheticPlayerAction(
    Kind kind,
    float yaw,
    float pitch,
    double deltaX,
    double deltaY,
    double deltaZ,
    int intervalTicks,
    boolean continuous,
    float forward,
    float strafe,
    boolean jump,
    boolean sprint,
    boolean sneak,
    int blockX,
    int blockY,
    int blockZ,
    int faceOrdinal,
    int targetEntityId,
    int hotbarSlot,
    String textArg
) {
    public static final int MAX_INTERVAL_TICKS = 72_000;
    public static final int MAX_CHAT_LENGTH = 256;

    public enum Kind {
        LOOK,
        MOVE,
        ATTACK,
        USE_ITEM,
        SNEAK,
        SPRINT,
        DROP_STACK,
        STEER,
        BREAK_BLOCK,
        USE_ON_BLOCK,
        INTERACT_ENTITY,
        SELECT_SLOT,
        CRAFT,
        EAT,
        CHAT
    }

    /**
     * Backward-compatible 8-argument constructor for legacy callers.
     */
    public SyntheticPlayerAction(
        final Kind kind,
        final float yaw,
        final float pitch,
        final double deltaX,
        final double deltaY,
        final double deltaZ,
        final int intervalTicks,
        final boolean continuous
    ) {
        this(
            kind,
            yaw,
            pitch,
            deltaX,
            deltaY,
            deltaZ,
            intervalTicks,
            continuous,
            0.0f,
            0.0f,
            false,
            false,
            false,
            0,
            0,
            0,
            1,
            -1,
            -1,
            ""
        );
    }

    public SyntheticPlayerAction {
        Objects.requireNonNull(kind, "kind");
        if (intervalTicks < 0 || intervalTicks > MAX_INTERVAL_TICKS) {
            throw new IllegalArgumentException(
                "intervalTicks must be in [0, " + MAX_INTERVAL_TICKS + "], got " + intervalTicks
            );
        }
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            throw new IllegalArgumentException("yaw and pitch must be finite");
        }
        if (!Double.isFinite(deltaX) || !Double.isFinite(deltaY) || !Double.isFinite(deltaZ)) {
            throw new IllegalArgumentException("deltaX/deltaY/deltaZ must be finite");
        }
        if (!Float.isFinite(forward) || !Float.isFinite(strafe)) {
            throw new IllegalArgumentException("forward and strafe must be finite");
        }
        if (faceOrdinal < 0 || faceOrdinal > 5) {
            throw new IllegalArgumentException("faceOrdinal must be in [0, 5], got " + faceOrdinal);
        }
        if (hotbarSlot < -1 || hotbarSlot > 8) {
            throw new IllegalArgumentException("hotbarSlot must be in [-1, 8], got " + hotbarSlot);
        }
        textArg = textArg == null ? "" : textArg;
        if (textArg.length() > MAX_CHAT_LENGTH) {
            throw new IllegalArgumentException("textArg exceeds max length " + MAX_CHAT_LENGTH);
        }
    }

    public boolean isRepeatableKind() {
        return this.kind == Kind.ATTACK || this.kind == Kind.USE_ITEM || this.kind == Kind.DROP_STACK;
    }

    public boolean isRepeating() {
        return isRepeatableKind() && (this.continuous || this.intervalTicks > 0);
    }

    public int effectiveIntervalTicks() {
        if (!isRepeating()) {
            return 0;
        }
        return this.continuous ? 1 : this.intervalTicks;
    }

    public static SyntheticPlayerAction look(final float yaw, final float pitch) {
        return new SyntheticPlayerAction(Kind.LOOK, yaw, pitch, 0.0, 0.0, 0.0, 0, false);
    }

    public static SyntheticPlayerAction move(final double dx, final double dy, final double dz) {
        return new SyntheticPlayerAction(Kind.MOVE, 0.0f, 0.0f, dx, dy, dz, 0, false);
    }

    public static SyntheticPlayerAction attack(final int intervalTicks, final boolean continuous) {
        return new SyntheticPlayerAction(Kind.ATTACK, 0.0f, 0.0f, 0.0, 0.0, 0.0, intervalTicks, continuous);
    }

    public static SyntheticPlayerAction useItem(final int intervalTicks, final boolean continuous) {
        return new SyntheticPlayerAction(Kind.USE_ITEM, 0.0f, 0.0f, 0.0, 0.0, 0.0, intervalTicks, continuous);
    }

    public static SyntheticPlayerAction sneak(final boolean continuous) {
        return new SyntheticPlayerAction(Kind.SNEAK, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, continuous);
    }

    public static SyntheticPlayerAction sprint(final boolean continuous) {
        return new SyntheticPlayerAction(Kind.SPRINT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, continuous);
    }

    public static SyntheticPlayerAction dropStack() {
        return dropStack(0, false);
    }

    public static SyntheticPlayerAction dropStack(final int intervalTicks, final boolean continuous) {
        return new SyntheticPlayerAction(Kind.DROP_STACK, 0.0f, 0.0f, 0.0, 0.0, 0.0, intervalTicks, continuous);
    }

    /**
     * Physics-driven player movement input (gravity, collision, step-up, and hunger exhaustion).
     */
    public static SyntheticPlayerAction steer(
        final float forward,
        final float strafe,
        final boolean jump,
        final boolean sprint,
        final boolean sneak
    ) {
        if (!Float.isFinite(forward) || !Float.isFinite(strafe)) {
            throw new IllegalArgumentException("steer forward/strafe must be finite");
        }
        final float clampedForward = Math.max(-1.0f, Math.min(1.0f, forward));
        final float clampedStrafe = Math.max(-1.0f, Math.min(1.0f, strafe));
        return new SyntheticPlayerAction(
            Kind.STEER, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            clampedForward, clampedStrafe, jump, sprint, sneak,
            0, 0, 0, 1, -1, -1, ""
        );
    }

    /**
     * Region-safe survival block break at {@code (blockX, blockY, blockZ)} within reach.
     */
    public static SyntheticPlayerAction breakBlock(final int blockX, final int blockY, final int blockZ) {
        return new SyntheticPlayerAction(
            Kind.BREAK_BLOCK, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            blockX, blockY, blockZ, 1, -1, -1, ""
        );
    }

    /**
     * Region-safe block interaction / placement on {@code (blockX, blockY, blockZ)} face
     * ({@code 0=DOWN, 1=UP, 2=NORTH, 3=SOUTH, 4=WEST, 5=EAST}).
     */
    public static SyntheticPlayerAction useOnBlock(
        final int blockX,
        final int blockY,
        final int blockZ,
        final int faceOrdinal
    ) {
        if (faceOrdinal < 0 || faceOrdinal > 5) {
            throw new IllegalArgumentException("faceOrdinal must be in [0, 5], got " + faceOrdinal);
        }
        return new SyntheticPlayerAction(
            Kind.USE_ON_BLOCK, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            blockX, blockY, blockZ, faceOrdinal, -1, -1, ""
        );
    }

    /**
     * Region-safe entity interaction (breeding, villager trading, shearing) by entity ID.
     */
    public static SyntheticPlayerAction interactEntity(final int entityId) {
        return new SyntheticPlayerAction(
            Kind.INTERACT_ENTITY, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, entityId, -1, ""
        );
    }

    /**
     * Selects hotbar slot {@code [0..8]}.
     */
    public static SyntheticPlayerAction selectSlot(final int hotbarSlot) {
        if (hotbarSlot < 0 || hotbarSlot > 8) {
            throw new IllegalArgumentException("hotbarSlot must be in [0, 8], got " + hotbarSlot);
        }
        return new SyntheticPlayerAction(
            Kind.SELECT_SLOT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, -1, hotbarSlot, ""
        );
    }

    /**
     * Selects (and swaps into hotbar if necessary) the first stack matching {@code itemKey}.
     */
    public static SyntheticPlayerAction selectItem(final String itemKey) {
        Objects.requireNonNull(itemKey, "itemKey");
        final String trimmed = itemKey.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("itemKey must not be blank");
        }
        return new SyntheticPlayerAction(
            Kind.SELECT_SLOT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, -1, -1, trimmed
        );
    }

    /**
     * Survival crafting action consuming real inventory ingredients for {@code recipeKey}.
     */
    public static SyntheticPlayerAction craft(final String recipeKey) {
        Objects.requireNonNull(recipeKey, "recipeKey");
        final String trimmed = recipeKey.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("recipeKey must not be blank");
        }
        return new SyntheticPlayerAction(
            Kind.CRAFT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, -1, -1, trimmed
        );
    }

    /**
     * Consumes an edible food stack from hand or inventory when hungry or injured.
     */
    public static SyntheticPlayerAction eat() {
        return new SyntheticPlayerAction(
            Kind.EAT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, -1, -1, ""
        );
    }

    /**
     * Bounded bot chat / trade-bus message (max {@value #MAX_CHAT_LENGTH} chars).
     */
    public static SyntheticPlayerAction chat(final String message) {
        Objects.requireNonNull(message, "message");
        final String trimmed = message.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_CHAT_LENGTH) {
            throw new IllegalArgumentException(
                "chat message length must be in [1, " + MAX_CHAT_LENGTH + "], got " + trimmed.length()
            );
        }
        return new SyntheticPlayerAction(
            Kind.CHAT, 0.0f, 0.0f, 0.0, 0.0, 0.0, 0, false,
            0.0f, 0.0f, false, false, false,
            0, 0, 0, 1, -1, -1, trimmed
        );
    }
}
