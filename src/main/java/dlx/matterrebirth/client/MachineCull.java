package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Не рисовать то, чего камера видеть не может (Антон 18.12: «что не в кадре — не отрисовывается вовсе»). Машину вне поля
 * зрения игра чаще всего не передаёт сама, но не всегда: в прогоне 72 она каждый кадр отдавала 21 машину за спиной камеры
 * (они стояли в соседнем с камерой участке мира). Поэтому сначала — своя проверка коробки машины по матрицам кадра
 * (outOfView): точная, на процессоре, без задержки. Дальше — два случая, когда машина в поле зрения:
 *
 * 1. Камера за глухой задней стенкой. Стенка (z 14,5..16 модели) закрывает нутро капсулы целиком, если все лучи из
 *    камеры в нутро проходят через неё: углы нутра (x 0,5..15,5, y 2..30, z 0,5) из камеры проецируются на плоскость
 *    стенки внутрь её прямоугольника. Сбоку нутро видно через боковые стёкла — тогда рисуется. Считается на процессоре,
 *    без задержки. Не при развёртывании (ламели снаружи) и не в проходе теней шейдерпака (там «камера» — солнце).
 *
 * 2. Машина закрыта блоками (подземная база, стена). В точке линзы кадра (FieldOrder), когда непрозрачная часть кадра
 *    уже нарисована, видеокарта проверяет коробку машины, раздутую на 3 px: рисуется без записи цвета и глубины внутри
 *    запроса GL_SAMPLES_PASSED. Ответ читается, когда готов; «ни одной точки» — нутро машины не рисуется до следующего
 *    ответа, пока машина остаётся в кадре без перерыва (и ответ не старше LATE кадров). Машина вышла из кадра и вернулась —
 *    прежний ответ не в счёт, до нового она рисуется. Камера внутри коробки — видна без запроса.
 *    Запас в 3 px показывает коробку чуть раньше самой машины, когда та выходит из-за угла.
 *
 * Сбой запросов — они выключены до перезапуска игры, машины рисуются как раньше.
 */
@SideOnly(Side.CLIENT)
final class MachineCull {

    private MachineCull() {
    }

    static final int SHOWN = 0, BEHIND_BACK = 1, COVERED = 2, OUT_OF_VIEW = 3;
    /** Для /mrtest load: выключить одно из отсечений (сравнение кадрами по очереди). */
    static boolean backOff, queryOff, shadowOff;
    /**
     * Только для /mrtest load: в проход теней не рисуется нутро ни одной машины — потолок выигрыша от упрощённой тени
     * клона и проекторов (сравнение кадрами по очереди при машинах в кадре). У игрока всегда false.
     */
    static boolean shadowNone;
    /**
     * Дальше стольких блоков от глаз игрока нутро машины в проход теней не рисуется (Антон 25.12: «Убрать»). Прогон 76, 35
     * машин с паком: кадр 10,07 → 9,28 мс, на парных снимках разницы нет. Тень корпуса — модель блока, она остаётся.
     */
    static final float SHADOW_FAR = 12F;
    /** Действующий предел; 0 — предела нет (/mrtest load: сравнение кадрами по очереди и парные снимки). */
    static float shadowFar = SHADOW_FAR;
    private static final float GROW = 3F, NEAR = 2F;
    /**
     * Сколько верить последнему ответу, пока следующий в пути: FRESH кадров — всегда, до LATE кадров — если запросу не
     * больше LATE_NS. Было только 3 кадра: при 150 кадрах в секунду видеокарта отстаёт сильнее, ответ «закрыта» успевал
     * устареть, и невидимые машины то и дело рисовались целиком (прогон 72). Предел по времени — чтобы при малой частоте
     * кадров открывшаяся машина не появлялась с заметным опозданием.
     */
    private static final int FRESH = 3, LATE = 12;
    private static final long LATE_NS = 60_000_000L;
    /** Запас коробки машины в проверке поля зрения, px модели (полблока: полки ламелей при развёртывании, ореолы). */
    private static final float VIEW_PAD = 8F;

    private static final class Rec {
        TileReplicator te;
        int query;
        boolean waiting, visible = true, inside;
        long askedNs, answeredNs;
        long asked = -1, answered = -1, listed = -1, since, seen; // since — с какого кадра машина в списке без перерыва
        final float[] mv = new float[16];
    }

