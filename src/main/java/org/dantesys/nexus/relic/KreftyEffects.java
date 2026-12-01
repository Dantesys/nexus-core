package org.dantesys.nexus.relic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Clearable;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.dantesys.nexus.Config;
import org.dantesys.nexus.Nexus;
import org.dantesys.nexus.data.ModAttachmentType;
import org.dantesys.nexus.items.ModItems;
import org.dantesys.nexus.items.PlantaItem;
import org.dantesys.nexus.magic.MagicStatus;
import org.dantesys.nexus.network.KreftyHologramPayload;

import java.util.*;
import java.util.function.Consumer;

/** Efeitos da Krefty no servidor: colocar blocos com mana, carregar blocos, a Paleta e a Construcao Instantanea. */
@EventBusSubscriber(modid = Nexus.MODID)
public final class KreftyEffects {
    private KreftyEffects() {}

    private static final DustParticleOptions MANA = new DustParticleOptions(0x8000FF, 1.0f);
    private static final DustParticleOptions MANA_SMALL = new DustParticleOptions(0xB060FF, 0.6f);
    private static final DustParticleOptions HOLO = new DustParticleOptions(0x7FD8FF, 0.8f);
    private static final DustParticleOptions RED = new DustParticleOptions(0xFF2020, 0.9f);
    /** No item (sincronizado): nome do bloco carregado e familia da Paleta. */
    private static final String CARRY_NAME = "KreftyCargaNome", PALETTE = "KreftyPaleta";
    /** No jogador (so servidor): estado e dados do bloco carregado. */
    private static final String CARRY = "NexusKreftyCarga", CARRY_STATE = "Estado", CARRY_DATA = "Dados";

    private record Pending(ResourceKey<Level> dim, BlockPos first) {}
    private record Placement(BlockPos pos, BlockState state) {}
    private static final class Job {
        final UUID owner; final ServerLevel level; final Deque<Placement> queue; final int perTick, total;
        final AABB box; int ticks;
        Job(UUID owner, ServerLevel level, List<Placement> placements, AABB box) {
            this.owner = owner; this.level = level; this.queue = new ArrayDeque<>(placements); this.box = box;
            this.total = placements.size();
            this.perTick = Math.max(1, (int) Math.ceil(placements.size() / (double) KreftyRules.BUILD_TICKS));
        }
    }
    /** Pedido da passiva de colocar (bloco da outra mao ou da Paleta). */
    private record PlaceRequest(int cost, BlockItem item, BlockPlaceContext context, BlockPos pos, Direction face) {}
    private record CarryRequest(BlockPos pos, BlockState state, int cost) {}

    private static final Map<UUID, Pending> PENDING = new HashMap<>();
    private static final List<Job> JOBS = new ArrayList<>();
    /** Ultimo holograma enviado a cada jogador ("" = nenhum). */
    private static final Map<UUID, String> HOLOGRAM_SENT = new HashMap<>();
    private static PlaceRequest request;
    private static CarryRequest carryRequest;

    private static KreftyItem item() { return ModItems.KREFTY.get(); }
    private static void say(ServerPlayer player, Component text) { player.sendSystemMessage(text, true); }

    private static BlockHitResult target(Player player, double distance) {
        HitResult hit = player.pick(distance, 0.0F, false);
        return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK ? block : null;
    }

    // ---------- Custos e usos livres (chamados pela KreftyItem) ----------

    static int manaCost(ServerPlayer player, ItemStack stack, int slot, int base) {
        return switch (slot) {
            case KreftyItem.SLOT_COPY_BLOCKS, KreftyItem.SLOT_PALETTE -> request == null ? base : request.cost();
            case KreftyItem.SLOT_CARRY -> carryRequest == null ? base : carryRequest.cost();
            case KreftyItem.SLOT_INSTANT -> buildCost(player);
            default -> base;
        };
    }

    static boolean isFreeUse(ServerPlayer player, int slot) {
        return slot == KreftyItem.SLOT_INSTANT && !holdsBlueprint(player);
    }

    private static int mastery(ServerPlayer player) { return item().masteryLevel(player); }

    private static int scaledCost(MagicStatus magic, int cost) {
        int resonance = Math.clamp(magic.getRessonancia(), 0, MagicStatus.MAX_STATUS);
        return (int) Math.ceil(cost * (1.0D - 0.5D * resonance / MagicStatus.MAX_STATUS));
    }

    /** Bloco permitido para este jogador? Envia o motivo quando nao. */
    private static boolean allowed(ServerPlayer player, BlockState state, BlockPos pos, boolean feedback) {
        if (KreftyRules.isBlocked(state, player.level(), pos)) {
            if (feedback) say(player, Component.translatable("relic.nexus.krefty.esse_bloco_nao_pode_ser"));
            return false;
        }
        int min = KreftyRules.rule(state).minLevel();
        if (mastery(player) < min) {
            if (feedback) say(player, Component.translatable("relic.nexus.krefty.bloco_liberado_na_maestria", min));
            return false;
        }
        return true;
    }

    // ---------- Paleta ----------

