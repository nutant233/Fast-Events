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

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.jodah.typetools.TypeResolver;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.EventBusErrorMessage;
import net.minecraftforge.eventbus.NamedEventListener;
import net.minecraftforge.eventbus.api.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.Consumer;

/** Registration, snapshots and generation belong to this bus, including for inherited events. */
public final class FastEventBus extends EventBus {
    private static final Logger LOGGER = LogManager.getLogger("FastEvents");
    static final boolean CHECK_TYPES = Boolean.getBoolean("eventbus.checkTypesOnDispatch");
    private static final EventPriority[] PRIORITIES = EventPriority.values();
    private final Object mutationLock = new Object();
    private final ConcurrentHashMap<Class<?>, EventState> states = new ConcurrentHashMap<>();
    // Only accessed under mutationLock. The chain is for removal, not dispatch order.
    private final Object2ObjectOpenHashMap<Object, Registration> registrations = new Object2ObjectOpenHashMap<>(128);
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

    FastEventBus(BusBuilder builder) {
        super(builder);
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
        synchronized (mutationLock) { return activeDispatchers; }
    }

    @Override public synchronized void start() {
        super.start();
        shutdown = false;
    }
    @Override public synchronized void shutdown() {
        super.shutdown();
        shutdown = true;
    }

    @Override public void register(Object target) {
        Objects.requireNonNull(target);
        synchronized (mutationLock) {
            if (registrations.containsKey(target)) return;
            if (target instanceof Class<?>) registerClass((Class<?>) target);
            else registerObject(target);
        }
    }

    private void registerClass(final Class<?> clazz) {
        Arrays.stream(clazz.getMethods()).
                filter(m->Modifier.isStatic(m.getModifiers())).
                filter(m->m.isAnnotationPresent(SubscribeEvent.class)).
                forEach(m->registerListener(clazz, m, m));
    }

    private Optional<Method> getDeclMethod(final Class<?> clz, final Method in) {
        try {
            return Optional.of(clz.getDeclaredMethod(in.getName(), in.getParameterTypes()));
        } catch (NoSuchMethodException nse) {
            return Optional.empty();
        }

    }
    private void registerObject(final Object obj) {
        final HashSet<Class<?>> classes = new HashSet<>();
        typesFor(obj.getClass(), classes);
        Arrays.stream(obj.getClass().getMethods()).
                filter(m->!Modifier.isStatic(m.getModifiers())).
                forEach(m -> classes.stream().
                        map(c->getDeclMethod(c, m)).
                        filter(rm -> rm.isPresent() && rm.get().isAnnotationPresent(SubscribeEvent.class)).
                        findFirst().
                        ifPresent(rm->registerListener(obj, m, rm.get())));
    }


    private void typesFor(final Class<?> clz, final Set<Class<?>> visited) {
        if (clz.getSuperclass() == null) return;
        typesFor(clz.getSuperclass(),visited);
        Arrays.stream(clz.getInterfaces()).forEach(i->typesFor(i, visited));
        visited.add(clz);
    }

