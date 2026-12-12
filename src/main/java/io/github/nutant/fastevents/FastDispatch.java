package io.github.nutant.fastevents;

import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.IEventBus;

/** Call-site caches for the single NeoForge.EVENT_BUS instance. */
public final class FastDispatch {
    private FastDispatch() {}
    public static Holder holder() { return new Holder(); }

    public static <T extends Event> T post(IEventBus bus, T event, Holder holder) {
        FastEventBus fast = (FastEventBus) bus;
        if (fast.shutdown) return event;
        return fast.dispatch(event, holder.state(fast, event.getClass()));
    }

    public static <T extends Event> T postFixed(IEventBus bus, T event, Holder holder) {
        FastEventBus fast = (FastEventBus) bus;
        if (fast.shutdown) return event;
        FastEventBus.EventState state = (FastEventBus.EventState) holder.cache;
        if (state == null) holder.cache = state = fast.state(event.getClass());
        return fast.dispatch(event, state);
    }

    public static final class Holder {
        private static final int INLINE_LIMIT = 4;
        private static final Object MANY = new Object();
        private volatile Object cache;

        FastEventBus.EventState state(FastEventBus bus, Class<?> type) {
            Object current = cache;
            if (current instanceof FastEventBus.EventState single) {
                if (single.type == type) return single;
            } else if (current == MANY) {
                return bus.state(type);
            } else if (current != null) {
                for (var state : (FastEventBus.EventState[]) current) {
                    if (state.type == type) return state;
                }
            }
            FastEventBus.EventState state = bus.state(type);
            bind(state);
            return state;
        }

        private synchronized void bind(FastEventBus.EventState state) {
            Object current = cache;
            if (current == MANY || current == state) return;
            if (current == null) {
                cache = state;
            } else if (current instanceof FastEventBus.EventState first) {
                cache = new FastEventBus.EventState[]{first, state};
            } else {
                var entries = (FastEventBus.EventState[]) current;
                for (var entry : entries) if (entry == state) return;
                if (entries.length == INLINE_LIMIT) {
                    cache = MANY;
                    return;
                }
                var expanded = java.util.Arrays.copyOf(entries, entries.length + 1);
                expanded[entries.length] = state;
                cache = expanded;
            }
        }
    }
}
