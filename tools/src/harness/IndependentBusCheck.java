package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.api.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static net.minecraftforge.eventbus.api.EventPriority.*;

/** Run once per JVM with the target Forge eventbus on the class path. */
public final class IndependentBusCheck implements IEventExceptionHandler {
    public static class Parent extends Event { final StringBuilder calls = new StringBuilder(); }
    public static final class Child extends Parent {}
    @Cancelable public static final class Cancel extends Event { final StringBuilder calls = new StringBuilder(); }
    public static final class Typed<T> extends GenericEvent<T> {
        final StringBuilder calls = new StringBuilder();
        public Typed() {}
        public Typed(Class<T> type) { super(type); }
    }
    public static final class Failure extends Event { RuntimeException error; }

    public static final class Subscriber {
        @SubscribeEvent(priority = HIGH) public static void onStatic(Parent e) { e.calls.append('S'); }
        @SubscribeEvent public void onInstance(Parent e) { e.calls.append('I'); }
        @SubscribeEvent(priority = HIGH) public void onString(Typed<String> e) { e.calls.append('G'); }
    }

    private final IEventBus saved;
    private final FastEventBus fast;
    private final FastDispatch.Holder childSite = FastDispatch.holder();
    private final List<String> trace = new ArrayList<>();
    private final List<IEventListener> original = new ArrayList<>();
    private Failure failing;
    private int reports;

    private IndependentBusCheck(boolean optimized) {
        BusBuilder builder = BusBuilder.builder().setExceptionHandler(this);
        saved = optimized ? FastEventBus.build(builder) : builder.build();
        fast = optimized ? (FastEventBus) saved : null;
        if (optimized) {
            check(saved instanceof EventBus && saved instanceof IEventExceptionHandler, "Forge bus compatibility");
            check(saved == FastDispatch.BUS, "saved bus differs from rewritten post target");
        }
    }

    public static void main(String[] args) {
        List<String> expected = new IndependentBusCheck(false).run();
        List<String> actual = new IndependentBusCheck(true).run();
        check(expected.size() == actual.size(), "trace lengths: " + expected.size() + " vs " + actual.size());
        for (int i = 0; i < expected.size(); i++) {
            check(expected.get(i).equals(actual.get(i)), "post " + i + ": Forge=" + expected.get(i) + ", fast=" + actual.get(i));
        }
        System.out.println("INDEPENDENT BUS CHECK PASSED (" + actual.size() + " observations)");
    }

    private List<String> run() {
        child("empty");
        Consumer<Child> duplicate = e -> e.calls.append('D');
        saved.addListener(NORMAL, false, Child.class, duplicate);
        saved.addListener(NORMAL, false, Child.class, duplicate);
        for (int i = 0; i < 101; i++) child("duplicate");
        generated(Child.class);
        saved.unregister(duplicate);
        child("remove both");
        saved.unregister(duplicate);
        saved.addListener(NORMAL, false, Parent.class, e -> e.calls.append('P'));
        saved.addListener(LOW, false, Child.class, e -> e.calls.append('L'));
        saved.addListener(NORMAL, false, Child.class, duplicate);
        saved.addListener(HIGHEST, false, Parent.class, e -> e.calls.append('H'));
        for (int i = 0; i < 101; i++) child("priority");
        generated(Child.class);
        var subscriber = new Subscriber();
        saved.register(Subscriber.class);
        saved.register(Subscriber.class);
        child("class");
        saved.register(subscriber);
        saved.register(subscriber);
        child("instance");
        Parent parent = new Parent();
        trace.add("parent " + saved.post(parent) + " " + parent.calls);
        saved.unregister(Subscriber.class);
        child("instance only");
        saved.unregister(duplicate);
        child("removed again");

        Consumer<Typed<String>> strings = e -> e.calls.append('C');
        saved.addGenericListener(String.class, strings);
        for (int i = 0; i < 104; i++) typed(i % 2 == 0 ? new Typed<>(String.class) : new Typed<>(Integer.class));
        generated(Typed.class);
        saved.unregister(subscriber);
        child("no subscriber");
        typed(new Typed<>(String.class));
        saved.unregister(strings);
        typed(new Typed<>(String.class));

        cancellation();
        var snapshot = fast == null ? null : fast.stateFor(Cancel.class).snapshot;
        saved.register(subscriber);
        child("unrelated add");
        cancel(false);
        check(fast == null || fast.stateFor(Cancel.class).snapshot == snapshot, "unrelated register replaced snapshot");
        saved.unregister(subscriber);
        cancel(false);
        check(fast == null || fast.stateFor(Cancel.class).snapshot == snapshot, "unrelated unregister replaced snapshot");
        saved.shutdown();
        child("stopped");
        cancel(true);
        saved.start();
        child("restarted");
        cancel(true);
        exceptions();
        return trace;
    }

    private void child(String label) {
        Child e = new Child();
        boolean result = fast == null ? saved.post(e) : FastDispatch.postFixed(saved, e, childSite);
        trace.add(label + " " + result + " " + e.calls + " " + e.getPhase());
    }

    private void typed(Typed<?> e) {
        trace.add("generic " + e.getGenericType() + " " + saved.post(e) + " " + e.calls);
    }

    private void cancellation() {
        saved.addListener(HIGHEST, false, Cancel.class, e -> { e.calls.append('C'); e.setCanceled(true); });
        saved.addListener(HIGH, false, Cancel.class, e -> e.calls.append('X'));
        saved.addListener(NORMAL, true, Cancel.class, e -> { e.calls.append('R'); e.setCanceled(false); });
        saved.addListener(LOW, false, Cancel.class, e -> e.calls.append('L'));
        for (int i = 0; i < 104; i++) cancel(i % 2 == 0);
        generated(Cancel.class);
    }

    private void cancel(boolean initial) {
        Cancel e = new Cancel();
        e.setCanceled(initial);
        trace.add("cancel " + initial + " " + saved.post(e) + " " + e.calls + " " + e.isCanceled());
    }

    private void exceptions() {
        saved.addListener(HIGH, false, Failure.class, e -> {});
        saved.addListener(LOW, false, Failure.class, e -> { if (e.error != null) throw e.error; });
        saved.addListener(LOW, false, Failure.class, e -> check(e.error == null, "continued after failure"));
        // Capture all markers and listeners independently through the public wrapped post API.
        saved.post(new Failure(), (listener, event) -> original.add(listener));
        failOnce();
        for (int i = 0; i < 101; i++) saved.post(new Failure());
        generated(Failure.class);
        failOnce();
    }

    private void failOnce() {
        failing = new Failure();
        failing.error = new RuntimeException("probe");
        reports = 0;
        try {
            saved.post(failing);
            throw new AssertionError("missing exception");
        } catch (RuntimeException actual) {
            check(actual == failing.error && reports == 1, "exception propagation / handler count");
        }
    }

    @Override public void handleException(IEventBus bus, Event event, IEventListener[] listeners, int index, Throwable error) {
        check(bus == saved && event == failing && error == failing.error, "exception context");
        check(listeners.length == original.size(), "exception array length");
        for (int i = 0; i < listeners.length; i++) check(listeners[i] == original.get(i), "listener identity at " + i);
        check(index == 3 && listeners[0] == HIGH && listeners[2] == LOW, "raw exception index " + index);
        trace.add("failure " + index + "/" + listeners.length);
        reports++;
    }

    private void generated(Class<? extends Event> type) {
        if (fast == null) return;
        var state = fast.stateFor(type);
        check(state.generationCount > 0 && state.snapshot != null && state.snapshot.dispatcher != null,
                "missing generated dispatcher for " + type.getName());
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
