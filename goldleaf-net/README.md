# GoldLeaf Net (`goldleaf-net`)

MIT-licensed universal Fabric and NeoForge client companion mod (`MC 26.1.2-26.3`, Java 25, zero mixins) implementing GoldLeaf's zero-decompression `GL_ENT_V4` entity, payload-body, and waypoint wire protocol (`goldleaf:ent_v4`, [`goldleaf-ADR-063`](../docs/adr/goldleaf-ADR-063-outbound-bandwidth-governor-dict-entity-wire-and-send-driven-compute-gating.md)).

## Protocol and Client Overhead

- **Channel:** `goldleaf:ent_v4` (`OP_HELLO` v4 capability negotiation on server join; vanilla servers ignore the optional payload with no client impact).
- **Wire lanes:** Decodes fixed-stride `32x32x32` cubic-cell SoA waves (`OP_WAVE_CUBIC`) and region-anchored waypoint waves (`OP_WAYPOINT_WAVE`) directly from flat primitive 64K entity and 16K payload-body tables with debounced slot resync (`OP_DICT_SYNC_REQ` / `OP_BODY_DICT_SYNC_REQ`).
- **1:1 wire reduction (entity + waypoint traffic, same `20 Hz` updates):** **`4.5x` smaller (`-78.0%`, `22.0%` of vanilla wire)** on `120,000` live MC `26.3` packets (and `7.6x-9.2x` smaller in packed `2,400-3,000p` towns with cohorting). Chunk packets remain standard vanilla format so client chunk-meshing FPS is unaffected.
- **Under equal per-player byte budgets (`network.per-player-max-kbps: 400` [`50 KiB/s`], `60` modded vs `60` vanilla in the same town):** `goldleaf-net` stays at `T0` (`20 Hz` entities at `6.78 KiB/p/s` vs Vanilla's `26.44+ KiB/p/s` after `T3` throttling) and reallocates its freed byte budget to stream **`4.41x` more chunks** (`120.1` vs `27.2 ch/s`, `12.58` vs `2.51 KiB/p/s` of vanilla-format chunk+light traffic).
- **Measured decode cost:** `1.398 us/wave` (`7.0 ns/record`, `882.5 MiB/s`, `0.00` heap bytes allocated per wave on JDK 25 for a 200-entity wave).

## Configuration

Optional toggle in `config/goldleaf-net.properties` (overridable via `-Dgoldleaf.net.enabled=true|false`):

```properties
enabled=true
```

## Build

```bash
./gradlew -p goldleaf-net build
```

Drop `goldleaf-net/build/libs/goldleaf-net-0.1.0+mc26.3.jar` into your Fabric or NeoForge `mods/` folder.
