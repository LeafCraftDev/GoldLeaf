# GoldLeaf LOD Companion (`goldleaf-lod-client`)

Thin Fabric `26.3` client companion mod bridging GoldLeaf's unified zero-copy `.lca` LOD supply channel (`goldleaf:lod_v1`, `goldleaf-ADR-052`) directly into unmodified [**Voxy**](https://github.com/MCRcortex/voxy) (MCRcortex) and/or unmodified [**Distant Horizons**](https://gitlab.com/distant-horizons-team/distant-horizons) (Distant Horizons Team). See [`docs/REFERENCES.md`](../docs/REFERENCES.md) for full upstream and algorithm attribution.

## Architecture

- **Server (`GoldLeaf`):** Streams `.lca` v3 `SectionFrame`s directly from off-heap `.lca` storage and GPU VRAM (`LcaRegionStorageProvider#readDirectOffHeapForVisualStream`) with zero `LevelChunk` hydration, zero server-side LOD transcoding, opt-in bounded distant generation (`lod.distant-gen-enabled`), Anti-Xray subterranean masking, and lock-free real-time chunk invalidation.
- **Client (`goldleaf-lod-client`):**
  - Reuses `anvil-api` (`LcaBlockSection`) to decode raw `.lca` v3 sections off the render thread with zero decoder duplication.
  - Feeds **unmodified Voxy** via `VoxelIngestService.rawIngest(WorldEngine, LevelChunkSection, cx, sy, cz, blockLight, skyLight)`.
  - Feeds **unmodified Distant Horizons** via an off-cache synthetic `LevelChunk` + `ClientApi.INSTANCE.chunkLoadEvent(IChunkWrapper, IClientLevelWrapper)`.

## Server Setup (`config/goldleaf.yml`)

```yaml
lod:
  enabled: true
  max-radius-chunks: 256
  distant-gen-enabled: false # set true for rate-capped background generation of missing outer LOD chunks
```

## Build

```bash
./gradlew -p GoldLeaf/goldleaf-lod-client build
```

Drop the built JAR from `GoldLeaf/goldleaf-lod-client/build/libs/` into your Fabric `26.3` client's `mods/` folder alongside unmodified **Voxy** and/or **Distant Horizons**.
