# Matter Rebirth

<p align="center"><img src="docs/images/logo.png" width="128" alt="Matter Rebirth logo"></p>

> ### *Not today.*
> Even on Hardcore, death is not the end: you get a second chance. Or more than one.

**An unofficial addon for IndustrialCraft 2 Experimental (Minecraft 1.12.2).** Not affiliated with or endorsed by the IC2 team.

[Русская версия](README.ru.md)

Grow inactive clones of yourself from liquid UU-Matter. If you die wearing a **Neurosynchronizer** or a
**Quantum Neural Helmet**, your mind wakes up in a ready clone instead of the death screen.
On Hardcore this turns death into a rebirth; in normal survival it is an expensive but reliable insurance.

> **Work in progress.** The mod is not released yet and there is no download. Numbers and recipes may still change.

* Your blood, scanned by the IC2 Scanner, becomes a UU pattern of you
* The **Clone Replicator** prints a clone layer by layer: nerves, blood vessels, organs, skeleton, muscles and skin
* A ready clone has to be kept alive with UU-Matter and EU; it keeps its chunk loaded by itself
* Mind transfer across dimensions with an Interdimensional Anchor
* Alerts about your clones in the helmet, and the **Neural Link** panel with all your clones in the Quantum Neural Helmet

![Clone growth stages in the Clone Replicator: nerves, veins, organs, bones, muscle, ready clone](docs/images/growth_stages.png)

![Items: Vacuum Syringe, Blood Sample, Resonant Mixture, Resonant Crystal, Neurosynchronizer, Interdimensional Anchor, Replicator Construction Block](docs/images/items.png)

## How it works

1. **Vacuum Syringe.** Right-click to draw your own blood. The Blood Sample remembers whose blood it is.
2. **IC2 Scanner.** Scanning the sample turns it into a pattern that keeps its owner.
   **IC2 Pattern Storage** keeps it, a Crystal Memory moves it between storages as usual.
3. **Clone Replicator.** Place two Replicator Construction Blocks on top of each other and they assemble into the machine.
   It finds the blood patterns in the Pattern Storages next to its ports; pick yours with the arrows and press *Start growing*.
4. **Growth.** The clone grows in six stages from liquid UU-Matter and EU. Each stage takes its UU from the tank at the start.
5. **Upkeep.** A ready clone needs a little UU-Matter and EU to stay alive.
6. **Neurosynchronizer** or **Quantum Neural Helmet** on your head. Without one, the mind is not transferred and you die as usual.

## Clone Replicator

An HV machine (up to 2048 EU/t; transformer upgrades raise its tier), fed through its ports by IC2 cables and fluid pipes or by UU-Matter cells.

| Stage | UU-Matter | Time |
|---|---|---|
| Nerves | 400 mB | 4 min |
| Veins | 300 mB | 3 min |
| Organs | 300 mB | 3 min |
| Bones | 300 mB | 3 min |
| Muscle | 500 mB | 5 min |
| Skin | 200 mB | 2 min |
| **Clone** | **2000 mB** | **20 min (one in-game day)** |

* **Growth** uses 512 EU/t; overclockers speed it up as in IC2 machines.
  When growth stops (pause, no UU, low energy), the grown layers are held for 16 EU/t.
  Without any energy the clone rolls back, and the rolled-back layers return 1/4 of their UU to the tank.
* **Upkeep** of a ready clone: 24 mB of UU-Matter per in-game day and 32 EU/t. Pipes never take the last 10 days of UU from the tank.
  Without UU or energy the clone loses 1 health point per minute; at zero it dies, decays and returns 1/4 of its UU.
* **Grow again** switch: a new clone starts growing right after the previous one has taken your mind or has died.
* **Reserve slot** for an energy storage item (level 3 and up): it keeps the clone alive when the grid is down.
* **Upgrades:** IC2 overclockers, transformers, energy storage and ejector (pushes out empty cells).
* **Interdimensional Anchor** goes into its own slot and lets the clone catch your mind from other dimensions.
* **Protection:** from the start of growth until the chamber is empty, only the blood donor (and server operators) can open, control and break the machine.
* **Comparator:** 0 empty, 1–6 growth stage, 10–15 health of a ready clone, 9 dead.
* The replicator keeps its own chunk loaded, no chunk loader needed. The number of replicators per player can be limited in the config.

## Death and rebirth

When you die wearing a Neurosynchronizer or a Quantum Neural Helmet and have a ready clone of your blood:

* The mind moves to the nearest ready clone in your dimension. If there is none, to a clone in another dimension
  whose replicator has a powered Interdimensional Anchor (the Overworld first).
* You step out of the chamber with the clone's health and half a hunger bar. For a minute after waking up you are weak,
  slow and tired; with the Quantum Neural Helmet these effects are twice as short. A totem of undying still works first.
* Everything you carried stays where you died. Soulbound items stay with you (CoFH Core), Curse of Vanishing items are lost,
  and `keepInventory` works as usual.
* Experience: half with the Neurosynchronizer, all of it with the Quantum Neural Helmet.

## Neural link

* **Neurosynchronizer** — a neural headset worn instead of a helmet; can be combined with a leather cap and dyed.
* **Quantum Neural Helmet** — the IC2 Quantum Helmet crafted with a neural link. It keeps all its quantum properties.

Both bring short alerts when one of your clones is in trouble: it is losing health, its growth rolls back, it has died,
or the link to it is lost. The Quantum Neural Helmet also shows the **Neural Link** row in the helmet HUD with your clones
grouped by state. The helmet HUD (armor, Neural Link, item in hand) is drawn in one style for all helmets that have it;
this can be turned off in the config.

## Configuration

*Mods → Matter Rebirth → Config* in the main menu, or `config/matterrebirth.cfg`:

* **Balance:** UU-Matter and time per clone, growth, holding and upkeep EU/t, upkeep UU per day (server values, applied after re-entering the world)
* **General:** replicators per player, Soulbound enchantments, UU value of a blood pattern
* **Appearance:** helmet HUD place, alert position and duration, ring glow
* **Performance:** laser projectors, print effects, hologram, detail distance, unfolding animation, clone shadows with shaders

## Requirements

* Minecraft 1.12.2, Forge
* IndustrialCraft 2 Experimental 2.8.222-ex112 or newer
* MixinBooter (Cleanroom already has it)

Optional: JEI / HEI (recipes), CoFH Core (Soulbound), Hwyla (alerts keep clear of its tooltip).

## Building

```
gradlew build
```

Requires JDK 17+. The build compiles against the IC2 and HEI jars: copy them into `libs/`,
or create `local.properties` with the path to your modpack's mods folder:

```
mods_dir = C:/path/to/instance/mods
```

## License

MIT
