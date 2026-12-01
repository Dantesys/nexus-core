package org.dantesys.nexus.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.ARGB;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import org.dantesys.nexus.Nexus;
import org.dantesys.nexus.items.PlantaItem;
import org.dantesys.nexus.network.KreftyHologramPayload;
import org.dantesys.nexus.relic.Blueprint;
import org.dantesys.nexus.relic.KreftyItem;
import org.dantesys.nexus.relic.KreftyRules;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/**
 * Holograma da Construcao Instantanea (Krefty), so no cliente do dono: a planta da outra mao aparece no ponto mirado
 * como blocos translucidos azulados, com uma faixa de varredura subindo. Celulas onde a area nao esta limpa ficam
 * vermelhas, e os blocos do mundo que atrapalham ganham uma casca vermelha. A base marca o tamanho da obra.
 */
@EventBusSubscriber(modid = Nexus.MODID, value = Dist.CLIENT)
public final class KreftyHologram {
    private KreftyHologram() {}

    private static final int FULL_BRIGHT = 0xF000F0;
    private static final int MAX_FACES = 24000, MAX_OBSTACLES = 400;
    private static final Direction[] DIRS = Direction.values();

    /** Celula ja girada: posicao relativa ao canto, estado e faces expostas (bit = Direction.ordinal). */
    private record Cell(int x, int y, int z, BlockState state, int faces) {}

    private static List<Cell> cells = List.of();
    private static int sizeX, sizeY, sizeZ;
    /** Ocupacao da planta girada, para saber se uma celula obstruida e da planta ou so do caminho. */
    private static boolean[] occupied = new boolean[0];

    private static BlockPos cachedCorner;
    private static long cachedAt;
    private static boolean[] blocked = new boolean[0];
    private static List<BlockPos> obstacles = List.of();

    public static void receive(KreftyHologramPayload payload) {
        Blueprint blueprint = payload.blueprint();
        cachedCorner = null;
        if (blueprint == null) {
            cells = List.of();
            occupied = new boolean[0];
            return;
        }
        Rotation rotation = payload.rotation();
        int rx = Blueprint.rotatedX(blueprint.sx(), blueprint.sz(), rotation), rz = Blueprint.rotatedZ(blueprint.sx(), blueprint.sz(), rotation);
        int sy = blueprint.sy();
        BlockState[] grid = new BlockState[rx * sy * rz];
        for (int z = 0; z < blueprint.sz(); z++) for (int y = 0; y < sy; y++) for (int x = 0; x < blueprint.sx(); x++) {
            BlockState state = blueprint.at(x, y, z);
            if (state == null || state.isAir()) continue;
            int[] r = Blueprint.rotate(x, z, blueprint.sx(), blueprint.sz(), rotation);
            grid[r[0] + rx * (y + sy * r[1])] = state.rotate(rotation);
        }
        boolean[] occ = new boolean[grid.length];
        for (int i = 0; i < grid.length; i++) occ[i] = grid[i] != null;
        List<Cell> list = new ArrayList<>();
        for (int z = 0; z < rz; z++) for (int y = 0; y < sy; y++) for (int x = 0; x < rx; x++) {
            BlockState state = grid[x + rx * (y + sy * z)];
            if (state == null) continue;
            int faces = 0;
            for (Direction dir : DIRS) {
                int nx = x + dir.getStepX(), ny = y + dir.getStepY(), nz = z + dir.getStepZ();
                boolean inside = nx >= 0 && ny >= 0 && nz >= 0 && nx < rx && ny < sy && nz < rz;
                if (!inside || !occ[nx + rx * (ny + sy * nz)]) faces |= 1 << dir.ordinal();
            }
            if (faces != 0) list.add(new Cell(x, y, z, state, faces));
        }
        sizeX = rx;
        sizeY = sy;
        sizeZ = rz;
        occupied = occ;
        cells = list;
    }

    @SubscribeEvent
    static void loggedOut(ClientPlayerNetworkEvent.LoggingOut event) {
        cells = List.of();
        occupied = new boolean[0];
        cachedCorner = null;
    }

