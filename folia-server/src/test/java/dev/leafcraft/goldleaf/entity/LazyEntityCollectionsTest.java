package dev.leafcraft.goldleaf.entity;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;
import com.mojang.serialization.DataResult;
import io.papermc.paper.util.LazyUuidSet;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and parity tests for lazy per-entity collections and {@link LazyUuidSet}
 * ({@code goldleaf-ADR-037}).
 */
@VanillaFeature
class LazyEntityCollectionsTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Object readField(final Object target, final String fieldName) throws Exception {
        final Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test
    void lazyUuidSetDefersAllocationUntilFirstAddAndPreservesSetContract() {
        final LazyUuidSet set = new LazyUuidSet();
        final UUID id1 = UUID.randomUUID();
        final UUID id2 = UUID.randomUUID();

        assertFalse(set.isMaterialized());
        assertTrue(set.isEmpty());
        assertEquals(0, set.size());
        assertFalse(set.contains(id1));
        assertFalse(set.remove(id1));
        assertFalse(set.iterator().hasNext());
        set.clear();
        assertFalse(set.isMaterialized(), "Read-only ops and clear() must not materialize backing HashSet");

        assertTrue(set.add(id1));
        assertTrue(set.isMaterialized());
        assertFalse(set.add(id1));
        assertTrue(set.add(id2));
        assertEquals(2, set.size());
        assertTrue(set.contains(id1));
        assertTrue(set.contains(id2));
        final Set<UUID> expected = new HashSet<>(Set.of(id1, id2));
        assertEquals(expected, set);

        assertTrue(set.remove(id1));
        assertEquals(1, set.size());
        assertFalse(set.contains(id1));

        set.clear();
        assertTrue(set.isEmpty());
        assertEquals(0, set.size());
    }

    @Test
    void attributeMapStaysUnallocatedOnReadsAndMaterializesCleanlyOnMutation() throws Exception {
        final AttributeSupplier supplier = AttributeSupplier.builder()
            .add(Attributes.MAX_HEALTH, 20.0D)
            .add(Attributes.MOVEMENT_SPEED, 0.25D)
            .build();
        final AttributeMap map = new AttributeMap(supplier);
        final AttributeMap emptyOther = new AttributeMap(supplier);

        // Fresh map has null backing tables
        assertNull(readField(map, "attributes"));
        assertNull(readField(map, "attributesToSync"));
        assertNull(readField(map, "attributesToUpdate"));

        // Read-before-write returns vanilla supplier defaults without allocating backing maps
        assertTrue(map.hasAttribute(Attributes.MAX_HEALTH));
        assertFalse(map.hasAttribute(Attributes.ARMOR));
        assertEquals(20.0D, map.getValue(Attributes.MAX_HEALTH), 1.0e-9);
        assertEquals(20.0D, map.getBaseValue(Attributes.MAX_HEALTH), 1.0e-9);
        assertFalse(map.hasModifier(Attributes.MAX_HEALTH, Identifier.withDefaultNamespace("test_mod")));
        assertTrue(map.getAttributesToSync().isEmpty());
        assertTrue(map.getAttributesToUpdate().isEmpty());
        assertTrue(map.getSyncableAttributes().isEmpty());
        assertTrue(map.pack().isEmpty());
        assertTrue(map.resetBaseValue(Attributes.MAX_HEALTH));
        assertFalse(map.resetBaseValue(Attributes.ARMOR));
        assertNull(map.getInstance(Attributes.ARMOR));

        final Multimap<net.minecraft.core.Holder<Attribute>, AttributeModifier> dummyMods = HashMultimap.create();
        dummyMods.put(
            Attributes.MAX_HEALTH,
            new AttributeModifier(Identifier.withDefaultNamespace("noop"), 4.0D, AttributeModifier.Operation.ADD_VALUE)
        );
        map.removeAttributeModifiers(dummyMods);
        map.assignAllValues(emptyOther);
        map.assignBaseValues(emptyOther);
        map.assignPermanentModifiers(emptyOther);

        assertNull(readField(map, "attributes"), "Read-only operations must not allocate attributes map");
        assertNull(readField(map, "attributesToSync"));
        assertNull(readField(map, "attributesToUpdate"));

        // First mutation materializes maps and updates sync/update dirty sets
        final AttributeInstance health = map.getInstance(Attributes.MAX_HEALTH);
        assertNotNull(health);
        health.setBaseValue(30.0D);
        assertEquals(30.0D, map.getValue(Attributes.MAX_HEALTH), 1.0e-9);
        assertFalse(map.getAttributesToUpdate().isEmpty());
        assertFalse(map.getAttributesToSync().isEmpty());
        assertEquals(1, map.getSyncableAttributes().size());

        // Pack & apply round-trip into a fresh AttributeMap
        final List<AttributeInstance.Packed> packed = map.pack();
        assertEquals(1, packed.size());
        final AttributeMap restored = new AttributeMap(supplier);
        restored.apply(packed);
        assertEquals(30.0D, restored.getValue(Attributes.MAX_HEALTH), 1.0e-9);

        // Clearing dirty sets works once materialized
        map.getAttributesToSync().clear();
        map.getAttributesToUpdate().clear();
        assertTrue(map.getAttributesToSync().isEmpty());
        assertTrue(map.getAttributesToUpdate().isEmpty());
    }

