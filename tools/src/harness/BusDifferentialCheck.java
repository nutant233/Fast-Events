package harness;

import io.github.nutant.fastevents.FastEventBus;
import io.github.nutant.fastevents.FastDispatch;
import net.neoforged.bus.api.*;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Consumer;

/** Executes identical operations against the actual bus-8.0.5.jar and our implementation. */
public final class BusDifferentialCheck {
    public static class Parent extends Event {}
    public static class Child extends Parent implements ICancellableEvent { private boolean canceled; public boolean isCanceled(){return canceled;} public void setCanceled(boolean value){canceled=value;} }
    public static class Other extends Event {}
    public abstract static class AbstractEvent extends Event {}
    public static class InvalidEvent extends Parent {} // valid concrete ancestry
    public abstract static class BrokenAbstract extends Parent {}
    public static class BrokenChild extends BrokenAbstract {}
    public static class Subscriber {
        final List<String> log;
        Subscriber(List<String> log) { this.log = log; }
        @SubscribeEvent public void receive(Child event) { log.add("subscriber"); }
    }
    public static class DerivedSubscriber extends Subscriber { DerivedSubscriber(List<String> log) { super(log); } }
    public static class StaticSubscriber { @SubscribeEvent public static void receive(Other event) {} }
    public static class InvalidSubscriber { @SubscribeEvent public void wrong() {} }
    public static class EqualSubscriber extends Subscriber {
        EqualSubscriber(List<String> log) { super(log); }
        @SubscribeEvent public void equal(Child event) { log.add("equal"); }
        public boolean equals(Object other) { return other instanceof EqualSubscriber; }
        public int hashCode() { return 1; }
    }
    public static class EqualTarget {
        final List<String> log;
        EqualTarget(List<String> log) { this.log = log; }
        @SubscribeEvent public void receive(Other event) { log.add("equal-target"); }
        public boolean equals(Object other) { return other instanceof EqualTarget; }
        public int hashCode() { return 19; }
    }
    interface Op { void run() throws Throwable; }
    static void outcome(List<String> log, String name, Op op) {
        try { op.run(); log.add(name + ":ok"); }
        catch (Throwable failure) {
            // Helpful NPE messages depend on javac debug metadata, not bus semantics.
            log.add(name + ":" + failure.getClass().getName() + ":" +
                    (failure instanceof NullPointerException ? "null" : failure.getMessage()));
        }
    }
    static IEventBus bus(boolean fast, BusBuilder builder) { return fast ? FastEventBus.build(builder) : builder.build(); }
    static List<String> exercise(boolean fast) throws Exception {
        List<String> log = new ArrayList<>();
        IEventBus bus = bus(fast, BusBuilder.builder().allowPerPhasePost());
        Consumer<Parent> parent = e -> log.add("parent");
        Consumer<Child> first = e -> log.add("child");
        bus.addListener(Parent.class, parent);
        bus.addListener(Child.class, first);
        bus.addListener(EventPriority.HIGHEST, Child.class, e -> {log.add("cancel"); e.setCanceled(true);});
        bus.addListener(EventPriority.LOWEST, true, Child.class, e -> log.add("receive-canceled"));
        bus.post(new Child());
        bus.post(EventPriority.NORMAL, new Child());
        bus.unregister(first);
        bus.post(EventPriority.NORMAL, new Child());
        Subscriber subscriber = new Subscriber(log);
        bus.register(subscriber); bus.register(subscriber);
        bus.post(EventPriority.NORMAL, new Child());
        bus.unregister(subscriber);
        bus.post(EventPriority.NORMAL, new Child());
        EqualTarget a = new EqualTarget(log), b = new EqualTarget(log);
        bus.register(a); bus.register(b); bus.post(new Other()); bus.unregister(b); bus.post(new Other());
        bus.register(StaticSubscriber.class);
        Method method = StaticSubscriber.class.getMethod("receive", Other.class);
        bus.register(method); bus.register(method); bus.unregister(method);
        outcome(log, "inherited", () -> bus.register(new DerivedSubscriber(log)));
        outcome(log, "invalid-method", () -> bus.register(new InvalidSubscriber()));
        outcome(log, "static-as-instance", () -> bus.register(new StaticSubscriber()));
        outcome(log, "instance-as-class", () -> bus.register(Subscriber.class));
        outcome(log, "unannotated", () -> bus.register(new Object()));
        outcome(log, "null-register", () -> bus.register(null));
        outcome(log, "null-unregister", () -> bus.unregister(null));
        outcome(log, "null-post", () -> bus.post((Event)null));
        outcome(log, "null-phase", () -> bus.post(null, new Other()));
        outcome(log, "abstract-register", () -> bus.addListener(AbstractEvent.class, e -> {}));
        outcome(log, "broken-chain", () -> bus.post(new BrokenChild()));
        for (int overload = 0; overload < 8; overload++) {
            Consumer<Other> consumer = new Consumer<>() { public void accept(Other e) { log.add("inferred"); } };
            switch (overload) {
                case 0 -> bus.addListener(consumer);
                case 1 -> bus.addListener(Other.class, consumer);
                case 2 -> bus.addListener(EventPriority.NORMAL, consumer);
                case 3 -> bus.addListener(EventPriority.NORMAL, Other.class, consumer);
                case 4 -> bus.addListener(EventPriority.NORMAL, false, consumer);
                case 5 -> bus.addListener(EventPriority.NORMAL, false, Other.class, consumer);
                case 6 -> bus.addListener(false, consumer);
                case 7 -> bus.addListener(false, Other.class, consumer);
            }
            bus.post(new Other()); bus.unregister(consumer); bus.post(new Other());
        }
        IEventBus stopped = bus(fast, BusBuilder.builder().startShutdown());
        outcome(log, "stopped-null", () -> stopped.post((Event)null));
        outcome(log, "stopped-disallowed-phase", () -> stopped.post(null, null));
        stopped.start(); outcome(log, "started-null", () -> stopped.post((Event)null));
        IEventBus checked = bus(fast, BusBuilder.builder().checkTypesOnDispatch().classChecker(type -> { throw new IllegalArgumentException("checker"); }));
        outcome(log, "checked-registration", () -> checked.addListener(Other.class, e -> {}));
        RuntimeException sentinel = new RuntimeException("sentinel");
        IEventBus[] throwing = new IEventBus[1];
        throwing[0] = bus(fast, BusBuilder.builder().setExceptionHandler((source, event, snapshot, index, failure) -> {
            if(source != throwing[0] || index != 1 || snapshot.length != 3 || failure != sentinel) throw new AssertionError("snapshot mismatch");
            log.add("handler:" + snapshot.length + ":" + index + ":" + failure.getMessage());
        }));
        Consumer<Other> remove = e -> log.add("first");
        throwing[0].addListener(Other.class, remove);
        throwing[0].addListener(Other.class, e -> {throwing[0].unregister(remove); throw sentinel;});
        throwing[0].addListener(Other.class, e -> log.add("must-not-run"));
        outcome(log, "throwing", () -> throwing[0].post(new Other()));
        return log;
    }
    static void dispatchChecks() {
        for (boolean fast : new boolean[]{false, true}) {
            boolean[] reject = {false};
            int[] checks = {0}, hits = {0};
            BusBuilder builder = BusBuilder.builder().allowPerPhasePost().classChecker(type -> {
                checks[0]++;
                if (reject[0]) throw new IllegalArgumentException("checker");
            });
            // The property run deliberately leaves the builder flag disabled.
            if (!Boolean.getBoolean("eventbus.checkTypesOnDispatch")) builder.checkTypesOnDispatch();
            IEventBus checked = bus(fast, builder);
            checked.addListener(Other.class, e -> hits[0]++);
            reject[0] = true;
            checks[0] = 0;
            List<String> log = new ArrayList<>();
            outcome(log, "ordinary", () -> checked.post(new Other()));
            outcome(log, "holder", () -> {
                if (fast) FastDispatch.post(checked, new Other(), FastDispatch.holder());
                else checked.post(new Other());
            });
            outcome(log, "phase", () -> checked.post(EventPriority.NORMAL, new Other()));
            if (fast ? checks[0] != 0 || hits[0] != 3 : checks[0] != 3 || hits[0] != 0)
                throw new AssertionError("Dispatch checker policy: fast=" + fast + " " + log);
            outcome(log, "consumer-registration", () -> checked.addListener(Other.class, e -> {}));
            outcome(log, "subscriber-registration", () -> checked.register(new Subscriber(new ArrayList<>())));
            if (!log.get(3).contains("IllegalArgumentException") || !log.get(4).contains("IllegalArgumentException"))
                throw new AssertionError("Registration checker must remain active: " + log);
        }
        System.out.println("DISPATCH CHECK POLICY PASSED: native checks; fast ignores all three post paths; registration checks retained");
    }
    public static void main(String[] args) throws Exception {
        dispatchChecks();
        if (args.length != 0 && args[0].equals("dispatch-checks-only")) return;
        List<String> nativeLog = exercise(false), fastLog = exercise(true);
        if (!nativeLog.equals(fastLog)) {
            for(int i=0;i<Math.max(nativeLog.size(), fastLog.size());i++) {
                String a=i<nativeLog.size()?nativeLog.get(i):"<missing>", b=i<fastLog.size()?fastLog.get(i):"<missing>";
                if(!a.equals(b)) System.err.println(i + " native=" + a + " fast=" + b);
            }
            throw new AssertionError("Native bus differential mismatch");
        }
        System.out.println("BUS DIFFERENTIAL CHECK PASSED: " + nativeLog.size() + " observations against real EventBus 8.0.5");
    }
}
