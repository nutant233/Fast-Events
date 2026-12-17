package io.github.nutant.fastevents;

import java.util.HashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.jodah.typetools.TypeResolver;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.BusBuilderImpl;
import net.minecraftforge.eventbus.ClassLoaderFactory;
import net.minecraftforge.eventbus.EventBusErrorMessage;
import net.minecraftforge.eventbus.IEventListenerFactory;
import net.minecraftforge.eventbus.ModLauncherFactory;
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

/** The single global Forge bus. Registration and snapshot publication share mutationLock. */
public final class FastEventBus extends EventBus {
    private static final Logger LOGGER = LogManager.getLogger("FastEvents");
    private static final EventPriority[] PRIORITIES = EventPriority.values();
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
    private final Object mutationLock = new Object();
    private final ConcurrentHashMap<Class<?>, EventState> states = new ConcurrentHashMap<>();
    // Only accessed under mutationLock. The chain is for removal, not dispatch order.
    private final HashMap<Object, Registration> registrations = new HashMap<>();
    private final IEventListenerFactory factory;
    private final IEventExceptionHandler exceptionHandler;
    private final Class<?> baseType;
    private final EnumSet<EventPriority> phases;
    int activeDispatchers;
    long generatedDispatchers;

    @SuppressWarnings("unchecked")
    private FastEventBus(BusBuilderImpl builder) {
        super(builder);
        try {
            shutdown = (boolean) config(builder, "startShutdown");
            baseType = (Class<?>) config(builder, "markerType");
            exceptionHandler = (IEventExceptionHandler) config(builder, "exceptionHandler");
            factory = (boolean) config(builder, "modLauncher") ? new ModLauncherFactory() : new ClassLoaderFactory();
            phases = !(boolean) config(builder, "trackPhases") ? EnumSet.noneOf(EventPriority.class) : configuredPhases(builder);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read Forge builder settings", error);
        }
    }

    private static Object config(BusBuilderImpl builder, String name) throws ReflectiveOperationException {
        var field = BusBuilderImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(builder);
    }

    @SuppressWarnings("unchecked")
    private static EnumSet<EventPriority> configuredPhases(BusBuilderImpl builder) throws ReflectiveOperationException {
        try {
            return ((EnumSet<EventPriority>) config(builder, "phasesToTrack")).clone();
        } catch (NoSuchFieldException olderForge) {
            return EnumSet.allOf(EventPriority.class);
        }
    }