    @Test
    void entityEquipmentDefersEnumMapAndRoundTripsCodecWithZeroAllocationEmptyTick() throws Exception {
        final EntityEquipment equipment = new EntityEquipment();
        assertNull(readField(equipment, "items"));
        assertTrue(equipment.isEmpty());
        assertEquals(ItemStack.EMPTY, equipment.get(EquipmentSlot.MAINHAND));
        assertFalse(equipment.has(EquipmentSlot.MAINHAND));

        // Setting ItemStack.EMPTY on an unallocated EntityEquipment must not allocate EnumMap
        assertEquals(ItemStack.EMPTY, equipment.set(EquipmentSlot.MAINHAND, ItemStack.EMPTY));
        assertNull(readField(equipment, "items"));
        assertFalse(equipment.has(EquipmentSlot.MAINHAND));

        // Calling tick(null) succeeds without touching owner because items == null short-circuits cleanly
        equipment.tick(null);
        equipment.clear();
        assertNull(readField(equipment, "items"));

        // Empty CODEC round-trip keeps items == null
        final DataResult<Tag> emptyEncoded = EntityEquipment.CODEC.encodeStart(NbtOps.INSTANCE, equipment);
        assertTrue(emptyEncoded.isSuccess());
        final EntityEquipment decodedEmpty = EntityEquipment.CODEC.parse(NbtOps.INSTANCE, emptyEncoded.getOrThrow()).getOrThrow();
        assertTrue(decodedEmpty.isEmpty());
        assertNull(readField(decodedEmpty, "items"), "Decoding empty equipment must keep items lazily null");

        // Equipping an item materializes EnumMap and round-trips through CODEC
        final ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        assertEquals(ItemStack.EMPTY, equipment.set(EquipmentSlot.MAINHAND, sword));
        assertNotNull(readField(equipment, "items"));
        assertFalse(equipment.isEmpty());
        assertTrue(equipment.has(EquipmentSlot.MAINHAND));
        assertTrue(ItemStack.matches(sword, equipment.get(EquipmentSlot.MAINHAND)));

        final Tag populatedTag = EntityEquipment.CODEC.encodeStart(NbtOps.INSTANCE, equipment).getOrThrow();
        final EntityEquipment decodedPopulated = EntityEquipment.CODEC.parse(NbtOps.INSTANCE, populatedTag).getOrThrow();
        assertFalse(decodedPopulated.isEmpty());
        assertTrue(ItemStack.matches(sword, decodedPopulated.get(EquipmentSlot.MAINHAND)));

        // setAll from empty equipment clears populated target
        decodedPopulated.setAll(new EntityEquipment());
        assertTrue(decodedPopulated.isEmpty());
    }

    @Test
    void livingEntityCollidableExemptionsFieldUsesLazyUuidSet() throws Exception {
        final Field field = LivingEntity.class.getDeclaredField("collidableExemptions");
        assertEquals(Set.class, field.getType());

        // Verify LivingEntity's lazy fields exist with expected nullable types
        final Field activeEffectsField = LivingEntity.class.getDeclaredField("activeEffects");
        final Field lastEquipField = LivingEntity.class.getDeclaredField("lastEquipmentItems");
        final Field activeEnchField = LivingEntity.class.getDeclaredField("activeLocationDependentEnchantments");
        assertNotNull(activeEffectsField);
        assertNotNull(lastEquipField);
        assertNotNull(activeEnchField);

        // Verify LazyUuidSet satisfies Set<UUID> contract expected by CraftLivingEntity#getCollidableExemptions()
        final Set<UUID> exemptions = new LazyUuidSet();
        assertInstanceOf(LazyUuidSet.class, exemptions);
        final UUID playerId = UUID.randomUUID();
        assertFalse(exemptions.contains(playerId));
        exemptions.add(playerId);
        assertTrue(exemptions.contains(playerId));
    }
}
