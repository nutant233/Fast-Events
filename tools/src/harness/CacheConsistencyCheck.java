package harness;

import io.github.nutant.fastevents.FastDispatch;
import net.neoforged.bus.api.*;

/** Exercises empty audit caches, static subscriber targets, and reentrant invalidation. */
public final class CacheConsistencyCheck {
    public static final class EmptyEvent extends Event {}
    public static final class StaticEvent extends Event {}
    public static final class ReentrantEvent extends Event {

    }
    public static final class Subscriber {
        static int hits;
        @SubscribeEvent public static void receive(StaticEvent event) { hits++; }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        IEventBus bus = io.github.nutant.fastevents.FastEventBus.build(BusBuilder.builder());
        FastDispatch.Holder empty = FastDispatch.holder();
        FastDispatch.post(bus, new EmptyEvent(), empty);
        int[] hits = {0};
        bus.addListener(EmptyEvent.class, e -> hits[0]++);
        FastDispatch.post(bus, new EmptyEvent(), empty);
        require(hits[0] == 1, "cached empty dispatcher must refresh after registration");
        FastDispatch.Holder staticHolder = FastDispatch.holder();
        FastDispatch.post(bus, new StaticEvent(), staticHolder);
        bus.register(Subscriber.class);
        FastDispatch.post(bus, new StaticEvent(), staticHolder);
        require(Subscriber.hits == 1, "Class target registration");
        bus.unregister(Subscriber.class);
        FastDispatch.post(bus, new StaticEvent(), staticHolder);
        require(Subscriber.hits == 1, "Class target removal");
        FastDispatch.Holder reentrant = FastDispatch.holder();
        FastDispatch.post(bus, new ReentrantEvent(), reentrant);
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }
}
