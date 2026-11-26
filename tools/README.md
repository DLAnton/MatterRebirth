# Генераторы графики Matter Rebirth

Вся графика мода своя и рисуется этими скриптами (Python 3 + Pillow). Без аргумента скрипт пишет прямо в
`src/main/resources/assets/matterrebirth`, с аргументом `OUT_DIR` — в указанную папку (для сверки).
Каждый файл мода ниже сверен попиксельно с выводом своего скрипта (21.11.2026; клон со стадией «Органы» и экранчик с шестью делениями — тоже 21.11).

| Скрипт | Что рисует в моде |
|---|---|
| `gen_textures.py` | предметы (шприц, образец крови, смесь, кристалл, якорь), пустой слой брони синхронизатора |
| `gen_gui_texture.py` | окно машины `gui/replicator.png` (аргумент — файл, а не папка) |
| `replicator/build_replicator.py` | репликатор: корпус 32x32 (`gen_ic2.py`), интерьер капсулы, пол и излучатель 64x64 во всех состояниях колец (`gen_capsule2.py` на основе `gen_capsule.py`), стекло камеры (`gen_textures5a.py`), конструкционный блок `replicator_casing` (порт с погашенными контактами), паз и гнездо проекторов `replicator_rail`, `replicator_socket` |
| `replicator/gen_models.py` | пазы-рейки и гнёзда лазерных проекторов в моделях `replicator_lower/upper.json` (перестраивает стойки и заднюю стенку, только видимые грани) |
| `clone/gen_layers11.py` | мышцы клона `entity/clone_muscle.png`; пишет и прежние сосуды, нервы и объём v11, поэтому после него запускать `gen_clone14.py` |
| `clone/gen_clone14.py` | клон со стадией «Органы»: сосуды и нервы на оболочках, объём `models/entity/clone_inner.json` (сосуды и нервы одной сетью без обрывков, у шеи внутри головы; они же без граней, закрытых органами, — `vesselsOut`, `nervesOut`; органы `organs`) и палитры `clone_inner_palette.png`, `clone_organs_palette.png`, мозг и сердце коробками (`clone_brain.png`, `clone_heart.png`, `clone_brain_boxes.json`, `clone_heart_boxes.json`); части `gen_layers12.py`, `brain12.py`, `heart12.py`, `brainbox12.py`, `heartbox12.py`, `organvol14.py`, проверка связности `check12.py`, `checkv12.py`; `check_planes14.py` — нет ли граней на одной плоскости (мерцание) у костей, оболочек, мозга и объёма |
| `clone/gen_cut.py` | плитка светящегося среза `entity/clone_cut.png` (с `OUT_DIR` — ещё лист вариантов, ему нужен ванильный `skeleton.png` в `MC_SKELETON`) |
| `neuro/gen_core_atlas.py` | ядро панели «Нейросвязь» `gui/core_states.png` и тревога ядра `gui/core_alarm.png` (`gen_core.py`, `gen_core_states.py`) |
| `neuro/gen_logo.py` | логотип мода `logo.png` (ядро 128x128, его оживляет `client/ModListLogo`) и превью для CurseForge `out/logo_curseforge.gif`; полоса кадров предмета `items/resonant_crystal.png` + `.mcmeta` — из `gen_core.py` (папка `out`) |
| `neuro/gen_mixture.py` | резонирующая смесь `items/resonant_mixture.png` в языке ядра с мерцающими искрами + `.mcmeta` (вариант F, Антон 22.11) |
| `sync/gen_sync_icons.py` | значки нейросинхронизатора (обычный и накладка кожаного шлема) |
| `sync/gen_sync_boxes.py` | синхронизатор на голове `models/armor/neuro_synchronizer.boxes` (`worn_concept.py`, `sync_fit.py`) |

Вспомогательные модули: `replicator/gen_hollow.py` (геометрия и палитра машины этапа 5а), `replicator/gen_surfaces.py`,
`clone/gen5b2.py` (слои клона v9, на них опирается срез).

`replicator/src32/` — исходные 32x32 текстуры экранчика и колец пола и излучателя этапа 5а (вывод
`gen_textures5a.py`): из них `build_replicator.py` берёт рисунок колец и экранчика. `gen_textures5a.py` запускать
только с `OUT_DIR`: он рисует и прежний корпус 32x32, который в мод больше не идёт.
