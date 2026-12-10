package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Cleaner;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ambient.Bat;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Per-region persistent write-through DMA entity state bound to a single
 * {@link RegionizedWorldData} ({@code F-001}, {@code S-002}, {@code goldleaf-ADR-027}).
 *
 * <p>Eliminates per-tick Java entity-marshaling loops: entities acquire a dense slot on
 * {@link RegionizedWorldData#addEntityTickingEntity}, write bounds directly into the
 * 4096-byte page-aligned off-heap {@code EntityIn32} slab on {@link Entity#setBoundingBox},
 * and release their slot in O(1) via swap-remove on
 * {@link RegionizedWorldData#removeEntityTickingEntity}. At tick start,
 * {@link EntitySlabTickCoordinator} performs a single contiguous {@code MemorySegment.copy}
 * of only {@code count * 32} active bytes into the double-buffered pinned DMA slab.</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-027, goldleaf-ADR-028, goldleaf-ADR-029
 * @trace F-001, S-001, S-002, S-005
 */
@NullMarked
public final class RegionEntitySlabState implements AutoCloseable {

    public static final float MAX_SAFE_HALF_EXTENT = 1.95f;

    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final NativeOffHeapAllocator.SegmentPool SLAB_POOL = new NativeOffHeapAllocator.SegmentPool(
        4096L,
        2L * 1024L * 1024L,
        16,
        32L * 1024L * 1024L,
        4096L
    );

    private final int capacity;
    private final NativeOffHeapAllocator.NativeBlock backingBlock;
    private final MemorySegment liveIn;
    private final @Nullable Entity[] slotToEntity;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Cleaner.Cleanable cleanable;

    private int count;
    private int oversizedCount;
    private boolean needsFullSync = true;

    public RegionEntitySlabState(final int requestedCapacity) {
        this.capacity = (Math.max(64, Math.min(65536, requestedCapacity)) + 63) & ~63;
        final long bytes = (((long) this.capacity * EntityComputeSlab.ENTITY_IN_STRIDE) + 4095L) & ~4095L;
        this.backingBlock = SLAB_POOL.acquire(bytes);
        this.liveIn = this.backingBlock.segment().asSlice(0L, bytes);
        this.slotToEntity = new Entity[this.capacity];
        this.cleanable = NativeOffHeapAllocator.registerOwnerReleaseCleaner(
            this,
            this.backingBlock,
            SLAB_POOL,
            this.closed
        );
    }

    public static void shutdownAll() {
        SLAB_POOL.drainAll();
    }

    public int capacity() {
        return this.capacity;
    }

    public int count() {
        return this.count;
    }

    public boolean hasOversized() {
        return this.oversizedCount > 0;
    }

    public MemorySegment liveIn() {
        return this.liveIn;
    }

    public boolean needsFullSync() {
        return this.needsFullSync;
    }

    public void markNeedsFullSync() {
        this.needsFullSync = true;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    public static boolean isStandardPushEntityType(final Entity entity) {
        return !(entity instanceof IronGolem)
            && !(entity instanceof Warden)
            && !(entity instanceof SulfurCube)
            && !(entity instanceof Bat)
            && !(entity instanceof ArmorStand)
            && !(entity instanceof Parrot);
    }

    public static boolean isSimplePushableCandidate(final Entity entity) {
        if (!(entity instanceof LivingEntity living) || entity instanceof Player || !isStandardPushEntityType(entity)) {
            return false;
        }
        return living.isPushable()
            && !living.isVehicle()
            && !living.isPassenger()
            && !living.noPhysics
            && !living.isSleeping()
            && living.collides
            && living.collidableExemptions.isEmpty()
            && living.getTeam() == null;
    }

    public static int computeFlags(final Entity entity, final float halfW, final float halfZ) {
        int flags = (entity instanceof Mob) ? EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE : 0;
        if (!entity.isPushable()) {
            return flags;
        }
        flags |= EntityComputeSlab.FLAG_PUSHABLE;
        if (halfW > MAX_SAFE_HALF_EXTENT || halfZ > MAX_SAFE_HALF_EXTENT) {
            flags |= EntityComputeSlab.FLAG_OVERSIZED;
        } else if (isSimplePushableCandidate(entity)) {
            flags |= EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
        }
        return flags;
    }

    public void registerEntity(final Entity entity) {
        if (this.closed.get() || this.needsFullSync || entity.isRemoved()) {
            return;
        }
        if (entity.goldleafSlabState == this && entity.goldleafSlabSlot >= 0) {
            return;
        }
        if (this.count >= this.capacity) {
            return;
        }
        final int slot = this.count++;
        this.slotToEntity[slot] = entity;
        entity.goldleafSlabState = this;
        entity.goldleafSlabSlot = slot;
        writeFullEntity(slot, entity, false);
    }

    public void unregisterEntity(final Entity entity) {
        if (this.closed.get() || entity.goldleafSlabState != this) {
            return;
        }
        final int slot = entity.goldleafSlabSlot;
        entity.goldleafSlabState = null;
        entity.goldleafSlabSlot = -1;
        if (slot < 0 || slot >= this.count || this.slotToEntity[slot] != entity) {
            this.needsFullSync = true;
            return;
        }
        final long offSlot = (long) slot * EntityComputeSlab.ENTITY_IN_STRIDE;
        final int oldFlags = this.liveIn.get(INT_LE, offSlot + 28L);
        if ((oldFlags & EntityComputeSlab.FLAG_OVERSIZED) != 0) {
            this.oversizedCount = Math.max(0, this.oversizedCount - 1);
        }
        final int lastSlot = --this.count;
        if (slot != lastSlot) {
            final Entity moved = this.slotToEntity[lastSlot];
            final long offLast = (long) lastSlot * EntityComputeSlab.ENTITY_IN_STRIDE;
            MemorySegment.copy(this.liveIn, offLast, this.liveIn, offSlot, EntityComputeSlab.ENTITY_IN_STRIDE);
            this.slotToEntity[slot] = moved;
            if (moved != null) {
                moved.goldleafSlabSlot = slot;
            }
        }
        this.slotToEntity[lastSlot] = null;
    }

    /**
     * Direct write-through from {@link Entity#setBoundingBox(AABB)} into a single 32-byte
     * half-cacheline in {@link #liveIn}. Zero allocations, zero per-tick marshaling.
     */
    public void writeBounds(
        final int slot,
        final double minX,
        final double minY,
        final double minZ,
        final double maxX,
        final double maxY,
        final double maxZ
    ) {
        if (this.closed.get() || slot < 0 || slot >= this.count) {
            return;
        }
        final float cx = (float) ((minX + maxX) * 0.5D);
        final float cy = (float) ((minY + maxY) * 0.5D);
        final float cz = (float) ((minZ + maxZ) * 0.5D);
        final float hw = (float) ((maxX - minX) * 0.5D);
        final float hy = (float) ((maxY - minY) * 0.5D);
        final float hz = (float) ((maxZ - minZ) * 0.5D);

        final long base = (long) slot * EntityComputeSlab.ENTITY_IN_STRIDE;
        this.liveIn.set(FLOAT_LE, base, cx);
        this.liveIn.set(FLOAT_LE, base + 4L, cy);
        this.liveIn.set(FLOAT_LE, base + 8L, cz);
        this.liveIn.set(FLOAT_LE, base + 12L, hw);
        this.liveIn.set(FLOAT_LE, base + 16L, hy);
        this.liveIn.set(FLOAT_LE, base + 20L, hz);

        final boolean nowOversized = hw > MAX_SAFE_HALF_EXTENT || hz > MAX_SAFE_HALF_EXTENT;
        if (nowOversized || this.oversizedCount > 0) {
            final int oldFlags = this.liveIn.get(INT_LE, base + 28L);
            if ((oldFlags & EntityComputeSlab.FLAG_PUSHABLE) != 0) {
                final boolean wasOversized = (oldFlags & EntityComputeSlab.FLAG_OVERSIZED) != 0;
                if (wasOversized != nowOversized) {
                    int newFlags = oldFlags;
                    if (nowOversized) {
                        newFlags = (newFlags | EntityComputeSlab.FLAG_OVERSIZED) & ~EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
                        this.oversizedCount++;
                    } else {
                        newFlags &= ~EntityComputeSlab.FLAG_OVERSIZED;
                        this.oversizedCount = Math.max(0, this.oversizedCount - 1);
                    }
                    this.liveIn.set(INT_LE, base + 28L, newFlags);
                }
            }
        }
    }

    public int readLiveFlags(final int slot) {
        if (this.closed.get() || slot < 0 || slot >= this.count) {
            return 0;
        }
        return this.liveIn.get(INT_LE, (long) slot * EntityComputeSlab.ENTITY_IN_STRIDE + 28L);
    }

    public void updateLiveFlags(final int slot, final int newFlags) {
        if (this.closed.get() || slot < 0 || slot >= this.count) {
            return;
        }
        final long off = (long) slot * EntityComputeSlab.ENTITY_IN_STRIDE + 28L;
        final int oldFlags = this.liveIn.get(INT_LE, off);
        if (oldFlags == newFlags) {
            return;
        }
        final boolean wasOversized = (oldFlags & EntityComputeSlab.FLAG_OVERSIZED) != 0;
        final boolean nowOversized = (newFlags & EntityComputeSlab.FLAG_OVERSIZED) != 0;
        if (wasOversized != nowOversized) {
            if (nowOversized) {
                this.oversizedCount++;
            } else {
                this.oversizedCount = Math.max(0, this.oversizedCount - 1);
            }
        }
        this.liveIn.set(INT_LE, off, newFlags);
    }

    /**
     * One-time bulk synchronization after lazy creation or a Folia region merge/split.
     * Steady-state ticks never invoke this method.
     */
    public void syncAllFrom(final RegionizedWorldData worldData) {
        if (this.closed.get()) {
            return;
        }
        clearSlotsOnly();
        worldData.forEachTickingEntity(entity -> {
            if (this.count >= this.capacity || entity.isRemoved()) {
                return;
            }
            final int slot = this.count++;
            this.slotToEntity[slot] = entity;
            entity.goldleafSlabState = this;
            entity.goldleafSlabSlot = slot;
            writeFullEntity(slot, entity, false);
        });
        this.needsFullSync = false;
    }

    private void writeFullEntity(final int slot, final Entity entity, final boolean checkOldOversized) {
        final AABB box = entity.getBoundingBox();
        final float cx = (float) ((box.minX + box.maxX) * 0.5D);
        final float cy = (float) ((box.minY + box.maxY) * 0.5D);
        final float cz = (float) ((box.minZ + box.maxZ) * 0.5D);
        final float hw = (float) ((box.maxX - box.minX) * 0.5D);
        final float hy = (float) ((box.maxY - box.minY) * 0.5D);
        final float hz = (float) ((box.maxZ - box.minZ) * 0.5D);
        final int flags = computeFlags(entity, hw, hz);

        final long base = (long) slot * EntityComputeSlab.ENTITY_IN_STRIDE;
        if (checkOldOversized) {
            final int oldFlags = this.liveIn.get(INT_LE, base + 28L);
            if ((oldFlags & EntityComputeSlab.FLAG_OVERSIZED) != 0) {
                this.oversizedCount = Math.max(0, this.oversizedCount - 1);
            }
        }
        if ((flags & EntityComputeSlab.FLAG_OVERSIZED) != 0) {
            this.oversizedCount++;
        }
        this.liveIn.set(FLOAT_LE, base, cx);
        this.liveIn.set(FLOAT_LE, base + 4L, cy);
        this.liveIn.set(FLOAT_LE, base + 8L, cz);
        this.liveIn.set(FLOAT_LE, base + 12L, hw);
        this.liveIn.set(FLOAT_LE, base + 16L, hy);
        this.liveIn.set(FLOAT_LE, base + 20L, hz);
        this.liveIn.set(FLOAT_LE, base + 24L, 0.0f);
        this.liveIn.set(INT_LE, base + 28L, flags);
    }

    private void clearSlotsOnly() {
        for (int i = 0; i < this.count; i++) {
            final Entity e = this.slotToEntity[i];
            if (e != null && e.goldleafSlabState == this) {
                e.goldleafSlabState = null;
                e.goldleafSlabSlot = -1;
            }
        }
        Arrays.fill(this.slotToEntity, 0, this.count, null);
        this.count = 0;
        this.oversizedCount = 0;
    }

    public void detachAll() {
        clearSlotsOnly();
        close();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        SLAB_POOL.release(this.backingBlock);
        this.cleanable.clean();
    }
}
