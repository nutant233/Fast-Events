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
        if(!field.get(holder).getClass().getSimpleName().equals("StateTable")) throw new AssertionError("unbounded chain retained");
        System.out.println("HOLDER CACHE CHECK PASSED: bounded chain, hash promotion, concurrent population");
    }
}
