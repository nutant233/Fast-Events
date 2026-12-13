# Fast-Events

[中文](README.zh-CN.md) · **Minecraft 1.20.1 · Forge 47.x · Java 17**

Every tick, Forge calls mods that listen for game updates. One might check an equipped item, another might update a status effect. Even when both return immediately, Forge still spends time calling them.

Fast-Events cuts down on that overhead. Put the jar in `mods/` and restart the game or server. No configuration is required.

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
| 8 `addListener` callbacks | 15.95 | 7.72 |
| 8 `@SubscribeEvent` methods | 45.81 | 11.86 |
| 8 listeners with generic filters | 49.56 | 15.76 |

Ryzen 7 5800H, Java 21, Forge eventbus 6.2.33. Each case in the [benchmark](tools/src/harness/Bench.java) ran in three fresh JVMs. Each JVM reported its best of six rounds after warmup. The table shows the median of those three results. These timings cannot predict the frame rate of a modpack.

## Reporting a problem

If a feature stops working, try the same steps in the same world with Fast-Events removed. If you can reproduce the difference, [open an issue](https://github.com/nutant233/Fast-Events/issues) with the Forge and mod versions, steps to reproduce, and the game log.
