# Fast-Events

[简体中文](README.zh-CN.md) · **Minecraft 1.19.2 · Forge 43.x · Java 17**

Fast-Events reduces the time Forge spends calling event listeners. **The savings add up when the same event fires often and its listeners rarely change.** Each mod still does its usual work once it receives the event.

Put the matching jar in the client or server’s `mods/` directory and restart. No configuration is required.

## How much time could it save in game?

The measurements below come from **Forge 1.20.1** and illustrate how savings scale with post counts. Timings on this branch depend on its Forge and Java versions.

With eight `@SubscribeEvent` methods, one event post took **73.83 ns on Forge and 20.88 ns on Fast-Events** in a local benchmark. Using the savings measured in paired rounds, that works out to about **0.05 ms per 1,000 posts**.

**Fast-Events generates a dispatcher once per event type and reuses it as long as the listeners stay the same.** For example, if 1,000 entities fire the same update event every tick, they all share one dispatcher and keep using it on later ticks. Mods typically register listeners during loading and rarely add or remove them during play, so this setup usually has little effect on ongoing frame and tick times.

The estimates below cover posts that reuse a dispatcher. Event counts and listener types are examples. Actual frame and tick times also depend on rendering, mod logic and other work.

| Scenario | Assumed posts | Listeners per post | Estimated savings |
|---|---|---|---:|
| Start and end of a server tick | 2 per tick | 1 ordinary callback | 7 ns/tick |
| Many entities updating together | 1,000 entities, 1 post each per tick | 8 annotated methods | 0.050 ms/tick |
| Automated factory finishing a batch | 1,000 machines, 1 post before and 1 after each update, plus 8 per machine on completion | 8 annotated methods | 0.50 ms on that tick |
| Rendering entities on the client | 200 visible entities, 1 post before and 1 after rendering each | 8 annotated methods | 0.020 ms/frame |

**Why do some ticks have so many events?** Many tick events fire in pairs, once before an update and once after. Mods can also post their own events during frequent operations such as processing recipes and transferring items. These estimates count only events posted on Forge’s global event bus.

In the factory example, 1,000 machines normally post 2,000 events per tick, saving an estimated 0.10 ms. Suppose all the machines finish a batch on the same tick and each posts eight more events as it produces and transfers items. That brings the total to **10,000 posts** and the estimated savings to **0.50 ms** for that one busy tick.

In our clean client run, the log showed one listener each for `ClientTickEvent` and `ServerTickEvent`. Savings on those two events alone would be hard to notice. Dispatch can account for a larger share of the work in packs where many mods listen for entity updates and most callbacks return after a quick check.

## Measured time per post

Each time includes calls to the entire group of listeners. The benchmark listeners only increment a counter. Negative percentages mean faster dispatch.

| Listeners per post | Forge | Fast-Events | Paired change |
|---|---:|---:|---:|
| No listeners | 2.35 ns | 3.31 ns | +42.0% |
| 1 `addListener` callback | 8.90 ns | 5.17 ns | -41.9% |
| 8 `addListener` callbacks | 22.21 ns | 9.60 ns | -56.0% |
| 8 `@SubscribeEvent` methods | 73.83 ns | 20.88 ns | -72.2% |
| 8 matching generic filters | 84.55 ns | 23.90 ns | -70.2% |
| 100 `addListener` callbacks | 183.39 ns | 66.07 ns | -63.5% |
| 16 alternating event types, 2 callbacks each | 40.61 ns | 40.42 ns | +1.3% |

**An event with no listeners cost about 1 ns more per post.** With 16 alternating types, two copies of the same build differed by 5.2% in a control run. The +1.3% result is inconclusive.

<details>
<summary>Benchmarks for initial setup and frequent listener changes</summary>

**Initial setup.** In a separate benchmark with eight ordinary callbacks, the post that generated the JVM’s first dispatcher took 49.55 ms in total. After warmup, the post that triggered generation on a fresh bus took 1.45 ms. Later posts reuse the dispatcher.

**Frequent changes.** This stress test repeatedly registered one listener, posted 100 events and removed the listener. By the end of warmup, Fast-Events had switched back to looping over the listener list for this event type. Including registration and removal, the full cycle took 1.47 µs on Forge and 1.85 µs on Fast-Events, a difference of 0.38 µs.

</details>

## How do I check that it works?

Search `logs/latest.log` for `[FastEvents] Generated`. Each entry names the event class and its listener count (`listeners`). The `active` field counts dispatchers currently in use, and `total` counts all dispatchers generated since startup.

Fast-Events replaces Forge’s global `MinecraftForge.EVENT_BUS`. Mods keep their own event buses unchanged.

1. For an event with listeners, the first 99 ordinary posts walk the list. On the 100th post, Fast-Events generates a dispatcher that calls the listeners in Forge’s order.
2. Later posts reuse the dispatcher. Forge’s `ListenerList` handles priority and inheritance. When the list changes, the next post uses the new list and restarts the count.
3. If a dispatcher for the same event type is invalidated three times in one minute, that type uses the loop until restart.

<details>
<summary>Benchmark method and commands</summary>

Run the commands below on the `forge/1.20.1` branch. This run used Java 17 and Forge EventBus 6.2.33. Both sides read a static field in `getListenerList()`. Forge uses its native `ListenerList` and Fast-Events uses `CachedListenerList`. The table shows dynamic dispatch, with one shared holder for alternating event types.

Each comparison starts two independent JVMs. Both wait at the start of each round. Six warmup rounds precede seven measured rounds of about 40 ms each. Across 504 paired windows, median overlap was 99.83%. The processes still compete for hardware resources.

Each round divides elapsed time by the actual operation count, then computes the difference and percentage change within that pair. Each metric uses the median of seven rounds followed by the median across three JVM pairs. Subtracting or dividing the two displayed times can therefore give a different result. The estimates use paired savings of 3.35 ns for a fixed event type with one callback and 49.91 ns for dynamic dispatch to eight annotated methods. Generation is timed separately.

On Windows with the dependencies in the local Gradle cache, run `./gradlew.bat benchmark`. Add `-PbenchSuite=All` for the full suite. The [benchmark](tools/src/harness/Bench.java) and [runner](tools/bench.ps1) save raw samples in `build/benchmarks/`. Use [ab.ps1](tools/ab.ps1) to compare two builds concurrently.

</details>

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

## Reporting a problem

If a feature stops working, try the same steps in the same world with Fast-Events removed. If you can reproduce the difference, [open an issue](https://github.com/nutant233/Fast-Events/issues) with the Forge and mod versions, steps to reproduce, and the game log.
