package io.github.nutant.fastevents;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.IEventListener;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.EventListenerHelper;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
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
    public static final class FixedProbe extends Event {
        static final ListenerList LIST = new CachedListenerList(EventListenerHelper.getListenerList(Parent.class));
        static int reads;
        @Override public ListenerList getListenerList() { reads++; return LIST; }
    }
    public static final class VariableProbe extends Event {
        static final ListenerList FIRST = new ListenerList(EventListenerHelper.getListenerList(VariableProbe.class.getSuperclass()));
        static final ListenerList SECOND = new ListenerList();
        boolean second;
        @Override public ListenerList getListenerList() { return second ? SECOND : FIRST; }
    }
    public static final class StaticProbe extends Event {
        static final ListenerList LIST = new ListenerList(EventListenerHelper.getListenerList(StaticProbe.class.getSuperclass()));
        @Override public ListenerList getListenerList() { return LIST; }
    }
    public static final class ParentListener {
        int hits;
        @SubscribeEvent public void onParent(Parent event) { hits++; }
    }

    public static void main(String[] args) throws Exception {
        lateListeners();
        nativeListChanges();
        fixedLists();
        staticListCache();
        generationAndFallback();
        concurrentRegistration();
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }

    private static void lateListeners() {
        var holder = FastDispatch.holder();
        var fixed = FastDispatch.holder();
        var state = BUS.stateFor(Child.class);
        FastDispatch.post(SAVED, new Child(), holder);
        FastDispatch.postFixed(SAVED, new Child(), fixed);
        AtomicInteger hits = new AtomicInteger();
        Consumer<Child> listener = e -> hits.incrementAndGet();
        var empty = state.snapshot;
        SAVED.addListener(EventPriority.NORMAL, false, Child.class, listener);
        check(state.snapshot == empty, "registration discarded the empty snapshot");
        for (int i = 0; i < 100; i++) FastDispatch.post(SAVED, new Child(), holder);
        check(hits.get() == 100 && state.snapshot.dispatcher != null, "late add after empty cache");

        ParentListener parent = new ParentListener();
        SAVED.register(parent);
        FastDispatch.postFixed(SAVED, new Child(), fixed);
        FastDispatch.post(SAVED, new Child(), holder);
        check(parent.hits == 2 && hits.get() == 102, "inherited listener missing on cached child");
        SAVED.post(new Parent());
        SAVED.unregister(parent);
        check(BUS.stateFor(Parent.class).snapshot == null, "parent snapshot retained until next post");
        check(state.snapshot == null, "inherited listener retained until next post");
        FastDispatch.postFixed(SAVED, new Child(), fixed);
        check(parent.hits == 3 && hits.get() == 103, "parent unregister must preserve child listener");
        var warmup = state.snapshot;
        Consumer<Child> pending = e -> hits.incrementAndGet();
        SAVED.addListener(EventPriority.NORMAL, false, Child.class, pending);
        SAVED.unregister(pending);
        check(state.snapshot == warmup, "unposted listener discarded an unrelated snapshot");
        SAVED.unregister(listener);
        check(state.snapshot == null, "removed listener retained in warmup snapshot");
        FastDispatch.post(SAVED, new Child(), holder);
        FastDispatch.postFixed(SAVED, new Child(), fixed);
        check(hits.get() == 103 && parent.hits == 3, "stale listener after unregister");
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
        for (int i = 0; i < 100; i++) FastDispatch.postFixed(SAVED, new Child(), holder);
        var snapshot = BUS.stateFor(Child.class).snapshot;
        check(snapshot.original == list.getListeners(id) && snapshot.dispatcher != null, "native array not reused");
        list.unregister(id, listener);
        FastDispatch.postFixed(SAVED, new Child(), holder);
        check(calls.get() == 100, "direct removal left a stale dispatcher");
    }

    private static void fixedLists() throws Exception {
        var field = net.minecraftforge.eventbus.EventBus.class.getDeclaredField("busID");
        field.setAccessible(true);
        int id = field.getInt(BUS);
        var holder = FastDispatch.holder();
        FastDispatch.postFixed(SAVED, new FixedProbe(), holder);
        int reads = FixedProbe.reads;
        AtomicInteger calls = new AtomicInteger();
        IEventListener listener = event -> calls.incrementAndGet();
        FixedProbe.LIST.register(id, EventPriority.NORMAL, listener);
        for (int i = 0; i < 100; i++) FastDispatch.postFixed(SAVED, new FixedProbe(), holder);
        FixedProbe.LIST.unregister(id, listener);
        FastDispatch.postFixed(SAVED, new FixedProbe(), holder);
        check(calls.get() == 100 && FixedProbe.reads == reads, "fixed list was stale or repeatedly fetched");

        var node = new ClassNode();
        new ClassReader(VariableProbe.class.getName()).accept(node, 0);
        check(!FastEventsPlugin.cacheListenerList(node), "conditional getter treated as static");
        var variable = FastDispatch.holder();
        VariableProbe.SECOND.register(id, EventPriority.NORMAL, listener);
        for (int i = 0; i < 10; i++) {
            var event = new VariableProbe();
            event.second = i % 2 != 0;
            FastDispatch.postFixed(SAVED, event, variable);
        }
        VariableProbe.SECOND.unregister(id, listener);
        check(calls.get() == 105, "fixed event type pinned a variable listener list");
    }

    private static void staticListCache() throws Exception {
        var node = new ClassNode();
        new ClassReader(StaticProbe.class.getName()).accept(node, 0);
        check(FastEventsPlugin.cacheListenerList(node), "missing static list rewrite");
        check(!FastEventsPlugin.cacheListenerList(node), "duplicate static list rewrite");
        var list = new CachedListenerList(StaticProbe.LIST);
        var holder = FastDispatch.holder();
        var state = holder.state(BUS, Child.class, list);
        check(list.state == state && state == BUS.stateFor(Child.class), "wrong cached state");
        check(holder.cache == null, "static list populated call-site cache");
        check(holder.state(BUS, Parent.class, list) == BUS.stateFor(Parent.class), "shared list type");
        check(holder.state(BUS, Child.class, list) == state, "shared list lost state");
        var other = CompletableFuture.runAsync(() -> checkRepeatedLookup(list, Parent.class));
        checkRepeatedLookup(list, Child.class);
        other.join();
    }

    private static void checkRepeatedLookup(CachedListenerList list, Class<?> type) {
        var expected = BUS.stateFor(type);
        for (int i = 0; i < 100_000; i++) {
            check(list.stateFor(BUS, type) == expected, "shared list returned another thread's state");
        }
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
                FastDispatch.post(SAVED, e, holder);
                check(e.hits == 1 + round % 2, "stale listeners during warmup");
            }
            var snapshot = state.snapshot;
            check(snapshot.postCount == 99 && snapshot.dispatcher == null, "generation before post 100");
            Hot e = new Hot();
            FastDispatch.postFixed(SAVED, e, fixed);
            check(e.hits == 1 + round % 2, "post 100 delivered incorrectly");
            snapshot = state.snapshot;
            check(snapshot.dispatcher != null && state.generationCount == round + 1, "generation at post 100");
            FastDispatch.post(SAVED, new Hot(), holder);
            check(state.snapshot == snapshot && state.generationCount == round + 1, "duplicate generation");

            // Age only the first invalidation: #1..3 span over 60s, #2..4 are within 60s.
            if (round == 2) state.older = System.nanoTime() - TimeUnit.SECONDS.toNanos(61);
            if (round % 2 == 0) {
                SAVED.addListener(EventPriority.NORMAL, false, Hot.class, extra);
                check(state.snapshot == snapshot, "registration discarded generated dispatcher");
            } else {
                SAVED.unregister(extra);
                check(state.snapshot == null, "generated dispatcher retained after unregister");
            }
            state.current(new Hot().getListenerList());
            check(state.invalidationCount == round + 1, "generated snapshot invalidation count");
            check(state.permanentFallback == (round == 3), "rolling 60s window, round " + round);
        }
        for (int i = 0; i < 250; i++) {
            Hot e = new Hot();
            FastDispatch.post(SAVED, e, holder);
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
                while (running.get()) FastDispatch.post(SAVED, new ConcurrentProbe(), holder);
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
        FastDispatch.post(SAVED, new ConcurrentProbe(), holder);
        check(hits.get() == before + 1, "stale empty snapshot after registration");
        SAVED.unregister(listener);
        FastDispatch.post(SAVED, new ConcurrentProbe(), holder);
        check(hits.get() == before + 1, "stale live snapshot after unregister");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
