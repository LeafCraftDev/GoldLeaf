package dev.leafcraft.goldleaf.bluemap;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.Region;
import de.bluecolored.bluemap.core.world.mca.ChunkLoader;
import de.bluecolored.bluemap.core.world.mca.region.RegionType;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * BlueMap {@link RegionType} implementation for GoldLeaf {@code r.<x>.<z>.lca} region files
 * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-044} §8.1).
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-044
 * @trace S-002, S-004, S-005
 */
public final class LcaRegionType implements RegionType {

    public static final Key KEY = new Key("goldleaf", "lca");
    public static final String FILE_SUFFIX = ".lca";
    public static final Pattern FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.lca$");
    public static final LcaRegionType INSTANCE = new LcaRegionType();

    private LcaRegionType() {
    }

    @Override
    public Key getKey() {
        return KEY;
    }

    @Override
    public <T> Region<T> createRegion(final ChunkLoader<T> chunkLoader, final Path regionFile) {
        return new LcaBlueMapRegion<>(chunkLoader, regionFile);
    }

    @Override
    public String getRegionFileName(final int regionX, final int regionZ) {
        return "r." + regionX + "." + regionZ + FILE_SUFFIX;
    }

    @Override
    public @Nullable Vector2i getRegionFromFileName(final String fileName) {
        if (fileName == null || !fileName.endsWith(FILE_SUFFIX)) {
            return null;
        }
        final Matcher matcher = FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return new Vector2i(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }
}
