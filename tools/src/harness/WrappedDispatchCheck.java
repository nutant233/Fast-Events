package io.github.nutant.fastevents;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.*;

/** Standalone regression for Forge's wrapped invocation contract. */
public final class WrappedDispatchCheck {
    private static final FastEventBus BUS = (FastEventBus) MinecraftForge.EVENT_BUS;

    @Cancelable public static final class Probe extends Event { int hits; }
    @Cancelable public static final class GenericProbe<T> extends GenericEvent<T> {
        int hits;
        public GenericProbe() {}
        public GenericProbe(Class<T> type) { super(type); }
    }
    public static final class GenericSubscriber {
        @SubscribeEvent public void onGeneric(GenericProbe<String> event) { event.hits += 10; }
    }

    public static void main(String[] args) {
        cancellation();
        genericFilters();
        exceptionIndex();
        System.out.println("WRAPPED CHECKS PASSED");
    }

    private static void cancellation() {
        IEventBus saved = BUS;
        saved.addListener(EventPriority.HIGH, false, Probe.class, e -> e.hits++);
        saved.addListener(EventPriority.LOW, true, Probe.class, e -> e.hits += 10);
        var holder = FastDispatch.holder();
        FastDispatch.post(BUS, new Probe(), holder);
        var state = BUS.stateFor(Probe.class);
        var snapshot = state.snapshot;
        int before = snapshot.postCount;
        for (int i = 0; i < 110; i++) {
            Probe e = new Probe();
            boolean canceled = i % 2 == 0;
            if (canceled) e.setCanceled(true);
            check(wrapped(e, holder, snapshot.original) == canceled, "cancellation return");
            check(e.hits == (canceled ? 10 : 11), "receiveCanceled semantics");
            check(e.getPhase() == EventPriority.LOW, "priority markers");
        }
        check(snapshot.postCount == before && snapshot.dispatcher == null, "wrapped counted toward generation");
        for (int i = 0; i < 100; i++) FastDispatch.post(BUS, new Probe(), holder);
        check(state.snapshot.dispatcher != null, "normal dispatch did not warm up");
        Probe e = new Probe();
        wrapped(e, holder, state.snapshot.original);
        check(e.hits == 11, "wrapped after generation");
        Probe skipped = new Probe();
        FastDispatch.postWrapped(BUS, skipped, (listener, event) -> {}, holder);
        check(skipped.hits == 0, "wrapped invoker must control delivery");
    }

    private static void genericFilters() {
        IEventBus saved = BUS;
        GenericSubscriber subscriber = new GenericSubscriber();
        saved.register(subscriber);
        saved.addGenericListener(String.class, (GenericProbe<String> e) -> e.hits++);
        var holder = FastDispatch.holder();
        FastDispatch.post(BUS, new GenericProbe<>(String.class), holder);
        var original = BUS.stateFor(GenericProbe.class).snapshot.original;
        GenericProbe<Integer> other = new GenericProbe<>(Integer.class);
        check(!wrapped(other, holder, original) && other.hits == 0, "generic mismatch");
        GenericProbe<String> canceled = new GenericProbe<>(String.class);
        canceled.setCanceled(true);
        check(wrapped(canceled, holder, original) && canceled.hits == 0, "generic cancellation");
        GenericProbe<String> matching = new GenericProbe<>(String.class);
        check(!wrapped(matching, holder, original) && matching.hits == 11, "generic match");
        saved.unregister(subscriber);
        GenericProbe<String> after = new GenericProbe<>(String.class);
        FastDispatch.postWrapped(BUS, after, IEventListener::invoke, holder);
        check(after.hits == 1, "wrapped retained removed subscriber");
    }

    private static boolean wrapped(Event expected, FastDispatch.Holder holder, IEventListener[] original) {
        int[] index = {0};
        boolean result = FastDispatch.postWrapped(BUS, expected, (listener, event) -> {
            check(event == expected, "event identity");
            check(listener == original[index[0]++], "listener identity/order");
            listener.invoke(event);
        }, holder);
        check(index[0] == original.length, "invoker must observe filtered listeners and markers");
        return result;
    }

    private static void exceptionIndex() {
        // The global stub uses Forge's default handler. Install a recording one for this case only.
        RuntimeException expected = new RuntimeException("probe");
        Probe probe = new Probe();
        int[] reported = {-1};
        IEventListener[] failed = new IEventListener[1];
        try {
            IEventBus bus = FastEventBus.build(BusBuilder.builder().setExceptionHandler((b, e, listeners, i, t) -> {
                check(e == probe && t == expected, "exception context");
                check(listeners[i] == failed[0], "exception listener identity");
                reported[0] = i;
            }));
            bus.addListener(EventPriority.NORMAL, false, Probe.class, e -> e.hits++);
            var holder = FastDispatch.holder();
            for (int round = 0; round < 2; round++) {
                if (round == 1) {
                    for (int i = 0; i < 100; i++) FastDispatch.post(bus, new Probe(), holder);
                }
                reported[0] = -1;
                try {
                    FastDispatch.postWrapped(bus, probe, (listener, e) -> {
                        if (!(listener instanceof EventPriority)) {
                            failed[0] = listener;
                            throw expected;
                        }
                    }, holder);
                    throw new AssertionError("missing exception");
                } catch (RuntimeException actual) {
                    check(actual == expected, "exception identity");
                }
                check(reported[0] == 1, "exception index must include NORMAL marker");
            }
        } finally {
            FastDispatch.BUS = BUS;
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