    private static DyeColor dye(Player player) {
        ItemStack off = player.getOffhandItem();
        return off.isEmpty() || off.getItem() instanceof BlockItem ? null : off.get(DataComponents.DYE);
    }

    private static int paletteFamily(ItemStack krefty) {
        return Math.floorMod(krefty.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().getIntOr(PALETTE, 0),
                KreftyRules.PALETTE_FAMILIES.length);
    }

    /** Bloco da Paleta para o corante da outra mao. Sem a Paleta Completa, sempre concreto. */
    private static Block paletteBlock(Player player, ItemStack krefty, boolean full) {
        DyeColor color = dye(player);
        return color == null ? null : KreftyRules.paletteBlock(color, full ? paletteFamily(krefty) : 0);
    }

    /** Nome do bloco da Paleta para o HUD do cliente ("" sem corante). */
    static String clientPaletteName(ItemStack krefty) {
        Player player = RelicItem.CLIENT_PLAYER.get();
        if (player == null || player.getMainHandItem() != krefty) return "";
        Block block = paletteBlock(player, krefty, true);
        return block == null ? "" : block.getDescriptionId();
    }

    /** Nv 15 — Paleta Completa: Shift + scroll alterna a familia de blocos coloridos. */
    public static void cyclePalette(ServerPlayer player, boolean next) {
        ItemStack main = player.getMainHandItem();
        if (!(main.getItem() instanceof KreftyItem krefty) || dye(player) == null) return;
        if (!krefty.isUnlocked(player, KreftyItem.SLOT_FULL_PALETTE)) {
            say(player, Component.translatable("message.nexus.relic.liberada_na_maestria", RelicSkill.requiredLevel(KreftyItem.SLOT_FULL_PALETTE)));
            return;
        }
        int family = Math.floorMod(paletteFamily(main) + (next ? 1 : -1), KreftyRules.PALETTE_FAMILIES.length);
        CustomData.update(DataComponents.CUSTOM_DATA, main, tag -> tag.putInt(PALETTE, family));
        Block block = paletteBlock(player, main, true);
        if (block != null) say(player, Component.translatable("relic.nexus.krefty.paleta_bloco").append(Component.translatable(block.getDescriptionId())));
        player.level().playSound(null, player.blockPosition(), SoundEvents.DYE_USE, SoundSource.PLAYERS, 0.5f, 1.4f);
        krefty.refreshModelData(player, main);
    }

    // ---------- HUD ----------

    /** Estado usado para custo e HUD: bloco da outra mao, senao o da Paleta. */
    private static BlockState currentBlock(ServerPlayer player, ItemStack krefty) {
        if (player.getOffhandItem().getItem() instanceof BlockItem blockItem) return blockItem.getBlock().defaultBlockState();
        if (!item().isUnlocked(player, KreftyItem.SLOT_PALETTE)) return null;
        Block block = paletteBlock(player, krefty, item().isUnlocked(player, KreftyItem.SLOT_FULL_PALETTE));
        return block == null ? null : block.defaultBlockState();
    }

    /** Quantos blocos a mana atual permite colocar (-1 sem bloco). */
    static int affordableBlocks(ServerPlayer player, ItemStack stack) {
        BlockState state = currentBlock(player, stack);
        if (state == null || state.isAir()) return -1;
        if (mastery(player) < KreftyRules.rule(state).minLevel()) return 0;
        MagicStatus magic = player.getData(ModAttachmentType.MAGIC_STATS);
        int cost = scaledCost(magic, KreftyRules.rule(state).cost());
        return cost <= 0 ? 9999 : Math.min(9999, magic.getMana() / cost);
    }

    // ---------- Clique direito: colocar, carregar ----------

