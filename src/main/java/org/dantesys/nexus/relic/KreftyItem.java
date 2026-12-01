package org.dantesys.nexus.relic;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.dantesys.nexus.items.ModToolMaterial;
import org.dantesys.nexus.util.MatrizModos;

import java.util.ArrayList;
import java.util.List;

/**
 * Krefty: colher de pedreiro do Construtor. Reliquia de utilidade (a mana vira material de construcao)
 * que tambem funciona como pa: minera terra, areia, cascalho etc. e faz caminhos. Modelo unico em todos os estagios.
 */
public final class KreftyItem extends RelicItem {
    public static final int SLOT_COPY_BLOCKS = 0, SLOT_CARRY = 1, SLOT_PALETTE = 2, SLOT_FULL_PALETTE = 3, SLOT_INSTANT = 4;

    public KreftyItem(Properties properties) {
        super(properties.shovel(ModToolMaterial.RELIC, 1.5f, -3.0f), MatrizModos.MARTELO, 0, 0, 2,
                RelicSkill.passive(Component.translatable("relic.nexus.krefty.copia_de_blocos"), 0, KreftyEffects::placePassive),
                RelicSkill.passive(Component.translatable("relic.nexus.krefty.carregar"), 0, KreftyEffects::pickUpPassive),
                RelicSkill.passive(Component.translatable("relic.nexus.krefty.paleta"), 0, KreftyEffects::placePassive),
                // Melhoria da Paleta: so libera o scroll entre as familias (ver KreftyEffects.cyclePalette).
                RelicSkill.passive(Component.translatable("relic.nexus.krefty.paleta_completa"), 0, (player, stack, context) -> false),
                new RelicSkill(Component.translatable("relic.nexus.krefty.construcao_instantanea"), RelicSkill.Kind.ACTIVE,
                        Component.translatable("relic.nexus.krefty.para_erguer_copiar_e_livre"),
                        KreftyEffects::canInstantBuild, KreftyEffects::instantBuild, 0));
    }

    @Override public Component skillDescription(int slot) {
        return Component.translatable("relic.nexus.krefty.skill." + slot + ".desc");
    }

    @Override public int getCooldownTicks(ItemStack stack, int slot) {
        int ticks = slot == SLOT_INSTANT ? KreftyRules.FINAL_COOLDOWN : 0;
        return Math.max(0, (int) Math.round(modify(stack, RelicAttribute.COOLDOWN, ticks)));
    }

    @Override protected int skillManaCost(ServerPlayer player, ItemStack stack, int slot) {
        return KreftyEffects.manaCost(player, stack, slot, super.skillManaCost(player, stack, slot));
    }

    @Override protected boolean isFreeUse(ServerPlayer player, ItemStack stack, int slot) {
        return KreftyEffects.isFreeUse(player, slot);
    }

    /** custom_model_data: [estagio, blocos que a mana atual permite colocar (-1 sem bloco)]. So informativo: o modelo e unico. */
    @Override protected List<Float> extraModelData(ServerPlayer player, ItemStack stack) {
        return List.of((float) KreftyEffects.affordableBlocks(player, stack));
    }

    @Override public List<Component> extraTooltip(ItemStack stack) {
        List<Component> lines = new ArrayList<>();
        String carried = KreftyEffects.carriedName(stack);
        if (!carried.isEmpty()) lines.add(Component.translatable("relic.nexus.krefty.carregando").append(Component.translatable(carried))
                .withStyle(ChatFormatting.GOLD));
        return lines;
    }

    @Override public Component hudInfo(ItemStack stack) {
        String carried = KreftyEffects.carriedName(stack);
        if (!carried.isEmpty()) return Component.translatable("relic.nexus.krefty.carregando").append(Component.translatable(carried));
        int blocks = (int) modelValue(stack, 1, -1);
        if (blocks < 0) return null;
        Component text = Component.translatable("relic.nexus.krefty.blocos", blocks);
        String palette = KreftyEffects.clientPaletteName(stack);
        return palette.isEmpty() ? text : text.copy().append(" · ").append(Component.translatable(palette));
    }
}
