# Fast-Events

[中文](README.zh-CN.md) · **Minecraft 1.16.5 · Forge 36.x · Java 8**

Every tick, Forge calls mods that listen for game updates. One might check an equipped item, another might update a status effect. Even when both return immediately, Forge still spends time calling them.

Fast-Events cuts down on that overhead. Put the jar in `mods/` and restart the game or server. No configuration is required.

If the log says `could not expose`, the game cannot see Fast-Events. Add the jar to the launcher’s classpath instead.

## Which events benefit?

Suppose eight mods listen for player ticks. As long as the list stays the same, Forge calls the same eight methods in the same order every tick.

Fast-Events replaces `MinecraftForge.EVENT_BUS` with `FastEventBus`. It walks the list for the first 99 ordinary posts, then generates code for those eight calls on the 100th. Later posts reuse the code. Rare events never pay the cost of generating it.

Mods still register and remove listeners through Forge as usual. Changes take effect on the next post. If changes invalidate generated code three times in a minute, that event type goes back to the loop until restart. Mods’ own buses are unaffected.

Search the game log for `[FastEvents] Generated` to see which events have a dispatcher. `listeners` counts listeners for that event, `active` counts dispatchers currently in use, and `total` counts all dispatchers generated since startup.

Fast-Events implements `IEventBus` directly. Mods that cast `MinecraftForge.EVENT_BUS` to Forge’s concrete `EventBus` class may fail.

## Time per event

Each number covers one post to the entire group of listeners, in nanoseconds. Lower is faster. The listeners do little more than increment a counter so the cost of dispatch is easier to see.

| Test | Forge | Fast-Events |
|---|---:|---:|
| 8 `addListener` callbacks | 31.7 | 15.5 |
| 8 `@SubscribeEvent` methods | 90.2 | 17.3 |
| 128 listeners | 815.2 | 265.5 |
| 512 listeners | 2958.5 | 521.9 |

Ryzen 7 5800H, Java 8, Forge eventbus 4.0.0. The [Java 8 benchmark](tools/src8/smoke/Smoke.java) ran three times in separate JVMs. The table shows the median. These timings cannot predict the frame rate of a modpack.

## Reporting a problem

If a feature stops working, try the same steps in the same world with Fast-Events removed. If you can reproduce the difference, [open an issue](https://github.com/nutant233/Fast-Events/issues) with the Forge and mod versions, steps to reproduce, and the game log.
