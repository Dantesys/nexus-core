package org.dantesys.nexus.relic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ColorCollection;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.dantesys.nexus.Config;
import org.dantesys.nexus.Nexus;

import java.util.ArrayList;
import java.util.List;

/**
 * Regras da Krefty (documento de design). A mana vira material de construcao:
 * cada bloco tem custo e maestria minima (tabela configuravel); alguns sao sempre bloqueados.
 */
public final class KreftyRules {
    private KreftyRules() {}

    /** Spawner e blocos de criativo; blocos inquebraveis tambem sao sempre bloqueados. */
    public static final TagKey<Block> BLOCKED = TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(Nexus.MODID, "krefty_bloqueados"));

    public static final int MAX_TARGET_DISTANCE = 32;
    // Nv 20 — Construcao Instantanea
    public static final int FINAL_COOLDOWN = 6000, BUILD_TICKS = 30, FINAL_HUNGER = 6;
    // XP tematica: colocar blocos
    public static final int XP_PER_BLOCK = 1, BLUEPRINT_BLOCKS_PER_XP = 10;

    /** Nv 10/15 — Paleta: familias de blocos coloridos. A Paleta simples usa so a primeira (concreto). */
    public static final String[] PALETTE_FAMILIES = {"concrete", "concrete_powder","concrete_slab","concrete_stairs", "wool","wool_slab","wool_stairs", "carpet", "terracotta",
            "glazed_terracotta", "stained_glass", "stained_glass_pane"};

    private static List<ColorCollection<Block>> paletteCollections() {
        return List.of(Blocks.CONCRETE, Blocks.CONCRETE_POWDER,Blocks.CONCRETE_SLAB,Blocks.CONCRETE_STAIRS, Blocks.WOOL,
                Blocks.WOOL_SLAB,Blocks.WOOL_STAIRS,Blocks.CARPET, Blocks.DYED_TERRACOTTA,
                Blocks.GLAZED_TERRACOTTA, Blocks.STAINED_GLASS, Blocks.STAINED_GLASS_PANE);
    }

    public static Block paletteBlock(DyeColor color, int family) {
        List<ColorCollection<Block>> families = paletteCollections();
        return families.get(Math.floorMod(family, families.size())).pick(color);
    }

    public record BlockRule(int cost, int minLevel) {}
    record Entry(String key, boolean tag, int cost, int minLevel) {}

    /** "id=custo@nivel" ou "#tag=custo@nivel"; nivel opcional (1). Retorna null se invalido. */
    static Entry parse(String text) {
        if (text == null) return null;
        int eq = text.indexOf('=');
        if (eq <= 0) return null;
        String key = text.substring(0, eq).trim();
        String value = text.substring(eq + 1).trim();
        int at = value.indexOf('@');
        try {
            int cost = Integer.parseInt((at < 0 ? value : value.substring(0, at)).trim());
            int level = at < 0 ? 1 : Integer.parseInt(value.substring(at + 1).trim());
            boolean tag = key.startsWith("#");
            if (tag) key = key.substring(1);
            if (cost < 0 || level < 1 || Identifier.tryParse(key) == null) return null;
            return new Entry(key, tag, cost, level);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<? extends String> cachedSource;
    private static List<Entry> cachedIds = List.of(), cachedTags = List.of();

    private static void refresh() {
        List<? extends String> source = Config.KREFTY_BLOCK_COSTS.get();
        if (source == cachedSource) return;
        List<Entry> ids = new ArrayList<>(), tags = new ArrayList<>();
        for (String text : source) {
            Entry entry = parse(text);
            if (entry == null) Nexus.LOGGER.warn("Krefty: custo invalido na config: {}", text);
            else (entry.tag() ? tags : ids).add(entry);
        }
        cachedIds = ids;
        cachedTags = tags;
        cachedSource = source;
    }

    public static BlockRule rule(BlockState state) {
        refresh();
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        for (Entry entry : cachedIds) if (entry.key().equals(id)) return new BlockRule(entry.cost(), entry.minLevel());
        for (Entry entry : cachedTags) {
            if (state.is(TagKey.create(Registries.BLOCK, Identifier.parse(entry.key())))) return new BlockRule(entry.cost(), entry.minLevel());
        }
        return new BlockRule(Config.KREFTY_DEFAULT_COST.get(), 1);
    }

    public static boolean isBlocked(BlockState state, BlockGetter level, BlockPos pos) {
        return state.isAir() || state.is(BLOCKED) || state.getDestroySpeed(level, pos) < 0;
    }

    /** Blocos de duas partes (portas, camas, plantas altas) nao podem ser carregados. */
    public static boolean isMultiPart(BlockState state) {
        return state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) || state.hasProperty(BlockStateProperties.BED_PART);
    }

    public static boolean fits(BlockPos a, BlockPos b, int maxSide) {
        return Math.abs(a.getX() - b.getX()) < maxSide && Math.abs(a.getY() - b.getY()) < maxSide
                && Math.abs(a.getZ() - b.getZ()) < maxSide;
    }
}
