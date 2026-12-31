package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.concurrentutil.util.Priority;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Unit regression test verifying {@code Entity#findOrCreatePortalAsync} asynchronously preloads
 * {@link ChunkStatus#FULL} chunks over tight portal bounds before invoking
 * {@code NetherPortalBlock.createDimensionTransition} ({@code S-005}).
 */
final class NetherPortalAsyncTransitionTest {

    private static final int COLLISION_SEARCH_EXPANSION = 4;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Path resolveRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("folia-server/minecraft-patches/features"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static int[] computeChunkBounds(final BlockUtil.FoundRectangle portal) {
        final int minX = portal.minCorner.getX() - COLLISION_SEARCH_EXPANSION;
        final int maxX = portal.minCorner.getX() + portal.axis1Size + COLLISION_SEARCH_EXPANSION;
        final int minZ = portal.minCorner.getZ() - COLLISION_SEARCH_EXPANSION;
        final int maxZ = portal.minCorner.getZ() + portal.axis1Size + COLLISION_SEARCH_EXPANSION;
        return new int[]{ minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4 };
    }

    @Test
    void patchAndAppliedEntityPreloadFullChunksBeforeNetherPortalTransition() throws IOException {
        final Path root = resolveRepoRoot();
        assertNotNull(root, "Expected GoldLeaf repository root above working directory");

        final Path patchPath = root.resolve(
            "folia-server/minecraft-patches/features/0095-Paper-Layer-1-preload-full-chunks-before-nether-port.patch"
        );
        final Path entityPath = root.resolve(
            "folia-server/src/minecraft/java/net/minecraft/world/entity/Entity.java"
        );
        assertTrue(Files.isRegularFile(patchPath), "Missing Layer-1 patch 0095: " + patchPath);
        assertTrue(Files.isRegularFile(entityPath), "Missing applied Entity.java: " + entityPath);

        final String patchContent = Files.readString(patchPath, StandardCharsets.UTF_8);
        final String entityContent = Files.readString(entityPath, StandardCharsets.UTF_8);

        assertFalse(
            patchContent.contains("dev.leafcraft.goldleaf"),
            "Layer-1 patch 0095 must not reference dev.leafcraft.goldleaf.*"
        );
        for (final String text : List.of(patchContent, entityContent)) {
            assertTrue(text.contains("portal.minCorner.getX() - 4"));
            assertTrue(text.contains("portal.minCorner.getX() + portal.axis1Size + 4"));
            assertTrue(text.contains("portal.minCorner.getZ() - 4"));
            assertTrue(text.contains("portal.minCorner.getZ() + portal.axis1Size + 4"));
            assertTrue(text.contains("destination.moonrise$loadChunksAsync("));
            assertTrue(text.contains("minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4,"));
            assertTrue(text.contains("ca.spottedleaf.concurrentutil.util.Priority.HIGH,"));
            assertTrue(text.contains("(portalChunks) -> {"));
            assertTrue(text.contains("net.minecraft.world.level.block.NetherPortalBlock.createDimensionTransition("));
        }

        final int asyncLoadIdx = entityContent.indexOf("minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4,");
        final int createTransitionIdx = entityContent.indexOf(
            "net.minecraft.world.level.block.NetherPortalBlock.createDimensionTransition(",
            asyncLoadIdx
        );
        assertTrue(asyncLoadIdx > 0, "Expected tight chunk-bound preload in Entity.java");
        assertTrue(
            createTransitionIdx > asyncLoadIdx && createTransitionIdx - asyncLoadIdx < 600,
            "createDimensionTransition must execute inside the moonrise$loadChunksAsync callback"
        );
    }

    @Test
    void tightChunkBoundsCoverPortalFootprintAndCollisionExpansionEdgeCases() {
        // 1. Interior standard 2-wide portal stays inside a single chunk
        final BlockUtil.FoundRectangle interior = new BlockUtil.FoundRectangle(new BlockPos(8, 64, 8), 2, 3);
        assertBounds(interior, 0, 0, 0, 0);

        // 2. Origin-straddling negative coordinates (arithmetic right shift floors properly)
        final BlockUtil.FoundRectangle negativeOrigin = new BlockUtil.FoundRectangle(new BlockPos(-1, 64, -1), 2, 3);
        assertBounds(negativeOrigin, -1, 0, -1, 0);

        // 3. Deep negative chunk border (-16 - 4 = -20 -> chunk -2; -16 + 3 + 4 = -9 -> chunk -1)
        final BlockUtil.FoundRectangle deepNegative = new BlockUtil.FoundRectangle(new BlockPos(-16, 64, -16), 3, 3);
        assertBounds(deepNegative, -2, -1, -2, -1);

        // 4. Positive chunk-boundary straddling portal
        final BlockUtil.FoundRectangle straddling = new BlockUtil.FoundRectangle(new BlockPos(14, 64, 30), 4, 3);
        assertBounds(straddling, 0, 1, 1, 2);

        // 5. Maximum vanilla 21-wide Nether portal spans at most 3x3 = 9 chunks
        final BlockUtil.FoundRectangle maxPortal = new BlockUtil.FoundRectangle(new BlockPos(0, 64, 0), 21, 21);
        final int[] maxBounds = assertBounds(maxPortal, -1, 1, -1, 1);
        final int chunkArea = (maxBounds[1] - maxBounds[0] + 1) * (maxBounds[3] - maxBounds[2] + 1);
        assertEquals(9, chunkArea);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sixArgMoonriseLoadChunksAsyncDelegatesToChunkStatusFull() {
        final ServerLevel destination = mock(ServerLevel.class);
        final Consumer<List<ChunkAccess>> callback = mock(Consumer.class);
        doCallRealMethod().when(destination).moonrise$loadChunksAsync(
            anyInt(), anyInt(), anyInt(), anyInt(), any(Priority.class), any(Consumer.class)
        );

        final BlockUtil.FoundRectangle portal = new BlockUtil.FoundRectangle(new BlockPos(-16, 64, 30), 3, 3);
        final int[] b = computeChunkBounds(portal);
        destination.moonrise$loadChunksAsync(b[0], b[1], b[2], b[3], Priority.HIGH, callback);

        verify(destination).moonrise$loadChunksAsync(
            -2, -1, 1, 2, ChunkStatus.FULL, Priority.HIGH, callback
        );
    }

    private static int[] assertBounds(
        final BlockUtil.FoundRectangle portal,
        final int expectedMinCx,
        final int expectedMaxCx,
        final int expectedMinCz,
        final int expectedMaxCz
    ) {
        final int[] b = computeChunkBounds(portal);
        assertEquals(expectedMinCx, b[0], "minChunkX");
        assertEquals(expectedMaxCx, b[1], "maxChunkX");
        assertEquals(expectedMinCz, b[2], "minChunkZ");
        assertEquals(expectedMaxCz, b[3], "maxChunkZ");

        for (int x = portal.minCorner.getX() - COLLISION_SEARCH_EXPANSION;
             x <= portal.minCorner.getX() + portal.axis1Size + COLLISION_SEARCH_EXPANSION;
             x++) {
            final int cx = x >> 4;
            assertTrue(cx >= b[0] && cx <= b[1], "chunkX " + cx + " out of bounds for x=" + x);
        }
        for (int z = portal.minCorner.getZ() - COLLISION_SEARCH_EXPANSION;
             z <= portal.minCorner.getZ() + portal.axis1Size + COLLISION_SEARCH_EXPANSION;
             z++) {
            final int cz = z >> 4;
            assertTrue(cz >= b[2] && cz <= b[3], "chunkZ " + cz + " out of bounds for z=" + z);
        }
        return b;
    }
}
