package io.github.nutant.fastevents;

import java.util.concurrent.ConcurrentHashMap;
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

    public static final class Holder {
        private static final int CHAIN_LIMIT = 4;
        private volatile Object cache;

        FastEventBus.EventState state(FastEventBus bus, Class<?> type) {
            Object current = cache;
            if (current instanceof StateTable table) {
                FastEventBus.EventState found = table.get(type);
                if (found != null) return found;
            } else {
                for (Binding entry = (Binding) current; entry != null; entry = entry.next) {
                    if (entry.state.type == type) return entry.state;
                }
            }
            return bind(bus, type);
        }

        private FastEventBus.EventState bind(FastEventBus bus, Class<?> type) {
            // Do not nest the Holder lock around bus state creation.
            FastEventBus.EventState state = bus.state(type);
            synchronized (this) {
                Object current = cache;
                FastEventBus.EventState found = lookup(current, type);
                if (found != null) return found;
                if (current instanceof StateTable table) {
                    table.put(type, state);
                } else {
                    Binding head = (Binding) current;
                    int size = 0;
                    for (Binding entry = head; entry != null; entry = entry.next) size++;
                    if (size < CHAIN_LIMIT) {
                        cache = new Binding(state, head);
                    } else {
                        StateTable table = new StateTable();
                        for (Binding entry = head; entry != null; entry = entry.next) table.put(entry.state.type, entry.state);
                        table.put(type, state);
                        cache = table;
                    }
                }
                return state;
            }
        }

        private static FastEventBus.EventState lookup(Object cache, Class<?> type) {
            if (cache instanceof StateTable table) return table.get(type);
            for (Binding entry = (Binding) cache; entry != null; entry = entry.next) {
                if (entry.state.type == type) return entry.state;
            }
            return null;
        }
    }
    private static final class StateTable extends ConcurrentHashMap<Class<?>, FastEventBus.EventState> {}
    private record Binding(FastEventBus.EventState state, Binding next) {}
}
