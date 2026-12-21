# Arbitrary Region-File Reading, Writing, Patching, and Format Hooks (`api/anvil-api`)

Back to router: **[`README.md`](./README.md)**.

`api/anvil-api` (`io.github.leafcraftdev:anvil-api:1.0.8`, MIT license, pure Java 17) is a standalone, platform-neutral region-file and archive library with zero Bukkit, Paper, Folia, or NMS imports. GoldLeaf bundles it on the server classpath for native `.lca` storage, and plugins or offline tools can use it directly for arbitrary region-file reading, writing, in-place block patching, off-tick probing, transcoding, and custom region format extensions.

---

## 1. Live Mounted Worlds vs. Offline Region Files

Choose the right surface based on whether the target world is currently mounted by a running GoldLeaf server:

| Target | Surface to Use | Reason |
| :--- | :--- | :--- |
| **Mounted live world (reads)** | `PaperChunkDataReadSpi` (see [`IO_AND_SCHEDULING.md`](./IO_AND_SCHEDULING.md)) | Reads hot memory, cold `.lca`/`.mca`, or remote shard replicas without colliding with live CoW slabs or triggering `DEVIATION_LCA_READ_ONLY_MCA` |
| **Mounted live world (writes)** | `PaperBulkBlockEditSpi` or Bukkit/Paper APIs | Preserves region thread ownership, section epochs, Starlight relighting, and claim checks; opening mounted `region/*.mca` or `.lca` files for writes fails preflight with `DEVIATION_LCA_DISK_FORMAT` |
| **Offline worlds, backups, external directories, unloaded archives, custom tools** | `api/anvil-api` directly on off-tick threads ([`S-005`](../DEFINITIONS.md#s-005)) | Full format-agnostic read, write, patch, probe, transcode, and bit-rot healing capability without booting a server |

---

## 2. Format-Agnostic Discovery and Custom Format SPI Hooks

`RegionFormatRegistry`, `RegionFormatDetector`, and `RegionFileResolver` dispatch across `.mca` (`AnvilReader`), `.lca` (`LcaRegionReader`), `.linear` / `.b_linear` (`LinearRegionReader`), and any plugin-registered custom format without caller-side format branching.

### Discovering Regions and Formats

- **`RegionFormatDetector.INSTANCE.detectProfile(Path regionDir)`**: scans a region directory and returns a `WorldFormatProfile` identifying `PrimaryFormat` (`MCA`, `LCA`, `LINEAR`, `EMPTY`) and mixed-format presence.
- **`RegionFileResolver.resolve(Path worldFolder, String dimensionSubpath, int chunkX, int chunkZ)`** and **`resolveExisting(...)`**: return a `ResolvedRegion(Path path, RegionFileReader reader)`. Use `""` for the overworld, `"DIM-1"` for the Nether, and `"DIM1"` for the End.
- **`RegionFileResolver.listRegionCoords(Path regionDir)`**: returns `List<int[]>` of `(regionX, regionZ)` pairs across all registered extensions in `regionDir`.

```java
// Format-agnostic chunk decode across .lca, .mca, .linear, or custom formats (off-tick)
RegionFileResolver.ResolvedRegion resolved =
    RegionFileResolver.resolveExisting(worldDir, "", chunkX, chunkZ);
if (resolved != null) {
    byte[] regionBytes = Files.readAllBytes(resolved.path());
    AnvilReader.ChunkEntry entry =
        resolved.reader().readChunk(regionBytes, chunkX & 31, chunkZ & 31);
    if (entry != null && RegionFileReader.isFullChunkRoot(entry.root())) {
        // Inspect entry.root() NBT compound map
    }
}
```

### Registering Custom Region Formats (`RegionFileReader` + `ServiceLoader`)

Implement `io.github.dailystruggle.anvil.RegionFileReader`:
- `readChunk(byte[] regionBytes, int rx, int rz)` -> `AnvilReader.ChunkEntry`
- `isChunkGenerated(byte[] regionBytes, int rx, int rz)` -> `boolean`
- Optional override: `patchChunkBlocks(Path regionFile, int rx, int rz, Collection<BlockPatch> patches, Predicate<String> isReplaceable)` -> `boolean`

Register the reader through either mechanism:
1. **Runtime registration:** `RegionFormatRegistry.register(".myfmt", myReader)` (and `RegionFormatRegistry.unregister(".myfmt")` on teardown, [`S-002`](../DEFINITIONS.md#s-002)).
2. **Automatic `ServiceLoader` discovery:** Implement `io.github.dailystruggle.anvil.RegionFileReaderProvider` (`extension()` + `reader()`) and declare its fully qualified class name in `META-INF/services/io.github.dailystruggle.anvil.RegionFileReaderProvider`. `RegionFormatRegistry.loadServiceProviders()` discovers and registers it automatically.

---

## 3. Storage-Agnostic In-Place Block Patching

`RegionFileResolver.patchChunkBlocks` performs serialized, format-neutral read-modify-write block patching across `.mca`, `.lca`, and any custom `RegionFileReader` that overrides `patchChunkBlocks(...)`:

```java
List<RegionFileReader.BlockPatch> patches = List.of(
    new RegionFileReader.BlockPatch(
        worldX, worldY, worldZ,
        "minecraft:oak_leaves[distance=1,persistent=false]"
    )
);

boolean patched = RegionFileResolver.patchChunkBlocks(
    worldDir,
    "", // "" overworld, "DIM-1" nether, "DIM1" end
    chunkX,
    chunkZ,
    patches,
    existingState -> "minecraft:air".equals(existingState) || "minecraft:cave_air".equals(existingState)
);
```

- On `.mca` files, `AnvilReader#patchChunkBlocks` delegates to `LcaRegionWriter.patchMcaRegionFile(...)` using atomic durable file replacement.
- On `.lca` files, `LcaRegionReader#patchChunkBlocks` routes through an open `LcaLiveArchive` if registered, or performs an atomic CoW slab rewrite on disk.

**Integration example:** `TreeGenEventController#patchSavedChunkIfPresent` in `LeafTreeGen` uses `RegionFileResolver.patchChunkBlocks` to apply cross-chunk foliage updates to already-saved unloaded chunks across `.mca` and `.lca` without format branching.

---

## 4. Fast Off-Tick Probing (`AnvilPrefilter` and `LcaRegionReader`)

When a tool or plugin only needs surface blocks, heightmaps, biomes, or one vertical section without materializing full NBT trees:

### Format-Agnostic Probing (`AnvilPrefilter`)

- `AnvilPrefilter#probeDetailed(...)` / `probeSyncDetailed(...)`: evaluates chunk safety and surface criteria across `.mca`, `.lca`, and custom formats.
- `AnvilPrefilter#probeColumn(worldFolder, dimensionSubpath, cx, cz, minY, maxY)` -> `ColumnProbe`: extracts a single vertical column off-tick.
- `AnvilPrefilter#createColumnProbeCoalescer(Executor)` + `probeColumnAsync(...)`: coalesces concurrent off-tick column probes targeting the same region file.

### Native `.lca` Fast Paths (`LcaRegionReader`)

- **Header-only presence checks (zero chunk decompression):** `isChunkGenerated(regionBytes, rx, rz)` and `readGenerationToken(regionBytes, rx, rz)`.
- **Raw Mojang NBT bytes:** `readChunkNbtBytes(regionBytes, rx, rz)` returns uncompressed Mojang chunk NBT directly.
- **Partial / targeted decoding:** `readChunkView`, `readChunkStateView`, `readColumnProbe`, `readTerrainProbe`, and `readSection` decode only the requested coordinates or vertical section.
- **Bit-rot recovery (`LCA-ICD-3.0`):** `healRegionBitRot` and `readChunkViewWithRecovery` execute the 4-tier recovery path (Extended Hamming `(72,64)` [`SEC-DED`](../DEFINITIONS.md#hamming-sec-ded) 1-bit pointer repair, reverse-scan slab recovery, and octree quarantine).

---

## 5. Arbitrary `.lca` / `.mca` Writing, CoW Live Archives, and Transcoding

`LcaRegionFileStorage` and `LcaRegionWriter` provide direct off-tick region creation, Copy-on-Write updates, durable atomic writes, and lossless format conversion:

| Class / Method | Capability |
| :--- | :--- |
| `LcaRegionFileStorage(Path regionDir)` | Directory-scoped `.lca` storage (`readChunkNbtBytes`, `writeChunkNbtBytes`, `flush`, `close`; `AutoCloseable`, `S-002`) |
| `LcaRegionWriter.createEmptyLiveArchive(...)` | Creates a new `LcaLiveArchive` slab in memory or backed by a target `.lca` path |
| `LcaRegionWriter.openLiveArchive(Path)` / `openOrCreateLiveArchive(...)` | Opens an `.lca` file for CoW chunk updates and durable atomic flush (`writeBytesAtomicallyDurable`) |
| `LcaRegionWriter.transcodeFromMca(byte[] mcaBytes, int rx, int rz)` | Losslessly converts vanilla `.mca` region bytes to `.lca` bytes |
| `LcaRegionWriter.transcodeFromReader(RegionFileReader reader, byte[] regionBytes, int rx, int rz)` | Converts any registered `RegionFileReader` format (e.g. `.linear` or custom formats) to `.lca` bytes |
| `LcaRegionWriter.transcodeToMca(byte[] lcaBytes)` | Losslessly exports `.lca` region bytes back to vanilla `.mca` bytes |
| `LcaRegionWriter.patchMcaRegionFile(Path mcaFile, int rx, int rz, Collection<BlockPatch>, Predicate<String>)` | Atomic durable in-place block patching on vanilla `.mca` files |
| `LcaRegionWriter.upgradeLegacyArchiveAtomically(Path lcaFile)` | Atomically upgrades older `.lca` format versions to current `LCA-ICD-3.0` |

```java
// Directory-scoped .lca writer for an offline tool or exporter (off-tick, S-005)
try (LcaRegionFileStorage storage = new LcaRegionFileStorage(outputRegionDir)) {
    storage.writeChunkNbtBytes(chunkX, chunkZ, uncompressedChunkNbt, 0, uncompressedChunkNbt.length);
    storage.flush();
}

// Lossless .mca <-> .lca round-trip transcoding
byte[] lcaBytes = LcaRegionWriter.transcodeFromMca(Files.readAllBytes(mcaPath), regionX, regionZ);
byte[] roundTripMca = LcaRegionWriter.transcodeToMca(lcaBytes);
```

Propagate or log `IOException` and `CorruptRegionEntryException` rather than discarding them ([`S-004`](../DEFINITIONS.md#s-004)), and always close `LcaRegionFileStorage` and `LcaLiveArchive` via `try-with-resources` (`S-002`). For the binary wire/on-disk specification, see `api/anvil-api/docs/ICD.md` and `api/anvil-api/README.md`.
