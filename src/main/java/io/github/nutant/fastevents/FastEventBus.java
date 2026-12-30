package io.github.nutant.fastevents;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.jodah.typetools.TypeResolver;
import net.minecraftforge.eventbus.*;
import net.minecraftforge.eventbus.api.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.Consumer;

public final class FastEventBus extends EventBus {
    private static final Logger LOGGER = LogManager.getLogger("FastEvents");
    static volatile boolean shutdown;
    private final int busId;
    private final MethodHandle addToListeners;
    private final ConcurrentHashMap<Object, List<IEventListener>> registrations;
    // Only inherited listeners normally appear in more than one event's snapshot.
    private final Reference2ObjectOpenHashMap<IEventListener, Object> dependents = new Reference2ObjectOpenHashMap<>();
    private final ClassValue<EventState> states = new ClassValue<>() {
        @Override
        protected EventState computeValue(Class<?> type) {
            return new EventState(FastEventBus.this, type);
        }
    };
    private final IEventExceptionHandler exceptionHandler;
    private final Class<?> baseType;
    int activeDispatchers;
    long generatedDispatchers;

    @SuppressWarnings("unchecked")
    private FastEventBus(BusBuilderImpl builder) {
        super(builder);
        try {
            var lookup = MethodHandles.privateLookupIn(EventBus.class, MethodHandles.lookup());
            busId = (int) lookup.findVarHandle(EventBus.class, "busID", int.class).get(this);
            registrations = (ConcurrentHashMap<Object, List<IEventListener>>)
                    lookup.findVarHandle(EventBus.class, "listeners", ConcurrentHashMap.class).get(this);
            addToListeners = lookup.findVirtual(EventBus.class, "addToListeners",
                    MethodType.methodType(void.class, Object.class, Class.class, IEventListener.class, EventPriority.class))
                    .bindTo(this);
            shutdown = (boolean) config(builder, "startShutdown");
            baseType = (Class<?>) config(builder, "markerType");
            exceptionHandler = (IEventExceptionHandler) config(builder, "exceptionHandler");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read Forge builder settings", error);
        }
    }

    private static Object config(BusBuilderImpl builder, String name) throws ReflectiveOperationException {
        var field = BusBuilderImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(builder);
    }

    public static IEventBus build(BusBuilder builder) {
        return FastDispatch.BUS = new FastEventBus((BusBuilderImpl) builder);
    }

    @Override
    public void start() {
        super.start();
        shutdown = false;
    }

    @Override
    public void shutdown() {
        super.shutdown();
        shutdown = true;
    }

