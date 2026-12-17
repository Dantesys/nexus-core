package org.dantesys.nexus.relic;

import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.enchanting.GetEnchantmentLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.dantesys.nexus.Config;
import org.dantesys.nexus.Nexus;
import org.dantesys.nexus.items.ModItems;

import java.util.*;

/** Efeitos da Orix (documento de design). Valores provisorios. */
@EventBusSubscriber(modid = Nexus.MODID)
public final class OrixEffects {
    private OrixEffects() {}

    public static final int EXTRACTION_MANA = 60, EXTRACTION_COOLDOWN = 2400, EXTRACTION_TICKS = 600;
    public static final int SONAR_MANA = 40, SONAR_COOLDOWN = 300;
    public static final int MINING_OFF_MANA = 120, MINING_OFF_COOLDOWN = 2400, AREA_HALF = 5;
    public static final int ALL_IN_MANA = 200, ALL_IN_COOLDOWN = 6000, ALL_IN_TICKS = 1200, ALL_IN_MIN_ITEMS = 64, ALL_IN_FORTUNE = 3;
    /** Chance de um golpe em mob hostil fazer dropar minerio (fora da Extracao). */
    public static final double HIT_CHANCE = 0.5;
    private static final String FORTUNE_TAG = "OrixFortunaAte";

    /** Minerio que pode cair: item, peso no sorteio e (para golpes) dano somado ao da picareta. */
    record Ore(Item item, int weight, float damage) {}
    private static Ore ore(Item item, int weight) { return new Ore(item, weight, 0); }

    /** Golpes em mobs: pesos somam 100, entao o peso e a chance em % (detrito ancestral = 1%). */
    static final List<Ore> HIT_ORES = List.of(
            new Ore(Items.COAL, 24, 2), new Ore(Items.GOLD_NUGGET, 16, 2), new Ore(Items.RAW_COPPER, 15, 3),
            new Ore(Items.RAW_IRON, 12, 4), new Ore(Items.RAW_GOLD, 6, 5), new Ore(Items.REDSTONE, 8, 5),
            new Ore(Items.LAPIS_LAZULI, 7, 6), new Ore(Items.QUARTZ, 6, 6), new Ore(Items.DIAMOND, 3, 9),
            new Ore(Items.EMERALD, 2, 11), new Ore(Items.ANCIENT_DEBRIS, 1, 15));

    private static final List<Ore> STONE_DROPS = List.of(
            ore(Items.COAL, 40), ore(Items.RAW_COPPER, 30), ore(Items.RAW_IRON, 20), ore(Items.RAW_GOLD, 10));
    private static final List<Ore> DEEPSLATE_DROPS = List.of(
            ore(Items.COAL, 25), ore(Items.RAW_COPPER, 20), ore(Items.RAW_IRON, 18), ore(Items.RAW_GOLD, 10),
            ore(Items.REDSTONE, 12), ore(Items.LAPIS_LAZULI, 10), ore(Items.DIAMOND, 3), ore(Items.EMERALD, 2));
    private static final List<Ore> NETHERRACK_DROPS = List.of(ore(Items.GOLD_NUGGET, 70), ore(Items.QUARTZ, 30));
    private static final List<Ore> BLACKSTONE_DROPS = List.of(
            ore(Items.GOLD_NUGGET, 60), ore(Items.QUARTZ, 37), ore(Items.ANCIENT_DEBRIS, 3));

    private static OrixItem item() { return ModItems.ORIX.get(); }

    private static TagKey<Block> blockTag(String id) {
        return TagKey.create(Registries.BLOCK, Identifier.parse(id));
    }
    private static final TagKey<Block> ORES = blockTag("c:ores");

    /** Minerios que o bloco pode gerar (null se o bloco nao conta). */
    static List<Ore> blockDrops(Block block) {
        if (block == Blocks.STONE) return STONE_DROPS;
        if (block == Blocks.DEEPSLATE) return DEEPSLATE_DROPS;
        if (block == Blocks.NETHERRACK) return NETHERRACK_DROPS;
        if (block == Blocks.BLACKSTONE) return BLACKSTONE_DROPS;
        return null;
    }

    /** Chance de Minerar por bloco (0 se o bloco nao conta). Ardosia > pedra negra > pedra > netherrack. */
    static double blockChance(Block block, int level) {
        if (block == Blocks.STONE) return 0.015 + level * 0.001;
        if (block == Blocks.DEEPSLATE) return 0.05 + level * 0.002;
        if (block == Blocks.NETHERRACK) return 0.01 + level * 0.0005;
        if (block == Blocks.BLACKSTONE) return 0.03 + level * 0.0015;
        return 0;
    }

