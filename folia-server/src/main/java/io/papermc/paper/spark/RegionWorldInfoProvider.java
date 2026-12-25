package io.papermc.paper.spark;

import io.papermc.paper.datapack.Datapack;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import me.lucko.spark.paper.common.platform.world.ChunkInfo;
import me.lucko.spark.paper.common.platform.world.WorldInfoProvider;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.GameRule;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Lock-free, region-safe {@link WorldInfoProvider} for Folia's bundled Spark profiler.
 *
 * <p>Aggregates entity and chunk counts exclusively from each region's atomic
 * {@link TickRegions.RegionStats} and avoids off-region chunk-entity enumeration or
 * synchronous datapack disk refreshes ({@code F-001}, {@code S-005}). Layer 1
 * upstream-candidate class with zero {@code dev.leafcraft.goldleaf} imports.</p>
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class RegionWorldInfoProvider implements WorldInfoProvider {

    private final Server server;

    public RegionWorldInfoProvider(final Server server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public boolean mustCallSync() {
        // Strictly lock-free read-only queries; never stalls the global tick thread (S-005)
        return false;
    }

    @Override
    public CountsResult pollCounts() {
        final int players = this.server.getOnlinePlayers().size();
        final int[] totals = new int[3]; // [0] = entities, [1] = chunks, [2] = tileEntities
        for (final World world : this.server.getWorlds()) {
            if (world instanceof CraftWorld craftWorld) {
                final ServerLevel level = craftWorld.getHandle();
                level.regioniser.computeForAllRegions(region -> {
                    final TickRegions.RegionStats stats = region.getData().getRegionStats();
                    totals[0] += stats.getEntityCount();
                    totals[1] += stats.getChunkCount();
                });
                totals[2] += Math.max(0, PaperCompatStatusSpi.getWorldTickableTileEntities(world.getName()));
            }
        }
        return new CountsResult(players, totals[0], totals[2], totals[1]);
    }

    @Override
    public ChunksResult<? extends ChunkInfo<?>> pollChunks() {
        // Omit per-chunk entity enumeration to uphold Folia region ownership (F-001, S-005)
        return new ChunksResult<>();
    }

    @Override
    @SuppressWarnings({"rawtypes", "unchecked", "deprecation"})
    public GameRulesResult pollGameRules() {
        final GameRulesResult data = new GameRulesResult();
        boolean firstWorld = true;
        for (final World world : this.server.getWorlds()) {
            for (final String ruleName : world.getGameRules()) {
                final GameRule rule = GameRule.getByName(ruleName);
                if (rule == null) {
                    continue;
                }
                if (firstWorld) {
                    data.putDefault(ruleName, Objects.toString(world.getGameRuleDefault(rule)));
                }
                data.put(ruleName, world.getName(), Objects.toString(world.getGameRuleValue(rule)));
            }
            firstWorld = false;
        }
        return data;
    }

    @Override
    public Collection<DataPackInfo> pollDataPacks() {
        // Read cached packs without refreshPacks() to avoid synchronous disk I/O (S-005)
        final Collection<Datapack> packs = this.server.getDatapackManager().getPacks();
        final List<DataPackInfo> out = new ArrayList<>(packs.size());
        final PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        for (final Datapack pack : packs) {
            final String title = plain.serialize(pack.getTitle());
            final String description = plain.serialize(pack.getDescription());
            final String source = pack.getSource().toString().toLowerCase(Locale.ROOT).replace("_", " ");
            out.add(new DataPackInfo(title, description, source));
        }
        return out;
    }
}
