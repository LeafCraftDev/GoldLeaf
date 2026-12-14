package dev.leafcraft.goldleaf.compute;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

/**
 * Opt-in GoldLeaf K4 {@code PathFinder} diagnostic trace recorder ({@code goldleaf-ADR-035}).
 *
 * <p>Zero overhead when {@code -Dgoldleaf.k4.trace.file} is unset.</p>
 */
public final class K4PathTraceRecorder {

    private static final @Nullable String TRACE_FILE = System.getProperty("goldleaf.k4.trace.file");
    private static final int TRACE_MAX = Integer.getInteger("goldleaf.k4.trace.max", 200000);
    public static final boolean ENABLED =
        TRACE_FILE != null && !TRACE_FILE.isEmpty() && TRACE_MAX > 0;

    private static final Object LOCK = new Object();
    private static volatile boolean done = false;
    private static boolean terrainDumped = false;
    private static int traceCount = 0;
    private static @Nullable BufferedOutputStream traceOut = null;

    private K4PathTraceRecorder() {
    }

    private static byte classifyBlock(final Level level, final BlockPos.MutableBlockPos pos) {
        final BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return 0;
        }
        if (!state.getFluidState().isEmpty()) {
            return 3;
        }
        if (state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS) || state.is(BlockTags.FENCE_GATES)
            || state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS)) {
            return 2;
        }
        final VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return 0;
        }
        final double maxY = shape.max(Direction.Axis.Y);
        return maxY <= 0.75 ? (byte) 4 : (byte) 1;
    }

    private static byte archetype(final Mob mob) {
        final String key = mob.getType().toShortString();
        return switch (key) {
            case "villager" -> 0;
            case "zombie" -> 1;
            case "skeleton" -> 2;
            case "creeper" -> 3;
            case "cow" -> 4;
            case "sheep" -> 5;
            case "pig" -> 6;
            default -> 7;
        };
    }

    private static byte clampI8(final int v) {
        return (byte) Math.max(-127, Math.min(127, v));
    }

    public static void record(
        final Level level,
        final Mob mob,
        final int navTick,
        final BlockPos fromPos,
        final Set<BlockPos> targets,
        final @Nullable Entity targetEntity,
        final boolean above,
        final int reachRange,
        final net.minecraft.world.level.pathfinder.@Nullable Path path
    ) {
        if (done || TRACE_FILE == null) {
            return;
        }
        final int bx = fromPos.getX();
        final int by = fromPos.getY();
        final int bz = fromPos.getZ();
        if (by < 99 || by > 106 || bx < -48 || bx > 48 || bz < -48 || bz > 48) {
            return;
        }
        final BlockPos goal = (path != null && path.getTarget() != null)
            ? path.getTarget()
            : (targets.isEmpty() ? fromPos : targets.iterator().next());

        final byte[] rec = new byte[128];
        final ByteBuffer bb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(navTick);
        bb.putInt(mob.getId());
        bb.put(archetype(mob));
        final int flags = (mob.onGround() ? 1 : 0)
            | (mob.isInWater() ? 2 : 0)
            | (mob.horizontalCollision ? 4 : 0)
            | (above ? 8 : 0)
            | ((path != null && path.getNodeCount() > 0) ? 16 : 0)
            | ((path != null && path.canReach()) ? 32 : 0)
            | (targetEntity != null ? 64 : 0);
        bb.put((byte) flags);
        bb.put((byte) Math.min(255, Math.max(0, reachRange)));
        final int nodeCount = path != null ? path.getNodeCount() : 0;
        bb.put((byte) Math.min(255, nodeCount));
        bb.putInt(bx);
        bb.putInt(by);
        bb.putInt(bz);
        bb.putInt(goal.getX());
        bb.putInt(goal.getY());
        bb.putInt(goal.getZ());
        bb.putFloat((float) mob.getX());
        bb.putFloat((float) mob.getY());
        bb.putFloat((float) mob.getZ());
        final Vec3 vel = mob.getDeltaMovement();
        bb.putFloat((float) vel.x);
        bb.putFloat((float) vel.y);
        bb.putFloat((float) vel.z);
        bb.putFloat((float) Math.toRadians(mob.getYRot()));

        int startIdx = 0;
        if (path != null && nodeCount > 0) {
            final Node n0 = path.getNode(0);
            if (n0.x == bx && n0.y == by && n0.z == bz) {
                startIdx = 1;
            }
        }
        for (int k = 0; k < 3; k++) {
            final int idx = startIdx + k;
            if (path != null && idx < nodeCount) {
                final Node nk = path.getNode(idx);
                bb.put(clampI8(nk.x - bx));
                bb.put(clampI8(nk.y - by));
                bb.put(clampI8(nk.z - bz));
            } else {
                bb.put((byte) 0);
                bb.put((byte) 0);
                bb.put((byte) 0);
            }
        }
        bb.put((byte) 0);
        bb.put((byte) 0);
        bb.put((byte) 0);

        final BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        final byte[] patchFloor = new byte[25];
        final byte[] patchType = new byte[25];
        final int[] scanDy = {0, 1, -1, 2, -2};
        int pIdx = 0;
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                final int cx = bx + dx;
                final int cz = bz + dz;
                mpos.set(cx, by, cz);
                patchType[pIdx] = classifyBlock(level, mpos);
                byte foundDy = (byte) -128;
                for (final int dy : scanDy) {
                    final int fy = by + dy;
                    mpos.set(cx, fy - 1, cz);
                    final byte below = classifyBlock(level, mpos);
                    if (below != 1 && below != 4) {
                        continue;
                    }
                    mpos.set(cx, fy, cz);
                    final byte feet = classifyBlock(level, mpos);
                    mpos.set(cx, fy + 1, cz);
                    final byte head = classifyBlock(level, mpos);
                    if (feet == 0 && head == 0) {
                        foundDy = (byte) dy;
                        break;
                    }
                }
                patchFloor[pIdx] = foundDy;
                pIdx++;
            }
        }
        bb.put(patchFloor);
        bb.put(patchType);
        bb.put((byte) 0);
        bb.put((byte) 0);

        synchronized (LOCK) {
            if (done) {
                return;
            }
            try {
                if (traceOut == null) {
                    final Path outPath = Path.of(TRACE_FILE);
                    if (outPath.getParent() != null) {
                        Files.createDirectories(outPath.getParent());
                    }
                    traceOut = new BufferedOutputStream(Files.newOutputStream(outPath), 1 << 16);
                    traceOut.write("GLK4TR01".getBytes(StandardCharsets.US_ASCII));
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        synchronized (LOCK) {
                            if (traceOut != null) {
                                try {
                                    traceOut.flush();
                                    traceOut.close();
                                } catch (final IOException e) {
                                    LoggerFactory.getLogger(K4PathTraceRecorder.class)
                                        .warn("GoldLeaf K4 trace flush failed on shutdown", e);
                                }
                                traceOut = null;
                                done = true;
                            }
                        }
                    }, "GoldLeaf-K4TraceFlush"));
                }
                if (!terrainDumped) {
                    terrainDumped = true;
                    final byte[] terrain = new byte[97 * 8 * 97];
                    int tIdx = 0;
                    for (int ty = 99; ty <= 106; ty++) {
                        for (int tz = -48; tz <= 48; tz++) {
                            for (int tx = -48; tx <= 48; tx++) {
                                mpos.set(tx, ty, tz);
                                terrain[tIdx++] = classifyBlock(level, mpos);
                            }
                        }
                    }
                    Files.write(Path.of(TRACE_FILE + ".terrain.bin"), terrain);
                }
                traceOut.write(rec);
                traceCount++;
                if (traceCount >= TRACE_MAX) {
                    traceOut.flush();
                    traceOut.close();
                    traceOut = null;
                    done = true;
                }
            } catch (final IOException e) {
                LoggerFactory.getLogger(K4PathTraceRecorder.class)
                    .warn("GoldLeaf K4 trace write failed; disabling trace recorder", e);
                done = true;
            }
        }
    }
}
