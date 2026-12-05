package dlx.matterrebirth.network;

import dlx.matterrebirth.MatterRebirth;
import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

import javax.annotation.Nullable;

/**
 * 6д-3, шаг 4б: сводка по клонам игрока и сведения о выбранном клоне для полноэкранной «Нейросвязи». Сервер (CloneWatch)
 * присылает раз в секунду, пока экран открыт (NeuroViewMessage). Клоны «нет связи» в сводку не входят: о них ничего не
 * известно.
 */
public class NeuroInfoMessage implements IMessage {

    /** Сводка: энергия и UU по всем видимым клонам игрока, ближе всех к готовности. */
    public static final class Summary {
        /** Растут сейчас: сколько, всего EU/t и по сколько каждый (−1 — у машин разное, ускорители). */
        public int growCount;
        public int growEu;
        public int growEach = -1;
        /** Готовые живые: сколько и всего EU/t. */
        public int lifeCount;
        public int lifeEu;
        public int lifeEach;
        /** Выращенное держится (пауза, стоит): сколько и всего EU/t. */
        public int holdCount;
        public int holdEu;
        public int holdEach;
        /** Жизнь готовых, mB UU в игровой день (всего). */
        public int lifeUuDay;
        /** Растущим ещё нужно UU до готовых, mB. */
        public int growUuNeed;
        /** Машин без UU сейчас (стадии нечем оплатить или готовый клон голодает). */
        public int noUu;
        /** Ближе всех к готовности (растёт, наибольший рост): машина и сколько секунд до готовности; bestDim null — нет. */
        public boolean best;
        public int bestDim;
        public int bestX;
        public int bestY;
        public int bestZ;
        public int bestSeconds;
    }

    /** Сведения о выбранном клоне и его репликаторе. */
    public static final class Details {
        public int dim;
        public int x;
        public int y;
        public int z;
        /** Здоровье, десятые доли единицы (0..200). */
        public int healthTenths;
        /** Секунд до гибели, если здоровье убывает; −1 — не убывает. */
        public int secondsToDeath;
        /** UU в баке на столько игровых дней (TileReplicator.getUuDays). */
        public int uuDays;
        /** Секунд до конца текущей стадии и до готового клона. */
        public int secondsStage;
        public int secondsReady;
        /** Сколько UU не хватает на стадию (Нужно UU) и сколько ещё нужно до готового, mB. */
        public int uuShort;
        public int uuToReady;
        public int tank;
        public int tankCapacity;
        /** Жизнь готового клона, mB UU в игровой день (баланс сервера). */
        public int lifeUuDay;
        /** Вход за последнюю секунду, расход сейчас (и на что: TileReplicator.EU_USE_*), запас и его ёмкость. */
        public int inputEu;
        public int useEu;
        public int useKind;
        public int stored;
        public int capacity;
        /** Шаг роста с ускорителями и удержание, EU/t (пояснение «почему стоит»). */
        public int growEu;
        public int holdEu;
        /** Пауза кнопкой (у Диапаузы: после зарядки снова пауза). */
        public boolean paused;
        public boolean anchor;
        public boolean anchorWorking;
        public int overclockers;
        /** Кто собрал машину и чья кровь в шаблоне. */
        public String builder = "";
        public String blood = "";
    }

    private Summary summary;
    @Nullable
    private Details details;

    public NeuroInfoMessage() {
    }

    public NeuroInfoMessage(Summary summary, @Nullable Details details) {
        this.summary = summary;
        this.details = details;
    }

    public Summary getSummary() {
        return summary;
    }

    @Nullable
    public Details getDetails() {
        return details;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        Summary s = summary;
        int[] si = {s.growCount, s.growEu, s.growEach, s.lifeCount, s.lifeEu, s.lifeEach, s.holdCount, s.holdEu,
                s.holdEach, s.lifeUuDay, s.growUuNeed, s.noUu, s.bestDim, s.bestX, s.bestY, s.bestZ, s.bestSeconds};
        for (int v : si) {
            buf.writeInt(v);
        }
        buf.writeBoolean(s.best);
        buf.writeBoolean(details != null);
        if (details != null) {
            Details d = details;
            int[] di = {d.dim, d.x, d.y, d.z, d.healthTenths, d.secondsToDeath, d.uuDays, d.secondsStage, d.secondsReady,
                    d.uuShort, d.uuToReady, d.tank, d.tankCapacity, d.lifeUuDay, d.inputEu, d.useEu, d.useKind, d.stored,
                    d.capacity, d.growEu, d.holdEu, d.overclockers};
            for (int v : di) {
                buf.writeInt(v);
            }
            buf.writeBoolean(d.paused);
            buf.writeBoolean(d.anchor);
            buf.writeBoolean(d.anchorWorking);
            ByteBufUtils.writeUTF8String(buf, d.builder);
            ByteBufUtils.writeUTF8String(buf, d.blood);
        }
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        Summary s = new Summary();
        s.growCount = buf.readInt();
        s.growEu = buf.readInt();
        s.growEach = buf.readInt();
        s.lifeCount = buf.readInt();
        s.lifeEu = buf.readInt();
        s.lifeEach = buf.readInt();
        s.holdCount = buf.readInt();
        s.holdEu = buf.readInt();
        s.holdEach = buf.readInt();
        s.lifeUuDay = buf.readInt();
        s.growUuNeed = buf.readInt();
        s.noUu = buf.readInt();
        s.bestDim = buf.readInt();
        s.bestX = buf.readInt();
        s.bestY = buf.readInt();
        s.bestZ = buf.readInt();
        s.bestSeconds = buf.readInt();
        s.best = buf.readBoolean();
        summary = s;
        if (buf.readBoolean()) {
            Details d = new Details();
            d.dim = buf.readInt();
            d.x = buf.readInt();
            d.y = buf.readInt();
            d.z = buf.readInt();
            d.healthTenths = buf.readInt();
            d.secondsToDeath = buf.readInt();
            d.uuDays = buf.readInt();
            d.secondsStage = buf.readInt();
            d.secondsReady = buf.readInt();
            d.uuShort = buf.readInt();
            d.uuToReady = buf.readInt();
            d.tank = buf.readInt();
            d.tankCapacity = buf.readInt();
            d.lifeUuDay = buf.readInt();
            d.inputEu = buf.readInt();
            d.useEu = buf.readInt();
            d.useKind = buf.readInt();
            d.stored = buf.readInt();
            d.capacity = buf.readInt();
            d.growEu = buf.readInt();
            d.holdEu = buf.readInt();
            d.overclockers = buf.readInt();
            d.paused = buf.readBoolean();
            d.anchor = buf.readBoolean();
            d.anchorWorking = buf.readBoolean();
            d.builder = ByteBufUtils.readUTF8String(buf);
            d.blood = ByteBufUtils.readUTF8String(buf);
            details = d;
        }
    }

    /** Клиент: сведения уходят экрану (в основном потоке игры, см. ProxyClient). */
    public static class Handler implements IMessageHandler<NeuroInfoMessage, IMessage> {
        @Override
        public IMessage onMessage(NeuroInfoMessage message, MessageContext ctx) {
            MatterRebirth.proxy.onNeuroInfo(message.getSummary(), message.getDetails());
            return null;
        }
    }
}
