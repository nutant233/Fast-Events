# Fast-Events

[English](README.md) · **Minecraft 1.16.5 · Forge 36.x · Java 8**

每个游戏刻，Forge 都要通知一批模组。有的模组要更新饰品效果，有的要检查玩家身上的状态。即使它们这次什么都不用做，Forge 也得挨个调用它们。

Fast-Events 想省的就是这部分时间。把对应版本的 jar 放进 `mods/`，重启游戏或服务端就行，无需配置。

如果日志里出现 `could not expose`，说明游戏加载不到 Fast-Events。可以改用启动器的 classpath 加载这个 jar。

## 哪些事件能受益？

假设八个模组都在监听玩家的 tick 事件。只要监听器没变，Forge 每次都按相同的顺序调用这八个方法。

Fast-Events 用 `FastEventBus` 替换 `MinecraftForge.EVENT_BUS`。前 99 次普通发布照常遍历列表。到第 100 次，它把这八次调用按顺序写成一段代码，以后直接执行。很少触发的事件就省下了生成代码的时间。

模组仍然用 Forge 原来的方式注册和移除监听器，下一次发布就会用新列表。如果同一种事件在一分钟内有三次生成的代码因列表变动而失效，便改回循环，直到重启。模组自己创建的总线不受影响。

在游戏日志里搜索 `[FastEvents] Generated`，就能看到哪些事件已生成分发器。`listeners` 是该事件的监听器数，`active` 是当前生效的分发器数，`total` 是本次启动以来生成的总数。

模组如果把 `MinecraftForge.EVENT_BUS` 强制转换成 Forge 的 `EventBus` 类，可能会报错。Fast-Events 实现的是 `IEventBus` 接口。

## 发一次事件要多久？

下表是把一次事件交给整组监听器的耗时，单位为纳秒，越小越快。测试里的监听器只做简单计数，方便看出分发本身的差别。

| 测试 | Forge | Fast-Events |
|---|---:|---:|
| 8 个 `addListener` 监听器 | 31.7 | 15.5 |
| 8 个 `@SubscribeEvent` 方法 | 90.2 | 17.3 |
| 128 个监听器 | 815.2 | 265.5 |
| 512 个监听器 | 2958.5 | 521.9 |

Ryzen 7 5800H，Java 8，Forge eventbus 4.0.0。[Java 8 测试](tools/src8/smoke/Smoke.java)独立运行三次，表中取中位数。这些数字无法直接换算成游戏帧率。

## 遇到兼容问题？

如果某个功能装上模组后失效，先移除 Fast-Events，用同一份存档重复操作。若能稳定复现，请在 [Issues](https://github.com/nutant233/Fast-Events/issues) 附上 Forge 和相关模组的版本、操作步骤及游戏日志。
