# GoldLeaf Architecture Decision Records

This directory contains Architecture Decision Records (ADRs) for **GoldLeaf** (`LeafCraftDev/GoldLeaf`), a Folia `26.x+` fork focused on pluggable world storage, multi-machine sharding seams, and vanilla-faithful technical performance.

## Index

| # | Title | Status |
|---|---|---|
| [goldleaf-ADR-001](goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md) | Folia `26.3.x` Thin-SPI Fork, Barbell Performance Model, and `.lca` / `LeafShard` World-Engine Plan | In Progress |
| [goldleaf-ADR-002](goldleaf-ADR-002-sub-tick-interrupt-scheduling-and-latency-tiered-routing.md) | Sub-Tick Interrupt Scheduling and Latency-Tiered Read/Dispatch Routing | Accepted (Implemented) |
| [goldleaf-ADR-003](goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md) | Small-Machine Tick-Thread Scaling Curve & Ephemeral Region Allocation Reuse | Accepted |
| [goldleaf-ADR-004](goldleaf-ADR-004-worldgen-patching-boundary-and-gpu-offload-spi.md) | Worldgen Patching Boundary, Ecosystem Build-vs-Adopt Matrix, and Native 26.3+ GPU Offload SPI | In Progress |
| [goldleaf-ADR-005](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md) | Native `.lca` Format (`LCA-ICD-3.0`) Adoption Across Disk, Memory, and Network | In Progress |
| [goldleaf-ADR-006](goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md) | Native Chunk Telemetry, Primitive Activity Counters, and `ChunkExecutionMask` SPI | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-007](goldleaf-ADR-007-plugin-safety-preflight-and-runtime-hazard-spi.md) | Off-Thread Plugin Safety Preflight and Opt-In Runtime Hazard SPI | In Progress |
| [goldleaf-ADR-008](goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md) | Deferred Mob AI Optimization Boundary and `P1..P4` Technical-Farm Parity Gate | Proposed (Deferred Post-`v0.1`) |
| [goldleaf-ADR-009](goldleaf-ADR-009-entity-tracker-scaling-off-tick-packet-encoding-and-lca-anti-xray-spi.md) | Entity Tracker Scaling, Off-Tick Packet Encoding, and `.lca`-Aware Anti-Xray SPI | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-010](goldleaf-ADR-010-region-safe-technical-client-protocol-spi.md) | Region-Safe Technical Client Protocol SPI (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`, Map World-ID) | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-011](goldleaf-ADR-011-folia-operational-ergonomics-and-region-context-watchdog-diagnostics.md) | Folia Operational Ergonomics, Region-Context Watchdog Diagnostics, and Region-Safe Admin Commands | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-012](goldleaf-ADR-012-per-player-chunk-gen-backpressure-and-decode-time-exploit-hardening.md) | Per-Player Chunk-Gen Backpressure, Decode-Time Packet/NBT Hardening, and Anti-Exploit Pacing | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-013](goldleaf-ADR-013-vanilla-faithful-micro-optimization-boundary-and-section-epoch-reuse.md) | Vanilla-Faithful Micro-Optimization Boundary, `sectionEpoch` Reuse, and Non-Goal Guardrails | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-014](goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md) | Zero-Friction Migration CLI (`.lca <-> .mca`), Honest Auto-Tuner Config Surface, and Technical-Vanilla Parity Compatibility | Accepted |
| [goldleaf-ADR-015](goldleaf-ADR-015-region-safe-fake-player-and-bot-spi.md) | Region-Safe Fake Player / Bot SPI (`LeafFuzz` & Technical SMP Carpet-Class Workflows) | In Progress |
| [goldleaf-ADR-016](goldleaf-ADR-016-boot-shutdown-telemetry-leyden-aot-and-plugin-warmup.md) | Boot/Shutdown Telemetry, Leyden AOT Direct-Classpath Launch, and Bounded Plugin I/O Warmup | Accepted |
| [goldleaf-ADR-017](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md) | Native Typed-AST-to-IR OpenCL Worldgen Pipeline, Kernel Caching, and Chunk-Gen vs. Load Throughput Envelope | Accepted (Phases A–D Implemented) |
| [goldleaf-ADR-018](goldleaf-ADR-018-opt-in-chat-signing-disable-secure-seed-and-offline-plugin-audit-cli.md) | Zero-Boot Plugin Audit CLI, Opt-In Chat Signing Disable, and Deferred 1024-Bit Secure Seed Seams | Accepted (v0.1 Scope Implemented) |
| [goldleaf-ADR-019](goldleaf-ADR-019-reproducible-multi-fork-benchmark-harness-and-vanilla-parity-gate.md) | Reproducible Multi-Fork Benchmark Harness and Automated Vanilla-Parity Verification Gate | In Progress |
| [goldleaf-ADR-020](goldleaf-ADR-020-velocity-and-direction-aware-player-chunk-prioritization.md) | Velocity and Facing-Direction Player Chunk Prioritization | Accepted |
| [goldleaf-ADR-021](goldleaf-ADR-021-closed-channel-packet-fallback-guard.md) | Closed-Channel Guard in PacketSendListener Fallback Delivery | Accepted |
| [goldleaf-ADR-022](goldleaf-ADR-022-outbound-chunk-entity-and-slot-packet-too-large-fallbacks.md) | Outbound Chunk, Block-Entity, Entity, and Container-Slot PacketTooLarge Fallbacks (Chunk-Ban Protection) | Accepted |
| [goldleaf-ADR-023](goldleaf-ADR-023-region-file-storage-fd-cache-cap-and-idle-eviction.md) | Configurable RegionFileStorage FD Cache Cap and Idle Eviction | Accepted |
| [goldleaf-ADR-024](goldleaf-ADR-024-datapack-worldgen-ast-coverage-and-parity-contract.md) | Datapack Worldgen AST Coverage, Dimension Isolation, and Parity Contract | Accepted (Implemented) |
| [goldleaf-ADR-025](goldleaf-ADR-025-minecraft-26-4-forward-port-architecture.md) | Minecraft 26.4 Forward-Port Architecture (Per-Block Biomes, Worldgen GPU Pipeline, and Lifecycle Patches) | Accepted (Storage SDK Implemented; Server Rebase Pending Upstream) |
| [goldleaf-ADR-026](goldleaf-ADR-026-worldgen-gpu-pipelining-priming-and-inline-continuation.md) | Worldgen GPU Pipelining, `STRUCTURE_REFERENCES` Biome Priming, and Inline Terrain Continuation | Accepted (Implemented) |
| [goldleaf-ADR-027](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md) | Unified Steady-State GPU/CPU Workload Arbiter and Non-Worldgen Offload Routing | Partially Implemented (Core Arbiter, Pacer Lending, Disjoint Explosions & Autosave Mode A Packing Wired) |
| [goldleaf-ADR-028](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md) | Native C11 / SIMD Accelerator Boundary (`libgoldleaf_native`) via JDK 25 FFM | Partially Implemented (FFM Boundary, ASan/UBSan Gate & P1/P2 AVX2 Kernels Verified; `linux-aarch64` & P2/P3 Deferred) |
| [goldleaf-ADR-029](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md) | IR-Generated Native CPU Worldgen Backend (C11/SIMD & ISPC) and Heterogeneous Accelerator Roadmap | Partially Implemented (Direct IR-to-C/AVX2 Backend, Hardened AOT & Hybrid Dispatch Verified; Opt-In) |
| [goldleaf-ADR-030](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md) | True Zero-Copy GPU DMA and Symmetric Disk-to-Active-Memory `.lca` Activation (ICD v3) | Accepted |
| [goldleaf-ADR-031](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md) | Bidirectional CPU/GPU `.lca` Mode A Section Codec and Unified RAM/Disk Sinks | Accepted (Stages A & B Implemented; Stages C & D Deferred) |
| [goldleaf-ADR-032](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md) | VRAM-Before-DMA Tiered Section Residency and Multi-Consumer Compute Chaining | Proposed |
| [goldleaf-ADR-033](goldleaf-ADR-033-per-region-predict-api-chunk-pacing-and-simultaneity-damping.md) | Per-Region `predict-api` Closed-Loop Chunk Pacing, First-Tick Simultaneity Damping, and Multi-Player Water-Filling Fairness | Accepted (In Implementation) |
| [goldleaf-ADR-034](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md) | Disaggregated Sharded World Storage & Authoritative Player-State Handoff | Accepted (Implemented) |
| [goldleaf-ADR-035](goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md) | Write-Through DMA `EntityComputeSlab`, Exact `K1+K2+K3a` Offload, and Heterogeneous Entity Compute Boundary | Accepted (`K1+K2+K3a` Implemented Opt-In; `K4` Offline-Verified Prototype) |
| [goldleaf-ADR-036](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md) | Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy | Accepted (Core Implemented) |
| [goldleaf-ADR-037](goldleaf-ADR-037-selective-ram-reduction-and-tail-latency-architecture.md) | Selective Active-RAM Reduction and Tail-Latency Architecture (JDK 25 Profiles, TickThread Scratch Pools, Lazy Entities, Outer-Ring Compaction) | Accepted |
| [goldleaf-ADR-038](goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md) | Tiered Ghost View-Ring Residency, Dynamic Per-Region Simulation Distance, and Pure-CPU Entity Collapse | Accepted (CPU Fast Paths Default-On; Adaptive Residency & Folding Opt-In) |
| [goldleaf-ADR-039](goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md) | Networking & Hot-Loop Allocation Overhaul, Opt-In Level 34–44 Regionizer Stub Deferral, Phase-Split Read-Only Fan-Out, and Persistent C11 Voxel Arena | Accepted (In Implementation) |
| [goldleaf-ADR-040](goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md) | Full `.lca`-Native Chunk Residency (`Sparse LcaNativeChunk`), Zero-Hydration Outer Visual-Horizon Streaming, and Direct Live Slab C11 Compute | Accepted (In Implementation) |
| [goldleaf-ADR-041](goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md) | Contextual Parallelism: Full Read-Only `NaturalSpawner` Proposals, Empty-Halo Region Breaking, and Hybrid C11 Slab Parallel Mob Engine | Accepted (In Implementation) |

## Template

Use [ADR-TEMPLATE.md](ADR-TEMPLATE.md) when recording a new GoldLeaf architectural decision.
