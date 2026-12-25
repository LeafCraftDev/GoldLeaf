package dev.leafcraft.goldleaf.replay;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Viewer output abstraction over standard Paper/Bukkit player APIs (zero NMS, zero reflection,
 * zero third-party packet injectors; {@code goldleaf-ADR-057} {@code LCTK-07}).
 *
 * <p>Virtual player entity packets flow through {@code io.papermc.paper.telemetry.VirtualActorPacketService};
 * historical block previews and forensic look-ray / AABB overlays use standard Paper APIs
 * ({@link Player#sendBlockChange}, {@link Player#spawnParticle}, {@link Player#sendActionBar}).</p>
 *
 * @governedBy goldleaf-ADR-057
 * @trace REQ-GL-STOR-012
 * @trace S-001
 * @trace S-002
 * @trace F-001
 */
public interface ReplayViewerAdapter {

    /** Cached Mojang skin texture property resolved without blocking tick threads ({@code S-005}). */
    record CachedSkin(@Nullable String textureValue, @Nullable String textureSignature) {
        public static final CachedSkin EMPTY = new CachedSkin(null, null);
    }

    /** Sends a viewer-only historical block preview at {@code (x, y, z)} without mutating the world ({@code S-001}). */
    void sendBlockPreview(UUID viewerUuid, int x, int y, int z, String blockStateSpec);

    /** Restores the real live block state at {@code (x, y, z)} to {@code viewerUuid} on teardown ({@code S-002}). */
    void restoreLiveBlock(UUID viewerUuid, int x, int y, int z);

    /** Renders a viewer-only look-direction ray from eye position for killaura/aimbot/x-ray look inspection. */
    void renderLookRay(
        UUID viewerUuid,
        double eyeX,
        double eyeY,
        double eyeZ,
        float yawDeg,
        float pitchDeg,
        double lengthBlocks
    );

    /** Renders a viewer-only rewound AABB outline around a combat target for reach/hitbox inspection. */
    void renderTargetAabb(
        UUID viewerUuid,
        double centerX,
        double centerY,
        double centerZ,
        double halfWidth,
        double height
    );

    /** Sends a HUD actionbar status string to the moderator viewer. */
    void sendActionBar(UUID viewerUuid, String text);

    /** Sends a chat message to the moderator viewer. */
    void sendMessage(UUID viewerUuid, String text);

    /** Sends a rich Adventure component (click/hover actions) to the moderator viewer. */
    default void sendComponent(final UUID viewerUuid, final Component component) {
        sendMessage(viewerUuid, PlainTextComponentSerializer.plainText().serialize(component));
    }

    /**
     * Resolves an already-cached Mojang skin texture property for {@code playerUuid} without
     * issuing blocking HTTP requests on tick threads ({@code S-005}).
     */
    default CachedSkin resolveCachedSkin(final UUID playerUuid, final String fallbackName) {
        return CachedSkin.EMPTY;
    }

    /** Standard Paper/Bukkit implementation running on the viewer's owning Folia entity thread ({@code F-001}). */
    final class BukkitAdapter implements ReplayViewerAdapter {

        private static final Logger LOGGER = LoggerFactory.getLogger(BukkitAdapter.class);

        private static final Particle.DustOptions RAY_DUST = new Particle.DustOptions(Color.fromRGB(255, 64, 64), 0.7f);
        private static final Particle.DustOptions BOX_DUST = new Particle.DustOptions(Color.fromRGB(64, 224, 255), 0.6f);

        private static @Nullable Player resolvePlayer(final UUID viewerUuid) {
            return Bukkit.getPlayer(viewerUuid);
        }

        @Override
        public void sendBlockPreview(
            final UUID viewerUuid, final int x, final int y, final int z, final String blockStateSpec
        ) {
            final Player player = resolvePlayer(viewerUuid);
            if (player == null || !player.isOnline()) {
                return;
            }
            final BlockData data = parseBlockDataSafe(blockStateSpec);
            if (data != null) {
                player.sendBlockChange(new Location(player.getWorld(), x, y, z), data);
            }
        }

        @Override
        public void restoreLiveBlock(final UUID viewerUuid, final int x, final int y, final int z) {
            final Player player = resolvePlayer(viewerUuid);
            if (player == null || !player.isOnline()) {
                return;
            }
            final World world = player.getWorld();
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                return;
            }
            final BlockData live = world.getBlockAt(x, y, z).getBlockData();
            player.sendBlockChange(new Location(world, x, y, z), live);
        }

        @Override
        public void renderLookRay(
            final UUID viewerUuid,
            final double eyeX,
            final double eyeY,
            final double eyeZ,
            final float yawDeg,
            final float pitchDeg,
            final double lengthBlocks
        ) {
            final Player player = resolvePlayer(viewerUuid);
            if (player == null || !player.isOnline()) {
                return;
            }
            final double yawRad = Math.toRadians(yawDeg);
            final double pitchRad = Math.toRadians(pitchDeg);
            final double cosP = Math.cos(pitchRad);
            final double dx = -Math.sin(yawRad) * cosP;
            final double dy = -Math.sin(pitchRad);
            final double dz = Math.cos(yawRad) * cosP;
            final World world = player.getWorld();
            final int steps = Math.max(4, Math.min(20, (int) Math.ceil(lengthBlocks * 2.5)));
            for (int i = 1; i <= steps; i++) {
                final double t = (lengthBlocks * i) / steps;
                player.spawnParticle(
                    Particle.DUST,
                    eyeX + dx * t,
                    eyeY + dy * t,
                    eyeZ + dz * t,
                    1,
                    0.0,
                    0.0,
                    0.0,
                    0.0,
                    RAY_DUST
                );
            }
        }

        @Override
        public void renderTargetAabb(
            final UUID viewerUuid,
            final double centerX,
            final double centerY,
            final double centerZ,
            final double halfWidth,
            final double height
        ) {
            final Player player = resolvePlayer(viewerUuid);
            if (player == null || !player.isOnline()) {
                return;
            }
            final double minX = centerX - halfWidth;
            final double maxX = centerX + halfWidth;
            final double minY = centerY;
            final double maxY = centerY + height;
            final double minZ = centerZ - halfWidth;
            final double maxZ = centerZ + halfWidth;
            final double[] xs = {minX, maxX};
            final double[] ys = {minY, maxY};
            final double[] zs = {minZ, maxZ};
            for (final double x : xs) {
                for (final double y : ys) {
                    for (final double z : zs) {
                        player.spawnParticle(Particle.DUST, x, y, z, 1, 0.0, 0.0, 0.0, 0.0, BOX_DUST);
                    }
                }
            }
        }

        @Override
        public void sendActionBar(final UUID viewerUuid, final String text) {
            final Player player = resolvePlayer(viewerUuid);
            if (player != null && player.isOnline()) {
                player.sendActionBar(Component.text(text));
            }
        }

        @Override
        public void sendMessage(final UUID viewerUuid, final String text) {
            final Player player = resolvePlayer(viewerUuid);
            if (player != null && player.isOnline()) {
                player.sendMessage(Component.text(text));
            }
        }

        @Override
        public void sendComponent(final UUID viewerUuid, final Component component) {
            final Player player = resolvePlayer(viewerUuid);
            if (player != null && player.isOnline()) {
                player.sendMessage(component);
            }
        }

        @Override
        public CachedSkin resolveCachedSkin(final UUID playerUuid, final String fallbackName) {
            final Player online = Bukkit.getPlayer(playerUuid);
            if (online != null) {
                final CachedSkin skin = extractTextures(online.getPlayerProfile());
                if (skin.textureValue() != null) {
                    return skin;
                }
            }
            // Non-blocking offline cache lookup only (never calls complete() / HTTP on tick threads, S-005).
            final OfflinePlayer offline = Bukkit.getOfflinePlayer(playerUuid);
            final PlayerProfile profile = offline.getPlayerProfile();
            if (profile.hasTextures()) {
                return extractTextures(profile);
            }
            return CachedSkin.EMPTY;
        }

        private static CachedSkin extractTextures(final PlayerProfile profile) {
            for (final ProfileProperty prop : profile.getProperties()) {
                if ("textures".equals(prop.getName()) && prop.getValue() != null && !prop.getValue().isBlank()) {
                    return new CachedSkin(prop.getValue(), prop.getSignature());
                }
            }
            return CachedSkin.EMPTY;
        }

        private static @Nullable BlockData parseBlockDataSafe(final String spec) {
            if (spec == null || spec.isBlank()) {
                return null;
            }
            try {
                return Bukkit.createBlockData(spec);
            } catch (final IllegalArgumentException ex) {
                LOGGER.warn("[GoldLeaf-Replay S-004] Unparseable historical BlockData spec '{}'", spec, ex);
                return null;
            }
        }
    }
}
