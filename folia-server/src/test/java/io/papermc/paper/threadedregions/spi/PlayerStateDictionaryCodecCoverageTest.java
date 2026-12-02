package io.papermc.paper.threadedregions.spi;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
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
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerStateDictionaryCodecCoverageTest {

    @Test
    void roundTripsAllNbtTagTypesAndRandomAccessReads() throws Exception {
        final CompoundTag root = new CompoundTag();
        root.put("DataVersion", IntTag.valueOf(4189));
        root.put("Health", FloatTag.valueOf(19.5f));
        root.put("FallDistance", DoubleTag.valueOf(3.25d));
        root.put("OnGround", ByteTag.valueOf((byte) 1));
        root.put("Fire", ShortTag.valueOf((short) 42));
        root.put("WorldUUIDMost", LongTag.valueOf(0x1122334455667788L));
        root.put("Dimension", StringTag.valueOf("minecraft:overworld"));
        root.put("custom_string_key", StringTag.valueOf("custom_non_dict_value"));
        root.put("raw_bytes", new ByteArrayTag(new byte[] {1, 2, 3, 4, 5}));
        root.put("int_arr", new IntArrayTag(new int[] {10, -20, 300_000}));
        root.put("long_arr", new LongArrayTag(new long[] {1L, -2L, Long.MAX_VALUE}));

        final ListTag list = new ListTag();
        list.add(StringTag.valueOf("minecraft:diamond_sword"));
        list.add(StringTag.valueOf("custom_item"));
        root.put("Inventory", list);

        final CompoundTag nested = new CompoundTag();
        nested.put("foodLevel", IntTag.valueOf(20));
        nested.put("nested_bytes", new ByteArrayTag(new byte[] {9, 8}));
        nested.put("nested_ints", new IntArrayTag(new int[] {7, 6}));
        nested.put("nested_longs", new LongArrayTag(new long[] {5L, 4L}));
        root.put("abilities", nested);

        final byte[] encoded = PlayerStateDictionaryCodec.encode(root);
        assertEquals(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1, encoded[0]);

        final CompoundTag decoded = PlayerStateDictionaryCodec.decode(encoded);
        assertEquals(4189, decoded.getInt("DataVersion").orElseThrow());
        assertEquals(19.5f, decoded.getFloat("Health").orElseThrow());
        assertEquals(3.25d, decoded.getDouble("FallDistance").orElseThrow());
        assertEquals((byte) 1, decoded.getByte("OnGround").orElseThrow());
        assertEquals((short) 42, decoded.getShort("Fire").orElseThrow());
        assertEquals(0x1122334455667788L, decoded.getLong("WorldUUIDMost").orElseThrow());
        assertEquals("minecraft:overworld", decoded.getString("Dimension").orElseThrow());
        assertEquals("custom_non_dict_value", decoded.getString("custom_string_key").orElseThrow());
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, decoded.getByteArray("raw_bytes").orElseThrow());
        assertArrayEquals(new int[] {10, -20, 300_000}, decoded.getIntArray("int_arr").orElseThrow());
        assertArrayEquals(new long[] {1L, -2L, Long.MAX_VALUE}, decoded.getLongArray("long_arr").orElseThrow());
        assertEquals(2, decoded.getList("Inventory").orElseThrow().size());
        assertEquals(20, decoded.getCompound("abilities").orElseThrow().getInt("foodLevel").orElseThrow());

        final Tag posTag = PlayerStateDictionaryCodec.readTopLevelField(encoded, "Dimension");
        assertNotNull(posTag);
        assertEquals("minecraft:overworld", ((StringTag) posTag).value());
        assertNull(PlayerStateDictionaryCodec.readTopLevelField(encoded, "DoesNotExist"));
    }

    @Test
    void supportsGzipFallbackRawGzipAndOversizedThreshold() throws Exception {
        final CompoundTag large = new CompoundTag();
        final StringBuilder repetitive = new StringBuilder();
        for (int i = 0; i < 4000; i++) {
            repetitive.append("minecraft:stone_");
        }
        large.put("Dimension", StringTag.valueOf("minecraft:the_nether"));
        large.put("big_blob", StringTag.valueOf(repetitive.toString()));

        final byte[] autoEncoded = PlayerStateDictionaryCodec.encode(large);
        assertEquals(PlayerStateDictionaryCodec.CODEC_GZIP_FALLBACK, autoEncoded[0]);
        final CompoundTag decodedAuto = PlayerStateDictionaryCodec.decode(autoEncoded);
        assertEquals("minecraft:the_nether", decodedAuto.getString("Dimension").orElseThrow());

        // readTopLevelField falls back to full decode on non-V1 codec
        final Tag dim = PlayerStateDictionaryCodec.readTopLevelField(autoEncoded, "Dimension");
        assertNotNull(dim);
        assertEquals("minecraft:the_nether", ((StringTag) dim).value());

        // Raw GZIP stream (magic 0x1F 0x8B)
        final ByteArrayOutputStream rawGz = new ByteArrayOutputStream();
        NbtIo.writeCompressed(large, rawGz);
        final CompoundTag decodedRawGz = PlayerStateDictionaryCodec.decode(rawGz.toByteArray());
        assertEquals("minecraft:the_nether", decodedRawGz.getString("Dimension").orElseThrow());
    }

    @Test
    void rejectsMalformedPayloadsBoundsDepthAndUnsupportedTags() throws Exception {
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(new byte[0]));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.readTopLevelField(new byte[0], "Pos"));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(new byte[] {0x7F, 0x00}));

        // Out-of-bounds fieldCount in V1 decode & readTopLevelField
        final byte[] badFieldCount = buildBytes(out -> {
            out.writeByte(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1);
            writeVarInt(out, 20_000);
        });
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badFieldCount));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.readTopLevelField(badFieldCount, "Pos"));

        // Corrupt directory bounds (offset + length > payload.length)
        final byte[] badBounds = buildBytes(out -> {
            out.writeByte(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1);
            writeVarInt(out, 1);
            out.writeByte(0); // dict[0] = "DataVersion"
            out.writeByte(Tag.TAG_INT);
            writeVarInt(out, 0);
            writeVarInt(out, 999);
        });
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badBounds));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.readTopLevelField(badBounds, "DataVersion"));

        // Invalid dictionary index
        final byte[] badDict = buildBytes(out -> {
            out.writeByte(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1);
            writeVarInt(out, 1);
            out.writeByte(0xFE);
            out.writeByte(Tag.TAG_BYTE);
            writeVarInt(out, 0);
            writeVarInt(out, 1);
            out.writeByte(0);
        });
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badDict));

        // Malformed VarInt (6 continuation bytes)
        final byte[] badVarInt = new byte[] {
            PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1,
            (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80
        };
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badVarInt));

        // Unsupported NBT tag id
        final byte[] badTagId = buildBytes(out -> {
            out.writeByte(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1);
            writeVarInt(out, 1);
            out.writeByte(0);
            out.writeByte(99);
            writeVarInt(out, 0);
            writeVarInt(out, 0);
        });
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badTagId));

        // ByteArrayTag length out of bounds (> 65536) and truncated
        final byte[] badByteArrLen = buildSingleField(Tag.TAG_BYTE_ARRAY, out -> writeVarInt(out, 70_000));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badByteArrLen));

        final byte[] truncByteArr = buildSingleField(Tag.TAG_BYTE_ARRAY, out -> {
            writeVarInt(out, 10);
            out.write(new byte[] {1, 2});
        });
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(truncByteArr));

        // ListTag, IntArrayTag, LongArrayTag, CompoundTag out of bounds
        final byte[] badListLen = buildSingleField(Tag.TAG_LIST, out -> writeVarInt(out, 20_000));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badListLen));
        final byte[] badIntArrLen = buildSingleField(Tag.TAG_INT_ARRAY, out -> writeVarInt(out, 20_000));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badIntArrLen));
        final byte[] badLongArrLen = buildSingleField(Tag.TAG_LONG_ARRAY, out -> writeVarInt(out, 20_000));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badLongArrLen));
        final byte[] badCompoundLen = buildSingleField(Tag.TAG_COMPOUND, out -> writeVarInt(out, 20_000));
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.decode(badCompoundLen));

        // Max depth exceeded on encode (> 64 nested compounds)
        CompoundTag deep = new CompoundTag();
        CompoundTag cursor = deep;
        for (int i = 0; i < 66; i++) {
            final CompoundTag next = new CompoundTag();
            cursor.put("n", next);
            cursor = next;
        }
        final CompoundTag tooDeep = deep;
        assertThrows(IOException.class, () -> PlayerStateDictionaryCodec.encode(tooDeep));
        assertTrue(tooDeep.contains("n"));
    }

    @FunctionalInterface
    private interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] buildBytes(final Writer writer) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writer.write(out);
        }
        return baos.toByteArray();
    }

    private static byte[] buildSingleField(final byte typeId, final Writer payloadWriter) throws IOException {
        final byte[] fieldBytes = buildBytes(payloadWriter);
        return buildBytes(out -> {
            out.writeByte(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1);
            writeVarInt(out, 1);
            out.writeByte(0);
            out.writeByte(typeId);
            writeVarInt(out, 0);
            writeVarInt(out, fieldBytes.length);
            out.write(fieldBytes);
        });
    }

    private static void writeVarInt(final DataOutputStream out, final int value) throws IOException {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }
}
