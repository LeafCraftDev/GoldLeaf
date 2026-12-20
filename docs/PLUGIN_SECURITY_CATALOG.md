# GoldLeaf Plugin Security and Vulnerability Catalog

Canonical reference for third-party plugin security threats, CWE bytecode patterns, engine-boundary violations, reliability/DoS hazards, and GoldLeaf's preflight and runtime enforcement posture.

Related documentation: [`COMPATIBILITY.md`](COMPATIBILITY.md) (operator plugin compatibility and `DEVIATION_*` triage), [`OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md#2-offline-plugin-audit-runbook---audit-plugins) (`--audit-plugins` CLI runbook), [`plugins/COMPATIBILITY_AND_CI.md`](plugins/COMPATIBILITY_AND_CI.md) (plugin author safety rules and CI auditing), [`SECURITY.md`](../SECURITY.md) (GoldLeaf vulnerability disclosure policy), [`goldleaf-ADR-007`](adr/goldleaf-ADR-007-plugin-safety-preflight-and-runtime-hazard-spi.md) (plugin safety preflight SPI), [`goldleaf-ADR-012`](adr/goldleaf-ADR-012-per-player-chunk-gen-backpressure-and-decode-time-exploit-hardening.md) (decode-time packet and chunk-gen hardening), [`goldleaf-ADR-018`](adr/goldleaf-ADR-018-opt-in-chat-signing-disable-secure-seed-and-offline-plugin-audit-cli.md) (offline audit CLI), and [`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md) (Paper compatibility engine).

---

## 1. Inspection Pipeline and Enforcement Status

