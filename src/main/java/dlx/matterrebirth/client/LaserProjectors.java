package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IReloadableResourceManager;
import org.lwjgl.opengl.GL11;

/**
 * Лазерные проекторы в камере (шаг 5з, раскадровка «Рождение клона», утверждено Антоном 18–20.11): по 2 на каждый из
 * 4 углов. Передние — в гнёздах во внутренних углах передних стоек (выходят по диагонали), задние — в нишах задней
 * стенки (выходят вдоль глубины). Пазы и гнёзда — в модели блока (tools/replicator/gen_models.py), здесь — сами
 * проекторы и лучи. Выдвинутый проектор едет в пазу: у передних угол корпуса сидит в пазу стойки, у задних корпус
 * утоплен в стенку на 0,3 пикселя (Антон 21.11: на штанге проектор «висел в воздухе»), линза снаружи.
 *
 * Поведение — по облику машины, который уже приходит клиенту (свет колец, стадия, текущая стадия, распад):
 * рост начат (или линия роста уже идёт) и стадия ниже кожи — проекторы за 0,3 с выдвигаются по очереди; 0,6 с стоят
 * без лучей у высоты, откуда пойдёт волна стадии (калибровка, Антон 22.11: пучок в одну точку и спуск к низу рейки на
 * старте лишние; фиксированное время, не по высоте среза — Антон 21.11), дальше ведут лучи по фронту волны растущего
 * слоя, как в раскадровке (CloneRenderer.laserTarget — в той же системе координат, что клон): скелет — по срезу, нервы
 * — от головы вниз, сосуды — от сердца вверх (верхние) и вниз (нижние), мышцы — по печатаемым вокселям, как остальные
 * слои (без дерева печати — каждый проектор по спирали своей части, пока она растёт, иначе луч погашен и проектор стоит
 * у её начала или конца), катаясь по рейке:
 * верхний на 2,4 пикселя выше цели, нижний на 2,4 ниже. Рост — бирюзовые лучи, откат — цвета перелива. Пауза, ожидание
 * UU, диапауза, мало EU — лучи гаснут, линзы «готова», проекторы стоят где были. Кожа, готовый, погибший, корзина, пустая
 * машина без энергии — проекторы встают напротив гнезда и заезжают в него. Возврат в гнёзда — с задержкой 1 с, чтобы
 * скачущее питание не дёргало проекторы туда-обратно.
 *
 * Оптимизация: в покое все 8 проекторов — один готовый список отображения (один вызов на машину); в работе проекторы
 * — один буфер на машину (108 граней: корпус со скосом 9, у задних 8 — без грани в стенке, линза 5; в гнезде 92 —
 * без граней, упёртых в стенки гнезда), лучи — один буфер в прозрачном проходе
 * (после UU и стекла, без записи глубины — сквозь корпус не светят); без лучей прозрачный проход для машины не
 * вызывается вовсе. Каждый кадр — без выделения памяти; координаты атласа — раз до F3+T. Ничего не рисуется, когда
 * машина вне экрана:
 * отрисовщик вызывается только для видимых машин.
 */
final class LaserProjectors {

    /** Углы: 0 передний правый, 1 передний левый, 2 задний правый, 3 задний левый (координаты модели, лицо — z = 0). */
    private static final float[] CX = {1.5F, 14.5F, 1.5F, 14.5F}, CZ = {1.5F, 1.5F, 14.5F, 14.5F};
    private static final float[] IN_X = {1, -1, 1, -1}, IN_Z = {1, 1, -1, -1};
    /** Выход из гнезда по x: передние — по диагонали, задние — только вдоль глубины. */
    private static final float[] M_X = {1, -1, 0, 0};
    private static final float DOCK_LO = 6.6F, DOCK_HI = 27.4F;
    /**
     * Режим цели проектора: в гнездо, калибровка, точка луча, стоянка у части (−1 от laserTarget), стоит на месте, ждёт
     * у начала волны. Скорость цели переносится на проектор, только пока режим тот же и цель сдвинулась не дальше
     * FOLLOW_MAX пикселей за кадр (Антон 22.11: проекторы улетали с рейки и мигали — рывки при смене режима копились).
     */
    private static final int MODE_DOCK = 0, MODE_CALIB = 1, MODE_BEAM = 2, MODE_PARK = 3, MODE_HOLD = 4, MODE_START = 5;
    private static final float FOLLOW_MAX = 1.5F;
    /** Сглаживание скорости цели и подтяжка к цели рядом с ней (1/с). */
    private static final float VEL_RATE = 3, NEAR_RATE = 4;
    private static final float BODY = 0.45F;
    /**
     * Наименьшее расстояние между центрами верхнего и нижнего проектора одной рейки: корпус 2·BODY и зазор 0,1 (Антон
     * 23.11: на некоторых стадиях проекторы одной рейки проходили друг сквозь друга).
     */
    private static final float RAIL_GAP = 2 * BODY + 0.1F;
    /**
     * Облик «Скошенная оправа» (вариант А, Антон 22.11: лаконично и легко): ребро корпуса к центру камеры срезано
     * плоскостью на CHAMFER от центра по диагонали (скос кончается в CH_K от центра по каждой оси), на скосе — линза в
     * рамке, сверху три щели радиатора (текстура replicator_projector). Ход, пазы и гнёзда — прежние.
     */
    private static final float CHAMFER = 0.36F, CH_K = CHAMFER * (float) Math.sqrt(2) - BODY;
    private static final float LENS_W = 0.15F, LENS_H = 0.13F, LENS_D = 0.03F, LENS_AT = CHAMFER + 0.01F;
    /** Центр линзы от центра корпуса по x и по z (откуда идёт луч). */
    private static final float LENS_OUT = LENS_AT * (float) Math.sqrt(0.5);
    /**
     * Тайминги (с): выдвижение 0,25 + 0,015 на угол — все снаружи за 0,3 с от начала роста (Антон 21.11: на ускорении
     * выходили, когда скелет уже рос). Калибровка (без лучей, проекторы встают к началу волны) — CALIB после выдвижения, дальше сразу слежение.
     * MOVE_HOLD — сколько после последнего сдвига линии роста она считается идущей (облик с сервера приходит на 0,5 с
     * позже самого роста).
     */
    private static final float EXTEND = 0.25F, STAGGER = 0.015F, DOCK_DELAY = 1.0F, MOVE_HOLD = 0.3F, CALIB = 0.6F;
    /** Конец калибровки от начала выдвижения: последний угол выдвинут, плюс CALIB. */
    private static final float CALIB_END = EXTEND + 3 * STAGGER + CALIB;
    /**
     * Цвет корпуса: в раскадровке side_lower с 9aa4a8 без затенения; в игре грани затенены (0,5–0,8) и стоят за UU и
     * стеклом — 9aa4a8 выходил почти чёрным, поэтому светлее (cdd7d8, как светлая часть паза).
     */
    private static final int LENS_OFF = 0x24413F, LENS_READY = 0x3F7C7A, LENS_LIT = 0x8FF0F0;
    private static final int CORE = 0xE8FFFF, HALO = 0x5FD8DC, SPOT = 0x9FF4F4;

    private static int dockedList = -1;
    /**
     * Рабочие массивы отрисовки — общие (всё рисуется в потоке клиента по одной машине), чтобы за кадр не создавать
     * сотни мелких массивов: цель луча, углы линзы, оси луча.
     */
    private static final float[] TARGET = new float[3];
    /** Скачок цели луча (пиксели модели), который не повторять мгновенно, и скорость ведения к новой цели (1/с). */
    private static final float JUMP = 1.5F, SWEEP = 18;
    private static final float[][] LENS_C = new float[8][3];
    private static final float[][] AXES = new float[2][3];
    /** Вершины ромбов пятна: 3 осевые плоскости по 4 вершины, единичный радиус. */
    private static final float[][][] SPOT_TIPS = {
            {{1, 0, 0}, {0, 1, 0}, {-1, 0, 0}, {0, -1, 0}},
            {{0, 1, 0}, {0, 0, 1}, {0, -1, 0}, {0, 0, -1}},
            {{1, 0, 0}, {0, 0, 1}, {-1, 0, 0}, {0, 0, -1}}};

    private LaserProjectors() {
    }

