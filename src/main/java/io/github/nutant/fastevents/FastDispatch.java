package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.IEventBusInvokeDispatcher;

/** Call-site caches for the single MinecraftForge.EVENT_BUS instance. */
public final class FastDispatch {

    static FastEventBus BUS;

    private FastDispatch() {}

    public static Holder holder() {
        return new Holder();
    }

    public static boolean post(IEventBus ignoredBus, Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        if (FastEventBus.CHECK_TYPES) BUS.checkType(event);
        FastEventBus.EventState state = holder == null ? BUS.state(event.getClass()) : holder.state(BUS, event.getClass());
        return FastEventBus.dispatch(event, state);
    }

    public static boolean postFixed(IEventBus ignoredBus, Event event, Holder holder) {
        if (FastEventBus.shutdown) return false;
        if (FastEventBus.CHECK_TYPES) BUS.checkType(event);
        FastEventBus.EventState state = holder == null ? BUS.state(event.getClass()) : holder.fixed(event);
        return FastEventBus.dispatch(event, state);
    }

    public static boolean postWrapped(IEventBus ignoredBus, Event event, IEventBusInvokeDispatcher invoker, Holder holder) {
        if (FastEventBus.shutdown) return false;
        if (FastEventBus.CHECK_TYPES) BUS.checkType(event);
        FastEventBus.EventState state = holder == null ? BUS.state(event.getClass()) : holder.state(BUS, event.getClass());
        return FastEventBus.dispatchWrapped(event, state, invoker);
    }

    public static boolean postWrappedFixed(IEventBus ignoredBus, Event event, IEventBusInvokeDispatcher invoker, Holder holder) {
        if (FastEventBus.shutdown) return false;
        if (FastEventBus.CHECK_TYPES) BUS.checkType(event);
        FastEventBus.EventState state = holder == null ? BUS.state(event.getClass()) : holder.fixed(event);
        return FastEventBus.dispatchWrapped(event, state, invoker);
    }

    public static final class Holder {
        private static final int INLINE_LIMIT = 4;
        private static final Object MANY = new Object();
        private volatile Object cache;

        FastEventBus.EventState fixed(Event event) {
            FastEventBus.EventState state = (FastEventBus.EventState) cache;
            if (state == null) cache = state = BUS.state(event.getClass());
            return state;
        }

        FastEventBus.EventState state(FastEventBus bus, Class<?> type) {
            Object current = cache;
            if (current instanceof FastEventBus.EventState) {
                FastEventBus.EventState single = (FastEventBus.EventState) current;
                if (single.type == type) return single;
            } else if (current == MANY) {
                return bus.state(type);
            } else if (current != null) {
                for (FastEventBus.EventState state : (FastEventBus.EventState[]) current) {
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
            } else if (current instanceof FastEventBus.EventState) {
                FastEventBus.EventState first = (FastEventBus.EventState) current;
                cache = new FastEventBus.EventState[]{first, state};
            } else {
                FastEventBus.EventState[] entries = (FastEventBus.EventState[]) current;
                for (FastEventBus.EventState entry : entries) if (entry == state) return;
                if (entries.length == INLINE_LIMIT) {
                    cache = MANY;
                    return;
                }
                FastEventBus.EventState[] expanded = java.util.Arrays.copyOf(entries, entries.length + 1);
                expanded[entries.length] = state;
                cache = expanded;
            }
        }
    }
}