    @SubscribeEvent
    public static void rightClick(PlayerInteractEvent.RightClickBlock event) {
        Player player = event.getEntity();
        ItemStack main = player.getMainHandItem();
        if (event.getHand() != InteractionHand.MAIN_HAND || !(main.getItem() instanceof KreftyItem krefty)) return;
        Level level = player.level();
        BlockPos clicked = event.getPos();
        BlockHitResult hit = event.getHitVec();
        ItemStack off = player.getOffhandItem();
        BlockItem blockItem = off.getItem() instanceof BlockItem bi ? bi : null;
        boolean carrying = player instanceof ServerPlayer sp ? isCarrying(sp) : !carriedName(main).isEmpty();

        if (carrying) {
            cancel(event);
            if (player instanceof ServerPlayer sp) placeCarried(sp, main, clicked, hit);
            return;
        }
        // Agachado, sem bloco nem corante na outra mao: Carregar (no lugar de fazer caminho).
        if (player.isShiftKeyDown() && blockItem == null && dye(player) == null) {
            cancel(event);
            if (player instanceof ServerPlayer sp) pickUp(sp, krefty, main, clicked);
            return;
        }
        if (blockItem == null && dye(player) == null) return; // pa comum: caminho de terra
        // Sem Shift, blocos com interface (bau, fornalha) continuam abrindo normalmente.
        if (!player.isShiftKeyDown() && level.getBlockState(clicked).getMenuProvider(level, clicked) != null) return;
        cancel(event);
        if (!(player instanceof ServerPlayer sp)) return;

        int slot;
        if (blockItem == null) {
            slot = KreftyItem.SLOT_PALETTE;
            if (!krefty.isUnlocked(sp, slot)) {
                say(sp, Component.translatable("message.nexus.relic.liberada_na_maestria", RelicSkill.requiredLevel(slot)));
                return;
            }
            Block block = paletteBlock(sp, main, krefty.isUnlocked(sp, KreftyItem.SLOT_FULL_PALETTE));
            if (block == null || !(block.asItem() instanceof BlockItem paletteItem)) return;
            blockItem = paletteItem;
        } else {
            slot = KreftyItem.SLOT_COPY_BLOCKS;
            if (!krefty.isUnlocked(sp, slot)) return;
        }
        // Item novo, sem componentes: blocos com inventario saem vazios.
        BlockPlaceContext context = new BlockPlaceContext(sp, InteractionHand.OFF_HAND, new ItemStack(blockItem), hit);
        BlockPlaceContext updated = blockItem.updatePlacementContext(context);
        if (updated == null) return;
        BlockState rule = blockItem.getBlock().defaultBlockState();
        if (!allowed(sp, rule, updated.getClickedPos(), true)) return;
        PlaceRequest placeRequest = new PlaceRequest(KreftyRules.rule(rule).cost(), blockItem, context, updated.getClickedPos(), hit.getDirection());
        MagicStatus magic = sp.getData(ModAttachmentType.MAGIC_STATS);
        request = placeRequest;
        try {
            if (!krefty.triggerPassive(sp, main, slot) && magic.isCreated()
                    && magic.getMana() < scaledCost(magic, placeRequest.cost())) say(sp, Component.translatable("relic.nexus.krefty.mana_insuficiente"));
        } finally {
            request = null;
        }
        krefty.refreshModelData(sp, main);
    }

