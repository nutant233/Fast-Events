package harness;

import io.github.nutant.fastevents.FastDispatch;
import net.neoforged.bus.api.*;

/** Exercises empty audit caches, static subscriber targets, and reentrant invalidation. */
public final class CacheConsistencyCheck {
    public static final class EmptyEvent extends Event {}
    public static final class StaticEvent extends Event {}
    public static final class ReentrantEvent extends Event {
        static { FastDispatch.invalidate(); }
    }
    public static final class Subscriber {
        static int hits;
        @SubscribeEvent public static void receive(StaticEvent event) { hits++; }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        IEventBus bus = BusBuilder.builder().build();
        FastDispatch.Holder empty = FastDispatch.holder();
        require(!FastDispatch.hasListeners(bus, EmptyEvent.class, empty), "empty guard");
        int[] hits = {0};
        if (Boolean.getBoolean("fastevents.audit")) {
            bus.addListener(EmptyEvent.class, e -> hits[0]++);
        } else {
            FastDispatch.addListener(bus, EmptyEvent.class, e -> hits[0]++);
        }
        require(FastDispatch.hasListeners(bus, EmptyEvent.class, empty), "audit must refresh empty guard cache");
        FastDispatch.post(bus, new EmptyEvent(), empty);
        require(hits[0] == 1, "audit must dispatch late listener");
        FastDispatch.Holder staticHolder = FastDispatch.holder();
        require(!FastDispatch.hasListeners(bus, StaticEvent.class, staticHolder), "static empty guard");
        FastDispatch.register(bus, Subscriber.class);
        FastDispatch.post(bus, new StaticEvent(), staticHolder);
        require(Subscriber.hits == 1, "Class target registration");
        FastDispatch.unregister(bus, Subscriber.class);
        require(!FastDispatch.hasListeners(bus, StaticEvent.class, staticHolder), "Class target removal");
        FastDispatch.Holder reentrant = FastDispatch.holder();
        require(!FastDispatch.hasListeners(bus, ReentrantEvent.class, reentrant), "reentrant class initialization");
        FastDispatch.invalidate();
        require(FastDispatch.debugDispatchers() == 0, "full invalidation");
        System.out.println("CACHE CONSISTENCY CHECK PASSED");
    }
}