    static <T> T pick(List<T> options, java.util.function.ToIntFunction<T> weight, RandomSource random) {
        int total = 0;
        for (T option : options) total += weight.applyAsInt(option);
        if (total <= 0) return null;
        int roll = random.nextInt(total);
        for (T option : options) {
            roll -= weight.applyAsInt(option);
            if (roll < 0) return option;
        }
        return null;
    }

    // ---------- Nv 1 — Minerar (passiva) + XP tematica ----------

    private static boolean bulk;

    @SubscribeEvent(priority = EventPriority.LOW)
    public static void blockBroken(BreakBlockEvent event) {
        if (event.isCanceled() || !(event.getPlayer() instanceof ServerPlayer player)) return;
        if (!(player.getMainHandItem().getItem() instanceof OrixItem orix)) return;
        BlockState state = event.getState();
        ServerLevel level = (ServerLevel) player.level();
        if (state.is(ORES) && !bulk) orix.addMasteryXp(player, 1);
        if (!orix.isUnlocked(player, 0)) return;
        List<Ore> drops = blockDrops(state.getBlock());
        if (drops == null) return;
        boolean guaranteed = extracting(player);
        if (!guaranteed && level.getRandom().nextDouble() >= blockChance(state.getBlock(), orix.masteryLevel(player))) return;
        Ore drop = pick(drops, Ore::weight, level.getRandom());
        if (drop != null) Block.popResource(level, event.getPos(), new ItemStack(drop.item()));
    }

    /** Golpe direto em mob hostil: dropa um minerio e soma o dano dele ao da picareta. */
    @SubscribeEvent
    public static void mobHit(LivingIncomingDamageEvent event) {
        DamageSource source = event.getSource();
        if (!(source.getEntity() instanceof ServerPlayer player) || source.getDirectEntity() != player) return;
        if (!(player.getMainHandItem().getItem() instanceof OrixItem orix) || !orix.isUnlocked(player, 0)) return;
        LivingEntity target = event.getEntity();
        if (!(target instanceof Enemy) || !(target.level() instanceof ServerLevel level)) return;
        if (!extracting(player) && level.getRandom().nextDouble() >= HIT_CHANCE) return;
        Ore ore = pick(HIT_ORES, Ore::weight, level.getRandom());
        if (ore == null) return;
        event.setAmount(event.getAmount() + ore.damage());
        target.spawnAtLocation(level, new ItemStack(ore.item()));
        level.sendParticles(ParticleTypes.CRIT, target.getX(), target.getY(0.5), target.getZ(), 6, 0.3, 0.3, 0.3, 0.1);
    }

    // ---------- Nv 5 — Extracao ----------

    private static final Map<UUID, Long> EXTRACTION = new HashMap<>();

    static boolean extracting(ServerPlayer player) {
        Long until = EXTRACTION.get(player.getUUID());
        if (until == null) return false;
        if (player.level().getGameTime() < until) return true;
        EXTRACTION.remove(player.getUUID());
        return false;
    }

    public static boolean extraction(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        ServerLevel level = (ServerLevel) player.level();
        EXTRACTION.put(player.getUUID(), level.getGameTime() + EXTRACTION_TICKS);
        level.playSound(null, player.blockPosition(), SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 1.0f, 0.8f);
        level.sendParticles(ParticleTypes.WAX_ON, player.getX(), player.getY() + 1, player.getZ(), 30, 0.5, 0.7, 0.5, 0.1);
        RelicUtil.say(player, Component.translatable("relic.nexus.orix.extracao_ativa", EXTRACTION_TICKS / 20));
        return true;
    }

    // ---------- Nv 10 — Sonar ----------

    private static int colorFor(BlockState state) {
        for (var entry : ConfigLists.pairs(Config.ORIX_SONAR_COLORS.get()).entrySet()) {
            Identifier id = Identifier.tryParse(entry.getKey());
            if (id == null || !state.is(TagKey.create(Registries.BLOCK, id))) continue;
            try { return Integer.parseInt(entry.getValue().replace("#", ""), 16); } catch (NumberFormatException ignored) {}
        }
        return 0xFFFFFF;
    }

