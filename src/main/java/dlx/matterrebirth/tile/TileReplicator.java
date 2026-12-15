package dlx.matterrebirth.tile;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.chunk.ReplicatorChunks;
import dlx.matterrebirth.energy.ReplicatorSink;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.inventory.ReplicatorAutomation;
import dlx.matterrebirth.inventory.ReplicatorInventory;
import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.mind.MRAdvancements;
import dlx.matterrebirth.mind.OwnerNames;
import dlx.matterrebirth.uu.BloodPatterns;
import ic2.api.item.ElectricItem;
import ic2.api.recipe.IPatternStorage;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.InventoryHelper;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.server.SPacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ITickable;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidActionResult;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidTank;
import net.minecraftforge.fluids.FluidUtil;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Главная (нижняя) часть репликатора клонов: владелец (игрок, который собрал машину), запас энергии и слоты.
 * Энергию принимают обе части через порты (ReplicatorSink), хранит её эта часть.
 * Улучшения IC2: накопитель (+10000 EU запаса за штуку), трансформатор (+1 уровень напряжения за штуку),
 * ускоритель (рост быстрее в 1/0,7 раза и дороже в 1,6 раза за штуку, как в машинах IC2).
 * Резерв (накопитель 3-го уровня и выше) работает как в машинах IC2: неполный запас машины каждый тик доливается
 * из кристалла; излишек сети сверх полного запаса идёт в кристалл (ReplicatorSink). Кристалл питает всё, включая рост.
 * Бак жидкой UU на 16 вёдер, как у репликатора IC2: наполняется из капсул в слоте и через порты трубами
 * (трубы могут и откачивать). Автоматика работает со слотами только через порты (ReplicatorAutomation).
 * С выталкивателем IC2 машина сама выталкивает пустые капсулы в соседние хранилища через порты.
 * Рост клона (этап 4б, решения Антона 07.11): шесть стадий (с 21.11, добавлены органы); стадия стартует, только когда в баке есть
 * вся её UU, и забирает её сразу; без энергии выращенное откатывается (подробности у tickGrowth).
 * Поддержание готового клона (этап 4в, решения Антона 08.11): жизнь стоит 1 mB UU в игровой день и 16 EU/t; без UU
 * или без энергии клон теряет здоровье, с питанием восстанавливает (подробности у tickUpkeep).
 * Материя вместо плоти (5г, Антон 09.11): погибший клон распадается, откат и корзина снимают выращенное — в бак
 * возвращается 1/4 UU выращенного (refundShare); гнилой плоти нет.
 */
public class TileReplicator extends TileEntity implements ITickable {

    /**
     * Внутренний запас без улучшений, EU: как энергетический кристалл IC2. Расчёт Антона 07.11: в каждом конструкционном
     * блоке резонирующий кристалл из 4 энергетических пылей (~444 тыс. EU, как 4/9 энергокристалла), блоков два — около
     * миллиона. Запас на рост не тратится, только держит слои: 1 000 000 / 16 EU/t — около 52 минут без питания.
     */
    public static final double BASE_CAPACITY = 1000000;
    /** Прибавка запаса от одного улучшения-накопителя IC2, EU. */
    public static final double STORAGE_PER_UPGRADE = 10000;

    private final ReplicatorSink sink = new ReplicatorSink(this, BASE_CAPACITY, false);
    private final ReplicatorInventory inventory = new ReplicatorInventory(this::onInventoryChanged);
    private final ReplicatorAutomation automation = new ReplicatorAutomation(inventory);

    /** Объём бака UU, mB (как у репликатора IC2). Окно передаёт объём одним short: не больше 32767. */
    public static final int TANK_CAPACITY = 16000;

    private final FluidTank tank = new FluidTank(TANK_CAPACITY) {
        @Override
        public boolean canFillFluidType(FluidStack fluid) {
            return isUu(fluid);
        }

        @Override
        protected void onContentsChanged() {
            markSaveDirty(); // трубы могут лить каждый тик; сигнал компаратора от бака не зависит
        }
    };

    /*
     * Кнопки внизу экрана (решения Антона 06.11): «Стоп» нет — без шаблона машина не растит, а шаблон и выращенное сбрасывает
     * корзина, как результат в сканере IC2; пауза и продолжение — одна кнопка; «растить заново» — отдельный переключатель.
     */

    /** Номера кнопок окна (Container.enchantItem). */
    public static final int BUTTON_PREV = 0, BUTTON_NEXT = 1, BUTTON_TRASH = 2, BUTTON_PAUSE = 3, BUTTON_REPEAT = 4;

    // --- рост: стадии — нервы, сосуды, органы, скелет, мышцы, кожа (порядок как в развитии зародыша, Антон 21.11; было: скелет
    // первым; органы после сосудов — Антон 21.11) ---

    public static final int STAGES = 6;
    /*
     * Баланс (настройки 5в+, Антон 11.11): числа берутся из раздела «balance» конфига при запуске мира (loadBalance),
     * так что новые значения действуют после перезахода в мир; на сервере — числа сервера, окно получает их от него.
     * Цена UU и время роста клона делятся по стадиям в постоянной пропорции STAGE_SHARE: шкала стадий в окне
     * остаётся верной при любых числах (Антон 11.11). По умолчанию 2000 mB и 20 минут — 400/300/300/300/500/200 mB
     * и 4/3/3/3/5/2 минуты (стадия «Органы», Антон 21.11: сумма прежняя, органы взяли долю у нервов, скелета и мышц).
     */

    /** Доли стадий в цене UU и во времени роста клона, %: нервы, сосуды, органы, скелет, мышцы, кожа. */
    public static final int[] STAGE_SHARE = {20, 15, 15, 15, 25, 10};
    /** UU на стадию, mB (из MRConfig.BALANCE.cloneUu). */
    private static int[] stageUu = split(2000);
    /** Время стадии без ускорителей, тики (из MRConfig.BALANCE.cloneGrowMinutes). */
    private static int[] stageTicks = split(20 * 1200);
    /** Рост, EU/t без ускорителей. */
    private static double growEuBase = 512;
    /** Удержание недоделанных слоёв (пауза, нет UU, мало энергии), EU/t. */
    private static double holdEu = 16;
    /** Жизнь готового клона, EU/t (Антон 09.11: ориентир — полный РИТЭГ IC2); недоделанные слои держатся на holdEu. */
    private static double lifeEu = 32;
    /** Откат без энергии: тиков прогресса за тик (вдвое медленнее роста). */
    public static final double ROLLBACK_SPEED = 0.5;
    private static final double EPS = 1e-6;

    /** Что машина делает сейчас; строка состояния окна. Порядок значений передаётся в окно числом: не менять. */
    // порядок важен: окно получает номер (ordinal); новые значения только в конец
    public enum Status { IDLE, GROWING, NEED_UU, PAUSED, LOW_POWER, ROLLBACK, READY, NO_POWER, CHARGING, OVERLOAD, DEAD, DISASSEMBLY, DECAY }

    // --- поддержание готового клона (этап 4в, решения Антона 08.11) ---

    /** Здоровье клона, как у игрока: 20 единиц (10 сердец). */
    public static final int MAX_HEALTH = 20;
    /**
     * Изменение здоровья за тик: по умолчанию 1 единица в минуту — с полного до гибели без питания 20 минут, один игровой
     * день (настройка cloneLifeMinutes, Антон 06.12).
     */
    private static double healthPerTick = 1.0 / 1200;
    /** Жизнь: mB UU в игровой день; по умолчанию 24 — игровой час (1000 тиков) стоит 1 mB (Антон 09.11), полный бак — 666 дней. */
    private static int lifeUuPerDay = 24;
    private static double lifeUuPerTick = lifeUuPerDay / 24000.0;
    /** У живого клона трубам не отдаются последние 10 игровых дней жизни (по умолчанию 240 mB). */
    private static final int PIPE_KEEP_DAYS = 10;

