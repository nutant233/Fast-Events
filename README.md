# Fast-Events

[简体中文](README.zh-CN.md) · Minecraft 1.21.1 · NeoForge 21.1.169 or later · Java 21

Fast-Events reduces the time NeoForge spends calling mods that listen for game events. With ten players online at 20 TPS, an event that fires once per player per tick goes out 200 times a second.

## Installation

Put the NeoForge 1.21.1 jar in the client or server `mods/` folder and restart. No configuration is required.

## Why frequent events benefit

Suppose eight mods listen for player ticks. NeoForge walks the list and calls each listener in order. Often those same eight listeners handle every tick from login to logout.

Fast-Events walks the list for the first 99 posts. If the list stays the same, on the 100th post it generates code that calls those eight listeners in order. Later posts reuse that code. Events that rarely fire never pay the cost of generating it.

When a mod adds or removes a listener, the next post uses the updated list. This works even if the mod saved a reference to `NeoForge.EVENT_BUS` earlier. If changes invalidate generated code three times in a minute, Fast-Events uses the loop for that event type until the game or server restarts.

## How much time could a busy tick save?

Many tick events come in pairs, before and after an update. Mods may also post events when machines finish recipes or transfer items. With stable listeners, all machines reuse the dispatcher for each event type. Mods usually register listeners during loading and rarely change them during play.

Suppose 1,000 machines each post two events per tick on `NeoForge.EVENT_BUS`. If all finish a batch together and each posts eight extra events, the count rises from 2,000 to **10,000 posts in that tick**. With eight `@SubscribeEvent` methods per post and call-site caching, the benchmark below suggests savings of about **0.047 ms on a regular tick** and **0.24 ms on that busy tick**. These are estimates for dispatch alone.

### What does the generated code look like?

In a loop, the same `listener.invoke(event)` instruction calls a different listener on each iteration. Fast-Events uses ASM to give each callback its own instruction. With two callbacks, the core of the generated method looks like this.

```java
f0.accept(event);
f1.accept(event);
```

`f0` and `f1` are final fields. Each line keeps calling the same callback for the lifetime of the dispatcher, giving HotSpot a chance to inline each one independently.

<details>
<summary>Show the Java equivalent of Gen0</summary>

This example follows the bytecode dumped from version 26.12.2. Here, two listeners registered with `addListener` handle a non-cancellable event. The 0 and 1 in `Failure` identify the listener that threw the exception.

```java
public final class Gen0 implements Dispatcher {
    private final Consumer f0;
    private final Consumer f1;

    public Gen0(Object[] targets) {
        f0 = (Consumer) targets[0];
        f1 = (Consumer) targets[1];
    }

    @Override
    public void dispatch(Event event) {
        try {
            f0.accept(event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 0);
        }
        try {
            f1.accept(event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 1);
        }
    }
}
```

To inspect the classes generated in your own pack, add `-Dfastevents.dump=true` to the JVM arguments. Look for files such as `io.github.nutant.fastevents.Gen0.class` in the game’s working directory after a dispatcher is generated. [View the generator](src/main/java/io/github/nutant/fastevents/DispatchGen.java)

</details>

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
