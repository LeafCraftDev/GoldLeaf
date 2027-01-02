package dev.leafcraft.goldleaf.compat;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.validation.DirectoryValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Concurrency regression test verifying {@link LevelStorageSource.LevelStorageAccess#getLevelPath}
 * is thread-safe across parallel Folia region threads without {@code ConcurrentModificationException}.
 */
final class LevelStorageResourceConcurrencyTest {

    private static final List<LevelResource> BUILTIN_RESOURCES = List.of(
        LevelResource.PLAYER_ADVANCEMENTS_DIR,
        LevelResource.PLAYER_STATS_DIR,
        LevelResource.PLAYER_DATA_DIR,
        LevelResource.PLAYER_OLD_DATA_DIR,
        LevelResource.LEVEL_DATA_FILE,
        LevelResource.OLD_LEVEL_DATA_FILE,
        LevelResource.ICON_FILE,
        LevelResource.LOCK_FILE,
        LevelResource.GENERATED_DIR,
        LevelResource.DATAPACK_DIR,
        LevelResource.MAP_RESOURCE_FILE,
        LevelResource.DATA,
        LevelResource.ROOT
    );

    @Test
    void levelStorageAccessResourcesUsesConcurrentMapAndSurvivesParallelGetLevelPath(@TempDir final Path tempDir)
        throws Exception {
        final Path savesDir = tempDir.resolve("saves");
        final Path backupsDir = tempDir.resolve("backups");
        final LevelStorageSource source = new LevelStorageSource(
            savesDir,
            backupsDir,
            new DirectoryValidator(path -> false),
            null
        );

        final int threadCount = 16;
        final int iterations = 8;
        final List<LevelResource> probeResources = new ArrayList<>(BUILTIN_RESOURCES);
        for (int i = 0; i < 32; i++) {
            probeResources.add(new LevelResource("region_probe_" + i));
        }

        final ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            for (int iter = 0; iter < iterations; iter++) {
                try (LevelStorageSource.LevelStorageAccess access = source.createAccess("world_" + iter)) {
                    if (iter == 0) {
                        final Field resourcesField =
                            LevelStorageSource.LevelStorageAccess.class.getDeclaredField("resources");
                        resourcesField.setAccessible(true);
                        assertInstanceOf(
                            ConcurrentMap.class,
                            resourcesField.get(access),
                            "LevelStorageAccess#resources must be a ConcurrentMap for Folia region thread safety"
                        );
                    }

                    final Path levelRoot = access.getLevelDirectory().path();
                    final CyclicBarrier barrier = new CyclicBarrier(threadCount);
                    final List<Future<?>> futures = new ArrayList<>(threadCount);
                    for (int t = 0; t < threadCount; t++) {
                        final int workerIdx = t;
                        futures.add(pool.submit(() -> {
                            barrier.await(10, TimeUnit.SECONDS);
                            for (int round = 0; round < 4; round++) {
                                final int count = probeResources.size();
                                for (int idx = 0; idx < count; idx++) {
                                    final LevelResource resource =
                                        probeResources.get((idx + workerIdx * 7) % count);
                                    final Path resolved = access.getLevelPath(resource);
                                    assertNotNull(resolved);
                                    assertEquals(levelRoot.resolve(resource.id()), resolved);
                                }
                            }
                            return null;
                        }));
                    }
                    for (final Future<?> future : futures) {
                        future.get(15, TimeUnit.SECONDS);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