    private static final class Projector {
        float sy, out, wantPrev = Float.NaN;
        /** Сглаженная скорость цели по рейке (пиксели/с): с ней проектор идёт вровень с линией, не повторяя скачков. */
        float vel;
        /** Откуда взята прошлая цель (MODE_*): ведение «с её скоростью» — только в том же режиме. */
        int mode = -1;
        final float[] st = new float[3];
        boolean stOk, on;
        /**
         * Луч виден: из того места, где линза сейчас, он не проходит сквозь тело (23.11: на переезде к цели, при
         * стыковке и на паузе луч гаснет, а не идёт сквозь руку). Ведение (on, st) при этом не прерывается.
         */
        boolean show;
        /** Выбранный воксель печати: держится, пока не напечатан и не сменился слот выбора (CloneRenderer.voxelTarget). */
        final float[] hold = {Float.NaN, 0, 0, 0, 0, 0, 0};
        /** Цель — настоящий печатаемый воксель (вспышка под лучом), его центр в координатах машины. */
        boolean vox;
        final float[] vt = new float[3];
        /** Отладка (RenderDebug): прошлый шаг по рейке, смены направления за секунду. */
        float dbgDy;
        int dbgRev;
        /** Сколько секунд фронт пропал, а луч держится в прошлой точке (не дольше LOST_HOLD). */
        float lostFor;
        /** Отладка: воксель под лучом в прошлом кадре (смена — новый воксель). */
        final float[] dbgVt = {Float.NaN, 0, 0};
        /** Отладка: сколько секунд видимый конец луча стоит на месте, пока линия роста движется (залипание). */
        float dbgStill;
    }

    private static final class State {
        /** Кадр экрана (FieldOrder.frame), в котором положения уже обновлены. */
        long frame = -1;
        long last;
        boolean out;
        float since, offFor;
        /** Линия роста: прошлое значение, стадия, сколько секунд не сдвигалась. */
        float prevF = Float.NaN, still = 99;
        int prevStage = -1;
        boolean anyOut;
        boolean anyBeam;
        int beamRgb;
        final Projector[] p = new Projector[8];
        /** Вершины выдвинутых проекторов прошлой сборки и то, из чего они собраны (высота, выдвижение, цвет линзы × 8; атлас). */
        int[] solid;
        final int[] solidKey = new int[24];
        int solidEpoch = -1;
        /** Отладка (RenderDebug): счётчики за секунду и за стадию, этапы выдвижения и калибровки. */
        final Dbg sec = new Dbg(), run = new Dbg();
        long dbgSecStart;
        /** Отладка: сколько секунд игра на паузе (движение считается после PAUSE_SETTLE — проектор доезжает плавно). */
        float pausedFor;
        boolean dbgCalib, dbgAllOut, dbgOut, dbgDocked = true;
        float dbgOutAt;
        int dbgStage = -1;

        State() {
            for (int i = 0; i < 8; i++) {
                p[i] = new Projector();
                p[i].sy = dock(i);
            }
        }
    }

    /** Отладка: рывки, упоры в концы рейки, пропадания фронта, лучи сквозь тело. */
    private static final class Dbg {
        int frames, clamps, lost, maxRev, pushes, maxDyAt = -1;
        /** maxDyMs — длина кадра с наибольшим шагом: шаг в долгом кадре (сборка сеток) — следствие задержки, не рывок слежения. */
        float maxDy, maxDyMs;
        /**
         * Журнал для проверки без глаз (Антон 23.11): кадры, когда пара на рейке всё же ближе RAIL_GAP (должно быть 0),
         * и наименьший зазор между центрами; кадры луча не в печатаемый воксель (в начале стадии, на мышцах); смены
         * вокселя под лучом и время луча на вокселях (среднее удержание); кадры паузы и наибольший сдвиг проектора и
         * конца луча за кадр паузы (должны стоять).
         */
        int overlaps, offVox, voxSwitches, paused;
        float minGap = 99, voxTime, pauseDy, pauseBeam;
        /**
         * Залипание (Антон 25.11: в журнал — измеренный результат, а не намерение): кадры, когда видимый конец луча
         * стоит на месте дольше STUCK, хотя рост (или откат) идёт и игра не на паузе; наибольшее такое время.
         * Законное удержание на вокселе — около 0,1 с, и конец луча качается вместе с клоном.
         */
        int stuck;
        float maxStill;
        final int[] cross = new int[8];
        final String[] crossPart = new String[8];

        void add(Dbg o) {
            frames += o.frames;
            clamps += o.clamps;
            pushes += o.pushes;
            lost += o.lost;
            maxRev = Math.max(maxRev, o.maxRev);
            overlaps += o.overlaps;
            offVox += o.offVox;
            voxSwitches += o.voxSwitches;
            paused += o.paused;
            stuck += o.stuck;
            maxStill = Math.max(maxStill, o.maxStill);
            minGap = Math.min(minGap, o.minGap);
            voxTime += o.voxTime;
            pauseDy = Math.max(pauseDy, o.pauseDy);
            pauseBeam = Math.max(pauseBeam, o.pauseBeam);
            if (o.maxDy > maxDy) {
                maxDy = o.maxDy;
                maxDyAt = o.maxDyAt;
                maxDyMs = o.maxDyMs;
            }
            for (int i = 0; i < 8; i++) {
                cross[i] += o.cross[i];
                if (o.crossPart[i] != null) {
                    crossPart[i] = o.crossPart[i];
                }
            }
        }

        void clear() {
            frames = clamps = lost = maxRev = pushes = 0;
            overlaps = offVox = voxSwitches = paused = stuck = 0;
            minGap = 99;
            voxTime = pauseDy = pauseBeam = maxStill = 0;
            maxDyAt = -1;
            maxDy = maxDyMs = 0;
            java.util.Arrays.fill(cross, 0);
            java.util.Arrays.fill(crossPart, null);
        }

        boolean abnormal() {
            return clamps > 0 || maxRev > 6 || maxDy > FOLLOW_MAX || lost * 4 > frames * 8 || crossings() > 0
                    || overlaps > 0 || offVox > 0 || pauseDy > 0.05F || pauseBeam > 0.05F || stuck > 0;
        }

        int crossings() {
            int n = 0;
            for (int c : cross) {
                n += c;
            }
            return n;
        }

        String text() {
            StringBuilder b = new StringBuilder();
            b.append(frames).append(" frames, max step ").append(String.format("%.2f", maxDy)).append(" px")
                    .append(maxDyAt >= 0 ? String.format(" (p%d, frame %.0f ms)", maxDyAt, maxDyMs) : "").append(", max reversals/s ").append(maxRev)
                    .append(", rail clamps ").append(clamps).append(", pair pushes ").append(pushes)
                    .append(", front lost ").append(lost).append(" projector-frames")
                    .append(", pair overlaps ").append(overlaps)
                    .append(minGap < 99 ? String.format(" (min gap %.2f, need %.2f)", minGap, RAIL_GAP) : "")
                    .append(", beams not on a print voxel ").append(offVox).append(" projector-frames")
                    .append(", beams stuck >").append(String.format("%.1f", STUCK)).append(" s ").append(stuck)
                    .append(" projector-frames").append(maxStill > 0 ? String.format(" (longest still beam end %.2f s)", maxStill) : "")
                    .append(voxSwitches > 0 ? String.format(", voxel hold avg %.0f ms (%d switches)", voxTime * 1000 / voxSwitches, voxSwitches) : "")
                    .append(paused > 0 ? String.format(", paused %d frames (after the first %.1f s): max projector step %.3f px, max beam end move %.3f px",
                            paused, PAUSE_SETTLE, pauseDy, pauseBeam) : "");
            b.append(", beams hidden behind body: ");
            if (crossings() == 0) {
                b.append("none");
            } else {
                for (int i = 0; i < 8; i++) {
                    if (cross[i] > 0) {
                        b.append('p').append(i).append(' ').append(crossPart[i]).append(' ').append(cross[i]).append("f ");
                    }
                }
            }
            return b.toString().trim();
        }
    }

    private static final String MODE_CH = "DCBPHS";
    /** Сколько луч держится в прошлой точке, когда фронт пропал (с): дольше — гаснет, проектор едет к началу волны. */
    private static final float LOST_HOLD = 0.25F;
    /** Отладка: конец луча стоит дольше этого (с) при идущем росте — залипание (LOST_HOLD 0,25 с плюс кадр — ещё не оно). */
    private static final float STUCK = 0.4F;
    /** Отладка: с какой секунды паузы проекторы и лучи должны стоять (раньше — плавный доезд к цели). */
    private static final float PAUSE_SETTLE = 0.5F;

    private static float dock(int i) {
        return i % 2 == 0 ? DOCK_HI : DOCK_LO;
    }

    private static State state(TileReplicator te) {
        if (!(te.laserState instanceof State)) {
            te.laserState = new State();
        }
        return (State) te.laserState;
    }

    /**
     * Должны ли проекторы быть снаружи: рост начат, стадия ниже кожи, есть энергия, клон не погиб; настройка включена.
     * moving — линия роста идёт прямо сейчас: выдвигаться сразу, не дожидаясь облика с сервера.
     */
    /** Машина дальше подробной отрисовки (раздел «Производительность»): ставит RenderReplicator перед renderSolid. */
    static boolean far;

