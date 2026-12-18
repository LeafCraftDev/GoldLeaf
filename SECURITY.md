# GoldLeaf Security Policy

GoldLeaf is a Paperweight fork of PaperMC/Folia (`MC 26.3+`, OpenJDK 25) that ships native C11/SIMD/GPU libraries via JDK 25 FFM, a binary chunk storage format (`.lca` v3 / `LCA-ICD-3.0`), an optional multi-node sharding wire protocol (`LSHD` v1 / `Quicksilver`), and load-time Paper plugin compatibility rewriting (`goldleaf-ADR-044`).

We take memory safety, world-data integrity, and server-network security seriously and welcome independent security researchers, server operators, and auditors.

---

## Supported Versions

| Version / Branch | Status | Security Fixes |
| :--- | :--- | :--- |
| `26.3.x` (`ver/26.3.x`) | Active (Open Alpha / Beta track) | Supported |
| Older snapshots / unmerged forks | Unsupported | Not supported |

---

## Security Scope

Reports in the following subsystems are explicitly in scope:

1. **Native C11 / FFM / SIMD / GPU Boundary (`folia-server/native/`):**
   - Out-of-bounds reads/writes, integer overflows, undefined behavior, or ABI mismatches in `libgoldleaf_native` (`AVX2`, `AVX-512`, `ARM64 NEON`), `libgoldleaf_worldgen_vanilla`, `libgoldleaf_opencl`, `libgoldleaf_vulkan`, or the `GlComputeRing` off-heap SQ/CQ ring.
   - Malicious packet, chunk, or entity inputs that trigger native crashes, hangs, or memory corruption across the FFM downcall boundary.
2. **`.lca` v3 Storage Format & Hamming `(72,64)` SEC-DED ECC (`api/anvil-api`, `LcaRegionStorageProvider`, `LcaMigrationCli`):**
   - Crafted `.lca` or `.mca` region files causing unbounded memory allocation, crash/DoS, arbitrary file writes, or silent world corruption during read, autosave, or `--goldleaf-migrate`.
   - Bypass of atomic write / `fsync` durability guarantees or fail-closed corruption detection (`S-004`).
3. **Network, Packet Hardening & Multi-Node Sharding (`LSHD` v1 / `Quicksilver`):**
   - Pre-authentication or in-game packet exploits (movement/teleport/NoFall/Phase validation bypasses, decode-time OOM/zip-bomb packets, chunk-gen backpressure bypass).
   - `LSHD` v1 frame spoofing, unauthorized shard handoff, player inventory/XP duplication or loss across shard transitions, or cross-shard trust boundary violations.
4. **Paper-on-Folia Plugin Compatibility (`goldleaf-ADR-044`):**
   - Load-time bytecode rewriting or region-intake bypasses that violate Folia region-thread ownership (`F-001`–`F-003`), corrupt region state, or cause an audited plugin to bypass fail-closed guards.
5. **Supply Chain & Build Integrity:**
   - Tampered CI artifacts, mismatched native binaries vs. C11 source, or workflow injection vulnerabilities in `.github/workflows/`.

### Out of Scope

- Vulnerabilities exclusively in upstream Mojang Minecraft, Paper, Folia, or third-party Bukkit/Paper plugins (please report those to their respective upstream security contacts, though you may notify us if GoldLeaf amplifies the impact).
- Resource exhaustion requiring operator (`op`) permissions or direct filesystem access to the host.

---

## Reporting a Vulnerability

**Please do not open a public GitHub issue for suspected security vulnerabilities.**

1. **Preferred channel:** Use **GitHub Private Vulnerability Reporting** on [`LeafCraftDev/GoldLeaf/security/advisories/new`](https://github.com/LeafCraftDev/GoldLeaf/security/advisories/new).
2. **Include in your report:**
   - Affected subsystem, GoldLeaf build/commit SHA, JDK version, OS/architecture, and relevant `config/goldleaf.yml` settings.
   - Minimal reproduction steps, crashing input / libFuzzer reproducer / packet sequence, and ASan/UBSan or JVM crash logs (`hs_err_pid*.log`) if applicable.
   - Your assessment of severity and impact.

### Response Targets

| Milestone | Target |
| :--- | :--- |
| Initial acknowledgement | Within **72 hours** |
| Triage & severity classification | Within **7 calendar days** |
| Remediation plan / patch release (Critical & High) | As quickly as possible, targeting **<= 14 days** |
| Coordinated public disclosure | After a fixed release is published (or 90 days by default, negotiable) |

We credit reporters in release advisories unless anonymity is requested.

---

## Verifying Official GoldLeaf Releases

Every official release built by `.github/workflows/release-26.3.yaml` includes cryptographic build provenance, a CycloneDX 1.5 SBOM attestation, SHA-256 checksums, and a `native-provenance.json` manifest hashing every bundled native library and C11 source file.

Verify SLSA Build Provenance via GitHub CLI (Sigstore):

```bash
gh attestation verify goldleaf-26.3-*.jar -R LeafCraftDev/GoldLeaf
```

Verify the CycloneDX 1.5 SBOM attestation:

```bash
gh attestation verify goldleaf-26.3-*.jar -R LeafCraftDev/GoldLeaf \
  --predicate-type https://cyclonedx.org/bom
```

Verify the SHA-256 checksum:

```bash
sha256sum -c goldleaf-26.3-*.jar.sha256
```

See [`docs/testing/SELF_VERIFICATION.md`](./docs/testing/SELF_VERIFICATION.md) and [`docs/testing/README.md`](./docs/testing/README.md) for independent local reproduction of ASan/UBSan sanitizers, C11 libFuzzer harnesses, `.mca <-> .lca --verify` round-trip checks, and containerized benchmarks.
