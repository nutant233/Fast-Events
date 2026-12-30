/*
 * Minecraft Forge
 * Copyright (c) 2016.
 *
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation version 2.1
 * of the License.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this library; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301  USA
 */

package io.github.nutant.fastevents;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.jodah.typetools.TypeResolver;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.EventBusErrorMessage;
import net.minecraftforge.eventbus.api.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.Consumer;

/** Registration, snapshots and generation belong to this bus, including for inherited events. */
public final class FastEventBus extends EventBus {
    private static final Logger LOGGER = LogManager.getLogger("FastEvents");
    static final boolean CHECK_TYPES = Boolean.getBoolean("eventbus.checkTypesOnDispatch");
    private final int busId;
    private final ConcurrentHashMap<Object, List<IEventListener>> registrations;
    // Only inherited listeners normally appear in more than one event's snapshot.
    private final Reference2ObjectOpenHashMap<IEventListener, Object> dependents = new Reference2ObjectOpenHashMap<>();
    private final ClassValue<EventState> states = new ClassValue<EventState>() {
        @Override
        protected EventState computeValue(Class<?> type) {
            return new EventState(FastEventBus.this, type);
        }
    };
    private final IEventExceptionHandler exceptionHandler;
    private final Class<?> baseType;
    private final boolean trackPhases;
    static volatile boolean shutdown;

    // The parent registration sink is private. Share the exact wrapper with native list readers.
    private static final MethodHandle NATIVE_ADD = nativeAdd();

