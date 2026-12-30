# Fast-Events

[English](README.md) · **Minecraft 1.19.2 · Forge 43.x · Java 17**

Fast-Events 减少 Forge 把事件交给各个模组时的开销。**同一种事件触发得越频繁，监听器越稳定，累计收益越明显。** 模组收到事件后执行的逻辑仍然照常运行。

把对应版本的 jar 放进客户端或服务端的 `mods/` 目录，重启即可，无需配置。

## 在游戏里能省多少时间？

以下数据来自 **Forge 1.20.1** 的本地测试，供理解事件数量与收益的关系。本分支的实际耗时会随 Forge 和 Java 版本变化。

以 8 个 `@SubscribeEvent` 方法为例，本地测试中，发布一次事件的耗时从 **73.83 纳秒降到 20.88 纳秒**。按同轮实测差值估算，每发布 1,000 次，大约能省 **0.05 毫秒**。

**同一种事件只要监听器没变，生成一次分发器就能一直复用。** 比如，1,000 个实体每刻触发同一种更新事件，它们共用一个分发器，下一刻还能接着用。模组通常在加载时注册监听器，游戏中很少增删，所以这部分准备工作对日常帧率和每刻耗时的影响通常很小。

下表估算的是分发器复用期间的收益。发布次数和监听器类型均为示例，实际整合包的 FPS 和每刻耗时还取决于模组逻辑、渲染等工作。

| 场景 | 假设的发布量 | 每次发布调用的监听器 | 预计节省 |
|---|---|---|---:|
| 服务端游戏刻开始和结束 | 每刻 2 次 | 1 个普通回调 | 约 7 纳秒/刻 |
| 大量实体同时更新 | 1,000 个实体，每刻各发布 1 次 | 8 个注解方法 | 约 0.050 毫秒/刻 |
| 自动化工厂集中完成加工 | 1,000 台机器，每台更新前后各 1 次，完成加工时另发 8 次 | 8 个注解方法 | 约 0.50 毫秒（该刻） |
| 客户端渲染实体 | 200 个可见实体，绘制前后各发布 1 次 | 8 个注解方法 | 约 0.020 毫秒/帧 |

**为什么有些刻的事件特别多？** 许多 tick 事件会在更新前后各触发一次。模组还可能在机器加工、物品传输等频繁执行的操作中发布自己的事件。这里只统计通过 Forge 全局事件总线发布的事件。

拿表中的工厂举例，平时 1,000 台机器每刻共发布 2,000 次，预计能省约 0.10 毫秒。假设它们恰好在同一刻完成加工，每台又因产出和传输物品多发布 8 次，这一刻就有 **10,000 次发布**，预计能省约 **0.50 毫秒**。这个数字只适用于集中完成加工的那一刻。

这次干净客户端的日志里，`ClientTickEvent` 和 `ServerTickEvent` 各有 1 个监听器。只看这两类事件，预计很难感受到差别。如果整合包里很多模组都监听实体更新，但大多数回调检查完条件就返回，分发成本占比会更高。

## 单次发布实测

每个数值都包含调用整组监听器的时间。测试里的监听器只做计数。耗时变化为负表示更快。

| 每次发布的监听器 | Forge | Fast-Events | 同轮耗时变化 |
|---|---:|---:|---:|
| 无监听器 | 2.35 ns | 3.31 ns | +42.0% |
| 1 个 `addListener` 回调 | 8.90 ns | 5.17 ns | -41.9% |
| 8 个 `addListener` 回调 | 22.21 ns | 9.60 ns | -56.0% |
| 8 个 `@SubscribeEvent` 方法 | 73.83 ns | 20.88 ns | -72.2% |
| 8 个泛型过滤器，全部命中 | 84.55 ns | 23.90 ns | -70.2% |
| 100 个 `addListener` 回调 | 183.39 ns | 66.07 ns | -63.5% |
| 16 种事件交替发布，每种 2 个回调 | 40.61 ns | 40.42 ns | +1.3% |

**无监听器时，每次多花约 1 纳秒。** 16 种事件混发时，同一份代码在两个 JVM 里对跑也出现过 5.2% 的差异，因此表中的 +1.3% 无法说明哪边更快。

<details>
<summary>首次生成与频繁增删监听器的测试数据</summary>

**首次生成。** 在 8 个普通回调的独立测试中，JVM 首次生成分发器的那次事件发布共耗时 49.55 毫秒。预热后，在新总线上触发生成的那次发布耗时 1.45 毫秒。后续发布直接复用生成结果。

**频繁增删。** 压力测试反复执行“注册一个监听器、发布 100 次、注销该监听器”。预热后，Fast-Events 已对该事件切回列表遍历。算上注册和注销，整个周期在 Forge 上耗时 1.47 微秒，在 Fast-Events 上耗时 1.85 微秒，相差 0.38 微秒。

</details>

## 如何确认已生效？

在 `logs/latest.log` 中搜索 `[FastEvents] Generated`。每条记录都会列出事件类名和监听器数量（`listeners`）。`active` 表示当前生效的分发器数量，`total` 表示本次启动以来生成的总数。

Fast-Events 只替换 Forge 的全局事件总线 `MinecraftForge.EVENT_BUS`。模组自行创建的总线保持原样。

1. 有监听器的事件前 99 次普通发布仍然遍历列表。第 100 次发布时，Fast-Events 按 Forge 的顺序为这组监听器生成专用分发器。
2. 后续发布复用分发器。Forge 的 `ListenerList` 负责优先级和继承关系。列表变动后，下次发布使用新列表并重新计数。
3. 同一事件类型的分发器在一分钟内失效三次后，该类型会一直使用循环分发，直到重启。

<details>
<summary>测试方法与复现命令</summary>

下面的复现命令适用于 `forge/1.20.1` 分支。本次测试使用 Java 17 和 Forge EventBus 6.2.33。两边的 `getListenerList()` 都直接读取静态字段。Forge 使用原生 `ListenerList`，Fast-Events 使用 `CachedListenerList`。表中展示动态分发结果，混发场景共用一个 Holder。

每组对照启动两个独立 JVM，每轮双方就绪后同时开始。预热 6 轮，计时 7 轮，每轮约 40 毫秒。全套 504 组配对计时窗口的重叠率中位数为 99.83%。两个进程仍会争用硬件资源。

每轮用耗时除以实际操作次数，再在同一轮内计算差值和百分比。各项分别取 7 轮中位数，再取 3 对 JVM 的中位数。因此，直接用表中两列耗时相减或相除可能得到不同结果。场景估算使用同轮差值，单回调的固定类型发布约省 3.35 纳秒，8 个注解方法的动态发布约省 49.91 纳秒。生成耗时单独测量。

在 Windows 上准备好本地 Gradle 依赖缓存后，运行 `./gradlew.bat benchmark`。追加 `-PbenchSuite=All` 可运行全部场景。[测试程序](tools/src/harness/Bench.java)和[运行脚本](tools/bench.ps1)会将原始数据保存到 `build/benchmarks/`。用 [ab.ps1](tools/ab.ps1) 可同时比较两个版本。

</details>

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

## 遇到兼容问题？

如果某个功能装上模组后失效，先移除 Fast-Events，用同一份存档重复操作。若能稳定复现，请在 [Issues](https://github.com/nutant233/Fast-Events/issues) 附上 Forge 和相关模组的版本、操作步骤及游戏日志。
