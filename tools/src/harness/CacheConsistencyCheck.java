package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class CacheConsistencyCheck {
    public static class TestEvent extends Event {}
    public static class Child extends TestEvent {}
    public static class Other extends Event {}
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void checkWindow() throws Exception {
        FastEventBus bus = new FastEventBus(BusBuilder.builder());
        Consumer<TestEvent> listener = e -> {};
        FastEventBus.EventState state = bus.state(TestEvent.class);
        for (int round = 0; round < 4; round++) {
            bus.addListener(EventPriority.NORMAL, false, TestEvent.class, listener);
            for (int n = 0; n < 100; n++) bus.post(new TestEvent());
            check(state.snapshot.mode == FastEventBus.Snapshot.GENERATED, "expired invalidation must leave generation enabled");
            if (round == 2) {
                // Age only the first invalidation. The next three still share a rolling window.
                var older = FastEventBus.EventState.class.getDeclaredField("older");
                older.setAccessible(true);
                older.setLong(state, System.nanoTime() - 61_000_000_000L);
            }
            bus.unregister(listener);
        }
        bus.addListener(EventPriority.NORMAL, false, TestEvent.class, listener);
        bus.post(new TestEvent());
        check(state.snapshot.mode == FastEventBus.Snapshot.LOOP, "three recent invalidations still disable generation");
    }

    private static void checkInFlightMutation() {
        FastEventBus bus = new FastEventBus(BusBuilder.builder());
        AtomicInteger calls = new AtomicInteger();
        Consumer<TestEvent> second = e -> calls.incrementAndGet();
        bus.addListener(EventPriority.HIGH, false, TestEvent.class, e -> {
            if (calls.get() == 99) bus.unregister(second);
        });
        bus.addListener(EventPriority.LOW, false, TestEvent.class, second);
        for (int n = 0; n < 101; n++) bus.post(new TestEvent());
        check(calls.get() == 100 && bus.activeDispatchers == 0, "in-flight post keeps old listeners until next post");
    }

    public interface Marker {}
    public static class Base extends Event implements Marker {
        final StringBuilder trace = new StringBuilder();
        int reads;
        @Override public boolean isCanceled() { reads++; return false; }
        @Override public net.minecraftforge.eventbus.ListenerList getListenerList() {
            throw new AssertionError("must not depend on native listener storage");
        }
    }
    public static class Derived extends Base {}
    public static class Subscribers {
        @SubscribeEvent public static void base(Base e) { e.trace.append('B'); }
        @SubscribeEvent public static void derived(Derived e) { e.trace.append('D'); }
    }

    private static void checkIndependentBus() {
        check(FastEventBus.class.getSuperclass() == Object.class, "independent implementation");
        FastEventBus bus = (FastEventBus) FastEventBus.build(BusBuilder.builder().markerType(Marker.class).startShutdown());
        FastDispatch.Holder holder = FastDispatch.holder();
        bus.register(Subscribers.class);
        bus.register(Subscribers.class);
        bus.addListener(EventPriority.NORMAL, false, Derived.class, e -> e.trace.append('C'));
        Derived event = new Derived();
        FastDispatch.postFixed(event, holder);
        check(event.trace.length() == 0 && FastEventBus.shutdown, "initial shutdown");
        bus.start();
        if (FastEventBus.CHECK_TYPES) {
            try {
                FastDispatch.post(new Other(), FastDispatch.holder());
                throw new AssertionError("expected marker check on rewritten site");
            } catch (IllegalArgumentException expected) { }
        }
        for (int n = 0; n < 101; n++) {
            event = new Derived();
            FastDispatch.postFixed(event, holder);
            check(event.trace.toString().equals("DCB"), "child first, registration order and duplicate suppression");
            check(event.reads == 1, "known noncancelable event needs only the return read");
        }
        check(bus.activeDispatchers() == 1, "independent generation");
        bus.unregister(Subscribers.class);
        check(bus.activeDispatchers() == 0, "overlapping parent/child records invalidate once");
        event = new Derived();
        FastDispatch.postWrappedFixed(event, IEventListener::invoke, holder);
        check(event.trace.toString().equals("C"), "all subscriber entries removed");
        bus.shutdown();
        FastDispatch.postWrappedFixed(event, IEventListener::invoke, holder);
        check(event.trace.toString().equals("C") && FastEventBus.shutdown, "wrapped shutdown");
    }

    public static void main(String[] args) throws Exception {
        checkIndependentBus();
        FastEventBus raceBus = (FastEventBus) FastEventBus.build(BusBuilder.builder());
        FastDispatch.Holder dynamic = FastDispatch.holder(), fixed = FastDispatch.holder();
        FastDispatch.postFixed(new Child(), fixed);
        FastEventBus.EventState child = raceBus.state(Child.class);
        check(child.snapshot.mode == FastEventBus.Snapshot.EMPTY, "empty initial state");
        AtomicInteger hits = new AtomicInteger();
        Consumer<TestEvent> parent = e -> hits.incrementAndGet();
        raceBus.addListener(EventPriority.NORMAL, false, TestEvent.class, parent);
        check(child.snapshot == null && fixed.fixed(new Child()) == child, "inherited invalidation, stable holder");
        for (int i = 0; i < 99; i++) FastDispatch.post(new Child(), dynamic);
        check(hits.get() == 99 && child.snapshot.mode == FastEventBus.Snapshot.WARMUP, "99 posts warm up");
        raceBus.post(new Child());
        check(hits.get() == 100 && child.snapshot.mode == FastEventBus.Snapshot.GENERATED, "100th post generates");
        FastEventBus.Snapshot original = child.snapshot;
        Consumer<Other> other = e -> {};
        raceBus.addListener(EventPriority.NORMAL, false, Other.class, other);
        raceBus.unregister(other);
        raceBus.unregister(new Object());
        check(child.snapshot == original, "unrelated and no-op mutations retain generated snapshot");
        for (int i = 0; i < 3; i++) {
            raceBus.unregister(parent);
            check(child.snapshot == null && raceBus.activeDispatchers == 0, "generated child invalidated");
            FastDispatch.postFixed(new Child(), fixed);
            raceBus.addListener(EventPriority.NORMAL, false, TestEvent.class, parent);
            for (int n = 0; n < 101; n++) FastDispatch.postFixed(new Child(), fixed);
            check(child.snapshot.mode == (i == 2 ? FastEventBus.Snapshot.LOOP : FastEventBus.Snapshot.GENERATED),
                    "only generated invalidations count toward the 60s limit");
        }
        check(raceBus.generatedDispatchers == 3 && hits.get() == 403, "permanent loop after third invalidation");
        raceBus.unregister(parent);
        checkWindow();
        checkInFlightMutation();
        FastDispatch.Holder raceHolder = FastDispatch.holder();
        AtomicInteger raceHits = new AtomicInteger();
        Consumer<TestEvent> raceListener = e -> raceHits.incrementAndGet();
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread poster = new Thread(() -> {
            try {
                while (running.get()) FastDispatch.post(new TestEvent(), raceHolder);
            } catch (Throwable t) { failure.set(t); }
        });
        poster.start();
        for (int i = 0; i < 500; i++) {
            raceBus.addListener(EventPriority.NORMAL, false, TestEvent.class, raceListener);
            raceBus.unregister(raceListener);
        }
        running.set(false);
        poster.join(10000);
        check(!poster.isAlive() && failure.get() == null, "concurrent cache resolution/registration failed: " + failure.get());
        raceBus.addListener(EventPriority.NORMAL, false, TestEvent.class, raceListener);
        int before = raceHits.get();
        FastDispatch.post(new TestEvent(), raceHolder);
        check(raceHits.get() == before + 1, "completed registration must not resurrect an old empty snapshot");
        raceBus.unregister(raceListener);
        before = raceHits.get();
        FastDispatch.post(new TestEvent(), raceHolder);
        check(raceHits.get() == before, "completed unregister must not resurrect an old live snapshot");
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }
}