    /** Shift + scroll com a Krefty e um corante na outra mao: troca a familia da Paleta. */
    public static boolean paletteScroll() {
        Minecraft minecraft = Minecraft.getInstance();
        Player player = minecraft.player;
        if (player == null || minecraft.gui.screen() != null || !RelicTooltip.shiftDown()) return false;
        if (!(player.getMainHandItem().getItem() instanceof KreftyItem)) return false;
        var off = player.getOffhandItem();
        return !off.isEmpty() && !(off.getItem() instanceof BlockItem) && off.get(DataComponents.DYE) != null;
    }

    private static BlockPos origin(Player player) {
        HitResult hit = player.pick(KreftyRules.MAX_TARGET_DISTANCE, 1.0F, false);
        if (!(hit instanceof BlockHitResult block) || hit.getType() != HitResult.Type.BLOCK) return null;
        BlockPos pos = block.getBlockPos();
        return player.level().getBlockState(pos).canBeReplaced() ? pos : pos.relative(block.getDirection());
    }

    /** Mesmo canto que o servidor usa (Blueprint.corner), a partir do tamanho ja girado. */
    private static BlockPos corner(BlockPos origin) {
        return origin.offset(-sizeX / 2, 0, -sizeZ / 2);
    }

    private static void refreshObstruction(Level level, BlockPos corner) {
        long now = level.getGameTime();
        if (corner.equals(cachedCorner) && now - cachedAt < 10) return;
        cachedCorner = corner;
        cachedAt = now;
        boolean[] mask = new boolean[sizeX * sizeY * sizeZ];
        List<BlockPos> list = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < sizeZ; z++) for (int y = 0; y < sizeY; y++) for (int x = 0; x < sizeX; x++) {
            pos.set(corner.getX() + x, corner.getY() + y, corner.getZ() + z);
            BlockState state = level.getBlockState(pos);
            if (state.isAir() || state.canBeReplaced()) continue;
            int i = x + sizeX * (y + sizeY * z);
            mask[i] = true;
            if (!occupied[i] && list.size() < MAX_OBSTACLES) list.add(pos.immutable());
        }
        blocked = mask;
        obstacles = list;
    }

    @SubscribeEvent
    static void submit(SubmitCustomGeometryEvent event) {
        if (cells.isEmpty()) return;
        Minecraft minecraft = Minecraft.getInstance();
        Player player = minecraft.player;
        if (player == null || minecraft.level == null) return;
        if (!(player.getMainHandItem().getItem() instanceof KreftyItem) || !(player.getOffhandItem().getItem() instanceof PlantaItem)) return;
        BlockPos origin = origin(player);
        if (origin == null) return;
        BlockPos corner = corner(origin);
        refreshObstruction(minecraft.level, corner);

        var models = minecraft.getModelManager().getBlockStateModelSet();
        double time = (System.currentTimeMillis() % 100000L) / 1000.0;
        // Faixa de varredura sobe pela obra e recomeca; o resto pulsa de leve.
        double band = (time * 6.0) % (sizeY + 4) - 2;
        float pulse = (float) (0.5 + 0.5 * Math.sin(time * 3.0));
        boolean anyBlocked = !obstacles.isEmpty();
        for (boolean b : blocked) if (b) { anyBlocked = true; break; }
        final boolean red = anyBlocked;
        TextureAtlasSprite white = models.getParticleMaterial(Blocks.CONCRETE.pick(net.minecraft.world.item.DyeColor.WHITE).defaultBlockState()).sprite();

        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-camera.x, -camera.y, -camera.z);
        event.getSubmitNodeCollector().submitCustomGeometry(poseStack, RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS), (pose, buffer) -> {
            int drawn = 0;
            // Base: o terreno que a obra vai ocupar.
            int baseColor = red ? ARGB.color(70, 255, 70, 70) : ARGB.color((int) (35 + 25 * pulse), 120, 210, 255);
            plane(pose, buffer, white, corner.getX(), corner.getY() + 0.01f, corner.getZ(), sizeX, sizeZ, baseColor);
            for (Cell cell : cells) {
                if (drawn >= MAX_FACES) break;
                int i = cell.x() + sizeX * (cell.y() + sizeY * cell.z());
                double scan = Math.max(0, 1 - Math.abs(cell.y() - band) / 1.5);
                int color;
                if (blocked[i]) {
                    color = ARGB.color(150 + (int) (60 * pulse), 255, 50, 50);
                } else {
                    int alpha = (int) (80 + 25 * pulse + 110 * scan);
                    color = ARGB.color(Math.min(230, alpha), (int) (120 + 120 * scan), (int) (200 + 50 * scan), 255);
                }
                TextureAtlasSprite sprite = models.getParticleMaterial(cell.state()).sprite();
                float x = corner.getX() + cell.x(), y = corner.getY() + cell.y(), z = corner.getZ() + cell.z();
                for (Direction dir : DIRS) {
                    if ((cell.faces() & (1 << dir.ordinal())) == 0) continue;
                    quad(pose, buffer, sprite, x, y, z, dir, color, 0.01f);
                    drawn++;
                }
            }
            // Blocos do mundo no caminho (onde a planta tem ar): casca vermelha por cima.
            int obstacleColor = ARGB.color(110 + (int) (70 * pulse), 255, 40, 40);
            for (BlockPos pos : obstacles) {
                for (Direction dir : DIRS) quad(pose, buffer, white, pos.getX(), pos.getY(), pos.getZ(), dir, obstacleColor, -0.004f);
            }
        });
        poseStack.popPose();
    }

    private static void plane(PoseStack.Pose pose, VertexConsumer buffer, TextureAtlasSprite s, float x, float y, float z, int sx, int sz, int color) {
        float[][] uv = {{s.getU0(), s.getV1()}, {s.getU1(), s.getV1()}, {s.getU1(), s.getV0()}, {s.getU0(), s.getV0()}};
        // Mesma ordem da face UP do cubo (visivel de cima).
        Vector3f[] corners = {new Vector3f(x, y, z), new Vector3f(x + sx, y, z), new Vector3f(x + sx, y, z + sz), new Vector3f(x, y, z + sz)};
        for (int i = 0; i < 4; i++) {
            buffer.addVertex(pose, corners[i].x, corners[i].y, corners[i].z).setColor(color).setUv(uv[i][0], uv[i][1])
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_BRIGHT).setNormal(pose, 0, 1, 0);
        }
    }

    /** Face do cubo unitario em (x,y,z); inset positivo encolhe o cubo, negativo o expande. */
    private static void quad(PoseStack.Pose pose, VertexConsumer buffer, TextureAtlasSprite s, float x, float y, float z,
                             Direction dir, int color, float inset) {
        Vector3f[] corners = corners(dir, inset, 1 - inset);
        float[][] uv = {{s.getU0(), s.getV1()}, {s.getU1(), s.getV1()}, {s.getU1(), s.getV0()}, {s.getU0(), s.getV0()}};
        var normal = dir.getUnitVec3i();
        for (int i = 0; i < 4; i++) {
            buffer.addVertex(pose, x + corners[i].x, y + corners[i].y, z + corners[i].z).setColor(color).setUv(uv[i][0], uv[i][1])
                    .setOverlay(OverlayTexture.NO_OVERLAY).setLight(FULL_BRIGHT).setNormal(pose, normal.getX(), normal.getY(), normal.getZ());
        }
    }

    private static Vector3f[] corners(Direction dir, float o, float i) {
        return switch (dir) {
            case DOWN -> new Vector3f[]{new Vector3f(o, o, i), new Vector3f(i, o, i), new Vector3f(i, o, o), new Vector3f(o, o, o)};
            case UP -> new Vector3f[]{new Vector3f(o, i, o), new Vector3f(i, i, o), new Vector3f(i, i, i), new Vector3f(o, i, i)};
            case NORTH -> new Vector3f[]{new Vector3f(i, o, o), new Vector3f(o, o, o), new Vector3f(o, i, o), new Vector3f(i, i, o)};
            case SOUTH -> new Vector3f[]{new Vector3f(o, o, i), new Vector3f(i, o, i), new Vector3f(i, i, i), new Vector3f(o, i, i)};
            case WEST -> new Vector3f[]{new Vector3f(o, o, o), new Vector3f(o, o, i), new Vector3f(o, i, i), new Vector3f(o, i, o)};
            case EAST -> new Vector3f[]{new Vector3f(i, o, i), new Vector3f(i, o, o), new Vector3f(i, i, o), new Vector3f(i, i, i)};
        };
    }
}
