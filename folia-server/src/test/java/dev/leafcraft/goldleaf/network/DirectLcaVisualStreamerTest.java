package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi;
import com.mojang.serialization.Lifecycle;
import dev.leafcraft.goldleaf.storage.GhostChunkInvalidationRegistry;
import dev.leafcraft.goldleaf.storage.GhostViewRingTracker;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.Nbt;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@code goldleaf-ADR-040} Pillar 2 ({@link DirectLcaVisualStreamer}):
 * direct {@code .lca -> ClientboundLevelChunkWithLightPacket} wire-byte parity with hydrated
 * {@code LevelChunkSection}s, unlit/non-FULL fail-closed fallback, zero-hydration streaming,
 * and {@link GhostViewRingTracker} recall digest skip + invalidation.
 *
 * @governedBy goldleaf-ADR-040
 * @trace S-002, S-004, S-005
 */
class DirectLcaVisualStreamerTest {

    private static MappedRegistry<Biome> biomeRegistry;
    private static Holder<Biome> plainsBiome;
    private static Holder<Biome> desertBiome;
    private static PalettedContainerFactory containerFactory;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        plainsBiome = registerBiome(biomeRegistry, "minecraft:plains");
        desertBiome = registerBiome(biomeRegistry, "minecraft:desert");
        biomeRegistry.freeze();
        containerFactory = new PalettedContainerFactory(
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
            Blocks.AIR.defaultBlockState(),
            null,
            Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
            plainsBiome,
            null,
            null
        );
    }

    private static Holder<Biome> registerBiome(final MappedRegistry<Biome> reg, final String name) {
        final Biome biome = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8F)
            .downfall(0.4F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        return reg.register(
            ResourceKey.create(Registries.BIOME, Identifier.parse(name)),
            biome,
            RegistrationInfo.BUILT_IN
        );
    }

    private static LinkedHashMap<String, Object> buildFullLitChunkNbt(
        final int chunkX,
        final int chunkZ,
        final String status,
        final boolean isLightOn
    ) {
        final LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", 4671);
        root.put("xPos", chunkX);
        root.put("yPos", -4);
        root.put("zPos", chunkZ);
        root.put("Status", status);
        root.put("LastUpdate", 42L);
        root.put("InhabitedTime", 7L);
        root.put("isLightOn", (byte) (isLightOn ? 1 : 0));

        final List<Object> sections = new ArrayList<>(24);
        for (int s = 0; s < 24; s++) {
            final int sy = -4 + s;
            final LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
            sec.put("Y", (byte) sy);

            final LinkedHashMap<String, Object> bs = new LinkedHashMap<>();
            if (s == 0) {
                final LinkedHashMap<String, Object> p0 = new LinkedHashMap<>();
                p0.put("Name", "minecraft:bedrock");
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(p0)));
            } else if (s == 4) {
                final LinkedHashMap<String, Object> p0 = new LinkedHashMap<>();
                p0.put("Name", "minecraft:air");
                final LinkedHashMap<String, Object> p1 = new LinkedHashMap<>();
                p1.put("Name", "minecraft:stone");
                final LinkedHashMap<String, Object> p2 = new LinkedHashMap<>();
                p2.put("Name", "minecraft:dirt");
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(p0, p1, p2)));
                final long[] words = new long[256];
                words[0] = (1L) | (2L << 4) | (1L << 12);
                words[12] = (2L << 8) | (1L << 24);
                words[255] = (1L << 60);
                bs.put("data", words);
            } else {
                final LinkedHashMap<String, Object> p0 = new LinkedHashMap<>();
                p0.put("Name", "minecraft:air");
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(p0)));
            }
            sec.put("block_states", bs);

            final LinkedHashMap<String, Object> biomes = new LinkedHashMap<>();
            if (s == 4) {
                biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains", "minecraft:desert")));
                biomes.put("data", new long[] { 0xAAAA_AAAA_AAAA_AAAAL });
            } else {
                biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains")));
            }
            sec.put("biomes", biomes);

            if (isLightOn) {
                if (s >= 10) {
                    final byte[] fullSky = new byte[2048];
                    Arrays.fill(fullSky, (byte) 0xFF);
                    sec.put("SkyLight", fullSky);
                } else if (s == 4) {
                    final byte[] gradSky = new byte[2048];
                    final byte[] gradBlock = new byte[2048];
                    for (int i = 0; i < 2048; i++) {
                        gradSky[i] = (byte) (((i & 0xF) << 4) | ((i + 1) & 0xF));
                        gradBlock[i] = (byte) ((((i + 3) & 0xF) << 4) | (i & 0xF));
                    }
                    sec.put("SkyLight", gradSky);
                    sec.put("BlockLight", gradBlock);
                }
            }
            sections.add(sec);
        }
        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, sections));
        return root;
    }

    @Test
    void directLcaPacketMatchesHydratedSectionsAndLightBitForBit(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(regionDir, false)) {
            storage.writeChunkCompound(5, -3, buildFullLitChunkNbt(5, -3, "minecraft:full", true));
            storage.writeChunkCompound(6, -3, buildFullLitChunkNbt(6, -3, "minecraft:full", false));
            storage.writeChunkCompound(7, -3, buildFullLitChunkNbt(7, -3, "minecraft:features", true));
            storage.flush();

            // 1. Presence probe is strictly non-blocking and accurate (seeded empty regions fast-absent)
            assertEquals(LcaRegionFileStorage.PresenceState.PRESENT, storage.tryCheckPresenceNonBlocking(5, -3));
            assertEquals(LcaRegionFileStorage.PresenceState.ABSENT, storage.tryCheckPresenceNonBlocking(9, -3));
            assertEquals(LcaRegionFileStorage.PresenceState.ABSENT, storage.tryCheckPresenceNonBlocking(9, 9));
            try (LcaRegionFileStorage coldStorage = new LcaRegionFileStorage(regionDir, false)) {
                LcaRegionReader.invalidateFileCache(regionDir.resolve("r.0.-1.lca"));
                assertEquals(LcaRegionFileStorage.PresenceState.UNKNOWN_COLD_REGION, coldStorage.tryCheckPresenceNonBlocking(5, -3));
                assertEquals(LcaRegionFileStorage.PresenceState.ABSENT, coldStorage.tryCheckPresenceNonBlocking(9, 9));
            }

            // 2. Direct stream encoding of FULL + lit chunk produces exact Vanilla wire sections & light masks
            final LcaRegionReader.DirectOffHeapChunkView rawView = storage.readDirectOffHeapChunkView(
                5, -3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(rawView);
            final LcaRegionReader.DirectOffHeapChunkView bound = rawView.bind();
            assertNotNull(bound);
            final LcaDecodedChunkMeta meta = bound.directMeta();
            assertNotNull(meta);

            final DirectLcaVisualStreamer.EncodedDirectPacket encoded = DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                5, -3, "minecraft:overworld", bound, meta, biomeRegistry, plainsBiome, -4, 19, -5, 26, true
            );
            assertNotNull(encoded);
            assertNotEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, encoded.digest());

            final ClientboundLevelChunkWithLightPacket pkt = encoded.packet();
            assertEquals(5, pkt.x());
            assertEquals(-3, pkt.z());

            // Read back all 24 sections from the direct wire buffer via vanilla LevelChunkSection#read
            final FriendlyByteBuf readBuf = new FriendlyByteBuf(pkt.chunkData().getReadBuffer());
            for (int secIdx = 0; secIdx < 24; secIdx++) {
                final LevelChunkSection decoded = new LevelChunkSection(containerFactory, null, new ChunkPos(5, -3), -4 + secIdx);
                decoded.read(readBuf);
                if (secIdx == 0) {
                    assertEquals(4096, decoded.goldleaf$getNonEmptyBlockCount());
                    assertEquals(Blocks.BEDROCK.defaultBlockState(), decoded.getBlockState(0, 0, 0));
                    assertEquals(Blocks.BEDROCK.defaultBlockState(), decoded.getBlockState(15, 15, 15));
                    assertEquals(plainsBiome, decoded.getNoiseBiome(0, 0, 0));
                } else if (secIdx == 4) {
                    assertEquals(Blocks.STONE.defaultBlockState(), decoded.getBlockState(0, 0, 0));
                    assertEquals(Blocks.DIRT.defaultBlockState(), decoded.getBlockState(1, 0, 0));
                    assertEquals(Blocks.AIR.defaultBlockState(), decoded.getBlockState(2, 0, 0));
                    assertEquals(Blocks.STONE.defaultBlockState(), decoded.getBlockState(3, 0, 0));
                    assertEquals(Blocks.STONE.defaultBlockState(), decoded.getBlockState(15, 15, 15));
                    assertEquals(plainsBiome, decoded.getNoiseBiome(0, 0, 0));
                    assertEquals(desertBiome, decoded.getNoiseBiome(1, 0, 0));
                } else {
                    assertTrue(decoded.hasOnlyAir(), "Section " + secIdx + " should be empty air");
                }
            }
            assertEquals(0, readBuf.readableBytes(), "Direct wire buffer must be consumed cleanly with zero trailing bytes");

            // Verify light packet masks & data match written SkyLight/BlockLight
            final ClientboundLightUpdatePacketData light = pkt.lightData();
            final BitSet skyMask = light.skyYMask();
            final BitSet blockMask = light.blockYMask();
            assertTrue(skyMask.get(5), "Section Y=0 (lightIdx=5) sky light must be present");
            assertTrue(blockMask.get(5), "Section Y=0 (lightIdx=5) block light must be present");
            assertTrue(skyMask.get(11), "Section Y=6 (lightIdx=11) full sky light must be present");
            assertFalse(light.skyUpdates().isEmpty());
            assertFalse(light.blockUpdates().isEmpty());
            // Verify first sky update matches gradSky byte-for-byte
            final byte[] expectedGradSky = new byte[2048];
            for (int i = 0; i < 2048; i++) {
                expectedGradSky[i] = (byte) (((i & 0xF) << 4) | ((i + 1) & 0xF));
            }
            assertArrayEquals(expectedGradSky, light.skyUpdates().get(0));

            // 3. Unlit (isLightOn == false) and non-FULL chunks fail closed (return null -> Moonrise fallback)
            final LcaRegionReader.DirectOffHeapChunkView unlit = storage.readDirectOffHeapChunkView(
                6, -3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            ).bind();
            assertNull(
                DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                    6, -3, "minecraft:overworld", unlit, unlit.directMeta(), biomeRegistry, plainsBiome, -4, 19, -5, 26, true
                ),
                "Unlit outer-ring chunk must fall back cleanly to Moonrise"
            );

            final LcaRegionReader.DirectOffHeapChunkView nonFull = storage.readDirectOffHeapChunkView(
                7, -3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            ).bind();
            assertNull(
                DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                    7, -3, "minecraft:overworld", nonFull, nonFull.directMeta(), biomeRegistry, plainsBiome, -4, 19, -5, 26, true
                ),
                "Non-FULL outer-ring chunk must fall back cleanly to Moonrise"
            );
        }
    }

    @Test
    void ghostViewRingRecallDigestMatchesOrInvalidatesCleanly() {
        final GhostChunkInvalidationRegistry registry = new GhostChunkInvalidationRegistry();
        final GhostViewRingTracker tracker = new GhostViewRingTracker(
            () -> new GhostViewRingTracker.Config(true, 2, 2, 8, 0.0D),
            registry,
            42
        );
        final long key = ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(12, -8);
        final long digest = GhostViewRingTracker.normalizeDigest(0x1234_5678_9ABC_DEF0L);

        // Streamed outer-ring chunk enters ghost tracking cleanly
        tracker.markGhosted(key, digest);
        assertEquals(digest, tracker.pollRecallDigest(key));

        // Invalidating chunk while in outer ring forces resend on recall
        tracker.markGhosted(key, digest);
        registry.onChunkMutated(key);
        assertEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, tracker.pollRecallDigest(key));

        // Clean teardown (S-002)
        tracker.clearAll();
        assertEquals(0, tracker.ghostedCount());
        assertEquals(0, DirectLcaVisualStreamer.global().globalInFlight());
    }

    @Test
    void spiChunkMutationInvalidatesGlobalGhostTrackerAndColumnarBlockEntitiesSanitizeCleanly(@TempDir final Path tempDir) throws Exception {
        // 1. DirectVisualStreamSpi.notifyChunkMutated propagates into GhostChunkInvalidationRegistry.global()
        final ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi prevSpi =
            ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi.get();
        ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi.register(DirectLcaVisualStreamer.global());
        final GhostViewRingTracker tracker = new GhostViewRingTracker(
            () -> new GhostViewRingTracker.Config(true, 2, 2, 8, 0.0D),
            GhostChunkInvalidationRegistry.global(),
            9991
        );
        final long key = ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(12, 0);
        final long digest = GhostViewRingTracker.normalizeDigest(0xCAFE_BABE_1234_5678L);
        try {
            tracker.markGhosted(key, digest);
            ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi.notifyChunkMutated(key);
            assertEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, tracker.pollRecallDigest(key),
                "Server-side mutation must invalidate ghost recall digest via DirectVisualStreamSpi");
        } finally {
            tracker.clearAll();
            ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi.register(prevSpi);
        }

        // 2. Columnar v3 block_entities (chest with private Items + sign with front_text) encode cleanly
        final Path regionDir = tempDir.resolve("region_be");
        Files.createDirectories(regionDir);
        final LinkedHashMap<String, Object> chunkTag = buildFullLitChunkNbt(12, 0, "minecraft:full", true);
        final List<Object> blockEntities = new ArrayList<>();

        final LinkedHashMap<String, Object> chest = new LinkedHashMap<>();
        chest.put("id", "minecraft:chest");
        chest.put("x", 197);
        chest.put("y", 100);
        chest.put("z", 4);
        final List<Object> items = new ArrayList<>();
        final LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        item.put("Slot", (byte) 0);
        item.put("id", "minecraft:diamond");
        item.put("count", 64);
        items.add(item);
        chest.put("Items", new Nbt.NbtList(Nbt.TAG_COMPOUND, items));
        blockEntities.add(chest);

        final LinkedHashMap<String, Object> sign = new LinkedHashMap<>();
        sign.put("id", "minecraft:sign");
        sign.put("x", 198);
        sign.put("y", 100);
        sign.put("z", 4);
        sign.put("is_waxed", (byte) 0);
        blockEntities.add(sign);
        chunkTag.put("block_entities", new Nbt.NbtList(Nbt.TAG_COMPOUND, blockEntities));

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(regionDir, false)) {
            storage.writeChunkCompound(12, 0, chunkTag);
            storage.flush();
            final LcaRegionReader.DirectOffHeapChunkView bound = storage.readDirectOffHeapChunkView(
                12, 0, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            ).bind();
            assertNotNull(bound);
            final DirectLcaVisualStreamer.EncodedDirectPacket encoded = DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                12, 0, "minecraft:overworld", bound, bound.directMeta(), biomeRegistry, plainsBiome, -4, 19, -5, 26, true
            );
            assertNotNull(encoded);
            final List<String> seenTypes = new ArrayList<>();
            final Map<String, net.minecraft.nbt.CompoundTag> seenTags = new LinkedHashMap<>();
            encoded.packet().chunkData().forEachBlockEntityTag(12, 0, (pos, type, tag) -> {
                final String keyName = net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type).toString();
                seenTypes.add(keyName);
                seenTags.put(keyName, tag);
            });
            assertEquals(2, seenTypes.size(), "Both columnar v3 block entities must be present in direct chunk packet");
            assertNull(seenTags.get("minecraft:chest"), "Container chest must strip private Items NBT on wire");
            final net.minecraft.nbt.CompoundTag signTag = seenTags.get("minecraft:sign");
            assertNotNull(signTag, "Sign must retain client-visible update NBT");
            assertFalse(signTag.contains("x"));
            assertFalse(signTag.contains("id"));
        }
    }

    @Test
    void nonBlockingPresenceDistinguishesFreshAbsentChunksFromPersistedLcaChunks(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region_presence");
        Files.createDirectories(regionDir);
        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(regionDir, false)) {
            assertEquals(
                LcaRegionFileStorage.PresenceState.ABSENT,
                storage.tryCheckPresenceNonBlocking(16, 16),
                "Fresh unpersisted outer-halo chunk must report ABSENT so RegionizedPlayerChunkLoader keeps Moonrise loadQueue halo"
            );
            storage.writeChunkCompound(16, 16, buildFullLitChunkNbt(16, 16, "minecraft:full", true));
            storage.flush();
            assertEquals(
                LcaRegionFileStorage.PresenceState.PRESENT,
                storage.tryCheckPresenceNonBlocking(16, 16),
                "Persisted .lca chunk must report PRESENT so RegionizedPlayerChunkLoader can skip load-only halo and direct-stream"
            );
            assertEquals(
                LcaRegionFileStorage.PresenceState.ABSENT,
                storage.tryCheckPresenceNonBlocking(17, 16),
                "Unwritten neighbour chunk in same region must remain ABSENT"
            );
        }
    }

    @Test
    void streamingDefaultPostureEnablesDirectLcaVisualStreamingAndGhostViewRing() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig defaults =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        assertTrue(defaults.storage.directLcaVisualStreaming,
            "storage.direct-lca-visual-streaming is enabled by default per goldleaf-ADR-040");
        assertTrue(defaults.storage.ghostViewRingEnabled,
            "storage.ghost-view-ring-enabled is enabled by default to pair with direct visual streaming per goldleaf-ADR-038/ADR-040");
        assertEquals(32, defaults.storage.ghostViewRingMaxEvictionsPerTick);
        assertEquals(32, defaults.storage.directLcaStreamMaxInflightPerPlayer);
    }

    @Test
    void blockEntityAllowlistPreventsServerNbtLeaksAndFallsBackForStatefulTypes(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region_be_allowlist");
        Files.createDirectories(regionDir);

        // 1. Chunk containing privacy-sensitive no-update-tag BEs + sanitized visual BEs
        final LinkedHashMap<String, Object> chunkA = buildFullLitChunkNbt(20, 0, "minecraft:full", true);
        final List<Object> besA = new ArrayList<>();

        final LinkedHashMap<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("id", "minecraft:command_block");
        cmd.put("x", 320);
        cmd.put("y", 100);
        cmd.put("z", 0);
        cmd.put("Command", "/op secret_admin");
        cmd.put("LastOutput", "{\"text\":\"secret\"}");
        besA.add(cmd);

        final LinkedHashMap<String, Object> lectern = new LinkedHashMap<>();
        lectern.put("id", "minecraft:lectern");
        lectern.put("x", 321);
        lectern.put("y", 100);
        lectern.put("z", 0);
        final LinkedHashMap<String, Object> book = new LinkedHashMap<>();
        book.put("id", "minecraft:written_book");
        book.put("count", 1);
        lectern.put("Book", book);
        besA.add(lectern);

        final LinkedHashMap<String, Object> bookshelf = new LinkedHashMap<>();
        bookshelf.put("id", "minecraft:chiseled_bookshelf");
        bookshelf.put("x", 322);
        bookshelf.put("y", 100);
        bookshelf.put("z", 0);
        bookshelf.put("Items", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(book)));
        besA.add(bookshelf);

        final LinkedHashMap<String, Object> jukebox = new LinkedHashMap<>();
        jukebox.put("id", "minecraft:jukebox");
        jukebox.put("x", 323);
        jukebox.put("y", 100);
        jukebox.put("z", 0);
        jukebox.put("RecordItem", book);
        besA.add(jukebox);

        final LinkedHashMap<String, Object> beehive = new LinkedHashMap<>();
        beehive.put("id", "minecraft:beehive");
        beehive.put("x", 324);
        beehive.put("y", 100);
        beehive.put("z", 0);
        beehive.put("bees", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(book)));
        besA.add(beehive);

        final LinkedHashMap<String, Object> pot = new LinkedHashMap<>();
        pot.put("id", "minecraft:decorated_pot");
        pot.put("x", 325);
        pot.put("y", 100);
        pot.put("z", 0);
        pot.put("sherds", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:brick", "minecraft:brick", "minecraft:brick", "minecraft:brick")));
        pot.put("item", book);
        pot.put("LootTable", "minecraft:chests/secret");
        besA.add(pot);

        final LinkedHashMap<String, Object> campfire = new LinkedHashMap<>();
        campfire.put("id", "minecraft:campfire");
        campfire.put("x", 326);
        campfire.put("y", 100);
        campfire.put("z", 0);
        campfire.put("Items", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(book)));
        campfire.put("CookingTimes", new int[] { 10, 20, 30, 40 });
        besA.add(campfire);

        final LinkedHashMap<String, Object> spawner = new LinkedHashMap<>();
        spawner.put("id", "minecraft:mob_spawner");
        spawner.put("x", 327);
        spawner.put("y", 100);
        spawner.put("z", 0);
        spawner.put("SpawnData", book);
        spawner.put("SpawnPotentials", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(book)));
        besA.add(spawner);

        final LinkedHashMap<String, Object> sign = new LinkedHashMap<>();
        sign.put("id", "minecraft:sign");
        sign.put("x", 328);
        sign.put("y", 100);
        sign.put("z", 0);
        sign.put("is_waxed", (byte) 1);
        final LinkedHashMap<String, Object> pdc = new LinkedHashMap<>();
        pdc.put("plugin:secret", "do-not-leak");
        sign.put("PublicBukkitValues", pdc);
        besA.add(sign);

        chunkA.put("block_entities", new Nbt.NbtList(Nbt.TAG_COMPOUND, besA));

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(regionDir, false)) {
            storage.writeChunkCompound(20, 0, chunkA);
            // 2. Complex stateful BEs must fail closed (return null -> Moonrise hydration)
            final String[] fallbackTypes = {
                "minecraft:vault",
                "minecraft:trial_spawner",
                "minecraft:brushable_block",
                "minecraft:shelf"
            };
            for (int idx = 0; idx < fallbackTypes.length; idx++) {
                final int cx = 21 + idx;
                final LinkedHashMap<String, Object> chunkFb = buildFullLitChunkNbt(cx, 0, "minecraft:full", true);
                final LinkedHashMap<String, Object> be = new LinkedHashMap<>();
                be.put("id", fallbackTypes[idx]);
                be.put("x", cx * 16);
                be.put("y", 100);
                be.put("z", 0);
                be.put("LootTable", "minecraft:chests/secret");
                chunkFb.put("block_entities", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(be)));
                storage.writeChunkCompound(cx, 0, chunkFb);
            }
            storage.flush();

            final LcaRegionReader.DirectOffHeapChunkView boundA = storage.readDirectOffHeapChunkView(
                20, 0, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            ).bind();
            assertNotNull(boundA);
            final DirectLcaVisualStreamer.EncodedDirectPacket encodedA = DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                20, 0, "minecraft:overworld", boundA, boundA.directMeta(), biomeRegistry, plainsBiome, -4, 19, -5, 26, true
            );
            assertNotNull(encodedA);
            assertEquals(
                GhostViewRingTracker.computeSectionEpochDigest(new int[24]),
                encodedA.digest(),
                "Direct-streamed recall digest must match clean section-epoch digest for zero-epoch recall skip"
            );

            final Map<String, net.minecraft.nbt.CompoundTag> tags = new LinkedHashMap<>();
            encodedA.packet().chunkData().forEachBlockEntityTag(20, 0, (pos, type, tag) -> {
                final String keyName = net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type).toString();
                tags.put(keyName, tag);
            });
            assertNull(tags.get("minecraft:command_block"), "command_block must never leak Command/LastOutput");
            assertNull(tags.get("minecraft:lectern"), "lectern must never leak private Book NBT");
            assertNull(tags.get("minecraft:chiseled_bookshelf"), "chiseled_bookshelf must never leak Items");
            assertNull(tags.get("minecraft:jukebox"), "jukebox must never leak RecordItem");
            assertNull(tags.get("minecraft:beehive"), "beehive must never leak bees NBT");

            final net.minecraft.nbt.CompoundTag potTag = tags.get("minecraft:decorated_pot");
            assertNotNull(potTag);
            assertTrue(potTag.contains("sherds"), "decorated_pot must keep visible sherds");
            assertFalse(potTag.contains("item"), "decorated_pot must strip hidden item");
            assertFalse(potTag.contains("LootTable"), "decorated_pot must strip LootTable");

            final net.minecraft.nbt.CompoundTag campfireTag = tags.get("minecraft:campfire");
            assertNotNull(campfireTag);
            assertTrue(campfireTag.contains("Items"), "campfire must keep visible cooking Items");
            assertFalse(campfireTag.contains("CookingTimes"), "campfire must strip CookingTimes");

            final net.minecraft.nbt.CompoundTag spawnerTag = tags.get("minecraft:mob_spawner");
            assertNotNull(spawnerTag);
            assertTrue(spawnerTag.contains("SpawnData"), "mob_spawner must keep SpawnData");
            assertFalse(spawnerTag.contains("SpawnPotentials"), "mob_spawner must strip SpawnPotentials");

            final net.minecraft.nbt.CompoundTag signTag = tags.get("minecraft:sign");
            assertNotNull(signTag);
            assertTrue(signTag.contains("is_waxed"));
            assertFalse(signTag.contains("PublicBukkitValues"), "Bukkit PDC must never leak on wire");

            for (int idx = 0; idx < fallbackTypes.length; idx++) {
                final int cx = 21 + idx;
                final LcaRegionReader.DirectOffHeapChunkView boundFb = storage.readDirectOffHeapChunkView(
                    cx, 0, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
                ).bind();
                assertNotNull(boundFb);
                assertNull(
                    DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                        cx, 0, "minecraft:overworld", boundFb, boundFb.directMeta(), biomeRegistry, plainsBiome, -4, 19, -5, 26, true
                    ),
                    "Complex stateful block entity " + fallbackTypes[idx] + " must fall back cleanly to Moonrise (S-004)"
                );
            }
        }
    }
}
