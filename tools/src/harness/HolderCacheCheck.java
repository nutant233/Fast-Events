package io.github.nutant.fastevents;

import net.neoforged.bus.api.*;
import java.util.concurrent.*;
import java.util.*;

public final class HolderCacheCheck {
    public static class A extends Event {}
    public static class B extends A {}
    public static class C extends B {}
    public static class D extends C {}
    public static class E extends D {}
    public static class F extends E {}
    public static class G extends F {}
    public static class H extends G {}
    public static void main(String[] args) throws Exception {
        FastEventBus bus=(FastEventBus)FastEventBus.build(BusBuilder.builder());
        Class<?>[] types={A.class,B.class,C.class,D.class,E.class,F.class,G.class,H.class};
        FastDispatch.Holder holder=FastDispatch.holder();
        ExecutorService threads=Executors.newFixedThreadPool(8);
        CountDownLatch start=new CountDownLatch(1);
        List<Future<?>> jobs=new ArrayList<>();
        try {
            for(int t=0;t<8;t++) jobs.add(threads.submit(()->{
                try { start.await(); } catch(InterruptedException e){throw new RuntimeException(e);}
                for(int n=0;n<1000;n++) for(Class<?> type:types) {
                    if(holder.state(bus,type)!=bus.state(type)) throw new AssertionError("lost binding");
                }
            }));
            start.countDown();
            for(Future<?> job:jobs) job.get(30,TimeUnit.SECONDS);
        } finally { threads.shutdownNow(); }
        var field=FastDispatch.Holder.class.getDeclaredField("cache"); field.setAccessible(true);
        var single = FastDispatch.holder();
        single.state(bus, A.class);
        if (field.get(single) != bus.state(A.class)) throw new AssertionError("single state must be stored directly");
        var many = FastDispatch.Holder.class.getDeclaredField("MANY");
        many.setAccessible(true);
        if (field.get(holder) != many.get(null)) throw new AssertionError("expected shared bus lookup");
        if (bus.state(A.class).snapshot != null) throw new AssertionError("premature snapshot");
        verifyWarmup();
        int[] hits = {0};
        for (int i = 0; i < 129; i++) bus.addListener(A.class, event -> hits[0]++);
        for (int i = 0; i < 101; i++) FastDispatch.post(bus, new A(), holder);
        if (hits[0] != 129 * 101 || !bus.state(A.class).snapshot.generated || bus.state(A.class).snapshot.phases != null)
            throw new AssertionError("chunking or phase allocation");
        System.out.println("HOLDER CACHE CHECK PASSED: compact array, shared bus lookup, 129 listeners, concurrent population");
    }
    public static class Click extends Event implements ICancellableEvent {}

    private static void verifyWarmup() {
        var bus = (FastEventBus) FastEventBus.build(BusBuilder.builder());
        var holder = FastDispatch.holder();
        int[] hits = {0};
        bus.addListener(Click.class, e -> e.setCanceled(true));
        bus.addListener(Click.class, e -> { throw new AssertionError("cancel filter"); });
        bus.addListener(true, Click.class, e -> e.setCanceled(false));
        bus.addListener(Click.class, e -> hits[0]++);
        var state = bus.state(Click.class);
        java.util.function.Consumer<Click> temp = e -> {};
        for (int i = 0; i < 5; i++) {
            bus.addListener(Click.class, temp);
            bus.post(new Click());
            bus.unregister(temp);
        }
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < 99; i++) bus.post(new Click());
            if (state.snapshot.generated) throw new AssertionError("early compilation");
            FastDispatch.postFixed(bus, new Click(), holder);
            if (bus.activeDispatchers != (round < 3 ? 1 : 0) || bus.generatedDispatchers != Math.min(3, round + 1))
                throw new AssertionError("dispatcher counts at post 100");
            for (int i = 0; i < 100; i++) bus.post(new Click());
            if (state.snapshot.generated != (round < 3)) throw new AssertionError("churn policy " + round);
            if ((round & 1) == 0) bus.addListener(Click.class, temp);
            else bus.unregister(temp);
            if (bus.activeDispatchers != 0) throw new AssertionError("stale active count");
        }
        if (hits[0] != 805) throw new AssertionError("missing or repeated post");
        System.out.println("WARMUP CHECK PASSED: cancellation, threshold, invalidation, loop only");
    }
}
