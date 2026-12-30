package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.IEventListener;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** The event's static list also holds the global bus state. */
public final class CachedListenerList extends ListenerList {
    // Forge keeps each bus slot when resizing. Its private type prevents a direct Java call.
    private static final MethodHandle GET_LISTENERS;
    static {
        try {
            var type = ListenerList.class.getDeclaredMethod("getInstance", int.class).getReturnType();
            GET_LISTENERS = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                    .findVirtual(type, "getListeners", MethodType.methodType(IEventListener[].class))
                    .asType(MethodType.methodType(IEventListener[].class, Object.class));
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    Object slot(int id) {
        return getInstance(id);
    }

    static IEventListener[] listeners(Object slot) {
        try {
            return (IEventListener[]) GET_LISTENERS.invokeExact(slot);
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException(error);
        }
    }

    // A stale hint can only miss. ClassValue owns the state and its snapshot is volatile.
    FastEventBus.EventState state;

    FastEventBus.EventState stateFor(FastEventBus bus, Class<?> type) {
        var cached = state;
        if (cached != null && cached.type == type && cached.owner == bus) return cached;
        return state = bus.stateFor(type);
    }

    public CachedListenerList(ListenerList parent) {
        super(parent);
    }
}
