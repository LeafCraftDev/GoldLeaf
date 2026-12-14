package io.papermc.paper.threadedregions.spi;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * Zero-decompression shared-dictionary binary NBT codec with an indexed top-level field directory
 * for O(1) random-access field reads ({@code goldleaf-ADR-034}, {@code S-004}).
 *
 * <p>Wire layout for {@code CODEC_SHARED_DICT_V1 = 0x01}:
 * <pre>
 *   [codec: 1B = 0x01]
 *   [fieldCount: VarInt]
 *   [directory entries (fieldCount):
 *       key (1B dictId or 0xFF + UTF), typeId (1B), relativeOffset (VarInt), byteLength (VarInt)]
 *   [dataRegionStart = current stream offset]
 *   [concatenated field payloads...]
 * </pre>
 * Callers needing only a single top-level field (such as {@code "Pos"}, {@code "Dimension"}, or
 * {@code "Health"}) can call {@link #readTopLevelField(byte[], String)} to jump straight to that
 * field's offset without decoding {@code Inventory} or {@code recipeBook}.</p>
 */
public final class PlayerStateDictionaryCodec {

    public static final byte CODEC_SHARED_DICT_V1 = 0x01;
    public static final byte CODEC_GZIP_FALLBACK = 0x02;
    /** Payloads larger than this threshold automatically switch to {@link #CODEC_GZIP_FALLBACK} when GZIP is smaller. */
    public static final int GZIP_FALLBACK_THRESHOLD_BYTES = 32_768;

    private static final int MAX_DEPTH = 64;
    private static final int MAX_COLLECTION_ENTRIES = 16_384;

    private static final String[] SHARED_DICTIONARY = {
        "DataVersion", "Dimension", "Pos", "Motion", "Rotation", "FallDistance", "Fire", "Air",
        "OnGround", "Invulnerable", "PortalCooldown", "UUID", "Health", "AbsorptionAmount",
        "HurtTime", "HurtByTimestamp", "DeathTime", "FallFlying", "SleepingX", "SleepingY",
        "SleepingZ", "Brain", "memories", "Attributes", "attributes", "id", "base", "modifiers",
        "amount", "operation", "ActiveEffects", "active_effects", "amplifier", "duration",
        "ambient", "show_particles", "show_icon", "Inventory", "EnderItems", "SelectedItemSlot",
        "Slot", "count", "Count", "components", "tag", "Damage", "RepairCost", "Enchantments",
        "minecraft:enchantments", "minecraft:damage", "minecraft:custom_name", "minecraft:lore",
        "minecraft:container", "minecraft:bundle_contents", "minecraft:potion_contents",
        "foodLevel", "foodTickTimer", "foodSaturationLevel", "foodExhaustionLevel",
        "XpLevel", "XpP", "XpTotal", "XpSeed", "Score", "playerGameType", "previousPlayerGameType",
        "seenCredits", "abilities", "invulnerable", "instabuild", "mayBuild", "flying", "mayfly",
        "flySpeed", "walkSpeed", "recipeBook", "recipes", "toBeDisplayed", "isGuiOpen",
        "isFilteringCraftable", "isFurnaceGuiOpen", "isFurnaceFilteringCraftable",
        "isBlastingFurnaceGuiOpen", "isBlastingFurnaceFilteringCraftable",
        "isSmokerGuiOpen", "isSmokerFilteringCraftable", "warden_spawn_tracker",
        "warning_level", "ticks_since_last_warning", "cooldown_ticks", "ender_pearls",
        "ender_pearl_dimension", "respawn", "pos", "dimension", "angle", "forced",
        "WorldUUIDMost", "WorldUUIDLeast", "world", "Bukkit", "Paper", "Spigot",
        "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end",
        "minecraft:air", "minecraft:stone", "minecraft:cobblestone", "minecraft:dirt",
        "minecraft:oak_planks", "minecraft:torch", "minecraft:crafting_table",
        "minecraft:chest", "minecraft:ender_chest", "minecraft:shulker_box",
        "minecraft:diamond_sword", "minecraft:diamond_pickaxe", "minecraft:diamond_axe",
        "minecraft:diamond_shovel", "minecraft:netherite_sword", "minecraft:netherite_pickaxe",
        "minecraft:netherite_helmet", "minecraft:netherite_chestplate",
        "minecraft:netherite_leggings", "minecraft:netherite_boots",
        "minecraft:elytra", "minecraft:firework_rocket", "minecraft:totem_of_undying",
        "minecraft:golden_apple", "minecraft:enchanted_golden_apple", "minecraft:ender_pearl",
        "minecraft:obsidian", "minecraft:end_crystal", "minecraft:cooked_beef",
        "minecraft:golden_carrot", "minecraft:water_bucket", "minecraft:shield", "minecraft:bow",
        "minecraft:arrow", "minecraft:xp_bottle", "minecraft:generic.max_health",
        "minecraft:generic.movement_speed", "minecraft:generic.attack_damage",
        "minecraft:generic.armor", "minecraft:generic.armor_toughness",
        "minecraft:generic.knockback_resistance", "minecraft:player.block_interaction_range",
        "minecraft:player.entity_interaction_range", "minecraft:add_value",
        "minecraft:add_multiplied_base", "minecraft:add_multiplied_total"
    };

    private static final Map<String, Integer> DICT_TO_ID = buildLookup();

    private record FieldEntry(String key, byte typeId, int offset, int length) {
    }

    private static Map<String, Integer> buildLookup() {
        final Map<String, Integer> map = new HashMap<>(SHARED_DICTIONARY.length * 2);
        for (int i = 0; i < SHARED_DICTIONARY.length; i++) {
            map.put(SHARED_DICTIONARY[i], i);
        }
        return map;
    }

    private PlayerStateDictionaryCodec() {
    }

    public static byte[] encode(final CompoundTag tag) throws IOException {
        Objects.requireNonNull(tag, "tag");
        final var keys = tag.keySet();
        final List<FieldEntry> directory = new ArrayList<>(keys.size());
        final ByteArrayOutputStream dataBuf = new ByteArrayOutputStream(1024);
        try (DataOutputStream dataOut = new DataOutputStream(dataBuf)) {
            for (final String key : keys) {
                final Tag child = tag.get(key);
                if (child == null) {
                    continue;
                }
                final int start = dataBuf.size();
                writeTagPayload(dataOut, child, 1);
                dataOut.flush();
                final int len = dataBuf.size() - start;
                directory.add(new FieldEntry(key, child.getId(), start, len));
            }
        }
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(64 + directory.size() * 8 + dataBuf.size());
        try (DataOutputStream out = new DataOutputStream(outBuf)) {
            out.writeByte(CODEC_SHARED_DICT_V1);
            writeVarInt(out, directory.size());
            for (final FieldEntry entry : directory) {
                writeString(out, entry.key());
                out.writeByte(entry.typeId());
                writeVarInt(out, entry.offset());
                writeVarInt(out, entry.length());
            }
            dataBuf.writeTo(out);
        }
        final byte[] dictEncoded = outBuf.toByteArray();
        if (dictEncoded.length > GZIP_FALLBACK_THRESHOLD_BYTES) {
            final byte[] gzipped = encodeGzipFallback(tag);
            if (gzipped.length < dictEncoded.length) {
                return gzipped;
            }
        }
        return dictEncoded;
    }

    /**
     * Encodes {@code tag} using {@link #CODEC_GZIP_FALLBACK} ({@code 0x02} prefix + compressed NBT)
     * for oversized player snapshots (e.g., shulker-box-heavy inventories).
     *
     * @param tag player compound tag to encode
     * @return encoded payload bytes prefixed with {@link #CODEC_GZIP_FALLBACK}
     * @throws IOException if NBT compression fails
     */
    public static byte[] encodeGzipFallback(final CompoundTag tag) throws IOException {
        Objects.requireNonNull(tag, "tag");
        final ByteArrayOutputStream gzBuf = new ByteArrayOutputStream(4096);
        gzBuf.write(CODEC_GZIP_FALLBACK);
        NbtIo.writeCompressed(tag, gzBuf);
        return gzBuf.toByteArray();
    }

    /**
     * Performs direct random-access decoding of a single top-level field from a
     * {@link #CODEC_SHARED_DICT_V1} payload without decoding unrelated fields such as
     * {@code Inventory} or {@code recipeBook}.
     *
     * @param payload   encoded player-state payload bytes
     * @param fieldName top-level NBT field name to read
     * @return decoded tag for {@code fieldName}, or {@code null} if absent
     * @throws IOException if the payload is empty, malformed, or cannot be decoded
     */
    public static @Nullable Tag readTopLevelField(final byte[] payload, final String fieldName) throws IOException {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(fieldName, "fieldName");
        if (payload.length == 0) {
            throw new IOException("Empty player state payload");
        }
        if (payload[0] != CODEC_SHARED_DICT_V1) {
            return decode(payload).get(fieldName);
        }
        final ByteArrayInputStream bais = new ByteArrayInputStream(payload, 1, payload.length - 1);
        final DataInputStream in = new DataInputStream(bais);
        final int fieldCount = readVarInt(in);
        if (fieldCount < 0 || fieldCount > MAX_COLLECTION_ENTRIES) {
            throw new IOException("Top-level field count out of bounds: " + fieldCount);
        }
        byte matchedType = -1;
        int matchedOffset = -1;
        int matchedLength = -1;
        for (int i = 0; i < fieldCount; i++) {
            final String key = readString(in);
            final byte typeId = in.readByte();
            final int relOffset = readVarInt(in);
            final int length = readVarInt(in);
            if (matchedOffset < 0 && fieldName.equals(key)) {
                matchedType = typeId;
                matchedOffset = relOffset;
                matchedLength = length;
            }
        }
        if (matchedOffset < 0) {
            return null;
        }
        final int dataRegionStart = payload.length - bais.available();
        final int absStart = dataRegionStart + matchedOffset;
        if (absStart < dataRegionStart || matchedLength < 0 || absStart + matchedLength > payload.length) {
            throw new IOException("Corrupt field directory bounds for key '" + fieldName + "'");
        }
        try (DataInputStream fieldIn = new DataInputStream(new ByteArrayInputStream(payload, absStart, matchedLength))) {
            return readTagPayload(fieldIn, matchedType, 1);
        }
    }

    public static CompoundTag decode(final byte[] payload) throws IOException {
        Objects.requireNonNull(payload, "payload");
        if (payload.length == 0) {
            throw new IOException("Empty player state payload");
        }
        final byte codec = payload[0];
        if (codec == CODEC_SHARED_DICT_V1) {
            final ByteArrayInputStream bais = new ByteArrayInputStream(payload, 1, payload.length - 1);
            final DataInputStream in = new DataInputStream(bais);
            final int fieldCount = readVarInt(in);
            if (fieldCount < 0 || fieldCount > MAX_COLLECTION_ENTRIES) {
                throw new IOException("Top-level field count out of bounds: " + fieldCount);
            }
            final List<FieldEntry> directory = new ArrayList<>(fieldCount);
            for (int i = 0; i < fieldCount; i++) {
                final String key = readString(in);
                final byte typeId = in.readByte();
                final int relOffset = readVarInt(in);
                final int length = readVarInt(in);
                directory.add(new FieldEntry(key, typeId, relOffset, length));
            }
            final int dataRegionStart = payload.length - bais.available();
            final CompoundTag tag = new CompoundTag();
            for (final FieldEntry entry : directory) {
                final int absStart = dataRegionStart + entry.offset();
                if (absStart < dataRegionStart || entry.length() < 0 || absStart + entry.length() > payload.length) {
                    throw new IOException("Corrupt field directory bounds for key '" + entry.key() + "'");
                }
                try (DataInputStream fieldIn = new DataInputStream(
                    new ByteArrayInputStream(payload, absStart, entry.length())
                )) {
                    tag.put(entry.key(), readTagPayload(fieldIn, entry.typeId(), 1));
                }
            }
            return tag;
        }
        if (codec == CODEC_GZIP_FALLBACK) {
            return NbtIo.readCompressed(
                new ByteArrayInputStream(payload, 1, payload.length - 1),
                NbtAccounter.unlimitedHeap()
            );
        }
        // Backward-compatible detection for raw GZIP streams (magic 0x1F 0x8B)
        if (payload.length >= 2 && (payload[0] & 0xFF) == 0x1F && (payload[1] & 0xFF) == 0x8B) {
            return NbtIo.readCompressed(new ByteArrayInputStream(payload), NbtAccounter.unlimitedHeap());
        }
        throw new IOException("Unsupported player state codec byte: 0x" + Integer.toHexString(codec & 0xFF));
    }

    private static void writeString(final DataOutputStream out, final String value) throws IOException {
        final Integer dictId = DICT_TO_ID.get(value);
        if (dictId != null) {
            out.writeByte(dictId & 0xFF);
        } else {
            out.writeByte(0xFF);
            out.writeUTF(value);
        }
    }

    private static String readString(final DataInputStream in) throws IOException {
        final int code = in.readUnsignedByte();
        if (code == 0xFF) {
            return in.readUTF();
        }
        if (code >= SHARED_DICTIONARY.length) {
            throw new IOException("Invalid shared dictionary index: " + code);
        }
        return SHARED_DICTIONARY[code];
    }

    private static void writeCompound(final DataOutputStream out, final CompoundTag tag, final int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("NBT depth exceeded max " + MAX_DEPTH);
        }
        final var keys = tag.keySet();
        writeVarInt(out, keys.size());
        for (final String key : keys) {
            final Tag child = tag.get(key);
            if (child == null) {
                continue;
            }
            out.writeByte(child.getId());
            writeString(out, key);
            writeTagPayload(out, child, depth + 1);
        }
    }

    private static CompoundTag readCompound(final DataInputStream in, final int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("NBT depth exceeded max " + MAX_DEPTH);
        }
        final int size = readVarInt(in);
        if (size < 0 || size > MAX_COLLECTION_ENTRIES) {
            throw new IOException("Compound size out of bounds: " + size);
        }
        final CompoundTag tag = new CompoundTag();
        for (int i = 0; i < size; i++) {
            final byte typeId = in.readByte();
            final String key = readString(in);
            tag.put(key, readTagPayload(in, typeId, depth + 1));
        }
        return tag;
    }

    private static void writeTagPayload(final DataOutputStream out, final Tag tag, final int depth) throws IOException {
        switch (tag.getId()) {
            case Tag.TAG_BYTE -> out.writeByte(((ByteTag) tag).byteValue());
            case Tag.TAG_SHORT -> out.writeShort(((ShortTag) tag).shortValue());
            case Tag.TAG_INT -> writeVarInt(out, ((IntTag) tag).intValue());
            case Tag.TAG_LONG -> out.writeLong(((LongTag) tag).longValue());
            case Tag.TAG_FLOAT -> out.writeFloat(((FloatTag) tag).floatValue());
            case Tag.TAG_DOUBLE -> out.writeDouble(((DoubleTag) tag).doubleValue());
            case Tag.TAG_BYTE_ARRAY -> {
                final byte[] arr = ((ByteArrayTag) tag).getAsByteArray();
                writeVarInt(out, arr.length);
                out.write(arr);
            }
            case Tag.TAG_STRING -> writeString(out, ((StringTag) tag).value());
            case Tag.TAG_LIST -> {
                final ListTag list = (ListTag) tag;
                writeVarInt(out, list.size());
                for (int i = 0; i < list.size(); i++) {
                    final Tag element = list.get(i);
                    out.writeByte(element.getId());
                    writeTagPayload(out, element, depth + 1);
                }
            }
            case Tag.TAG_COMPOUND -> writeCompound(out, (CompoundTag) tag, depth);
            case Tag.TAG_INT_ARRAY -> {
                final int[] arr = ((IntArrayTag) tag).getAsIntArray();
                writeVarInt(out, arr.length);
                for (final int v : arr) {
                    out.writeInt(v);
                }
            }
            case Tag.TAG_LONG_ARRAY -> {
                final long[] arr = ((LongArrayTag) tag).getAsLongArray();
                writeVarInt(out, arr.length);
                for (final long v : arr) {
                    out.writeLong(v);
                }
            }
            default -> throw new IOException("Unsupported NBT tag id: " + tag.getId());
        }
    }

    private static Tag readTagPayload(final DataInputStream in, final byte typeId, final int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("NBT depth exceeded max " + MAX_DEPTH);
        }
        return switch (typeId) {
            case Tag.TAG_BYTE -> ByteTag.valueOf(in.readByte());
            case Tag.TAG_SHORT -> ShortTag.valueOf(in.readShort());
            case Tag.TAG_INT -> IntTag.valueOf(readVarInt(in));
            case Tag.TAG_LONG -> LongTag.valueOf(in.readLong());
            case Tag.TAG_FLOAT -> FloatTag.valueOf(in.readFloat());
            case Tag.TAG_DOUBLE -> DoubleTag.valueOf(in.readDouble());
            case Tag.TAG_BYTE_ARRAY -> {
                final int len = readVarInt(in);
                if (len < 0 || len > 65_536) {
                    throw new IOException("ByteArrayTag length out of bounds: " + len);
                }
                final byte[] arr = in.readNBytes(len);
                if (arr.length != len) {
                    throw new IOException("Truncated ByteArrayTag");
                }
                yield new ByteArrayTag(arr);
            }
            case Tag.TAG_STRING -> StringTag.valueOf(readString(in));
            case Tag.TAG_LIST -> {
                final int len = readVarInt(in);
                if (len < 0 || len > MAX_COLLECTION_ENTRIES) {
                    throw new IOException("ListTag length out of bounds: " + len);
                }
                final ListTag list = new ListTag();
                for (int i = 0; i < len; i++) {
                    final byte elemType = in.readByte();
                    list.add(readTagPayload(in, elemType, depth + 1));
                }
                yield list;
            }
            case Tag.TAG_COMPOUND -> readCompound(in, depth);
            case Tag.TAG_INT_ARRAY -> {
                final int len = readVarInt(in);
                if (len < 0 || len > MAX_COLLECTION_ENTRIES) {
                    throw new IOException("IntArrayTag length out of bounds: " + len);
                }
                final int[] arr = new int[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = in.readInt();
                }
                yield new IntArrayTag(arr);
            }
            case Tag.TAG_LONG_ARRAY -> {
                final int len = readVarInt(in);
                if (len < 0 || len > MAX_COLLECTION_ENTRIES) {
                    throw new IOException("LongArrayTag length out of bounds: " + len);
                }
                final long[] arr = new long[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = in.readLong();
                }
                yield new LongArrayTag(arr);
            }
            default -> throw new IOException("Unsupported NBT tag id: " + typeId);
        };
    }

    private static void writeVarInt(final DataOutputStream out, final int value) throws IOException {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }

    private static int readVarInt(final DataInputStream in) throws IOException {
        int result = 0;
        int shift = 0;
        while (shift < 35) {
            final int b = in.readUnsignedByte();
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
        }
        throw new IOException("Malformed VarInt in player state payload");
    }
}
