package org.dantesys.nexus.relic;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import org.dantesys.nexus.items.ModToolMaterial;
import org.dantesys.nexus.util.MatrizModos;

/** Brekry: picareta focada em quebrar blocos e abrir caminho. Modelo unico em todos os estagios. */
public final class BrekryItem extends RelicItem {
    public static final int SLOT_FRAGILITY = 0, SLOT_TUNNEL = 1, SLOT_FRAGILITY_II = 2, SLOT_CLEANUP = 3, SLOT_CREATIVE = 4;

    public BrekryItem(Properties properties) {
        super(properties.pickaxe(ModToolMaterial.RELIC, 1.0F, -2.8F), MatrizModos.MARTELO, 0, 0, 2,
                // Fragilidade e Fragilidade II: tratadas no BreakSpeed de BrekryEffects (quebra instantanea por tag).
                RelicSkill.passive(Component.translatable("relic.nexus.brekry.fragilidade"), 0, (p, s, c) -> false),
                RelicSkill.active(Component.translatable("relic.nexus.brekry.tunel"), BrekryEffects.TUNNEL_MANA, BrekryEffects::tunnel),
                RelicSkill.passive(Component.translatable("relic.nexus.brekry.fragilidade_ii"), 0, (p, s, c) -> false),
                RelicSkill.active(Component.translatable("relic.nexus.brekry.limpeza"), BrekryEffects.CLEANUP_MANA, BrekryEffects::cleanup),
                new RelicSkill(Component.translatable("relic.nexus.brekry.criativo"), RelicSkill.Kind.ACTIVE,
                        Component.translatable("relic.nexus.brekry.requisito_criativo", BrekryEffects.CREATIVE_TNT),
                        BrekryEffects::canCreative, BrekryEffects::creative, BrekryEffects.CREATIVE_MANA));
    }

    @Override public Component skillDescription(int slot) {
        return Component.translatable("relic.nexus.brekry.skill." + slot + ".desc");
    }

    @Override public int getCooldownTicks(ItemStack stack, int slot) {
        int ticks = switch (slot) {
            case SLOT_TUNNEL -> BrekryEffects.TUNNEL_COOLDOWN;
            case SLOT_CLEANUP -> BrekryEffects.CLEANUP_COOLDOWN;
            case SLOT_CREATIVE -> BrekryEffects.CREATIVE_COOLDOWN;
            default -> 0;
        };
        return Math.max(0, (int) Math.round(modify(stack, RelicAttribute.COOLDOWN, ticks)));
    }
}
