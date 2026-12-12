# Fast-Events

English | [中文](README.zh-CN.md)

Fast-Events replaces `NeoForge.EVENT_BUS` with an independent `IEventBus` implementation for Minecraft 1.21.1. It caches event state at recognized posting sites and generates dispatch code for each event class's current listeners, reducing work on the posting path.

Requires Java 21 and NeoForge 21.1.169 or later. Built against NeoForge 21.1.234.

## Installation and use

Put the mod jar in `mods/`, or add it to the launcher's classpath. It works on both client and server. Existing mods keep using `NeoForge.EVENT_BUS` and the `IEventBus` API; no changes to event registration or posting code are needed.

## How it works

### Bus initialization and call-site caching

During class loading, Fast-Events changes the builder call that initializes `NeoForge.EVENT_BUS` to use `FastEventBus.build`. The replacement preserves the original builder configuration.

For `NeoForge.EVENT_BUS.post(new SomeEvent(...))`, a static `Holder` caches the event state directly. Dynamic sites cache one state, then a small array for up to four types. From the fifth type onward they use the bus map.

Ordinary `bus.post(event)` looks up the event class in a Map, then uses the same state and generated dispatcher.

### Listener dispatch

Each state holds a `volatile` reference to an immutable snapshot containing the listener array, phase arrays and dispatcher. Posting reads that reference into a local variable. If it is missing, the bus builds a new snapshot under the same lock used for registration changes; listener execution runs outside the lock. An in-flight post keeps its snapshot, including the listener array and index used for exception reporting.

On the 100th ordinary post with the same nonempty listener snapshot, the bus generates a dispatcher. Each listener gets a separate call site for the JIT to specialize. Consumer callbacks are invoked directly, with cancellation checks before each callback that requires one.

If three generated dispatchers for one event type are invalidated within 60 seconds, that type stays on the listener loop for the rest of the session. Generation logs show active and cumulative dispatcher counts for the bus.

### Registration and invalidation

Registration records link each target back to its event state, priority and listener. Unregistering a target uses those records to remove its listeners directly. Each priority uses an insertion-ordered collection backed by a JDK `LinkedHashMap`, with expected O(1) listener removal. The maps use ordinary `equals`/`hashCode` semantics. Repeated registrations of the same consumer retain separate wrappers.

Event states track their concrete parent/child dependencies. A listener change clears snapshots only for the affected state and its dependent descendants; batch unregistration visits each affected dependency once. Holders keep their stable state references. There is no global Holder scan or listener-array comparison on every post.

## Semantics and compatibility

The bus implements the `IEventBus` registration overloads and lifecycle methods, retaining priority and insertion order, supported event inheritance, cancellation and predicate filtering, shutdown/start behavior, and exception-handler reporting. Phase-specific posting retains its permission check and phase listener arrays, and currently dispatches through a loop.

Registration validates event classes and listener methods. Dispatch-time type checking is disabled, including when `checkTypesOnDispatch()` or `eventbus.checkTypesOnDispatch` is set.

Compatibility is through `IEventBus`; mods that cast `NeoForge.EVENT_BUS` to the concrete `EventBus` class or depend on its internals may need adaptation. The replacement applies to `NeoForge.EVENT_BUS`.

## Configuration

No configuration is required. Optional JVM properties:

| Property | Effect |
|---|---|
| `-Dfastevents.exclude=a.b,c.d` | Skip transformation for class names beginning with these package prefixes. |
| `-Dfastevents.dump=true` | Attempt to write generated dispatcher class files to the working directory for inspection. |

## Building

Use JDK 21:

```sh
./gradlew build
```

The jar is written to `build/libs/`. For offline checks, prepare the local dependency jars listed in `tools/check.sh`, including `net.neoforged:bus:8.0.5`, and run:

```sh
FE_DEPS=/path/to/dependency-jars sh tools/check.sh
```

Set `NEOFORGE_UNIVERSAL` to a local NeoForge universal jar to include the real initialization-bytecode check. On Windows, `tools/build.ps1` uses dependencies from the local Gradle cache and is also available through `gradlew.bat harness`.
