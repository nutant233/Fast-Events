package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class WrappedDispatchCheck {
    public static class Probe extends Event {
        @Override public boolean isCancelable() { return true; }
    }
    public static class GenericProbe<T> extends GenericEvent<T> {
        @Override public boolean isCancelable() { return true; }
        public GenericProbe() {}
        public GenericProbe(Class<T> type) { super(type); }
    }
    public static final class GenericSubscriber {
        int hits;
        @SubscribeEvent public void onGeneric(GenericProbe<String> event) { hits++; }
    }

    public static void main(String[] args) {
        FastEventBus bus = (FastEventBus) FastEventBus.build(BusBuilder.builder());
        Probe empty = new Probe();
        empty.setCanceled(true);
        require(bus.post(empty), "empty snapshot preserves cancellation");
        GenericSubscriber subscriber = new GenericSubscriber();
        bus.register(subscriber);
        AtomicInteger consumers = new AtomicInteger(), canceled = new AtomicInteger();
        bus.addGenericListener(String.class, EventPriority.LOW, false, (GenericProbe<String> e) -> consumers.incrementAndGet());
        bus.addGenericListener(String.class, EventPriority.HIGH, true, (GenericProbe<String> e) -> canceled.incrementAndGet());
        List<IEventListener> original = new ArrayList<>();
        bus.post(new GenericProbe<>(String.class), (listener, event) -> original.add(listener));
        require(original.size() == 6 && original.get(0) == EventPriority.HIGH && original.get(2) == EventPriority.NORMAL
                && original.get(4) == EventPriority.LOW, "native phase ordering");
        FastDispatch.Holder holder = FastDispatch.holder();
        AtomicInteger calls = new AtomicInteger();
        IEventBusInvokeDispatcher invoker = (actual, event) -> {
            require(actual == original.get(calls.getAndIncrement() % original.size()), "original wrapper identity");
            actual.invoke(event);
        };
        for (int i = 0; i < 40; i++) {
            FastDispatch.postWrapped(bus, new GenericProbe<>(Integer.class), invoker, holder);
            GenericProbe<String> event = new GenericProbe<>(String.class);
            event.setCanceled(true);
            require(FastDispatch.postWrapped(bus, event, invoker, holder), "wrapped cancellation return");
            FastDispatch.postWrapped(bus, new GenericProbe<>(String.class), invoker, holder);
        }
        require(calls.get() == 720 && subscriber.hits == 40 && consumers.get() == 40 && canceled.get() == 80,
                "generic filtering, cancellation and receiveCanceled");
        require(bus.activeDispatchers == 0, "wrapped posts must not count toward ordinary warmup");
        for (int i = 0; i < 99; i++) bus.post(new GenericProbe<>(Integer.class));
        FastDispatch.postWrapped(bus, new GenericProbe<>(Integer.class), invoker, holder);
        require(bus.activeDispatchers == 0, "wrapped post after 99 ordinary posts");
        bus.post(new GenericProbe<>(Integer.class));
        require(bus.activeDispatchers == 1, "100th ordinary post generates dispatcher");
        FastDispatch.postWrapped(bus, new GenericProbe<>(Integer.class), invoker, holder);
        require(calls.get() == 732, "wrapped delivery before and after generation");
        bus.post(new GenericProbe<>(Integer.class));
        bus.post(new GenericProbe<>(String.class));
        require(subscriber.hits == 41 && consumers.get() == 41 && canceled.get() == 81, "direct generic filters");
        bus.unregister(subscriber);
        bus.post(new GenericProbe<>(String.class));
        require(subscriber.hits == 41 && consumers.get() == 42, "unregister invalidates generated snapshot");
        for (boolean phases : new boolean[]{true, false}) checkFailure(phases);
        checkCancellation();
        System.out.println("WRAPPED CHECKS PASSED");
    }

    public static class Counted extends Event {
        int reads, hits;
        boolean allowed, cancel;
        @Override public boolean isCancelable() { reads++; return allowed; }
    }

    public static final class CountedSubscriber {
        @SubscribeEvent public void onEvent(Counted event) { event.hits++; }
    }

    private static void checkCancellation() {
        FastEventBus bus = new FastEventBus(BusBuilder.builder());
        bus.addListener(EventPriority.HIGHEST, false, Counted.class, e -> { if (e.cancel) e.setCanceled(true); });
        bus.register(new CountedSubscriber());
        java.util.function.Consumer<Counted> count = e -> e.hits++;
        bus.addListener(EventPriority.HIGH, false, Counted.class, count);
        bus.addListener(EventPriority.LOW, true, Counted.class, e -> { if (e.cancel) e.setCanceled(false); });
        bus.addListener(EventPriority.LOWEST, false, Counted.class, count);
        for (int i = 0; i < 100; i++) bus.post(new Counted());
        Counted plain = new Counted();
        require(!bus.post(plain) && plain.hits == 3 && plain.reads == 0, "no hot isCancelable reads");
        Counted dynamic = new Counted();
        dynamic.allowed = dynamic.cancel = true;
        require(!bus.post(dynamic) && dynamic.hits == 1, "same type can cancel and resume after warmup");
        Counted changed = new Counted();
        changed.allowed = true;
        changed.setCanceled(true);
        changed.allowed = false;
        require(bus.post(changed) && changed.hits == 3, "current cancelability and raw canceled result");
        bus.unregister(count);
        Counted removed = new Counted();
        bus.post(removed);
        require(removed.hits == 1, "unregister removes both consumer wrappers");
    }

    private static void checkFailure(boolean phases) {
        RuntimeException expected = new RuntimeException("probe");
        AtomicInteger handled = new AtomicInteger();
        FastEventBus bus = new FastEventBus(BusBuilder.builder().setTrackPhases(phases)
                .setExceptionHandler((owner, event, original, index, cause) -> {
                    require(cause == expected && index == 1 && original[0] == EventPriority.NORMAL,
                            "native failure index and cause even with phase tracking disabled");
                    handled.incrementAndGet();
                }));
        bus.addListener(EventPriority.NORMAL, false, Probe.class, e -> { throw expected; });
        for (int i = 0; i < 202; i++) {
            Probe event = new Probe();
            try {
                if (i % 2 == 0) bus.post(event);
                else bus.post(event, (listener, e) -> {
                    if (listener instanceof EventPriority) listener.invoke(e);
                    else throw expected;
                });
                throw new AssertionError("missing exception");
            } catch (RuntimeException failure) {
                require(failure == expected && event.getPhase() == (phases ? EventPriority.NORMAL : null),
                        "original throwable and phase tracking");
            }
        }
        require(handled.get() == 202 && bus.activeDispatchers == 1, "handler called once per failure");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
