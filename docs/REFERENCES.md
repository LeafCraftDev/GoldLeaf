# External References, Prior Art & Attribution

Primary external research papers, technical specifications, upstream projects, and ecosystem prior art referenced by **GoldLeaf**. Every entry is verified against its primary publication, specification, or upstream repository and mapped to its governing `goldleaf-ADR-NNN`.

---

## 1. Research Papers & Systems Literature

| Citation | Primary Identifier / Link | Governing ADRs |
| :--- | :--- | :--- |
| G. M. Amdahl, *"Validity of the Single Processor Approach to Achieving Large Scale Computing Capabilities,"* *AFIPS Spring Joint Computer Conference*, Vol. 30, pp. 483–485, 1967. | [DOI: 10.1145/1465482.1465560](https://doi.org/10.1145/1465482.1465560) | `ADR-017`, `ADR-029` |
| F. Aurenhammer, *"Power Diagrams: Properties, Algorithms and Applications,"* *SIAM Journal on Computing*, 16(1):78-96, Feb. 1987. | [DOI: 10.1137/0216006](https://doi.org/10.1137/0216006) | `ADR-059` |
| J. Axboe, *"Efficient IO with `io_uring`,"* design paper (Linux Kernel `5.1+`), 2019. | [kernel.dk/io_uring.pdf](https://kernel.dk/io_uring.pdf) | `ADR-049`, `ADR-050`, `ADR-051` |
| S. Bansal & D. S. Modha, *"CAR: Clock with Adaptive Replacement,"* *3rd USENIX Conference on File and Storage Technologies (FAST '04)*, 2004. | [USENIX FAST '04](https://www.usenix.org/conference/fast-04/car-clock-adaptive-replacement) | `ADR-047` |
| A. Baumann, P. Barham, P.-E. Dagand, T. Harris, R. Isaacs, S. Peter, T. Roscoe, A. Schüpbach, & A. Singhania, *"The Multikernel: A New OS Architecture for Scalable Multicore Systems,"* *22nd ACM SIGOPS Symposium on Operating Systems Principles (SOSP '09)*, pp. 29–44, 2009. | [DOI: 10.1145/1629575.1629579](https://doi.org/10.1145/1629575.1629579) | `ADR-046` |
| Y. Bernier, *"Latency Compensating Methods in Client/Server In-Game Protocol Design and Optimization,"* Valve Corporation, *Game Developers Conference (GDC)*, 2001. | [Valve Developer Community](https://developer.valvesoftware.com/wiki/Latency_Compensating_Methods_in_Client/Server_In-game_Protocol_Design_and_Optimization) | `ADR-036`, `ADR-056` |
| B. H. Bloom, *"Space/Time Trade-offs in Hash Coding with Allowable Errors,"* *Communications of the ACM*, 13(7):422–426, 1970. | [DOI: 10.1145/362686.362692](https://doi.org/10.1145/362686.362692) | `ADR-043`, `ADR-055` |
| J. Bonwick, *"The Slab Allocator: An Object-Caching Kernel Memory Allocator,"* *USENIX Summer 1994 Technical Conference*, pp. 87–98, 1994. | [USENIX Summer '94](https://www.usenix.org/conference/usenix-summer-1994-technical-conference/slab-allocator-object-caching-kernel) | `ADR-046` |
| J. Bonwick & J. Adams, *"Magazines and Vmem: Extending the Slab Allocator to Many CPUs and Arbitrary Resources,"* *USENIX Annual Technical Conference (USENIX ATC '01)*, pp. 15–34, 2001. | [USENIX ATC '01 PDF](https://www.usenix.org/legacy/event/usenix01/full_papers/bonwick/bonwick.pdf) | `ADR-046` |
| S. Boyd-Wickizer, H. Chen, R. Chen, Y. Mao, F. Kaashoek, R. Morris, A. Pesterev, L. Stein, M. Wu, Y. Dai, Y. Zhang, & Z. Zhang, *"Corey: An Operating System for Many Cores,"* *8th USENIX Symposium on Operating Systems Design and Implementation (OSDI '08)*, pp. 43–57, 2008. | [USENIX OSDI '08 PDF](https://www.usenix.org/legacy/event/osdi08/tech/full_papers/boyd-wickizer/boyd_wickizer.pdf) | `ADR-046` |
| G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Transactions on Communications*, 41(6):883–892, 1993. | [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) | `ADR-034`, `ADR-036`, `ADR-042`, `ADR-043`, `ADR-050`, `ADR-054`, `ADR-055`, `ADR-057` |
| S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709–719, 2016 (see also D. Lemire, G. Ssi-Yan-Kai, & O. Kaser, *SPE* 46(11):1547–1569, 2016). | [DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325) / [arXiv:1402.6407](https://arxiv.org/abs/1402.6407) | `ADR-005`, `ADR-030`, `ADR-040`, `ADR-052`, `ADR-054`, `ADR-055` |
| J. Goldstein, R. Ramakrishnan, & U. Shaft, *"Compressing Relations and Indexes,"* *14th IEEE International Conference on Data Engineering (ICDE '98)*, pp. 370-379, 1998 (Frame-of-Reference / FoR). | [DOI: 10.1109/ICDE.1998.655800](https://doi.org/10.1109/ICDE.1998.655800) | `ADR-057` |
| S. W. Golomb, *"Run-Length Encodings,"* *IEEE Transactions on Information Theory*, 12(3):399–401, July 1966 (see also R. F. Rice, *"Some Practical Universal Noiseless Coding Techniques,"* JPL Publication 79-22, Mar. 1979). | [DOI: 10.1109/TIT.1966.1053907](https://doi.org/10.1109/TIT.1966.1053907) | `ADR-055` |
| R. W. Hamming, *"Error Detecting and Error Correcting Codes,"* *Bell System Technical Journal*, 29(2):147–160, 1950 (SEC-DED `(72,64)` lineage; see also M. Y. Hsiao, *"A Class of Optimal Minimum Odd-Weight-Column SEC-DED Codes,"* *IBM J. Res. Develop.*, 14(4):395–401, 1970). | [DOI: 10.1002/j.1538-7305.1950.tb00463.x](https://doi.org/10.1002/j.1538-7305.1950.tb00463.x) | `ADR-005`, `ADR-030`, `ADR-054`, `ADR-055`, `ADR-057` |
| T. E. Hart, P. E. McKenney, A. D. Brown, & J. Walpole, *"Performance of Memory Reclamation for Lockless Synchronization,"* *Journal of Parallel and Distributed Computing (JPDC)*, 67(12):1270–1285, 2007. | [DOI: 10.1016/j.jpdc.2007.04.010](https://doi.org/10.1016/j.jpdc.2007.04.010) | `ADR-045` |
| M. Holland & G. A. Gibson, *"Parity Declustering for Continuous Operation in Redundant Disk Arrays,"* *5th International Conference on Architectural Support for Programming Languages and Operating Systems (ASPLOS V)*, pp. 23–35, 1992 (CMU-CS-92-130). | [CMU PDL PDF](https://www.pdl.cmu.edu/PDL-FTP/Declustering/ASPLOS.pdf) | `ADR-036`, `ADR-042`, `ADR-043`, `ADR-059` |
| L. Lamport, *"Time, Clocks, and the Ordering of Events in a Distributed System,"* *Communications of the ACM*, 21(7):558–565, 1978. | [DOI: 10.1145/359545.359563](https://doi.org/10.1145/359545.359563) | `ADR-044` |
| D. Lemire & L. Boytsov, *"Decoding billions of integers per second through vectorization,"* *Software: Practice and Experience*, 45(1):1-29, 2015 (fixed-width bitpacking / BP128). | [DOI: 10.1002/spe.2203](https://doi.org/10.1002/spe.2203) / [arXiv:1209.2137](https://arxiv.org/abs/1209.2137) | `ADR-057` |
| S. P. Lloyd, *"Least Squares Quantization in PCM,"* *IEEE Transactions on Information Theory*, 28(2):129-137, Mar. 1982. | [DOI: 10.1109/TIT.1982.1056489](https://doi.org/10.1109/TIT.1982.1056489) | `ADR-059` |
| P. E. McKenney & J. D. Slingwine, *"Read-Copy Update: Using Execution History to Solve Concurrency Problems,"* *Parallel and Distributed Computing and Systems (PDCS)*, pp. 509–518, Oct. 1998. | [Linux Kernel RCU Bib](https://www.kernel.org/doc/Documentation/RCU/RTFP.txt) | `ADR-045` |
| N. Megiddo & D. S. Modha, *"ARC: A Self-Tuning, Low Overhead Replacement Cache,"* *2nd USENIX Conference on File and Storage Technologies (FAST '03)*, pp. 115–130, 2003. | [USENIX FAST '03](https://www.usenix.org/conference/fast-03/arc-self-tuning-low-overhead-replacement-cache) | `ADR-047` |
| G. M. Morton, *"A Computer Oriented Geodetic Data Base and a New Technique in File Sequencing,"* IBM Ltd., Ottawa, Canada, Mar. 1966 (Morton / Z-order space-filling curve). | Technical Report (IBM Ottawa, 1966) | `ADR-052`, `ADR-054`, `ADR-055` |
| I. S. Reed & G. Solomon, *"Polynomial Codes Over Certain Finite Fields,"* *Journal of the Society for Industrial and Applied Mathematics*, 8(2):300–304, 1960. | [DOI: 10.1137/0108018](https://doi.org/10.1137/0108018) | `ADR-036`, `ADR-059` |
| D. J. Rosenkrantz, R. E. Stearns, & P. M. Lewis II, *"System Level Concurrency Control for Distributed Database Systems,"* *ACM Transactions on Database Systems (TODS)*, 3(2):178–198, 1978 (wound-wait deadlock prevention). | [DOI: 10.1145/320251.320260](https://doi.org/10.1145/320251.320260) | `ADR-044` |
| J. Skilling, *"Programming the Hilbert curve,"* *AIP Conference Proceedings*, 707(1):381–387, 2004 (Hilbert space-filling curve mapping). | [DOI: 10.1063/1.1751381](https://doi.org/10.1063/1.1751381) | `ADR-005`, `ADR-052`, `ADR-054`, `ADR-055` |
| G. L. Steele Jr., D. Lea, & C. H. Flood, *"Fast Splittable Pseudorandom Number Generators,"* *ACM OOPSLA '14*, pp. 453–472, 2014 (SplitMix). | [DOI: 10.1145/2660193.2660195](https://doi.org/10.1145/2660193.2660195) | `ADR-041`, `ADR-047`, `ADR-054`, `ADR-055` |
| D. G. Thaler & C. V. Ravishankar, *"Using Name-Based Mappings to Increase Hit Rates,"* *IEEE/ACM Transactions on Networking*, 6(1):1–14, Feb. 1998 (Highest Random Weight / Rendezvous Hashing). | [DOI: 10.1109/90.663936](https://doi.org/10.1109/90.663936) / [PDF](https://www.microsoft.com/en-us/research/wp-content/uploads/2017/02/HRW98.pdf) | `ADR-036`, `ADR-059` |
| M. Thompson, D. Farley, M. Barker, P. Gee, & A. Stewart, *"LMAX Disruptor: High Performance Alternative to Bounded Queues for Exchanging Data Between Concurrent Threads,"* technical paper, May 2011. | [LMAX Disruptor Technical Paper](https://lmax-exchange.github.io/disruptor/disruptor.html) | `ADR-050`, `ADR-055`, `ADR-056` |
| G. Varghese & A. Lauck, *"Hashed and Hierarchical Timing Wheels: Data Structures for the Efficient Implementation of a Timer Facility,"* *11th ACM SOSP*, pp. 171–180, 1987; extended journal version *"Hashed and Hierarchical Timing Wheels: Efficient Data Structures for Implementing a Timer Facility,"* *IEEE/ACM Transactions on Networking*, 5(6):824–834, Dec. 1997. | [SOSP '87 DOI: 10.1145/41457.37504](https://doi.org/10.1145/41457.37504) / [ToN '97 DOI: 10.1109/90.650142](https://doi.org/10.1109/90.650142) | `ADR-049` |
| A. Wald, *"Sequential Tests of Statistical Hypotheses,"* *The Annals of Mathematical Statistics*, 16(2):117–186, 1945. | [DOI: 10.1214/aoms/1177731118](https://doi.org/10.1214/aoms/1177731118) | `ADR-056` |
| M. Young, A. Tevanian, R. Rashid, D. Golub, J. Eppinger, J. Chew, W. Bolosky, D. Black, & R. Baron, *"The Duality of Memory and Communication in the Implementation of a Multiprocessor Operating System,"* *11th ACM SOSP*, pp. 63–76, 1987 (Mach External Pager). | [DOI: 10.1145/41457.37507](https://doi.org/10.1145/41457.37507) | `ADR-047` |

---

## 2. Platform Standards, JEPs, RFCs & Kernel Interfaces

- **OpenJDK JDK 25 JEPs:**
  - [JEP 439: Generational ZGC](https://openjdk.org/jeps/439) (`ADR-037`, `ADR-053`)
  - [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454) (`ADR-028`, `ADR-029`, `ADR-030`, `ADR-035`, `ADR-038`, `ADR-039`, `ADR-040`, `ADR-049`)
  - [JEP 474: ZGC: Generational Mode by Default](https://openjdk.org/jeps/474) (`ADR-037`, `ADR-053`)
  - [JEP 483: Ahead-of-Time Class Loading & Linking](https://openjdk.org/jeps/483) (`ADR-016`, `ADR-030`)
  - [JEP 484: Class-File API](https://openjdk.org/jeps/484) (`ADR-044`)
  - [JEP 490: ZGC: Remove the Non-Generational Mode](https://openjdk.org/jeps/490) (`ADR-037`, `ADR-053`)
  - [JEP 514: Ahead-of-Time Command-Line Ergonomics](https://openjdk.org/jeps/514) (`ADR-016`, `ADR-030`)
  - [JEP 515: Ahead-of-Time Method Profiling](https://openjdk.org/jeps/515) (`ADR-016`, `ADR-030`)
  - [JEP 519: Compact Object Headers](https://openjdk.org/jeps/519) (`ADR-037`, `ADR-053`)
- **IETF RFCs:**
  - Y. Collet & M. Kucherawy (Ed.), [RFC 8878: Zstandard Compression and the `application/zstd` Media Type](https://www.rfc-editor.org/info/rfc8878), Feb. 2021 (`ADR-005`, `ADR-038`, `ADR-052`, `ADR-054`, `ADR-055`)
  - D. Sheinwald et al., [RFC 3385: iSCSI CRC/Checksum Considerations](https://www.rfc-editor.org/info/rfc3385), Sept. 2002 & J. Satran et al., [RFC 3720: iSCSI](https://www.rfc-editor.org/info/rfc3720), Apr. 2004 (CRC-32C framing) (`ADR-034`, `ADR-036`, `ADR-042`, `ADR-043`, `ADR-050`, `ADR-054`, `ADR-055`)
- **Khronos Group Compute Specifications:**
  - [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html) (`ADR-017`, `ADR-027`, `ADR-029`, `ADR-030`, `ADR-031`, `ADR-035`)
  - [The Vulkan Specification](https://www.khronos.org/registry/vulkan/specs/1.2-extensions/html/chap2.html) (`ADR-029`, `ADR-035`, `ADR-048`, `ADR-049`)
- **Linux Kernel Interfaces & Design Precedents:**
  - [`epoll(7)`](https://www.kernel.org/doc/man-pages/online/pages/man7/epoll.7.html) (`ADR-051`)
  - [Control Group v2 (`cgroup-v2`)](https://docs.kernel.org/admin-guide/cgroup-v2.html) (`ADR-028`, `ADR-038`)
  - [XArray (`lib/xarray.c`)](https://docs.kernel.org/core-api/xarray.html) and `struct folio` (`include/linux/mm_types.h`, M. Wilcox, Linux `5.16+`) (`ADR-048`)
  - Linux Page-Cache Workingset / Shadow Entries (`mm/workingset.c`, J. Weiner, Linux `3.15+`) (`ADR-047`)
  - Linux `DEFINE_PER_CPU` (`mm/percpu.c`), `struct sched_class`, Tickless Idle (`CONFIG_NO_HZ_IDLE` / `CONFIG_NO_HZ_FULL`), XFS extent latching (`i_rwsem`), and Btrfs CoW extent trees (`ADR-046`, `ADR-048`, `ADR-049`, `ADR-050`)

---

## 3. Upstream Heritage & Third-Party Libraries

- **[PaperMC/Folia](https://github.com/PaperMC/Folia)**: Direct upstream fork baseline (regionized multithreading engine, `TickRegionScheduler`, `RegionizedServer`, base patches `0002`/`0004`).
- **[PaperMC/Paper](https://github.com/PaperMC/Paper)**: Upstream server, Paperweight patcher toolchain, and Bukkit/Paper API baseline.
- **[Tuinity/Moonrise](https://github.com/Tuinity/Moonrise)**: Starlight lighting engine and `ChunkSystem` architecture (integrated via Paper/Folia).
- **[ebiggers/libdeflate](https://github.com/ebiggers/libdeflate)** (Eric Biggers, MIT): Runtime-loaded native whole-buffer DEFLATE/zlib acceleration (`ADR-028`, `ADR-031`, `ADR-045`).
- **[netty/netty](https://github.com/netty/netty)** (Apache-2.0): Network I/O event loops, native Linux `epoll` and `io_uring` transports (`ADR-009`, `ADR-050`, `ADR-051`).
- **[OW2 ASM](https://asm.ow2.io)** (BSD-3-Clause): Bytecode analysis and verification alongside JDK 25 `java.lang.classfile` (`ADR-007`, `ADR-044`).
- **[facebook/zstd](https://github.com/facebook/zstd)** (Yann Collet / Meta, BSD/GPLv2) & **[lz4/lz4](https://github.com/lz4/lz4)** (Yann Collet, BSD-2-Clause): Compression specifications and codecs (`ADR-005`, `ADR-038`, `ADR-042`, `ADR-052`).

---

## 4. Minecraft Ecosystem Prior Art & Protocol Interoperability

GoldLeaf implements clean-room server-side engines and protocol adapters without copying incompatible upstream source code; the following projects represent credited prior art or unmodified client ecosystems with which GoldLeaf interoperates:

- **[RelativityMC/C2ME-fabric](https://github.com/RelativityMC/C2ME-fabric)** (including `c2me-opts-accel-opencl` / Density Function Compiler): Prior art for Minecraft density-function compilation and OpenCL worldgen acceleration (`ADR-004`, `ADR-017`).
- **[CaffeineMC/lithium](https://github.com/CaffeineMC/lithium)**: Prior art for vanilla-equivalent single-threaded server optimization categories (clean-room reimplementations derived from JFR profiling in `ADR-061`).
- **[Steveplays28/noisium](https://github.com/Steveplays28/noisium)** (archived): Prior art for direct palette writes during terrain noise population (`ADR-004`).
- **Technical Client Protocol Interoperability (`ADR-010`):**
  - **Servux:** [maruohon/servux](https://github.com/maruohon/servux) (masa) & modern `26.x` maintenance [sakura-ryoko/servux](https://github.com/sakura-ryoko/servux)
  - **Syncmatica:** [End-Tech/syncmatica](https://github.com/End-Tech/syncmatica) (endte) & modern `26.x` maintenance [sakura-ryoko/syncmatica](https://github.com/sakura-ryoko/syncmatica)
  - **Jade:** [Snownee/Jade](https://github.com/Snownee/Jade)
  - **AppleSkin:** [squeek502/AppleSkin](https://github.com/squeek502/AppleSkin)
  - **Xaero's Minimap / World Map:** Xaero (`chocolateminecraft.com`, `xaerominimap:main` / `xaeroworldmap:main` world-ID protocol)
- **Unmodified Client LOD Interoperability (`ADR-052`, `goldleaf-lod-client`):**
  - **Voxy:** [MCRcortex/voxy](https://github.com/MCRcortex/voxy) (MCRcortex; `VoxelIngestService.rawIngest` integration)
  - **Distant Horizons:** [Distant-Horizons-Team/distant-horizons](https://gitlab.com/distant-horizons-team/distant-horizons) (`ClientApi.INSTANCE.chunkLoadEvent` integration)