GoldLeaf inspects plugin `.jar` archives off-thread without creating classloaders or running static initializers ([`S-005`](DEFINITIONS.md#s-005)). Two entrypoints share the same static analysis pipeline:

1. **Boot-time preflight:** `PluginPreflightDiscoveryHook` invokes `BytecodeFoliaPreflightProvider#inspectArchive` on a dedicated daemon worker (`GoldLeaf-Plugin-Preflight-Worker`) before plugin classloaders exist. Reports are written to `logs/goldleaf-preflight/`. Compatibility and threading checks run by default; static security findings (`CAUSAL_MALICIOUS_BACKDOOR`, `CAUSAL_SECURITY_VULNERABILITY`) are opt-in at boot via `diagnostics.plugin-security-preflight: true` (default `false`). When `diagnostics.plugin-safety-preflight-fail-closed` is enabled, any emitted `CRITICAL` (`HAZARD`) finding aborts startup ([`S-004`](DEFINITIONS.md#s-004)).
2. **Offline audit CLI:** `OfflinePluginAuditCli` (`java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins`) runs `BytecodeFoliaPreflightProvider#withSecurityPreflight` without booting the server or touching world files. Compatibility checks run by default; static CWE and backdoor security checks are opt-in via `--security` (`--no-security` remains accepted as an explicit compatibility-only alias).
3. **Load-time intake and runtime guards:** `PaperCompatIntakeTransformer#evaluateArchive` enforces `CompatStaticAnalysisReport` rejections (`COMPAT_REJECTED_UNSAFE`), auto-hardens shared interface-typed `Map`/`Set` fields, and rewrites reflective calls inside non-Folia plugins through `GoldLeafReflectionIntake`, which fails closed with `SecurityException` on forbidden internal classes and fields. When operators opt in via `diagnostics.plugin-security-block-backdoors: true` (default `false`), `PaperCompatIntakeTransformer#evaluateArchive` also rejects plugins with confirmed malicious backdoor or Stage-2 dropper sinks (`SEC-FORCE-OP-BACKDOOR`, `SEC-COVERT-CLASSLOADER-DROPPER`) even when `folia-supported: true` is declared unless pinned in `diagnostics.plugin-security-allowlist-sha256`. `TickHazardMonitor` monitors runtime blocking calls (`COMPAT_BLOCKING_CALL`).

### Current Analysis vs. Preflight Wiring Status

The underlying static analyzer (`api/bytecode-api`, see [`DEFINITIONS.md`](DEFINITIONS.md#external-monorepo-provenance)) executes three analyzers during preflight, with the following forwarding states into GoldLeaf reports and startup gates:

| Analysis Layer (`api/bytecode-api`) | Entrypoint Called by GoldLeaf | Current GoldLeaf Wiring Status |
| :--- | :--- | :--- |
| `PluginArchiveIndex` + `CompatStaticAnalyzer#analyzeArchive` | `BytecodeFoliaPreflightProvider#inspectArchive` and `PaperCompatIntakeTransformer#evaluateArchive` | **Active (Preflight + Intake Gate):** Emits `COMPAT_*` and `DEVIATION_*` diagnostics; `COMPAT_REJECTED_UNSAFE` hard-rejects at plugin intake. |
| `BytecodeCausalGraphScanner#scanArchive` (threading, I/O, leaks, races) | `BytecodeFoliaPreflightProvider#appendBytecodeApiFindings` | **Active (Preflight):** `CAUSAL_ASYNC_MAIN_THREAD_SINK`, `CAUSAL_SYNC_MAIN_THREAD_IO`, `CAUSAL_UNMANAGED_THREAD_SPAWN`, `CAUSAL_UNCLOSED_RESOURCE_LEAK`, `CAUSAL_SHARED_STATE_RACE`, and `CAUSAL_SWALLOWED_FAILURE` map into preflight reports. |
| `BytecodeCausalGraphScanner#scanArchive` (backdoors and Stage-2 droppers, `FindingKind.CAUSAL_MALICIOUS_BACKDOOR`) | `BytecodeFoliaPreflightProvider#mapCausalFinding` and `PaperCompatIntakeTransformer#evaluateArchive` | **CLI & Boot Opt-In:** Enabled in `--audit-plugins` when `--security` is passed (default off) and opt-in at boot via `diagnostics.plugin-security-preflight: true` and `diagnostics.plugin-security-block-backdoors: true` (default `false`). When enabled, emits `CRITICAL` (`HAZARD`) findings (`SEC-FORCE-OP-BACKDOOR`, `SEC-COVERT-CLASSLOADER-DROPPER`) with archive SHA-256 and rejects fail-closed at intake (including `folia-supported: true` plugins) unless SHA-256 allowlisted (`diagnostics.plugin-security-allowlist-sha256`, logs `WARN` per `S-004`). |
| `BytecodeCausalGraphScanner#scanArchive` (6 promoted reachable CWE chains, `FindingKind.CAUSAL_SECURITY_VULNERABILITY`) | `BytecodeFoliaPreflightProvider#mapCausalFinding` | **CLI & Boot Opt-In:** Enabled in `--audit-plugins` when `--security` is passed (default off) and opt-in at boot via `diagnostics.plugin-security-preflight: true` (default `false`). Emits `WARNING` findings with exact `SEC-*` rule codes (`SEC-PATH-TRAVERSAL`, `SEC-SQL-INJECTION`, `SEC-XXE`, `SEC-UNSAFE-DESERIALIZE`, `SEC-COMMAND-INJECTION`, `SEC-SSRF`); causes non-zero exit under `--audit-plugins --security --fail-on-warn`. |
| `BytecodeCweAnalyzers#analyzeParsedClasses` (3 crypto/PRNG `SEC-*` rules + 7 `REL-*` rules) | Computed inside `scanArchive` | **Computed (Not Promoted):** Computed during archive scan, not promoted into `CausalGraphReport#findings()` unless converted via `BytecodeCweAnalyzers#toCausalDiscrepancies`. |

Status labels used in the tables below:
- **Enforced (Active):** Actively detected and surfaced or blocked in GoldLeaf today.
- **Computed (Not Promoted):** Detection rule exists in `api/bytecode-api` and runs during `analyzeParsedClasses`, but is intentionally omitted from default boot preflight reports.
- **Uncovered (Planned):** Vulnerability class not yet implemented in `BytecodeCweAnalyzers`.

---

## 2. Malicious and Supply-Chain Plugin Threats

| Threat | Rule / Diagnostic Code | CWE | How Plugins Introduce It | Detection Status | Current GoldLeaf Handling | Target Policy |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Force-OP / Privilege Escalation Backdoor** | `SEC-FORCE-OP-BACKDOOR` | `CWE-269` | Chat/join/login triggers (`#op`, `.op`, `!op`, `#forceop`, `.forceop`, hardcoded UUID literals) or unguarded paths calling `setOp` (excluding non-branch-target `setOp(false)` and pure interface-delegating `setOp(boolean)` overrides), `PermissionAttachment#setPermission(..., boolean)` / `addAttachment` with wildcard `"*"` (excluding `Command#setPermission(String)`), or `dispatchCommand(getConsoleSender(), ...)` without a `hasPermission` / `checkPermission` guard. | **Enforced (Opt-In CLI `--security` / Boot)** | Emits `FindingKind.CAUSAL_MALICIOUS_BACKDOOR` (`CRITICAL` / `HAZARD` under `--audit-plugins --security` and when `diagnostics.plugin-security-preflight: true`); rejects fail-closed in `PaperCompatIntakeTransformer#evaluateArchive` when `diagnostics.plugin-security-block-backdoors: true` (even for `folia-supported: true` plugins) unless the archive SHA-256 is listed in `diagnostics.plugin-security-allowlist-sha256` (logs `WARN`, downgrades preflight to `INFO [ALLOWLISTED]`). | Keep CLI and boot opt-in with SHA-256 pinning for plugins with intentional temporary-OP mechanics. |
| **Stage-2 Remote Classloader Dropper** *(Fractureiser / remote JAR loader pattern)* | `SEC-COVERT-CLASSLOADER-DROPPER` | `CWE-494` | Chaining HTTP/URL/socket fetches (`URL#open*`, `HttpURLConnection`, `HttpClient#send*`, `Socket`, `Channels#newChannel`, or `http(s)://` literals) into `URLClassLoader`, `ClassLoader#defineClass`, `MethodHandles.Lookup#defineClass`, or `Instrumentation#redefineClasses`/`retransformClasses`/`appendToSystemClassLoaderSearch`. | **Enforced (Opt-In CLI `--security` / Boot)** | Emits `FindingKind.CAUSAL_MALICIOUS_BACKDOOR` (`CRITICAL` / `HAZARD` under `--audit-plugins --security` and when `diagnostics.plugin-security-preflight: true`); rejects fail-closed in `PaperCompatIntakeTransformer#evaluateArchive` when `diagnostics.plugin-security-block-backdoors: true` unless the archive SHA-256 is pinned in `diagnostics.plugin-security-allowlist-sha256`. | Keep CLI and boot opt-in with SHA-256 pinning for verified runtime library downloaders (`slimjar`, `LibraryLoader`, expansion loaders). |
| **Nested / Packed Runtime JAR Smuggling** | `COMPAT_PACKED_RUNTIME_PAYLOAD` | `CWE-494` | Embedding uninspected JAR-in-JAR payloads that exceed bounded recursive inspection depth or byte budgets, or dynamically loading embedded nested archives. | **Enforced (Active)** | `PluginArchiveIndex` recursively indexes nested library JARs within bounded depth/byte limits and emits `COMPAT_PACKED_RUNTIME_PAYLOAD` (`WARNING`) when limits are exceeded. | Keep bounded inspection; escalate unindexed dynamically loaded nested JARs when combined with network or reflection sinks. |
| **Corrupt / Truncated Plugin Archives** | `UNREADABLE_ARCHIVE` | `CWE-754` | Malformed ZIP headers or truncated JAR entries that break static parsers or trigger partial class loading. | **Enforced (Active)** | Fails closed (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`, [`S-004`](DEFINITIONS.md#s-004)); aborts startup when `diagnostics.plugin-safety-preflight-fail-closed: true`. | Maintain fail-closed rejection. |

---

## 3. Application-Level CWE Vulnerabilities (`BytecodeCweAnalyzers`)

All 9 application-security rules below are implemented in `api/bytecode-api` (`BytecodeCweAnalyzers`). Six are promoted as reachable chains (`FindingKind.CAUSAL_SECURITY_VULNERABILITY`) and surfaced as `WARNING` findings by `BytecodeFoliaPreflightProvider#mapCausalFinding`; three crypto/PRNG rules remain computed during `analyzeParsedClasses` without promotion into default boot preflight.

| Vulnerability | Rule ID | CWE | Rule Severity | Bytecode Detection Pattern | Status | Current GoldLeaf Handling | Developer Remediation |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Zip-Slip / Path Traversal** | `SEC-PATH-TRAVERSAL` | `CWE-22` | `HIGH` | `ZipEntry#getName` or `JarEntry#getName` flowing into `Path#resolve`, `Paths#get`, or `File#<init>` without both `normalize()` and `startsWith()` boundary checks. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Canonicalize destination with `baseDir.resolve(entryName).normalize()` and verify `resolved.startsWith(baseDir.normalize())` before writing. |
| **SQL Injection** | `SEC-SQL-INJECTION` | `CWE-89` | `CRITICAL` | `Statement#execute*` or `Connection#prepareStatement` combined with `StringBuilder`, `StringConcatFactory`, or `String#format` in the same method. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Use parameterized `PreparedStatement` placeholders (`?`) with typed setters (`setString`, `setInt`, `setLong`). |
| **XML External Entity (XXE)** | `SEC-XXE` | `CWE-611` | `HIGH` | `DocumentBuilderFactory`, `SAXParserFactory`, or `XMLInputFactory` initialized without `setFeature`, `setProperty`, or `setAttribute` hardening calls. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Disable DTDs and external entities (`disallow-doctype-decl = true` or `XMLInputFactory.SUPPORT_DTD = false`). |
| **Unsafe Deserialization (RCE)** | `SEC-UNSAFE-DESERIALIZE` | `CWE-502` | `CRITICAL` | `ObjectInputStream#readObject`/`readUnshared` without `setObjectInputFilter`/`setSerialFilter`, or `org.yaml.snakeyaml.Yaml` instantiated without `SafeConstructor`. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Attach an allowlist `ObjectInputFilter` before `readObject()`, or pass `new SafeConstructor(new LoaderOptions())` to SnakeYAML. |
| **OS Command Injection** | `SEC-COMMAND-INJECTION` | `CWE-78` | `CRITICAL` | Direct calls to `Runtime#exec` or `ProcessBuilder#<init>` / `ProcessBuilder#*`. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Remove OS process execution or use strict allowlisted argument arrays without shell interpreters. |
| **Server-Side Request Forgery (SSRF)** | `SEC-SSRF` | `CWE-918` | `HIGH` | `URL#openConnection`/`openStream` or `HttpClient#send`/`sendAsync` without `InetAddress#isLoopbackAddress` or `isSiteLocalAddress` validation. | **Enforced (Active)** | Surfaced as `WARNING` in preflight and `--audit-plugins` (fails CI under `--fail-on-warn`). | Resolve target hosts via `InetAddress` and reject loopback, link-local, and site-local ranges before opening connections. |
| **Weak Cryptographic Cipher** | `SEC-WEAK-CRYPTO-CIPHER` | `CWE-327` | `HIGH` | `Cipher#getInstance` called with `DES`, `DES/*`, `DESede`, `RC4`/`ARCFOUR`, `AES/ECB`, or bare `"AES"`. | **Computed (Not Promoted)** | Computed in `BytecodeCweAnalyzers`; planned as opt-in `--audit-plugins` advisory. | Use authenticated encryption (`AES/GCM/NoPadding` with a 96-bit random IV). |
| **Weak Cryptographic Hash** | `SEC-WEAK-HASH` | `CWE-328` | `MEDIUM` | `MessageDigest#getInstance` called with `MD5`, `SHA-1`, or `SHA1`. | **Computed (Not Promoted)** | Computed in `BytecodeCweAnalyzers`; planned as opt-in `--audit-plugins` advisory. | Use `SHA-256`/`SHA-512` for integrity digests and Argon2, BCrypt, or PBKDF2 for passwords. |
| **Weak PRNG in Security Context** | `SEC-WEAK-PRNG` | `CWE-330` | `MEDIUM` | `java.util.Random` or `ThreadLocalRandom` used in methods whose name or string literals reference `token`, `secret`, `salt`, `nonce`, `key`, or `password`. | **Computed (Not Promoted)** | Computed in `BytecodeCweAnalyzers`; planned as opt-in `--audit-plugins` advisory. | Replace with `java.security.SecureRandom`. |

---

## 4. Engine-Integrity, Memory-Safety, and Sandbox-Escape Hazards

These boundary checks are **Enforced (Active)** in `CompatStaticAnalyzer`, `BytecodeFoliaPreflightProvider`, `PaperCompatIntakeTransformer`, and `GoldLeafReflectionIntake`. Full `DEVIATION_*` replacement guidance lives in [`COMPATIBILITY.md`](COMPATIBILITY.md#deviation_-codes) and [`DEFINITIONS.md`](DEFINITIONS.md#deviation-codes).

| Hazard / Boundary Violation | Diagnostic / Deviation Code | How Plugins Trigger It | Current GoldLeaf Handling | Supported Alternative |
| :--- | :--- | :--- | :--- | :--- |
| **`sun.misc.Unsafe` targeting server internals** | `COMPAT_UNSAFE_MEMORY`, `DEVIATION_SPARSE_LCA_RESIDENCY` | Direct memory or array mutation targeting `LevelChunkSection`, `PalettedContainer`, or lighting arrays (for example `FAWE`). | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`).** | Standard `WorldEdit` backed by `PaperBulkBlockEditSpi`. |
| **Native JNI crossing server internals** | `COMPAT_NATIVE_JNI` | `native` method signatures referencing protected Minecraft, Moonrise, Folia, or GoldLeaf types. | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`).** Self-contained codec/driver JNI receives `COMPAT_SHADED_UTILITY_JNI` (`INFO`, or `WARNING` if declared inside a server-interacting class). | Pure Java public APIs or self-contained JNI isolated from server objects. |
| **Reflection into GoldLeaf engine internals** | `COMPAT_UNSAFE_MEMORY` | Reflective access targeting `dev/leafcraft/*` beyond read-only `Class#forName` probes. | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`).** | Public `:folia-api` services listed in [`docs/plugins/README.md`](plugins/README.md). |
| **Netty `Connection` / packet field surgery** | `DEVIATION_ZERO_ALLOC_CONNECTION` | Reflection or `ByteBuddy` mutating private `Connection#pendingActions` or `packetRing` fields (for example NMS-reflecting `ProtocolLib`). | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`)** at preflight and fail-closed `SecurityException` in `GoldLeafReflectionIntake` at runtime. | Folia-native `PacketEvents` using standard Netty channel handlers. |
| **Regionizer / chunk-holder reflection** | `DEVIATION_REGIONIZER_INTERNALS` | Reflecting into `ThreadedRegionizer`, `RegionizedWorldData`, `ChunkHolderManager`, `NewChunkHolder`, or `TickThread`. | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`)** at preflight and fail-closed `SecurityException` in `GoldLeafReflectionIntake`. | Public `World#isChunkLoaded`, `World#getChunkAtAsync`, or `PaperChunkDataReadSpi`. |
| **Direct `.mca` disk writes / NMS storage reflection** | `DEVIATION_LCA_DISK_FORMAT` | Opening mounted `region/*.mca` files for writing or reflecting into NMS `RegionFileStorage` on `.lca` worlds. | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`)** on `.lca` worlds (allowed when `storage.format: mca` is active). Read-only `.mca` readers emit `DEVIATION_LCA_READ_ONLY_MCA` (`WARNING`). | `PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `api/anvil-api`, `--goldleaf-migrate`, or `storage.format: mca`. |
| **NMS worldgen reflection** | `DEVIATION_NATIVE_WORLDGEN_PIPELINE` | Reflecting into private `NoiseChunk` or `ChunkStatus` internals (for example `Iris`). | **Blocked (`CRITICAL`, `COMPAT_REJECTED_UNSAFE`).** | Bukkit `ChunkGenerator` / `BiomeProvider` or datapack worldgen. |
| **Mob AI bitmask reflection** | `DEVIATION_ENTITY_AI_BITMASK` | Reflecting into private mob `Brain` / `GoalSelector` fields. | **Warn (`COMPAT_ESCALATED_WARN`):** Auto-disables the affected AI bitmask fast-path (`autoDisableAiBitmaskGate = true`). | Public Paper Mob Goals API or GoldLeaf `/bot` SPI. |
| **Opaque `Unsafe`, packet DTO `Unsafe`, or opaque server reflection** | `COMPAT_OPAQUE_UNSAFE`, `COMPAT_PACKET_DTO_UNSAFE`, `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION` | Dynamic `Unsafe` or reflection whose target class cannot be proven non-server, or scoped reflection into non-deviation Mojang/CraftBukkit types. | **Warn (`COMPAT_INTAKE_REWRITTEN` / `COMPAT_ESCALATED_WARN`):** Non-Folia plugin reflection is routed through `GoldLeafReflectionIntake` and monitored by `TickHazardMonitor`; `COMPAT_ESCALATED_WARN` is rejected under `-Dgoldleaf.compat.strict=true`. | Replace reflection with public Paper/Folia APIs. |

---

## 5. Threading, Economy-Dupe, Resource-Leak, and Reliability / DoS Hazards

### A. Active Causal Preflight and Server Runtime Protections

| Hazard | Code / Surface | Mechanism | Current GoldLeaf Handling |
| :--- | :--- | :--- | :--- |
| **Async-to-Main-Thread World/Entity Mutation** | `ASYNC_MAIN_THREAD_SINK` (`CAUSAL_ASYNC_MAIN_THREAD_SINK`, [`F-001`](DEFINITIONS.md#f-001), `S-005`) | Mutating worlds, chunks, or entities directly from async threads/callbacks (causes crashes, race dupes, and region corruption). | **Enforced (Active):** `CRITICAL` when `CONFIRMED` and not bridged by [`Engine-Managed Locality`](DEFINITIONS.md#engine-managed-locality); `WARNING` when unconfirmed; `INFO` when ADR-044 bridged. |
| **Blocking Disk/DB/HTTP I/O on Tick Threads** | `SYNC_MAIN_THREAD_IO` (`CAUSAL_SYNC_MAIN_THREAD_IO`, `S-005`) | Executing SQL, HTTP, or file I/O on event, command, or region tick threads (player-triggerable server-freeze DoS). | **Enforced (Active):** Surfaced as `WARNING` in preflight and `--audit-plugins`; runtime blocking calls are logged by `TickHazardMonitor` (`COMPAT_BLOCKING_CALL`). |
| **Unmanaged Thread / Executor Spawns** | `UNMANAGED_THREAD_SPAWN` (`CAUSAL_UNMANAGED_THREAD_SPAWN`) | Creating raw `Thread` instances or unbounded executor pools outside Folia schedulers. | **Enforced (Active):** Surfaced as `WARNING` in preflight. |
| **Unclosed Resources / Session Leaks** | `UNCLOSED_RESOURCE_LEAK` (`CAUSAL_UNCLOSED_RESOURCE_LEAK`, [`S-002`](DEFINITIONS.md#s-002)) | Unclosed streams/DB connections or leaked `Player`/`Entity` references retained across quits. | **Enforced (Active):** Surfaced as `WARNING` in preflight. |
| **Shared Mutable State Races** | `SHARED_STATE_RACE` (`CAUSAL_SHARED_STATE_RACE`) | Unsynchronized `HashMap`, `HashSet`, or `ArrayList` fields shared across regions or async lambdas (crash and item-duplication vector). | **Enforced (Active):** Surfaced as `WARNING` in preflight; interface-typed `Map`/`Set` fields in non-Folia plugins are auto-hardened at load time to `NullSafeConcurrentMap` / `NullSafeConcurrentSet` by `PaperCompatIntakeTransformer`. |
| **Silently Swallowed Failures** | `SWALLOWED_FAILURE` (`CAUSAL_SWALLOWED_FAILURE`, `S-004`) | Empty catch blocks hiding runtime or I/O faults. | **Enforced (Active):** Surfaced as `INFO` in preflight. |
| **Serverbound Packet / NBT / Chunk-Gen Exhaustion** *(server layer)* | `DecodeTimePacketGuard`, `AdaptiveChunkGenBackpressure` (`goldleaf-ADR-012`) | Malformed NBT/book bombs, packet bursts, and chunk-generation exhaustion (including plugin-amplified chunk loads). | **Enforced (Active, Default On):** Controlled by `anti-exploit.packet-hardening-enabled: true` and `anti-exploit.chunk-gen-backpressure-enabled: true` in `config/goldleaf.yml`. |

### B. Reliability and Economy-Integrity CWE Rules (`BytecodeCweAnalyzers`, Not Yet Promoted)

The following 7 rules execute in `BytecodeCweAnalyzers#analyzeParsedClasses` during `scanArchive` and await forwarding into `BytecodeFoliaPreflightProvider`:

| Rule ID | CWE | Severity | Bytecode Pattern and Minecraft Plugin Risk | Remediation |
| :--- | :--- | :--- | :--- | :--- |
| `REL-BIGDECIMAL-FLOAT-CTOR` | `CWE-1339` | `MEDIUM` | `new BigDecimal(double)` introduces binary float representation errors in economy balances, shop prices, and tax calculations. | Use `BigDecimal.valueOf(double)` or `new BigDecimal(String)`. |
| `REL-FUTURE-GET-NO-TIMEOUT` | `CWE-400` | `HIGH` | Zero-argument `Future#get()` or `CompletableFuture#get()` without a timeout; hangs region tick threads indefinitely when an external DB or HTTP call stalls. | Use `Future#get(long, TimeUnit)`, `CompletableFuture#orTimeout`, or non-blocking callbacks. |
| `REL-UNRELEASED-EXPLICIT-LOCK` | `CWE-459` | `HIGH` | Acquires `Lock#lock` / `lockInterruptibly` without an `unlock()` call in the method, risking permanent region or plugin deadlocks. | Release every explicit lock inside a `finally` block. |
| `REL-THREADLOCAL-LEAK` | `CWE-404` | `MEDIUM` | Calls `ThreadLocal#set` with no `ThreadLocal#remove` anywhere in the class; leaks classloaders and player objects on pooled Folia worker threads. | Call `ThreadLocal#remove()` in a `finally` block or `onDisable()`. |
| `REL-NON-THREADSAFE-FORMATTER` | `CWE-362` | `MEDIUM` | Static `SimpleDateFormat` or `DecimalFormat` fields shared across concurrent Folia region threads, corrupting formatted timestamps or numbers. | Use immutable `DateTimeFormatter` or per-call instances. |
| `REL-OPTIONAL-UNCHECKED-GET` | `CWE-476` | `MEDIUM` | Calls `Optional#get()` without a prior `isPresent()` or `isEmpty()` guard, throwing `NoSuchElementException` on missing player or chunk lookups. | Use `orElse`, `orElseGet`, `orElseThrow`, or guard with `isPresent()`. |
| `REL-ASYMMETRIC-EQUALS-HASHCODE` | `CWE-581` | `MEDIUM` | Overrides `equals(Object)` without `hashCode()` (or `compareTo` without `equals`), breaking `Map`/`Set` lookups in caches, claim tables, and economy ledgers. | Implement consistent `equals(Object)` and `hashCode()` pairs. |

---

## 6. Uncovered Plugin Vulnerability Classes and Static-Analysis Scope

### A. Real-World Minecraft Plugin Exploit Classes Planned for Future Rules

The following exploit patterns occur frequently in Bukkit/Paper plugins and are currently **Uncovered (Planned)** in `BytecodeCweAnalyzers`:

| Vulnerability Class | CWE | Typical Plugin Vector | Proposed Detection Approach |
| :--- | :--- | :--- | :--- |
| **Console-Dispatch Command / Placeholder Injection** | `CWE-77` | Interpolating untrusted player input (chat, sign text, anvil item names, PlaceholderAPI expansions, command args) into `Bukkit.dispatchCommand(Bukkit.getConsoleSender(), ...)` inside normal permissioned features. | Dataflow taint from player/event/placeholder strings into `dispatchCommand(getConsoleSender(), ...)` string concatenation. |
| **`ScriptEngine` / Expression Injection** | `CWE-94`, `CWE-917` | Passing player-controlled strings or placeholders into `javax.script.ScriptEngine#eval` (Nashorn/GraalJS), SpEL, or MVEL inside menu, quest, or chat-format plugins. | Flag `ScriptEngine#eval`, `SpelExpressionParser#parseExpression`, and `MVEL#eval` reachable from command, chat, or event handlers. |
| **JNDI / Log4Shell-Class Lookups** | `CWE-502`, `CWE-917` | Calling `InitialContext#lookup` or `JdbcRowSetImpl` with untrusted chat, config, or network inputs. | Flag `Context#lookup` and `InitialContext#lookup` sinks reachable from event/command/network roots. |
| **Spoofed Plugin Messaging Channels** | `CWE-345` | Registering `PluginMessageListener` channels (`BungeeCord` or custom proxy channels) without validating channel envelope signatures or proxy framing, letting modded clients forge cross-server messages when proxy filtering is misconfigured. | Flag `Messenger#registerIncomingPluginChannel` implementations that invoke privileged actions (`setOp`, `dispatchCommand`, economy/teleport mutations) without message authentication checks. |
| **Unauthenticated Embedded Web / Socket Servers** | `CWE-306` | Binding `com.sun.net.httpserver.HttpServer`, Jetty, Netty, or `ServerSocket` on wildcard `0.0.0.0` without authentication guards. | Flag server-socket or embedded HTTP bind sinks paired with wildcard bind literals or absent auth headers/filters. |
| **Decompression Bombs** | `CWE-409` | Reading `GZIPInputStream`, `ZipInputStream`, or `InflaterInputStream` (schematics, NBT imports, player uploads) without a bounded read counter or max-size cap. | Flag unbounded stream copy loops (`InputStream#transferTo` or unchecked read loops) fed by decompression streams. |
| **Economy / Claim-Bypass Patterns** | `CWE-863` | Missing `event.isCancelled()` checks on high-priority protection/economy listeners, unvalidated negative/`NaN`/`Infinity` currency amounts, or `PaperBulkBlockEditSpi` calls omitting a real `ClaimVerifier` ([`S-003`](DEFINITIONS.md#s-003)). | Check `Cancellable#isCancelled` presence on `HIGH`/`HIGHEST` handlers, `Double#isFinite` / `> 0` checks on economy transfers, and non-trivial `ClaimVerifier` arguments on bulk-edit sinks. |
| **Hardcoded Credentials / Bot Tokens** | `CWE-798` | Embedding Discord bot tokens, JDBC passwords, or webhook secrets as constant-pool string literals or bundled plugin resources. | High-entropy / known-prefix token scanning over class constant pools and plugin resource files. |

### B. Static-Analysis Scope Boundaries

Bytecode analysis without classloading provides high-signal detection for known dangerous sinks and missing local guards, with three inherent boundaries:

1. **Multi-stage obfuscated or encrypted runtime reflection:** Payloads that decrypt class bytes or reflectively construct method names at runtime can evade purely static target resolution; GoldLeaf mitigates server-internal tampering at runtime via `GoldLeafReflectionIntake` (`SecurityException`) and flags unresolved sites via `COMPAT_OPAQUE_REFLECTION` / `COMPAT_OPAQUE_UNSAFE`.
2. **Application business-logic flaws:** Authorization bugs, economy duplication glitches, or claim-logic errors written entirely with ordinary Bukkit API calls cannot be proven vulnerable from bytecode patterns alone; they require targeted functional tests or directed fuzzing (`BytecodeCweAnalyzers#synthesizeFuzzTargets`).
3. **Legitimate dependency downloaders vs. malicious droppers:** Plugins that fetch libraries at startup using `URLClassLoader` share bytecode structure with Stage-2 droppers (`SEC-COVERT-CLASSLOADER-DROPPER`) and require operator hash-pinned allowlists rather than heuristic exemptions.

---

## 7. Discovered Plugin Findings Registry and Reporting Workflow

### A. Verified Boundary Findings in Tested Third-Party Plugins

GoldLeaf records only findings backed by reproducible `--audit-plugins` output, integration tests, or verified runtime receipts ([`Rule D-012`](DEFINITIONS.md#rule-d-012)):

| Plugin / Category | Verified Finding / Code | Classification | GoldLeaf Handling | Reference |
| :--- | :--- | :--- | :--- | :--- |
| **FAWE** | `DEVIATION_SPARSE_LCA_RESIDENCY`, `COMPAT_UNSAFE_MEMORY`, `DEVIATION_LCA_DISK_FORMAT` | `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | Blocked fail-closed at preflight and intake; use standard `WorldEdit` + `PaperBulkBlockEditSpi`. | [`COMPATIBILITY.md`](COMPATIBILITY.md#incompatible-plugins-and-supported-alternatives) |
| **ProtocolLib** *(NMS-reflecting builds)* | `DEVIATION_ZERO_ALLOC_CONNECTION` | `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | Blocked at preflight and by `GoldLeafReflectionIntake`; use Folia-native `PacketEvents`. | [`COMPATIBILITY.md`](COMPATIBILITY.md#incompatible-plugins-and-supported-alternatives) |
| **Iris** & NMS worldgen hooks | `DEVIATION_NATIVE_WORLDGEN_PIPELINE` | `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | Blocked fail-closed; use Bukkit `ChunkGenerator` or datapack worldgen. | [`COMPATIBILITY.md`](COMPATIBILITY.md#incompatible-plugins-and-supported-alternatives) |
| **Chunky / BlueMap / Pl3xMap** *(read-only `.mca` scans on `.lca` worlds)* | `DEVIATION_LCA_READ_ONLY_MCA` | `WARN` | Allowed with warning; prefer `PaperChunkDataReadSpi`, `LeafMap`, BlueMap `.lca` addon, or `storage.format: mca`. | [`COMPATIBILITY.md`](COMPATIBILITY.md#incompatible-plugins-and-supported-alternatives) |
| **Tested 9-plugin Paper/Folia stack** (`EssentialsX`, `WorldGuard`, `CoreProtect`, `WorldEdit`, `Vault`, `LuckPerms`, `GrimAC`, `PlaceholderAPI`, `LeafRTP`) | Zero `HAZARD` boundary rejections in Milestone 6 qualification | `SAFE` / `WARN` (enabled `9/9`, `0` fatal errors, `0` `GrimAC` false flags) | Runs concurrently under `Engine-Managed Locality` without global tick locks. | [`testing/SCORECARD.md`](testing/SCORECARD.md#8-plugin-production-paper-stack--grimac-0-false-flags) |
| **46-plugin empirical security audit (`bytecode-api:1.0.5`)** | Default boot & default CLI: `0` `SEC-*` findings, `0` security intake rejections (`1` expected `FAWE` boundary reject). Opt-in `--security` / boot security mode: `0` `SEC-FORCE-OP-BACKDOOR` hits on `EssentialsX`, `HuskHomes`, and `WorldGuard` (`7.0.21`/`7.0.22`); `3/46` plugins trigger opt-in `CAUSAL_MALICIOUS_BACKDOOR` (`ajLeaderboards` shaded `slimjar`, `PlaceholderAPI` expansion loader, `MythicMobs` `LibraryLoader` and `setOp(true)` command mechanic); `306` reachable CWE warnings across `29/46` plugins (`167` SQLi, `108` SSRF, `14` path traversal, `12` deserialize, `5` command exec). | Default boot & CLI: `0` FP; Opt-in `--security`: `3/46` require SHA-256 pinning if blocking enabled | Boot checks default off (`plugin-security-preflight: false`, `plugin-security-block-backdoors: false`); `--audit-plugins` runs compatibility-only by default and requires `--security` to emit `SEC-*` findings. | Section 8 |

### B. Discovered Third-Party Plugin Security Advisories

This table tracks confirmed CWE vulnerabilities or supply-chain backdoors discovered in real-world third-party plugin releases via `--audit-plugins` or verified security audits. Entries are added only after empirical reproduction and coordinated upstream notification.

| Advisory ID | Plugin & Affected Versions | Rule / CWE | Discovery Method | GoldLeaf Handling | Upstream Status |
| :--- | :--- | :--- | :--- | :--- | :--- |
| *None recorded to date* | - | - | - | - | - |

### C. Recording New Discoveries and Private Disclosure

1. **Reproduce offline without loading plugin classes:**
   ```bash
   java -jar goldleaf-26.3-<build>.jar --audit-plugins \
     --dir ./plugins \
     --security \
     --json ./audit-report.json \
     --markdown ./audit-report.md \
     --fail-on-warn
   ```
2. **Coordinate disclosure before public cataloging:** Do not publish unpatched third-party plugin exploits or active backdoor indicators in public issues. Report GoldLeaf engine-bypass or amplification bugs privately via [`SECURITY.md`](../SECURITY.md#reporting-a-vulnerability), and report plugin-only vulnerabilities to the upstream plugin author (or hosting marketplace security team for active malware).
3. **Required evidence for catalog entries (`Rule D-012`):** Plugin artifact name, exact version, SHA-256 digest of the `.jar`, GoldLeaf build SHA, emitted rule/diagnostic code, sanitized call chain from `--json`, and verified remediation or upstream fix version.

---

## 8. Operator Controls and Recommended Hardening

| Control Surface | Configuration / Flag | Effect |
| :--- | :--- | :--- |
| **Offline CI / staging audit** | `java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins [--security \| --no-security] --fail-on-warn` | Compatibility and threading checks run by default; pass `--security` to opt into static CWE and backdoor rules (`--no-security` remains accepted as an explicit compatibility-only alias). Exits `1` on any emitted `CRITICAL` (`HAZARD`) or `WARNING` finding under `--fail-on-warn`. |
| **Boot-time preflight abort** | `diagnostics.plugin-safety-preflight: true`, `diagnostics.plugin-security-preflight: false` (opt-in `true`), and `diagnostics.plugin-safety-preflight-fail-closed: true` | Aborts startup if any scanned plugin triggers an emitted `CRITICAL` finding or `UNREADABLE_ARCHIVE`. Enable `diagnostics.plugin-security-preflight: true` to include `SEC-*` backdoor/CWE findings in boot preflight reports. |
| **Load-time backdoor / dropper blocking** | `diagnostics.plugin-security-block-backdoors: false` (opt-in `true`) and `diagnostics.plugin-security-allowlist-sha256: []` (`config/goldleaf.yml`) | When enabled, rejects plugins with confirmed `CAUSAL_MALICIOUS_BACKDOOR` findings at `PaperCompatIntakeTransformer#evaluateArchive` (including `folia-supported: true` plugins); operators can pin verified 64-hex JAR SHA-256 digests in the allowlist (logs `WARN`, `S-004`). |
| **Strict compatibility intake** | `-Dgoldleaf.compat.strict=true` | Rejects `COMPAT_ESCALATED_WARN` plugins on startup (matching `--audit-plugins --fail-on-warn`). |
| **Strict Folia locality QA** | `-Dgoldleaf.locality.strict=true` | Blocks non-Folia plugins at intake and restores stock-Folia `TickThread` checks for staging audits. |
| **Server-layer anti-exploit guards** | `anti-exploit.packet-hardening-enabled: true`, `anti-exploit.chunk-gen-backpressure-enabled: true` (`config/goldleaf.yml`) | Enforces decode-time NBT/book/packet limits (`DecodeTimePacketGuard`) and per-player chunk-gen backpressure (`AdaptiveChunkGenBackpressure`). |

### Planned Security Coverage Follow-Ups

1. Promote `SEC-WEAK-*` and `REL-*` findings into an opt-in `--audit-plugins` advisory tier without adding boot-time preflight noise.
2. Add rules for the uncovered Minecraft plugin exploit classes listed in Section 6.A.
