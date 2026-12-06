package dlx.matterrebirth.compat.jei;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.item.NeuroLink;
import mezz.jei.api.IJeiRuntime;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.IModRegistry;
import mezz.jei.api.JEIPlugin;
import mezz.jei.api.ingredients.VanillaTypes;
import mezz.jei.api.recipe.IRecipeCategoryRegistration;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.NonNullList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Связь с HEI/JEI. Класс загружается только при установленном HEI/JEI (окно машины проверяет Loader.isModLoaded("jei")).
 * <p>
 * Раздел «Репликатор клонов» (PLAN стр. 87, раскадровки jei-storyboard.html и jei-storyboard-assembly.html, Антон 06.12):
 * страницы сборки машины, выращивания, жизни клона, переноса сознания и схема работы машины; числа на них — числа сервера
 * (BalanceMessage), поэтому страницы рисуются во время показа, а не переводятся заранее. Конструкционный блок —
 * «машина» раздела: поиск по нему открывает раздел со сборки; кнопка «i» в окне уже собранной машины — со второй
 * страницы, выращивания (одна вкладка вместо отдельной справки у блока, Антон 06.12).
 * Страницы «Информация» у предметов — текст без чисел: HEI переводит его один раз при запуске, до входа на сервер.
 */
@JEIPlugin
public class MRJeiPlugin implements IModPlugin {

    /** Раздел машины в HEI. */
    public static final String REPLICATOR = MatterRebirth.MOD_ID + ".replicator";

    private static IJeiRuntime runtime;

    @Override
    public void registerCategories(IRecipeCategoryRegistration registry) {
        registry.addRecipeCategories(new ReplicatorCategory(registry.getJeiHelpers().getGuiHelper()));
    }

    @Override
    public void register(IModRegistry registry) {
        List<ReplicatorPage> pages = new ArrayList<>();
        for (int i = 0; i < ReplicatorPage.COUNT; i++) {
            pages.add(new ReplicatorPage(i));
        }
        registry.addRecipes(pages, REPLICATOR);
        if (MRContent.replicatorCasing != null) {
            registry.addRecipeCatalyst(new ItemStack(MRContent.replicatorCasing), REPLICATOR);
        }

        info(registry, "syringe", MRContent.vacuumSyringe);
        info(registry, "blood_sample", MRContent.bloodSample);
        info(registry, "mixture", MRContent.resonantMixture);
        info(registry, "crystal", MRContent.resonantCrystal);
        info(registry, "synchronizer", MRContent.neuroSynchronizer, MRContent.neuroSynchronizerLeather);
        info(registry, "anchor", MRContent.dimensionalAnchor);
        // квантовый шлем IC2: те же варианты, что в списке HEI (пустой и заряженный), и готовые нейрошлемы
        List<ItemStack> helmets = new ArrayList<>(quantumHelmets());
        helmets.addAll(NeuroLink.creativeStacks());
        if (!helmets.isEmpty()) {
            registry.addIngredientInfo(helmets, VanillaTypes.ITEM, key("quantum_helmet"));
        }
    }

    private static void info(IModRegistry registry, String name, Item... items) {
        List<ItemStack> stacks = new ArrayList<>();
        for (Item item : items) {
            if (item != null) {
                stacks.add(new ItemStack(item));
            }
        }
        if (!stacks.isEmpty()) {
            registry.addIngredientInfo(stacks, VanillaTypes.ITEM, key(name));
        }
    }

    private static String key(String name) {
        return "jei.matterrebirth.info." + name;
    }

    /** Квантовый шлем IC2 без отметки — варианты из его вкладки креатива (их же показывает список HEI). */
    private static List<ItemStack> quantumHelmets() {
        List<ItemStack> out = new ArrayList<>();
        Item q = NeuroLink.quantumHelmet();
        if (q == null) {
            return out;
        }
        NonNullList<ItemStack> variants = NonNullList.create();
        CreativeTabs tab = q.getCreativeTab();
        if (tab != null) {
            q.getSubItems(tab, variants);
        }
        if (variants.isEmpty()) {
            variants.add(new ItemStack(q));
        }
        for (ItemStack s : variants) {
            if (NeuroLink.isQuantumHelmet(s) && !NeuroLink.isNeuroHelmet(s)) {
                out.add(s);
            }
        }
        return out;
    }

    @Override
    public void onRuntimeAvailable(IJeiRuntime jeiRuntime) {
        runtime = jeiRuntime;
    }

    /**
     * Открыть раздел машины (кнопка «i») на второй странице — выращивании: сборка уже позади. Листает окно рецептов его же
     * логикой (JeiInternals); в сборке HEI/JEI, где так нельзя, остаётся первая страница. false — HEI/JEI ещё не готов.
     */
    public static boolean showMachine() {
        if (runtime == null) {
            return false;
        }
        runtime.getRecipesGui().showCategories(Collections.singletonList(REPLICATOR));
        if (REPLICATOR.equals(safe(() -> JeiInternals.category()))) {
            safe(() -> JeiInternals.turn(true));
        }
        return true;
    }

    /**
     * Вызов внутренностей HEI/JEI: чего нет в этой сборке (LinkageError) или что упало — null, раздел работает дальше.
     * Передавать лямбду, а не ссылку на метод: ссылка JeiInternals::x связывается ещё до try, и ошибка вылетела бы мимо.
     */
    static <T> T safe(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (LinkageError | RuntimeException e) {
            if (!warned) {
                warned = true;
                MatterRebirth.LOG.warn("HEI/JEI internals not available, the Clone Replicator tab uses the block icon and opens on its first page: {}", e.toString());
            }
            return null;
        }
    }

    private static boolean warned;

    // --- TODO(релиз): только для автотеста /mrhud ---

    /** Раздел, открытый сейчас в окне рецептов HEI; null — окно не открыто. */
    public static String debugCategory() {
        return safe(() -> JeiInternals.category());
    }

    /** Строка номера страницы окна рецептов («1/5»). */
    public static String debugPage() {
        return safe(() -> JeiInternals.page());
    }

    /** Следующая страница окна рецептов (как стрелка HEI). */
    public static boolean debugNextPage() {
        return Boolean.TRUE.equals(safe(() -> JeiInternals.turn(true)));
    }

    /** Предыдущая страница окна рецептов (как стрелка HEI). */
    public static boolean debugPreviousPage() {
        return Boolean.TRUE.equals(safe(() -> JeiInternals.turn(false)));
    }
}
