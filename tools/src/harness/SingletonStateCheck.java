package io.github.nutant.fastevents;

import net.neoforged.bus.api.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** One global bus per JVM, matching the production contract. */
public final class SingletonStateCheck {
    public static class E extends Event {}
    public static class ConcurrentE extends Event {}
    public static class FailureE extends Event {}
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        int[] errorIndex = {-1};
        FastEventBus bus = (FastEventBus) FastEventBus.build(BusBuilder.builder()
                .setExceptionHandler((b,e,list,index,error) -> errorIndex[0] = index));
        E event = new E();
        FastDispatch.Holder holder = FastDispatch.holder();
        FastDispatch.postFixed(bus, event,holder);
        require(bus.state(E.class).snapshot.mode == 0,"empty state");
        AtomicInteger hits = new AtomicInteger();
        Consumer<E> listener=e->hits.incrementAndGet();
        bus.addListener(E.class,listener);
        for(int i=0;i<99;i++) FastDispatch.postFixed(bus, event,holder);
        require(bus.state(E.class).snapshot.mode == 2,"first 99 use warmup");
        FastDispatch.postFixed(bus, event,holder);
        require(bus.state(E.class).snapshot.mode == 1,"100th generates");
        require(hits.get()==100,"exact delivery across threshold");
        for(int cycle=0;cycle<3;cycle++) {
            if(cycle>0) for(int i=0;i<100;i++)bus.post(event);
            Consumer<E> temporary=e->{};
            bus.addListener(E.class,temporary);bus.unregister(temporary);
        }
        bus.post(event);
        require(bus.state(E.class).snapshot.mode == 3,"frequent mutation uses direct loop");
        for(int i=0;i<200;i++)bus.post(event);
        require(bus.state(E.class).snapshot.mode == 3,"loop stays loop");
        AtomicInteger concurrentHits=new AtomicInteger();bus.addListener(ConcurrentE.class,e->concurrentHits.incrementAndGet());
        for(int i=0;i<99;i++)bus.post(new ConcurrentE());
        long before=bus.generatedDispatchers;
        ExecutorService pool=Executors.newFixedThreadPool(8);
        try {java.util.List<Future<?>> tasks=new java.util.ArrayList<>();for(int t=0;t<8;t++)tasks.add(pool.submit(()->{for(int i=0;i<100;i++)bus.post(new ConcurrentE());}));for(Future<?> task:tasks)task.get();}finally{pool.shutdownNow();}
        require(concurrentHits.get()==899,"concurrent delivery");
        require(bus.generatedDispatchers==before+1,"concurrent single generation");
        bus.addListener(FailureE.class,e->{throw new IllegalArgumentException("probe");});
        try {bus.post(new FailureE());throw new AssertionError("missing failure");}catch(IllegalArgumentException expected){}
        require(errorIndex[0]==0,"failure index");
        System.out.println("SINGLETON STATE CHECK PASSED: empty, warmup, threshold, loop, concurrency, exception index");
    }
}
