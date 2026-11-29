package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.tile.TileReplicator;
import dlx.matterrebirth.init.MRConfig;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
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
 * цветное стекло и вода, так их понимают и шейдеры) — стекло (текстура replicator_glass*) и, пока в баке есть UU,
 * жидкая материя в камере (картинка жидкости IC2 со своей анимацией; Антон 08.11: почти прозрачная, стекло не красится).
 * Прозрачность UU — в самой текстуре (UuChamberSprite): вершинную прозрачность Actinium не учитывает.
 * Вне отрисовки чанка (трещины слома) слоя нет — отдаются корпус и стекло, UU только если она есть в баке.
 * Отладка (TODO(релиз), Антон 21.11): с настройкой debugClearGlass стекла и UU нет совсем — клона видно без колбы.
 * 5и: стекло — одна грань на сторону в модели нижней части, на всю высоту камеры (5..28,5), и при развёртывании тоже
 * (стоит с самого начала, Антон 29.11). Пока машина закрыта (DEPLOY), нет UU и граней поясов, где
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
        boolean uu = state != null && state.getPropertyKeys().contains(BlockReplicator.UU) && state.getValue(BlockReplicator.UU);
        boolean translucent = layer == BlockRenderLayer.TRANSLUCENT;
        boolean clear = MRConfig.CLIENT.debugClearGlass; // TODO(релиз): отладка, убрать
        boolean deploy = state != null && state.getPropertyKeys().contains(BlockReplicator.DEPLOY) && state.getValue(BlockReplicator.DEPLOY);
        if (state != null && !deploy && state.getPropertyKeys().contains(BlockReplicator.DEPLOY)) {
            TileReplicator.openModelBuilds++; // 5и: чанк с обычной моделью собран (смена фазы развёртывания)
        }
        List<BakedQuad> out = new ArrayList<>(all.size());
        for (BakedQuad quad : all) {
            if (clear && (isUu(quad) || isGlass(quad)) || deploy && isUu(quad)) {
                continue;
            }
            if (deploy && isCoverBand(state, quad)) {
                continue;
            }
            if (isUu(quad)) {
                // UU — только пока она есть в баке, в том числе вне слоёв: иначе трещины слома ложились бы на пустую камеру
                if (uu && (layer == null || translucent)) {
                    out.add(unshaded(quad));
                }
            } else if (isGlass(quad)) {
                // при UU стекло уже впечатано в её текстуру (UuChamberSprite): отдельное стекло дало бы второй слой
                if (!uu && (layer == null || translucent)) {
                    out.add(unshaded(quad));
                }
            } else if (layer == null || !translucent) {
                out.add(quad);
            }
        }
        return out;
    }

    /**
     * Стекло и UU без затенения по сторонам света (Антон 14.11: на восток и запад колба темнее и насыщеннее, чем на север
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
            MatterRebirth.LOG.info("Replicator glass/UU quads came with side shading (flag {}, vertex color {}); switching it off",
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

    private static boolean isUu(BakedQuad quad) {
        return quad.getSprite() != null && quad.getSprite().getIconName().startsWith(UuChamberSprite.PREFIX);
    }
}
