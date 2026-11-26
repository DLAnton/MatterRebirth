package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.resources.IResource;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.fml.client.GuiModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.ModContainer;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;

import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.lang.reflect.Field;

/**
 * Живой логотип в меню «Моды» (Антон 22.11: «логотипом мода будет тоже анимированное ядро»).
 *
 * Forge читает logoFile один раз и рисует его как DynamicTexture (GuiModList.Info.logoPath). Пока в меню выбран наш мод,
 * перед отрисовкой экрана переписываем пиксели этой текстуры кадром ядра — той же полосой resonant_crystal.png, что
 * анимирует предмет, с тем же плавным переходом между кадрами (как interpolate в .mcmeta), так что логотип и предмет
 * переливаются одинаково. Логотип 128x128 (пиксель ядра = 8x8), обновление — 64 КБ в видеопамять не чаще 4 раз за кадр
 * анимации и только в этом меню. Если устройство меню другое (иная версия Forge/Cleanroom), логотип просто остаётся
 * неподвижным: одна запись в лог, без падения.
 */
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class ModListLogo {

    private static final ResourceLocation STRIP = new ResourceLocation(MatterRebirth.MOD_ID, "textures/items/resonant_crystal.png");
    private static final int FRAMES = 64;    // как в gen_core.py
    private static final int FRAME_MS = 50;  // frametime 1 = один тик
    private static final int SUB = 4;        // промежуточных шагов перехода на кадр
    private static final int SCALE = 8;
    private static final int SIZE = 16 * SCALE;

    private static Field modInfoF, selectedModF, logoPathF;
    private static int[][] frames;
    private static boolean off;
    private static ResourceLocation lastLogo;
    private static int lastStep = -1;

    private ModListLogo() {}

    @SubscribeEvent
    public static void onDraw(GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (off || !(event.getGui() instanceof GuiModList)) {
            return;
        }
        try {
            update((GuiModList) event.getGui());
        } catch (Throwable t) {
            off = true;
            MatterRebirth.LOG.warn("Animated mod list logo disabled: {}", t.toString());
        }
    }

    private static void update(GuiModList gui) throws Exception {
        if (selectedModF == null) {
            selectedModF = GuiModList.class.getDeclaredField("selectedMod");
            selectedModF.setAccessible(true);
            modInfoF = GuiModList.class.getDeclaredField("modInfo");
            modInfoF.setAccessible(true);
        }
        ModContainer mod = (ModContainer) selectedModF.get(gui);
        if (mod == null || !MatterRebirth.MOD_ID.equals(mod.getModId())) {
            return;
        }
        Object info = modInfoF.get(gui);
        if (info == null) {
            return;
        }
        if (logoPathF == null || logoPathF.getDeclaringClass() != info.getClass()) {
            logoPathF = info.getClass().getDeclaredField("logoPath");
            logoPathF.setAccessible(true);
        }
        ResourceLocation logo = (ResourceLocation) logoPathF.get(info);
        if (logo == null) {
            return;
        }
        ITextureObject tex = Minecraft.getMinecraft().getTextureManager().getTexture(logo);
        if (!(tex instanceof DynamicTexture)) {
            return;
        }
        DynamicTexture dyn = (DynamicTexture) tex;
        int[] data = dyn.getTextureData();
        if (data.length != SIZE * SIZE) {
            return; // не наш логотип (например, заменён ресурс-паком) — не трогаем
        }
        if (frames == null) {
            frames = load();
        }
        long t = Minecraft.getSystemTime() % ((long) FRAMES * FRAME_MS);
        int step = (int) (t * SUB / FRAME_MS);
        if (logo.equals(lastLogo) && step == lastStep) {
            return;
        }
        lastLogo = logo;
        lastStep = step;
        int f0 = step / SUB;
        int f1 = (f0 + 1) % FRAMES;
        float k = (step % SUB) / (float) SUB;
        int[] a = frames[f0], b = frames[f1];
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int c = mix(a[y * 16 + x], b[y * 16 + x], k);
                int row = y * SCALE * SIZE + x * SCALE;
                for (int dy = 0; dy < SCALE; dy++) {
                    int o = row + dy * SIZE;
                    for (int dx = 0; dx < SCALE; dx++) {
                        data[o + dx] = c;
                    }
                }
            }
        }
        dyn.updateDynamicTexture();
    }

    /** Как TextureAtlasSprite.interpolateColor: смешиваются цвета, прозрачность — от текущего кадра. */
    private static int mix(int c0, int c1, float k) {
        int r = Math.round(((c0 >> 16) & 255) * (1 - k) + ((c1 >> 16) & 255) * k);
        int g = Math.round(((c0 >> 8) & 255) * (1 - k) + ((c1 >> 8) & 255) * k);
        int bl = Math.round((c0 & 255) * (1 - k) + (c1 & 255) * k);
        return (c0 & 0xFF000000) | (r << 16) | (g << 8) | bl;
    }

    private static int[][] load() throws Exception {
        BufferedImage img;
        try (IResource res = Minecraft.getMinecraft().getResourceManager().getResource(STRIP);
             InputStream in = res.getInputStream()) {
            img = TextureUtil.readBufferedImage(in);
        }
        if (img.getWidth() != 16 || img.getHeight() != 16 * FRAMES) {
            throw new IllegalStateException("unexpected " + STRIP + " size " + img.getWidth() + "x" + img.getHeight());
        }
        int[][] out = new int[FRAMES][256];
        for (int f = 0; f < FRAMES; f++) {
            img.getRGB(0, f * 16, 16, 16, out[f], 0, 16);
        }
        return out;
    }
}