    private void registerListener(final Object target, final Method method, final Method real) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        if (parameterTypes.length != 1)
        {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation. " +
                    "It has " + parameterTypes.length + " arguments, " +
                    "but event handler methods require a single argument only."
            );
        }

        Class<?> eventType = parameterTypes[0];

        if (!Event.class.isAssignableFrom(eventType))
        {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, " +
                            "but takes an argument that is not an Event subtype : " + eventType);
        }
        if (baseType != Event.class && !baseType.isAssignableFrom(eventType))
        {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, " +
                            "but takes an argument that is not a subtype of the base type " + baseType + ": " + eventType);
        }

        try {
            ASMEventHandler asm = new ASMEventHandler(target, real, IGenericEvent.class.isAssignableFrom(eventType));
            add(target, eventType, asm.getPriority(), asm, null);
        } catch (ReflectiveOperationException failure) {
            LOGGER.error("Error registering event handler: {} {}", eventType, real, failure);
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

    @SuppressWarnings("unchecked")
    private <T extends Event> void addConsumer(EventPriority priority, boolean canceled, Class<T> type,
                                               Consumer<T> consumer, boolean generic, Class<?> filter) {
        Objects.requireNonNull(consumer);
        if (!baseType.isAssignableFrom(type) || !Event.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("Listener for event " + type + " takes an argument that is not a subtype of the base type " + baseType);
        }
        IEventListener listener = event -> {
            if (generic && ((IGenericEvent<?>) event).getGenericType() != filter) return;
            if (canceled || !event.isCancelable() || !event.isCanceled()) consumer.accept((T) event);
        };
        if (NamedEventListener.DEBUG) listener = new NamedEventListener(listener, consumer.getClass().getName());
        // A null generic filter matches only null, whereas an ordinary target has no filter.
        DispatchGen.Target direct = generic && filter == null ? null : new DispatchGen.Target(consumer, canceled, filter);
        synchronized (mutationLock) {
            add(consumer, type, priority, listener, direct);
        }
    }

    private static final class Registration {
        final EventState state;
        final EventPriority priority;
        final IEventListener listener;
        final DispatchGen.Target direct;
        Registration previous;

        Registration(EventState state, EventPriority priority, IEventListener listener, DispatchGen.Target direct) {
            this.state = state;
            this.priority = priority;
            this.listener = listener;
            this.direct = direct;
        }
    }

    // mutationLock covers both indexes. Each addition is individually visible even if a later method is invalid.
    private void add(Object target, Class<?> type, EventPriority priority, IEventListener listener, DispatchGen.Target direct) {
        EventState state = state(type);
        Registration record = new Registration(state, Objects.requireNonNull(priority), listener, direct);
        registerNative(target, type, listener, priority);
        record.previous = registrations.put(target, record);
        state.buckets.computeIfAbsent(priority, key -> new LinkedHashSet<>()).add(record);
        state.invalidate(null);
    }

    @Override public void unregister(Object target) {
        Objects.requireNonNull(target);
        synchronized (mutationLock) {
            Registration first = registrations.remove(target);
            if (first == null) return;
            super.unregister(target);
            ReferenceOpenHashSet<EventState> visited = first.previous == null ? null : new ReferenceOpenHashSet<>(4);
            for (Registration record = first; record != null; record = record.previous) {
                EventState state = record.state;
                Set<Registration> bucket = state.buckets.get(record.priority);
                bucket.remove(record);
                if (bucket.isEmpty()) state.buckets.remove(record.priority);
                state.invalidate(visited);
            }
        }
    }

    EventState state(Class<?> type) {
        EventState cached = states.get(type);
        if (cached != null) return cached;
        synchronized (mutationLock) {
            cached = states.get(type);
            if (cached != null) return cached;
            EventState parent = type == Event.class ? null : state(type.getSuperclass());
            EventState created = new EventState(this, type, parent);
            if (parent != null) parent.children.add(created);
            states.put(type, created);
            return created;
        }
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
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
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
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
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

        private final DispatchGen.Target[] targets;

        Snapshot(IEventListener[] original, byte mode, Dispatcher dispatcher, DispatchGen.Target[] targets) {
            this.targets = targets;
            this.original = original;
            this.mode = mode;
            this.dispatcher = dispatcher;
        }

        Snapshot warmup(EventState state) {
            if (CALLS.incrementAndGet(this) != THRESHOLD || state.snapshot != this) return this;
            FastEventBus bus = state.owner;
            Dispatcher compiled = null;
            try {
                compiled = DispatchGen.create(original, bus.trackPhases, targets, state.mayCancel);
            } catch (RuntimeException | LinkageError failure) {
                LOGGER.warn("[FastEvents] Cannot generate dispatcher for {}; using listener loop", state.type, failure);
            }
            Snapshot next = new Snapshot(original, compiled == null ? LOOP : GENERATED, compiled, null);
            int active;
            long total;
            synchronized (bus.mutationLock) {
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
        final EventState parent;
        final boolean mayCancel;
        final List<EventState> children = new ArrayList<>();
        final EnumMap<EventPriority, Set<Registration>> buckets = new EnumMap<>(EventPriority.class);
        private long previous, older;
        private int invalidations;
        private boolean loopOnly;
        volatile Snapshot snapshot;

        EventState(FastEventBus owner, Class<?> type, EventState parent) {
            this.parent = parent;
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

        void invalidate(Set<EventState> visited) {
            if (visited != null && !visited.add(this)) return;
            if (snapshot != null && snapshot.mode == Snapshot.GENERATED) {
                owner.activeDispatchers--;
                long now = System.nanoTime();
                if (invalidations >= 2 && now - older <= WINDOW) loopOnly = true;
                older = previous;
                previous = now;
                invalidations++;
            }
            snapshot = null;
            for (EventState child : children) child.invalidate(visited);
        }

        Snapshot resolve() {
            synchronized (owner.mutationLock) {
                Snapshot cached = snapshot;
                if (cached != null) return cached;
                List<IEventListener> original = new ArrayList<>();
                List<DispatchGen.Target> targets = new ArrayList<>();
                for (EventPriority priority : PRIORITIES) {
                    int start = original.size();
                    // Forge keeps markers even without phase tracking, and visits subclasses first.
                    for (EventState state = this; state != null; state = state.parent) {
                        Set<Registration> bucket = state.buckets.get(priority);
                        if (bucket == null) continue;
                        if (original.size() == start) {
                            original.add(priority);
                            targets.add(null);
                        }
                        for (Registration record : bucket) {
                            original.add(record.listener);
                            targets.add(record.direct);
                        }
                    }
                }
                byte mode = original.isEmpty() ? Snapshot.EMPTY : loopOnly ? Snapshot.LOOP : Snapshot.WARMUP;
                return snapshot = new Snapshot(original.toArray(new IEventListener[0]), mode, null,
                        mode == Snapshot.WARMUP ? targets.toArray(new DispatchGen.Target[0]) : null);
            }
        }
    }
}