    @Override
    public void unregister(Object target) {
        var removed = registrations.remove(target);
        if (removed == null) return;
        for (var listener : removed) {
            ListenerList.unregisterAll(busId, listener);
            synchronized (this) {
                var affected = dependents.remove(listener);
                if (affected instanceof EventState single) {
                    single.invalidate();
                } else if (affected instanceof ReferenceOpenHashSet<?> shared) {
                    for (var state : shared) ((EventState) state).invalidate();
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void track(IEventListener listener, EventState state) {
        Object previous = dependents.putIfAbsent(listener, state);
        if (previous == null || previous == state) return;
        if (previous instanceof EventState first) {
            var shared = new ReferenceOpenHashSet<EventState>(2);
            shared.add(first);
            shared.add(state);
            dependents.put(listener, shared);
        } else {
            ((ReferenceOpenHashSet<EventState>) previous).add(state);
        }
    }

    private void checkType(Class<?> type) {
        if (!Event.class.isAssignableFrom(type) || !baseType.isAssignableFrom(type))
            throw new IllegalArgumentException("Unsupported event type: " + type.getName());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Event> Class<T> infer(Consumer<T> listener) {
        Class<?> type = TypeResolver.resolveRawArgument(Consumer.class, listener.getClass());
        if (type == TypeResolver.Unknown.class) throw new IllegalStateException("Cannot infer event type: " + listener);
        return (Class<T>) type;
    }

    @Override
    public <T extends Event> void addListener(Consumer<T> c) {
        addListener(EventPriority.NORMAL, false, c);
    }

    @Override
    public <T extends Event> void addListener(EventPriority p, Consumer<T> c) {
        addListener(p, false, c);
    }

    @Override
    public <T extends Event> void addListener(EventPriority p, boolean receive, Consumer<T> c) {
        addListener(p, receive, infer(c), c);
    }

    @Override
    public <T extends Event> void addListener(EventPriority p, boolean receive, Class<T> type, Consumer<T> c) {
        if (GenericEvent.class.isAssignableFrom(type))
            throw new IllegalArgumentException("Use addGenericListener for " + type);
        consumer(type, p, receive, c, null, false);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, Consumer<T> c) {
        addGenericListener(filter, EventPriority.NORMAL, false, c);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, Consumer<T> c) {
        addGenericListener(filter, p, false, c);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, boolean receive, Consumer<T> c) {
        addGenericListener(filter, p, receive, infer(c), c);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, boolean receive, Class<T> type, Consumer<T> c) {
        consumer(type, p, receive, c, filter, true);
    }

    private void consumer(Class<?> type, EventPriority priority, boolean receive, Consumer<?> c, Class<?> filter, boolean generic) {
        checkType(type);
        ConsumerListener listener = new ConsumerListener(Objects.requireNonNull(c), receive, filter, generic);
        IEventListener wrapper = NamedEventListener.DEBUG ? new NamedEventListener(listener, c.getClass().getName()) : listener;
        // Keep the Consumer accessible to DispatchGen while Forge owns registration and removal.
        try {
            addToListeners.invokeExact((Object) c, type, wrapper, priority);
        } catch (Throwable error) {
            FastEventBus.<RuntimeException>rethrow(error);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void rethrow(Throwable error) throws E {
        throw (E) error;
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
            if (receive || !event.isCanceled()) callback.accept(event);
        }

        @Override
        public String listenerName() {
            return callback.getClass().getName();
        }
    }

    EventState stateFor(Class<?> type) {
        return states.get(type);
    }

    EventState stateFor(Class<?> type, ListenerList list) {
        return list instanceof CachedListenerList cached ? cached.stateFor(this, type) : states.get(type);
    }

    @Override
    public boolean post(Event event) {
        if (shutdown) return false;
        ListenerList list = event.getListenerList();
        return dispatch(event, stateFor(event.getClass(), list), list);
    }

    @Override
    public boolean post(Event event, IEventBusInvokeDispatcher invoker) {
        if (shutdown) return false;
        ListenerList list = event.getListenerList();
        return dispatchWrapped(event, invoker, stateFor(event.getClass(), list), list);
    }

    static boolean dispatch(Event event, EventState state, ListenerList list) {
        return dispatch(event, state, state.current(list));
    }

    static boolean dispatch(Event event, EventState state, Snapshot snapshot) {
        try {
            return switch (snapshot.mode) {
                case Snapshot.EMPTY -> event.isCanceled();
                case Snapshot.GENERATED -> snapshot.dispatcher.dispatch(event);
                case Snapshot.WARMUP -> snapshot.warmup(event, state);
                default -> snapshot.loop(event);
            };
        } catch (Dispatcher.Failure failure) {
            return state.owner.fail(event, snapshot, failure);
        }
    }

    static boolean dispatchWrapped(Event event, IEventBusInvokeDispatcher invoker, EventState state, ListenerList list) {
        Snapshot snapshot = state.current(list);
        try {
            return snapshot.mode == Snapshot.GENERATED
                    ? snapshot.dispatcher.dispatchAndCancelled(event, invoker) : snapshot.loopWrapped(event, invoker);
        } catch (Dispatcher.Failure failure) {
            return state.owner.fail(event, snapshot, failure);
        }
    }

    @SuppressWarnings("unchecked")
    private <E extends Throwable> boolean fail(Event event, Snapshot snapshot, Dispatcher.Failure failure) throws E {
        IEventExceptionHandler handler = exceptionHandler == null ? this : exceptionHandler;
        handler.handleException(this, event, snapshot.original, failure.index, failure.getCause());
        throw (E) failure.getCause();
    }

    static final class Snapshot {
        static final byte EMPTY = 0, GENERATED = 1, WARMUP = 2, LOOP = 3;
        private static final int THRESHOLD = 100;
        private static final AtomicIntegerFieldUpdater<Snapshot> POSTS =
                AtomicIntegerFieldUpdater.newUpdater(Snapshot.class, "postCount");
        final byte mode;
        final IEventListener[] original;
        final Dispatcher dispatcher;
        volatile int postCount;

        Snapshot(EventState state, IEventListener[] original) {
            this.original = original;
            mode = original.length == 0 ? EMPTY : state.permanentFallback ? LOOP : WARMUP;
            dispatcher = null;
        }

        private Snapshot(Snapshot source, Dispatcher compiled) {
            original = source.original;
            dispatcher = compiled;
            mode = compiled == null ? LOOP : GENERATED;
            postCount = THRESHOLD;
        }

        boolean warmup(Event event, EventState state) {
            if (POSTS.incrementAndGet(this) == THRESHOLD && state.snapshot == this) {
                Dispatcher compiled = null;
                try {
                    var targets = new DispatchGen.Target[original.length];
                    for (int i = 0; i < original.length; i++) {
                        if (original[i] instanceof ConsumerListener listener && (!listener.generic || listener.filter != null)) {
                            targets[i] = new DispatchGen.Target(listener.callback, listener.receive, listener.filter);
                        }
                    }
                    compiled = DispatchGen.create(original, targets, cancellable(state.type));
                } catch (RuntimeException | LinkageError failure) {
                    LOGGER.warn("[FastEvents] Cannot generate dispatcher for {}; using listener loop", state.type, failure);
                }
                FastEventBus bus = state.owner;
                int active;
                long total;
                synchronized (bus) {
                    if (state.snapshot == this) {
                        if (compiled != null) {
                            state.generationCount++;
                            bus.activeDispatchers++;
                        }
                        state.snapshot = new Snapshot(this, compiled);
                    }
                    if (compiled != null) bus.generatedDispatchers++;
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
                    return compiled.dispatch(event);
                }
            }
            return loop(event);
        }

        boolean loop(Event event) {
            IEventListener[] listeners = original;
            int i = 0;
            try {
                for (int length = listeners.length; i < length; i++) listeners[i].invoke(event);
            } catch (Throwable thrown) {
                throw new Dispatcher.Failure(thrown, i);
            }
            return event.isCanceled();
        }

        boolean loopWrapped(Event event, IEventBusInvokeDispatcher invoker) {
            int i = 0;
            try {
                for (int length = original.length; i < length; i++) invoker.invoke(original[i], event);
            } catch (Throwable thrown) {
                throw new Dispatcher.Failure(thrown, i);
            }
            return event.isCanceled();
        }
    }

    // The concrete class is known here, even for listeners inherited from a parent event.
    private static boolean cancellable(Class<?> type) {
        try {
            if (type.getMethod("isCancelable").getDeclaringClass() != Event.class
                    || type.getMethod("isCanceled").getDeclaringClass() != Event.class
                    || type.getMethod("setCanceled", boolean.class).getDeclaringClass() != Event.class) return true;
        } catch (NoSuchMethodException ignored) {
            return true;
        }
        for (Class<?> c = type; c != null && c != Event.class; c = c.getSuperclass()) {
            if (c.isAnnotationPresent(Cancelable.class)) return true;
        }
        return false;
    }

    static final class EventState {
        private static final long WINDOW = 60_000_000_000L;
        final FastEventBus owner;
        final Class<?> type;
        final int busId;
        volatile Snapshot snapshot;
        int generationCount, invalidationCount;
        long older, previous;
        boolean permanentFallback;

        EventState(FastEventBus owner, Class<?> type) {
            this.busId = owner.busId;
            this.owner = owner;
            this.type = type;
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
                for (var listener : original) {
                    if (listener instanceof EventPriority) continue;
                    owner.track(listener, this);
                }
                return snapshot = new Snapshot(this, original);
            }
        }

        private void invalidate() {
            var current = snapshot;
            snapshot = null;
            release(current);
        }

        private void release(Snapshot current) {
            for (var listener : current.original) {
                if (listener instanceof EventPriority) continue;
                var states = owner.dependents.get(listener);
                if (states == this) owner.dependents.remove(listener);
                else if (states instanceof ReferenceOpenHashSet<?> shared && shared.remove(this) && shared.isEmpty())
                    owner.dependents.remove(listener);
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
