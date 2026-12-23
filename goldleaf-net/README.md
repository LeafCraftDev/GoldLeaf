# GoldLeaf Net (`goldleaf-net`)

MIT-licensed universal Fabric and NeoForge client companion mod (`MC 26.1.2-26.3`, Java 25, zero mixins) implementing GoldLeaf's zero-decompression `GL_ENT_V4` entity, payload-body, and waypoint wire protocol (`goldleaf:ent_v4`, [`goldleaf-ADR-063`](../docs/adr/goldleaf-ADR-063-outbound-bandwidth-governor-dict-entity-wire-and-send-driven-compute-gating.md)).

## Protocol and Client Overhead

- **Channel:** `goldleaf:ent_v4` (`OP_HELLO` v4 capability negotiation on server join; vanilla servers ignore the optional payload with no client impact).
- **Wire lanes:** Decodes fixed-stride `32x32x32` cubic-cell SoA waves (`OP_WAVE_CUBIC`) and region-anchored waypoint waves (`OP_WAYPOINT_WAVE`) directly from flat primitive 64K entity and 16K payload-body tables with debounced slot resync (`OP_DICT_SYNC_REQ` / `OP_BODY_DICT_SYNC_REQ`).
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
