package io.github.nutant.fastevents;

import net.neoforged.bus.api.*;
import net.neoforged.bus.api.EventListener;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** PR #38 invariants, tested separately from native-bus differential semantics. */
public final class Pr38Check {
    public static class Parent extends Event {}
    public static final class Child extends Parent {}
    public static final class Other extends Event {}
    public static final class Subscriber {
        final List<String> log;
        Subscriber(List<String> log) { this.log=log; }
        @SubscribeEvent(priority=EventPriority.HIGH) public void parent(Parent e) { log.add("high-parent"); }
        @SubscribeEvent(priority=EventPriority.NORMAL) public void child(Child e) { log.add("normal-child"); }
        @SubscribeEvent(priority=EventPriority.LOW) public void low(Child e) { log.add("low-child"); }
    }
    static void require(boolean ok,String message) { if(!ok)throw new AssertionError(message); }
    static List<String> order(boolean fast) {
        List<String> log=new ArrayList<>();
        BusBuilder builder=BusBuilder.builder().allowPerPhasePost();
        IEventBus bus=fast?FastEventBus.build(builder):builder.build();
        bus.addListener(Parent.class,e->log.add("parent-first"));
        bus.addListener(Child.class,e->log.add("child-first"));
        Consumer<Child> repeated=e->log.add("repeated");
        bus.addListener(Child.class,repeated); bus.addListener(Child.class,repeated);
        bus.addListener(Child.class,e->log.add("child-last"));
        Subscriber subscriber=new Subscriber(log); bus.register(subscriber);
        bus.post(new Child());
        bus.post(EventPriority.NORMAL,new Child());
        bus.unregister(repeated); bus.post(new Child());
        bus.unregister(subscriber); bus.post(new Child());
        return log;
    }
    public static void main(String[] args) throws Exception {
        List<String> nativeOrder=order(false), fastOrder=order(true);
        require(nativeOrder.equals(fastOrder),"native priority, child-before-parent and duplicate Consumer order: "+nativeOrder+" / "+fastOrder);
        require(Collections.frequency(fastOrder,"repeated")==4,"same Consumer registered twice produces two wrappers until unregister");

        FastEventBus bus=(FastEventBus)FastEventBus.build(BusBuilder.builder().allowPerPhasePost());
        AtomicInteger calls=new AtomicInteger();
        bus.addListener(Child.class,e->calls.incrementAndGet());
        FastDispatch.Holder holder=FastDispatch.holder();
        ExecutorService pool=Executors.newFixedThreadPool(3);
        int count=1500;
        try {
            Future<?> writer=pool.submit(()->{
                Consumer<Parent> parent=e->{};
                for(int i=0;i<count;i++) { bus.addListener(Parent.class,parent); bus.unregister(parent); }
            });
            Future<?> normal=pool.submit(()->{
                for(int i=0;i<count;i++) {
                    require(FastDispatch.post(bus, new Child(),holder)!=null,"normal post cannot return null");
                    FastEventBus.Snapshot snapshot=bus.state(Child.class).resolve();
                    require(snapshot!=null&&snapshot.original!=null&&snapshot.phases!=null&&(snapshot.mode!=FastEventBus.Snapshot.GENERATED||snapshot.dispatcher!=null),"atomic complete snapshot");
                    int total=0; for(EventListener[] phase:snapshot.phases)total+=phase.length;
                    require(total==snapshot.original.length,"phase and full arrays share one snapshot generation");
                }
            });
            Future<?> phase=pool.submit(()->{
                for(int i=0;i<count;i++)require(bus.post(EventPriority.NORMAL,new Child())!=null,"phase post cannot return null");
            });
            writer.get(30,TimeUnit.SECONDS); normal.get(30,TimeUnit.SECONDS); phase.get(30,TimeUnit.SECONDS);
            require(calls.get()==2*count,"permanent listener executes exactly once per normal/phase post");
        } finally { pool.shutdownNow(); }
        System.out.println("PR38 CHECK PASSED: duplicate Consumers, native priority/parent ordering, 3000 concurrent posts with 3000 mutations and coherent non-null snapshots");
    }
}