    /** Прочитать баланс из конфига (запуск мира: FMLServerAboutToStartEvent). Числа вне диапазона подрезаются. */
    public static void loadBalance() {
        MRConfig.Balance b = MRConfig.BALANCE;
        // пределы как в MRConfig (узкие, Антон 06.12): Forge не подрезает числа, вписанные в файл вручную
        stageUu = split(clamp(b.cloneUu, 500, 16000));
        stageTicks = split(clamp(b.cloneGrowMinutes, 5, 120) * 1200);
        growEuBase = clamp(b.growEu, 128, 2048);
        holdEu = clamp(b.holdEu, 4, 512);
        lifeEu = clamp(b.lifeEu, 8, 2048);
        lifeUuPerDay = clamp(b.lifeUuPerDay, 6, 1000);
        lifeUuPerTick = lifeUuPerDay / 24000.0;
        refundShare = clamp(b.refundPercent, 0, 50) / 100.0;
        healthPerTick = (double) MAX_HEALTH / (clamp(b.cloneLifeMinutes, 5, 60) * 1200);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    /**
     * Разделить total по стадиям в пропорции STAGE_SHARE; сумма частей ровно total (остаток от округления вниз
     * достаётся стадиям с наибольшей дробной частью). Наименьшая часть — не меньше 1.
     */
    public static int[] split(int total) {
        int[] part = new int[STAGES];
        int[] rem = new int[STAGES];
        int sum = 0;
        for (int i = 0; i < STAGES; i++) {
            long scaled = (long) total * STAGE_SHARE[i];
            part[i] = (int) (scaled / 100);
            rem[i] = (int) (scaled % 100);
            sum += part[i];
        }
        for (int left = total - sum; left > 0; left--) {
            int best = 0;
            for (int i = 1; i < STAGES; i++) {
                if (rem[i] > rem[best]) {
                    best = i;
                }
            }
            part[best]++;
            rem[best] = -1;
        }
        for (int i = 0; i < STAGES; i++) {
            part[i] = Math.max(1, part[i]);
        }
        return part;
    }

    /** Рост, EU/t без ускорителей (числа сервера). */
    public static double getGrowEuBase() {
        return growEuBase;
    }

    /** Удержание недоделанных слоёв, EU/t. */
    public static double getHoldEu() {
        return holdEu;
    }

    /** Жизнь готового клона, EU/t. */
    public static double getLifeEu() {
        return lifeEu;
    }

    /** Жизнь готового клона, mB UU в игровой день. */
    public static int getLifeUuPerDay() {
        return lifeUuPerDay;
    }

    /** UU на клона, mB (сумма стадий; числа сервера). */
    public static int getCloneUu() {
        int sum = 0;
        for (int v : stageUu) {
            sum += v;
        }
        return sum;
    }

    /** Время роста клона без ускорителей, тики (сумма стадий; числа сервера). */
    public static int getCloneGrowTicks() {
        int sum = 0;
        for (int v : stageTicks) {
            sum += v;
        }
        return sum;
    }

    /** Доля UU выращенного, которую гибель, откат и корзина возвращают в бак (числа сервера). */
    public static double getRefundShare() {
        return refundShare;
    }

    /** Сколько секунд готовый клон с полным здоровьем живёт без питания (числа сервера). */
    public static int getLifeSecondsWithoutPower() {
        return (int) Math.round(MAX_HEALTH / healthPerTick / 20);
    }

    /** Сколько mB у живого клона трубам не отдаётся. */
    public static int pipeKeepMb() {
        return PIPE_KEEP_DAYS * lifeUuPerDay;
    }
    /**
     * Доля UU выращенного, которую гибель, откат и корзина возвращают в бак (Антон 09.11: вместо гнилой плоти; по умолчанию
     * 1/4, настройка refundPercent, Антон 06.12).
     */
    private static double refundShare = 0.25;
    /**
     * Разборка тела (5н-8, Антон 07–08.12): естественный распад без поля — вдвое медленнее роста (при росте 20 мин
     * целое тело 40 мин), быстрая разборка — в 20 раз быстрее роста (целое тело 60 с). Всё от «Времени роста клона»
     * без ускорителей.
     */
    public static final double NATURAL_DECAY = 0.5, FAST_DECAY = 20;

    /** Доля целого тела, разбираемая за тик. */
    private static double decayRate(boolean fast) {
        return (fast ? FAST_DECAY : NATURAL_DECAY) / Math.max(1, getCloneGrowTicks());
    }
    /** Тревожный сигнал, пока здоровье падает: раз в 3 секунды. */
    private static final int ALARM_INTERVAL = 60;
    /**
     * Период перелива отката и распада красный ↔ фиолетовый, тики (Антон 14.11); равен периоду тревоги: тревога отката
     * звучит на красном пике (тик мира кратен периоду), см. client/Shimmer.
     */
    public static final int SHIMMER_TICKS = ALARM_INTERVAL;
    /** Номер события блока «тревога» (сервер → клиенты рядом). */
    public static final int EVENT_ALARM = 1;

    /** Текущая стадия 0..5; STAGES — клон готов. Стадии ниже текущей выращены целиком. */
    private int stage;
    /** Прогресс текущей стадии, тики без ускорителей (0..stageTotal()). */
    private double progress;
    /**
     * Цена UU и время каждой стадии этого клона. Берутся из баланса, когда стадия начинается, и хранятся в машине:
     * начатая стадия доращивается по своей цене, а откат и корзина снимают выращенные стадии по той цене, по которой
     * их растили, даже если настройки поменяли (Антон 11.11: иначе дешёвый рост и дорогой возврат). Клиент получает
     * их с сервера.
     */
    private final int[] costs = stageUu.clone();
    private final int[] times = stageTicks.clone();
    /**
     * Сколько UU текущей стадии внутри, доля 0..1. Стадия забирает всю UU на старте (1); откат снимает прогресс
     * и столько же «оплаты». Пока доля меньше 1, это долг: перед ростом машина добирает его из бака.
     */
    private double paid;
    /** Дробная часть возвращаемой UU, mB (0..1): откат и распад отдают UU в бак целыми mB, остаток копится здесь. */
    private double refundAcc;
    /**
     * Сколько тела ещё не разобрано, 0..1 от целого (5н-8, общая шкала: рост и разрушение меряются одним временем
     * роста клона без ускорителей), и скорость разборки за тик — естественный распад или поле-деструктор.
     */
    private double decay;
    private double decayRate;
    /** UU распада, ещё не пришедшая в бак, mB. */
    private double decayUu;
    /**
     * Поле-деструктор (5н-8, часть 2). destroy — команда в силе: корзина, самоочистка с «растить заново» или «Начать рост»
     * у распадающегося тела; destroyOn — поле работает (в этот тик хватило 2 × holdEu), иначе тело рассыпается само;
     * dropPattern — корзина: в конце убрать и шаблон; regrow — «Начать рост» посреди распада: в конце рост начнётся сам.
     */
    private boolean destroy, destroyOn, dropPattern, regrow;
    /**
     * Что стояло в камере, когда началась разборка: стадия (STAGES — целое тело) и доля её роста; decayFrom — доля
     * целого тела в тот момент. Клиент рисует по ним застывшее тело, пока его разбирают.
     */
    private int bodyStage;
    private double bodyPart, decayFrom;
    // считаются каждый тик, не сохраняются
    private Status status = Status.IDLE;
    private int uuShort;
    private int secondsLeft;

    /** Здоровье готового клона, 0..MAX_HEALTH. */
    private double health;
    /**
     * UU, уже взятая из бака на жизнь клона, mB (0..1). Клон берёт 1 mB вперёд и расходует его за игровой день;
     * кончился — берёт следующий; в баке пусто — голодает.
     */
    private double lifeUu;
    /**
     * Клон погиб: экран пишет «Клон погиб», кольца красные, компаратор 9. Держится до «Начать рост», корзины или смены
     * шаблона (Антон 09.11); с «растить заново» снимается сам в конце распада.
     */
    private boolean dead;
    /**
     * О гибели клона уже сообщено донору крови (6д-1): гибель сообщается один раз, в том числе после загрузки
     * сохранения (Антон 17.11). Ставит и снимает {@link dlx.matterrebirth.mind.CloneWatch}.
     */
    private boolean deathTold;
    // не сохраняются: здоровье падает (для тревоги), счётчик тревоги, последний сигнал компаратора
    private boolean healthFalling;
    /** Тиков с последней тревоги (до ALARM_INTERVAL): тревога не чаще раза в 3 секунды, даже если питание скачет. */
    private int alarmTimer = ALARM_INTERVAL;
    /**
     * Готовый клон голодал меньше ROLLBACK_SHOW тиков назад (14.11): на границе питания «Готов» может чередоваться
     * с «Нет энергии» / «Нужно UU» через тик — окно и кольца всё это время показывают беду (starveStatus).
     */
    private int starveShown;
    private Status starveStatus = Status.NEED_UU;
    private int lastSignal = -1;

    /** Растить заново после каждого воскрешения (иначе один раз). */
    private boolean repeat;
    /** Ручная пауза: рост стоит, выращенное держится на holdEu. */
    private boolean paused;
    /** Выбранный шаблон: копия образца крови из хранилища шаблонов; машина хранит её у себя, как репликатор IC2. */
    private ItemStack pattern = ItemStack.EMPTY;

    /*
     * Облик снаружи (этап 5а): цвет колец, стекло, огни экранчика основания. Сервер считает его каждый тик и шлёт
     * клиентам только устоявшийся (LOOK_DELAY тиков без изменений): мигание состояния на границе не дёргает
     * перерисовку и свет. Упаковано в одно число: биты 0–2 цвет колец (BlockReplicator.Light), 3 — UU в баке,
     * 4 — есть энергия, 5–7 стадия 0..5, 8–12 здоровье 0..20. -1 — ещё не посчитан (всё погашено).
     * Если облик не устаивается дольше LOOK_MAX_WAIT тиков (состояние скачет), уходит последний: иначе кольца и срез
     * застревали в старом цвете (проверка Антона 14.11: откат после «Нужно UU» — кольца и срез оставались жёлтыми).
     */
    private static final int LOOK_DELAY = 10;
    private static final int LOOK_MAX_WAIT = 40;
    private int look = -1;
    private int pendingLook = -1;
    private int pendingTicks;
    /** Тиков подряд, как посчитанный облик отличается от отправленного. */
    private int divergedTicks;
    /**
     * Откат был меньше ROLLBACK_SHOW тиков назад (14.11): на границе питания откат может чередоваться с «Нужно UU»,
     * паузой или «Диапаузой» через тик — окно, кольца и лампочки всё это время показывают откат (см. shownStatus).
     */
    private static final int ROLLBACK_SHOW = 20;
    private int rollbackShown;

    /*
     * 5и: развёртывание при сборке (раскадровка «Рождение клона», Антон 29.11). Сервер запоминает время мира сборки и
     * шлёт его клиентам в пакете машины, пока идёт развёртывание (в мир не пишется). Клиент считает фазу: 1 — закрытая
     * модель (ламели, паз, кольца погашены; стекло уже стоит), 2 — обычная модель, догорают контакты и лампочки.
     */
    public static final float DEPLOY_SECONDS = 7F;
    /** До этого момента развёртывания (с) — закрытая модель (ламели, пазы), потом загораются кольца. */
    public static final float DEPLOY_MODEL_END = 4.5F;
    /**
     * Отблеск по стеклу (ReplicatorDeploy.renderSweep) — единственное, что развёртывание рисует в прозрачном проходе,
     * только в эти секунды. Стекло с 29.11 стоит в модели блока с самого начала и открывается, когда откидываются
     * ламели (Антон: жёсткое стекло, выезжающее из крыши, — против логики).
     */
    public static final float DEPLOY_SWEEP_FROM = 4.6F, DEPLOY_SWEEP_END = 5.35F;
    private long deployStart = -1;
    /** Клиент: данные машины уже приходили. Только что поставленная машина до первого пакета рисуется закрытой. */
    private boolean synced;
    /** Клиент: фаза развёртывания 0 / 1 / 2; читают потоки отрисовки чанков (getActualState). */
    private volatile int deployPhase;
    /** Клиент: момент развёртывания на прошлом тике (пар из швов, ReplicatorDeploy). */
    public float deployPrev = -1;
    /**
     * Клиент: сколько раз модель блока отдавала грани обычной (не закрытой) машины — любой; считает
     * ReplicatorBakedModel из потоков сборки чанков. По нему отрисовщик видит, что чанк после смены фазы пересобран.
     */
    public static volatile int openModelBuilds;
    /** Клиент: openModelBuilds на смене фазы 1 → 2; кадров с тех пор, как пересборку увидели (−1 — ещё нет). */
    private int openBuildsAtSwitch, openFrames = -1;
    private long switchNanos, openSeenNanos;
    /**
     * Сколько ещё держать закрытый облик после того, как чанк начали собирать обычной моделью: не меньше OPEN_FRAMES
     * кадров и OPEN_HOLD нс. Actinium собирает чанк в другом потоке и выгружает на видеокарту позже: 2 кадров
     * (17 мс при 120 fps) не хватило (журнал и Антон 29.11). Полосы поясов отрисовщика лежат глубже граней модели и
     * после её появления ими закрыты, так что запас ничего не удваивает. Стекло в обеих моделях одно и то же.
     */
    private static final int OPEN_FRAMES = 3;
    private static final long OPEN_HOLD = 150_000_000L;
    /** Предел ожидания пересборки после DEPLOY_MODEL_END (с), если её так и не увидели. */
    private static final float OPEN_WAIT = 0.5F;

    /*
     * Рост клона на клиент (этап 5б): доля текущей стадии уходит клиентам ступенями по 1/GROWTH_STEPS, не чаще раза
     * в GROWTH_SYNC тиков (смену стадии и прочее sync() шлёт сразу). Клиент плавно догоняет присланное (shownGrowth).
     */
    private static final int GROWTH_STEPS = 64;
    private static final int GROWTH_SYNC = 20;
    private int growthKey = -1;
    private int growthWait;
    // только клиент: показанная доля роста текущей стадии и стадия, к которой она относится
    private int shownStage = -1;
    private float shownGrowth;
    private float prevShownGrowth;
    /*
     * 5н-4: между посылками показанная доля идёт ровно, с измеренной скоростью машины, а не рывком к каждой ступени
     * (ступень 1/64 стадии приходила раз в ~5 с: фронт печати шёл рывками, частицам роста нельзя было назначить срок
     * прилёта). Последняя присланная доля, тиков с её прихода, скорость (единицы прогресса за тик, со знаком) и
     * величина последней ступени — дальше неё прогноз не заходит.
     */
    private float shownTarget;
    private int shownSince;
    private double shownSpeed;
    private float shownStep;
    /**
     * Клиент, голограмма-чертёж (раскадровка v28, Антон 29.11: «максимально ненавязчивая»): видимость 0..1, плавно за
     * HOLO_FADE тиков. Видна, пока идёт печать до мышц включительно; к концу мышц тает, на коже её нет.
     */
    private float holoFade, prevHoloFade;
    private static final float HOLO_FADE = 30;
    /** Клиент: время мира (тики), когда клон стал готов у нас на глазах (стадия 5 → готов); −1 — вспышки нет. */
    private long birthTick = -1;
    /** Вспышка рождения, тики: свет в камере (Антон 30.11 выбрал «Свет в камере»), как в раскадровке — 1,2 с. */
    public static final float BIRTH_TICKS = 24;

    /** Билет загрузки чанка проверяется на первом тике машины на сервере. */
    private boolean chunkTicketChecked;

    @Nullable
    private UUID ownerId;
    @Nullable
    private String ownerName;

    public ReplicatorSink getSink() {
        return sink;
    }

    public ReplicatorInventory getInventory() {
        return inventory;
    }

    public FluidTank getTank() {
        return tank;
    }

    /** Бак для труб через порты: у живого клона последние pipeKeepMb() mB не откачиваются (Антон, план 4в). */
    public IFluidHandler getPipeTank() {
        return pipeTank;
    }

    private final IFluidHandler pipeTank = new IFluidHandler() {
        @Override
        public IFluidTankProperties[] getTankProperties() {
            return tank.getTankProperties();
        }

        @Override
        public int fill(FluidStack resource, boolean doFill) {
            return tank.fill(resource, doFill);
        }

        @Override
        @Nullable
        public FluidStack drain(FluidStack resource, boolean doDrain) {
            int max = pipeDrainable();
            if (resource == null || max <= 0) {
                return null;
            }
            return tank.drain(new FluidStack(resource, Math.min(resource.amount, max)), doDrain);
        }

        @Override
        @Nullable
        public FluidStack drain(int maxDrain, boolean doDrain) {
            int max = Math.min(maxDrain, pipeDrainable());
            return max > 0 ? tank.drain(max, doDrain) : null;
        }
    };

    private int pipeDrainable() {
        return Math.max(0, tank.getFluidAmount() - (stage >= STAGES ? pipeKeepMb() : 0));
    }

    public IItemHandler getAutomation() {
        return automation;
    }

    public static boolean isUu(@Nullable FluidStack fluid) {
        return fluid != null && fluid.getFluid() != null && ReplicatorInventory.UU_FLUID.equals(fluid.getFluid().getName());
    }

    @Override
    public void update() {
        sink.update(); // в сеть IC2 встаём на первом тике, когда соседи уже загружены
        if (world.isRemote) {
            refreshDeployPhase();
            MatterRebirth.proxy.tickDeploy(this);
            MatterRebirth.proxy.tickMachineSound(this);
            tickShownGrowth();
            tickHologram();
            if (decay > 0) {
                // отладочное ускорение машины гонит тик сервера несколько раз — клиент считает так же (прогон 18: отставал вчетверо)
                decay = Math.max(0, decay - decayRate * Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed)); // распад на клиенте идёт сам, пакет приходит в начале, в конце и при смене скорости
            }
            // тревога отката — на красном пике перелива (Антон 14.11); у распада тревоги нет: клон уже погиб
            if (getLookLight() == BlockReplicator.Light.ROLLBACK && !isDecaying()
                    && world.getTotalWorldTime() % SHIMMER_TICKS == 0) {
                playAlarm();
                debug("client: rollback alarm");
            }
            return;
        }
        if (!chunkTicketChecked) {
            chunkTicketChecked = true;
            // после перезахода билет уже восстановлен Forge (ReplicatorChunks.ticketsLoaded), тогда ничего не делается
            ReplicatorChunks.ensure(world, pos, ownerId);
            migrateSlots();
            refreshNames();
        }
        if (Math.floorMod(world.getTotalWorldTime() + pos.hashCode(), NAME_TICKS) == 0) {
            refreshNames(); // игрок сменил ник и зашёл — машина узнает новый в течение NAME_TICKS
        }
        // TODO(релиз): ОТЛАДКА — убрать цикл перед выпуском (Антон 07.11). Сеть даёт вход раз в тик, поэтому в ускоренных
        // повторах рост и удержание идут из запаса и кристалла: запас тает в N раз быстрее
        if (rollbackShown > 0) {
            rollbackShown--;
        }
        if (starveShown > 0) {
            starveShown--;
        }
        int speed = Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed);
        for (int i = 0; i < speed; i++) {
            topUpFromReserve();
            fillFromContainer(); // до роста: только что залитая капсула оплачивает стадию в этом же тике
            tickGrowth();
            // ещё раз после работы: потраченное за тик кристалл возвращает в запас сразу, и окно видит полный запас,
            // пока кристалл не сел (проверка Антона 07.11: заряд не держался полным)
            topUpFromReserve();
        }
        if (++inputTicks >= INPUT_TICKS) {
            inputEu = sink.takeInjected() / inputTicks;
            inputTicks = 0;
        }
        eject();
        alarm();
        updateLook();
        updateGrowth();
        debugState();
        int signal = comparatorSignal();
        if (signal != lastSignal) {
            lastSignal = signal;
            world.updateComparatorOutputLevel(pos, MRContent.replicator);
            world.updateComparatorOutputLevel(pos.up(), MRContent.replicator);
        }
    }

    // --- рост клона на клиенте (этап 5б) ---

    private int growthKey() {
        return stage * (GROWTH_STEPS + 1) + (int) (getStageProgress() * GROWTH_STEPS);
    }

    /** Сервер: доля роста сменилась на ступень — разослать, но не чаще раза в GROWTH_SYNC тиков. */
    private void updateGrowth() {
        if (growthWait > 0) {
            growthWait--;
        }
        if (growthWait == 0 && growthKey() != growthKey) {
            sync(); // запоминает ступень и запускает ожидание
        }
    }

    /** Клиент: показанная доля плавно догоняет присланную; при смене стадии — сразу (картинка та же: слой целиком). */
    private void tickShownGrowth() {
        float target = (float) getStageProgress();
        prevShownGrowth = shownGrowth;
        if (stage != shownStage) {
            if (shownStage == STAGES - 1 && stage == STAGES) {
                birthTick = world.getTotalWorldTime(); // при загрузке готовой машины shownStage −1: вспышки нет
                debug("client: clone born, birth flash for " + (int) BIRTH_TICKS + " ticks");
            }
            shownStage = stage;
            shownGrowth = prevShownGrowth = target;
            shownTarget = target; // скорость машины со стадией не меняется: прогноз идёт с первого тика новой стадии
            shownSince = 0;
            return;
        }
        if (target != shownTarget) {
            float d = target - shownTarget;
            if (shownSince > 0) {
                if (Math.abs(d) <= 0.25F) {
                    shownSpeed = (double) d * stageTotal() / shownSince;
                    shownStep = Math.abs(d);
                } else {
                    shownSpeed = 0; // скачок (загрузка, отладочная команда): прогноза нет до следующей посылки
                }
                shownSince = 0;
            }
            shownTarget = target;
        }
        shownSince++;
        boolean down = getLookRollback() || getLookLight() == BlockReplicator.Light.ROLLBACK;
        boolean up = !down && getLookLight() == BlockReplicator.Light.GROW;
        float lim = Math.max(1F / GROWTH_STEPS, shownStep);
        float goal = target;
        if (stage < STAGES && (up && shownSpeed > 0 || down && shownSpeed < 0)) {
            float ahead = (float) (shownSpeed / stageTotal() * shownSince);
            goal = Math.max(0, Math.min(1, target + Math.max(-lim, Math.min(lim, ahead))));
        }
        if (!down && shownSpeed > 0 && target > 0 && goal < shownGrowth && shownGrowth - goal <= lim * 1.01F) {
            return; // рост встал (нет UU, пауза), показанное чуть впереди присланного: напечатанное назад не снимать
        }
        if (Math.abs(goal - shownGrowth) < 0.002F && goal == target) {
            shownGrowth = goal; // плавное приближение само не доходит до цели: без этого после отката до нуля
            // у ступней оставалась тонкая полоска слоя (донца костей ног — проверка Антона 08.11)
        } else {
            shownGrowth += (goal - shownGrowth) * 0.1F;
        }
    }

    /** Клиент, раз в тик: голограмма плавно появляется и тает. */
    private void tickHologram() {
        float want = 0;
        if (!isDecaying() && stage <= 4 && getLookLight() != BlockReplicator.Light.OFF && (stage > 0 || shownGrowth * 32 >= 0.05F)) {
            float x = stage == 4 ? (shownGrowth - 0.8F) / 0.2F : 0; // мышцы — стадия 4: последние 20 % тает
            x = x < 0 ? 0 : x > 1 ? 1 : x;
            want = 1 - x * x * (3 - 2 * x);
        }
        prevHoloFade = holoFade;
        holoFade = want > holoFade ? Math.min(want, holoFade + 1 / HOLO_FADE) : Math.max(want, holoFade - 1 / HOLO_FADE);
        if (stage > 4 && !isDecaying()) { // кожа и готовый: голограммы нет сразу (показанная доля мышц не всегда доходит до 1 —
            prevHoloFade = holoFade = 0; // остаток затухания был виден тик на коже, /mrtest 30.11)
        }
    }

    /** Клиент: видимость голограммы 0..1 между тиками. */
    public float getHologram(float partialTicks) {
        if (stage > 4 && !isDecaying()) { // стадия приходит пакетом между тиками: кадр до tickHologram тоже без голограммы (/mrtest 30.11)
            return 0;
        }
        return prevHoloFade + (holoFade - prevHoloFade) * partialTicks;
    }

    /** Клиент, 5л: цвет голограммы (r, g, b 0..1 и множитель яркости) — догоняет цвет колец; время прошлого кадра, нс. */
    private final float[] holoColor = new float[4];
    private long holoColorNanos;
    /** Постоянная плавной смены цвета голограммы, нс: за 0,5 с — 96 % пути. */
    private static final double HOLO_COLOR_TAU = 1.5e8;

    /**
     * Клиент, раз за кадр: цвет голограммы плавно идёт к rgb (0xRRGGBB) и яркости dim; snap — сразу (голограммы не видно).
     */
    public void holoColor(int rgb, float dim, boolean snap) {
        long now = System.nanoTime();
        float k = snap || holoColorNanos == 0 ? 1 : (float) (1 - Math.exp(-(now - holoColorNanos) / HOLO_COLOR_TAU));
        holoColorNanos = now;
        for (int i = 0; i < 3; i++) {
            holoColor[i] += (((rgb >> (16 - 8 * i)) & 0xFF) / 255F - holoColor[i]) * k;
        }
        holoColor[3] += (dim - holoColor[3]) * k;
    }

    /** Клиент: цвет голограммы уже задан хоть раз. */
    public boolean holoColorSet() {
        return holoColorNanos != 0;
    }

    /** Клиент: текущий цвет голограммы {r, g, b, яркость}. */
    public float[] getHoloColor() {
        return holoColor;
    }

    /** Клиент: вспышка рождения 0..1 (быстро вспыхивает за 0,12 с и гаснет к 1,2 с), 0 — нет. */
    public float getBirthFlash(float partialTicks) {
        if (birthTick < 0 || world == null) {
            return 0;
        }
        float d = (world.getTotalWorldTime() - birthTick + partialTicks) / 20F;
        if (d < 0 || d >= BIRTH_TICKS / 20F) {
            return 0;
        }
        return d < 0.12F ? d / 0.12F : 1 - (d - 0.12F) / (BIRTH_TICKS / 20F - 0.12F);
    }

    /** Доля роста текущей стадии для отрисовки клона, 0..1 (между тиками — плавно). */
    public float getShownGrowth(float partialTicks) {
        if (stage != shownStage) {
            return (float) getStageProgress();
        }
        return prevShownGrowth + (shownGrowth - prevShownGrowth) * partialTicks;
    }

    // --- облик (этап 5а) ---

    /**
     * Цвет колец по состоянию (список Антона 08.11): рост — бирюзовый; нужно UU, диапауза, мало EU — жёлтый;
     * откат и распад погибшего клона — перелив красный ↔ фиолетовый (Антон 14.11); перегрузка, клон теряет здоровье
     * (без UU или без энергии), клон погиб (после распада) — красный; клон готов и здоров — зелёный; пауза и пустая
     * машина — белый. Погасшие кольца — только когда в запасе нет энергии.
     */
    private BlockReplicator.Light computeLight() {
        boolean ready = stage >= STAGES;
        switch (shownStatus()) {
            case GROWING:
                return BlockReplicator.Light.GROW;
            case READY:
                return BlockReplicator.Light.OK;
            case NEED_UU:
                return ready ? BlockReplicator.Light.ALERT : BlockReplicator.Light.WAIT;
            case CHARGING:
            case LOW_POWER:
                return BlockReplicator.Light.WAIT;
            case ROLLBACK:
                return BlockReplicator.Light.ROLLBACK;
            case DEAD:
                return decay > 0 ? BlockReplicator.Light.ROLLBACK : BlockReplicator.Light.ALERT;
            case DISASSEMBLY:
            case DECAY:
                return BlockReplicator.Light.ROLLBACK; // тело разбирается: кольца переливаются, как при распаде
            case OVERLOAD:
                return BlockReplicator.Light.ALERT;
            case NO_POWER:
                // готовый клон без энергии теряет здоровье — тревога; пустая камера без энергии — всё погасло
                return ready ? BlockReplicator.Light.ALERT : BlockReplicator.Light.OFF;
            default: // IDLE, PAUSED
                return sink.getEnergyStored() >= 1 ? BlockReplicator.Light.IDLE : BlockReplicator.Light.OFF;
        }
    }

    /**
     * Лампочки экранчика (5б+, Антон 08.11): 0 — погасла, 1 — горит ровно, 2 — медленно пульсирует, 3 — быстро.
     * EU: быстро — откат, перегрузка, готовый клон без энергии (тревога и при пустом запасе); погасла — энергии нет;
     * медленно — «Диапауза» и «Мало EU» (копит); иначе ровно. UU: быстро — «Нужно UU» (стадии или клону);
     * ровно — в баке есть UU; иначе погасла.
     */
    private int euLamp() {
        boolean ready = stage >= STAGES;
        Status s = shownStatus();
        if (s == Status.ROLLBACK || s == Status.OVERLOAD || ready && s == Status.NO_POWER) {
            return 3;
        }
        if (sink.getEnergyStored() < 1) {
            return 0;
        }
        return s == Status.CHARGING || s == Status.LOW_POWER ? 2 : 1;
    }

    private int uuLamp() {
        if (shownStatus() == Status.NEED_UU) {
            return 3;
        }
        return tank.getFluidAmount() > 0 ? 1 : 0;
    }

    /**
     * Облик для клиентов одним числом: биты 0–2 цвет колец, 3 есть UU, 4 есть энергия, 5–7 выращенных стадий,
     * 8–12 здоровье готового клона, 13–14 и 15–16 лампочки EU и UU (euLamp, uuLamp), 17 — есть текущая стадия
     * (шаблон выбран, рост начат, клон не готов и не погиб): её деление на экранчике горит цветом колец;
     * 18 — откат (срез клона переливается, 5г), 19 — в слоте стоит якорь (планки экранчика), 20 — гул машины
     * (machineHums).
     */
    private int computeLook() {
        int l = computeLight().ordinal();
        if (tank.getFluidAmount() > 0) {
            l |= 8;
        }
        if (sink.getEnergyStored() >= 1) {
            l |= 16;
        }
        l |= Math.min(STAGES, stage) << 5;
        if (stage >= STAGES) {
            l |= Math.min(MAX_HEALTH, getHealthShown()) << 8;
        }
        l |= euLamp() << 13;
        l |= uuLamp() << 15;
        // рост не начат (шаблон ждёт «Начать рост») — деление не горит (Антон 08.11); после нажатия горит и в ожидании UU/энергии
        if (!pattern.isEmpty() && stage < STAGES && !dead && (hasGrowth() || !paused)) {
            l |= 1 << 17;
        }
        if (shownStatus() == Status.ROLLBACK) {
            l |= 1 << 18;
        }
        if (!inventory.getStackInSlot(ReplicatorInventory.ANCHOR).isEmpty()) {
            l |= 1 << 19;
        }
        if (machineHums()) {
            l |= 1 << 20;
        }
        return l;
    }

    /**
     * Гул машины (звуки, Антон 06.12): машина гудит, пока тратит энергию на работу — растит, удерживает выращенные
     * слои или поддерживает жизнь готового клона (в том числе на паузе, в «Нужно UU», «Мало EU», «Диапаузе»,
     * «Перегрузке»). Пустая камера ничего не держит — тишина; без питания (откат, «Нет питания») гул глохнет.
     */
    private boolean machineHums() {
        Status s = shownStatus();
        return euUseKind() != EU_USE_NONE && s != Status.NO_POWER && s != Status.ROLLBACK && (s != Status.DEAD || destroyOn); // погибшего разбирает деструктор — машина работает
    }

    /** Облик уже пришёл с сервера (до этого все getLook* — «ничего»). */
    public boolean isLookKnown() {
        return look >= 0;
    }

    public boolean getLookHum() {
        return look >= 0 && (look & (1 << 20)) != 0;
    }

    /** Новый облик уходит клиентам, когда продержался LOOK_DELAY тиков (первый — сразу). */
    private void updateLook() {
        int now = computeLook();
        if (now == look) {
            pendingLook = -1;
            pendingTicks = 0;
            divergedTicks = 0;
            return;
        }
        if (now != pendingLook) {
            pendingLook = now;
            pendingTicks = 0;
        }
        divergedTicks++;
        if (look >= 0 && ++pendingTicks < LOOK_DELAY && divergedTicks < LOOK_MAX_WAIT) {
            return;
        }
        int old = look;
        look = now;
        pendingLook = -1;
        pendingTicks = 0;
        divergedTicks = 0;
        sync();
        if (isLit(old) != isLit(now)) {
            world.checkLight(pos);
            world.checkLight(pos.up());
        }
    }

    private static boolean isLit(int look) {
        return look >= 0 && (look & 7) != BlockReplicator.Light.OFF.ordinal();
    }

    public BlockReplicator.Light getLookLight() {
        BlockReplicator.Light[] all = BlockReplicator.Light.values();
        int i = look & 7;
        return look < 0 || i >= all.length ? BlockReplicator.Light.OFF : all[i];
    }

    public boolean getLookUu() {
        return look >= 0 && (look & 8) != 0;
    }

    public boolean getLookEu() {
        return look >= 0 && (look & 16) != 0;
    }

    public int getLookStage() {
        return look < 0 ? 0 : Math.min(STAGES, (look >> 5) & 7);
    }

    public int getLookHealth() {
        return look < 0 ? 0 : Math.min(MAX_HEALTH, (look >> 8) & 31);
    }

    /** Лампочка EU на экранчике: 0 погасла, 1 ровно, 2 медленно, 3 быстро. */
    public int getLookEuLamp() {
        return look < 0 ? 0 : (look >> 13) & 3;
    }

    /** Лампочка UU на экранчике: 0 погасла, 1 ровно, 3 быстро. */
    public int getLookUuLamp() {
        return look < 0 ? 0 : (look >> 15) & 3;
    }

    /** Есть текущая (растущая или ждущая) стадия. */
    public boolean getLookCurrent() {
        return look >= 0 && (look & (1 << 17)) != 0;
    }

    /** Идёт откат: срез клона переливается красным и фиолетовым. */
    public boolean getLookRollback() {
        return look >= 0 && (look & (1 << 18)) != 0;
    }

    /** В слоте якоря стоит якорь. */
    public boolean getLookAnchor() {
        return look >= 0 && (look & (1 << 19)) != 0;
    }

    // --- 5и: развёртывание ---

    /** Сервер: машина только что собрана (BlockReplicator.tryForm). */
    public void startDeploy() {
        deployStart = world.getTotalWorldTime();
    }

    /**
     * Клиент: секунды от начала развёртывания или −1 (не идёт, выключено в «Производительности»). До первого пакета
     * машины — 0 (закрытая). Часы клиента могут отставать от сервера на тик-другой — тогда тоже 0.
     */
    public float getDeployTime(float partialTicks) {
        if (world == null || !world.isRemote || !MRConfig.PERFORMANCE.deployAnimation) {
            return -1;
        }
        if (!synced) {
            return 0;
        }
        if (deployStart < 0) {
            return -1;
        }
        float t = (world.getTotalWorldTime() - deployStart + partialTicks) / 20F;
        return t < -2 || t >= DEPLOY_SECONDS ? -1 : Math.max(0, t);
    }

    /** Клиент: 1 — закрытая модель (ламели, кольца погашены), 2 — конец развёртывания, 0 — нет. */
    public int getDeployPhase() {
        if (world == null || !world.isRemote) {
            return 0;
        }
        return synced ? deployPhase : MRConfig.PERFORMANCE.deployAnimation ? 1 : 0;
    }

    /**
     * Клиент: отрисовщик рисует закрытый облик (полосы поясов; кольца погашены) — пока модель закрыта и ещё
     * OPEN_FRAMES кадров и OPEN_HOLD после того, как чанк начали собирать обычной моделью: фаза меняется на тике, а чанк собирается
     * в другом потоке, и без этого на стыке несколько кадров не было ни полос отрисовщика, ни граней модели.
     */
    public boolean deployClosedLook(float t) {
        if (t < 0) {
            return false;
        }
        int phase = getDeployPhase();
        return phase == 1 || phase == 2 && t < DEPLOY_MODEL_END + OPEN_WAIT
                && (openFrames < OPEN_FRAMES || System.nanoTime() - openSeenNanos < OPEN_HOLD);
    }

    /** Клиент, раз за кадр (основной проход отрисовщика): заметить пересборку чанка после смены фазы 1 → 2. */
    public void deployFrame(float t) {
        if (deployPhase != 2) {
            return;
        }
        if (openFrames >= 0) {
            openFrames++;
        } else if (openModelBuilds != openBuildsAtSwitch) {
            openFrames = 0;
            openSeenNanos = System.nanoTime();
            debug(String.format(Locale.ROOT, "client: deploy open model built %.0f ms after switch, at %.2f s",
                    (System.nanoTime() - switchNanos) / 1e6, t));
        } else if (t >= DEPLOY_MODEL_END + OPEN_WAIT) {
            openFrames = OPEN_FRAMES;
            openSeenNanos = 0;
            debug("client: deploy open model not seen in " + OPEN_WAIT + " s, closed look dropped");
        }
    }

    /** Клиент: фаза сменилась — перерисовать обе части (модель, кольца) и пересчитать свет. */
    private void refreshDeployPhase() {
        float t = getDeployTime(0);
        int phase = t < 0 ? 0 : t < DEPLOY_MODEL_END ? 1 : 2;
        if (phase != deployPhase) {
            // в журнал — сколько на самом деле прошло от сборки (после конца развёртывания getDeployTime уже −1)
            float at = deployStart < 0 ? t : (world.getTotalWorldTime() - deployStart) / 20F;
            debug("client: deploy phase " + deployPhase + " -> " + phase + " at " + String.format(Locale.ROOT, "%.2f", at) + " s");
            openBuildsAtSwitch = openModelBuilds;
            openFrames = -1;
            switchNanos = System.nanoTime();
            deployPhase = phase;
            world.markBlockRangeForRenderUpdate(pos, pos.up());
            world.checkLight(pos);
            world.checkLight(pos.up());
        }
    }

    /** 5з: состояние лазерных проекторов на клиенте (client/LaserProjectors), на сервере не используется. */
    public Object laserState;
    /** 5з: у машины есть лучи (ставит LaserProjectors на клиенте раз за кадр). */
    public boolean laserBeams;

    /**
     * 5з: в прозрачном проходе отрисовщик вызывается, только пока у машины есть лучи (они ложатся поверх UU и стекла);
     * без лучей проход пропускается целиком (кроме отблеска по стеклу при развёртывании, 5и).
     */
    @Override
    public boolean shouldRenderInPass(int pass) {
        // прозрачный проход нужен всегда: в нём пыль распада, поле удержания, вспышка рождения, лучи и отблеск по стеклу
        return pass == 0 || pass == 1;
    }

    /** Отрисовщик рисует по высоте обеих частей (экранчик, ореол колец, позже клон). */
    @Override
    @SideOnly(Side.CLIENT)
    public AxisAlignedBB getRenderBoundingBox() {
        AxisAlignedBB box = new AxisAlignedBB(pos, pos.add(1, 2, 1));
        return getDeployPhase() == 1 ? box.grow(0.15, 0, 0.15) : box; // 5и: полки ламелей выходят за грань на 2 px
    }

    /**
     * Пока здоровье клона падает, раз в 3 секунды тревожный сигнал IC2 у машины (первый — сразу, если тревоги не было
     * последние 3 секунды). Счётчик идёт всегда: при скачущем питании (сыт / голоден через тик) тревога не звучит
     * чаще (правка 14.11: раньше каждое возвращение голода давало сигнал сразу).
     */
    private void alarm() {
        if (alarmTimer < ALARM_INTERVAL) {
            alarmTimer++;
        }
        if (healthFalling && stage >= STAGES && alarmTimer >= ALARM_INTERVAL) {
            alarmTimer = 0;
            world.addBlockEvent(pos, MRContent.replicator, EVENT_ALARM, 0);
            debug("alarm: clone health falling, " + debugDetails());
        }
    }

    /**
     * Событие блока на клиенте: тревога звучит у машины (свой звук, MachineSounds). На сервере событие только
     * подтверждается, чтобы ушло клиентам рядом.
     */
    @Override
    public boolean receiveClientEvent(int id, int type) {
        if (id != EVENT_ALARM) {
            return super.receiveClientEvent(id, type);
        }
        if (world != null && world.isRemote) {
            playAlarm();
        }
        return true;
    }

    /** Тревога у машины (только на клиенте): один цикл 3 с — три импульса сирены в соль с эхом цеха (Антон 06.12). */
    private void playAlarm() {
        MatterRebirth.proxy.playMachineAlarm(this);
    }

    /**
     * Сигнал компаратора (Антон 08.11): 0 — камера пуста; 1–6 — номер текущей стадии роста; живой клон — 15..10
     * по здоровью (20 — 15, каждые 4 единицы минус 1, 1–3 — 10); 9 — клон погиб.
     */
    public int comparatorSignal() {
        if (dead) {
            return 9;
        }
        if (pattern.isEmpty()) {
            return 0;
        }
        if (stage >= STAGES) {
            return 10 + Math.min(5, getHealthShown() / 4);
        }
        return hasGrowth() ? stage + 1 : 0;
    }

    // --- отладочный лог (настройка debugLog, Антон 14.11): строки [MR-debug x y z] в логе игры, Claude читает их ---

    /** Не больше стольких строк в секунду с одной машины: скачущее состояние не забьёт лог (остальное — счётом). */
    private static final int DEBUG_LINES_PER_SECOND = 8;
    private String debugLastState = "";
    private long debugSecond = -1;
    private int debugLines;

    private void debug(String what) {
        if (!MRConfig.DEBUG.debugLog || world == null) {
            return;
        }
        long time = world.getTotalWorldTime();
        String where = (world.isRemote ? "client " : "") + pos.getX() + " " + pos.getY() + " " + pos.getZ();
        if (time / 20 != debugSecond) {
            if (debugLines > DEBUG_LINES_PER_SECOND) {
                MatterRebirth.LOG.info("[MR-debug {}] ... {} more lines in that second skipped", where,
                        debugLines - DEBUG_LINES_PER_SECOND);
            }
            debugSecond = time / 20;
            debugLines = 0;
        }
        if (++debugLines <= DEBUG_LINES_PER_SECOND) {
            MatterRebirth.LOG.info("[MR-debug {} t{}] {}", where, time, what);
        }
    }

    /** Состояние машины одной строкой для лога. */
    private String debugDetails() {
        return String.format(Locale.ROOT,
                "stage %d progress %.1f%% paid %.3f tank %d mB EU %.0f/%.0f reserve %s health %.2f body left %.4f (%.1f mB) refundAcc %.2f oc %d",
                stage, getStageProgress() * 100, paid, tank.getFluidAmount(), sink.getEnergyStored(), sink.getCapacity(),
                inventory.getStackInSlot(ReplicatorInventory.RESERVE).isEmpty() ? "none"
                        : String.format(Locale.ROOT, "%.0f", ElectricItem.manager.getCharge(inventory.getStackInSlot(ReplicatorInventory.RESERVE))),
                health, decay, decayUu, refundAcc, overclockers());
    }

    /** Раз в тик (сервер): если сменилось состояние, видимое состояние, стадия, флаги или облик — строка в лог. */
    private void debugState() {
        if (!MRConfig.DEBUG.debugLog) {
            return;
        }
        Status shown = shownStatus();
        String state = status + (shown != status ? " (shown " + shown + ")" : "") + ", stage " + stage
                + (paused ? ", paused" : "") + (dead ? ", dead" : "") + (decay > 0 ? ", decaying" : "")
                + (charging ? ", charging" : "") + (repeat ? ", repeat" : "") + ", look " + getLookLight()
                + (pendingLook >= 0 ? " (pending)" : "") + ", comparator " + comparatorSignal();
        if (!state.equals(debugLastState)) {
            debugLastState = state;
            debug("state " + state + " | " + debugDetails());
        }
    }

    // --- TODO(релиз): ОТЛАДКА — прогон /mrtest (Антон 25.11: «сведи ручное тестирование к минимуму»), убрать перед выпуском ---

    /** /mrtest: энергия сети и кристалла резерва в машину не идёт (отключение питания, «Диапауза»). */
    private boolean debugNoInput;
    /** /mrtest: бак считается пустым для оплаты новой стадии («Нужно UU»). */
    private boolean debugNoUu;
    /**
     * /mrtest: машина на время прогона сама держит запас EU и бак UU полными (Антон 25.11: прогоны выпили кристалл
     * резерва — 28 млн → 0, рост встал в «Диапаузу», потом откат). Не действует, пока шаг нарочно отключил питание
     * (debugNoInput) или UU (debugNoUu). TODO(релиз): отладка /mrtest.
     */
    private boolean debugSupply;

    /** /mrtest: сеть и кристалл отключены (ReplicatorSink не берёт энергию). */
    public boolean isDebugNoInput() {
        return debugNoInput;
    }

    /**
     * Шаг прогона /mrtest (сервер). restart — клон заново с нервов: бак UU и запас полные, пауза снята; pause — кнопка
     * паузы; nouu / uu — бак пуст для оплаты и снова нет; poweroff — сеть и кристалл отключены, запас пуст (откат);
     * diapause — сеть и кристалл отключены, запас чуть выше половины («Диапауза»); poweron — питание снова; end — всё
     * отладочное снято. Каждый шаг — строка «mrtest …» в журнале с состоянием машины.
     */
    /**
     * TODO(релиз): отладка тестов (client.TestBench) — конец теста, машина в базовом виде: камера пустая, рост не начат
     * (шаблон ждёт на паузе, как после выбора стрелкой), всё отладочное снято, в баке и запасе — сколько было до теста.
     */
    public void debugReset(int uuBefore, double euBefore) {
        stage = 0;
        progress = 0;
        paid = 0;
        refundAcc = 0;
        decay = 0;
        decayUu = 0;
        destroy = destroyOn = dropPattern = regrow = false;
        bodyStage = 0;
        dead = false;
        health = 0;
        lifeUu = 0;
        System.arraycopy(stageUu, 0, costs, 0, STAGES);
        System.arraycopy(stageTicks, 0, times, 0, STAGES);
        charging = false;
        debugNoInput = false;
        debugNoUu = false;
        debugSupply = false;
        debugSample = ItemStack.EMPTY;
        paused = !pattern.isEmpty();
        status = Status.IDLE;
        tank.drain(tank.getFluidAmount(), true);
        Fluid uu = FluidRegistry.getFluid(ReplicatorInventory.UU_FLUID);
        if (uu != null && uuBefore > 0) {
            tank.fill(new FluidStack(uu, Math.min(uuBefore, TANK_CAPACITY)), true);
        }
        sink.setEnergyStored(Math.max(0, Math.min(euBefore, sink.getCapacity())));
        debugFillReserve();
        markSaveDirty();
        sync();
        boolean was = MRConfig.DEBUG.debugLog;
        MRConfig.DEBUG.debugLog = true;
        debug("mrtest bench: reset to the base state after the test: status " + status + (paused ? ", paused" : "") + " | " + debugDetails());
        MRConfig.DEBUG.debugLog = was;
    }

    /**
     * TODO(релиз): отладка /mrtest — кристалл резерва машины теста заряжен полностью: это часть её базового вида
     * (перед тестом и после него). Возвращает, сколько EU добавлено; −1 — кристалла в машине нет.
     */
    public double debugFillReserve() {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        if (reserve.isEmpty()) {
            return -1;
        }
        double got = ElectricItem.manager.charge(reserve, 1e12, Integer.MAX_VALUE, true, false);
        if (got > 0) {
            markSaveDirty();
        }
        return got;
    }

    /** Тест: шаблон, который стоял перед корзиной теста, — вернуть его, если хранилища шаблонов рядом нет. */
    private ItemStack debugSample = ItemStack.EMPTY;

    /** TODO(релиз): отладка HudTest — шаблон из образца крови без хранилища шаблонов (сцена настоящей машины). */
    public void debugPattern(ItemStack sample) {
        pattern = ItemBloodSample.cleanCopy(sample);
        dead = false;
        paused = false;
        markSaveDirty();
        sync();
    }

    public void debugTest(String what) {
        switch (what) {
            case "deploy": // 5и: развёртывание, как сразу после сборки
                startDeploy();
                sync();
                debug("test: deploy restarted");
                break;
            case "restart":
            case "stage0": // /mrtest dissolve (5н-2): клон сразу на стадии N, 85 %, всё оплачено
            case "stage1":
            case "stage2":
            case "stage3":
            case "stage4":
            case "grow0": // /mrtest dissolve (5н-4): клон на стадии N (5 — кожа), 40 %: рост из частиц посреди стадии
            case "grow1":
            case "grow2":
            case "grow3":
            case "grow4":
            case "grow5":
            case "skin": // /mrtest dissolve (5н-1): клон сразу на коже 85 %, всё оплачено
            case "ready": // HudTest: сразу готовый клон (сцена настоящей машины)
                stage = 0;
                progress = 0;
                paid = 0;
                refundAcc = 0;
                decay = 0;
                decayUu = 0;
                destroy = destroyOn = dropPattern = regrow = false;
                bodyStage = 0;
                dead = false;
                paused = false;
                health = 0;
                System.arraycopy(stageUu, 0, costs, 0, STAGES);
                System.arraycopy(stageTicks, 0, times, 0, STAGES);
                Fluid uu = FluidRegistry.getFluid(ReplicatorInventory.UU_FLUID);
                if (uu != null && tank.getFluidAmount() < TANK_CAPACITY) {
                    tank.fill(new FluidStack(uu, TANK_CAPACITY - tank.getFluidAmount()), true);
                }
                sink.setEnergyStored(sink.getCapacity());
                charging = false;
                debugNoInput = false;
                debugNoUu = false;
                debugSupply = true;
                if (what.startsWith("stage")) {
                    stage = what.charAt(5) - '0';
                    progress = stageTotal() * 0.85;
                    paid = 1;
                    status = Status.GROWING;
                }
                if (what.startsWith("grow")) {
                    stage = what.charAt(4) - '0';
                    progress = stageTotal() * 0.4;
                    paid = 1;
                    status = Status.GROWING;
                }
                if ("skin".equals(what)) {
                    stage = STAGES - 1;
                    progress = stageTotal() * 0.85;
                    paid = 1;
                    status = Status.GROWING;
                }
                if ("ready".equals(what)) {
                    stage = STAGES;
                    status = Status.READY;
                    health = MAX_HEALTH;
                    lifeUu = 0;
                    MRAdvancements.cloneReady(getPatternOwner());
                }
                break;
            case "pause":
                onButton(BUTTON_PAUSE);
                break;
            case "nouu":
                debugNoUu = true;
                break;
            case "uu":
                debugNoUu = false;
                break;
            case "poweroff":
                debugNoInput = true;
                sink.setEnergyStored(0);
                break;
            case "diapause":
                debugNoInput = true;
                sink.setEnergyStored(sink.getCapacity() / 2 + growEu(overclockers()) * 40);
                break;
            case "poweron":
                debugNoInput = false;
                break;
            case "die": // /mrtest dissolve (5н-1): клон погибает, начинается распад (скорость — по «растить заново»)
                if (stage > 0 || progress > 0) {
                    die();
                }
                break;
            case "trash": // /mrtest dissolve (5н-8): корзина, как кнопкой в окне
                if (!pattern.isEmpty()) {
                    debugSample = pattern.copy();
                }
                onButton(BUTTON_TRASH);
                break;
            case "pattern": // после корзины теста: снова взять шаблон из хранилища (стрелка «следующий»)
                onButton(BUTTON_NEXT);
                if (pattern.isEmpty() && !debugSample.isEmpty()) {
                    // хранилища рядом нет (машину собрал тест, шаблон — из крови игрока): вернуть тот же шаблон,
                    // иначе шаги после корзины ждали бы его до таймаута
                    pattern = ItemBloodSample.cleanCopy(debugSample);
                    dead = false;
                    paused = true; // как после стрелки: ждёт «Начать рост»
                }
                break;
            case "decayfast": // /mrtest dissolve (5н-8): идущий распад — на быструю разборку
                if (decay > 0) {
                    destroy = true; // поле-деструктор: дальше tickDecay сам возьмёт энергию и скорость
                    sync();
                }
                break;
            case "end":
                debugNoInput = false;
                debugNoUu = false;
                debugSupply = false;
                break;
            default:
                debug("mrtest: unknown step " + what);
                return;
        }
        markSaveDirty();
        sync();
        boolean was = MRConfig.DEBUG.debugLog;
        MRConfig.DEBUG.debugLog = true;
        debug("mrtest " + what + ": status " + status + (paused ? ", paused" : "") + " | " + debugDetails());
        MRConfig.DEBUG.debugLog = was;
    }

    // --- рост ---

    /**
     * Один тик роста. По порядку:
     * без шаблона машина ждёт; готовый клон держится (поддержание — 4в);
     * меньше holdEu в запасе (и кристалл пуст: он уже долит) — выращенное откатывается;
     * пауза — держит; долг стадии добирается из бака, нет UU — держит; хватает энергии на рост — растёт, иначе держит.
     * Пока в камере пусто, удержание ничего не стоит.
     */
    private void tickGrowth() {
        uuShort = 0;
        secondsLeft = 0;
        // Энергия на шаг роста: пришедшее за тик из сети, затем верхняя половина запаса, затем кристалл резерва.
        // Запас ниже половины на рост не тратится — он держит слои при перебоях. Дошли до половины — «Диапауза», запас
        // копится до полного (charging), потом рост из запаса снова разрешён; пришедшего из сети хватает — растёт и так.
        // Решение Антона 07.11: полная молния значит «растёт», надпись не мигает. Остаток пришедшего — в запас.
        double in = sink.takeTickInput();
        if (debugNoInput) {
            in = 0; // TODO(релиз): отладка /mrtest
        } else if (debugSupply) { // TODO(релиз): отладка /mrtest — запас и бак полные, как от бесконечного источника
            sink.setEnergyStored(sink.getCapacity());
            if (!debugNoUu) {
                Fluid uu = FluidRegistry.getFluid(ReplicatorInventory.UU_FLUID);
                if (uu != null && tank.getFluidAmount() < TANK_CAPACITY) {
                    tank.fill(new FluidStack(uu, TANK_CAPACITY - tank.getFluidAmount()), true);
                }
            }
        }
        if (pattern.isEmpty()) {
            storeInput(in);
            charging = false; // растить нечего: следующий рост начнётся с обычного правила половины
            status = Status.IDLE; // корзина сбрасывает шаблон вместе с выращенным: без шаблона камера пуста
            return;
        }
        if (stage >= STAGES) {
            charging = false; // клон готов: «растить заново» начнёт с обычного правила половины
            tickUpkeep(in);
            return;
        }
        if (decay > 0) {
            tickDecay(in); // сам распад энергии не просит, поле-деструктор — 2 × удержание
            return;
        }
        if (dead) {
            storeInput(in); // камера пуста, шаблон ждёт «Начать рост»
            status = Status.DEAD;
            return;
        }
        int oc = overclockers();
        double eu = growEu(oc);
        double half = sink.getCapacity() / 2;
        // Полнота считается вместе с пришедшим за этот тик: удержание слоёв (16 EU/t) снимается каждый тик после зарядки,
        // и без учёта входа запас в момент проверки всегда на 16 EU ниже полного (проверка Антона 07.11: 999984 / 1000000)
        if (charging && sink.getEnergyStored() + in >= sink.getCapacity() - EPS) {
            charging = false; // запас снова полон
        }
        boolean neverFromStore = false; // рост дороже, чем может дать даже полный запас (много ускорителей)
        if (canGrowNow()) {
            double fromStore = charging ? 0 : Math.max(0, sink.getEnergyStored() - half);
            double need = Math.max(0, eu - in);
            double store = Math.min(need, fromStore);
            if (in + store + reserveCanGive(need - store) >= eu - EPS) {
                payDebt();
                if (in >= eu) {
                    storeInput(in - eu);
                } else {
                    use(store);
                    dischargeReserve(need - store);
                }
                if (sink.getEnergyStored() <= half + EPS && in < eu) {
                    charging = true; // верхняя половина израсходована: дальше копим до полного
                }
                grow(oc);
                return;
            }
            if (!charging) {
                charging = true; // запас у половины, а сети и кристалла мало
            }
            // верхняя половина полного запаса вместе с кристаллом не покроет шаг (с базой 1 000 000 это от 15 ускорителей):
            // зарядка до полного не поможет: «Перегрузка» (Антон 07.11) — убрать ускорители, добавить хранение или поднять вход
            neverFromStore = in + (sink.getCapacity() - half) + reserveCanGive(need) < eu - EPS;
        }
        // запас вместе с пришедшим за тик: удержание берётся сначала из входа (holdFrom), запас трогается только при нехватке
        double stored = Math.min(sink.getCapacity(), sink.getEnergyStored() + in);
        boolean growth = hasGrowth();
        if (stored < holdEu) {
            storeInput(in);
            stored = sink.getEnergyStored();
            if (growth) {
                status = Status.ROLLBACK;
                // остатка меньше удержания не хватает ни на что: он уходит на попытку удержать слои, экран гаснет
                // (иначе несколько EU висели бы в запасе вечно и экран не выключался, проверка Антона 07.11)
                use(stored);
                rollback();
            } else {
                status = stored < 1 ? Status.NO_POWER : paused ? Status.PAUSED : Status.LOW_POWER;
            }
            return;
        }
        if (paused) {
            // на паузе запас тоже может уйти до половины (сеть слабее 16 EU/t удержания): машина сама переходит
            // в «Диапаузу» и копит до полного, потом снова «Пауза» (Антон 07.11). Без выращенного удерживать нечего —
            // шаблон ждёт «Начать рост» как обычно
            if (growth && stored <= half + EPS) {
                charging = true;
            }
            status = growth && charging ? Status.CHARGING : Status.PAUSED;
            holdFrom(in, growth);
            return;
        }
        if (debt() > payTank()) {
            status = Status.NEED_UU;
            uuShort = debt() - payTank();
            holdFrom(in, growth);
            return;
        }
        // UU есть, но питания мало и запас у половины: рост остановлен, запас копится до полного, слои держатся из него
        // (отдельное состояние с пояснением — просьба Антона 07.11)
        // камера пуста (стадия ещё не начата): удерживать нечего, «Диапауза» не к месту — «Мало EU», рост начнётся
        // после полной зарядки или от нужного входа (Антон 07.11)
        status = neverFromStore ? Status.OVERLOAD : charging && growth ? Status.CHARGING : Status.LOW_POWER;
        holdFrom(in, growth);
    }

    /**
     * Один тик жизни готового клона (Антон 08.11, числа 09.11). Энергия lifeEu (по умолчанию 32 EU/t): из пришедшего, затем из запаса
     * (кристалл уже долил). UU lifeUuPerDay (24 mB) на игровой день, берётся вперёд по 1 mB (на игровой час). Есть и то и другое — здоровье растёт на 1 в минуту до 20; нет UU или
     * энергии — падает на 1 в минуту (одновременно обоих — так же), звучит тревога; дошло до нуля — клон погибает.
     * Без энергии UU не тратится.
     */
    private void tickUpkeep(double in) {
        double stored = Math.min(sink.getCapacity(), sink.getEnergyStored() + in);
        boolean fed = false;
        if (stored >= lifeEu - EPS) {
            holdFrom(in, lifeEu);
            if (lifeUu < lifeUuPerTick - EPS && tank.getFluidAmount() >= 1) {
                tank.drain(1, true);
                lifeUu += 1;
            }
            if (lifeUu >= lifeUuPerTick - EPS) {
                lifeUu = Math.max(0, lifeUu - lifeUuPerTick);
                fed = true;
            }
            status = fed ? Status.READY : Status.NEED_UU;
            uuShort = fed ? 0 : 1;
        } else {
            // остаток меньше расхода жизни ни на что не хватает: уходит на попытку, лампа EU гаснет (как при откате роста)
            storeInput(in);
            use(sink.getEnergyStored());
            status = Status.NO_POWER;
        }
        healthFalling = !fed;
        if (!fed) {
            starveShown = ROLLBACK_SHOW;
            starveStatus = status;
        }
        health = fed ? Math.min(MAX_HEALTH, health + healthPerTick) : Math.max(0, health - healthPerTick);
        if (health <= EPS) {
            die();
            return;
        }
        markSaveDirty();
    }

    /**
     * Гибель клона (5г, Антон 09.11; скорость — 5н-8): тело распадается сверху вниз (само — за два времени роста, с
     * «растить заново» — быстро, за 1/20 времени роста), 1/4 UU всех шести стадий (по их ценам)
     * за это время приходит в бак; шаблон остаётся. Рост стоит на паузе: «Начать рост» прерывает распад (остаток UU
     * приходит сразу) и начинает рост. С «растить заново» рост начинается сам в конце распада; без него «Клон погиб»
     * держится и после распада, пока игрок не начнёт рост, не нажмёт корзину или не сменит шаблон.
     */
    private void die() {
        double grown = 0;
        for (int i = 0; i < STAGES; i++) {
            grown += costs[i]; // до takeStageValues: она перепишет цену первой стадии
        }
        stage = 0;
        progress = 0;
        paid = 0;
        takeStageValues();
        charging = false;
        health = 0;
        lifeUu = 0;
        healthFalling = false;
        decay = 1;
        decayFrom = 1;
        bodyStage = STAGES;
        bodyPart = 0;
        destroy = repeat; // самоочистка: с «растить заново» машина сама включает деструктор (если есть питание)
        destroyOn = false;
        dropPattern = false;
        regrow = false;
        decayRate = decayRate(false);
        decayUu = grown * refundShare;
        paused = true;
        dead = true;
        status = Status.DEAD;
        sync();
        debug(String.format(Locale.ROOT, "clone died: decay starts, %.1f mB will return over %d ticks (%s), repeat %s",
                decayUu, (int) Math.ceil(1 / decayRate), repeat ? "destructor if powered, growth restarts after it" : "natural, twice the growth time", repeat));
    }

    /** Энергия поля-деструктора за тик: вдвое больше удержания (следует за настройкой сервера). */
    public static double destroyEu() {
        return 2 * holdEu;
    }

    /**
     * Один тик разборки тела. Команда деструктора в силе и энергии хватает (2 × holdEu из пришедшего и запаса) — поле
     * работает, тело уходит в 20 раз быстрее роста; нет — рассыпается само, вдвое медленнее роста. Питание вернулось —
     * поле включается снова (не раньше, чем в запасе наберётся на секунду работы: без мигания при слабом входе).
     * Равная доля оставшейся UU уходит в бак; в конце корзина убирает шаблон, «растить заново» начинает рост.
     */
    private void tickDecay(double in) {
        double need = destroyEu(), have = in + sink.getEnergyStored();
        boolean on = destroy && (destroyOn ? have >= need - EPS : in >= need - EPS || have >= need * 20);
        if (on) {
            holdFrom(in, need);
        } else {
            storeInput(in);
        }
        double rate = decayRate(on);
        boolean changed = on != destroyOn || rate != decayRate;
        destroyOn = on;
        decayRate = rate;
        status = dead && !dropPattern ? Status.DEAD : on ? Status.DISASSEMBLY : Status.DECAY;
        if (changed) {
            sync();
            debug(String.format(Locale.ROOT, "decay: destructor %s (%s), %.1f%% of the body left, %d ticks to the end, %.0f EU/t",
                    on ? "on" : "off", destroy ? "commanded" : "not commanded", decay * 100, (int) Math.ceil(decay / decayRate), on ? need : 0));
        }
        double step = Math.min(decay, decayRate), part = decayUu * step / decay;
        decay = decay - step < 1e-9 ? 0 : decay - step;
        decayUu = decay > 0 ? Math.max(0, decayUu - part) : 0;
        secondsLeft = (int) Math.ceil(decay / decayRate / 20 - EPS);
        returnUu(part);
        if (decay > 0) {
            markSaveDirty();
            return;
        }
        endDecay();
    }

    /** Тело разобрано до конца: корзина убирает шаблон, «растить заново» или «Начать рост» начинают рост. */
    private void endDecay() {
        boolean drop = dropPattern, grow = !drop && (repeat || regrow);
        decay = 0;
        decayUu = 0;
        secondsLeft = 0;
        destroy = false;
        destroyOn = false;
        dropPattern = false;
        regrow = false;
        if (drop) {
            refundAcc = 0;
            paused = false;
            dead = false;
            pattern = ItemStack.EMPTY;
            status = Status.IDLE;
        } else if (grow) {
            dead = false;
            paused = false;
        } else if (!dead) {
            paused = false;
        }
        sync();
        debug("decay finished, tank now " + tank.getFluidAmount() + " mB" + (drop ? ", trash: pattern removed" : grow ? ", growth restarts" : ""));
    }

    /** Распад прерван (новый рост, корзина, смена шаблона): остаток его UU приходит в бак сразу. */
    private void finishDecay() {
        if (decay > 0 || decayUu > 0) {
            debug(String.format(Locale.ROOT, "decay interrupted at %.1f%% of the body left: rest %.1f mB returned at once", decay * 100, decayUu));
            returnUu(decayUu);
            decayUu = 0;
            decay = 0;
        }
    }

    /** Поле-деструктор работает (на клиенте — для отрисовки поля и волн). */
    public boolean isDestroying() {
        return decay > 0 && destroyOn;
    }

    /** Деструктор скомандован (корзина, самоочистка), даже если сейчас не хватает энергии. */
    public boolean isDestroyCommanded() {
        return decay > 0 && destroy;
    }

    /** Корзина уже нажата: в конце разборки шаблон уберётся. */
    public boolean isTrashing() {
        return decay > 0 && dropPattern;
    }

    /** Что стояло в камере в начале разборки: стадия (STAGES — целое тело) и доля её роста. */
    public int getBodyStage() {
        return decay > 0 ? bodyStage : 0;
    }

    public float getBodyPart() {
        return decay > 0 ? (float) bodyPart : 0;
    }

    /** Доля целого тела в начале разборки (волны идут от неё к нулю). */
    public float getDecayFrom() {
        return decay > 0 ? (float) Math.max(1e-6, decayFrom) : 0;
    }

    /** Доля целого тела, разбираемая за тик сейчас (для журнала и /mrtest). */
    public double getDecayRate() {
        return decay > 0 ? decayRate : 0;
    }

    /** Погибший клон ещё распадается (на клиенте — для отрисовки). */
    public boolean isDecaying() {
        return decay > 0;
    }

    /** Сколько тела ещё не распалось, 0..1 (между тиками — плавно). */
    public float getDecayLeft(float partialTicks) {
        return decay <= 0 ? 0 : (float) Math.max(0, Math.min(1, decay - partialTicks * decayRate * Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed)));
    }

    /** Здоровье клона для экрана и компаратора: целое, вверх (0 только у погибшего). */
    public int getHealthShown() {
        return stage >= STAGES ? Math.max(0, Math.min(MAX_HEALTH, (int) Math.ceil(health - EPS))) : 0;
    }

    /** Здоровье, 0..1 (шкала слева на экране «Поддержание»). */
    public double getHealthFraction() {
        return stage >= STAGES ? health / MAX_HEALTH : 0;
    }

    /**
     * На сколько игровых дней хватит UU в баке (и уже взятой) клону: только полные дни (Антон 09.11 — полный бак
     * показывает 666, а не 667); UU осталось меньше чем на день — UU_DAYS_LESS_THAN_ONE; 0 — UU нет совсем.
     */
    public int getUuDays() {
        if (stage < STAGES) {
            return 0;
        }
        double mb = tank.getFluidAmount() + lifeUu;
        // остаток взятого 1 mB меньше расхода за тик клону уже не помогает (он голодает) — это «UU нет», а не «<1 дн.»
        if (mb < lifeUuPerTick - EPS) {
            return 0;
        }
        int days = (int) Math.floor(mb / lifeUuPerDay + EPS);
        return days > 0 ? days : UU_DAYS_LESS_THAN_ONE;
    }

    /** getUuDays: UU есть, но меньше чем на игровой день (окно пишет «<1 дн.»). */
    public static final int UU_DAYS_LESS_THAN_ONE = -1;

    public boolean isDead() {
        return dead;
    }

    public boolean isDeathTold() {
        return deathTold;
    }

    public void setDeathTold(boolean told) {
        if (deathTold != told) {
            deathTold = told;
            markSaveDirty();
        }
    }

    /** Запас дошёл до половины при нехватке питания: рост из запаса запрещён, пока запас не станет полным. */
    private boolean charging;

    /** Сколько UU не хватает до оплаты текущей стадии (долг после отката или вся цена новой стадии), mB. */
    private int debt() {
        return paid < 1 - EPS ? Math.max(0, (int) Math.ceil((1 - paid) * stageCost() - EPS)) : 0;
    }

    /** Можно расти, если хватит энергии: есть шаблон, стадия не последняя, не пауза, UU на долг есть. */
    private boolean canGrowNow() {
        return !pattern.isEmpty() && stage < STAGES && !paused && debt() <= payTank();
    }

    /**
     * UU в баке для оплаты стадии. TODO(релиз): отладка /mrtest — при debugNoUu бак для оплаты пуст (журнал 25.11: флаг
     * проверялся только у «Нужно UU», а canGrowNow оплатил мышцы из бака, и «Нужно UU» не наступило).
     */
    private int payTank() {
        return debugNoUu ? 0 : tank.getFluidAmount();
    }

    // --- сведения для полноэкранной «Нейросвязи» (6д-3, шаг 4б) ---

    /** Вход усредняется за секунду. */
    private static final int INPUT_TICKS = 20;
    /** Как часто машина сверяет сохранённые ники с текущими по UUID (refreshNames), тиков. */
    private static final int NAME_TICKS = 100;
    private int inputTicks;
    /** Средний вход из сети за последнюю секунду, EU/t (на рост, в запас и в кристалл). */
    private double inputEu;

    /** Средний вход из сети за последнюю секунду, EU/t. */
    public double getInputEu() {
        return inputEu;
    }

    /** Что машина тратит сейчас: рост, жизнь готового клона, удержание выращенного или ничего (EU_USE_*). */
    public int euUseKind() {
        if (decay > 0 && destroyOn) {
            return EU_USE_DESTROY;
        }
        if (dead || pattern.isEmpty() || decay > 0) {
            return EU_USE_NONE;
        }
        if (stage >= STAGES) {
            return EU_USE_LIFE;
        }
        Status s = getStatus();
        if (s == Status.GROWING) {
            return EU_USE_GROW;
        }
        return hasGrowth() && s != Status.ROLLBACK ? EU_USE_HOLD : EU_USE_NONE;
    }

    public static final int EU_USE_NONE = 0, EU_USE_GROW = 1, EU_USE_LIFE = 2, EU_USE_HOLD = 3, EU_USE_DESTROY = 4;

    /** Сколько машина тратит сейчас, EU/t (по euUseKind). */
    public double euUseNow() {
        switch (euUseKind()) {
            case EU_USE_GROW:
                return growEu(overclockers());
            case EU_USE_LIFE:
                return lifeEu;
            case EU_USE_HOLD:
                return holdEu;
            case EU_USE_DESTROY:
                return destroyEu();
            default:
                return 0;
        }
    }

    /** Сколько UU ещё нужно до готового клона: долг текущей стадии и цены следующих, mB. */
    public int uuToReady() {
        if (stage >= STAGES || pattern.isEmpty()) {
            return 0;
        }
        int mb = paid < 1 - EPS ? Math.max(0, (int) Math.ceil((1 - paid) * stageCost() - EPS)) : 0;
        for (int i = stage + 1; i < STAGES; i++) {
            mb += stageUu[i];
        }
        return mb;
    }

    /** Секунд до готового клона при нынешних ускорителях, если рост не прервётся; 0 — уже готов. */
    public int secondsToReady() {
        if (stage >= STAGES) {
            return 0;
        }
        double ticks = Math.max(0, stageTotal() - progress);
        for (int i = stage + 1; i < STAGES; i++) {
            ticks += stageTicks[i];
        }
        double speed = Math.pow(0.7, -overclockers()) * Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed);
        return (int) Math.min(Integer.MAX_VALUE, Math.ceil(ticks / speed / 20 - EPS));
    }

    /** Здоровье клона, единиц с дробью (сведения: убывание и время до гибели). */
    public double getHealthExact() {
        return stage >= STAGES ? health : 0;
    }

    /** Секунд до гибели клона, если здоровье так и будет убывать; −1 — не убывает. */
    public int secondsToDeath() {
        if (stage < STAGES || dead) {
            return -1;
        }
        Status s = getStatus();
        if (s != Status.NEED_UU && s != Status.NO_POWER) {
            return -1;
        }
        double speed = Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed);
        return (int) Math.ceil(health / healthPerTick / speed / 20 - EPS);
    }

    /** Сколько EU на рост машина просит у сети сверх места в запасе (ReplicatorSink). 0 — расти сейчас нельзя. */
    public double growDemand() {
        if (canGrowNow()) {
            return growEu(overclockers());
        }
        // расти нельзя, но есть что держать: сеть отдаёт 16 EU/t удержания прямо во вход, запас остаётся полным
        // (иначе запас каждый тик на 16 EU ниже полного, а кристалл тратится на удержание — проверка Антона 07.11)
        if (pattern.isEmpty()) {
            return 0;
        }
        return stage >= STAGES ? lifeEu : hasGrowth() ? holdEu : 0;
    }

    private void payDebt() {
        int debt = debt();
        if (debt > 0) {
            tank.drain(debt, true);
            debug("stage " + (stage + 1) + " paid: " + debt + " mB taken from tank, tank now " + tank.getFluidAmount() + " mB");
        }
        if (paid < 1) {
            paid = 1;
            markDirty();
        }
    }

    /** Один шаг роста (энергия уже списана). */
    private void grow(int oc) {
        double speed = Math.pow(0.7, -oc);
        double total = stageTotal();
        progress = Math.min(total, progress + speed);
        status = Status.GROWING;
        secondsLeft = (int) Math.ceil((total - progress) / speed / 20 - EPS);
        if (progress >= total - EPS) {
            stage++;
            progress = 0;
            paid = 0;
            takeStageValues();
            if (stage >= STAGES) {
                status = Status.READY;
                health = MAX_HEALTH; // готовый клон здоров; первый 1 mB на жизнь берётся следующим тиком
                lifeUu = 0;
            }
            debug(stage >= STAGES ? "clone ready" : "stage " + stage + " grown, next stage " + (stage + 1));
            sync(); // новая стадия на клиент (окно, позже модель)
            if (stage >= STAGES) {
                MRAdvancements.cloneReady(getPatternOwner()); // «Двойник», «Запасной план»
            }
        } else {
            markSaveDirty();
        }
    }

    /** Пришедшее из сети — в запас; что не влезло — в кристалл резерва (остальное возвращать уже некуда). */
    private void storeInput(double amount) {
        if (amount <= 0) {
            return;
        }
        double room = Math.max(0, sink.getCapacity() - sink.getEnergyStored());
        double put = Math.min(room, amount);
        sink.setEnergyStored(sink.getEnergyStored() + put);
        if (amount > put) {
            chargeReserveFromNet(amount - put);
        }
    }

    /** Сколько кристалл резерва может отдать прямо сейчас (проверка без списания). */
    private double reserveCanGive(double amount) {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        if (amount <= 0 || reserve.isEmpty() || debugNoInput) { // debugNoInput — TODO(релиз): отладка /mrtest
            return 0;
        }
        return ElectricItem.manager.discharge(reserve, amount, sink.getSinkTier(), true, false, true);
    }

    private void dischargeReserve(double amount) {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        if (amount > 0 && !reserve.isEmpty()) {
            ElectricItem.manager.discharge(reserve, amount, sink.getSinkTier(), true, false, false);
            markSaveDirty();
        }
    }

    /**
     * Откат без энергии, вдвое медленнее роста: снимается прогресс и столько же «оплаты» (потом это долг).
     * Снятое постепенно возвращает в бак 1/4 своей UU (5г, Антон 09.11; по цене этой стадии у этого клона).
     * Текущая стадия дошла до нуля — неизрасходованная UU, взятая ею под ещё не выращенную часть, возвращается в бак
     * целиком, и откат идёт в предыдущую, выращенную целиком стадию.
     */
    private void rollback() {
        rollbackShown = ROLLBACK_SHOW;
        int cost = stageCost();
        if (progress > EPS) {
            double lost = Math.min(ROLLBACK_SPEED, progress);
            progress -= lost;
            paid = Math.max(0, paid - lost / stageTotal());
            returnUu(lost / stageTotal() * cost * refundShare);
            if (progress > EPS) {
                markSaveDirty();
                return;
            }
            progress = 0;
        }
        int unspent = (int) Math.floor(paid * cost + EPS);
        refund(unspent);
        debug("rollback: stage " + (stage + 1) + " removed to zero, unspent " + unspent + " mB returned, tank now "
                + tank.getFluidAmount() + " mB" + (stage > 0 ? ", rolling back stage " + stage : ", chamber empty"));
        paid = 0;
        if (stage > 0) {
            stage--;
            progress = stageTotal(); // выращенная стадия снимается по своим числам
            paid = 1;
        }
        sync();
    }

    /** В камере что-то есть: выращенные слои, прогресс или уже оплаченная стадия. */
    public boolean hasGrowth() {
        return stage > 0 || progress > EPS || paid > EPS;
    }

    /**
     * Удержание за тик: сначала из пришедшего из сети, недостающее — из запаса; остаток входа — в запас.
     * Пустая камера ничего не тратит.
     */
    private void holdFrom(double in, boolean growth) {
        holdFrom(in, growth ? holdEu : 0);
    }

    /** Расход need EU за тик: сначала из пришедшего, недостающее — из запаса; остаток входа — в запас. */
    private void holdFrom(double in, double need) {
        double take = Math.min(in, need);
        storeInput(in - take);
        if (take < need) {
            use(Math.min(need - take, sink.getEnergyStored()));
        }
    }

    /**
     * Отметить, что машину нужно сохранить, без markDirty: тот каждый раз шлёт соседям обновление компаратора, а рост,
     * поддержание, заряд и бак меняются каждый тик (оптимизация 5в, Антон 09.11). Компараторы машина обновляет сама,
     * когда меняется её сигнал (update → comparatorSignal).
     */
    private void markSaveDirty() {
        if (world != null) {
            world.markChunkDirty(pos, this);
        }
    }

    private void use(double eu) {
        if (eu > 0) {
            sink.setEnergyStored(Math.max(0, sink.getEnergyStored() - eu));
        }
    }

    public int overclockers() {
        int n = 0;
        for (int i = 0; i < ReplicatorInventory.UPGRADE_COUNT; i++) {
            ItemStack stack = inventory.getStackInSlot(ReplicatorInventory.UPGRADE_FIRST + i);
            if (ReplicatorInventory.upgradeKind(stack) == ReplicatorInventory.Upgrade.OVERCLOCKER) {
                n += stack.getCount();
            }
        }
        return n;
    }

    /** Вернуть в бак дробное количество UU: целые mB — сразу, дробная часть копится до следующего раза. */
    private void returnUu(double mb) {
        if (mb <= 0) {
            return;
        }
        refundAcc += mb;
        int whole = (int) Math.floor(refundAcc + EPS);
        if (whole > 0) {
            refund(whole);
            refundAcc = Math.max(0, refundAcc - whole);
        }
    }

    /**
     * Мир до 5г: в слоте 2 могла лежать гнилая плоть (теперь это слот якоря), а якорь — в слотах улучшений.
     * Чужое и лишнее из слота якоря выпадает рядом; первый якорь из слотов улучшений переходит в свой слот,
     * остальные выпадают. Ничего не пропадает.
     */
    private void migrateSlots() {
        ItemStack held = inventory.getStackInSlot(ReplicatorInventory.ANCHOR);
        if (!held.isEmpty() && (!ReplicatorInventory.isAnchor(held) || held.getCount() > 1)) {
            ItemStack drop = held.copy();
            ItemStack keep = ItemStack.EMPTY;
            if (ReplicatorInventory.isAnchor(held)) {
                keep = drop.splitStack(1);
            }
            inventory.setStackInSlot(ReplicatorInventory.ANCHOR, keep);
            spawnNear(drop);
        }
        for (int i = 0; i < ReplicatorInventory.UPGRADE_COUNT; i++) {
            int slot = ReplicatorInventory.UPGRADE_FIRST + i;
            ItemStack stack = inventory.getStackInSlot(slot);
            if (!ReplicatorInventory.isAnchor(stack)) {
                continue;
            }
            ItemStack rest = stack.copy();
            inventory.setStackInSlot(slot, ItemStack.EMPTY);
            if (inventory.getStackInSlot(ReplicatorInventory.ANCHOR).isEmpty()) {
                inventory.setStackInSlot(ReplicatorInventory.ANCHOR, rest.splitStack(1));
            }
            spawnNear(rest);
        }
    }

    private void spawnNear(ItemStack stack) {
        if (!stack.isEmpty()) {
            InventoryHelper.spawnItemStack(world, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, stack);
        }
    }

    /** Вернуть UU в бак (что не влезло в полный бак, пропадает). */
    private void refund(int mb) {
        Fluid uu = FluidRegistry.getFluid(ReplicatorInventory.UU_FLUID);
        if (mb > 0 && uu != null) {
            tank.fill(new FluidStack(uu, mb), true);
        }
    }

    /**
     * Машина в мире (сервер, после чтения сохранения): если текущая стадия ещё не начата (ни прогресса, ни оплаты),
     * её цена и время берутся из нынешних настроек; начатая доращивается по своим.
     */
    @Override
    public void onLoad() {
        if (world != null && !world.isRemote && stage < STAGES && progress <= EPS && paid <= EPS) {
            takeStageValues();
        }
        if (world != null && !world.isRemote) {
            debug("loaded: status " + status + ", " + debugDetails() + " | stage UU mB " + Arrays.toString(costs)
                    + " (config now " + Arrays.toString(stageUu) + "), stage ticks " + Arrays.toString(times)
                    + ", shares % " + Arrays.toString(STAGE_SHARE));
        }
    }

    public int getStage() {
        return stage;
    }

    /** Прогресс текущей стадии, 0..1. */
    public double getStageProgress() {
        return stage >= STAGES ? 1 : progress / stageTotal();
    }

    /**
     * Общий рост клона за все стадии, 0..1 (панель «Нейросвязь», 6д-2): доли стадий как у цены и времени
     * (STAGE_SHARE), текущая — по своему прогрессу; у готового и погибшего — 1.
     */
    public double getTotalGrowth() {
        if (stage >= STAGES) {
            return 1;
        }
        double done = 0;
        for (int i = 0; i < stage; i++) {
            done += STAGE_SHARE[i];
        }
        return Math.max(0, Math.min(1, (done + STAGE_SHARE[stage] * getStageProgress()) / 100));
    }

    /** Состояние для окна (как его видит игрок, см. shownStatus). */
    public Status getStatus() {
        return shownStatus();
    }

    /**
     * Состояние, которое видит игрок: недавний откат (ROLLBACK_SHOW) перекрывает чередующиеся с ним состояния, пока
     * в камере есть выращенное; рост и погибший клон показываются как есть. Готовый клон, голодавший меньше секунды
     * назад, показывается голодным (starveStatus). Логика машины читает status.
     */
    private Status shownStatus() {
        if (starveShown > 0 && status == Status.READY && stage >= STAGES) {
            return starveStatus;
        }
        if (rollbackShown > 0 && status != Status.ROLLBACK && status != Status.GROWING && status != Status.DEAD
                && stage < STAGES && !dead && hasGrowth()) {
            return Status.ROLLBACK;
        }
        return status;
    }

    /** Сколько UU не хватает на стадию (или на долг), mB; при состоянии NEED_UU. */
    public int getUuShort() {
        return uuShort;
    }

    /** Секунд до конца текущей стадии при нынешних ускорителях; при состоянии GROWING. */
    public int getSecondsLeft() {
        return secondsLeft;
    }

    /** Рост, EU/t, с ускорителями n штук. */
    public static double growEu(int overclockers) {
        return growEu(growEuBase, overclockers);
    }

    /** Рост при базе base EU/t (окно считает по числу сервера) с ускорителями n штук. */
    public static double growEu(double base, int overclockers) {
        return base * Math.pow(1.6, overclockers);
    }

    /**
     * Взять цену и время текущей стадии из баланса (стадия начинается или машина пуста). У готового клона текущей стадии
     * нет: числа «Кожи» остаются теми, по которым её растили.
     */
    private void takeStageValues() {
        if (stage < STAGES) {
            costs[stage] = stageUu[stage];
            times[stage] = stageTicks[stage];
        }
    }

    /** Цена UU текущей стадии, mB (своя у этого клона). */
    private int stageCost() {
        return costs[Math.min(stage, STAGES - 1)];
    }

    /** Время текущей стадии без ускорителей, тики (своё у этого клона). */
    private int stageTotal() {
        return times[Math.min(stage, STAGES - 1)];
    }

    /**
     * Капсула (или другой контейнер с UU) из верхнего слота сливается в бак, пустая уходит в нижний слот.
     * Берём по одной и только целиком: пока в баке нет места на всю капсулу или в нижнем слоте нет места
     * для пустой, машина ждёт. Исключение: контейнер лежит в слоте один и в нём больше UU, чем вмещает весь бак
     * (такой целиком не влезет никогда) — тогда сливаем сколько влезет, остаток ждёт в том же слоте.
     */
    private void fillFromContainer() {
        ItemStack in = inventory.getStackInSlot(ReplicatorInventory.UU_IN);
        int room = tank.getCapacity() - tank.getFluidAmount();
        FluidStack contained = in.isEmpty() ? null : FluidUtil.getFluidContained(in);
        if (room <= 0 || !isUu(contained)) {
            return;
        }
        // tryEmptyContainer работает с копией одной штуки, сам слот не трогает
        FluidActionResult test = FluidUtil.tryEmptyContainer(in, tank, room, null, false);
        if (!test.isSuccess()) {
            return; // ведро и подобные сливаются только целиком: ждём, пока освободится место
        }
        if (FluidUtil.getFluidContained(test.getResult()) != null) {
            // слилась бы только часть: ждём места на всё, кроме контейнера больше всего бака, лежащего в слоте одним
            if (in.getCount() != 1 || contained.amount <= tank.getCapacity()) {
                return;
            }
            FluidActionResult done = FluidUtil.tryEmptyContainer(in, tank, room, null, true);
            if (done.isSuccess()) {
                inventory.setStackInSlot(ReplicatorInventory.UU_IN, done.getResult().copy());
            }
            return;
        }
        if (!test.getResult().isEmpty()
                && !inventory.insertInternal(ReplicatorInventory.CELL_OUT, test.getResult(), true).isEmpty()) {
            return; // некуда положить пустую капсулу
        }
        FluidActionResult done = FluidUtil.tryEmptyContainer(in, tank, room, null, true);
        if (!done.isSuccess()) {
            return;
        }
        ItemStack left = in.copy();
        left.shrink(1);
        inventory.setStackInSlot(ReplicatorInventory.UU_IN, left.isEmpty() ? ItemStack.EMPTY : left);
        ItemStack empty = done.getResult();
        if (!empty.isEmpty()) {
            ItemStack rest = inventory.insertInternal(ReplicatorInventory.CELL_OUT, empty, false);
            if (!rest.isEmpty()) {
                // проверка выше это исключает, но предмет не должен пропасть ни при каком раскладе
                InventoryHelper.spawnItemStack(world, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, rest);
            }
        }
    }

    /** Выталкиватель IC2: пустые капсулы уходят в соседние хранилища через порты. */
    private void eject() {
        IBlockState state = world.getBlockState(pos);
        if (state.getBlock() != MRContent.replicator) {
            return;
        }
        boolean any = false;
        boolean[] allowed = new boolean[EnumFacing.VALUES.length];
        for (int i = 0; i < ReplicatorInventory.UPGRADE_COUNT; i++) {
            ItemStack upgrade = inventory.getStackInSlot(ReplicatorInventory.UPGRADE_FIRST + i);
            if (ReplicatorInventory.upgradeKind(upgrade) != ReplicatorInventory.Upgrade.EJECTOR) {
                continue;
            }
            any = true;
            EnumFacing dir = ejectorDirection(upgrade);
            if (dir == null) {
                java.util.Arrays.fill(allowed, true);
            } else {
                allowed[dir.getIndex()] = true;
            }
        }
        if (!any) {
            return;
        }
        // порты: задняя грань обеих частей, низ нижней, верх верхней
        EnumFacing back = state.getValue(BlockReplicator.FACING).getOpposite();
        BlockPos upper = pos.up();
        ejectSlot(ReplicatorInventory.CELL_OUT, allowed, back, upper);
    }

    private void ejectSlot(int slot, boolean[] allowed, EnumFacing back, BlockPos upper) {
        if (allowed[back.getIndex()]) {
            ejectTo(slot, pos, back);
            ejectTo(slot, upper, back);
        }
        if (allowed[EnumFacing.DOWN.getIndex()]) {
            ejectTo(slot, pos, EnumFacing.DOWN);
        }
        if (allowed[EnumFacing.UP.getIndex()]) {
            ejectTo(slot, upper, EnumFacing.UP);
        }
    }

    private void ejectTo(int slot, BlockPos from, EnumFacing side) {
        ItemStack stack = inventory.getStackInSlot(slot);
        if (stack.isEmpty()) {
            return;
        }
        BlockPos target = from.offset(side);
        if (!world.isBlockLoaded(target)) {
            return; // не грузим соседний чанк ради выталкивания
        }
        TileEntity te = world.getTileEntity(target);
        if (te == null || !te.hasCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, side.getOpposite())) {
            return;
        }
        IItemHandler handler = te.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, side.getOpposite());
        if (handler == null) {
            return;
        }
        // сначала проба, потом ровно столько, сколько влезет: никаких промежуточных потерь
        int fits = stack.getCount() - ItemHandlerHelper.insertItem(handler, stack.copy(), true).getCount();
        if (fits <= 0) {
            return;
        }
        ItemStack taken = inventory.extractItem(slot, fits, false);
        ItemStack rest = ItemHandlerHelper.insertItem(handler, taken, false);
        if (!rest.isEmpty()) {
            // сосед принял меньше, чем обещал: возвращаем в слот, а если некуда, роняем рядом
            ItemStack notReturned = inventory.insertInternal(slot, rest, false);
            if (!notReturned.isEmpty()) {
                InventoryHelper.spawnItemStack(world, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, notReturned);
            }
        }
    }

    /** Сторона, выбранная в выталкивателе IC2 (хранится в NBT «dir»: 1..6), или null, если «любая». */
    @Nullable
    private static EnumFacing ejectorDirection(ItemStack upgrade) {
        NBTTagCompound tag = upgrade.getTagCompound();
        int dir = tag != null ? tag.getByte("dir") : 0;
        return dir >= 1 && dir <= 6 ? EnumFacing.VALUES[dir - 1] : null;
    }

    // --- шаблон, пауза и повтор (кнопки окна) ---

    public boolean isRepeat() {
        return repeat;
    }

    public boolean isPaused() {
        return paused;
    }

    public ItemStack getPattern() {
        return pattern;
    }

    /** Текущий ник владельца выбранного шаблона (по UUID, OwnerNames) или null, если шаблон не выбран. */
    @Nullable
    public String getPatternName() {
        return pattern.isEmpty() ? null : ItemBloodSample.getOwnerDisplayName(pattern);
    }

    /**
     * Сервер: обновить сохранённые ники (владельца шаблона и сборщика машины) по UUID — игрок сменил ник, и машина
     * запоминает новый: так он сохранится в мире и дойдёт до клиентов, которые сами владельца не видят (не в сети).
     */
    private void refreshNames() {
        boolean changed = false;
        if (!pattern.isEmpty()) {
            String stored = ItemBloodSample.getOwnerName(pattern);
            String now = OwnerNames.server(ItemBloodSample.getOwnerId(pattern), stored);
            if (now != null && !now.equals(stored)) {
                ItemBloodSample.setOwnerName(pattern, now);
                debug("owner name: pattern " + stored + " -> " + now);
                changed = true;
            }
        }
        if (ownerId != null) {
            String now = OwnerNames.server(ownerId, ownerName);
            if (now != null && !now.equals(ownerName)) {
                debug("owner name: builder " + ownerName + " -> " + now);
                ownerName = now;
                changed = true;
            }
        }
        if (changed) {
            sync();
        }
    }

    /**
     * Активна ли машина: есть заряд в её запасе или в кристалле резерва, который её поддерживает (решение Антона 06.11).
     * Иначе экран окна выключен и кнопки не работают.
     */
    public boolean isPowered() {
        if (sink.getEnergyStored() >= 1) {
            return true;
        }
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        return !reserve.isEmpty() && ElectricItem.manager.getCharge(reserve) >= 1;
    }

    /** Нажатие кнопки в окне (на сервере). Неизвестные номера и нажатия без заряда ничего не делают. */
    public void onButton(int id) {
        if (!isPowered()) {
            debug("button " + id + " ignored: no power");
            return;
        }
        debug("button " + id + ", status " + status);
        if (id == BUTTON_PREV || id == BUTTON_NEXT) {
            cyclePattern(id == BUTTON_NEXT ? 1 : -1);
        } else if (id == BUTTON_TRASH) {
            reset();
        } else if (id == BUTTON_PAUSE && decay > 0) {
            // «Начать рост» посреди распада: тело мгновенно не исчезает — включается деструктор, рост начнётся после него
            if (!dropPattern && !regrow) {
                regrow = true;
                destroy = true;
                sync();
                debug(String.format(Locale.ROOT, "start growth during decay: destructor commanded, %.1f%% of the body left", decay * 100));
            }
        } else if (id == BUTTON_PAUSE) {
            if (canPause()) {
                paused = !paused;
                if (!paused) {
                    finishDecay(); // «Начать рост» во время распада: остаток UU сразу, рост начинается
                    dead = false; // начат новый рост
                }
                sync();
            }
        } else if (id == BUTTON_REPEAT) {
            if (!pattern.isEmpty()) {
                repeat = !repeat;
                if (decay > 0 && !dropPattern && !regrow) { // «растить заново» посреди распада включает и снимает самоочистку
                    destroy = repeat;
                    debug(String.format(Locale.ROOT, "repeat %s during decay: %.1f%% of the body left, destructor %s", repeat, decay * 100,
                            destroy ? "commanded" : "called off"));
                }
                sync();
            }
        }
    }

    /*
     * Без шаблона пауза, «растить заново» и корзина не работают, живы только стрелки (решение Антона 07.11).
     * Окно проверяет то же самое по своим данным и рисует такие кнопки тёмными.
     */

    /** Пауза: есть шаблон и клон ещё растёт (у готового клона пауза тёмная). */
    public boolean canPause() {
        // в «Диапаузе» и «Перегрузке» рост и так стоит: пауза неактивна (Антон 07.11); со стоящей паузой статус PAUSED, снять её можно
        return !pattern.isEmpty() && stage < STAGES && status != Status.CHARGING && status != Status.OVERLOAD
                && !(decay > 0 && dropPattern); // тело под корзиной: расти нечему
    }

    /** Корзина: есть шаблон. Если в камере что-то есть, окно сначала спрашивает подтверждение (решение Антона 07.11). */
    public boolean canReset() {
        if (pattern.isEmpty() || decay > 0 && dropPattern) {
            return false; // корзина уже нажата: тело разбирается, шаблон уйдёт в конце
        }
        // убрать тело можно только деструктором, а ему нужна энергия (5н-8); пустую камеру корзина чистит и так
        return !hasGrowth() && decay <= 0 || sink.getEnergyStored() >= destroyEu() - EPS;
    }

    /** Сколько секунд деструктор будет разбирать то, что стоит в камере сейчас (для подтверждения корзины). */
    public int resetSeconds() {
        double part = decay > 0 ? decay : grownShare();
        return (int) Math.ceil(part / decayRate(true) / 20 - EPS);
    }

    /** Выращенная доля целого тела, 0..1 — по ценам стадий (они же доли времени роста). */
    private double grownShare() {
        if (!hasGrowth()) {
            return 0;
        }
        double all = 0, grown = 0;
        for (int i = 0; i < STAGES; i++) {
            all += costs[i];
            if (i < stage) {
                grown += costs[i];
            }
        }
        if (stage < STAGES) {
            grown += progress / stageTotal() * stageCost();
        }
        return all <= 0 ? 0 : Math.max(0, Math.min(1, grown / all));
    }

    /**
     * Сколько UU корзина вернёт в бак сейчас, mB (подтверждение корзины показывает это число): неизрасходованная UU
     * текущей стадии (взятая под ещё не выращенную часть) — целиком, выращенное — 1/4 по ценам своих стадий,
     * плюс остаток распада. Не больше свободного места в баке: излишек пропал бы.
     */
    public int resetUu() {
        double back = refundAcc + decayUu;
        int unbuilt = 0;
        if (hasGrowth()) {
            for (int i = 0; i < Math.min(stage, STAGES); i++) {
                back += costs[i] * refundShare;
            }
            if (stage < STAGES) {
                double built = progress / stageTotal();
                back += built * stageCost() * refundShare;
                // вверх: за первые доли секунды роста стадия не теряет 1 mB (проверка Антона 07.11: 999 из 1000);
                // больше заплаченного вернуть нельзя — unbuilt ≤ paid ≤ 1, корзина разовая
                unbuilt = (int) Math.ceil(Math.max(0, paid - built) * stageCost() - EPS);
            }
        }
        int total = unbuilt + (int) Math.floor(back + EPS);
        return Math.max(0, Math.min(total, tank.getCapacity() - tank.getFluidAmount()));
    }

    /**
     * Корзина: убрать шаблон и выращенное. В бак сразу возвращается resetUu() (распад, если идёт, кончается).
     * Пауза снимается вместе с ростом, «растить заново» — настройка, остаётся.
     */
    private void reset() {
        if (!canReset()) {
            return;
        }
        if (decay > 0) { // тело уже распадается: корзина включает деструктор и в конце уберёт шаблон
            destroy = true;
            dropPattern = true;
            regrow = false;
            sync();
            debug(String.format(Locale.ROOT, "trash during decay: destructor commanded, %.1f%% of the body left, pattern goes at the end", decay * 100));
            return;
        }
        double share = grownShare();
        if (share > 1e-6) {
            // в камере есть выращенное: его разбирает поле-деструктор. Неистраченная UU текущей стадии — в бак сразу,
            // с выращенного — 1/4 по мере разборки
            double grown = 0;
            for (int i = 0; i < Math.min(stage, STAGES); i++) {
                grown += costs[i];
            }
            int unbuilt = 0;
            double built = 0;
            if (stage < STAGES) {
                built = progress / stageTotal();
                grown += built * stageCost();
                unbuilt = (int) Math.ceil(Math.max(0, paid - built) * stageCost() - EPS);
            }
            bodyStage = stage;
            bodyPart = built;
            decayFrom = share;
            decay = share;
            decayUu = grown * refundShare;
            decayRate = decayRate(false);
            destroy = true;
            // canReset уже проверил запас: поле работает с первого же пакета — клиент не успеет «отпустить» поле удержания
            // (прогон 20: кадр между пакетами, деструктор шёл полосой, а не по всему полю)
            destroyOn = true;
            decayRate = decayRate(true);
            dropPattern = true;
            regrow = false;
            debug(String.format(Locale.ROOT, "trash: destructor starts on %.1f%% of a body (stage %d, %.1f%% of it), %d mB back at once, %.1f mB as it goes, %d ticks, %s",
                    share * 100, bodyStage, built * 100, unbuilt, decayUu, (int) Math.ceil(share / decayRate(true)), debugDetails()));
            stage = 0;
            progress = 0;
            paid = 0;
            takeStageValues();
            refund(unbuilt);
            paused = true;
            charging = false;
            health = 0;
            lifeUu = 0;
            healthFalling = false;
            dead = false;
            status = Status.DISASSEMBLY;
            sync();
            return;
        }
        int back = resetUu();
        debug("trash: " + back + " mB returned (tank was " + tank.getFluidAmount() + " mB), " + debugDetails());
        stage = 0;
        progress = 0;
        paid = 0;
        takeStageValues();
        refundAcc = 0;
        decay = 0;
        decayUu = 0;
        refund(back);
        paused = false;
        charging = false;
        health = 0;
        lifeUu = 0;
        dead = false;
        pattern = ItemStack.EMPTY;
        sync();
    }

    /** Сменить шаблон стрелками можно, только пока камера пуста; иначе сначала корзина. */
    public boolean canChangePattern() {
        return !hasGrowth() && decay <= 0; // тело в камере (и распадающееся) убирает только корзина
    }

    private void cyclePattern(int dir) {
        if (!canChangePattern()) {
            return;
        }
        List<ItemStack> list = findPatterns();
        if (list.isEmpty()) {
            return;
        }
        UUID current = pattern.isEmpty() ? null : ItemBloodSample.getOwnerId(pattern);
        int idx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (ItemBloodSample.getOwnerId(list.get(i)).equals(current)) {
                idx = i;
                break;
            }
        }
        int next = idx < 0 ? (dir > 0 ? 0 : list.size() - 1) : Math.floorMod(idx + dir, list.size());
        ItemStack chosen = ItemBloodSample.cleanCopy(list.get(next));
        // тот же владелец и скин — тот же шаблон (сохранённый ник в хранилище мог устареть: машина обновила свой, refreshNames)
        if (!Objects.equals(ItemBloodSample.getOwnerId(chosen), current)
                || !Objects.equals(ItemBloodSample.getSkin(chosen), ItemBloodSample.getSkin(pattern))) {
            pattern = chosen;
            debug("pattern changed (" + list.size() + " patterns available)");
            finishDecay(); // смена шаблона во время распада: остаток UU сразу
            dead = false;
            // выбранный шаблон ждёт на паузе: стрелками можно спокойно долистать до нужного, рост (и списание UU)
            // начинается кнопкой «начать рост» (замечание Антона 07.11: иначе стадия стартовала сразу и стрелки блокировались)
            paused = true;
            sync();
            // шаблон из хранилища — значит, кровь записана сканером (и в мирах, где это было до достижений)
            MRAdvancements.grantOnline(ItemBloodSample.getOwnerId(chosen), MRAdvancements.SCAN);
        }
    }

    /**
     * Образцы крови из хранилищ шаблонов IC2, подключённых к портам (как штатный репликатор берёт шаблоны у соседнего хранилища).
     * Один шаблон на владельца: одинаковые образцы из разных хранилищ не повторяются.
     */
    public List<ItemStack> findPatterns() {
        List<ItemStack> result = new ArrayList<>();
        IBlockState state = world.getBlockState(pos);
        if (state.getBlock() != MRContent.replicator) {
            return result;
        }
        EnumFacing back = state.getValue(BlockReplicator.FACING).getOpposite();
        BlockPos upper = pos.up();
        BlockPos[] neighbours = {pos.offset(back), pos.down(), upper.offset(back), upper.up()};
        List<UUID> seen = new ArrayList<>();
        for (BlockPos n : neighbours) {
            if (!world.isBlockLoaded(n)) {
                continue;
            }
            TileEntity te = world.getTileEntity(n);
            if (!(te instanceof IPatternStorage)) {
                continue;
            }
            List<ItemStack> stored = ((IPatternStorage) te).getPatterns();
            if (stored == null) {
                continue;
            }
            for (ItemStack p : stored) {
                if (BloodPatterns.isBloodPattern(p) && !seen.contains(ItemBloodSample.getOwnerId(p))) {
                    seen.add(ItemBloodSample.getOwnerId(p));
                    result.add(p);
                }
            }
        }
        return result;
    }

    /** Сохранить и разослать клиентам (шапка и кнопки окна берут данные с клиентской копии машины). */
    private void sync() {
        growthKey = growthKey();
        growthWait = GROWTH_SYNC;
        markDirty();
        IBlockState state = world.getBlockState(pos);
        world.notifyBlockUpdate(pos, state, state, 3);
    }

    // --- трубы и автоматика: только через порты (сторона null — внутренний доступ, например подсказки модов) ---

    /** Порт ли эта грань нижней части. */
    private boolean isPort(@Nullable EnumFacing side) {
        if (side == null) {
            return true;
        }
        if (world == null) {
            return false;
        }
        IBlockState state = world.getBlockState(pos);
        return state.getBlock() == MRContent.replicator && BlockReplicator.isPort(state, side);
    }

    @Override
    public boolean hasCapability(Capability<?> capability, @Nullable EnumFacing facing) {
        if (capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY
                || capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY) {
            return isPort(facing);
        }
        return super.hasCapability(capability, facing);
    }

    @Override
    @Nullable
    public <T> T getCapability(Capability<T> capability, @Nullable EnumFacing facing) {
        if (capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY) {
            return isPort(facing) ? CapabilityItemHandler.ITEM_HANDLER_CAPABILITY.cast(automation) : null;
        }
        if (capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY) {
            return isPort(facing) ? CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY.cast(pipeTank) : null;
        }
        return super.getCapability(capability, facing);
    }

    /**
     * Как слот разрядки в машинах IC2 (проверено по IC2: Energy.onWorldTick → InvSlotDischarge): каждый тик до работы машины
     * неполный запас доливается из кристалла резерва. Сеть восполняет запас в конце тика, поэтому при достаточном питании
     * кристалл не тратится, а при нехватке питает всё, включая рост. Уровень разрядки — уровень машины.
     */
    private void topUpFromReserve() {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        double stored = sink.getEnergyStored();
        double room = sink.getCapacity() - stored;
        // debugNoInput, debugSupply — TODO(релиз): отладка /mrtest. С бесконечным источником теста запас и так полон
        // каждый тик — кристалл резерва тест не тратит (прогоны 32–33 выпили его до нуля, заметил сеанс ПК 15.12)
        if (reserve.isEmpty() || room <= 0 || debugNoInput || debugSupply) {
            return;
        }
        double got = ElectricItem.manager.discharge(reserve, room, sink.getSinkTier(), true, false, false);
        if (got > 0) {
            sink.setEnergyStored(stored + got);
            markSaveDirty();
        }
    }

    /**
     * Сколько ещё энергии сети может взять кристалл резерва за тик: не больше пакета его уровня
     * (по уровню самого накопителя, а не машины: с трансформаторами уровень машины растёт до 14).
     * ReplicatorSink просит у сети это сверх места в запасе; запас наполняется первым.
     */
    public double reserveDemand() {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        if (reserve.isEmpty()) {
            return 0;
        }
        double packet = ic2.api.energy.EnergyNet.instance.getPowerFromTier(ReplicatorInventory.electricTier(reserve));
        return ElectricItem.manager.charge(reserve, packet, sink.getSinkTier(), false, true);
    }

    /** Излишек сети, не влезший в полный запас, заряжает кристалл резерва. Возвращает, сколько взято. */
    public double chargeReserveFromNet(double amount) {
        ItemStack reserve = inventory.getStackInSlot(ReplicatorInventory.RESERVE);
        if (reserve.isEmpty() || amount <= 0) {
            return 0;
        }
        double moved = ElectricItem.manager.charge(reserve, Math.min(amount, reserveDemand()), sink.getSinkTier(), false, false);
        if (moved > 0) {
            markSaveDirty();
        }
        return moved;
    }

    /** Окно может изменить стопку улучшений напрямую (докладывание мышью), без уведомления инвентаря. */
    public void onUpgradesChangedExternally() {
        onInventoryChanged();
    }

    private void onInventoryChanged() {
        applyUpgrades();
        markDirty();
    }

    /** Пересчитать запас и уровень по улучшениям в слотах. */
    private void applyUpgrades() {
        int storage = 0;
        int transformers = 0;
        for (int i = 0; i < ReplicatorInventory.UPGRADE_COUNT; i++) {
            ItemStack stack = inventory.getStackInSlot(ReplicatorInventory.UPGRADE_FIRST + i);
            switch (ReplicatorInventory.upgradeKind(stack)) {
                case ENERGY_STORAGE:
                    storage += stack.getCount();
                    break;
                case TRANSFORMER:
                    transformers += stack.getCount();
                    break;
                default:
                    break;
            }
        }
        sink.setCapacity(BASE_CAPACITY + STORAGE_PER_UPGRADE * storage);
        sink.setSinkTier(Math.min(ReplicatorSink.TIER + transformers, ReplicatorInventory.MAX_TIER));
        if (sink.getEnergyStored() > sink.getCapacity()) {
            sink.setEnergyStored(sink.getCapacity()); // убрали накопитель: лишнее пропадает, как в IC2
        }
    }

    /** Выбросить содержимое слотов (слом машины). После этого слоты пусты, повторный вызов ничего не даст. */
    public void dropContents(World world, BlockPos pos) {
        for (int i = 0; i < inventory.getSlots(); i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!stack.isEmpty()) {
                InventoryHelper.spawnItemStack(world, pos.getX(), pos.getY(), pos.getZ(), stack.copy());
                inventory.setStackInSlot(i, ItemStack.EMPTY);
            }
        }
    }

    @Override
    public void invalidate() {
        sink.invalidate();
        super.invalidate();
    }

    @Override
    public void onChunkUnload() {
        sink.onChunkUnload();
    }

    // --- перенос сознания (этап 6а, Антон 15.11) ---

    /** В камере готовый живой клон из крови этого игрока (кто собрал машину — неважно). */
    public boolean hasReadyCloneOf(UUID player) {
        return !pattern.isEmpty() && stage >= STAGES && !dead && decay <= 0 && health > EPS
                && player.equals(ItemBloodSample.getOwnerId(pattern));
    }

    /** Якорь работает: стоит в своём слоте и машина под энергией (Антон 09.11) — клон доступен из других измерений. */
    public boolean isAnchorWorking() {
        return ReplicatorInventory.isAnchor(inventory.getStackInSlot(ReplicatorInventory.ANCHOR)) && isPowered();
    }

    /** В слоте якоря стоит якорь (работает он или нет — isAnchorWorking). */
    public boolean hasAnchor() {
        return ReplicatorInventory.isAnchor(inventory.getStackInSlot(ReplicatorInventory.ANCHOR));
    }

    /** Чья кровь в выбранном шаблоне (для нейросвязи, 6д); null — шаблона нет или образец без владельца. */
    @Nullable
    public UUID getPatternOwner() {
        return pattern.isEmpty() ? null : ItemBloodSample.getOwnerId(pattern);
    }

    /** В камере клон выбранного шаблона в любом виде: растёт (хоть одна оплаченная стадия), готов или погиб. */
    public boolean holdsClone() {
        return !pattern.isEmpty() && (hasGrowth() || stage >= STAGES || dead);
    }

    /**
     * Беда клона для уведомлений нейросвязи (6д-1), как её видит игрок у машины (отображаемое состояние), без
     * задержек — их добавляет {@link dlx.matterrebirth.mind.CloneWatch}: TROUBLE_HEALTH — готовый клон теряет
     * здоровье (нет UU или энергии), TROUBLE_ROLLBACK — откат роста, TROUBLE_DEAD — клон погиб (распад и после него,
     * пока не начат новый рост). Перегрузка бедой не считается: клону она не вредит.
     */
    public int getTrouble() {
        if (pattern.isEmpty()) {
            return TROUBLE_NONE;
        }
        if (dead) {
            return TROUBLE_DEAD;
        }
        Status s = shownStatus();
        if (stage >= STAGES && (s == Status.NEED_UU || s == Status.NO_POWER)) {
            return TROUBLE_HEALTH;
        }
        return s == Status.ROLLBACK ? TROUBLE_ROLLBACK : TROUBLE_NONE;
    }

    /** При TROUBLE_HEALTH: здоровье падает от нехватки UU (иначе — энергии). */
    public boolean isTroubleNoUu() {
        return shownStatus() == Status.NEED_UU;
    }

    public static final int TROUBLE_NONE = 0;
    public static final int TROUBLE_HEALTH = 1;
    public static final int TROUBLE_ROLLBACK = 2;
    public static final int TROUBLE_DEAD = 3;

    /** Здоровье, которое клон передаст игроку: как сердечки в окне (вверх до целого), от 1 до MAX_HEALTH. */
    public float cloneHealth() {
        return Math.max(1, Math.min(MAX_HEALTH, (float) Math.ceil(health - EPS)));
    }

    /**
     * Сознание перешло в клон: камера пустеет, шаблон остаётся, UU не возвращается (клон ушёл целиком). С «растить
     * заново» рост сразу начинается снова, без него шаблон ждёт «Начать рост».
     */
    public void takeClone(String who) {
        stage = 0;
        progress = 0;
        paid = 0;
        takeStageValues();
        charging = false;
        health = 0;
        lifeUu = 0;
        healthFalling = false;
        starveShown = 0;
        rollbackShown = 0;
        dead = false;
        paused = !repeat;
        status = Status.IDLE; // следующий тик пересчитает
        sync();
        debug("clone taken: mind of " + who + " transferred, repeat " + repeat);
    }

    public void setOwner(EntityPlayer player) {
        ownerId = player.getUniqueID();
        ownerName = player.getName();
        markDirty();
        if (world != null && !world.isRemote) {
            world.notifyBlockUpdate(pos, world.getBlockState(pos), world.getBlockState(pos), 3); // имя владельца на клиент
        }
    }

    @Nullable
    public UUID getOwnerId() {
        return ownerId;
    }

    /** Текущий ник сборщика машины (по UUID, OwnerNames). */
    @Nullable
    public String getOwnerName() {
        return OwnerNames.display(ownerId, ownerName);
    }

    /** Окно открыто и действует: машина на месте, игрок рядом и вправе ею распоряжаться (mayControl). */
    public boolean isUsableByPlayer(EntityPlayer player) {
        return world.getTileEntity(pos) == this
                && player.getDistanceSq(pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5) <= 64
                && mayControl(player);
    }

    // --- защита (6г, Антон 09.11: «как личный сейф IC2») ---

    /**
     * В камере что-то есть: рост начат (стадия оплачена), клон растёт или готов, погибший клон ещё распадается.
     * Тогда машина личная для донора крови шаблона; пустая камера — машина общая, как любая машина IC2.
     * Работает и на клиенте (данные приходят с машиной): по ним клиент не ломает машину сам у себя.
     */
    public boolean isPrivate() {
        return !pattern.isEmpty() && (hasGrowth() || decay > 0);
    }

    /**
     * Может ли игрок открыть окно, нажимать кнопки, ломать машину и снимать её ключом: камера пуста, или он донор крови
     * шаблона (по UUID; кто собрал машину — неважно), или администратор сервера (может всё). «Поддельные игроки»
     * модов (автоматика) донором не бывают и права команд у них нет.
     */
    public boolean mayControl(EntityPlayer player) {
        return !isPrivate() || player.getUniqueID().equals(ItemBloodSample.getOwnerId(pattern)) || player.canUseCommand(2, "");
    }

    @Override
    public void readFromNBT(NBTTagCompound tag) {
        super.readFromNBT(tag);
        if (tag.hasKey("Inv")) {
            inventory.deserializeNBT(tag.getCompoundTag("Inv"));
        }
        applyUpgrades(); // сначала ёмкость, потом заряд, иначе заряд обрежется до базовой ёмкости
        sink.readFromNBT(tag);
        tank.readFromNBT(tag.getCompoundTag("Tank")); // в старых мирах тега нет: бак пустой
        stage = Math.max(0, Math.min(STAGES, tag.getInteger("Stage")));
        int[] savedCosts = tag.getIntArray("StageCosts");
        int[] savedTimes = tag.getIntArray("StageTimes");
        for (int i = 0; i < STAGES; i++) {
            // мир до 5в+ — нынешние числа
            costs[i] = savedCosts.length == STAGES ? Math.max(1, savedCosts[i]) : stageUu[i];
            times[i] = savedTimes.length == STAGES ? Math.max(1, savedTimes[i]) : stageTicks[i];
        }
        progress = stage < STAGES ? Math.max(0, Math.min(stageTotal(), tag.getDouble("Progress"))) : 0;
        paid = stage < STAGES ? Math.max(0, Math.min(1, tag.getDouble("Paid"))) : 0;
        refundAcc = Math.max(0, Math.min(1, tag.getDouble("RefundAcc")));
        // до 5н-8 распад был таймером «Decay» в 1200 тиков
        decay = tag.hasKey("BodyLeft") ? Math.max(0, Math.min(1, tag.getDouble("BodyLeft"))) : Math.max(0, Math.min(1200, tag.getInteger("Decay"))) / 1200.0;
        decayRate = tag.hasKey("DecayRate") ? Math.max(1e-7, tag.getDouble("DecayRate")) : decayRate(true);
        decayUu = decay > 0 ? Math.max(0, tag.getDouble("DecayUu")) : 0;
        // до части 2 разборка была только у погибшего целого тела; быстрая (старый «Decay») = деструктор
        decayFrom = decay <= 0 ? 0 : tag.hasKey("DecayFrom") ? Math.max(decay, Math.min(1, tag.getDouble("DecayFrom"))) : 1;
        bodyStage = decay <= 0 ? 0 : tag.hasKey("BodyStage") ? Math.max(0, Math.min(STAGES, tag.getInteger("BodyStage"))) : STAGES;
        bodyPart = decay > 0 ? Math.max(0, Math.min(1, tag.getDouble("BodyPart"))) : 0;
        destroy = decay > 0 && (tag.hasKey("Destroy") ? tag.getBoolean("Destroy") : decayRate > decayRate(false) * 2);
        destroyOn = decay > 0 && tag.getBoolean("DestroyOn");
        dropPattern = decay > 0 && tag.getBoolean("DropPattern");
        regrow = decay > 0 && tag.getBoolean("Regrow");
        charging = tag.getBoolean("Charging");
        // у готового клона без записи здоровья (мир до 4в) — полное здоровье
        health = stage >= STAGES ? (tag.hasKey("Health") ? Math.max(0, Math.min(MAX_HEALTH, tag.getDouble("Health"))) : MAX_HEALTH) : 0;
        lifeUu = Math.max(0, Math.min(1, tag.getDouble("LifeUu")));
        dead = tag.getBoolean("Dead");
        deathTold = tag.getBoolean("DeathTold");
        repeat = tag.getBoolean("Repeat");
        paused = tag.getBoolean("Paused");
        look = tag.hasKey("Look") ? tag.getInteger("Look") : -1;
        if (tag.hasKey("Deploy")) {
            deployStart = tag.getLong("Deploy"); // 5и: только в пакете клиенту, в мире этого тега нет
        }
        synced = true;
        pattern = tag.hasKey("Pattern") ? new ItemStack(tag.getCompoundTag("Pattern")) : ItemStack.EMPTY;
        if (tag.hasUniqueId("OwnerId")) {
            ownerId = tag.getUniqueId("OwnerId");
            ownerName = tag.getString("OwnerName");
        }
        if (world != null && world.isRemote) {
            // ники, обновлённые сервером по UUID: подсказка образца покажет их и тогда, когда владельца нет в сети
            OwnerNames.learn(ownerId, ownerName);
            if (!pattern.isEmpty()) {
                OwnerNames.learn(ItemBloodSample.getOwnerId(pattern), ItemBloodSample.getOwnerName(pattern));
            }
        }
    }

    // --- клиенту нужны владелец и заряд для окна ---

    @Override
    public NBTTagCompound getUpdateTag() {
        NBTTagCompound tag = writeToNBT(new NBTTagCompound());
        if (deployStart >= 0 && world != null && world.getTotalWorldTime() - deployStart < DEPLOY_SECONDS * 20) {
            tag.setLong("Deploy", deployStart); // 5и: идёт развёртывание — клиенты, увидевшие машину сейчас, тоже его покажут
        }
        return tag;
    }

    @Override
    public SPacketUpdateTileEntity getUpdatePacket() {
        return new SPacketUpdateTileEntity(pos, 0, getUpdateTag());
    }

    @Override
    public void onDataPacket(NetworkManager net, SPacketUpdateTileEntity pkt) {
        int old = look;
        readFromNBT(pkt.getNbtCompound());
        if (world != null && world.isRemote) {
            refreshDeployPhase(); // 5и: первый пакет только что собранной машины — развёртывание началось
        }
        if (old != look && world != null) {
            // облик сменился: перерисовать обе части (кольца, стекло), при смене «горит / погасло» пересчитать свет
            world.markBlockRangeForRenderUpdate(pos, pos.up());
            if (isLit(old) != isLit(look)) {
                world.checkLight(pos);
                world.checkLight(pos.up());
            }
        }
    }

    @Override
    public NBTTagCompound writeToNBT(NBTTagCompound tag) {
        super.writeToNBT(tag);
        sink.writeToNBT(tag);
        tag.setTag("Inv", inventory.serializeNBT());
        tag.setTag("Tank", tank.writeToNBT(new NBTTagCompound()));
        tag.setInteger("Stage", stage);
        tag.setDouble("Progress", progress);
        tag.setIntArray("StageCosts", costs.clone());
        tag.setIntArray("StageTimes", times.clone());
        tag.setDouble("Paid", paid);
        tag.setDouble("RefundAcc", refundAcc);
        tag.setDouble("BodyLeft", decay);
        tag.setDouble("DecayRate", decayRate);
        tag.setDouble("DecayUu", decayUu);
        tag.setDouble("DecayFrom", decayFrom);
        tag.setInteger("BodyStage", bodyStage);
        tag.setDouble("BodyPart", bodyPart);
        tag.setBoolean("Destroy", destroy);
        tag.setBoolean("DestroyOn", destroyOn);
        tag.setBoolean("DropPattern", dropPattern);
        tag.setBoolean("Regrow", regrow);
        tag.setBoolean("Charging", charging);
        tag.setDouble("Health", health);
        tag.setDouble("LifeUu", lifeUu);
        tag.setBoolean("Dead", dead);
        tag.setBoolean("DeathTold", deathTold);
        tag.setBoolean("Repeat", repeat);
        tag.setBoolean("Paused", paused);
        tag.setInteger("Look", look);
        if (!pattern.isEmpty()) {
            tag.setTag("Pattern", pattern.writeToNBT(new NBTTagCompound()));
        }
        if (ownerId != null) {
            tag.setUniqueId("OwnerId", ownerId);
            tag.setString("OwnerName", ownerName != null ? ownerName : "");
        }
        return tag;
    }
}