    private static boolean wantOut(TileReplicator te, boolean moving) {
        return MRConfig.PERFORMANCE.laserProjectors && te.getStage() < SKIN && !te.isDecaying()
                && (moving || te.getLookCurrent() && te.getLookStage() < SKIN && te.getLookLight() != BlockReplicator.Light.OFF);
    }

    /** Номер стадии «Кожа» (последняя): на ней проекторы убраны. */
    private static final int SKIN = TileReplicator.STAGES - 1;

    private static float smooth(float x) {
        x = Math.max(0, Math.min(1, x));
        return x * x * (3 - 2 * x);
    }

    private static float tri(float x) {
        x -= (float) Math.floor(x);
        return x < 0.5F ? x * 2 : 2 - x * 2;
    }

    /**
     * Высота проектора у места, откуда пойдёт волна растущей стадии (CloneRenderer.waveOrigin): верхний на 2,4 пикселя
     * выше, нижний на 2,4 ниже, в пределах рейки; tmp — рабочий массив.
     */
    private static float startY(TileReplicator te, float partialTicks, boolean hi, float ylo, float yhi, float[] tmp) {
        CloneRenderer.waveOrigin(te, partialTicks, tmp);
        return Math.max(ylo, Math.min(yhi, tmp[1] + (hi ? 2.4F : -2.4F)));
    }

