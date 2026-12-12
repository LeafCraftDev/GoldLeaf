# GoldLeaf Zero-Idle Wake-on-Join & Hibernation (`goldleaf-wake.py`)

Turnkey two-tier zero-idle hosting for GoldLeaf (and compatible Paper/Folia) servers:

| Tier | Backend | Target Hosts | Idle RAM | Wake Latency | SLP / Scanners |
| :--- | :--- | :--- | ---: | ---: | :--- |
| **Tier 2** | `criu` (`CRIU` + `pasta`) | Linux VPS / homelab / userns-enabled containers | **`0.0 MiB`** | **`~450–600 ms`** | Answered from cache / dropped at `0.0 MiB` |
| **Tier 1** | `aot` (JDK 25 Leyden AOT) | Windows, macOS, restricted Docker / Pterodactyl panels | **`0.0 MiB`** | **`~2.2–2.5 s`** | Answered from cache / dropped at `0.0 MiB` |

`--backend auto` probes host capabilities on startup and selects **Tier 2 (`criu`)** when unprivileged CRIU + `pasta` are available, or automatically degrades to **Tier 1 (`aot`)** on non-Linux or seccomp-restricted environments.

---

## Quick Start (Host CLI)

```bash
# Inspect detected host capabilities and resolved backend
python3 GoldLeaf/scripts/goldleaf-wake.py --check-caps

# Start a persistent zero-idle server on port 25565 (auto selects CRIU or Leyden AOT)
python3 GoldLeaf/scripts/goldleaf-wake.py \
  --jar GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar \
  --workdir ./my-smp \
  --listen-port 25565 \
  --idle-hibernate-s 180 \
  --start-hibernated
```

### Optional Features

- **UDP forwarding (Simple Voice Chat / Geyser Bedrock):**
  ```bash
  python3 GoldLeaf/scripts/goldleaf-wake.py --jar ... --workdir ./my-smp \
    --udp-port 24454 --udp-port 19132
  ```
- **Sleeping MOTD suffix:**
  ```bash
  --sleep-motd-suffix " [Sleeping - join to wake]"
  ```
- **Plugin / external lifecycle hooks:**
  - In-JVM Java plugins can implement `dev.leafcraft.goldleaf.lifecycle.HibernationLifecycleSpi` (`beforeHibernate()` / `afterWake()`), invoked automatically via `/goldleaf hibernate prepare` and `/goldleaf hibernate resume` (which also runs off-tick idle heap compaction at 0 players).
  - External integrations can pass repeatable `--pre-hibernate-rcon`, `--post-wake-rcon`, `--pre-hibernate-cmd`, and `--post-wake-cmd`.

---

## Quick Start (Podman / Docker Container)

Build the image from the `GoldLeaf/` directory:

```bash
podman build -f GoldLeaf/packaging/Containerfile -t goldleaf-wake:26.3 GoldLeaf
```

Run with your GoldLeaf bundler JAR and persistent `/data` volume:

```bash
# Universal (works anywhere; auto-uses Tier 1 Leyden AOT if seccomp blocks userns/CRIU)
podman run --rm -it \
  -p 25565:25565 \
  -v /path/to/folia-bundler.jar:/opt/goldleaf/jar/goldleaf-bundler.jar:ro,Z \
  -v ./smp-data:/data:Z \
  goldleaf-wake:26.3

# Linux Tier 2 CRIU inside container (enables nested userns/proc/ptrace + pasta tap for ~500 ms wake)
podman run --rm -it \
  --security-opt seccomp=unconfined \
  --security-opt label=disable \
  --security-opt unmask=ALL \
  --device /dev/net/tun \
  -p 25565:25565 \
  -v /path/to/folia-bundler.jar:/opt/goldleaf/jar/goldleaf-bundler.jar:ro \
  -v ./smp-data:/data \
  goldleaf-wake:26.3
```
