package harness;

import io.github.nutant.fastevents.FastDispatch;
import net.neoforged.bus.api.*;

/** Long-running workload for JFR sampling; one mode per JVM. */
public final class ProfileDispatch {
    public static final class Event extends net.neoforged.bus.api.Event { long hit; }
    private static volatile long sink;
    public static void main(String[] args) {
        String mode=args[0]; IEventBus bus=mode.equals("native")?BusBuilder.builder().build():FastEventBusFactory.create();
        for(int i=0;i<8;i++) bus.addListener(Event.class,e->((Event)e).hit++);
        var holder=FastDispatch.holder(); var event=new Event();
        Runnable work=mode.equals("holder")?()->FastDispatch.post(bus, event,holder):()->bus.post(event);
        long until=System.nanoTime()+30_000_000_000L;
        while(System.nanoTime()<until) work.run();
        sink=event.hit;
        System.out.println("DONE mode="+mode+" sink="+sink);
    }
    static final class FastEventBusFactory {
        static IEventBus create() {
            try { Class<?> c=Class.forName("io.github.nutant.fastevents.FastEventBus");
                return (IEventBus)c.getMethod("build",BusBuilder.class).invoke(null,BusBuilder.builder());
            } catch(Exception e){throw new RuntimeException(e);}
        }
    }
}
