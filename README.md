# Fast-Events

[简体中文](README.zh-CN.md) · **Minecraft 1.20.1 · Forge 47.x · Java 17**

Every tick, Forge calls mods that listen for game updates. One might check an equipped item, another might update a status effect. Even when both return immediately, Forge still spends time calling them.

Fast-Events cuts down on that overhead. Put the jar in `mods/` and restart the game or server. No configuration is required.

## Which events benefit?

Suppose eight mods listen for player ticks. As long as the list stays the same, Forge calls the same eight methods in the same order every tick.

Fast-Events replaces `MinecraftForge.EVENT_BUS` with `FastEventBus`. It walks the list for the first 99 ordinary posts, then generates code for those eight calls on the 100th. Later posts reuse the code. Rare events never pay the cost of generating it.

Mods still register and remove listeners through Forge as usual. Changes take effect on the next post. If changes invalidate generated code three times in a minute, that event type goes back to the loop until restart. Mods’ own buses are unaffected.

Search the game log for `[FastEvents] Generated` to see which events have a dispatcher. `listeners` counts listeners for that event, `active` counts dispatchers currently in use, and `total` counts all dispatchers generated since startup.

`FastEventBus` extends Forge’s `EventBus`. Each post reads the cached array from Forge’s `ListenerList`, which handles priority ordering and inherited listeners. When Forge returns a different array, Fast-Events discards the old dispatcher and starts counting posts again.

### What does the generated code look like?

In a loop, the same `listener.invoke(event)` instruction calls a different listener on each iteration. Fast-Events uses ASM to give each callback its own instruction. With two callbacks, the core of the generated method looks like this.

```java
t1.accept(event);
t2.accept(event);
```

`t1` and `t2` are final fields. Each line keeps calling the same callback for the lifetime of the dispatcher, giving HotSpot a chance to inline each one independently.

<details>
<summary>Show the Java equivalent of Gen0</summary>

Both listeners use `NORMAL` priority. Forge puts a priority marker in slot 0, so the first listener occupies slot 1. An ordinary post calls `t1` and `t2` directly. A custom invoker receives the original wrappers `f1` and `f2` and decides whether to invoke them.

```java
public final class Gen0 implements Dispatcher {
    private final IEventListener f0;
    private final IEventListener f1;
    private final Consumer t1;
    private final IEventListener f2;
    private final Consumer t2;

    public Gen0(Object[] targets) {
        f0 = (IEventListener) targets[0];
        f1 = (IEventListener) targets[1];
        t1 = (Consumer) targets[2];
        f2 = (IEventListener) targets[3];
        t2 = (Consumer) targets[4];
    }

    @Override
    public boolean dispatch(Event event) {
        try {
            f0.invoke(event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 0);
        }
        try {
            t1.accept(event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 1);
        }
        try {
            t2.accept(event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 2);
        }
        return event.isCanceled();
    }

    @Override
    public boolean dispatchAndCancelled(Event event, IEventBusInvokeDispatcher invoker) {
        try {
            invoker.invoke(f0, event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 0);
        }
        try {
            invoker.invoke(f1, event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 1);
        }
        try {
            invoker.invoke(f2, event);
        } catch (Throwable t) {
            throw new Dispatcher.Failure(t, 2);
        }
        return event.isCanceled();
    }
}
```

To inspect the classes generated in your own pack, add `-Dfastevents.dump=true` to the JVM arguments. Look for files such as `io.github.nutant.fastevents.Gen0.class` in the game’s working directory after a dispatcher is generated. [View the generator](src/main/java/io/github/nutant/fastevents/DispatchGen.java)

</details>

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