    /** Обновить положения (раз за кадр, в основном проходе). */
    private static void update(TileReplicator te, State s, float partialTicks) {
        long fr = FieldOrder.frame();
        if (s.frame == fr) {
            // второй проход того же кадра (карта теней пака, потом основной): положения те же. Прогон 57: шаг шёл в
            // каждом проходе по своему времени, проекторы между проходами сдвигались на доли пикселя, и готовые
            // вершины первого прохода во втором не годились (собрано 60 раз за кадр, взято готовыми 0)
            return;
        }
        s.frame = fr;
        long now = System.nanoTime();
        float dt = s.last == 0 ? -1 : (now - s.last) / 1e9F;
        s.last = now;
        float rawDt = dt;
        boolean snap = !(dt > 0 && dt < 0.25F); // первый кадр или машина долго была вне экрана — сразу на место
        if (snap) {
            dt = 0;
        }
        // долгий кадр (сборка кусочков на старте стадии — до 0,2 с) не превращается в рывок: шаг не длиннее 1/20 с
        // (журнал 22.11: скачок 9,7 пикселя на старте сосудов)
        dt = Math.min(dt, 0.05F);
        float f = te.getShownGrowth(partialTicks);
        if (te.getStage() == s.prevStage && !Float.isNaN(s.prevF) && Math.abs(f - s.prevF) > 1e-6F) {
            s.still = 0;
        } else {
            s.still += dt;
        }
        s.prevF = f;
        if (te.getStage() != s.prevStage) {
            // новая стадия: прежняя точка луча — на прошлом слое; лучи заново от начала волны новой стадии
            for (Projector p : s.p) {
                p.stOk = false;
                p.hold[0] = Float.NaN;
            }
        }
        s.prevStage = te.getStage();
        boolean moving = !snap && s.still < MOVE_HOLD;
        // 5н-2 (раскадровка «Распад клона»): при откате печати нет — лучей нет, проекторы уходят в гнёзда; ткань
        // рассыпается сама. С выключенным «Распад вокселями» — как до 5н (лучи цвета отката).
        boolean idleRollback = MRConfig.PERFORMANCE.cloneDissolve
                && (te.getLookLight() == BlockReplicator.Light.ROLLBACK || te.getLookRollback());
        boolean want = wantOut(te, moving) && !idleRollback;
        if (want) {
            s.offFor = 0;
            if (!s.out) {
                s.out = true;
                s.since = 0;
            }
        } else if (s.out) {
            s.offFor += dt;
            if (snap || s.offFor >= DOCK_DELAY) {
                s.out = false;
            }
        }
        if (s.out) {
            s.since += dt;
            if (snap) {
                s.since = Math.max(s.since, CALIB_END); // машина попала в кадр посреди роста — без калибровки
            }
        }
        BlockReplicator.Light light = te.getLookLight();
        // лучи — пока рост или откат по облику, а также пока линия идёт (облик ещё не пришёл): цвет по откату
        boolean rollback = light == BlockReplicator.Light.ROLLBACK || te.getLookRollback();
        // дальше подробной отрисовки лучей нет: проекторы стоят снаружи, поиск вокселей и проверка лучей не считаются
        boolean beams = !far && !idleRollback
                && (light == BlockReplicator.Light.GROW || light == BlockReplicator.Light.ROLLBACK || moving);
        s.beamRgb = rollback ? Shimmer.color(te.getWorld()) : -1;
        boolean calib = s.out && s.since < CALIB_END; // калибровка: фиксированные 0,6 с после выдвижения
        float t = (te.getWorld().getTotalWorldTime() + partialTicks) / 20F;
        float ky = snap ? 1 : 1 - (float) Math.exp(-dt * 4);
        float[] target = TARGET;
        s.anyOut = false;
        s.anyBeam = false;
        boolean dbg = RenderDebug.on();
        StringBuilder modes = dbg ? new StringBuilder(8) : null;
        boolean paused = dbg && Minecraft.getMinecraft().isGamePaused();
        s.pausedFor = paused ? s.pausedFor + dt : 0;
        if (dbg && !snap) {
            s.sec.frames++;
            if (paused) {
                s.sec.paused++;
            }
        }
        for (int i = 0; i < 8; i++) {
            Projector p = s.p[i];
            int ci = i / 2;
            boolean hi = i % 2 == 0;
            float dock = dock(i);
            float ylo = hi ? DOCK_LO + 1.4F : DOCK_LO, yhi = hi ? DOCK_HI : DOCK_HI - 1.4F;
            float want_y = p.sy, sy0 = p.sy;
            int mode = MODE_HOLD;
            boolean lost = false;
            boolean hasTarget = false;
            if (s.out) {
                if (snap) {
                    p.out = 1;
                } else if (s.since - ci * STAGGER > 0) {
                    p.out = Math.min(1, p.out + dt / EXTEND);
                }
                if (calib) {
                    // калибровка — без лучей (Антон 22.11: пучок в одну точку на старте лишний): проекторы только
                    // встают на высоту, откуда пойдёт волна стадии (мозг, сердце, позвоночник, середина туловища),
                    // верхний чуть выше, нижний чуть ниже, — а не к низу рейки (печать нервов начинается сверху)
                    want_y = startY(te, partialTicks, hi, ylo, yhi, target);
                    mode = MODE_CALIB;
                } else if (beams) {
                    float ph = i + (((i * 0.29F) % 1) * 0.7F + 0.3F * tri(t * 0.75F + i * 0.31F)) / 3.7F;
                    float d = reach(ci, smooth(p.out)); // линза — как у луча в renderBeams
                    // на входе — прошлая точка луча (поиск вокселя рядом с ней), NaN — луча не было
                    if (p.stOk) {
                        System.arraycopy(p.st, 0, target, 0, 3);
                    } else {
                        target[0] = Float.NaN;
                    }
                    long g0 = timed ? System.nanoTime() : 0;
                    int r = CloneRenderer.laserTarget(te, partialTicks, ph, i, CX[ci], CZ[ci],
                            CX[ci] + M_X[ci] * d + IN_X[ci] * LENS_OUT, p.sy, CZ[ci] + IN_Z[ci] * d + IN_Z[ci] * LENS_OUT, target,
                            p.hold);
                    if (timed) {
                        dbgTargetNs += System.nanoTime() - g0;
                    }
                    p.vox = r == 2;
                    if (p.vox) {
                        System.arraycopy(target, 0, p.vt, 0, 3);
                    }
                    if (r != 0) {
                        p.lostFor = 0;
                        // −1: мышца этой части сейчас не растёт — проектор едет к её точке, луч погашен
                        hasTarget = r > 0;
                        want_y = Math.max(ylo, Math.min(yhi, target[1] + (hi ? 2.4F : -2.4F)));
                        mode = r > 0 ? MODE_BEAM : MODE_PARK;
                    } else if (p.stOk && p.lostFor < LOST_HOLD) {
                        // фронт на миг пропал: луч там, где был, проектор стоит. Не дольше LOST_HOLD: в конце отката
                        // (Антон 23.11: «при откате наблюдались залипания лазера») у корня дерева печати вокселей со
                        // стороны половины проекторов нет секундами — луч висел в последней точке
                        p.lostFor += dt;
                        System.arraycopy(p.st, 0, target, 0, 3);
                        hasTarget = true;
                        lost = true; // в журнале — тот же луч (B), режим ведения — прежний HOLD
                        if (dbg) {
                            s.sec.lost++;
                        }
                    } else {
                        // слоя на линии ещё нет (начало стадии): луч погашен, а не в пол площадки (Антон 22.11),
                        // проектор ждёт у места, откуда пойдёт волна
                        want_y = startY(te, partialTicks, hi, ylo, yhi, target);
                        mode = MODE_START;
                    }
                }
            } else {
                want_y = dock;
                mode = MODE_DOCK;
                if (Math.abs(p.sy - dock) < 0.05F) {
                    p.sy = dock;
                    p.out = snap ? 0 : Math.max(0, p.out - dt / EXTEND);
                }
            }
            if (Float.isNaN(want_y) || Float.isNaN(p.sy)) { // точка не нашлась — стоять, а не уехать в никуда
                if (dbg) {
                    RenderDebug.event(te, "projector p" + i + ": NaN " + (Float.isNaN(p.sy) ? "position" : "target")
                            + " in mode " + MODE_CH.charAt(mode) + ", held");
                }
                p.sy = Float.isNaN(p.sy) ? dock : p.sy;
                want_y = p.sy;
                mode = MODE_HOLD;
            }
            // по рейке едет только полностью выдвинутый проектор; в гнездо заезжает, только встав напротив него
            if (p.out > 0.98F || snap) {
                // рядом с целью — плотно за линией роста (на ускорении она идёт быстро), далеко (переезд, смена
                // стадии) — быстрее прежнего, но плавно (Антон 21.11: на повышенных скоростях не успевали)
                boolean near = Math.abs(want_y - p.sy) < 4;
                float k = snap ? 1 : 1 - (float) Math.exp(-dt * (near ? 20 : 8));
                if (s.out && calib) {
                    p.sy += (want_y - p.sy) * ky;
                } else {
                    // рядом с целью — ещё и с её скоростью: проектор едет вровень с линией при любой скорости роста.
                    // Скорость — сглаженная (VEL_RATE), а подтяжка к самой цели мягкая (NEAR_RATE): точка на кромке
                    // скачет от кадра к кадру на доли пикселя, и проектор, повторявший её, дрожал 30–40 раз в секунду
                    // (журнал 22.11, Антон: «стробоскопят»)
                    if (dt > 0 && !Float.isNaN(p.wantPrev) && mode == p.mode
                            && Math.abs(want_y - p.wantPrev) < FOLLOW_MAX) {
                        p.vel += ((want_y - p.wantPrev) / dt - p.vel) * (1 - (float) Math.exp(-dt * VEL_RATE));
                    } else {
                        p.vel = 0; // новый режим или скачок цели: скорость заново
                    }
                    if (p.sy + p.vel * dt > yhi || p.sy + p.vel * dt < ylo) {
                        p.vel = 0; // у конца рейки скорость не толкает за него
                    }
                    if (near) {
                        p.sy += p.vel * dt;
                        k = snap ? 1 : 1 - (float) Math.exp(-dt * NEAR_RATE);
                    }
                    p.sy += (want_y - p.sy) * k;
                }
                if (dbg && !snap && (p.sy < ylo - 0.01F || p.sy > yhi + 0.01F)) {
                    s.sec.clamps++;
                }
                p.sy = Math.max(ylo, Math.min(yhi, p.sy)); // никогда не с рейки
            }
            if (!hi) { // пара на одной рейке готова: верхний и нижний не проходят друг сквозь друга
                Projector up = s.p[i - 1];
                if ((up.out > 0.98F || snap) && (p.out > 0.98F || snap) && up.sy - p.sy < RAIL_GAP) {
                    // упёрлись: расходятся поровну, у конца рейки другой отступает на весь зазор
                    float push = (RAIL_GAP - (up.sy - p.sy)) / 2;
                    float uy = Math.min(DOCK_HI, up.sy + push), ly = Math.max(DOCK_LO, p.sy - push);
                    if (uy - ly < RAIL_GAP) {
                        if (uy >= DOCK_HI) {
                            ly = uy - RAIL_GAP;
                        } else {
                            uy = ly + RAIL_GAP;
                        }
                    }
                    up.sy = uy;
                    p.sy = ly;
                    up.vel = Math.max(up.vel, 0); // скорость навстречу соседу гаснет
                    p.vel = Math.min(p.vel, 0);
                    if (dbg && !snap) {
                        s.sec.pushes++;
                    }
                }
            }
            if (dbg && !snap && !hi) {
                Projector up = s.p[i - 1];
                if (up.out > 0.98F && p.out > 0.98F) {
                    float gap = up.sy - p.sy;
                    s.sec.minGap = Math.min(s.sec.minGap, gap);
                    if (gap < RAIL_GAP - 0.01F) {
                        s.sec.overlaps++;
                    }
                }
            }
            if (dbg && !snap && paused && s.pausedFor > PAUSE_SETTLE) {
                s.sec.pauseDy = Math.max(s.sec.pauseDy, Math.abs(p.sy - sy0));
            }
            if (dbg && !snap) {
                float dy = p.sy - sy0;
                if (mode != MODE_DOCK && Math.abs(dy) > s.sec.maxDy) { // заезд в гнездо — быстрый по замыслу
                    s.sec.maxDy = Math.abs(dy);
                    s.sec.maxDyAt = i;
                    s.sec.maxDyMs = rawDt * 1000;
                }
                if (Math.abs(dy) > 0.02F && Math.abs(p.dbgDy) > 0.02F && dy * p.dbgDy < 0) {
                    p.dbgRev++;
                }
                if (Math.abs(dy) > 0.02F) {
                    p.dbgDy = dy;
                }
            }
            p.wantPrev = snap ? Float.NaN : want_y;
            p.mode = mode;
            p.on = hasTarget && beams && p.out > 0.9F;
            float st0x = p.st[0], st0y = p.st[1], st0z = p.st[2];
            boolean st0ok = p.stOk;
            if (p.on) {
                // конец луча — точно на кромке волны в этот кадр (то же сглаженное значение роста, что у отрисовки
                // клона); проектор подтягивается за ним. Переход на другую часть тела или другое место (дальше
                // JUMP пикселей модели) — быстрым ведением луча, а не скачком
                float jx = target[0] - p.st[0], jy = target[1] - p.st[1], jz = target[2] - p.st[2];
                if (p.stOk && !snap && jx * jx + jy * jy + jz * jz > JUMP * JUMP) {
                    float k = 1 - (float) Math.exp(-dt * SWEEP);
                    p.st[0] += jx * k;
                    p.st[1] += jy * k;
                    p.st[2] += jz * k;
                } else {
                    System.arraycopy(target, 0, p.st, 0, 3);
                }
                p.stOk = true;
                float d = reach(ci, smooth(p.out));
                long c0 = timed ? System.nanoTime() : 0;
                String hit = CloneRenderer.beamCrosses(te, partialTicks, CX[ci] + M_X[ci] * d + IN_X[ci] * LENS_OUT, p.sy,
                        CZ[ci] + IN_Z[ci] * d + IN_Z[ci] * LENS_OUT, p.st);
                if (timed) {
                    dbgCrossNs += System.nanoTime() - c0;
                }
                p.show = hit == null;
                s.anyBeam |= p.show;
                if (dbg && !snap) {
                    if (p.show && !p.vox && !lost) { // «фронт пропал» (lost) считается отдельно
                        s.sec.offVox++;
                    }
                    if (p.vox) { // воксель — по точке в координатах клона (hold): в координатах машины он качается с клоном
                        s.sec.voxTime += dt;
                        if (p.hold[0] != p.dbgVt[0] || p.hold[1] != p.dbgVt[1] || p.hold[2] != p.dbgVt[2]) {
                            s.sec.voxSwitches++;
                            System.arraycopy(p.hold, 0, p.dbgVt, 0, 3);
                        }
                    }
                    // конец луча, как он рисуется в этот кадр: стоит ли он на месте, пока линия роста движется.
                    // Точное равенство: верная цель идёт за линией роста и хоть немного, но сдвигается,
                    // а залипший луч держит одну и ту же точку в координатах машины
                    if (p.show && st0ok && !paused && moving) {
                        boolean same = p.st[0] == st0x && p.st[1] == st0y && p.st[2] == st0z;
                        p.dbgStill = same ? p.dbgStill + dt : 0;
                        if (p.dbgStill > STUCK) {
                            s.sec.stuck++;
                        }
                        s.sec.maxStill = Math.max(s.sec.maxStill, p.dbgStill);
                    } else {
                        p.dbgStill = 0;
                    }
                    if (paused && s.pausedFor > PAUSE_SETTLE && st0ok) {
                        float mx = p.st[0] - st0x, my = p.st[1] - st0y, mz = p.st[2] - st0z;
                        s.sec.pauseBeam = Math.max(s.sec.pauseBeam, (float) Math.sqrt(mx * mx + my * my + mz * mz));
                    }
                }
                if (dbg && !snap && hit != null) {
                    s.sec.cross[i]++;
                    s.sec.crossPart[i] = hit;
                }
            } else {
                p.stOk = false;
                p.show = false;
            }
            if (p.out > 0 || Math.abs(p.sy - dock) > 0.01F) {
                s.anyOut = true;
            }
            if (dbg) {
                modes.append(MODE_CH.charAt(lost ? MODE_BEAM : mode));
            }
        }
        if (dbg) {
            debug(te, s, partialTicks, f, calib, modes);
        }
        // прозрачный проход вызывается для машины, только пока есть лучи (TileReplicator.shouldRenderInPass)
        te.laserBeams = s.anyBeam;
    }

