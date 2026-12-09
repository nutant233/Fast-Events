package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone regression: run with the project's compiled main classes and eventbus/ASM classpath. */
public final class WrappedDispatchCheck {
    @Cancelable public static final class Probe extends Event { @Override public boolean isCancelable() { return true; } }
    @Cancelable public static final class GenericProbe extends GenericEvent<Object> {
        @Override public boolean isCancelable() { return true; }
        public GenericProbe() { super(); }
        @SuppressWarnings({"rawtypes", "unchecked"})
        public GenericProbe(Class<?> type) { super((Class) type); }
    }
    public static final class GenericSubscriber {
        int hits;
        @SubscribeEvent public void onGeneric(GenericEvent<String> event) { hits++; }
    }
    public static void main(String[] args) {
        int failures = 0;
        failures += run("consumer listener type and identity", () -> {
            AtomicInteger hits = new AtomicInteger();
            IEventListener listener = new FastDispatch.ConsumerListener<Probe>(e -> hits.incrementAndGet(), false);
            Dispatcher d = DispatchGen.create(Probe.class, new IEventListener[]{listener});
            d.dispatchAndCancelled(new Probe(), (actual, event) -> {
                require(actual == listener, "invoker must receive ConsumerListener, not Consumer");
                actual.invoke(event);
            });
            require(hits.get() == 1, "consumer delivery");
        });
        failures += run("direct listener cancellation and invoker visibility", () -> {
            AtomicInteger hits = new AtomicInteger(), calls = new AtomicInteger();
            IEventListener listener = new FastDispatch.DirectListener(e -> hits.incrementAndGet(), "probe", false, null, null);
            Dispatcher d = DispatchGen.create(Probe.class, new IEventListener[]{listener});
            Probe e = new Probe(); e.setCanceled(true);
            require(d.dispatchAndCancelled(e, (actual, event) -> { calls.incrementAndGet(); actual.invoke(event); }), "cancel return");
            require(calls.get() == 1, "invoker observes cancelled listener even when its body skips");
            require(hits.get() == 0, "cancelled listener must not execute");
        });
        failures += run("generic consumer filter and cancellation", () -> {
            AtomicInteger hits = new AtomicInteger(), calls = new AtomicInteger();
            IEventListener listener = new FastDispatch.ConsumerListener<GenericProbe>(e -> hits.incrementAndGet(), false, String.class);
            Dispatcher d = DispatchGen.create(GenericProbe.class, new IEventListener[]{listener});
            IEventBusInvokeDispatcher invoker = (actual, e) -> { calls.incrementAndGet(); actual.invoke(e); };
            d.dispatchAndCancelled(new GenericProbe(Integer.class), invoker);
            GenericProbe cancelled = new GenericProbe(String.class); cancelled.setCanceled(true);
            d.dispatchAndCancelled(cancelled, invoker);
            d.dispatchAndCancelled(new GenericProbe(String.class), invoker);
            require(calls.get() == 3 && hits.get() == 1, "filter/cancellation must be enforced inside original listener");
        });
        failures += run("markers, receiveCancelled, failure index", () -> {
            AtomicInteger hits = new AtomicInteger();
            IEventListener listener = new FastDispatch.ConsumerListener<Probe>(e -> hits.incrementAndGet(), true);
            Dispatcher d = DispatchGen.create(Probe.class, new IEventListener[]{EventPriority.NORMAL, listener});
            Probe e = new Probe(); e.setCanceled(true);
            d.dispatchAndCancelled(e, IEventListener::invoke);
            require(hits.get() == 1 && e.getPhase() == EventPriority.NORMAL, "marker/cancel semantics");
            RuntimeException expected = new RuntimeException("probe");
            try { d.dispatchAndCancelled(new Probe(), (l, event) -> { if (l == listener) throw expected; l.invoke(event); });
                throw new AssertionError("failure missing");
            } catch (Dispatcher.Failure failure) { require(failure.index == 1 && failure.getCause() == expected, "failure context"); }
        });
        failures += run("native ASM generic wrapper preserved", () -> {
            IEventBus bus = BusBuilder.builder().build();
            GenericSubscriber subscriber = new GenericSubscriber();
            bus.register(subscriber);
            int id = FastDispatch.Access.UNSAFE.getInt(bus, FastDispatch.Access.BUSID);
            IEventListener[] nativeListeners = net.minecraftforge.eventbus.api.EventListenerHelper
                    .getListenerList(GenericProbe.class).getListeners(id);
            IEventListener[] flattened = FastDispatch.Flatten.apply(nativeListeners);
            Dispatcher d = DispatchGen.create(GenericProbe.class, flattened);
            AtomicInteger observed = new AtomicInteger();
            IEventBusInvokeDispatcher invoker = (actual, e) -> {
                boolean found = false;
                for (IEventListener expected : nativeListeners) if (actual == expected) found = true;
                require(found, "wrapped invoker receives native listener identity");
                observed.incrementAndGet(); actual.invoke(e);
            };
            d.dispatchAndCancelled(new GenericProbe(Integer.class), invoker);
            GenericProbe cancelled = new GenericProbe(String.class); cancelled.setCanceled(true);
            d.dispatchAndCancelled(cancelled, invoker);
            d.dispatchAndCancelled(new GenericProbe(String.class), invoker);
            require(subscriber.hits == 1 && observed.get() > 0, "ASM generic filter and cancellation");
            bus.unregister(subscriber);
        });
        if (failures != 0) throw new AssertionError(failures + " wrapped checks failed");
        System.out.println("WRAPPED CHECKS PASSED");
    }
    private static int run(String name, Runnable test) {
        try { test.run(); System.out.println("PASS " + name); return 0; }
        catch (Throwable e) { System.out.println("FAIL " + name + ": " + e); e.printStackTrace(System.out); return 1; }
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
