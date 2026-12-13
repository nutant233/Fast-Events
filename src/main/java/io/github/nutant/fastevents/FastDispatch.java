package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.IEventBusInvokeDispatcher;

/**
 * Call sites retain stable states, never snapshots or generated listeners.
 */
public final class FastDispatch {
    static FastEventBus BUS;

    private FastDispatch() {
    }

    public static Holder holder() {
        return new Holder();
    }

    public static boolean post(Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        return FastEventBus.dispatch(event, holder.state(BUS, event.getClass()));
    }

    public static boolean postFixed(Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        FastEventBus.EventState state = (FastEventBus.EventState) holder.cache;
        if (state == null) holder.cache = state = BUS.stateFor(event.getClass());
        return FastEventBus.dispatch(event, state);
    }

    public static boolean postWrapped(Event event, IEventBusInvokeDispatcher invoker, Holder holder) {
        if (FastEventBus.shutdown) return false;
        return FastEventBus.dispatchWrapped(event, invoker, holder.state(BUS, event.getClass()));
    }

    public static int debugDispatchers() {
        return BUS.activeDispatchers;
    }

    public static final class Holder {
        private static final int INLINE_LIMIT = 4;
        private static final Object MANY = new Object();
        volatile Object cache;

        FastEventBus.EventState state(FastEventBus bus, Class<?> type) {
            Object current = cache;
            if (current instanceof FastEventBus.EventState single) {
                if (single.type == type) return single;
            } else if (current == MANY) {
                return bus.stateFor(type);
            } else if (current != null) {
                for (var state : (FastEventBus.EventState[]) current) {
                    if (state.type == type) return state;
                }
            }
            FastEventBus.EventState state = bus.stateFor(type);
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
