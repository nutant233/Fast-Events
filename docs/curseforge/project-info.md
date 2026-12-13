# Fast-Events · CurseForge

Minecraft 1.21.1 · NeoForge 21.1.169+ · Java 21

[English description](description.html) · [中文介绍](description.zh-CN.html) · [Icon](icon-400.png) · [Source](https://github.com/nutant233/Fast-Events) · [Issues](https://github.com/nutant233/Fast-Events/issues)

## Summary

Fast-Events reduces the time NeoForge spends calling mods that listen for frequent game events, such as player ticks.

Fast-Events 减少了 NeoForge 通知各个模组处理游戏事件的开销，尤其适合玩家 tick 这类频繁触发的事件。

## Release archive

The following notes and [chart](bench.png) belong to the earlier 26.10.1 release. See the [README](../../README.md) for current measurements.

## Changelog — 1.20-26.10.1 (Forge 1.20.1)

```markdown
First CurseForge release.

* Every `post` call site on `MinecraftForge.EVENT_BUS` now dispatches through a generated class: one field and one call
  instruction per listener, so the JIT inlines straight into the listener body instead of going through the
  megamorphic `listeners[i].invoke(event)` loop.
* Event objects are no longer constructed when the event class has no listeners.
* Priority markers are inlined; the `isCanceled()` check is dropped for non-cancelable events.
* `addListener` / `addGenericListener` / `unregister` call sites are rewritten for cache invalidation only —
  registration semantics are unchanged.
* A call site that posts several event classes keeps one cache entry per class.
* Verified with the bundled harness against eventbus 6.0.5 and 6.2.33: listener order, cancellation, generic filters,
  late registration and 1024-listener arrays.
* Measured (8 listeners, Java 21): `@SubscribeEvent` 49.6 → 9.3 ns, `addListener(this::x)` 46.4 → 8.2 ns,
  consumer listeners 15.7 → 5.8 ns, generic listeners 52.2 → 12.4 ns per post.
```

## Changelog — 1.21-26.10.1 (NeoForge 1.21.1)

```markdown
First CurseForge release, ported to NeoForge 21.1 and `net.neoforged:bus` 8.0.5.

* Every `post` call site on `NeoForge.EVENT_BUS` now dispatches through a generated class: one field and one call
  instruction per listener, so the JIT inlines straight into the listener body instead of going through the
  megamorphic `listeners[i].invoke(event)` loop.
* Event objects are no longer constructed when the event class has no listeners.
* Cancellation and wrapper unwrapping are handled by the 8.x bus already, so the generated class stays minimal; the
  cache is keyed by bus identity and event class, so a call site that posts several classes keeps one entry per class.
* `addListener` / `register` / `unregister` call sites are rewritten for cache invalidation only — registration
  semantics are unchanged.
* Verified with the bundled harness against `net.neoforged:bus` 8.0.5: listener order, cancellation, generic filters,
  late registration and 1024-listener arrays.
* Measured (8 listeners, Java 21): `@SubscribeEvent` 31.2 → 8.8 ns, consumer listeners 19.0 → 8.8 ns per post.
```

## Changelog — 1.19-26.10.1 (Forge 1.19.2)

```markdown
First CurseForge release for Minecraft 1.19.2 / Forge 43.x (`net.minecraftforge:eventbus` 6.0.3).

* Every `post` call site on `MinecraftForge.EVENT_BUS` now dispatches through a generated class: one field and one call
  instruction per listener, so the JIT inlines straight into the listener body instead of going through the
  megamorphic `listeners[i].invoke(event)` loop.
* Event objects are no longer constructed when the event class has no listeners.
* Priority markers are inlined; the `isCanceled()` check is dropped for non-cancelable events.
* `addListener` / `addGenericListener` / `unregister` call sites are rewritten for cache invalidation only.
* Verified with the bundled harness against eventbus 6.0.3 and 6.0.5: listener order, cancellation, generic filters,
  late registration and wide listener arrays.
* Measured (8 listeners, Java 21): `@SubscribeEvent` 50.5 → 9.5 ns, `addListener(this::x)` 52.4 → 7.9 ns,
  consumer listeners 20.6 → 5.9 ns, generic listeners 49.7 → 13.8 ns per post.
```

## Changelog — 1.18-26.10.1 (Forge 1.18.2)

```markdown
First CurseForge release for Minecraft 1.18.2 / Forge 40.x (`net.minecraftforge:eventbus` 5.0.3).

* Every `post` call site on `MinecraftForge.EVENT_BUS` now dispatches through a generated class: one field and one call
  instruction per listener, so the JIT inlines straight into the listener body instead of going through the
  megamorphic `listeners[i].invoke(event)` loop.
* Event objects are no longer constructed when the event class has no listeners.
* Priority markers are inlined; the `isCanceled()` check is dropped for non-cancelable events.
* `addListener` / `addGenericListener` / `unregister` call sites are rewritten for cache invalidation only.
* Verified with the bundled harness against eventbus 5.0.3: listener order, cancellation, generic filters, late
  registration and wide listener arrays.
* Measured (8 listeners, Java 21): `@SubscribeEvent` 52.2 → 9.3 ns, `addListener(this::x)` 51.2 → 7.8 ns,
  consumer listeners 20.2 → 6.1 ns, generic listeners 49.1 → 12.7 ns per post.
```

## Changelog — 1.16-26.10.1 (Forge 1.16.5)

```markdown
First CurseForge release for Minecraft 1.16.5 / Forge 36.x (`net.minecraftforge:eventbus` 4.0.0).

* Every `post` call site on `MinecraftForge.EVENT_BUS` now dispatches through a generated class: one field and one call
  instruction per listener, so the JIT inlines straight into the listener body instead of going through the
  megamorphic `listeners[i].invoke(event)` loop.
* Event objects are no longer constructed when the event class has no listeners.
* Priority markers are inlined; the `isCanceled()` check is dropped for non-cancelable events.
* `addListener` / `addGenericListener` / `unregister` call sites are rewritten for cache invalidation only.
* Compiled to Java 8 bytecode, because that is the runtime 1.16.5 uses; verified on a real Java 8 JVM as well as with
  the bundled harness against eventbus 4.0.0 (listener order, cancellation, late registration, private buses).
* Measured (8 listeners, Java 8): `@SubscribeEvent` 92.5 → 15.4 ns, consumer listeners 34.7 → 12.5 ns,
  128 listeners 794 → 201 ns, 512 listeners 3465 → 493 ns per post.
```