    private static void cancel(PlayerInteractEvent.RightClickBlock event) {
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);
    }

    /** Nv 1 e 10 — Copia de Blocos e Paleta: executada pela passiva depois de pagar a mana. */
    public static boolean placePassive(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        PlaceRequest r = request;
        if (r == null) return false;
        ServerLevel level = (ServerLevel) player.level();
        BlockPos pos = r.pos();
        if (!player.mayBuild() || !level.mayInteract(player, pos)) return false;
        BlockSnapshot snapshot = BlockSnapshot.create(level.dimension(), level, pos);
        if (!r.item().place(r.context()).consumesAction()) return false;
        // Protecao de terreno: o evento normal de colocar bloco pode desfazer.
        if (EventHooks.onBlockPlace(player, snapshot, r.face())) {
            snapshot.restore();
            return false;
        }
        level.sendParticles(MANA_SMALL, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 4, 0.3, 0.3, 0.3, 0);
        item().addMasteryXp(player, KreftyRules.XP_PER_BLOCK);
        return true;
    }

    // ---------- Nv 5 — Carregar ----------

    public static String carriedName(ItemStack stack) {
        return stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().getStringOr(CARRY_NAME, "");
    }

    private static boolean isCarrying(ServerPlayer player) {
        return player.getPersistentData().contains(CARRY);
    }

    private static void setCarriedName(ItemStack krefty, String name) {
        if (!(krefty.getItem() instanceof KreftyItem)) return;
        if (name.equals(carriedName(krefty))) return;
        CustomData.update(DataComponents.CUSTOM_DATA, krefty, tag -> {
            if (name.isEmpty()) tag.remove(CARRY_NAME);
            else tag.putString(CARRY_NAME, name);
        });
    }

    private static void pickUp(ServerPlayer player, KreftyItem krefty, ItemStack main, BlockPos pos) {
        if (!krefty.isUnlocked(player, KreftyItem.SLOT_CARRY)) {
            say(player, Component.translatable("message.nexus.relic.liberada_na_maestria", RelicSkill.requiredLevel(KreftyItem.SLOT_CARRY)));
            return;
        }
        ServerLevel level = (ServerLevel) player.level();
        BlockState state = level.getBlockState(pos);
        if (KreftyRules.isBlocked(state, level, pos) || state.getBlock() instanceof LiquidBlock) {
            say(player, Component.translatable("relic.nexus.krefty.nao_pode_carregar"));
            return;
        }
        if (KreftyRules.isMultiPart(state)) {
            say(player, Component.translatable("relic.nexus.krefty.blocos_de_duas_partes_so"));
            return;
        }
        if (!player.mayBuild() || !level.mayInteract(player, pos)) return;
        // Protecao de terreno: pegar o bloco conta como quebrar.
        if (CommonHooks.fireBlockBreak(level, player.gameMode.getGameModeForPlayer(), player, pos, state).isCanceled()) return;
        MagicStatus magic = player.getData(ModAttachmentType.MAGIC_STATS);
        carryRequest = new CarryRequest(pos, state, KreftyRules.rule(state).cost());
        try {
            if (!krefty.triggerPassive(player, main, KreftyItem.SLOT_CARRY) && magic.isCreated()
                    && magic.getMana() < scaledCost(magic, carryRequest.cost())) say(player, Component.translatable("relic.nexus.krefty.mana_insuficiente"));
        } finally {
            carryRequest = null;
        }
        krefty.refreshModelData(player, main);
    }

    /** Executada pela passiva Carregar depois de pagar a mana: tira o bloco do mundo com o conteudo. */
    public static boolean pickUpPassive(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        CarryRequest r = carryRequest;
        if (r == null || isCarrying(player)) return false;
        ServerLevel level = (ServerLevel) player.level();
        BlockPos pos = r.pos();
        BlockState state = level.getBlockState(pos);
        if (state != r.state()) return false;
        CompoundTag carry = new CompoundTag();
        BlockState stored = state.hasProperty(BlockStateProperties.WATERLOGGED) ? state.setValue(BlockStateProperties.WATERLOGGED, false) : state;
        carry.put(CARRY_STATE, NbtUtils.writeBlockState(stored));
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null) {
            carry.put(CARRY_DATA, blockEntity.saveCustomOnly(level.registryAccess()));
            // O conteudo vai junto com o bloco: nada pode cair no chao.
            if (blockEntity instanceof Clearable clearable) clearable.clearContent();
        }
        level.setBlock(pos, state.getFluidState().createLegacyBlock(),
                Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        player.getPersistentData().put(CARRY, carry);
        setCarriedName(stack, stored.getBlock().getDescriptionId());
        var sound = state.getSoundType();
        level.playSound(null, pos, sound.getBreakSound(), SoundSource.BLOCKS, (sound.getVolume() + 1) / 2, sound.getPitch() * 0.9f);
        level.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, state), pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
                16, 0.3, 0.3, 0.3, 0.05);
        level.sendParticles(MANA, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 8, 0.35, 0.35, 0.35, 0);
        return true;
    }

    private static BlockState readCarried(ServerPlayer player) {
        CompoundTag carry = player.getPersistentData().getCompoundOrEmpty(CARRY);
        if (carry.isEmpty()) return null;
        BlockState state = NbtUtils.readBlockState(player.level().registryAccess().lookupOrThrow(Registries.BLOCK),
                carry.getCompoundOrEmpty(CARRY_STATE));
        return state.isAir() ? null : state;
    }

    /** Vira o bloco carregado para o jogador (frente para ele), como ao colocar um bloco comum. */
    private static BlockState orient(BlockState state, Direction facing) {
        if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) return state.setValue(BlockStateProperties.HORIZONTAL_FACING, facing);
        if (state.hasProperty(BlockStateProperties.FACING)) return state.setValue(BlockStateProperties.FACING, facing);
        return state;
    }

    private static void placeCarried(ServerPlayer player, ItemStack krefty, BlockPos clicked, BlockHitResult hit) {
        BlockState carried = readCarried(player);
        if (carried == null) {
            player.getPersistentData().remove(CARRY);
            setCarriedName(krefty, "");
            return;
        }
        ServerLevel level = (ServerLevel) player.level();
        BlockPos pos = level.getBlockState(clicked).canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
        BlockState state = orient(carried, player.getDirection().getOpposite());
        if (!putCarried(player, level, pos, state, hit.getDirection(), true)) {
            say(player, Component.translatable("relic.nexus.krefty.nao_cabe_aqui"));
            return;
        }
        player.getPersistentData().remove(CARRY);
        setCarriedName(krefty, "");
        item().addMasteryXp(player, KreftyRules.XP_PER_BLOCK);
        item().refreshModelData(player, krefty);
    }

    /** Coloca o bloco carregado e devolve o conteudo. Retorna false se nao coube ou foi barrado. */
    private static boolean putCarried(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state, Direction face, boolean checkPlayer) {
        BlockState current = level.getBlockState(pos);
        if (!current.canBeReplaced()) return false;
        if (checkPlayer && (!player.mayBuild() || !level.mayInteract(player, pos))) return false;
        if (state.hasProperty(BlockStateProperties.WATERLOGGED))
            state = state.setValue(BlockStateProperties.WATERLOGGED, level.getFluidState(pos).is(Fluids.WATER));
        if (!state.canSurvive(level, pos)) return false;
        if (checkPlayer && !level.isUnobstructed(state, pos, CollisionContext.of(player))) return false;
        BlockSnapshot snapshot = BlockSnapshot.create(level.dimension(), level, pos);
        if (!level.setBlock(pos, state, Block.UPDATE_ALL)) return false;
        // O evento vem antes do conteudo voltar: se for barrado, nada se perde nem duplica.
        if (checkPlayer && EventHooks.onBlockPlace(player, snapshot, face)) {
            snapshot.restore();
            return false;
        }
        CompoundTag data = player.getPersistentData().getCompoundOrEmpty(CARRY).getCompoundOrEmpty(CARRY_DATA);
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null && !data.isEmpty()) {
            blockEntity.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), data));
            blockEntity.setChanged();
            level.sendBlockUpdated(pos, state, state, Block.UPDATE_ALL);
        }
        var sound = state.getSoundType();
        level.playSound(null, pos, sound.getPlaceSound(), SoundSource.BLOCKS, (sound.getVolume() + 1) / 2, sound.getPitch() * 0.8f);
        level.sendParticles(MANA_SMALL, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 8, 0.35, 0.35, 0.35, 0);
        return true;
    }

    /** Morreu carregando: o bloco fica no lugar livre mais proximo (com o conteudo). */
    @SubscribeEvent
    public static void death(LivingDeathEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !isCarrying(player)) return;
        BlockState state = readCarried(player);
        ServerLevel level = (ServerLevel) player.level();
        boolean placed = false;
        if (state != null) {
            BlockPos center = player.blockPosition();
            List<BlockPos> spots = new ArrayList<>();
            for (BlockPos pos : BlockPos.betweenClosed(center.offset(-3, -2, -3), center.offset(3, 3, 3))) spots.add(pos.immutable());
            spots.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
            for (BlockPos pos : spots) {
                if (level.isInWorldBounds(pos) && putCarried(player, level, pos, state, Direction.UP, false)) {
                    placed = true;
                    break;
                }
            }
            if (!placed) level.addFreshEntity(new ItemEntity(level, player.getX(), player.getY(), player.getZ(), new ItemStack(state.getBlock())));
        }
        player.getPersistentData().remove(CARRY);
        setCarriedName(item().findIn(player), "");
    }

    // ---------- Marcacao de dois pontos (planta) ----------

    /** Retorna os dois pontos quando a marcacao termina; null enquanto marca o primeiro ou cancela. */
    private static BlockPos[] markPoints(ServerPlayer player, int maxSide) {
        UUID id = player.getUUID();
        if (player.isShiftKeyDown()) {
            if (PENDING.remove(id) != null) say(player, Component.translatable("relic.nexus.krefty.marcacao_cancelada"));
            return null;
        }
        BlockHitResult hit = target(player, KreftyRules.MAX_TARGET_DISTANCE);
        if (hit == null) {
            say(player, Component.translatable("relic.nexus.krefty.mire_em_um_bloco_ate", KreftyRules.MAX_TARGET_DISTANCE));
            return null;
        }
        Pending pending = PENDING.get(id);
        if (pending == null || pending.dim() != player.level().dimension()) {
            PENDING.put(id, new Pending(player.level().dimension(), hit.getBlockPos()));
            say(player, Component.translatable("relic.nexus.krefty.ponto_1_marcado_mire_no"));
            return null;
        }
        BlockPos first = pending.first(), second = hit.getBlockPos();
        if (!KreftyRules.fits(first, second, maxSide)) {
            say(player, Component.translatable("relic.nexus.krefty.area_grande_demais_max_blocos", maxSide));
            return null;
        }
        PENDING.remove(id);
        return new BlockPos[]{first, second};
    }

    /** Pontos nas 12 arestas da caixa, a cada step blocos. */
    private static void edges(AABB box, double step, Consumer<Vec3> out) {
        double[] xs = {box.minX, box.maxX}, ys = {box.minY, box.maxY}, zs = {box.minZ, box.maxZ};
        for (double y : ys) for (double z : zs) for (double x = box.minX; x <= box.maxX; x += step) out.accept(new Vec3(x, y, z));
        for (double x : xs) for (double z : zs) for (double y = box.minY; y <= box.maxY; y += step) out.accept(new Vec3(x, y, z));
        for (double x : xs) for (double y : ys) for (double z = box.minZ; z <= box.maxZ; z += step) out.accept(new Vec3(x, y, z));
    }

    private static void show(ServerPlayer player, ParticleOptions particle, Vec3 p) {
        ((ServerLevel) player.level()).sendParticles(player, particle, true, true, p.x, p.y, p.z, 1, 0, 0, 0, 0);
    }

    // ---------- Nv 20 — Construcao Instantanea ----------

    private static boolean holdsBlueprint(ServerPlayer player) {
        return player.getOffhandItem().getItem() instanceof PlantaItem;
    }

    private static Blueprint blueprint(ServerPlayer player) {
        return Blueprints.get(player.level().getServer()).get(PlantaItem.id(player.getOffhandItem()));
    }

    /** Requisitos so para erguer (copiar e livre): fome e mana cheias. */
    public static boolean canInstantBuild(ServerPlayer player, ItemStack stack) {
        if (!holdsBlueprint(player)) return true;
        MagicStatus magic = player.getData(ModAttachmentType.MAGIC_STATS);
        return magic.getMana() >= magic.getMaxMana() && player.getFoodData().getFoodLevel() >= 20;
    }

    private static BlockPos buildOrigin(ServerPlayer player) {
        BlockHitResult hit = target(player, KreftyRules.MAX_TARGET_DISTANCE);
        if (hit == null) return null;
        BlockPos pos = hit.getBlockPos();
        return player.level().getBlockState(pos).canBeReplaced() ? pos : pos.relative(hit.getDirection());
    }

    private static List<Placement> placements(ServerPlayer player, Blueprint blueprint, BlockPos origin, Rotation rotation, int[] skipped) {
        List<Placement> list = new ArrayList<>();
        int level = mastery(player);
        blueprint.forEach(origin, rotation, (pos, state) -> {
            if (KreftyRules.isBlocked(state, player.level(), pos) || level < KreftyRules.rule(state).minLevel()) skipped[0]++;
            else list.add(new Placement(pos, state));
        });
        return list;
    }

    private static int buildCost(ServerPlayer player) {
        if (!holdsBlueprint(player)) return 0;
        Blueprint blueprint = blueprint(player);
        BlockPos origin = buildOrigin(player);
        if (blueprint == null || origin == null) return 0;
        int cost = 0;
        for (Placement p : placements(player, blueprint, origin, PlantaItem.rotation(player.getOffhandItem()), new int[1])) {
            cost += KreftyRules.rule(p.state()).cost();
        }
        return cost;
    }

    private static AABB bounds(Blueprint blueprint, BlockPos origin, Rotation rotation) {
        BlockPos corner = blueprint.corner(origin, rotation);
        int rx = Blueprint.rotatedX(blueprint.sx(), blueprint.sz(), rotation), rz = Blueprint.rotatedZ(blueprint.sx(), blueprint.sz(), rotation);
        return AABB.encapsulatingFullBlocks(corner, corner.offset(rx - 1, blueprint.sy() - 1, rz - 1));
    }

    /** Celulas da area de destino que nao estao livres (nem ar nem substituiveis). */
    private static int obstructed(Level level, Blueprint blueprint, BlockPos origin, Rotation rotation) {
        BlockPos corner = blueprint.corner(origin, rotation);
        int rx = Blueprint.rotatedX(blueprint.sx(), blueprint.sz(), rotation), rz = Blueprint.rotatedZ(blueprint.sx(), blueprint.sz(), rotation);
        int count = 0;
        for (int y = 0; y < blueprint.sy(); y++) for (int z = 0; z < rz; z++) for (int x = 0; x < rx; x++) {
            BlockState state = level.getBlockState(corner.offset(x, y, z));
            if (!state.isAir() && !state.canBeReplaced()) count++;
        }
        return count;
    }

    public static boolean instantBuild(ServerPlayer player, ItemStack stack, RelicAbilityContext context) {
        return holdsBlueprint(player) ? erect(player) : copyBlueprint(player);
    }

    private static boolean copyBlueprint(ServerPlayer player) {
        BlockPos[] points = markPoints(player, Config.KREFTY_MAX_BLUEPRINT_SIDE.get());
        if (points == null) return false;
        ServerLevel level = (ServerLevel) player.level();
        BlockPos min = new BlockPos(Math.min(points[0].getX(), points[1].getX()), Math.min(points[0].getY(), points[1].getY()),
                Math.min(points[0].getZ(), points[1].getZ()));
        int sx = Math.abs(points[0].getX() - points[1].getX()) + 1;
        int sy = Math.abs(points[0].getY() - points[1].getY()) + 1;
        int sz = Math.abs(points[0].getZ() - points[1].getZ()) + 1;
        List<BlockState> palette = new ArrayList<>();
        Map<BlockState, Integer> index = new HashMap<>();
        int[] data = new int[sx * sy * sz];
        int count = 0, cost = 0;
        for (int z = 0; z < sz; z++) for (int y = 0; y < sy; y++) for (int x = 0; x < sx; x++) {
            BlockPos pos = min.offset(x, y, z);
            BlockState state = level.getBlockState(pos);
            if (state.isAir() || state.getBlock() instanceof LiquidBlock || KreftyRules.isBlocked(state, level, pos)) continue;
            Integer i = index.get(state);
            if (i == null) {
                palette.add(state);
                i = palette.size();
                index.put(state, i);
            }
            data[x + sx * (y + sy * z)] = i;
            count++;
            cost += KreftyRules.rule(state).cost();
        }
        if (count == 0) {
            say(player, Component.translatable("relic.nexus.krefty.a_area_marcada_esta_vazia"));
            return false;
        }
        String id = Blueprints.get(level.getServer()).add(new Blueprint(sx, sy, sz, palette, data));
        ItemStack planta = new ItemStack(ModItems.PLANTA.get());
        PlantaItem.write(planta, id, sx, sy, sz, count, cost);
        if (!player.getInventory().add(planta)) player.spawnAtLocation(level, planta);
        // Varredura: o contorno da area copiada pisca e uma faixa de luz sobe por ela.
        AABB box = AABB.encapsulatingFullBlocks(points[0], points[1]);
        edges(box, 0.5, p -> level.sendParticles(ParticleTypes.END_ROD, p.x, p.y, p.z, 1, 0, 0, 0, 0));
        for (int y = 0; y <= sy; y += Math.max(1, sy / 6)) {
            for (int i = 0; i < 8; i++) {
                double x = box.minX + level.getRandom().nextDouble() * box.getXsize(), zz = box.minZ + level.getRandom().nextDouble() * box.getZsize();
                level.sendParticles(HOLO, x, box.minY + y, zz, 1, 0, 0, 0, 0);
            }
        }
        level.playSound(null, player.blockPosition(), SoundEvents.BOOK_PAGE_TURN, SoundSource.PLAYERS, 1.0f, 1.0f);
        level.playSound(null, BlockPos.containing(box.getCenter()), SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 1.0f, 1.2f);
        say(player, Component.translatable("relic.nexus.krefty.planta_criada_blocos", sx, sy, sz, count));
        return true;
    }

    private static boolean erect(ServerPlayer player) {
        Blueprint blueprint = blueprint(player);
        if (blueprint == null) {
            say(player, Component.translatable("relic.nexus.krefty.planta_invalida"));
            return false;
        }
        BlockPos origin = buildOrigin(player);
        if (origin == null) {
            say(player, Component.translatable("relic.nexus.krefty.mire_onde_a_construcao_vai"));
            return false;
        }
        ServerLevel level = (ServerLevel) player.level();
        Rotation rotation = PlantaItem.rotation(player.getOffhandItem());
        int blocked = obstructed(level, blueprint, origin, rotation);
        if (blocked > 0) {
            say(player, Component.translatable("relic.nexus.krefty.a_area_nao_esta_limpa", blocked));
            return false;
        }
        int[] skipped = new int[1];
        List<Placement> list = placements(player, blueprint, origin, rotation, skipped);
        if (list.isEmpty()) {
            say(player, Component.translatable("relic.nexus.krefty.nenhum_bloco_desta_planta_esta"));
            return false;
        }
        AABB box = bounds(blueprint, origin, rotation);
        Vec3 center = box.getCenter();
        // A construcao sobe em onda: camada por camada, de dentro para fora.
        list.sort(Comparator.<Placement>comparingInt(p -> p.pos().getY())
                .thenComparingDouble(p -> Vec3.atCenterOf(p.pos()).subtract(center).horizontalDistanceSqr()));
        JOBS.add(new Job(player.getUUID(), level, list, box));
        var food = player.getFoodData();
        food.setFoodLevel(Math.max(0, food.getFoodLevel() - KreftyRules.FINAL_HUNGER));
        item().addMasteryXp(player, Math.max(1, list.size() / KreftyRules.BLUEPRINT_BLOCKS_PER_XP));
        startEffects(level, box);
        say(player, Component.translatable("relic.nexus.krefty.construcao_instantanea_blocos", list.size(), (skipped[0] > 0 ? Component.translatable("relic.nexus.krefty.pulados", skipped[0]) : Component.empty())));
        return true;
    }

    /** Circulo de runas na base e o contorno da obra acendendo. */
    private static void startEffects(ServerLevel level, AABB box) {
        Vec3 c = box.getCenter();
        double radius = Math.max(box.getXsize(), box.getZsize()) * 0.75 + 1;
        int points = (int) Math.min(160, radius * 12);
        for (int i = 0; i < points; i++) {
            double a = Math.PI * 2 * i / points;
            double x = c.x + Math.cos(a) * radius, z = c.z + Math.sin(a) * radius;
            level.sendParticles(ParticleTypes.ENCHANT, x, box.minY + 0.1, z, 2, 0, 0.6, 0, 0.4);
            level.sendParticles(MANA, x, box.minY + 0.1, z, 1, 0, 0, 0, 0);
        }
        edges(box, 0.5, p -> level.sendParticles(ParticleTypes.END_ROD, p.x, p.y, p.z, 1, 0, 0, 0, 0));
        BlockPos at = BlockPos.containing(c.x, box.minY, c.z);
        level.playSound(null, at, SoundEvents.BEACON_ACTIVATE, SoundSource.PLAYERS, 1.0f, 1.4f);
        level.playSound(null, at, SoundEvents.ILLUSIONER_CAST_SPELL, SoundSource.PLAYERS, 0.8f, 1.2f);
    }

    /** Estouro final: faiscas subindo do topo e acorde de ametista. */
    private static void finishEffects(ServerLevel level, AABB box) {
        Vec3 c = box.getCenter();
        edges(box, 0.5, p -> level.sendParticles(ParticleTypes.WAX_OFF, p.x, p.y, p.z, 1, 0, 0, 0, 0));
        level.sendParticles(ParticleTypes.END_ROD, c.x, box.maxY + 0.5, c.z, 40, box.getXsize() / 3, 0.3, box.getZsize() / 3, 0.08);
        level.sendParticles(ParticleTypes.TOTEM_OF_UNDYING, c.x, box.maxY + 0.2, c.z, 30, box.getXsize() / 4, 0.2, box.getZsize() / 4, 0.4);
        BlockPos at = BlockPos.containing(c);
        level.playSound(null, at, SoundEvents.AMETHYST_BLOCK_RESONATE, SoundSource.PLAYERS, 1.2f, 1.0f);
        level.playSound(null, at, SoundEvents.PLAYER_LEVELUP, SoundSource.PLAYERS, 0.7f, 1.5f);
    }

    private static void tickJob(Job job, Iterator<Job> iterator) {
        ServerPlayer owner = job.level.getServer().getPlayerList().getPlayer(job.owner);
        ServerLevel level = job.level;
        job.ticks++;
        Placement first = null;
        for (int i = 0; i < job.perTick && !job.queue.isEmpty(); i++) {
            Placement p = job.queue.poll();
            if (!level.getBlockState(p.pos()).canBeReplaced()) continue;
            if (owner != null && !level.mayInteract(owner, p.pos())) continue;
            BlockSnapshot snapshot = BlockSnapshot.create(level.dimension(), level, p.pos());
            if (!level.setBlock(p.pos(), p.state(), Block.UPDATE_ALL)) continue;
            if (EventHooks.onBlockPlace(owner, snapshot, Direction.UP)) {
                snapshot.restore();
                continue;
            }
            if (first == null) first = p;
            double x = p.pos().getX() + 0.5, y = p.pos().getY() + 0.5, z = p.pos().getZ() + 0.5;
            // Cada bloco se materializa: faisca de mana, poeira do proprio bloco.
            if (i % 2 == 0) level.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, p.state()), x, y, z, 3, 0.25, 0.25, 0.25, 0);
            if (i % 3 == 0) level.sendParticles(ParticleTypes.END_ROD, x, y + 0.5, z, 1, 0.2, 0.1, 0.2, 0.02);
            if (i % 4 == 0) level.sendParticles(MANA, x, y, z, 1, 0.3, 0.3, 0.3, 0);
        }
        if (first != null && job.ticks % 2 == 0) {
            // O som sobe de tom conforme a obra cresce.
            float progress = 1f - job.queue.size() / (float) Math.max(1, job.total);
            var sound = first.state().getSoundType();
            level.playSound(null, first.pos(), sound.getPlaceSound(), SoundSource.BLOCKS, 0.8f, 0.7f + progress * 0.9f);
        }
        if (job.ticks % 4 == 0) edges(job.box, 1.0, p -> level.sendParticles(HOLO, p.x, p.y, p.z, 1, 0, 0, 0, 0));
        if (job.queue.isEmpty()) {
            finishEffects(level, job.box);
            iterator.remove();
        }
    }

    // ---------- Ticks ----------

    @SubscribeEvent
    public static void levelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        for (Iterator<Job> it = JOBS.iterator(); it.hasNext(); ) {
            Job job = it.next();
            if (job.level == level) tickJob(job, it);
        }
    }

    /** Previa da marcacao (so para o dono), holograma da planta e o estado "carregando" no item. */
    @SubscribeEvent
    public static void playerTick(PlayerTickEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || player.level().getGameTime() % 5 != 0) return;
        ItemStack main = player.getMainHandItem();
        boolean holding = main.getItem() instanceof KreftyItem;
        syncHologram(player, holding && main.getItem() instanceof KreftyItem krefty && holdsBlueprint(player)
                && krefty.isUnlocked(player, KreftyItem.SLOT_INSTANT));
        if (!holding) return;
        setCarriedName(main, isCarrying(player) ? carriedNameFromPlayer(player) : "");
        Pending pending = PENDING.get(player.getUUID());
        if (pending == null || pending.dim() != player.level().dimension() || player.level().getGameTime() % 10 != 0) return;
        BlockHitResult hit = target(player, KreftyRules.MAX_TARGET_DISTANCE);
        BlockPos second = hit == null ? pending.first() : hit.getBlockPos();
        DustParticleOptions color = KreftyRules.fits(pending.first(), second, Config.KREFTY_MAX_BLUEPRINT_SIDE.get()) ? HOLO : RED;
        edges(AABB.encapsulatingFullBlocks(pending.first(), second), 1.0, p -> show(player, color, p));
    }

    private static String carriedNameFromPlayer(ServerPlayer player) {
        BlockState state = readCarried(player);
        return state == null ? "" : state.getBlock().getDescriptionId();
    }

    /** Envia a planta da outra mao para o cliente do dono so quando muda (o holograma e desenhado no cliente). */
    private static void syncHologram(ServerPlayer player, boolean show) {
        String key = "";
        Blueprint blueprint = null;
        Rotation rotation = Rotation.NONE;
        if (show) {
            blueprint = blueprint(player);
            rotation = PlantaItem.rotation(player.getOffhandItem());
            if (blueprint != null) key = PlantaItem.id(player.getOffhandItem()) + "@" + rotation.ordinal();
        }
        String sent = HOLOGRAM_SENT.getOrDefault(player.getUUID(), "");
        if (key.equals(sent)) return;
        HOLOGRAM_SENT.put(player.getUUID(), key);
        PacketDistributor.sendToPlayer(player, key.isEmpty() ? KreftyHologramPayload.clear() : new KreftyHologramPayload(blueprint, rotation));
    }

    // ---------- Limpeza ----------

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        PENDING.remove(event.getEntity().getUUID());
        HOLOGRAM_SENT.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void changedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        HOLOGRAM_SENT.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        PENDING.clear();
        JOBS.clear();
        HOLOGRAM_SENT.clear();
        request = null;
        carryRequest = null;
    }
}