    public static boolean sonar(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        ServerLevel level = (ServerLevel) player.level();
        int half = 5 + context.affinity() / 200;
        int ticks = Math.min(400, 200 + item().masteryLevel(player) * 5 + context.resonance() / 10);
        BlockPos center = player.blockPosition();
        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-half, -half, -half), center.offset(half, half, half))) {
            if (level.getBlockState(pos).is(ORES)) found.add(pos.immutable());
        }
        found.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
        Map<BlockPos, Integer> outlines = new LinkedHashMap<>();
        for (BlockPos pos : found.subList(0, Math.min(400, found.size()))) outlines.put(pos, colorFor(level.getBlockState(pos)));
        PrivateVisuals.outlineBlocks(player, outlines, ticks);
        level.playSound(null, center, SoundEvents.AMETHYST_BLOCK_RESONATE, SoundSource.PLAYERS, 1.5f, 0.6f);
        for (int i = 0; i < 48; i++) {
            double angle = Math.PI * 2 * i / 48;
            level.sendParticles(ParticleTypes.SONIC_BOOM, player.getX() + Math.cos(angle) * 2, player.getY() + 1,
                    player.getZ() + Math.sin(angle) * 2, 0, Math.cos(angle), 0, Math.sin(angle), 0.3);
        }
        RelicUtil.say(player, found.isEmpty() ? Component.translatable("relic.nexus.orix.sonar_nenhum") : Component.translatable("relic.nexus.orix.sonar_minerios", found.size()));
        return true;
    }

    // ---------- Nv 15 — Mineradinha Off ----------

    /** Quebra os minerios em volta mandando os drops para o inventario; retorna quantos quebrou. */
    private static int mineOres(ServerPlayer player, ItemStack tool, BlockPos center) {
        int count = 0;
        bulk = true;
        try {
            for (BlockPos pos : BlockPos.betweenClosed(center.offset(-AREA_HALF, -AREA_HALF, -AREA_HALF), center.offset(AREA_HALF - 1, AREA_HALF - 1, AREA_HALF - 1))) {
                if (!player.level().getBlockState(pos).is(ORES)) continue;
                if (RelicUtil.breakBlock(player, pos.immutable(), tool, drop -> RelicUtil.giveOrDrop(player, drop))) count++;
            }
        } finally {
            bulk = false;
        }
        return count;
    }

    public static boolean miningOff(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        int count = mineOres(player, stack, player.blockPosition());
        if (count == 0) {
            RelicUtil.say(player, Component.translatable("relic.nexus.orix.nenhum_minerio_por_perto"));
            return false;
        }
        item().addMasteryXp(player, Math.max(1, count / 5));
        player.level().playSound(null, player.blockPosition(), SoundEvents.ITEM_PICKUP, SoundSource.PLAYERS, 1.0f, 0.8f);
        RelicUtil.say(player, Component.translatable("relic.nexus.orix.mineradinha_off_minerios", count));
        return true;
    }

    // ---------- Nv 20 — All In ----------

    private static final Map<Item, Block[]> ALL_IN_BLOCKS = Map.ofEntries(
            // {pedra, ardosia, nether}
            Map.entry(Items.COAL, new Block[]{Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE, Blocks.COAL_ORE}),
            Map.entry(Items.RAW_COPPER, new Block[]{Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE, Blocks.COPPER_ORE}),
            Map.entry(Items.RAW_IRON, new Block[]{Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE, Blocks.IRON_ORE}),
            Map.entry(Items.RAW_GOLD, new Block[]{Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE, Blocks.NETHER_GOLD_ORE}),
            Map.entry(Items.REDSTONE, new Block[]{Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE, Blocks.REDSTONE_ORE}),
            Map.entry(Items.LAPIS_LAZULI, new Block[]{Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE, Blocks.LAPIS_ORE}),
            Map.entry(Items.DIAMOND, new Block[]{Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.DIAMOND_ORE}),
            Map.entry(Items.EMERALD, new Block[]{Blocks.EMERALD_ORE, Blocks.DEEPSLATE_EMERALD_ORE, Blocks.EMERALD_ORE}),
            Map.entry(Items.QUARTZ, new Block[]{Blocks.NETHER_QUARTZ_ORE, Blocks.NETHER_QUARTZ_ORE, Blocks.NETHER_QUARTZ_ORE}),
            Map.entry(Items.NETHERITE_SCRAP, new Block[]{Blocks.ANCIENT_DEBRIS, Blocks.ANCIENT_DEBRIS, Blocks.ANCIENT_DEBRIS}),
            Map.entry(Items.ANCIENT_DEBRIS, new Block[]{Blocks.ANCIENT_DEBRIS, Blocks.ANCIENT_DEBRIS, Blocks.ANCIENT_DEBRIS}));

    private record Converted(BlockState original, BlockState placed) {}
    private static final class Session {
        final ServerLevel level; final long until; final Map<BlockPos, Converted> blocks = new HashMap<>();
        Session(ServerLevel level, long until) { this.level = level; this.until = until; }
    }
    private static final List<Session> SESSIONS = new ArrayList<>();

    public static boolean canAllIn(ServerPlayer player, ItemStack stack) {
        return RelicUtil.count(player, s -> ALL_IN_BLOCKS.containsKey(s.getItem())) >= ALL_IN_MIN_ITEMS;
    }

    private static boolean natural(BlockState state) {
        return state.is(BlockTags.STONE_ORE_REPLACEABLES) || state.is(BlockTags.DEEPSLATE_ORE_REPLACEABLES)
                || state.is(BlockTags.BASE_STONE_NETHER);
    }

    public static boolean allIn(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        ServerLevel level = (ServerLevel) player.level();
        BlockPos center = player.blockPosition();
        int mined = mineOres(player, stack, center);
        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-AREA_HALF, -AREA_HALF, -AREA_HALF), center.offset(AREA_HALF - 1, AREA_HALF - 1, AREA_HALF - 1))) {
            BlockState state = level.getBlockState(pos);
            if (natural(state) && !state.hasBlockEntity() && level.mayInteract(player, pos)) candidates.add(pos.immutable());
        }
        Collections.shuffle(candidates, new Random(level.getRandom().nextLong()));
        Session session = new Session(level, level.getGameTime() + ALL_IN_TICKS);
        int index = 0;
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize() && index < candidates.size(); slot++) {
            ItemStack item = inventory.getItem(slot);
            Block[] blocks = ALL_IN_BLOCKS.get(item.getItem());
            if (blocks == null) continue;
            while (!item.isEmpty() && index < candidates.size()) {
                BlockPos pos = candidates.get(index++);
                BlockState original = level.getBlockState(pos);
                int variant = original.is(BlockTags.BASE_STONE_NETHER) ? 2 : original.is(BlockTags.DEEPSLATE_ORE_REPLACEABLES) ? 1 : 0;
                BlockState placed = blocks[variant].defaultBlockState();
                level.setBlock(pos, placed, 3);
                session.blocks.put(pos, new Converted(original, placed));
                item.shrink(1);
            }
        }
        SESSIONS.add(session);
        player.addEffect(new MobEffectInstance(MobEffects.HASTE, ALL_IN_TICKS, 1));
        player.addEffect(new MobEffectInstance(MobEffects.SPEED, ALL_IN_TICKS, 1));
        long until = level.getGameTime() + ALL_IN_TICKS;
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.putLong(FORTUNE_TAG, until));
        level.playSound(null, center, SoundEvents.BEACON_POWER_SELECT, SoundSource.PLAYERS, 1.0f, 1.5f);
        RelicUtil.say(player, Component.translatable("relic.nexus.orix.all_in_minerios_espalhados", session.blocks.size(), (mined > 0 ? Component.translatable("relic.nexus.orix.minerados", mined) : Component.empty())));
        return true;
    }

    private static void revert(Session session) {
        session.blocks.forEach((pos, c) -> {
            if (session.level.getBlockState(pos) == c.placed()) session.level.setBlock(pos, c.original(), 3);
        });
    }

    @SubscribeEvent
    public static void levelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Iterator<Session> it = SESSIONS.iterator();
        while (it.hasNext()) {
            Session session = it.next();
            if (session.level == level && level.getGameTime() >= session.until) {
                revert(session);
                it.remove();
            }
        }
    }

    /** Antes de salvar o mundo, tudo volta ao original. */
    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) {
        SESSIONS.forEach(OrixEffects::revert);
        SESSIONS.clear();
        EXTRACTION.clear();
    }

    /** Fortuna temporaria do All In. */
    @SubscribeEvent
    public static void fortune(GetEnchantmentLevelEvent event) {
        if (!(event.getStack() instanceof ItemStack stack) || !(stack.getItem() instanceof OrixItem)) return;
        long until = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().getLongOr(FORTUNE_TAG, 0L);
        var server = ServerLifecycleHooks.getCurrentServer();
        if (until <= 0 || server == null || server.overworld().getGameTime() >= until) return;
        if (!event.isTargetting(Enchantments.FORTUNE)) return;
        event.getHolder(Enchantments.FORTUNE).ifPresent(holder -> {
            var enchantments = event.getEnchantments();
            enchantments.set(holder, enchantments.getLevel(holder) + ALL_IN_FORTUNE);
        });
    }
}
