package dev.leafcraft.goldleaf.bot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic survival crafting table for synthetic players ({@code goldleaf-ADR-015}).
 *
 * <p>Validates real survival ingredient quantities before consuming items and granting outputs;
 * never synthesizes unobtainable or zero-cost items.</p>
 */
public final class SyntheticSurvivalRecipes {

    /**
     * Single ingredient requirement matching either an exact item key (e.g. {@code minecraft:stick})
     * or a tag-prefix family ({@code #logs}, {@code #planks}, {@code #cobble}).
     */
    public record Ingredient(String matcher, int count) {
        public Ingredient {
            Objects.requireNonNull(matcher, "matcher");
            if (count <= 0) {
                throw new IllegalArgumentException("Ingredient count must be > 0, got " + count);
            }
        }

        public boolean matchesItemKey(final String itemKey) {
            if (itemKey == null || itemKey.isEmpty()) {
                return false;
            }
            return switch (this.matcher) {
                case "#logs" -> itemKey.endsWith("_log") || itemKey.endsWith("_stem") || itemKey.endsWith("_wood");
                case "#planks" -> itemKey.endsWith("_planks");
                case "#cobble" -> "minecraft:cobblestone".equals(itemKey)
                    || "minecraft:cobbled_deepslate".equals(itemKey)
                    || "minecraft:blackstone".equals(itemKey);
                case "#wool" -> itemKey.endsWith("_wool");
                case "#coal" -> "minecraft:coal".equals(itemKey) || "minecraft:charcoal".equals(itemKey);
                default -> this.matcher.equals(itemKey);
            };
        }
    }

    public record Recipe(String outputItemKey, int outputCount, List<Ingredient> ingredients) {
        public Recipe {
            Objects.requireNonNull(outputItemKey, "outputItemKey");
            if (outputCount <= 0) {
                throw new IllegalArgumentException("outputCount must be > 0");
            }
            ingredients = List.copyOf(Objects.requireNonNull(ingredients, "ingredients"));
            if (ingredients.isEmpty()) {
                throw new IllegalArgumentException("Recipe must require at least one ingredient");
            }
        }
    }

    private static final Map<String, Recipe> RECIPES;

