package dlx.matterrebirth.compat.jei;

import mezz.jei.api.IGuiHelper;
import mezz.jei.api.IRecipesGui;
import mezz.jei.api.gui.IDrawable;
import mezz.jei.api.recipe.IRecipeCategory;
import mezz.jei.gui.GuiHelper;
import mezz.jei.gui.recipes.IRecipeGuiLogic;
import net.minecraft.client.Minecraft;

import java.lang.reflect.Field;

/**
 * Всё, что берётся из внутренностей HEI/JEI, а не из его API: значок «Информация» и листание окна рецептов. Отдельным
 * классом, чтобы в JEI другой сборки (Антон 06.12: «если нет HEI, может быть JEI») отсутствие этих классов или методов
 * не ломало раздел: MRJeiPlugin зовёт сюда только через safe() — при LinkageError значок блока и первая страница.
 */
final class JeiInternals {

    private JeiInternals() {
    }

    /** Значок вкладки «Информация» HEI/JEI; null — в этой сборке его нет. */
    static IDrawable infoIcon(IGuiHelper gui) {
        return gui instanceof GuiHelper ? ((GuiHelper) gui).getInfoIcon() : null;
    }

    /** Раздел, открытый сейчас в окне рецептов; null — окно не открыто. */
    static String category() {
        IRecipeGuiLogic logic = logic();
        if (logic == null) {
            return null;
        }
        IRecipeCategory<?> c = logic.getSelectedRecipeCategory();
        return c == null ? null : c.getUid();
    }

    /** Строка номера страницы окна рецептов («1/5»). */
    static String page() {
        IRecipeGuiLogic logic = logic();
        return logic == null ? null : logic.getPageString();
    }

    /** Перелистнуть окно рецептов, как стрелкой; false — окна нет или страница одна. */
    static boolean turn(boolean forward) {
        IRecipeGuiLogic logic = logic();
        if (logic == null || !logic.hasMultiplePages()) {
            return false;
        }
        if (forward) {
            logic.nextPage();
        } else {
            logic.previousPage();
        }
        return true;
    }

    /** Логика открытого окна рецептов (его закрытое поле); null — окно не открыто или устроено иначе. */
    private static IRecipeGuiLogic logic() {
        Object screen = Minecraft.getMinecraft().currentScreen;
        if (!(screen instanceof IRecipesGui)) {
            return null;
        }
        for (Class<?> c = screen.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (IRecipeGuiLogic.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        return (IRecipeGuiLogic) f.get(screen);
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }
}
