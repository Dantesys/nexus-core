package org.dantesys.nexus.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import org.dantesys.nexus.Nexus;
import org.dantesys.nexus.relic.Blueprint;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Holograma da Construcao Instantanea: a planta da outra mao, enviada so para o dono enquanto ele segura a Krefty.
 * blueprint null apaga o holograma. Os blocos vao como ids de estado e indices (o vazio ocupa 1 byte).
 */
public record KreftyHologramPayload(@Nullable Blueprint blueprint, Rotation rotation) implements CustomPacketPayload {
    public static final Type<KreftyHologramPayload> TYPE = new Type<>(
            Identifier.fromNamespaceAndPath(Nexus.MODID, "krefty_hologram"));

    public static KreftyHologramPayload clear() { return new KreftyHologramPayload(null, Rotation.NONE); }

    public static final StreamCodec<RegistryFriendlyByteBuf, KreftyHologramPayload> STREAM_CODEC = new StreamCodec<>() {
        @Override public KreftyHologramPayload decode(RegistryFriendlyByteBuf buf) {
            if (!buf.readBoolean()) return clear();
            Rotation rotation = Rotation.values()[Math.floorMod(buf.readVarInt(), 4)];
            int sx = buf.readVarInt(), sy = buf.readVarInt(), sz = buf.readVarInt();
            int paletteSize = buf.readVarInt();
            List<BlockState> palette = new ArrayList<>(paletteSize);
            for (int i = 0; i < paletteSize; i++) {
                BlockState state = Block.stateById(buf.readVarInt());
                palette.add(state == null ? Blocks.AIR.defaultBlockState() : state);
            }
            int[] data = new int[sx * sy * sz];
            for (int i = 0; i < data.length; i++) data[i] = buf.readVarInt();
            return new KreftyHologramPayload(new Blueprint(sx, sy, sz, palette, data), rotation);
        }

        @Override public void encode(RegistryFriendlyByteBuf buf, KreftyHologramPayload value) {
            Blueprint blueprint = value.blueprint();
            buf.writeBoolean(blueprint != null);
            if (blueprint == null) return;
            buf.writeVarInt(value.rotation().ordinal());
            buf.writeVarInt(blueprint.sx());
            buf.writeVarInt(blueprint.sy());
            buf.writeVarInt(blueprint.sz());
            buf.writeVarInt(blueprint.palette().size());
            for (BlockState state : blueprint.palette()) buf.writeVarInt(Block.getId(state));
            for (int v : blueprint.data()) buf.writeVarInt(v);
        }
    };

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
