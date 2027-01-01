package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.IEventBus;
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

    // Rewritten sites keep the original MinecraftForge.EVENT_BUS operand on the stack.
    public static boolean post(IEventBus ignoredBus, Event event, Holder holder) {
        return post(event, holder);
    }

    public static boolean postFixed(IEventBus ignoredBus, Event event, Holder holder) {
        return postFixed(event, holder);
    }

    public static boolean postWrapped(IEventBus ignoredBus, Event event, IEventBusInvokeDispatcher invoker, Holder holder) {
        return postWrapped(event, invoker, holder);
    }

    public static boolean post(Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        ListenerList list = event.getListenerList();
        return FastEventBus.dispatch(event, holder.state(BUS, event.getClass(), list), list);
    }

    public static boolean postFixed(Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        Object cached = holder.cache;
        if (cached instanceof Fixed fixed) {
            var state = fixed.state;
            var snapshot = state.snapshot;
            if (snapshot == null || snapshot.original != CachedListenerList.listeners(fixed.slot))
                snapshot = state.refresh(fixed.list);
            return FastEventBus.dispatch(event, state, snapshot);
        }
        var list = event.getListenerList();
        var state = (FastEventBus.EventState) cached;
        if (state == null) {
            state = BUS.stateFor(event.getClass());
            holder.cache = list instanceof CachedListenerList stable
                    ? new Fixed(state, stable, stable.slot(state.busId)) : state;
        }
        return FastEventBus.dispatch(event, state, list);
    }

    private record Fixed(FastEventBus.EventState state, CachedListenerList list, Object slot) {}

    public static boolean postWrapped(Event event, IEventBusInvokeDispatcher invoker, Holder holder) {
        if (FastEventBus.shutdown) return false;
        ListenerList list = event.getListenerList();
        return FastEventBus.dispatchWrapped(event, invoker, holder.state(BUS, event.getClass(), list), list);
    }

    public static int debugDispatchers() {
        return BUS.activeDispatchers;
    }

    public static final class Holder {
        private static final int INLINE_LIMIT = 4;
        private static final Object MANY = new Object();
        volatile Object cache;

        FastEventBus.EventState state(FastEventBus bus, Class<?> type, ListenerList list) {
            if (list instanceof CachedListenerList cached) return cached.stateFor(bus, type);
            return fallback(bus, type);
        }

        private FastEventBus.EventState fallback(FastEventBus bus, Class<?> type) {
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