    private static MethodHandle nativeAdd() {
        try {
            Method method = EventBus.class.getDeclaredMethod("addToListeners", Object.class, Class.class,
                    IEventListener.class, EventPriority.class);
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private void registerNative(Object target, Class<?> type, IEventListener listener, EventPriority priority) {
        try {
            NATIVE_ADD.invokeExact((EventBus) this, target, type, listener, priority);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }
    int activeDispatchers;
    long generatedDispatchers;

    @SuppressWarnings("unchecked")
    FastEventBus(BusBuilder builder) {
        super(builder);
        try {
            Field id = EventBus.class.getDeclaredField("busID");
            Field listeners = EventBus.class.getDeclaredField("listeners");
            id.setAccessible(true);
            listeners.setAccessible(true);
            busId = id.getInt(this);
            registrations = (ConcurrentHashMap<Object, List<IEventListener>>) listeners.get(this);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
        exceptionHandler = builder.getExceptionHandler() == null ? this : builder.getExceptionHandler();
        baseType = builder.getMarkerType();
        trackPhases = builder.getTrackPhases();
        shutdown = builder.isStartingShutdown();
    }

    public static IEventBus build(BusBuilder builder) {
        FastEventBus bus = new FastEventBus(builder);
        return FastDispatch.BUS = bus;
    }

    public int activeDispatchers() {
        synchronized (this) { return activeDispatchers; }
    }

    @Override public synchronized void start() {
        super.start();
        shutdown = false;
    }
    @Override public synchronized void shutdown() {
        super.shutdown();
        shutdown = true;
    }

    @Override
    public void unregister(Object target) {
        List<IEventListener> removed = registrations.remove(target);
        if (removed == null) return;
        for (IEventListener listener : removed) {
            ListenerList.unregisterAll(busId, listener);
            synchronized (this) {
                Object affected = dependents.remove(listener);
                if (affected instanceof EventState) {
                    ((EventState) affected).invalidate();
                } else if (affected instanceof ReferenceOpenHashSet<?>) {
                    for (Object state : (ReferenceOpenHashSet<?>) affected) ((EventState) state).invalidate();
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void track(IEventListener listener, EventState state) {
        Object previous = dependents.putIfAbsent(listener, state);
        if (previous == null || previous == state) return;
        if (previous instanceof EventState) {
            ReferenceOpenHashSet<EventState> shared = new ReferenceOpenHashSet<>(2);
            shared.add((EventState) previous);
            shared.add(state);
            dependents.put(listener, shared);
        } else {
            ((ReferenceOpenHashSet<EventState>) previous).add(state);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Event> Class<T> eventClass(Consumer<T> consumer) {
        Class<?> type = TypeResolver.resolveRawArgument(Consumer.class, consumer.getClass());
        if (type == TypeResolver.Unknown.class) {
            throw new IllegalStateException("Failed to resolve consumer event type: " + consumer);
        }
        if (type == Event.class) LOGGER.warn("Inferred Event as the listener type for {}", consumer);
        return (Class<T>) type;
    }

    @Override public <T extends Event> void addListener(Consumer<T> consumer) {
        addListener(EventPriority.NORMAL, false, consumer);
    }

    @Override public <T extends Event> void addListener(EventPriority priority, Consumer<T> consumer) {
        addListener(priority, false, consumer);
    }

    @Override public <T extends Event> void addListener(EventPriority priority, boolean canceled, Consumer<T> consumer) {
        addListener(priority, canceled, eventClass(consumer), consumer);
    }

    @Override public <T extends Event> void addListener(EventPriority priority, boolean canceled,
                                                       Class<T> type, Consumer<T> consumer) {
        if (GenericEvent.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("Cannot register a generic event listener with addListener, use addGenericListener");
        }
        addConsumer(priority, canceled, type, consumer, false, null);
    }

    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, Consumer<T> consumer) {
        addGenericListener(filter, EventPriority.NORMAL, false, consumer);
    }

    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(
            Class<F> filter, EventPriority priority, Consumer<T> consumer) {
        addGenericListener(filter, priority, false, consumer);
    }

    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(
            Class<F> filter, EventPriority priority, boolean canceled, Consumer<T> consumer) {
        addGenericListener(filter, priority, canceled, eventClass(consumer), consumer);
    }

    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(
            Class<F> filter, EventPriority priority, boolean canceled, Class<T> type, Consumer<T> consumer) {
        addConsumer(priority, canceled, type, consumer, true, filter);
    }

    private <T extends Event> void addConsumer(EventPriority priority, boolean canceled, Class<T> type,
                                               Consumer<T> consumer, boolean generic, Class<?> filter) {
        Objects.requireNonNull(consumer);
        if (!baseType.isAssignableFrom(type) || !Event.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("Listener for event " + type + " takes an argument that is not a subtype of the base type " + baseType);
        }
        IEventListener listener = new ConsumerListener(consumer, canceled, filter, generic);
        registerNative(consumer, type, listener, priority);
    }

    private static final class ConsumerListener implements IEventListener {
        final Consumer<Event> callback;
        final boolean receive, generic;
        final Class<?> filter;

        @SuppressWarnings("unchecked")
        ConsumerListener(Consumer<?> c, boolean receive, Class<?> filter, boolean generic) {
            callback = (Consumer<Event>) c;
            this.receive = receive;
            this.generic = generic;
            this.filter = filter;
        }

        @Override
        public void invoke(Event event) {
            if (generic && ((IGenericEvent<?>) event).getGenericType() != filter) return;
            if (receive || !event.isCancelable() || !event.isCanceled()) callback.accept(event);
        }

        @Override
        public String listenerName() {
            return callback.getClass().getName();
        }
    }

    EventState state(Class<?> type) {
        return states.get(type);
    }

    void checkType(Event event) {
        if (!baseType.isInstance(event)) {
            throw new IllegalArgumentException("Cannot post event of type " + event.getClass().getSimpleName()
                    + " to this event. Must match type: " + baseType.getSimpleName());
        }
    }

    @Override public boolean post(Event event) {
        if (shutdown) return false;
        if (CHECK_TYPES) checkType(event);
        return dispatch(event, state(event.getClass()));
    }

    @Override public boolean post(Event event, IEventBusInvokeDispatcher invoker) {
        if (shutdown) return false;
        if (CHECK_TYPES) checkType(event);
        return dispatchWrapped(event, state(event.getClass()), invoker);
    }

    static boolean dispatch(Event event, EventState state) {
        Snapshot snapshot = state.current(event.getListenerList());
        if (snapshot.mode == Snapshot.WARMUP) snapshot = snapshot.warmup(state);
        try {
            if (snapshot.mode == Snapshot.GENERATED) snapshot.dispatcher.dispatch(event);
            else if (snapshot.mode != Snapshot.EMPTY) state.owner.loop(snapshot.original, event);
        } catch (Dispatcher.Failure failure) {
            state.owner.handleFailure(event, snapshot.original, failure);
        }
        return event.isCanceled();
    }

    static boolean dispatchWrapped(Event event, EventState state, IEventBusInvokeDispatcher invoker) {
        Snapshot snapshot = state.current(event.getListenerList());
        try {
            if (snapshot.mode == Snapshot.GENERATED) snapshot.dispatcher.dispatchWrapped(event, invoker);
            else if (snapshot.mode != Snapshot.EMPTY) state.owner.loopWrapped(snapshot.original, event, invoker);
        } catch (Dispatcher.Failure failure) {
            state.owner.handleFailure(event, snapshot.original, failure);
        }
        return event.isCanceled();
    }

    private void handleFailure(Event event, IEventListener[] original, Dispatcher.Failure failure) {
        exceptionHandler.handleException(this, event, original, failure.index, failure.getCause());
        FastEventBus.raise(failure.getCause());
    }

    @Override public void handleException(IEventBus bus, Event event, IEventListener[] original, int index, Throwable cause) {
        LOGGER.error(() -> new EventBusErrorMessage(event, index, original, cause));
    }

    private void loop(IEventListener[] listeners, Event event) {
        if (!trackPhases) {
            loopWithoutPhases(listeners, event);
            return;
        }
        int i = 0;
        try {
            for (int length = listeners.length; i < length; i++) listeners[i].invoke(event);
        } catch (Throwable thrown) {
            throw new Dispatcher.Failure(thrown, i);
        }
    }

    private static void loopWithoutPhases(IEventListener[] listeners, Event event) {
        int i = 0;
        try {
            for (int length = listeners.length; i < length; i++) {
                IEventListener listener = listeners[i];
                if (!(listener instanceof EventPriority)) listener.invoke(event);
            }
        } catch (Throwable thrown) {
            throw new Dispatcher.Failure(thrown, i);
        }
    }

    private void loopWrapped(IEventListener[] listeners, Event event, IEventBusInvokeDispatcher invoker) {
        int i = 0;
        try {
            final int length = listeners.length;
            if (trackPhases) {
                for (; i < length; i++) invoker.invoke(listeners[i], event);
            } else {
                for (; i < length; i++) {
                    IEventListener listener = listeners[i];
                    if (!(listener instanceof EventPriority)) invoker.invoke(listener, event);
                }
            }
        } catch (Throwable thrown) {
            throw new Dispatcher.Failure(thrown, i);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void raise(Throwable throwable) throws E { throw (E) throwable; }

    static final class Snapshot {
        static final byte EMPTY = 0, GENERATED = 1, WARMUP = 2, LOOP = 3;
        private static final int THRESHOLD = 100;
        private static final AtomicIntegerFieldUpdater<Snapshot> CALLS =
                AtomicIntegerFieldUpdater.newUpdater(Snapshot.class, "calls");
        private volatile int calls;
        final byte mode;
        final IEventListener[] original;
        final Dispatcher dispatcher;

        Snapshot(IEventListener[] original, byte mode, Dispatcher dispatcher) {
            this.original = original;
            this.mode = mode;
            this.dispatcher = dispatcher;
        }

        Snapshot warmup(EventState state) {
            if (CALLS.incrementAndGet(this) != THRESHOLD || state.snapshot != this) return this;
            FastEventBus bus = state.owner;
            Dispatcher compiled = null;
            try {
                DispatchGen.Target[] targets = new DispatchGen.Target[original.length];
                for (int i = 0; i < original.length; i++) {
                    if (original[i] instanceof ConsumerListener) {
                        ConsumerListener listener = (ConsumerListener) original[i];
                        if (!listener.generic || listener.filter != null)
                            targets[i] = new DispatchGen.Target(listener.callback, listener.receive, listener.filter);
                    }
                }
                compiled = DispatchGen.create(original, bus.trackPhases, targets, state.mayCancel);
            } catch (RuntimeException | LinkageError failure) {
                LOGGER.warn("[FastEvents] Cannot generate dispatcher for {}; using listener loop", state.type, failure);
            }
            Snapshot next = new Snapshot(original, compiled == null ? LOOP : GENERATED, compiled);
            int active;
            long total;
            synchronized (bus) {
                if (compiled != null) bus.generatedDispatchers++;
                if (state.snapshot == this) {
                    if (compiled != null) bus.activeDispatchers++;
                    state.snapshot = next;
                }
                active = bus.activeDispatchers;
                total = bus.generatedDispatchers;
            }
            if (compiled != null) {
                int listenerCount = 0;
                for (IEventListener listener : original) {
                    if (!(listener instanceof EventPriority)) listenerCount++;
                }
                LOGGER.info("[FastEvents] Generated {} for {} (listeners={}, active={}, total={})",
                        compiled.getClass().getName(), state.type.getName(), listenerCount, active, total);
            }
            // This post still owns its original listener array even if a mutation won the race.
            return next;
        }
    }

    static final class EventState {
        private static final long WINDOW = 60_000_000_000L;
        final FastEventBus owner;
        final Class<?> type;
        final int busId;
        volatile Snapshot snapshot;
        int invalidationCount;
        final boolean mayCancel;
        long older, previous;
        boolean permanentFallback;

        EventState(FastEventBus owner, Class<?> type) {
            this.busId = owner.busId;
            this.mayCancel = mayCancel(type);
            this.owner = owner;
            this.type = type;
        }

        // EventBus 4/5 Event.isCancelable() is constant false. Overrides can vary even within one post.
        private static boolean mayCancel(Class<?> type) {
            try {
                return type.getMethod("isCancelable").getDeclaringClass() != Event.class;
            } catch (NoSuchMethodException | SecurityException unknown) {
                return true;
            }
        }

        Snapshot current(ListenerList list) {
            Snapshot cached = snapshot;
            // Forge replaces the listener array on changes, including inherited registrations.
            if (cached != null && cached.original == list.getListeners(busId)) return cached;
            return refresh(list);
        }

        Snapshot refresh(ListenerList list) {
            synchronized (owner) {
                // An unregister may have cleared the snapshot while this post waited.
                IEventListener[] original = list.getListeners(busId);
                Snapshot current = snapshot;
                if (current != null) {
                    if (current.original == original) return current;
                    release(current);
                }
                for (IEventListener listener : original) {
                    if (listener instanceof EventPriority) continue;
                    owner.track(listener, this);
                }
                byte mode = original.length == 0 ? Snapshot.EMPTY : permanentFallback ? Snapshot.LOOP : Snapshot.WARMUP;
                return snapshot = new Snapshot(original, mode, null);
            }
        }

        private void invalidate() {
            Snapshot current = snapshot;
            snapshot = null;
            release(current);
        }

        private void release(Snapshot current) {
            for (IEventListener listener : current.original) {
                if (listener instanceof EventPriority) continue;
                Object states = owner.dependents.get(listener);
                if (states == this) owner.dependents.remove(listener);
                else if (states instanceof ReferenceOpenHashSet<?>) {
                    ReferenceOpenHashSet<?> shared = (ReferenceOpenHashSet<?>) states;
                    if (shared.remove(this) && shared.isEmpty()) owner.dependents.remove(listener);
                }
            }
            if (current.mode != Snapshot.GENERATED) return;
            owner.activeDispatchers--;
            long now = System.nanoTime();
            if (invalidationCount >= 2 && now - older <= WINDOW) permanentFallback = true;
            older = previous;
            previous = now;
            invalidationCount++;
        }
    }
}
