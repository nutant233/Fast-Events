# Fast-Events

[English](README.md) | 中文

Fast-Events 为 Minecraft 1.21.1 提供独立的 `IEventBus` 实现，替换 `NeoForge.EVENT_BUS`。它在可识别的事件发布调用点缓存事件状态，并为每个事件类当前的监听器生成分发代码，减少发布路径上的工作。

需要 Java 21 和 NeoForge 21.1.169 或更高版本，使用 NeoForge 21.1.234 构建。

## 安装与使用

将模组 jar 放入 `mods/`，也可以加入启动器的 classpath。客户端和服务端均可使用。已有模组继续通过 `NeoForge.EVENT_BUS` 和 `IEventBus` API 注册、发布事件，无需修改调用代码。

## 实现原理

### 总线初始化与调用点缓存

Fast-Events 在类加载时，将初始化 `NeoForge.EVENT_BUS` 的 builder 调用改为 `FastEventBus.build`。替换保留原 builder 配置。

对于 `NeoForge.EVENT_BUS.post(new SomeEvent(...))`，调用点的静态 `Holder` 直接缓存事件状态，命中后无需判断事件类型或查 Map。动态调用点只有一种类型时直接缓存状态，两到四种类型使用小数组，从第五种类型开始复用总线的 Map。

普通 `bus.post(event)` 按事件类型查 Map，之后使用相同的状态和生成分发器。

### 监听器分发

每个状态通过一个 `volatile` 引用持有不可变快照，快照包含监听器数组、分阶段数组和分发器。发布时先将引用读入局部变量；快照为空时，在与注册变更共用的锁内构建，实际执行监听器则在锁外进行。已经开始的发布持有自己的快照，异常报告使用的监听器数组和索引也来自该快照。

同一份非空监听器快照在第 100 次普通发布时生成分发器。每个监听器都有独立的调用指令，便于 JIT 内联。分发器直接调用 Consumer，并在需要时于每次回调前检查取消状态。

同一事件类型的生成分发器在 60 秒内失效三次后，该类型在本次运行中固定使用循环分发。生成日志会显示总线当前生效和累计生成的分发器数量。

### 注册与缓存失效

注册记录保存了 target 到事件状态、优先级和监听器的反向关系，注销 target 时可直接找到并删除相应监听器。每个优先级使用基于 JDK `LinkedHashMap` 的有序集合，按插入顺序遍历，监听器删除的平均复杂度为 O(1)。映射使用普通的 `equals`/`hashCode` 语义。同一 consumer 多次注册仍会保留不同的包装器。

事件状态记录具体父子事件之间的依赖。监听器变更只清空相关状态及依赖它的子类状态的快照，批量注销时每个受影响依赖只处理一次。Holder 继续持有原来的稳定状态引用，无需全局扫描 Holder，也无需在每次发布时比较监听器数组。

## 语义与兼容性

总线实现了 `IEventBus` 的注册重载和生命周期方法，保留优先级及插入顺序、受支持的事件继承、取消与 predicate 过滤、停用和启动行为，以及异常处理器报告。分阶段发布保留权限检查和分阶段监听器数组，目前仍使用循环分发。

注册时校验事件类型和监听方法。发布时的类型校验处于关闭状态，包括设置了 `checkTypesOnDispatch()` 或 `eventbus.checkTypesOnDispatch` 的情况。

兼容性基于 `IEventBus` 接口；将 `NeoForge.EVENT_BUS` 强转为具体的 `EventBus` 类或依赖其内部实现的模组可能需要适配。替换范围为 `NeoForge.EVENT_BUS`。

## 配置

正常使用无需配置。以下 JVM 系统属性可选：

| 属性 | 作用 |
|---|---|
| `-Dfastevents.exclude=a.b,c.d` | 跳过类名以这些包名前缀开头的类。 |
| `-Dfastevents.dump=true` | 尝试将生成的分发器 class 文件写到工作目录，供检查使用。 |

## 构建

使用 JDK 21：

```sh
./gradlew build
```

产物位于 `build/libs/`。准备好 `tools/check.sh` 中列出的本地依赖 jar（包括 `net.neoforged:bus:8.0.5`）后，运行离线检查：

```sh
FE_DEPS=/path/to/dependency-jars sh tools/check.sh
```

设置 `NEOFORGE_UNIVERSAL` 指向本地 NeoForge universal jar，可一并检查真实的初始化字节码。Windows 下的 `tools/build.ps1` 使用本地 Gradle 缓存中的依赖，也可通过 `gradlew.bat harness` 调用。
