# GoldLeaf Packaging, Containers, and Hosting Panel Eggs

Packaging targets for GoldLeaf (`MC 26.3+`, OpenJDK 25): standard OCI server containers, Pterodactyl and Pelican panel eggs, and optional wake-on-join hibernation containers.

---

## 1. Standard Server Container (`packaging/Containerfile.server`)

Runs GoldLeaf inside a non-root OpenJDK 25 container with default Linux container security (no CRIU, no unconfined seccomp). Official releases publish `ghcr.io/leafcraftdev/goldleaf:26.3` and `ghcr.io/leafcraftdev/goldleaf:26.3-<build>`.

Run from GHCR with a persistent `/data` volume:

```bash
docker run --rm -it \
  -p 25565:25565 \
  -e EULA=TRUE \
  -e MEMORY=4G \
  -v ./smp-data:/data \
  ghcr.io/leafcraftdev/goldleaf:26.3
```

Or build locally from a downloaded `goldleaf-26.3-<build>.jar`:

```bash
docker build -f packaging/Containerfile.server \
  --build-arg GOLDLEAF_JAR_SRC=goldleaf-26.3-<build>.jar \
  -t goldleaf:26.3 .
```

---

## 2. Pterodactyl and Pelican Egg (`packaging/egg-goldleaf.json`)

Import `packaging/egg-goldleaf.json` (also attached to each GitHub Release) into Pterodactyl (Nests -> Import Egg) or Pelican (Eggs -> Import Egg).

- **Runtime image:** Java 25 yolk (`ghcr.io/pterodactyl/yolks:java_25` or `ghcr.io/pelican-eggs/yolks:java_25`).
- **Download and integrity check:** Fetches `build-metadata.json` from GitHub Releases for `BUILD_NUMBER` (`latest` or a pinned build number), downloads `goldleaf-26.3-<build>.jar` (or rolling `goldleaf-26.3.jar`), and verifies SHA-256 before completing installation.
- **Startup flags:** Passes `--enable-native-access=ALL-UNNAMED` and `-XX:MaxRAMPercentage=95.0`.
- **Storage variable:** `STORAGE_FORMAT` (`lca` default, or `mca` for new worlds; existing `.mca` worlds are untouched).

---

## 3. Optional Wake-on-Join Hibernation (`goldleaf-wake.py` and `packaging/Containerfile`)

Two-tier wake-on-join wrapper for idle hibernation on Linux or restricted container hosts:

| Tier | Backend | Target Hosts | Idle RAM | Wake Latency | SLP / Scanners |
| :--- | :--- | :--- | ---: | ---: | :--- |
| **Tier 2** | `criu` (`CRIU` + `pasta`) | Linux VPS / homelab / userns-enabled containers | `0.0 MiB` | `~450-600 ms` | Answered from cache / dropped at `0.0 MiB` |
| **Tier 1** | `aot` (JDK 25 Leyden AOT) | Windows, macOS, restricted Docker / Pterodactyl panels | `0.0 MiB` | `~2.2-2.5 s` | Answered from cache / dropped at `0.0 MiB` |

`--backend auto` probes host capabilities on startup and selects Tier 2 (`criu`) when unprivileged CRIU and `pasta` are available, falling back to Tier 1 (`aot`) on restricted environments.

### Host CLI

```bash
python3 scripts/goldleaf-wake.py --check-caps
```

```bash
python3 scripts/goldleaf-wake.py \
  --jar ./goldleaf-26.3-<build>.jar \
  --workdir ./my-smp \
  --listen-port 25565 \
  --idle-hibernate-s 180 \
  --start-hibernated
```

- **UDP forwarding (Simple Voice Chat / Geyser Bedrock):** pass `--udp-port 24454 --udp-port 19132`.
- **Sleeping MOTD suffix:** pass `--sleep-motd-suffix " [Sleeping - join to wake]"`.
- **Lifecycle hooks:** Java plugins can implement `dev.leafcraft.goldleaf.lifecycle.HibernationLifecycleSpi` (`beforeHibernate()` / `afterWake()`), invoked via `/goldleaf hibernate prepare` and `/goldleaf hibernate resume`; external scripts can pass `--pre-hibernate-rcon`, `--post-wake-rcon`, `--pre-hibernate-cmd`, and `--post-wake-cmd`.

### Wake Container (`packaging/Containerfile`)

Build from the repository root:

```bash
podman build -f packaging/Containerfile -t goldleaf-wake:26.3 .
```

Run with a mounted `goldleaf-26.3-<build>.jar` and persistent `/data` volume (uses Tier 1 Leyden AOT under default container seccomp):

```bash
podman run --rm -it \
  -p 25565:25565 \
  -v /path/to/goldleaf-26.3-<build>.jar:/opt/goldleaf/jar/goldleaf-26.3.jar:ro,Z \
  -v ./smp-data:/data:Z \
  goldleaf-wake:26.3
```

For Linux Tier 2 CRIU inside a container (`~500 ms` wake, requires elevated container options):

```bash
podman run --rm -it \
  --security-opt seccomp=unconfined \
  --security-opt label=disable \
  --security-opt unmask=ALL \
  --device /dev/net/tun \
  -p 25565:25565 \
  -v /path/to/goldleaf-26.3-<build>.jar:/opt/goldleaf/jar/goldleaf-26.3.jar:ro \
  -v ./smp-data:/data \
  goldleaf-wake:26.3
```