    static {
        final Map<String, Recipe> m = new LinkedHashMap<>();
        register(m, "minecraft:oak_planks", 4, ing("#logs", 1));
        register(m, "minecraft:stick", 4, ing("#planks", 2));
        register(m, "minecraft:crafting_table", 1, ing("#planks", 4));
        register(m, "minecraft:chest", 1, ing("#planks", 8));
        register(m, "minecraft:furnace", 1, ing("#cobble", 8));
        register(m, "minecraft:torch", 4, ing("#coal", 1), ing("minecraft:stick", 1));
        register(m, "minecraft:bread", 1, ing("minecraft:wheat", 3));
        register(m, "minecraft:paper", 3, ing("minecraft:sugar_cane", 3));
        register(m, "minecraft:book", 1, ing("minecraft:paper", 3), ing("minecraft:leather", 1));
        register(m, "minecraft:bookshelf", 1, ing("#planks", 6), ing("minecraft:book", 3));
        register(m, "minecraft:enchanting_table", 1, ing("minecraft:book", 1), ing("minecraft:diamond", 2), ing("minecraft:obsidian", 4));
        register(m, "minecraft:wooden_pickaxe", 1, ing("#planks", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:wooden_axe", 1, ing("#planks", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:wooden_sword", 1, ing("#planks", 2), ing("minecraft:stick", 1));
        register(m, "minecraft:wooden_hoe", 1, ing("#planks", 2), ing("minecraft:stick", 2));
        register(m, "minecraft:stone_pickaxe", 1, ing("#cobble", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:stone_axe", 1, ing("#cobble", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:stone_sword", 1, ing("#cobble", 2), ing("minecraft:stick", 1));
        register(m, "minecraft:stone_hoe", 1, ing("#cobble", 2), ing("minecraft:stick", 2));
        register(m, "minecraft:iron_pickaxe", 1, ing("minecraft:iron_ingot", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:iron_axe", 1, ing("minecraft:iron_ingot", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:iron_sword", 1, ing("minecraft:iron_ingot", 2), ing("minecraft:stick", 1));
        register(m, "minecraft:iron_hoe", 1, ing("minecraft:iron_ingot", 2), ing("minecraft:stick", 2));
        register(m, "minecraft:diamond_pickaxe", 1, ing("minecraft:diamond", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:diamond_axe", 1, ing("minecraft:diamond", 3), ing("minecraft:stick", 2));
        register(m, "minecraft:diamond_sword", 1, ing("minecraft:diamond", 2), ing("minecraft:stick", 1));
        register(m, "minecraft:bucket", 1, ing("minecraft:iron_ingot", 3));
        register(m, "minecraft:shears", 1, ing("minecraft:iron_ingot", 2));
        register(m, "minecraft:flint_and_steel", 1, ing("minecraft:iron_ingot", 1), ing("minecraft:flint", 1));
        register(m, "minecraft:blaze_powder", 2, ing("minecraft:blaze_rod", 1));
        register(m, "minecraft:ender_eye", 1, ing("minecraft:ender_pearl", 1), ing("minecraft:blaze_powder", 1));
        register(m, "minecraft:iron_helmet", 1, ing("minecraft:iron_ingot", 5));
        register(m, "minecraft:iron_chestplate", 1, ing("minecraft:iron_ingot", 8));
        register(m, "minecraft:iron_leggings", 1, ing("minecraft:iron_ingot", 7));
        register(m, "minecraft:iron_boots", 1, ing("minecraft:iron_ingot", 4));
        register(m, "minecraft:diamond_helmet", 1, ing("minecraft:diamond", 5));
        register(m, "minecraft:diamond_chestplate", 1, ing("minecraft:diamond", 8));
        register(m, "minecraft:diamond_leggings", 1, ing("minecraft:diamond", 7));
        register(m, "minecraft:diamond_boots", 1, ing("minecraft:diamond", 4));
        register(m, "minecraft:oak_fence", 3, ing("#planks", 4), ing("minecraft:stick", 2));
        register(m, "minecraft:oak_fence_gate", 1, ing("#planks", 2), ing("minecraft:stick", 4));
        register(m, "minecraft:ladder", 3, ing("minecraft:stick", 7));
        register(m, "minecraft:hopper", 1, ing("minecraft:iron_ingot", 5), ing("minecraft:chest", 1));
        register(m, "minecraft:piston", 1, ing("#planks", 3), ing("#cobble", 4), ing("minecraft:iron_ingot", 1), ing("minecraft:redstone", 1));
        register(m, "minecraft:composter", 1, ing("#planks", 7));
        register(m, "minecraft:white_bed", 1, ing("#wool", 3), ing("#planks", 3));
        register(m, "minecraft:iron_block", 1, ing("minecraft:iron_ingot", 9));
        register(m, "minecraft:diamond_block", 1, ing("minecraft:diamond", 9));
        register(m, "minecraft:gold_block", 1, ing("minecraft:gold_ingot", 9));
        RECIPES = Collections.unmodifiableMap(m);
    }

    private SyntheticSurvivalRecipes() {
    }

    private static Ingredient ing(final String matcher, final int count) {
        return new Ingredient(matcher, count);
    }

    private static void register(
        final Map<String, Recipe> map,
        final String output,
        final int count,
        final Ingredient... ingredients
    ) {
        map.put(output, new Recipe(output, count, List.of(ingredients)));
    }

    public static @Nullable Recipe lookup(final @Nullable String rawKey) {
        if (rawKey == null) {
            return null;
        }
        final String normalized = rawKey.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return null;
        }
        final String key = normalized.contains(":") ? normalized : "minecraft:" + normalized;
        return RECIPES.get(key);
    }

    public static Map<String, Recipe> all() {
        return RECIPES;
    }
}