    /** Журнал (RenderDebug): выдвижение, калибровка, режимы, раз в секунду — только отклонения, за стадию — итог. */
    private static void debug(TileReplicator te, State s, float partialTicks, float f, boolean calib, StringBuilder modes) {
        String pct = String.format("%.1f%%", f * 100);
        if (s.out != s.dbgOut) {
            s.dbgOut = s.out;
            s.dbgAllOut = false;
            s.dbgOutAt = 0;
            s.dbgDocked = false;
            RenderDebug.always(te, s.out ? "projectors extending: stage " + te.getStage() + ", growth " + pct
                    : "projectors docking: stage " + te.getStage() + ", light " + te.getLookLight());
        }
        if (s.out) {
            s.dbgOutAt = s.since;
            boolean all = true;
            for (Projector p : s.p) {
                all &= p.out >= 1;
            }
            if (all && !s.dbgAllOut) {
                s.dbgAllOut = true;
                RenderDebug.always(te, String.format("all projectors out %.2f s after start, growth %s", s.since, pct));
            }
        } else if (!s.anyOut && !s.dbgDocked) {
            s.dbgDocked = true;
            RenderDebug.always(te, "projectors docked");
        }
        if (s.dbgCalib && !calib && s.out) {
            float[] o = new float[3];
            CloneRenderer.waveOrigin(te, partialTicks, o);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                b.append(i > 0 ? " " : "").append(String.format("%.1f", s.p[i].sy));
            }
            RenderDebug.always(te, String.format("calibration done at %s y %.1f (upper +2.4, lower -2.4, rail %.1f..%.1f): "
                    + "projectors y [%s]", CloneRenderer.originName(te), o[1], DOCK_LO, DOCK_HI, b));
        }
        s.dbgCalib = calib && s.out;
        RenderDebug.state(te, "projectors", (s.out ? "out" : s.anyOut ? "docking" : "docked") + ", modes " + modes
                + " (D dock, C calib, B beam, P park, H hold, S wait at wave start)"
                + (s.beamRgb >= 0 ? ", rollback colour" : ""));
        long now = System.currentTimeMillis();
        if (s.dbgSecStart == 0) {
            s.dbgSecStart = now;
        }
        if (now - s.dbgSecStart >= 1000) {
            for (Projector p : s.p) {
                s.sec.maxRev = Math.max(s.sec.maxRev, p.dbgRev);
                p.dbgRev = 0;
            }
            if (s.sec.frames > 0 && s.sec.abnormal()) {
                RenderDebug.event(te, "projectors last 1 s: " + s.sec.text());
            }
            s.run.add(s.sec);
            s.sec.clear();
            s.dbgSecStart = now;
        }
        if (te.getStage() != s.dbgStage) {
            if (s.run.frames > 0) {
                RenderDebug.always(te, "projectors over stage " + s.dbgStage + ": " + s.run.text());
            }
            s.run.clear();
            s.dbgStage = te.getStage();
        }
    }

    // --- основной проход: проекторы ---

    /** Корпус проектора 32x32: бок, верх с радиатором, скос с рамкой линзы, лицо линзы (tools/replicator/gen_projector.py). */
    static final String PROJECTOR = "matterrebirth:blocks/replicator_projector";
    /** Белая плитка атласа: линзы — цветом вершин (так же, как корпус, — с текстурой и нормалями). */
    static final String WHITE = "matterrebirth:blocks/replicator_white";
    private static boolean reloadHook;
    /** Текстурные координаты: корпус — начало и размер плитки проектора, белое — середина белой плитки; раз до F3+T. */
    private static float pu0, pdu, pv0, pdv, wu, wv;
    /** Корпус, который сейчас пишется: центр и направление к центру камеры (без выделения памяти). */
    private static float qx, qz, qix, qiz;
    private static boolean spritesOk;

    /**
     * В координатах модели машины (как у RenderReplicator). Как модель блока: текстура атласа блоков, нормали граней,
     * затенение граней (верх 1, низ 0,5, перед и зад 0,8, бока 0,6) и свет машины (без нормалей и текстуры шейдеры
     * рисовали проекторы чёрными — проверка Антона 21.11).
     */
    static void renderSolid(TileReplicator te, float partialTicks) {
        State s = state(te);
        long u0 = timed ? System.nanoTime() : 0;
        update(te, s, partialTicks);
        if (timed) {
            dbgUpdNs += System.nanoTime() - u0;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (!reloadHook && mc.getResourceManager() instanceof IReloadableResourceManager) {
            reloadHook = true; // F3+T: атлас пересобран — список спящих проекторов собрать заново (в нём координаты атласа)
            ((IReloadableResourceManager) mc.getResourceManager()).registerReloadListener(manager -> {
                spritesOk = false;
                spriteEpoch++;
                if (dockedList >= 0) {
                    GLAllocation.deleteDisplayLists(dockedList);
                    dockedList = -1;
                }
            });
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int light = CloneRenderer.light(te);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, light & 0xFFFF, light >>> 16);
        mc.getTextureManager().bindTexture(TextureMap.LOCATION_BLOCKS_TEXTURE);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull(); // как у остальных огней машины (порядок обхода граней не важен)
        GlStateManager.color(1, 1, 1, 1);
        if (!s.anyOut && dbgDocked == DOCKED_NONE) {
            restore(lastX, lastY);
            return;
        }
        if (!s.anyOut && dbgDocked == DOCKED_DIRECT) {
            sprites(mc);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            for (int i = 0; i < 8; i++) {
                projector(buf, i, dock(i), 0, LENS_OFF, true);
            }
            tess.draw();
        } else if (!s.anyOut) {
            if (dockedList < 0) {
                sprites(mc);
                dockedList = GLAllocation.generateDisplayLists(1);
                GlStateManager.glNewList(dockedList, GL11.GL_COMPILE);
                Tessellator tess = Tessellator.getInstance();
                BufferBuilder buf = tess.getBuffer();
                buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
                for (int i = 0; i < 8; i++) {
                    projector(buf, i, dock(i), 0, LENS_OFF, true);
                }
                tess.draw();
                GlStateManager.glEndList();
                RenderDebug.event(null, "built docked projectors: 8 projectors, 1 list");
            }
            RenderDebug.src(RenderDebug.PROJ);
            RenderDebug.list(dockedList); // свет — текущий (lightmap задан выше), в списке его нет
        } else {
            sprites(mc);
            boolean rollback = s.beamRgb >= 0;
            int lit = rollback ? lighten(s.beamRgb, 0.5F) : LENS_LIT;
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            if (fast == FAST_OK && buf.getVertexFormat().getIntegerSize() == 7) {
                // те же вершины — готовыми числами; пока проекторы не сдвинулись (второй проход кадра: тени, потом
                // основной), сборка не повторяется
                boolean same = s.solid != null && s.solidEpoch == spriteEpoch;
                int[] key = s.solidKey;
                for (int i = 0; i < 8; i++) {
                    Projector p = s.p[i];
                    int lens = p.on && p.show ? lit : s.out && p.out > 0.9F ? LENS_READY : LENS_OFF;
                    int a = Float.floatToRawIntBits(p.sy), b = Float.floatToRawIntBits(smooth(p.out));
                    if (key[i * 3] != a || key[i * 3 + 1] != b || key[i * 3 + 2] != lens) {
                        same = false;
                        key[i * 3] = a;
                        key[i * 3 + 1] = b;
                        key[i * 3 + 2] = lens;
                    }
                }
                if (!same) {
                    long b0 = timed ? System.nanoTime() : 0;
                    wn = 0;
                    for (int i = 0; i < 8; i++) {
                        Projector p = s.p[i];
                        projector(null, i, p.sy, smooth(p.out), key[i * 3 + 2], false);
                    }
                    if (s.solid == null || s.solid.length != wn) {
                        s.solid = new int[wn];
                    }
                    System.arraycopy(W, 0, s.solid, 0, wn);
                    s.solidEpoch = spriteEpoch;
                    dbgSolidBuilt++;
                    if (timed) {
                        dbgBuildNs += System.nanoTime() - b0;
                    }
                } else {
                    dbgSolidKept++;
                }
                buf.addVertexData(s.solid);
            } else {
                for (int i = 0; i < 8; i++) {
                    Projector p = s.p[i];
                    int lens = p.on && p.show ? lit : s.out && p.out > 0.9F ? LENS_READY : LENS_OFF;
                    projector(buf, i, p.sy, smooth(p.out), lens, false);
                }
                if (fast >= 0 && fast < FAST_OK) {
                    fastCheck(buf, s, lit);
                }
            }
            tess.draw();
            RenderDebug.drew();
        }
        restore(lastX, lastY);
    }

    /** Состояние отрисовки после проекторов — как было до них. */
    private static void restore(float lastX, float lastY) {
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Только /mrtest load (поиск причины серой текстуры на небе): спящие проекторы списком (как у игрока), без списка, никак. */
    static final int DOCKED_LIST = 0, DOCKED_DIRECT = 1, DOCKED_NONE = 2;
    static int dbgDocked;

    /**
     * 5н-Т (17.12): быстрая запись вершин проекторов. Формат буфера игры POSITION_TEX_COLOR_NORMAL — 7 чисел на вершину:
     * место (3), текстура (2), цвет (байты r, g, b, a), нормаль (3 байта и пустой). vtx с buf == null пишет те же числа в
     * запас W (без цепочки вызовов буфера игры на каждую вершину), запас уходит в буфер одним addVertexData. Первые
     * FAST_OK сборок идут прежним путём и сверяются число в число с быстрой записью (fastCheck): разошлось или сверка не
     * вышла — быстрый путь выключен насовсем.
     */
    private static final int[] W = new int[8 * 64 * 7];
    private static int wn;
    private static final int FAST_OK = 3;
    private static int fast = java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN ? 0 : -1;
    private static int spriteEpoch;
    /** /mrtest load: сборок вершин выдвинутых проекторов и заходов, где взяты готовые. */
    static int dbgSolidBuilt, dbgSolidKept;
    /**
     * /mrtest load (замер по частям, ставит RenderReplicator): нс с начала игры — обновление положений целиком, внутри него
     * поиск цели луча (CloneRenderer.laserTarget) и проверка, не идёт ли луч сквозь другую часть (beamCrosses); сборка вершин.
     */
    static boolean timed;
    static long dbgUpdNs, dbgTargetNs, dbgCrossNs, dbgBuildNs;

    static String fastStatus() {
        return fast == FAST_OK ? "fast writer ok" : fast < 0 ? "fast writer is OFF, the game's vertex builder as before" : "fast writer is being checked";
    }

    private static void vtx(BufferBuilder buf, float x, float y, float z, float u, float v, float r, float g, float b, float nx, float ny, float nz) {
        if (buf != null) {
            buf.pos(x, y, z).tex(u, v).color(r, g, b, 1F).normal(nx, ny, nz).endVertex();
            return;
        }
        int[] w = W;
        int n = wn;
        w[n] = Float.floatToRawIntBits(x);
        w[n + 1] = Float.floatToRawIntBits(y);
        w[n + 2] = Float.floatToRawIntBits(z);
        w[n + 3] = Float.floatToRawIntBits(u);
        w[n + 4] = Float.floatToRawIntBits(v);
        w[n + 5] = 0xFF000000 | ((int) (b * 255.0F) & 255) << 16 | ((int) (g * 255.0F) & 255) << 8 | ((int) (r * 255.0F) & 255);
        w[n + 6] = ((int) (nz * 127.0F) & 255) << 16 | ((int) (ny * 127.0F) & 255) << 8 | ((int) (nx * 127.0F) & 255);
        wn = n + 7;
    }

    /** Сверка: вершины, только что собранные буфером игры (ещё не нарисованы), против быстрой записи тех же проекторов. */
    private static void fastCheck(BufferBuilder buf, State s, int lit) {
        try {
            int count = buf.getVertexCount();
            wn = 0;
            for (int i = 0; i < 8; i++) {
                Projector p = s.p[i];
                int lens = p.on && p.show ? lit : s.out && p.out > 0.9F ? LENS_READY : LENS_OFF;
                projector(null, i, p.sy, smooth(p.out), lens, false);
            }
            int diff = 0;
            if (buf.getVertexFormat().getIntegerSize() != 7 || wn != count * 7) {
                diff = -1;
            } else {
                java.nio.IntBuffer ib = buf.getByteBuffer().asIntBuffer();
                for (int k = 0; k < wn; k++) {
                    int a = ib.get(k), b = W[k];
                    if (k % 7 == 6) { // четвёртый байт нормали — пустой, игра его не пишет
                        a &= 0xFFFFFF;
                        b &= 0xFFFFFF;
                    }
                    if (a != b) {
                        diff++;
                    }
                }
            }
            fast = diff == 0 ? fast + 1 : -1;
            RenderDebug.must(null, "projector vertices: fast writer against the game's vertex builder, " + count + " vertices: "
                    + (diff == 0 ? "0 numbers differ" + (fast == FAST_OK ? ", fast writer is on from now" : "")
                    : (diff < 0 ? "the format or the count is different (" + buf.getVertexFormat().getIntegerSize() + " numbers per vertex, " + wn + " written)"
                    : diff + " numbers differ") + " - fast writer stays off"));
        } catch (Throwable e) {
            fast = -1;
            RenderDebug.must(null, "projector vertices: the check of the fast writer failed, it stays off: " + e);
        }
    }

    private static void sprites(Minecraft mc) {
        if (spritesOk) {
            return;
        }
        spritesOk = true;
        TextureAtlasSprite body = mc.getTextureMapBlocks().getAtlasSprite(PROJECTOR);
        TextureAtlasSprite white = mc.getTextureMapBlocks().getAtlasSprite(WHITE);
        pu0 = body.getMinU();
        pdu = body.getMaxU() - pu0;
        pv0 = body.getMinV();
        pdv = body.getMaxV() - pv0;
        wu = white.getInterpolatedU(8);
        wv = white.getInterpolatedV(8);
        // журнал (Антон 25.11: мерить результат): какие спрайты атласа реально взяты; missingno — текстура потеряна
        RenderDebug.event(null, "projector sprites: body " + body.getIconName() + String.format(" (u %.4f..%.4f, v %.4f..%.4f)",
                pu0, pu0 + pdu, pv0, pv0 + pdv) + ", lens " + white.getIconName()
                + ("missingno".equals(body.getIconName()) || "missingno".equals(white.getIconName()) ? " - TEXTURE MISSING" : ""));
    }

    /**
     * Насколько центр проектора отстоит от угла: снаружи 0,15 — корпус в пазу: у передних его угол (0,3 x 0,3) внутри паза
     * стойки, у задних он утоплен в стенку на 0,3; линза снаружи. В гнезде: передние −0,45 — гнездо глубиной 0,9 целиком
     * за стеклом, корпус заподлицо с гранью стойки (Антон 29.11: гнездо глубиной 1,2 начиналось перед стеклом, и проектор
     * в нём торчал из капсулы); задние −0,6 (внутри ниши стенки).
     */
    private static float reach(int ci, float out) {
        return M_X[ci] != 0 ? -0.45F + 0.6F * out : -0.6F + 0.75F * out;
    }

    /**
     * Корпус и линза одного проектора. Корпус — куб со скошенным ребром к центру камеры (пятигранная призма). docked — в
     * гнезде: только грани, которые видны из камеры (скос, бока к камере, верх и низ в зазоре гнезда; у задних бок по x
     * в зазоре ниши не виден); остальные упираются в стенки гнезда. Выдвинутый задний — без грани, утопленной в стенку.
     */
    private static void projector(BufferBuilder buf, int i, float y, float out, int lensRgb, boolean docked) {
        int ci = i / 2;
        float mx = M_X[ci], ix = IN_X[ci], iz = IN_Z[ci];
        float d = reach(ci, out);
        float x = CX[ci] + mx * d, z = CZ[ci] + iz * d;
        boolean back = mx == 0;
        qx = x;
        qz = z;
        qix = ix;
        qiz = iz;
        // местные оси: s — по x к центру камеры, t — по z к центру; скос — от (B, K) до (K, B)
        float b = BODY, k = CH_K, y0 = y - b, y1 = y + b;
        float r2 = (float) Math.sqrt(0.5);
        // верх (плитка с радиатором) и низ: пятиугольник = четырёхугольник и треугольник (повтор вершины)
        for (int h = 0; h < 2; h++) {
            float yy = h == 0 ? y1 : y0, sh = h == 0 ? 1F : 0.5F, ny = h == 0 ? 1 : -1, u0 = h == 0 ? 16 : 0;
            cap(buf, -b, -b, yy, u0, sh, ny);
            cap(buf, b, -b, yy, u0, sh, ny);
            cap(buf, b, k, yy, u0, sh, ny);
            cap(buf, k, b, yy, u0, sh, ny);
            cap(buf, -b, -b, yy, u0, sh, ny);
            cap(buf, k, b, yy, u0, sh, ny);
            cap(buf, -b, b, yy, u0, sh, ny);
            cap(buf, -b, b, yy, u0, sh, ny);
        }
        float kt = (k + b) / (2 * b) * 16; // до скоса — часть плитки бока
        if (!docked || !back) { // бок к центру по x (у задних в гнезде — в зазоре ниши)
            side(buf, b, -b, b, k, y0, y1, 0, kt, 0.6F, 1, 0);
        }
        side(buf, -b, b, k, b, y0, y1, 0, kt, 0.8F, 0, 1); // бок к центру по z
        if (!docked) {
            side(buf, -b, -b, -b, b, y0, y1, 0, 16, 0.6F, -1, 0);
            if (!back) {
                side(buf, -b, -b, b, -b, y0, y1, 0, 16, 0.8F, 0, -1);
            }
        }
        // скос: плитка с рамкой линзы (нижняя левая четверть текстуры)
        float sn = 0.7F;
        pv(buf, b, k, y0, 0, 32, sn, r2, 0, r2);
        pv(buf, k, b, y0, 16, 32, sn, r2, 0, r2);
        pv(buf, k, b, y1, 16, 16, sn, r2, 0, r2);
        pv(buf, b, k, y1, 0, 16, sn, r2, 0, r2);
        // линза на скосе: местная ось z — к (ix, iz), ось x — поперёк
        float fzx = ix * r2, fzz = iz * r2, fxx = iz * r2, fxz = -ix * r2;
        float lr = (lensRgb >> 16 & 255) / 255F, lg = (lensRgb >> 8 & 255) / 255F, lb = (lensRgb & 255) / 255F;
        float[][] c = LENS_C;
        for (int n = 0; n < 8; n++) {
            float lx = (n & 1) == 0 ? -LENS_W : LENS_W, ly = (n & 2) == 0 ? -LENS_H : LENS_H, lz = LENS_AT + ((n & 4) == 0 ? -LENS_D : LENS_D);
            c[n][0] = x + lx * fxx + lz * fzx;
            c[n][1] = y + ly;
            c[n][2] = z + lx * fxz + lz * fzz;
        }
        // лицо линзы — плитка с ободком (нижняя правая четверть текстуры), бока, верх и низ — белая плитка
        float lu0 = pu0 + pdu * 0.5F, lu1 = pu0 + pdu, lv0 = pv0 + pdv * 0.5F, lv1 = pv0 + pdv;
        vtx(buf, c[4][0], c[4][1], c[4][2], lu0, lv1, lr, lg, lb, fzx, 0, fzz);
        vtx(buf, c[5][0], c[5][1], c[5][2], lu1, lv1, lr, lg, lb, fzx, 0, fzz);
        vtx(buf, c[7][0], c[7][1], c[7][2], lu1, lv0, lr, lg, lb, fzx, 0, fzz);
        vtx(buf, c[6][0], c[6][1], c[6][2], lu0, lv0, lr, lg, lb, fzx, 0, fzz);
        white(buf, c[1], c[3], c[7], c[5], lr * 0.7F, lg * 0.7F, lb * 0.7F, fxx, 0, fxz);             // бок +x
        white(buf, c[0], c[4], c[6], c[2], lr * 0.7F, lg * 0.7F, lb * 0.7F, -fxx, 0, -fxz);           // бок −x
        white(buf, c[2], c[6], c[7], c[3], lr, lg, lb, 0, 1, 0);                                     // верх
        white(buf, c[0], c[1], c[5], c[4], lr * 0.5F, lg * 0.5F, lb * 0.5F, 0, -1, 0);                // низ
    }

    /** Вершина верха или низа: плитка с левым краем u0 (в текселях текстуры 32), координаты плитки — по s и t. */
    private static void cap(BufferBuilder buf, float s, float t, float y, float u0, float shade, float ny) {
        pv(buf, s, t, y, u0 + (s + BODY) / (2 * BODY) * 16, (t + BODY) / (2 * BODY) * 16, shade, 0, ny, 0);
    }

    /**
     * Бок от (s0, t0) до (s1, t1) по всей высоте: плитка бока от u0 до u1 текселей (у укороченных скосом — часть
     * плитки, без рамки у скоса). Нормаль (ns, nt) — в местных осях.
     */
    private static void side(BufferBuilder buf, float s0, float t0, float s1, float t1, float y0, float y1, float u0, float u1,
                             float shade, float ns, float nt) {
        pv(buf, s0, t0, y0, u0, 16, shade, ns, 0, nt);
        pv(buf, s1, t1, y0, u1, 16, shade, ns, 0, nt);
        pv(buf, s1, t1, y1, u1, 0, shade, ns, 0, nt);
        pv(buf, s0, t0, y1, u0, 0, shade, ns, 0, nt);
    }

    /** Вершина корпуса в местных осях (s, t) текущего проектора; u, v — тексели текстуры проектора (0..32). */
    private static void pv(BufferBuilder buf, float s, float t, float y, float u, float v, float shade, float ns, float ny, float nt) {
        vtx(buf, qx + s * qix, y, qz + t * qiz, pu0 + pdu * u / 32, pv0 + pdv * v / 32, shade, shade, shade, ns * qix, ny, nt * qiz);
    }

    private static void white(BufferBuilder buf, float[] a, float[] b, float[] c, float[] d, float r, float g, float bl,
                              float nx, float ny, float nz) {
        vtx(buf, a[0], a[1], a[2], wu, wv, r, g, bl, nx, ny, nz);
        vtx(buf, b[0], b[1], b[2], wu, wv, r, g, bl, nx, ny, nz);
        vtx(buf, c[0], c[1], c[2], wu, wv, r, g, bl, nx, ny, nz);
        vtx(buf, d[0], d[1], d[2], wu, wv, r, g, bl, nx, ny, nz);
    }

    // --- прозрачный проход: лучи ---

    /** Лучи всех проекторов машины одним буфером: стержень и ореол крест-накрест, пятно на конце; полная яркость. */
    /** Лучи, что светят сейчас: по 6 чисел на луч (линза x y z, цель x y z, px машины) в out; возвращает число лучей. */
    static int beams(TileReplicator te, float[] out) {
        if (!(te.laserState instanceof State) || !((State) te.laserState).anyBeam) {
            return 0;
        }
        State s = (State) te.laserState;
        int n = 0;
        for (int i = 0; i < 8 && (n + 1) * 6 <= out.length; i++) {
            Projector p = s.p[i];
            if (!p.on || !p.show) {
                continue;
            }
            int ci = i / 2;
            float d = reach(ci, smooth(p.out));
            out[n * 6] = CX[ci] + M_X[ci] * d + IN_X[ci] * LENS_OUT;
            out[n * 6 + 1] = p.sy;
            out[n * 6 + 2] = CZ[ci] + IN_Z[ci] * d + IN_Z[ci] * LENS_OUT;
            out[n * 6 + 3] = p.st[0];
            out[n * 6 + 4] = p.st[1];
            out[n * 6 + 5] = p.st[2];
            n++;
        }
        return n;
    }

    /** Части лучей для renderBeams: всё; только то, что за оболочкой поля (и вспышки на теле); только то, что перед ней. */
    static final int BEAMS_ALL = 0, BEAMS_BEHIND = 1, BEAMS_FRONT = 2;
    private static final float[] SEG = new float[3];

    /**
     * 5н-7, порядок слоёв: когда поле преломляет, луч рисуется двумя заходами — до линзы то, что за оболочкой поля
     * (внутри неё и позади), после линзы то, что перед ней. part — какой заход; без преломления — BEAMS_ALL.
     */
    static void renderBeams(TileReplicator te, float partialTicks, int part) {
        if (!(te.laserState instanceof State) || !((State) te.laserState).anyBeam) {
            return;
        }
        State s = (State) te.laserState;
        int haloRgb = s.beamRgb >= 0 ? s.beamRgb : HALO;
        int coreRgb = s.beamRgb >= 0 ? lighten(s.beamRgb, 0.85F) : CORE;
        int spotRgb = s.beamRgb >= 0 ? lighten(s.beamRgb, 0.4F) : SPOT;
        float t = (te.getWorld().getTotalWorldTime() + partialTicks) / 20F;

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        GlStateManager.disableAlpha();
        FieldOrder.glowOn(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);

        // первые сборки — буфером игры со сверкой, дальше те же грани готовыми числами в свой буфер видеокарты (OwnQuads)
        BufferBuilder buf = OwnQuads.start(beamFast);
        beamQuads(buf, s, part, t, coreRgb, haloRgb, spotRgb);
        if (buf != null && OwnQuads.checking(beamFast)) {
            OwnQuads.begin();
            beamQuads(null, s, part, t, coreRgb, haloRgb, spotRgb);
            beamFast = OwnQuads.check(beamFast, buf, "beams of the projectors");
        }
        OwnQuads.end(buf);
        RenderDebug.drew();

        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.depthMask(true);
        FieldOrder.glowOff(); // в точке линзы смешивание, текстуру и освещение держит FieldOrder: один раз на все машины
        GlStateManager.enableAlpha();
        GlStateManager.enableCull();
        FieldOrder.lightingOn();
        FieldOrder.textureOn();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Быстрая запись граней лучей (OwnQuads): состояние сверки с буфером игры. */
    private static int beamFast;

    static String beamStatus() {
        return OwnQuads.status(beamFast);
    }

    /** Грани лучей, вспышек и пятен машины: в буфер игры (buf) или в запас OwnQuads (buf == null). */
    private static void beamQuads(BufferBuilder buf, State s, int part, float t, int coreRgb, int haloRgb, int spotRgb) {
        for (int i = 0; i < 8; i++) {
            Projector p = s.p[i];
            if (!p.on || !p.show) {
                continue;
            }
            int ci = i / 2;
            float d = reach(ci, smooth(p.out));
            // начало луча — центр линзы: (0,36; 0,36) от центра корпуса к центру камеры
            float ox = CX[ci] + M_X[ci] * d + IN_X[ci] * LENS_OUT, oy = p.sy, oz = CZ[ci] + IN_Z[ci] * d + IN_Z[ci] * LENS_OUT;
            float fl = 0.85F + 0.15F * (float) Math.sin(t * 31 + i * 1.7F);
            if (part == BEAMS_ALL) {
                beam(buf, ox, oy, oz, p.st, coreRgb, 0.035F, 0.95F * fl, haloRgb, 0.2F, 0.22F * fl);
            } else {
                // вход луча в оболочку: дальше он внутри поля (за её ближней стороной). Наружная часть — три куска,
                // каждый по своей середине: виден мимо оболочки (перед ней) или сквозь неё
                float[] e = p.st;
                float in = HoldField.enters(ox, oy, oz, e[0], e[1], e[2]);
                float from = 0;
                for (int k = 1; k <= 3; k++) {
                    float to = in * k / 3, mid = (from + to) / 2;
                    boolean front = HoldField.inFront(ox + (e[0] - ox) * mid, oy + (e[1] - oy) * mid, oz + (e[2] - oz) * mid);
                    if (front == (part == BEAMS_FRONT)) {
                        SEG[0] = ox + (e[0] - ox) * to;
                        SEG[1] = oy + (e[1] - oy) * to;
                        SEG[2] = oz + (e[2] - oz) * to;
                        beam(buf, ox + (e[0] - ox) * from, oy + (e[1] - oy) * from, oz + (e[2] - oz) * from, SEG, coreRgb, 0.035F, 0.95F * fl, haloRgb, 0.2F, 0.22F * fl);
                    }
                    from = to;
                }
                if (part == BEAMS_BEHIND && in < 1) {
                    beam(buf, ox + (e[0] - ox) * in, oy + (e[1] - oy) * in, oz + (e[2] - oz) * in, e, coreRgb, 0.035F, 0.95F * fl, haloRgb, 0.2F, 0.22F * fl);
                }
            }
            if (part != BEAMS_FRONT) { // вспышка вокселя и пятно — на теле, внутри поля
                if (p.vox) {
                    // воксель под лучом вспыхивает (Антон 22.11): чуть больше вокселя, чтобы не лечь на его грани
                    flash(buf, p.vt, CloneRenderer.voxelSize() * 0.62F, spotRgb, 0.55F * fl);
                }
                spot(buf, p.st, spotRgb, 0.65F * (1.1F + 0.25F * (float) Math.sin(t * 23 + i)) / 1.1F, 0.9F * fl);
            }
        }
    }

    /** Стержень (2 квада крест-накрест) и ореол (по 2 полуквада в каждой плоскости, к краю гаснет). */
    private static void beam(BufferBuilder buf, float ox, float oy, float oz, float[] e, int coreRgb, float cr, float ca,
                             int haloRgb, float hr, float ha) {
        float dx = e[0] - ox, dy = e[1] - oy, dz = e[2] - oz;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 0.01F) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        // a = d × up (или × x, если луч почти вертикален), b = d × a
        float ax, ay, az;
        if (Math.abs(dy) > 0.95F) {
            ax = 0;
            ay = dz;
            az = -dy;
        } else {
            ax = -dz;
            ay = 0;
            az = dx;
        }
        float al = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        ax /= al;
        ay /= al;
        az /= al;
        float[][] axes = AXES;
        axes[0][0] = ax;
        axes[0][1] = ay;
        axes[0][2] = az;
        axes[1][0] = dy * az - dz * ay;
        axes[1][1] = dz * ax - dx * az;
        axes[1][2] = dx * ay - dy * ax;
        float hR = (haloRgb >> 16 & 255) / 255F, hG = (haloRgb >> 8 & 255) / 255F, hB = (haloRgb & 255) / 255F;
        float cR = (coreRgb >> 16 & 255) / 255F, cG = (coreRgb >> 8 & 255) / 255F, cB = (coreRgb & 255) / 255F;
        for (float[] v : axes) {
            for (int sgn = -1; sgn <= 1; sgn += 2) {
                float vx = v[0] * hr * sgn, vy = v[1] * hr * sgn, vz = v[2] * hr * sgn;
                OwnQuads.v(buf, ox, oy, oz, hR, hG, hB, ha);
                OwnQuads.v(buf, e[0], e[1], e[2], hR, hG, hB, ha);
                OwnQuads.v(buf, e[0] + vx, e[1] + vy, e[2] + vz, hR, hG, hB, 0F);
                OwnQuads.v(buf, ox + vx, oy + vy, oz + vz, hR, hG, hB, 0F);
            }
            float vx = v[0] * cr, vy = v[1] * cr, vz = v[2] * cr;
            OwnQuads.v(buf, ox - vx, oy - vy, oz - vz, cR, cG, cB, ca);
            OwnQuads.v(buf, e[0] - vx, e[1] - vy, e[2] - vz, cR, cG, cB, ca);
            OwnQuads.v(buf, e[0] + vx, e[1] + vy, e[2] + vz, cR, cG, cB, ca);
            OwnQuads.v(buf, ox + vx, oy + vy, oz + vz, cR, cG, cB, ca);
        }
    }

    /** Вспышка печатаемого вокселя: куб с центром c и полустороной r (6 граней, аддитивно). */
    private static void flash(BufferBuilder buf, float[] c, float r, int rgb, float a) {
        float cr = (rgb >> 16 & 255) / 255F, cg = (rgb >> 8 & 255) / 255F, cb = (rgb & 255) / 255F;
        float x0 = c[0] - r, x1 = c[0] + r, y0 = c[1] - r, y1 = c[1] + r, z0 = c[2] - r, z1 = c[2] + r;
        float[][] q = {
                {x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1}, {x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0},
                {x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0}, {x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1},
                {x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0}, {x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1}};
        for (float[] v : q) {
            for (int k = 0; k < 4; k++) {
                OwnQuads.v(buf, v[k * 3], v[k * 3 + 1], v[k * 3 + 2], cr, cg, cb, a);
            }
        }
    }

    /** Пятно на конце луча: три ромба в осевых плоскостях, ярко в центре и гаснет к вершинам (виден с любой стороны). */
    private static void spot(BufferBuilder buf, float[] c, int rgb, float r, float a) {
        float cr = (rgb >> 16 & 255) / 255F, cg = (rgb >> 8 & 255) / 255F, cb = (rgb & 255) / 255F;
        for (float[][] tips : SPOT_TIPS) {
            for (int k = 0; k < 4; k++) {
                float[] p = tips[k], q = tips[(k + 1) % 4];
                OwnQuads.v(buf, c[0], c[1], c[2], cr, cg, cb, a);
                OwnQuads.v(buf, c[0] + p[0] * r, c[1] + p[1] * r, c[2] + p[2] * r, cr, cg, cb, 0F);
                OwnQuads.v(buf, c[0] + q[0] * r, c[1] + q[1] * r, c[2] + q[2] * r, cr, cg, cb, 0F);
                OwnQuads.v(buf, c[0], c[1], c[2], cr, cg, cb, a);
            }
        }
    }

    private static int lighten(int rgb, float k) {
        int r = rgb >> 16 & 255, g = rgb >> 8 & 255, b = rgb & 255;
        r += Math.round((255 - r) * k);
        g += Math.round((255 - g) * k);
        b += Math.round((255 - b) * k);
        return r << 16 | g << 8 | b;
    }
}
