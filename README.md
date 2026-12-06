# Matter Rebirth

<p align="center"><img src="docs/images/logo.gif" width="160" alt="Matter Rebirth logo"></p>

> ### *Not today.*
> Even on Hardcore, death is not the end: you get a second chance. Or more than one.

**An unofficial addon for IndustrialCraft 2 Experimental (Minecraft 1.12.2).** Not affiliated with or endorsed by the IC2 team.

[Русская версия](README.ru.md)

Draw a drop of your own blood, turn it into a UU-Matter pattern and let the **Clone Replicator** print a body
that is you in every detail. It waits behind the glass, asleep. The day the lava wins or the creeper is faster,
you open your eyes inside it, a little dizzy, and step out to take your things back.

<p align="center"><img src="docs/images/growth.gif" width="300" alt="The Clone Replicator unfolds and prints a clone: nerves, veins, organs, bones, muscle and skin"></p>

* **A body grown layer by layer.** Laser projectors trace the clone from the brain outwards: nerves, blood vessels,
  a beating heart, organs, bones, muscle and finally your own skin.
* **A second chance has a price.** A clone costs a serious amount of UU-Matter and has to be kept alive,
  so every rebirth is earned by your IC2 base.
* **Rebirth anywhere.** With an Interdimensional Anchor your clone catches your mind even from another dimension.
* **Always connected.** The neural headset warns you when a clone is in danger, and the Quantum Neural Helmet
  shows all your clones right in the helmet HUD.
* **Made for Hardcore.** Death is cancelled, so your Hardcore world goes on.

![Items: Vacuum Syringe, Blood Sample, Resonant Mixture, Resonant Crystal, Neurosynchronizer, Quantum Neural Helmet, Interdimensional Anchor](docs/images/items.gif)

> **Work in progress.** The mod is not released yet and there is no download.

## Documentation

Everything about the machine, rebirth and settings is in the **[Wiki](https://github.com/DLAnton/MatterRebirth/wiki)**:

* [Clone Replicator](https://github.com/DLAnton/MatterRebirth/wiki/Clone-Replicator): getting started, growth stages, upkeep, slots and protection
* [Death and rebirth](https://github.com/DLAnton/MatterRebirth/wiki/Death-and-Rebirth): what happens when you die
* [Neural Link](https://github.com/DLAnton/MatterRebirth/wiki/Neural-Link): headset and helmet, alerts, the helmet HUD and the full-screen Neural Link
* [Advancements](https://github.com/DLAnton/MatterRebirth/wiki/Advancements): a tab of its own, 12 advancements
* [Configuration](https://github.com/DLAnton/MatterRebirth/wiki/Configuration): every config option
* [Compatibility](https://github.com/DLAnton/MatterRebirth/wiki/Compatibility): required and optional mods

## Requirements

IndustrialCraft 2 Experimental 2.8.222-ex112 or newer on Forge 1.12.2 with MixinBooter (Cleanroom already has it).
**Tested on Cleanroom** 0.6.13, also together with Actinium.
Works with JEI / HEI, CoFH Core (Soulbound items) and Hwyla. The full list is on the [Compatibility](https://github.com/DLAnton/MatterRebirth/wiki/Compatibility) page.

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

The code of this addon is released under the [MIT License](LICENSE). All textures are original; the machine GUI and some
effects use IC2 and Minecraft textures from the game at run time, they are not included in this project.
IndustrialCraft 2 is made by the IC2 team and is not included in this project.
