package dev.leafcraft.goldleaf.bluemap;

import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.world.mca.region.RegionType;

/**
 * BlueMap 5 addon entrypoint registering GoldLeaf's native {@code .lca} region format
 * ({@link LcaRegionType}) in {@link RegionType#REGISTRY} ({@code goldleaf-ADR-005},
 * {@code goldleaf-ADR-044} §8.1).
 *
 * <p>Drop this JAR into {@code plugins/BlueMap/packs/} on any GoldLeaf server running
 * {@code storage.format: lca}. BlueMap automatically discovers {@code r.X.Z.lca} files,
 * reads raw uncompressed chunk NBT directly via {@link io.papermc.paper.spi.PaperChunkDataReadSpi},
 * and receives live incremental updates via its native {@code MCAWorldRegionWatchService}
 * without bytecode rewriting or synthetic {@code .mca} emulation.</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-044
 * @trace S-002, S-004, S-005
 */
public final class LeafAnvilBlueMapAddon implements Runnable {

    @Override
    public void run() {
        final boolean registered = RegionType.REGISTRY.register(LcaRegionType.INSTANCE);
        if (registered) {
            Logger.global.logInfo("[GoldLeaf-LCA] Registered native .lca RegionType (goldleaf:lca) in BlueMap.");
        }
    }
}