    public static IEventBus build(BusBuilder builder) {
        return FastDispatch.BUS = new FastEventBus((BusBuilderImpl) builder);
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
            boolean statics = target instanceof Class<?>;
            Class<?> owner = statics ? (Class<?>) target : target.getClass();
            for (Method method : owner.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) != statics) continue;
                Method subscriber = method;
                if (!method.isAnnotationPresent(SubscribeEvent.class)) {
                    if (statics || method.getDeclaringClass() == Object.class) continue;
                    subscriber = inherited(owner, method);
                    if (subscriber == null) continue;
                }
                if (subscriber.getParameterCount() != 1) throw new IllegalArgumentException("Expected one event parameter: " + subscriber);
                Class<?> type = subscriber.getParameterTypes()[0];
                checkType(type);
                try {
                    var handler = new ASMEventHandler(factory, target, subscriber, IGenericEvent.class.isAssignableFrom(type));
                    add(target, type, handler.getPriority(), handler, null);
                } catch (ReflectiveOperationException error) {
                    LOGGER.error("Cannot register {}", subscriber, error);
                }
            }
        }
    }

    private static Method inherited(Class<?> type, Method method) {
        if (type == null || type == Object.class) return null;
        try {
            Method candidate = type.getDeclaredMethod(method.getName(), method.getParameterTypes());
            if (Modifier.isPublic(candidate.getModifiers()) && !Modifier.isStatic(candidate.getModifiers())
                    && candidate.isAnnotationPresent(SubscribeEvent.class)) return candidate;
        } catch (NoSuchMethodException ignored) { }
        Method parent = inherited(type.getSuperclass(), method);
        if (parent != null) return parent;
        for (Class<?> iface : type.getInterfaces()) {
            Method found = inherited(iface, method);
            if (found != null) return found;
        }
        return null;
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

    @Override public <T extends Event> void addListener(Consumer<T> c) { addListener(EventPriority.NORMAL, false, c); }
    @Override public <T extends Event> void addListener(EventPriority p, Consumer<T> c) { addListener(p, false, c); }
    @Override public <T extends Event> void addListener(EventPriority p, boolean receive, Consumer<T> c) {
        addListener(p, receive, infer(c), c);
    }
    @Override public <T extends Event> void addListener(EventPriority p, boolean receive, Class<T> type, Consumer<T> c) {
        if (GenericEvent.class.isAssignableFrom(type)) throw new IllegalArgumentException("Use addGenericListener for " + type);
        consumer(type, p, receive, c, null, false);
    }
    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, Consumer<T> c) {
        addGenericListener(filter, EventPriority.NORMAL, false, c);
    }
    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, Consumer<T> c) {
        addGenericListener(filter, p, false, c);
    }
    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, boolean receive, Consumer<T> c) {
        addGenericListener(filter, p, receive, infer(c), c);
    }
    @Override public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> filter, EventPriority p, boolean receive, Class<T> type, Consumer<T> c) {
        consumer(type, p, receive, c, filter, true);
    }

    private void consumer(Class<?> type, EventPriority priority, boolean receive, Consumer<?> c, Class<?> filter, boolean generic) {
        checkType(type);
        ConsumerListener listener = new ConsumerListener(Objects.requireNonNull(c), receive, filter, generic);
        IEventListener wrapper = NamedEventListener.DEBUG ? new NamedEventListener(listener, c.getClass().getName()) : listener;
        synchronized (mutationLock) {
            add(c, type, priority, wrapper, generic && filter == null ? null : new DispatchGen.Target(c, receive, filter));
        }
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
        @Override public void invoke(Event event) {
            if (generic && ((IGenericEvent<?>) event).getGenericType() != filter) return;
            if (receive || !event.isCanceled()) callback.accept(event);
        }
        @Override public String listenerName() { return callback.getClass().getName(); }
    }

    private static final class Registration {
        final EventState state;
        final int priority;
        final IEventListener listener;
        final DispatchGen.Target direct;
        Registration previous;

        Registration(EventState state, int priority, IEventListener listener, DispatchGen.Target direct) {
            this.state = state;
            this.priority = priority;
            this.listener = listener;
            this.direct = direct;
        }
    }

    private void add(Object target, Class<?> type, EventPriority priority, IEventListener listener, DispatchGen.Target direct) {
        EventState state = stateFor(type);
        int index = priority.ordinal();
        Registration record = new Registration(state, index, listener, direct);
        registerNative(target, type, listener, priority);
        if (state.priorities[index] == null) state.priorities[index] = new LinkedHashMap<>();
        state.priorities[index].put(listener, record);
        record.previous = registrations.put(target, record);
        state.invalidate(null);
    }

    @Override public void unregister(Object target) {
        synchronized (mutationLock) {
            Registration first = registrations.remove(Objects.requireNonNull(target));
            if (first == null) return;
            super.unregister(target);
            ReferenceOpenHashSet<EventState> visited = first.previous == null ? null : new ReferenceOpenHashSet<>(4);
            for (Registration record = first; record != null; record = record.previous) {
                EventState state = record.state;
                var bucket = state.priorities[record.priority];
                bucket.remove(record.listener);
                if (bucket.isEmpty()) state.priorities[record.priority] = null;
                state.invalidate(visited);
            }
        }
    }

    EventState stateFor(Class<?> type) {
        EventState cached = states.get(type);
        if (cached != null) return cached;
        synchronized (mutationLock) {
            cached = states.get(type);
            if (cached != null) return cached;
            EventState parent = type == Event.class ? null : stateFor(type.getSuperclass());
            EventState created = new EventState(this, type, parent);
            if (parent != null) parent.children.add(created);
            states.put(type, created);
            return created;
        }
    }

    @Override public boolean post(Event event) {
        return !shutdown && dispatch(event, stateFor(event.getClass()));
    }

    @Override public boolean post(Event event, IEventBusInvokeDispatcher invoker) {
        return !shutdown && dispatchWrapped(event, invoker, stateFor(event.getClass()));
    }

    @Override public void handleException(IEventBus bus, Event event, IEventListener[] listeners, int index, Throwable thrown) {
        LOGGER.error(() -> new EventBusErrorMessage(event, index, listeners, thrown));
    }

    static boolean dispatch(Event event, EventState state) {
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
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

    static boolean dispatchWrapped(Event event, IEventBusInvokeDispatcher invoker, EventState state) {
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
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
        final DispatchGen.Target[] targets;
        final IEventListener[] original;
        final Dispatcher dispatcher;
        volatile int postCount;

        Snapshot(EventState state, IEventListener[] original, DispatchGen.Target[] targets) {
            this.original = original;
            this.targets = targets;
            mode = original.length == 0 ? EMPTY : state.permanentFallback ? LOOP : WARMUP;
            dispatcher = null;
        }

        private Snapshot(Snapshot source, Dispatcher compiled) {
            original = source.original;
            targets = null;
            dispatcher = compiled;
            mode = compiled == null ? LOOP : GENERATED;
            postCount = THRESHOLD;
        }

        boolean warmup(Event event, EventState state) {
            if (POSTS.incrementAndGet(this) == THRESHOLD && state.snapshot == this) {
                Dispatcher compiled = null;
                try {
                    compiled = DispatchGen.create(original, targets, state.cancellable);
                } catch (RuntimeException | LinkageError failure) {
                    LOGGER.warn("[FastEvents] Cannot generate dispatcher for {}; using listener loop", state.type, failure);
                }
                FastEventBus bus = state.owner;
                int active;
                long total;
                synchronized (bus.mutationLock) {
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
        final EventState parent;
        final boolean cancellable;
        @SuppressWarnings("unchecked")
        final LinkedHashMap<IEventListener, Registration>[] priorities =
                (LinkedHashMap<IEventListener, Registration>[]) new LinkedHashMap<?, ?>[PRIORITIES.length];
        final List<EventState> children = new ArrayList<>();
        volatile Snapshot snapshot;
        int generationCount, invalidationCount;
        long older, previous;
        boolean permanentFallback;

        EventState(FastEventBus owner, Class<?> type, EventState parent) {
            this.parent = parent;
            this.cancellable = cancellable(type);
            this.owner = owner;
            this.type = type;
        }

        void invalidate(Set<EventState> visited) {
            if (visited != null && !visited.add(this)) return;
            Snapshot current = snapshot;
            if (current != null && current.mode == Snapshot.GENERATED) {
                owner.activeDispatchers--;
                long now = System.nanoTime();
                if (invalidationCount >= 2 && now - older <= WINDOW) permanentFallback = true;
                older = previous;
                previous = now;
                invalidationCount++;
            }
            snapshot = null;
            for (EventState child : children) child.invalidate(visited);
        }

        Snapshot resolve() {
            synchronized (owner.mutationLock) {
                Snapshot cached = snapshot;
                if (cached != null) return cached;
                var ordered = new ArrayList<IEventListener>();
                var targets = new ArrayList<DispatchGen.Target>();
                for (EventPriority priority : PRIORITIES) {
                    int start = ordered.size();
                    for (EventState level = this; level != null; level = level.parent) {
                        var bucket = level.priorities[priority.ordinal()];
                        if (bucket == null) continue;
                        if (ordered.size() == start && owner.phases.contains(priority)) {
                            ordered.add(priority);
                            targets.add(null);
                        }
                        for (Registration record : bucket.values()) {
                            ordered.add(record.listener);
                            targets.add(record.direct);
                        }
                    }
                }
                return snapshot = new Snapshot(this, ordered.toArray(IEventListener[]::new), targets.toArray(DispatchGen.Target[]::new));
            }
        }
    }
}
