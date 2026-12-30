# Fast-Events

[English](README.md) · Minecraft 1.21.1 · NeoForge 21.1.169 及以上 · Java 21

Fast-Events 用来降低 NeoForge 的事件分发开销。拿玩家每 tick 触发一次的事件来说，服务器以 20 TPS 运行、同时有 10 人在线时，光这一种事件每秒就要发 200 次。

## 安装

把适用于 NeoForge 1.21.1 的 jar 放进客户端或服务端的 `mods/`，重启即可。无需配置。

## 为什么有些事件会更快？

假设八个模组都在监听玩家的 tick 事件。每次事件发生，NeoForge 都要按顺序调用这八个监听器。通常从玩家进服到离开，负责处理这个事件的还是那几个模组。

Fast-Events 利用的就是这一点。前 99 次照常遍历列表。如果监听器一直没变，第 100 次就按这份名单生成一段代码，依次调用这八个监听器。以后再发同一种事件，就可以复用这段代码。很少触发的事件也就不用付出生成代码的开销。

模组随时可以添加或移除监听器，下一次就按新列表执行。要是同一种事件在一分钟内有三次刚生成的代码又因列表变动而失效，Fast-Events 就不再给它生成代码，直到下次启动。

## 事件集中触发时能省多少时间？

许多 tick 事件在更新前后各触发一次。模组还可能在机器完成加工或传输物品时发布额外的事件。只要监听器没变，所有机器就能共用每种事件对应的分发器。模组通常在加载时注册监听器，游戏中很少增删。

假设 1,000 台机器每刻各通过 `NeoForge.EVENT_BUS` 发布两次事件。如果它们恰好在同一刻完成加工，每台多发 8 次，这一刻的发布量就从 2,000 次增至 **10,000 次**。按下表中每次调用 8 个 `@SubscribeEvent` 方法并启用调用点缓存的数据估算，平时每刻约省 **0.047 毫秒**，集中完成加工的那一刻约省 **0.24 毫秒**。这只计算事件分发节省的时间。

### 生成的代码长什么样？

普通循环里的 `listener.invoke(event)` 要轮流调用不同的监听器。Fast-Events 用 ASM 把循环展开。以两个回调为例，生成的代码里有两条独立的调用指令。

```java
f0.accept(event);
f1.accept(event);
```

`f0` 和 `f1` 都是 `final` 字段。只要这份分发器还在使用，每一行调用的都是同一个回调，HotSpot 就有机会把它分别内联到对应的位置。

<details>
<summary>展开查看 Gen0 的 Java 等价代码</summary>

这段 Java 代码根据 26.12.2 实际导出的 `Gen0` 字节码整理。这个例子里，两个监听器都通过 `addListener` 注册，事件不可取消。`Failure` 里的 0 和 1 是监听器在列表中的位置，方便出错时找到对应的回调。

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

想看自己整合包里生成的类，可以在启动器的 JVM 参数中加入 `-Dfastevents.dump=true`。分发器生成后，游戏工作目录里会出现 `io.github.nutant.fastevents.Gen0.class` 等文件。 [查看生成器源码](src/main/java/io/github/nutant/fastevents/DispatchGen.java)

</details>

## 性能测试

每次发出一个事件，让八个监听器各做一次计数。下表是完成这八次通知的总耗时，单位为纳秒。

| 监听方式 | NeoForge 原生 | FastEventBus | FastEventBus 加调用点缓存 |
|---|---:|---:|---:|
| `addListener` | 19.79 | 11.02 | 7.49 |
| `@SubscribeEvent` | 35.69 | 18.59 | 12.01 |

后两列用的是同一个模组。通常，事件总线要先根据事件类型查找监听器信息。如果代码直接调用 `NeoForge.EVENT_BUS.post`，Fast-Events 还可以在发出事件的地方记住查询结果，省去下次查找。这项优化会自动生效。

[测试程序](tools/src/harness/Bench.java)在 Ryzen 7 5800H、Java 21、NeoForge bus 8.0.5 上单线程运行。每项测三次，每次新开 JVM，预热后取六轮中的最快一轮，表中列出三次的中位数。测试不含首次生成代码的时间。实际游戏里，如果耗时主要在模组自己的逻辑上，比如搜索附近实体，帧率变化可能很小。

## 兼容性

Fast-Events 只替换 `NeoForge.EVENT_BUS`。直接依赖原版 `EventBus` 内部实现的模组可能不兼容。遇到问题时，请在 [Issues](https://github.com/nutant233/Fast-Events/issues) 附上日志、模组版本和复现步骤。
