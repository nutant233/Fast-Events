# Fast-Events

[中文](README.zh-CN.md) · Minecraft 1.21.1 · NeoForge 21.1.169 or later · Java 21

Fast-Events reduces the time NeoForge spends calling mods that listen for game events. With ten players online at 20 TPS, an event that fires once per player per tick goes out 200 times a second.

## Installation

Put the NeoForge 1.21.1 jar in the client or server `mods/` folder and restart. No configuration is required.

## Why frequent events benefit

Suppose eight mods listen for player ticks. NeoForge walks the list and calls each listener in order. Often those same eight listeners handle every tick from login to logout.

Fast-Events walks the list for the first 99 posts. If the list stays the same, on the 100th post it generates code that calls those eight listeners in order. Later posts reuse that code. Events that rarely fire never pay the cost of generating it.

When a mod adds or removes a listener, the next post uses the updated list. This works even if the mod saved a reference to `NeoForge.EVENT_BUS` earlier. If changes invalidate generated code three times in a minute, Fast-Events uses the loop for that event type until the game or server restarts.

## Performance

Each listener increments a counter. Times are in nanoseconds for one event reaching all eight listeners.

| Registration | Native NeoForge | FastEventBus | FastEventBus with call-site caching |
|---|---:|---:|---:|
| `addListener` | 19.79 | 11.02 | 7.49 |
| `@SubscribeEvent` | 35.69 | 18.59 | 12.01 |

The last two columns use the same mod. A regular post looks up the event type on the bus. When Fast-Events recognizes a direct call to `NeoForge.EVENT_BUS`, it can remember the result where the event was posted and skip that lookup next time. This happens automatically.

The [benchmark](tools/src/harness/Bench.java) ran on one thread with a Ryzen 7 5800H, Java 21 and NeoForge bus 8.0.5. Each case ran in three fresh JVMs. The table shows the median of their best times across six rounds after warmup. This excludes code generation. If a listener spends most of its time searching for nearby entities, for example, calling it faster may make little difference to frame rate.

## Compatibility

Fast-Events replaces only `NeoForge.EVENT_BUS`. Mods that depend on the internals of NeoForge’s original `EventBus` may be incompatible. Please include your game log, mod versions and steps to reproduce when [reporting a problem](https://github.com/nutant233/Fast-Events/issues).
