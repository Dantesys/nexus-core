package org.dantesys.nexus.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.dantesys.nexus.Nexus;

/** Paleta Completa da Krefty: alterna a familia de blocos coloridos (Shift + scroll). */
public record KreftyPalettePayload(boolean next) implements CustomPacketPayload {
    public static final Type<KreftyPalettePayload> TYPE = new Type<>(
            Identifier.fromNamespaceAndPath(Nexus.MODID, "krefty_palette"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KreftyPalettePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override public KreftyPalettePayload decode(RegistryFriendlyByteBuf buf) {
            return new KreftyPalettePayload(buf.readBoolean());
        }
        @Override public void encode(RegistryFriendlyByteBuf buf, KreftyPalettePayload value) {
            buf.writeBoolean(value.next());
        }
    };
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
