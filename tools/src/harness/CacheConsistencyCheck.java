package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Standalone checks; run in a fresh JVM with -Dfastevents.audit=true. */
public final class CacheConsistencyCheck {
    public static class TestEvent extends Event {}
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        IEventBus a = BusBuilder.builder().build();
        AtomicInteger hits = new AtomicInteger();
        Consumer<TestEvent> listener = e -> hits.incrementAndGet();
        FastDispatch.Holder ha = FastDispatch.holder();
        FastDispatch.addListener(a, EventPriority.NORMAL, false, TestEvent.class, listener);
        FastDispatch.post(a, new TestEvent(), ha);
        check(hits.get() == 1, "registered listener must deliver");
        FastDispatch.unregister(a, listener);
        FastDispatch.post(a, new TestEvent(), ha);
        check(hits.get() == 1, "unregistered listener must stop");

        if (FastDispatch.AUDIT) a.addListener(EventPriority.NORMAL, false, TestEvent.class, listener);
        else FastDispatch.addListener(a, EventPriority.NORMAL, false, TestEvent.class, listener);
        check(FastDispatch.hasListeners(a, TestEvent.class, ha), "audit guard must discover raw add after empty cache");
        FastDispatch.post(a, new TestEvent(), ha);
        check(hits.get() == 2, "audit must discover raw add after empty cache");
        if (FastDispatch.DIAG) {
            IEventBus c = BusBuilder.builder().build();
            AtomicInteger lateHits = new AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
            Consumer<TestEvent> late = e -> lateHits.incrementAndGet();
            int id = FastDispatch.Access.UNSAFE.getInt(c, FastDispatch.Access.BUSID);
            EventListenerHelper.getListenerList(TestEvent.class).register(id, EventPriority.NORMAL, new IEventListener() {
                public void invoke(Event event) {}
                public String listenerName() {
                    // Reentrant invalidation during dispatcher construction must discard the old snapshot.
                    if (once.compareAndSet(false, true)) {
                        FastDispatch.addListener(c, EventPriority.NORMAL, false, TestEvent.class, late);
                    }
                    return "reentrant-registration";
                }
            });
            FastDispatch.post(c, new TestEvent(), FastDispatch.holder());
            check(lateHits.get() == 1, "reentrant invalidation must retry stale snapshot before dispatch");
        }
        IEventBus raceBus = BusBuilder.builder().build();
        FastDispatch.Holder raceHolder = FastDispatch.holder();
        AtomicInteger raceHits = new AtomicInteger();
        Consumer<TestEvent> raceListener = e -> raceHits.incrementAndGet();
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread poster = new Thread(() -> {
            try {
                while (running.get()) FastDispatch.post(raceBus, new TestEvent(), raceHolder);
            } catch (Throwable t) { failure.set(t); }
        });
        poster.start();
        for (int i = 0; i < 500; i++) {
            FastDispatch.addListener(raceBus, EventPriority.NORMAL, false, TestEvent.class, raceListener);
            FastDispatch.unregister(raceBus, raceListener);
        }
        running.set(false);
        poster.join(10000);
        check(!poster.isAlive() && failure.get() == null, "concurrent cache resolution/registration failed: " + failure.get());
        FastDispatch.addListener(raceBus, EventPriority.NORMAL, false, TestEvent.class, raceListener);
        int before = raceHits.get();
        FastDispatch.post(raceBus, new TestEvent(), raceHolder);
        check(raceHits.get() == before + 1, "completed registration must not resurrect an old empty snapshot");
        FastDispatch.unregister(raceBus, raceListener);
        before = raceHits.get();
        FastDispatch.post(raceBus, new TestEvent(), raceHolder);
        check(raceHits.get() == before, "completed unregister must not resurrect an old live snapshot");
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }
}
