package dlx.matterrebirth.client;

import net.minecraft.client.model.ModelBiped;
import net.minecraft.entity.Entity;

/**
 * Пустая модель брони (оптимизация 21.11): обычный синхронизатор на голове рисует свой слой (LayerNeuroSynchronizer),
 * а ванильному слою брони отдаётся эта модель — без неё он каждый кадр рисовал модель головы по полностью прозрачной
 * текстуре. Одна на всех.
 */
public final class EmptyArmorModel extends ModelBiped {

    public static final EmptyArmorModel INSTANCE = new EmptyArmorModel();

    private EmptyArmorModel() {
        super(0.0F); // части есть (слой брони меняет их положение), но render их не рисует
    }

    @Override
    public void render(Entity entity, float limbSwing, float limbSwingAmount, float ageInTicks, float netHeadYaw,
                       float headPitch, float scale) {
        // ничего не рисует
    }
}
