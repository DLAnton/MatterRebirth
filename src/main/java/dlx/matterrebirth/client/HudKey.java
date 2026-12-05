package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.network.HudModeMessage;
import dlx.matterrebirth.network.MRNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 6д-3, клавиша HUD (Антон 02.12): та же комбинация, что у IC2 (клавиша IC2 «Alt» + клавиша HUD, по умолчанию Alt+X),
 * но короткое нажатие (меньше 0,3 с) переключает режим при отпускании, а удержание режим не меняет — оно для
 * полноэкранной «Нейросвязи»: в нейрошлеме через openMs() открывается NeuroScreen. Комбинация начинается, когда клавиша HUD нажата при зажатом Alt; дальше считается,
 * пока зажата клавиша HUD. Свои привязки не заводятся: берутся привязки IC2 из настроек управления.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class HudKey {

    /** Короче — короткое нажатие, дольше — удержание (Антон 02.12). */
    public static final long SHORT_MS = 300;
    /** Удержание, после которого открывается полноэкранная «Нейросвязь»: из настроек, 0,5–2 с (PLAN, шаг 4г). */
    public static long openMs() {
        return Math.round(Math.max(0.5, Math.min(2, MRConfig.CLIENT.fullscreenHold)) * 1000);
    }

    private static KeyBinding alt, hud;
    private static boolean searched;
    private static boolean down;
    private static long pressedAt;
    /** Автотест: нажатие «как будто» до этого времени (тот же путь, что у настоящей клавиши). */
    private static long simulatedUntil;
    private static boolean simulatedAlt;
    /** Экран открыт удержанием — новое нажатие только после того, как клавишу HUD отпустят. */
    private static boolean waitRelease;

    private HudKey() {
    }

    /** Автотест (HudTest): зажать комбинацию на holdMs мс, начиная с текущего тика. */
    public static void simulate(long holdMs) {
        simulatedUntil = Minecraft.getSystemTime() + holdMs;
        simulatedAlt = true;
    }

    /** Сколько уже держится комбинация, мс; 0 — не зажата. Для заливки надписи при удержании (HelmetHud). */
    public static long heldMs() {
        return down ? Minecraft.getSystemTime() - pressedAt : 0;
    }

    private static void find() {
        searched = true;
        for (KeyBinding k : Minecraft.getMinecraft().gameSettings.keyBindings) {
            if ("IC2".equals(k.getKeyCategory())) {
                if ("ALT Key".equals(k.getKeyDescription())) {
                    alt = k;
                } else if ("Hub Expand Key".equals(k.getKeyDescription())) {
                    hud = k;
                }
            }
        }
        if (alt == null || hud == null) {
            MatterRebirth.LOG.warn("HUD key: IC2 key bindings not found (ALT Key {}, Hub Expand Key {})", alt != null, hud != null);
        }
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (!searched) {
            find();
        }
        long now = Minecraft.getSystemTime();
        boolean sim = now < simulatedUntil;
        if (waitRelease) {
            waitRelease = sim || hud != null && GameSettings.isKeyDown(hud);
            return;
        }
        // как у IC2: клавиши читаются только в мире без открытого экрана
        boolean inWorld = mc.player != null && mc.currentScreen == null;
        boolean hudDown = inWorld && (sim || hud != null && GameSettings.isKeyDown(hud));
        boolean altDown = inWorld && (sim && simulatedAlt || alt != null && GameSettings.isKeyDown(alt));
        if (!down) {
            if (hudDown && altDown) {
                down = true;
                pressedAt = now;
            }
            return;
        }
        if (hudDown) {
            long held = now - pressedAt;
            if (held >= openMs() && NeuroLink.isNeuroHelmet(HudModes.hudHelmet(mc.player)) && NeuroPanel.ready()) {
                down = false;
                waitRelease = true;
                MatterRebirth.LOG.info("[MR-hud] fullscreen opened after {} ms", held);
                mc.displayGuiScreen(new NeuroScreen());
            }
            return;
        }
        down = false;
        long held = now - pressedAt;
        if (!inWorld) {
            return; // открылся экран или мир закрыт — не нажатие
        }
        if (held < SHORT_MS && !HudModes.hudHelmet(mc.player).isEmpty()) {
            MRNetwork.CHANNEL.sendToServer(new HudModeMessage());
        }
        MatterRebirth.LOG.info("[MR-hud] key released after {} ms: {}", held, held < SHORT_MS ? "short press, mode switch" : "hold, mode kept");
    }
}
