# Fast-Events

[English](README.md) · **Minecraft 1.20.1 · Forge 47.x · Java 17**

每个游戏刻，Forge 都要通知一批模组。有的模组要更新饰品效果，有的要检查玩家身上的状态。即使它们这次什么都不用做，Forge 也得挨个调用它们。

Fast-Events 想省的就是这部分时间。把对应版本的 jar 放进 `mods/`，重启游戏或服务端就行，无需配置。

## 哪些事件能受益？

假设八个模组都在监听玩家的 tick 事件。只要监听器没变，Forge 每次都按相同的顺序调用这八个方法。

Fast-Events 用 `FastEventBus` 替换 `MinecraftForge.EVENT_BUS`。前 99 次普通发布照常遍历列表。到第 100 次，它把这八次调用按顺序写成一段代码，以后直接执行。很少触发的事件就省下了生成代码的时间。

模组仍然用 Forge 原来的方式注册和移除监听器，下一次发布就会用新列表。如果同一种事件在一分钟内有三次生成的代码因列表变动而失效，便改回循环，直到重启。模组自己创建的总线不受影响。

在游戏日志里搜索 `[FastEvents] Generated`，就能看到哪些事件已生成分发器。`listeners` 是该事件的监听器数，`active` 是当前生效的分发器数，`total` 是本次启动以来生成的总数。

`FastEventBus` 继承 Forge 的 `EventBus`。每次发布直接读取 Forge 的 `ListenerList` 缓存数组，优先级排序和父类监听器合并都由 Forge 负责。Forge 返回新数组时，Fast-Events 会丢弃旧分发器并重新统计发布次数。

### 生成的代码长什么样？

普通循环里的 `listener.invoke(event)` 要轮流调用不同的监听器。Fast-Events 用 ASM 把循环展开。以两个回调为例，生成的代码里有两条独立的调用指令。

```java
t1.accept(event);
t2.accept(event);
```

`t1` 和 `t2` 都是 `final` 字段。只要这份分发器还在使用，每一行调用的都是同一个回调，HotSpot 就有机会把它分别内联到对应的位置。

<details>
<summary>展开查看 Gen0 的 Java 等价代码</summary>

下面用两个 `NORMAL` 优先级的监听器举例。`f0` 是 Forge 的优先级标记，所以第一个监听器的下标从 1 开始。普通发布直接调用 `t1` 和 `t2`。如果模组传入了自定义 invoker，它拿到的还是原来的 `f1` 和 `f2`，可以自行决定是否调用它们。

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

想看自己整合包里生成的类，可以在启动器的 JVM 参数中加入 `-Dfastevents.dump=true`。分发器生成后，游戏工作目录里会出现 `io.github.nutant.fastevents.Gen0.class` 等文件。 [查看生成器源码](src/main/java/io/github/nutant/fastevents/DispatchGen.java)

</details>

## 发一次事件要多久？

下表是把一次事件交给整组监听器的耗时，单位为纳秒，越小越快。测试里的监听器只做简单计数，方便看出分发本身的差别。

| 测试 | Forge | Fast-Events |
|---|---:|---:|
| 8 个 `addListener` 监听器 | 15.95 | 7.72 |
| 8 个 `@SubscribeEvent` 方法 | 45.81 | 11.86 |
| 8 个带泛型过滤的监听器 | 49.56 | 15.76 |

Ryzen 7 5800H，Java 21，Forge eventbus 6.2.33。[测试程序](tools/src/harness/Bench.java)为每项测试单独启动 JVM。预热后计时六轮，取最快一轮。每项跑三次，表中取中位数。这些数字无法直接换算成游戏帧率。

## 遇到兼容问题？

如果某个功能装上模组后失效，先移除 Fast-Events，用同一份存档重复操作。若能稳定复现，请在 [Issues](https://github.com/nutant233/Fast-Events/issues) 附上 Forge 和相关模组的版本、操作步骤及游戏日志。
