package dlx.matterrebirth.compat.jei;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRContent;
import mezz.jei.api.IGuiHelper;
import mezz.jei.api.gui.IDrawable;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.ingredients.IIngredients;
import mezz.jei.api.recipe.IRecipeCategory;
import net.minecraft.client.resources.I18n;
import net.minecraft.item.ItemStack;

/**
 * Раздел «Репликатор клонов» в HEI: каждая страница — отдельная «запись» (ReplicatorPage), стрелки HEI листают их.
 * Высота 148: на экране 1920×1080 с масштабом «Авто» (окно HEI ниже всего) страница помещается целиком, а в самом
 * высоком окне HEI (350 по умолчанию) на экран встаёт ровно одна страница.
 */
public class ReplicatorCategory implements IRecipeCategory<ReplicatorPage> {

    static final int WIDTH = 176, HEIGHT = 148;

    private final IDrawable background;
    private final IDrawable icon;

    ReplicatorCategory(IGuiHelper gui) {
        background = gui.createBlankDrawable(WIDTH, HEIGHT);
        // значок вкладки — «Информация» самого HEI (Антон 06.12): рядом с верстаком при поиске по конструкционному блоку
        // вкладка не сливается с блоком; в сборке HEI/JEI без такого значка — значок блока
        IDrawable info = MRJeiPlugin.safe(() -> JeiInternals.infoIcon(gui));
        icon = info != null || MRContent.replicatorCasing == null ? info
                : gui.createDrawableIngredient(new ItemStack(MRContent.replicatorCasing));
    }

    @Override
    public String getUid() {
        return MRJeiPlugin.REPLICATOR;
    }

    @Override
    public String getTitle() {
        return I18n.format("tile.matterrebirth.replicator.name");
    }

    @Override
    public String getModName() {
        return MatterRebirth.MOD_NAME;
    }

    @Override
    public IDrawable getBackground() {
        return background;
    }

    @Override
    public IDrawable getIcon() {
        return icon;
    }

    @Override
    public void setRecipe(IRecipeLayout layout, ReplicatorPage page, IIngredients ingredients) {
        page.setup(layout);
    }
}
