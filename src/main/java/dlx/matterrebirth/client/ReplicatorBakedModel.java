package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.model.BakedModelWrapper;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Модель репликатора по слоям отрисовки (этап 5а). Непрозрачный слой — корпус. Полупрозрачный слой (как ванильное
 * цветное стекло, так его понимают и шейдеры) — стекло (текстура replicator_glass). С 5н-6 (Антон 06.12) жидкой UU в
 * камере нет: колба — одно стекло. Вне отрисовки чанка (трещины слома) слоя нет — отдаются корпус и стекло.
 * 5и: стекло — одна грань на сторону в модели нижней части, на всю высоту камеры (5..28,5), и при развёртывании тоже
 * (стоит с самого начала, Антон 29.11). Пока машина закрыта (DEPLOY), нет граней поясов, где
 * ходят крышки пазов: у верхней части — лицевая грань плиты крышки (y 14..16), у нижней — боковые грани основания
 * (y 0..2); эти полосы на время развёртывания рисует ReplicatorDeploy.
 */
public class ReplicatorBakedModel extends BakedModelWrapper<IBakedModel> {

    public ReplicatorBakedModel(IBakedModel original) {
        super(original);
    }

    @Override
    public List<BakedQuad> getQuads(@Nullable IBlockState state, @Nullable EnumFacing side, long rand) {
        List<BakedQuad> all = originalModel.getQuads(state, side, rand);
        BlockRenderLayer layer = MinecraftForgeClient.getRenderLayer();
        boolean translucent = layer == BlockRenderLayer.TRANSLUCENT;
        boolean deploy = state != null && state.getPropertyKeys().contains(BlockReplicator.DEPLOY) && state.getValue(BlockReplicator.DEPLOY);
        if (state != null && !deploy && state.getPropertyKeys().contains(BlockReplicator.DEPLOY)) {
            TileReplicator.openModelBuilds++; // 5и: чанк с обычной моделью собран (смена фазы развёртывания)
        }
        // 5н-11, Potato: колба закрыта ламелями — грани стекла идут в непрозрачный слой с текстурой ламелей по цвету колец
        boolean potato = MRConfig.potato() && state != null && state.getPropertyKeys().contains(BlockReplicator.LIGHT);
        List<BakedQuad> out = new ArrayList<>(all.size());
        for (BakedQuad quad : all) {
            if (deploy && isCoverBand(state, quad)) {
                continue;
            }
            int hide = dbgHide;
            if (hide != 0 && (hide == HIDE_ALL || isGlass(quad) == (hide == HIDE_GLASS))) {
                continue;
            }
            if (isGlass(quad)) {
                if (potato) {
                    if (layer == null || !translucent) {
                        out.add(shutter(quad, state.getValue(BlockReplicator.LIGHT)));
                    }
                } else if (layer == null || translucent) {
                    out.add(unshaded(quad));
                }
            } else if (layer == null || !translucent) {
                out.add(quad);
            }
        }
        return out;
    }

    /**
     * Стекло без затенения по сторонам света (Антон 14.11: на восток и запад колба темнее и насыщеннее, чем на север
     * и юг). "shade": false в модели до отрисовщика Actinium не доходит, поэтому здесь, на самих гранях, снимается флаг
     * затенения и цвет вершин делается белым (в него Minecraft тоже может «запечь» затенение стороны).
     */
    private static BakedQuad unshaded(BakedQuad quad) {
        VertexFormat format = quad.getFormat();
        int[] data = quad.getVertexData();
        int stride = format.getIntegerSize(), color = format.hasColor() ? format.getColorOffset() / 4 : -1;
        boolean tinted = false;
        for (int v = 0; color >= 0 && v < 4 && (v + 1) * stride <= data.length; v++) {
            tinted |= data[v * stride + color] != -1;
        }
        if (!quad.shouldApplyDiffuseLighting() && !tinted) {
            return quad;
        }
        if (!reportedShade) {
            reportedShade = true;
            MatterRebirth.LOG.info("Replicator glass quads came with side shading (flag {}, vertex color {}); switching it off",
                    quad.shouldApplyDiffuseLighting(), tinted);
        }
        if (tinted) {
            data = data.clone();
            for (int v = 0; v < 4 && (v + 1) * stride <= data.length; v++) {
                data[v * stride + color] = -1;
            }
        }
        return new BakedQuad(data, quad.getTintIndex(), quad.getFace(), quad.getSprite(), false, format);
    }

    private static volatile boolean reportedShade;

    /**
     * Только /mrtest sky: какие грани корпуса не отдавать в сетку чанка (действует на участки, собранные после смены).
     * Читают потоки сборки чанков. У игрока всегда 0.
     */
    static final int HIDE_GLASS = 1, HIDE_BODY = 2, HIDE_ALL = 3;
    static volatile int dbgHide;

    /**
     * 5н-11, Potato: грань стекла с текстурой закрытой колбы replicator_shutter_<цвет колец> (тот же прямоугольник
     * текстуры 64×64, что у стекла: uv пересчитываются со спрайта стекла на спрайт ламелей). Затеняется по сторонам света,
     * как корпус (у стекла затенение снято).
     */
    private static BakedQuad shutter(BakedQuad quad, BlockReplicator.Light light) {
        TextureAtlasSprite from = quad.getSprite();
        TextureAtlasSprite to = Minecraft.getMinecraft().getTextureMapBlocks()
                .getAtlasSprite("matterrebirth:blocks/replicator_shutter_" + light.getName());
        VertexFormat format = quad.getFormat();
        int[] data = quad.getVertexData().clone();
        int stride = format.getIntegerSize(), uv = format.getUvOffsetById(0) / 4, color = format.hasColor() ? format.getColorOffset() / 4 : -1;
        for (int v = 0; v < 4 && (v + 1) * stride <= data.length; v++) {
            int o = v * stride + uv;
            float u16 = from.getUnInterpolatedU(Float.intBitsToFloat(data[o])), v16 = from.getUnInterpolatedV(Float.intBitsToFloat(data[o + 1]));
            data[o] = Float.floatToRawIntBits(to.getInterpolatedU(u16));
            data[o + 1] = Float.floatToRawIntBits(to.getInterpolatedV(v16));
            if (color >= 0) {
                data[v * stride + color] = -1;
            }
        }
        return new BakedQuad(data, -1, quad.getFace(), to, true, format);
    }

    /**
     * 5и: грань пояса, по которой ходит крышка паза: у верхней части — лицевая (y 14..16 модели), у нижней — боковые
     * (y 0..2). Других граней с такими направлением и высотой у моделей нет.
     */
    private static boolean isCoverBand(IBlockState state, BakedQuad quad) {
        EnumFacing face = quad.getFace(), front = state.getValue(BlockReplicator.FACING);
        boolean upper = state.getValue(BlockReplicator.PART) == BlockReplicator.Part.UPPER;
        if (upper ? face != front : face != front.rotateY() && face != front.rotateYCCW()) {
            return false;
        }
        float lo = upper ? 14 / 16F : 0, hi = upper ? 1 : 2 / 16F;
        int[] data = quad.getVertexData();
        int stride = quad.getFormat().getIntegerSize();
        for (int v = 0; v < 4; v++) {
            float y = Float.intBitsToFloat(data[v * stride + 1]);
            if (Math.abs(y - lo) > 1e-3F && Math.abs(y - hi) > 1e-3F) {
                return false;
            }
        }
        return true;
    }

    private static boolean isGlass(BakedQuad quad) {
        return quad.getSprite() != null && quad.getSprite().getIconName().contains("replicator_glass");
    }
}
