package harness;

import io.github.nutant.fastevents.*;
import net.neoforged.bus.api.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

/** All mutations here use IEventBus directly, as mods retaining a bus reference do. */
public final class TrackingBusCheck {
    public static class Parent extends Event {}
    public static final class Child extends Parent {}
    public static final class Other extends Event {}
    static IEventBus initializingBus;
    static final AtomicInteger initializingHits = new AtomicInteger();
    public static final class Initializing extends Event {
        static { initializingBus.addListener(Initializing.class, e -> initializingHits.incrementAndGet()); }
    }
    public static final class Subscriber {
        int hits;
        @SubscribeEvent public void receive(Child event) { hits++; }
    }
    public static final class Partial {
        int hits;
        @SubscribeEvent public void first(Child event) { hits++; }
        @SubscribeEvent public void second(Other event) { hits++; }
    }
    static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static IEventBus bus() { return FastEventBus.build(BusBuilder.builder()); }
    public static void main(String[] args) throws Exception {
        final IEventBus saved = bus(); // JEI-style saved reference, no rewritten GETSTATIC.
        require(saved instanceof FastEventBus, "factory must install tracking bus");
        FastDispatch.Holder holder = FastDispatch.holder();
        FastDispatch.post(saved, new Child(), holder);
        int[] hits = {0};
        Consumer<Child> first = e -> hits[0]++;
        saved.addListener(Child.class, first);
        FastDispatch.post(saved, new Child(), holder);
        require(hits[0] == 1, "native add after first post");
        saved.addListener(Child.class, e -> hits[0] += 10);
        FastDispatch.post(saved, new Child(), holder);
        require(hits[0] == 12, "nonempty cache must refresh");
        saved.unregister(first);
        FastDispatch.post(saved, new Child(), holder);
        require(hits[0] == 22, "native consumer unregister");
        Subscriber subscriber = new Subscriber();
        saved.register(subscriber);
        FastDispatch.post(saved, new Child(), holder);
        saved.unregister(subscriber);
        FastDispatch.post(saved, new Child(), holder);
        saved.register(subscriber);
        FastDispatch.post(saved, new Child(), holder);
        require(subscriber.hits == 2, "native unregister/re-register");
        int[] inherited = {0};
        saved.addListener(Parent.class, e -> inherited[0]++);
        FastDispatch.post(saved, new Child(), holder);
        require(inherited[0] == 1, "parent registration invalidates child cache");
        Consumer<Child> inferred = new Consumer<>() {
            public void accept(Child event) { inherited[0]++; }
        };
        saved.addListener(EventPriority.NORMAL, false, inferred);
        FastDispatch.post(saved, new Child(), holder);
        require(inherited[0] == 3, "inferred consumer mutation");
        allOverloads();
        partialFailure();
        lifecycleAndFallback();
        reentrantAndConcurrent();
        exceptionSnapshot();
        System.out.println("TRACKING BUS CHECK PASSED: saved reference, empty/nonempty cache, native add/remove/re-register, inheritance, inferred consumer, partial annotation failure, lifecycle, reentrancy, concurrency");
    }
    static void exceptionSnapshot() {
        AtomicInteger observed = new AtomicInteger();
        RuntimeException failure = new RuntimeException("listener failed after unregister");
        IEventBus bus = FastEventBus.build(BusBuilder.builder().setExceptionHandler(
                (source, event, listeners, index, error) -> {
                    require(listeners.length == 1 && index == 0 && error == failure,
                            "exception handler must receive the dispatch snapshot after invalidation");
                    observed.incrementAndGet();
                }));
        Consumer<Child> listener = new Consumer<>() {
            public void accept(Child event) {
                bus.unregister(this);
                throw failure;
            }
        };
        bus.addListener(Child.class, listener);
        try {
            FastDispatch.post(bus, new Child(), FastDispatch.holder());
            throw new AssertionError("listener failure must propagate");
        } catch (RuntimeException expected) {
            require(expected == failure && observed.get() == 1, "original failure and handler");
        }
    }
    static void allOverloads() throws Exception {
        IEventBus bus = bus();
        FastDispatch.Holder holder = FastDispatch.holder();
        AtomicInteger hits = new AtomicInteger();
        for (int i = 0; i < 8; i++) {
            FastDispatch.post(bus, new Child(), holder);
            Consumer<Child> listener = new Consumer<>() {
                public void accept(Child event) { hits.incrementAndGet(); }
            };
            switch (i) {
                case 0 -> bus.addListener(listener);
                case 1 -> bus.addListener(Child.class, listener);
                case 2 -> bus.addListener(EventPriority.NORMAL, listener);
                case 3 -> bus.addListener(EventPriority.NORMAL, Child.class, listener);
                case 4 -> bus.addListener(EventPriority.NORMAL, false, listener);
                case 5 -> bus.addListener(EventPriority.NORMAL, false, Child.class, listener);
                case 6 -> bus.addListener(false, listener);
                case 7 -> bus.addListener(false, Child.class, listener);
            }
            hits.set(0);
            FastDispatch.post(bus, new Child(), holder);
            require(hits.get() == 1, "overload dispatch: " + i);
            bus.unregister(listener);
        }
    }
    static void partialFailure() {
        AtomicInteger checked = new AtomicInteger();
        AtomicBoolean failing = new AtomicBoolean();
        IEventBus bus = FastEventBus.build(BusBuilder.builder().classChecker(type -> {
            if (failing.get() && checked.incrementAndGet() == 2) throw new IllegalArgumentException("second annotation rejected");
        }));
        FastDispatch.Holder h = FastDispatch.holder();
        FastDispatch.post(bus, new Child(), h);
        FastDispatch.post(bus, new Other(), h);
        Partial target = new Partial();
        failing.set(true);
        boolean threw = false;
        try { bus.register(target); } catch (IllegalArgumentException expected) { threw = true; }
        failing.set(false);
        require(threw && checked.get() == 2, "annotation registration must fail after one valid method");
        FastDispatch.post(bus, new Child(), h);
        FastDispatch.post(bus, new Other(), h);
        require(target.hits == 1, "finally invalidation exposes partial native registration");
        bus.unregister(target);
        FastDispatch.post(bus, new Child(), h);
        FastDispatch.post(bus, new Other(), h);
        require(target.hits == 1, "remove partial annotation registration");
    }
    static void lifecycleAndFallback() {
        AtomicInteger hits = new AtomicInteger();
        IEventBus closed = FastEventBus.build(BusBuilder.builder().startShutdown());
        closed.addListener(Child.class, e -> hits.incrementAndGet());
        FastDispatch.Holder h = FastDispatch.holder();
        FastDispatch.post(closed, new Child(), h);
        require(hits.get() == 0, "closed bus suppresses posts");
        closed.start();
        FastDispatch.post(closed, new Child(), h);
        require(hits.get() == 1, "start enables dispatch");
    }
    static void reentrantAndConcurrent() throws Exception {
        IEventBus bus = bus();
        initializingBus = bus;
        FastDispatch.Holder h = FastDispatch.holder();
        FastDispatch.post(bus, new Initializing(), h);
        require(initializingHits.get() == 1, "event initialization registration is visible to the first post");
        AtomicInteger nested = new AtomicInteger();
        Consumer<Child> added = e -> nested.incrementAndGet();
        AtomicBoolean once = new AtomicBoolean();
        bus.addListener(Child.class, e -> {
            if (once.compareAndSet(false, true)) {
                bus.addListener(Child.class, added);
                FastDispatch.post(bus, new Child(), h);
            }
        });
        FastDispatch.post(bus, new Child(), h);
        require(nested.get() == 1, "reentrant registration and post use fresh binding");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger expected = new AtomicInteger();
        AtomicInteger actual = new AtomicInteger();
        Consumer<Other> listener = e -> actual.incrementAndGet();
        Future<?> poster = pool.submit(() -> {
            for (int i = 0; i < 1000; i++) FastDispatch.post(bus, new Child(), h);
        });
        Future<?> registrar = pool.submit(() -> {
            for (int i = 0; i < 100; i++) {
                bus.addListener(Other.class, listener);
                FastDispatch.post(bus, new Other(), h);
                expected.incrementAndGet();
                bus.unregister(listener);
                FastDispatch.post(bus, new Other(), h);
            }
        });
        try {
            poster.get(20, TimeUnit.SECONDS);
            registrar.get(20, TimeUnit.SECONDS);
            require(actual.get() == expected.get(), "completed concurrent mutations must be visible");
        } finally { pool.shutdownNow(); }
    }
}
