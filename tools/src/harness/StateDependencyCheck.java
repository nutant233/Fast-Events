package io.github.nutant.fastevents;

import net.neoforged.bus.api.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class StateDependencyCheck {
    public static class Parent extends Event {}
    public static final class Child extends Parent {}
    public static final class Other extends Event {}
    static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        FastEventBus bus=(FastEventBus)FastEventBus.build(BusBuilder.builder());
        bus.post(new Child()); bus.post(new Other());
        FastEventBus.EventState child=bus.state(Child.class), parent=bus.state(Parent.class), other=bus.state(Other.class);
        FastEventBus.Snapshot before=other.snapshot;
        Consumer<Parent> listener=e->{};
        bus.addListener(Parent.class,listener);
        require(child.snapshot==null && parent.snapshot==null,"parent changes clear dependent child");
        require(other.snapshot==before,"unrelated state retains exact generated snapshot");
        bus.post(new Child());
        bus.unregister(listener);
        require(child.snapshot==null && other.snapshot==before,"unregister only touches registered dependencies");
        require(bus.state(Child.class)==child,"state identity is stable");
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try {
            bus.addListener(Child.class,e->{
                try { executor.submit(()->bus.addListener(Other.class,ignored->{})).get(5,TimeUnit.SECONDS); }
                catch(Exception failure){throw new AssertionError("listener ran while mutation lock held",failure);}
            });
            bus.post(new Child());
        } finally { executor.shutdownNow(); }
        System.out.println("STATE DEPENDENCY CHECK PASSED: stable identity, directed parent/child invalidation, unrelated snapshot retained, listeners run without mutation lock");
    }
}
