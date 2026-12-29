package io.github.nutant.fastevents;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.IEventListener;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Standalone checks against the same bus reference a mod can retain during setup. */
public final class CacheConsistencyCheck {
    private static final IEventBus SAVED = MinecraftForge.EVENT_BUS;
    private static final FastEventBus BUS = (FastEventBus) SAVED;

    public static class Parent extends Event {}
    public static final class Child extends Parent {}
    public static final class Hot extends Event { int hits; }
    public static final class ConcurrentProbe extends Event {}
    public static final class ParentListener {
        int hits;
        @SubscribeEvent public void onParent(Parent event) { hits++; }
    }

    public static void main(String[] args) throws Exception {
        lateListeners();
        nativeListChanges();
        generationAndFallback();
        concurrentRegistration();
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }

    private static void lateListeners() {
        var holder = FastDispatch.holder();
        var fixed = FastDispatch.holder();
        var state = BUS.stateFor(Child.class);
        FastDispatch.post(new Child(), holder);
        FastDispatch.postFixed(new Child(), fixed);
        AtomicInteger hits = new AtomicInteger();
        Consumer<Child> listener = e -> hits.incrementAndGet();
        SAVED.addListener(EventPriority.NORMAL, false, Child.class, listener);
        for (int i = 0; i < 100; i++) FastDispatch.post(new Child(), holder);
        check(hits.get() == 100 && state.snapshot.dispatcher != null, "late add after empty cache");

        ParentListener parent = new ParentListener();
        SAVED.register(parent);
        FastDispatch.postFixed(new Child(), fixed);
        FastDispatch.post(new Child(), holder);
        check(parent.hits == 2 && hits.get() == 102, "inherited listener missing on cached child");
        SAVED.unregister(parent);
        FastDispatch.postFixed(new Child(), fixed);
        check(parent.hits == 2 && hits.get() == 103, "parent unregister must preserve child listener");
        SAVED.unregister(listener);
        FastDispatch.post(new Child(), holder);
        FastDispatch.postFixed(new Child(), fixed);
        check(hits.get() == 103 && parent.hits == 2, "stale listener after unregister");
        check(state == BUS.stateFor(Child.class), "event state identity changed");
    }

    private static void nativeListChanges() throws ReflectiveOperationException {
        var field = net.minecraftforge.eventbus.EventBus.class.getDeclaredField("busID");
        field.setAccessible(true);
        int id = field.getInt(BUS);
        var list = new Child().getListenerList();
        var holder = FastDispatch.holder();
        AtomicInteger calls = new AtomicInteger();
        IEventListener listener = event -> calls.incrementAndGet();
        list.register(id, EventPriority.NORMAL, listener);
        for (int i = 0; i < 100; i++) FastDispatch.postFixed(new Child(), holder);
        var snapshot = BUS.stateFor(Child.class).snapshot;
        check(snapshot.original == list.getListeners(id) && snapshot.dispatcher != null, "native array not reused");
        list.unregister(id, listener);
        FastDispatch.postFixed(new Child(), holder);
        check(calls.get() == 100, "direct removal left a stale dispatcher");
    }

    private static void generationAndFallback() {
        var holder = FastDispatch.holder();
        var fixed = FastDispatch.holder();
        SAVED.addListener(EventPriority.NORMAL, false, Hot.class, e -> e.hits++);
        Consumer<Hot> extra = e -> e.hits++;
        var state = BUS.stateFor(Hot.class);
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < 99; i++) {
                Hot e = new Hot();
                FastDispatch.post(e, holder);
                check(e.hits == 1 + round % 2, "stale listeners during warmup");
            }
            var snapshot = state.snapshot;
            check(snapshot.postCount == 99 && snapshot.dispatcher == null, "generation before post 100");
            Hot e = new Hot();
            FastDispatch.postFixed(e, fixed);
            check(e.hits == 1 + round % 2, "post 100 delivered incorrectly");
            snapshot = state.snapshot;
            check(snapshot.dispatcher != null && state.generationCount == round + 1, "generation at post 100");
            FastDispatch.post(new Hot(), holder);
            check(state.snapshot == snapshot && state.generationCount == round + 1, "duplicate generation");

            // Age only the first invalidation: #1..3 span over 60s, #2..4 are within 60s.
            if (round == 2) state.older = System.nanoTime() - TimeUnit.SECONDS.toNanos(61);
            if (round % 2 == 0) SAVED.addListener(EventPriority.NORMAL, false, Hot.class, extra);
            else SAVED.unregister(extra);
            state.current(new Hot());
            check(state.invalidationCount == round + 1, "generated snapshot invalidation count");
            check(state.permanentFallback == (round == 3), "rolling 60s window, round " + round);
        }
        for (int i = 0; i < 250; i++) {
            Hot e = new Hot();
            FastDispatch.post(e, holder);
            check(e.hits == 1, "fallback retained unregistered listener");
        }
        check(state.snapshot.dispatcher == null && state.generationCount == 4, "fallback regenerated");
    }

    private static void concurrentRegistration() throws InterruptedException {
        var holder = FastDispatch.holder();
        AtomicInteger hits = new AtomicInteger();
        Consumer<ConcurrentProbe> listener = e -> hits.incrementAndGet();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread poster = new Thread(() -> {
            try {
                while (running.get()) FastDispatch.post(new ConcurrentProbe(), holder);
            } catch (Throwable t) { failure.set(t); }
        });
        poster.setDaemon(true);
        poster.start();
        try {
            for (int i = 0; i < 500; i++) {
                SAVED.addListener(EventPriority.NORMAL, false, ConcurrentProbe.class, listener);
                SAVED.unregister(listener);
            }
        } finally {
            running.set(false);
            poster.join(10000);
        }
        check(!poster.isAlive() && failure.get() == null, "concurrent registration failed: " + failure.get());
        int before = hits.get();
        SAVED.addListener(EventPriority.NORMAL, false, ConcurrentProbe.class, listener);
        FastDispatch.post(new ConcurrentProbe(), holder);
        check(hits.get() == before + 1, "stale empty snapshot after registration");
        SAVED.unregister(listener);
        FastDispatch.post(new ConcurrentProbe(), holder);
        check(hits.get() == before + 1, "stale live snapshot after unregister");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