    private static final Map<TileReplicator, Rec> RECS = new HashMap<>();
    private static final List<Rec> FRAME = new ArrayList<>();
    private static long frameOf = -1, swept;
    private static final int[] FREE = new int[256];
    private static int freeN;
    private static boolean staged, failed, capsRead, capsOk;
    private static int program, uMvp, vao, vbo;
    private static final FloatBuffer MV = BufferUtils.createFloatBuffer(16), FB16 = BufferUtils.createFloatBuffer(16);
    private static final float[] PR = new float[16], MVP = new float[16], MV_A = new float[16], VIEW = new float[16];

    /** Для журнала теста: заходов отрисовщика — нарисовано / за задней стенкой / закрыто блоками; запросов, время. */
    static long dbgShown, dbgBack, dbgCovered, dbgQueries, dbgAnswers, dbgNs;
    /** Для журнала теста: заходов с машиной вне поля зрения; заходов, где «закрыта» не принято, потому что ответ устарел. */
    static long dbgOut, dbgLate;
    /** Для журнала теста: заходов прохода теней — нарисовано / пропущено (тень не может попасть в кадр). */
    static long dbgShadowDrawn, dbgShadowSkip;
    /** Для журнала теста: направление луча солнца из матрицы прохода теней (последнее прочитанное). */
    static float dbgLx, dbgLy, dbgLz;
    /** Проекция основного прохода прошлого кадра (точка линзы): прочитана ли. */
    private static boolean projRead;

    /** Сбой общего состояния OpenGL в точке линзы (EmitterLens.gl): запросы выключить. */
    static void off(Throwable t) {
        if (!failed) {
            failed = true;
            RenderDebug.always(null, "machine visibility queries are off until the game restarts (machines are drawn as before): " + t);
        }
    }

    static String status() {
        return !MRConfig.PERFORMANCE.skipHidden ? "skipHidden is off: every machine in view is drawn"
                : failed ? "visibility queries are OFF until the game restarts; the back wall check works" : "back wall check and visibility queries ok";
    }

    private static boolean queriesOk() {
        if (!capsRead) {
            capsRead = true;
            capsOk = GLContext.getCapabilities().OpenGL30;
        }
        return capsOk && !failed;
    }

    /**
     * Заход отрисовщика машины, матрица вида стоит на её модели (px); не в проходе теней. note — основной проход: машина
     * записывается на запрос видимости этого кадра. Ответ: рисовать, за задней стенкой или закрыта блоками.
     */
    static int check(TileReplicator te, float deploy, boolean note) {
        if (!MRConfig.PERFORMANCE.skipHidden) {
            return SHOWN;
        }
        MV.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, MV);
        float tx = MV.get(12), ty = MV.get(13), tz = MV.get(14);
        float cx = -col(0, tx, ty, tz), cy = -col(4, tx, ty, tz), cz = -col(8, tx, ty, tz);
        if (deploy < 0 && outOfView()) { // развёртывание рисуется всегда, см. ниже
            dbgOut++;
            return OUT_OF_VIEW;
        }
        if (!backOff && deploy < 0 && behind(cx, cy, cz)) {
            dbgBack++;
            return BEHIND_BACK; // запрос такой машине не нужен: вернётся в кадр — свежего ответа нет, нарисуется
        }
        if (!queryOff && queriesOk()) {
            long f = FieldOrder.frame();
            Rec r = RECS.get(te);
            if (note) {
                if (f != frameOf || staged) { // новый кадр или мир в этом кадре рисуют ещё раз
                    answers(); // ответы на запросы прошлого кадра — до первой машины этого: задержка ровно в кадр
                    FRAME.clear();
                    frameOf = f;
                    staged = false;
                }
                if (r == null) {
                    r = new Rec();
                    r.te = te;
                    RECS.put(te, r);
                }
                if (r.listed != f) {
                    if (r.listed != f - 1) {
                        r.since = f;
                    }
                    r.listed = f;
                    FRAME.add(r);
                }
                r.seen = f;
                MV.rewind();
                MV.get(r.mv);
                r.inside = cx > -GROW - NEAR && cx < 16 + GROW + NEAR && cy > -GROW - NEAR && cy < 32 + GROW + NEAR && cz > -GROW - NEAR && cz < 16 + GROW + NEAR;
            }
            // при развёртывании машина рисуется всегда: её отрисовщик считает кадры смены модели (TileReplicator.deployFrame)
            if (deploy < 0 && r != null && !r.visible && !r.inside && r.answered >= r.since) {
                if (r.answered >= f - FRESH || r.answered >= f - LATE && System.nanoTime() - r.answeredNs < LATE_NS) {
                    dbgCovered++;
                    return COVERED;
                }
                dbgLate++;
            }
        }
        dbgShown++;
        return SHOWN;
    }

    /**
     * Вся коробка машины (px модели, с запасом VIEW_PAD) по одну внешнюю сторону одной из плоскостей кадра. Матрица вида —
     * только что прочитанная MV (стоит на модели машины), проекция — текущая: угол обзора, приближение и покачивание
     * камеры учтены точно, задержки на кадр нет.
     */
    private static boolean outOfView() {
        FB16.clear();
        GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, FB16);
        FB16.get(MVP);
        MV.rewind();
        MV.get(MV_A);
        mul(MVP, MV_A, VIEW);
        boolean right = true, left = true, up = true, down = true, near = true;
        for (int i = 0; i < 8 && (right || left || up || down || near); i++) {
            float x = (i & 1) != 0 ? 16 + VIEW_PAD : -VIEW_PAD, y = (i & 2) != 0 ? 32 + VIEW_PAD : -VIEW_PAD, z = (i & 4) != 0 ? 16 + VIEW_PAD : -VIEW_PAD;
            float px = VIEW[0] * x + VIEW[4] * y + VIEW[8] * z + VIEW[12], py = VIEW[1] * x + VIEW[5] * y + VIEW[9] * z + VIEW[13],
                    pz = VIEW[2] * x + VIEW[6] * y + VIEW[10] * z + VIEW[14], pw = VIEW[3] * x + VIEW[7] * y + VIEW[11] * z + VIEW[15];
            right &= px > pw;
            left &= px < -pw;
            up &= py > pw;
            down &= py < -pw;
            near &= pz < -pw;
        }
        return right || left || up || down || near;
    }

    /** Готовые ответы на запросы машин списка кадра (не готов — подождёт точки линзы или следующего кадра). */
    private static void answers() {
        try {
            for (int i = 0, n = FRAME.size(); i < n; i++) {
                answer(FRAME.get(i));
            }
        } catch (Throwable t) {
            off(t);
        }
    }

    private static void answer(Rec r) {
        if (r.waiting && GL15.glGetQueryObjecti(r.query, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
            r.visible = GL15.glGetQueryObjecti(r.query, GL15.GL_QUERY_RESULT) != 0;
            r.answered = r.asked;
            r.answeredNs = r.askedNs;
            r.waiting = false;
            dbgAnswers++;
        }
    }

    private static float col(int at, float tx, float ty, float tz) {
        float a = MV.get(at), b = MV.get(at + 1), c = MV.get(at + 2);
        return (a * tx + b * ty + c * tz) / (a * a + b * b + c * c);
    }

    /** Камера (px модели) за задней стенкой так, что нутро капсулы закрыто стенкой целиком. */
    private static boolean behind(float cx, float cy, float cz) {
        if (cz < 16.5F) {
            return false;
        }
        float t = (cz - 14.5F) / (cz - 0.5F); // доля пути от камеры до ближних к лицу углов нутра, на которой плоскость стенки
        float xa = cx + (0.5F - cx) * t, xb = cx + (15.5F - cx) * t, ya = cy + (2F - cy) * t, yb = cy + (30F - cy) * t;
        return xa > 0.1F && xa < 15.9F && xb > 0.1F && xb < 15.9F && ya > 0.1F && ya < 31.9F && yb > 0.1F && yb < 31.9F;
    }

    // --- 3. Проход теней шейдерпака (Антон 18.12: «что не в кадре — не отрисовывается вовсе») ---

    /** Длина тени, которую ещё учитываем, блоки (солнце выше ~2° над горизонтом); запас коробки и раствора кадра. */
    private static final float SHADOW_LEN = 64F, BOX_PAD = 0.5F, FOV_K = 1.25F, FOV_PAD = 1F;
    private static final float[] PT = new float[48];

    /**
     * Заход прохода теней шейдерпака, матрица вида ещё не сдвинута на модель машины. Тень нутра машины (клон, проекторы,
     * лучи) может попасть в кадр, только если в поле зрения камеры заходит тело, которое машина заметает вдоль луча
     * солнца: коробка машины и та же коробка, сдвинутая на SHADOW_LEN блоков по лучу. Луч берётся из самой матрицы прохода
     * теней (её третья строка — направление взгляда «камеры теней»), поэтому наклон пути солнца у пака учтён сам. Поле
     * зрения — по взгляду игрока этого кадра и проекции основного прохода прошлого кадра (с запасом FOV_K и FOV_PAD:
     * покачивание камеры, смена угла обзора). Ответ true — нутро в проход теней не рисовать. Тень корпуса — модель блока,
     * её рисует игра, она остаётся всегда. Вид от третьего лица, нет данных или солнце у горизонта — рисовать.
     */
    static boolean shadowAway(TileReplicator te, float pt) {
        if (shadowNone) {
            dbgShadowSkip++;
            return true;
        }
        // предел дальности — до проверки поля зрения: он действует и при виде от третьего лица, и с выключенным skipHidden
        Entity eye = Minecraft.getMinecraft().getRenderViewEntity();
        if (shadowFar > 0 && !shadowOff && eye != null) {
            BlockPos c = te.getPos();
            double cx = c.getX() + 0.5 - (eye.lastTickPosX + (eye.posX - eye.lastTickPosX) * pt);
            double cy = c.getY() + 1 - (eye.lastTickPosY + (eye.posY - eye.lastTickPosY) * pt + eye.getEyeHeight());
            double cz = c.getZ() + 0.5 - (eye.lastTickPosZ + (eye.posZ - eye.lastTickPosZ) * pt);
            if (cx * cx + cy * cy + cz * cz > shadowFar * shadowFar) {
                dbgShadowSkip++;
                return true;
            }
        }
        if (!MRConfig.PERFORMANCE.skipHidden || shadowOff || !shadowView(pt)) {
            dbgShadowDrawn++;
            return false;
        }
        // 16 точек: углы коробки машины (два блока, с запасом) и они же, сдвинутые вдоль луча солнца
        BlockPos p = te.getPos();
        float x0 = (float) (p.getX() - sEx) - BOX_PAD, y0 = (float) (p.getY() - sEy) - BOX_PAD, z0 = (float) (p.getZ() - sEz) - BOX_PAD;
        float sx = 1 + 2 * BOX_PAD, sy = 2 + 2 * BOX_PAD, sz = 1 + 2 * BOX_PAD;
        for (int i = 0; i < 16; i++) {
            float k = i < 8 ? 0 : SHADOW_LEN;
            PT[i * 3] = x0 + ((i & 1) != 0 ? sx : 0) + sDx * k;
            PT[i * 3 + 1] = y0 + ((i & 2) != 0 ? sy : 0) + sDy * k;
            PT[i * 3 + 2] = z0 + ((i & 4) != 0 ? sz : 0) + sDz * k;
        }
        // вне кадра, если все точки по одну внешнюю сторону одной плоскости: за спиной, правее, левее, выше, ниже
        float fx = sF[0], fy = sF[1], fz = sF[2], rx = sR[0], rz = sR[2], ux = sU[0], uy = sU[1], uz = sU[2], tx = sTx, ty = sTy;
        boolean behind = true, right = true, left = true, up = true, down = true;
        for (int i = 0; i < 16 && (behind || right || left || up || down); i++) {
            float x = PT[i * 3], y = PT[i * 3 + 1], z = PT[i * 3 + 2];
            float a = x * fx + y * fy + z * fz, bx = x * rx + z * rz, by = x * ux + y * uy + z * uz;
            float hx = a * tx + FOV_PAD, hy = a * ty + FOV_PAD;
            behind &= a < -FOV_PAD;
            right &= bx > hx;
            left &= bx < -hx;
            up &= by > hy;
            down &= by < -hy;
        }
        if (behind || right || left || up || down) {
            dbgShadowSkip++;
            return true;
        }
        dbgShadowDrawn++;
        return false;
    }

    /**
     * Луч солнца и поле зрения игрока для прохода теней — один раз за кадр (FieldOrder.frame): матрица прохода теней и
     * взгляд игрока в пределах кадра одни и те же для всех машин. false — проверять нечего, рисовать (вид от третьего
     * лица, нет данных, солнце у горизонта).
     */
    private static long sFrame = -1;
    private static boolean sOk;
    private static double sEx, sEy, sEz;
    private static float sDx, sDy, sDz, sTx, sTy;
    private static final float[] sF = new float[3], sR = new float[3], sU = new float[3];

    private static boolean shadowView(float pt) {
        long fr = FieldOrder.frame();
        if (fr == sFrame) {
            return sOk;
        }
        sFrame = fr;
        sOk = false;
        Minecraft mc = Minecraft.getMinecraft();
        Entity e = mc.getRenderViewEntity();
        if (e == null || mc.gameSettings.thirdPersonView != 0) {
            return false;
        }
        MV.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, MV);
        float dx = -MV.get(2), dy = -MV.get(6), dz = -MV.get(10);
        float dl = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dl < 1e-4F) {
            return false;
        }
        dx /= dl;
        dy /= dl;
        dz /= dl;
        if (dy > 0) { // тень падает вниз; знак строки у разных паков может быть обратным
            dx = -dx;
            dy = -dy;
            dz = -dz;
        }
        dbgLx = dx;
        dbgLy = dy;
        dbgLz = dz;
        if (dy > -0.035F) { // солнце у горизонта: тень почти бесконечна
            return false;
        }
        sDx = dx;
        sDy = dy;
        sDz = dz;
        // камера: глаз и базис взгляда (как у игры: рыскание 0 — взгляд на юг, +z)
        sEx = e.lastTickPosX + (e.posX - e.lastTickPosX) * pt;
        sEy = e.lastTickPosY + (e.posY - e.lastTickPosY) * pt + e.getEyeHeight();
        sEz = e.lastTickPosZ + (e.posZ - e.lastTickPosZ) * pt;
        float yaw = (float) Math.toRadians(e.prevRotationYaw + (e.rotationYaw - e.prevRotationYaw) * pt),
                pitch = (float) Math.toRadians(e.prevRotationPitch + (e.rotationPitch - e.prevRotationPitch) * pt);
        float cp = (float) Math.cos(pitch), fx = -(float) Math.sin(yaw) * cp, fy = -(float) Math.sin(pitch), fz = (float) Math.cos(yaw) * cp;
        float rl = (float) Math.sqrt(fx * fx + fz * fz);
        if (rl < 1e-3F) { // взгляд отвесно: правое направление — по рысканию
            fx = -(float) Math.sin(yaw) * 1e-3F;
            fz = (float) Math.cos(yaw) * 1e-3F;
            rl = 1e-3F;
        }
        float rx = -fz / rl, rz = fx / rl;                      // правое = взгляд × верх (горизонтально)
        sF[0] = fx;
        sF[1] = fy;
        sF[2] = fz;
        sR[0] = rx;
        sR[1] = 0;
        sR[2] = rz;
        sU[0] = -rz * fy;                                       // верх кадра = правое × взгляд
        sU[1] = rz * fx - rx * fz;
        sU[2] = rx * fy;
        // раствор — не уже угла обзора из настроек: проекция прочитана в последнем кадре с машиной в поле зрения, и после
        // приближения (подзорная труба) она осталась бы узкой, а тени у края кадра пропадали бы до следующей машины в кадре
        float ty = (float) Math.tan(Math.toRadians(mc.gameSettings.fovSetting * 1.15F) / 2);
        float tx = ty * mc.displayWidth / Math.max(1, mc.displayHeight);
        if (projRead) {
            tx = Math.max(tx, Math.abs(1F / PR[0]));
            ty = Math.max(ty, Math.abs(1F / PR[5]));
        }
        sTx = tx * FOV_K;
        sTy = ty * FOV_K;
        sOk = true;
        return true;
    }

    /** Есть ли машины этого кадра, ждущие запроса (точка линзы ещё не пройдена). */
    static boolean waiting() {
        return !FRAME.isEmpty() && frameOf == FieldOrder.frame() && !staged && MRConfig.PERFORMANCE.skipHidden && queriesOk();
    }

    /**
     * Точка линзы кадра: ответы прошлых запросов и новые запросы машинам кадра. Вызывает EmitterLens.gl — он запомнил и
     * вернёт программу, массив вершин, буфер, проверку и запись глубины, отсечение граней; запись цвета возвращается
     * здесь (через GlStateManager: его кэш должен знать о смене). Рисуется в текущий буфер кадра — с его глубиной.
     */
    static void queries() {
        long t0 = System.nanoTime();
        staged = true;
        boolean masked = false;
        try {
            if (program == 0) {
                build();
            }
            FB16.clear();
            GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, FB16);
            FB16.get(PR);
            projRead = PR[0] != 0 && PR[5] != 0;
            GlStateManager.colorMask(false, false, false, false);
            masked = true;
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glDepthMask(false);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            long f = frameOf;
            for (int i = 0, n = FRAME.size(); i < n; i++) {
                Rec r = FRAME.get(i);
                answer(r);
                if (r.inside) {
                    r.visible = true;
                    r.answered = f;
                    continue;
                }
                if (r.waiting) {
                    continue; // прошлый ответ ещё не готов: второй запрос тем же объектом задавать нельзя
                }
                if (r.query == 0) {
                    r.query = freeN > 0 ? FREE[--freeN] : GL15.glGenQueries();
                }
                mul(PR, r.mv, MVP);
                FB16.clear();
                FB16.put(MVP).flip();
                OpenGlHelper.glUniformMatrix4(uMvp, false, FB16);
                GL15.glBeginQuery(GL15.GL_SAMPLES_PASSED, r.query);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 36);
                GL15.glEndQuery(GL15.GL_SAMPLES_PASSED);
                RenderDebug.drew();
                r.asked = f;
                r.askedNs = t0;
                r.waiting = true;
                dbgQueries++;
            }
            if (f - swept > 1200) {
                sweep(f);
            }
        } catch (Throwable t) {
            failed = true;
            RenderDebug.always(null, "machine visibility queries are off until the game restarts (machines are drawn as before): " + t);
        } finally {
            if (masked) {
                GlStateManager.colorMask(true, true, true, true);
            }
            dbgNs += System.nanoTime() - t0;
        }
    }

    /** Машины, которых давно нет в кадре и нет в мире: запись убрать, объект запроса — в запас. */
    private static void sweep(long f) {
        swept = f;
        for (Iterator<Rec> it = RECS.values().iterator(); it.hasNext(); ) {
            Rec r = it.next();
            if (f - r.seen > 1200 && (r.te.isInvalid() || r.te.getWorld() != net.minecraft.client.Minecraft.getMinecraft().world)) {
                if (r.query != 0 && !r.waiting && freeN < FREE.length) {
                    FREE[freeN++] = r.query; // объект запроса достанется следующей новой машине
                }
                it.remove();
            }
        }
    }

    /** out = a · b (матрицы OpenGL по столбцам). */
    private static void mul(float[] a, float[] b, float[] out) {
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                out[c * 4 + r] = a[r] * b[c * 4] + a[4 + r] * b[c * 4 + 1] + a[8 + r] * b[c * 4 + 2] + a[12 + r] * b[c * 4 + 3];
            }
        }
    }

    private static final String VS = "#version 120\nattribute vec3 aPos;\nuniform mat4 uMvp;\nvoid main(){\n gl_Position=uMvp*vec4(aPos,1.);\n}\n";
    private static final String FS = "#version 120\nvoid main(){\n gl_FragColor=vec4(1.);\n}\n";

    private static int shader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh, 2048);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException((type == GL20.GL_VERTEX_SHADER ? "vertex" : "fragment") + " shader did not compile: " + log.trim());
        }
        return sh;
    }

    private static int link(String vs, String fs) {
        int v = shader(GL20.GL_VERTEX_SHADER, vs), f;
        try {
            f = shader(GL20.GL_FRAGMENT_SHADER, fs);
        } catch (RuntimeException e) {
            GL20.glDeleteShader(v);
            throw e;
        }
        int p = GL20.glCreateProgram();
        GL20.glAttachShader(p, v);
        GL20.glAttachShader(p, f);
        GL20.glBindAttribLocation(p, 0, "aPos");
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetProgramInfoLog(p, 2048);
            GL20.glDeleteProgram(p);
            throw new IllegalStateException("program did not link: " + log.trim());
        }
        return p;
    }

    /** Программа коробки и её 12 треугольников (px модели, раздута на GROW). Привязки вернёт EmitterLens.gl. */
    private static void build() {
        int p;
        String variant = "120";
        try {
            p = link(VS, FS);
        } catch (IllegalStateException e) {
            p = link(FieldLens.core(VS, true), FieldLens.core(FS, false));
            variant = "330 core";
        }
        uMvp = GL20.glGetUniformLocation(p, "uMvp");
        float x0 = -GROW, x1 = 16 + GROW, y0 = -GROW, y1 = 32 + GROW, z0 = -GROW, z1 = 16 + GROW;
        float[][] q = {
                {x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0}, {x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1},
                {x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0}, {x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0},
                {x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1}, {x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1}};
        FloatBuffer b = BufferUtils.createFloatBuffer(36 * 3);
        int[] tri = {0, 1, 2, 0, 2, 3};
        for (float[] face : q) {
            for (int k : tri) {
                b.put(face, k * 3, 3);
            }
        }
        b.flip();
        vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(vao);
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, b, GL15.GL_STATIC_DRAW);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 12, 0L);
        program = p;
        RenderDebug.always(null, "machine visibility queries: program built, GLSL " + variant + ", matrix uniform " + uMvp);
    }
}
