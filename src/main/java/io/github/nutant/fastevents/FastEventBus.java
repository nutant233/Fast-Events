/*
 * Minecraft Forge
 * Copyright (c) 2016.
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation version 2.1
 * of the License.
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 * You should have received a copy of the GNU Lesser General Public
 * License along with this library; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301 USA
 */

package io.github.nutant.fastevents;

import net.neoforged.bus.BusBuilderImpl;
import net.neoforged.bus.ConsumerEventHandler;
import net.neoforged.bus.EventBusErrorMessage;
import net.neoforged.bus.SubscribeEventListener;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import net.neoforged.bus.IWrapperListener;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.jodah.typetools.TypeResolver;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.IEventClassChecker;
import net.neoforged.bus.api.IEventExceptionHandler;
import net.neoforged.bus.api.SubscribeEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.neoforged.bus.api.BusBuilder;
import org.jetbrains.annotations.Nullable;

public final class FastEventBus implements IEventExceptionHandler, IEventBus {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final int PRIORITY_COUNT = EventPriority.values().length;

    private final Object mutationLock = new Object();
    private final ConcurrentHashMap<Class<?>, EventState> states = new ConcurrentHashMap<>();
    private final java.util.HashMap<Object, List<Registration>> registrations = new java.util.HashMap<>();
    private final IEventExceptionHandler exceptionHandler;
    volatile boolean shutdown;

    private final IEventClassChecker classChecker;
    private final boolean allowPerPhasePost;

    /** Reads only builder configuration, once; never reads an EventBus instance. */
    public FastEventBus(final BusBuilderImpl builder) {
        try {
            exceptionHandler = (IEventExceptionHandler) config(builder, "exceptionHandler");
            shutdown = (boolean) config(builder, "startShutdown");
            classChecker = (IEventClassChecker) config(builder, "classChecker");
            allowPerPhasePost = (boolean) config(builder, "allowPerPhasePost");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Unsupported bus builder configuration", failure);
        }
    }

    private static Object config(BusBuilderImpl builder, String name) throws ReflectiveOperationException {
        var field = BusBuilderImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(builder);
    }

    public static IEventBus build(BusBuilder builder) {
        return new FastEventBus((BusBuilderImpl) builder);
    }

    @Override
    public void register(final Object target) {
        synchronized (mutationLock) { registerLocked(target); }
    }

    private void registerLocked(final Object target) {
        Objects.requireNonNull(target);
        if (registrations.containsKey(target)) {
            return;
        }

        Class<?> type = target.getClass();
        if (type == Method.class) {
            var method = (Method) target;
            if (!Modifier.isStatic(method.getModifiers())) {
                throw new IllegalArgumentException("register() was called with a Method that is not static: " + method);
            }
            if (!method.isAnnotationPresent(SubscribeEvent.class)) {
                throw new IllegalArgumentException("register() was called with a Method that is not annotated with @SubscribeEvent: " + method);
            }

            registerListener(method, method);

            return;
        }

        boolean isStatic = type == Class.class;
        Class<?> clazz = isStatic ? (Class<?>) target : type;

        checkSupertypes(clazz, clazz);

        int foundMethods = 0;
        for (Method method : clazz.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(SubscribeEvent.class)) {
                continue;
            }

            if (Modifier.isStatic(method.getModifiers()) == isStatic) {
                registerListener(target, method);
            } else {
                if (isStatic) {
                    throw new IllegalArgumentException("""
                            Expected @SubscribeEvent method %s to be static
                            because register() was called with a class type.
                            Either make the method static, or call register() with an instance of %s.
                            """.formatted(method, clazz));
                } else {
                    throw new IllegalArgumentException("""
                            Expected @SubscribeEvent method %s to NOT be static
                            because register() was called with an instance type.
                            Either make the method non-static, or call register(%s.class).
                            """.formatted(method, clazz.getSimpleName()));
                }
            }

            ++foundMethods;
        }

        if (foundMethods == 0) {
            throw new IllegalArgumentException("""
                    %s has no @SubscribeEvent methods, but register was called anyway.
                    The event bus only recognizes listener methods that have the @SubscribeEvent annotation.
                    """.formatted(clazz));
        }
    }

    private static void checkSupertypes(Class<?> registeredType, Class<?> type) {
        if (type == null || type == Object.class) {
            return;
        }

        if (type != registeredType) {
            for (var method : type.getDeclaredMethods()) {
                if (method.isAnnotationPresent(SubscribeEvent.class)) {
                    throw new IllegalArgumentException("""
                            Attempting to register a listener object of type %s,
                            however its supertype %s has a @SubscribeEvent method: %s.
                            This is not allowed! Only the listener object can have @SubscribeEvent methods.
                            """.formatted(registeredType, type, method));
                }
            }
        }

        checkSupertypes(registeredType, type.getSuperclass());
        Stream.of(type.getInterfaces())
                .forEach(itf -> checkSupertypes(registeredType, itf));
    }

    private void registerListener(final Object target, final Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        if (parameterTypes.length != 1) {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation. " +
                            "It has " + parameterTypes.length + " arguments, " +
                            "but event handler methods require a single argument only.");
        }

        Class<?> eventType = parameterTypes[0];

        if (!Event.class.isAssignableFrom(eventType)) {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, " +
                            "but takes an argument that is not an Event subtype : " + eventType);
        }
        try {
            classChecker.check((Class<? extends Event>) eventType);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Method " + method + " has @SubscribeEvent annotation, " +
                            "but takes an argument that is not valid for this bus" + eventType,
                    e);
        }

        register(eventType, target, method);
    }

    @Nullable
    private <T extends Event> Predicate<T> passNotGenericFilter(boolean receiveCanceled) {
        // The cast is safe because the filter is removed if the event is not cancellable
        return receiveCanceled ? null : e -> !((ICancellableEvent) e).isCanceled();
    }

    @Override
    public <T extends Event> void addListener(final Consumer<T> consumer) {
        addListener(EventPriority.NORMAL, consumer);
    }

    @Override
    public <T extends Event> void addListener(final EventPriority priority, final Consumer<T> consumer) {
        addListener(priority, false, consumer);
    }

    @Override
    public <T extends Event> void addListener(final EventPriority priority, final boolean receiveCanceled, final Consumer<T> consumer) {
        addListener(priority, passNotGenericFilter(receiveCanceled), consumer);
    }

    @Override
    public <T extends Event> void addListener(EventPriority priority, Class<T> eventType, Consumer<T> consumer) {
        addListener(priority, false, eventType, consumer);
    }

    @Override
    public <T extends Event> void addListener(boolean receiveCanceled, Consumer<T> consumer) {
        addListener(EventPriority.NORMAL, receiveCanceled, consumer);
    }

    @Override
    public <T extends Event> void addListener(boolean receiveCanceled, Class<T> eventType, Consumer<T> consumer) {
        addListener(EventPriority.NORMAL, receiveCanceled, eventType, consumer);
    }

    @Override
    public <T extends Event> void addListener(Class<T> eventType, Consumer<T> consumer) {
        addListener(EventPriority.NORMAL, false, eventType, consumer);
    }

    @Override
    public <T extends Event> void addListener(final EventPriority priority, final boolean receiveCanceled, final Class<T> eventType, final Consumer<T> consumer) {
        addListener(priority, passNotGenericFilter(receiveCanceled), eventType, consumer);
    }

    @SuppressWarnings("unchecked")
    private <T extends Event> Class<T> getEventClass(Consumer<T> consumer) {
        final Class<T> eventClass = (Class<T>) TypeResolver.resolveRawArgument(Consumer.class, consumer.getClass());
        if ((Class<?>) eventClass == TypeResolver.Unknown.class) {
            LOGGER.error( "Failed to resolve handler for \"{}\"", consumer.toString());
            throw new IllegalStateException("Failed to resolve consumer event type: " + consumer.toString());
        }
        return eventClass;
    }

    private <T extends Event> void addListener(final EventPriority priority, @Nullable Predicate<? super T> filter, final Consumer<T> consumer) {
        Class<T> eventClass = getEventClass(consumer);
        if (Objects.equals(eventClass, Event.class))
            LOGGER.warn( "Attempting to add a Lambda listener with computed generic type of Event. " +
                    "Are you sure this is what you meant? NOTE : there are complex lambda forms where " +
                    "the generic type information is erased and cannot be recovered at runtime.");
        addListener(priority, filter, eventClass, consumer);
    }

    private <T extends Event> void addListener(final EventPriority priority, @Nullable Predicate<? super T> filter, final Class<T> eventClass, final Consumer<T> consumer) {
        try {
            classChecker.check(eventClass);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Listener for event " + eventClass + " takes an argument that is not valid for this bus", e);
        }
        EventListener listener = filter == null ? new ConsumerEventHandler((Consumer<Event>) consumer) : new ConsumerEventHandler.WithPredicate((Consumer<Event>) consumer, (Predicate<Event>) filter);
        addToListeners(consumer, eventClass, listener, priority);
    }

    private void register(Class<?> eventType, Object target, Method method) {
        SubscribeEventListener listener = new SubscribeEventListener(target, method);
        addToListeners(target, eventType, listener, listener.getPriority());
    }

    private void addToListeners(final Object target, final Class<?> eventType, final EventListener listener, final EventPriority priority) {
        synchronized (mutationLock) {
            if (Modifier.isAbstract(eventType.getModifiers())) {
                throw new IllegalArgumentException("Cannot register listeners for abstract " + eventType +
                        ". Register a listener to one of its subclasses instead!");
            }
            EventState state = state(eventType);
            Objects.requireNonNull(target);
            state.priorities.get(priority.ordinal()).put(listener, listener);
            registrations.computeIfAbsent(target, k -> new ArrayList<>()).add(new Registration(state, priority, listener));
            state.invalidate();
        }
    }

    EventState state(Class<?> type) {
        EventState cached = states.get(type);
        if (cached != null) return cached;
        synchronized (mutationLock) {
            cached = states.get(type);
            if (cached != null) return cached;
            Class<?> parentType = type.getSuperclass();
            EventState parent = null;
            if (Modifier.isAbstract(parentType.getModifiers())) validateAbstractChain(parentType);
            else parent = state(parentType);
            EventState created = new EventState(this, type, parent);
            if (parent != null) parent.children.add(created);
            states.put(type, created);
            return created;
        }
    }

    private static void validateAbstractChain(Class<?> eventType) {
        while (eventType != Event.class) {
            // Superclass must have the annotation
            if (!Modifier.isAbstract(eventType.getSuperclass().getModifiers())) {
                throw new IllegalArgumentException("Abstract event " + eventType +
                        " has a non-abstract superclass " + eventType.getSuperclass() +
                        ". The superclass must be made abstract.");
            }

            eventType = eventType.getSuperclass();
        }
    }

    @Override
    public void unregister(Object object) {
        Objects.requireNonNull(object);
        synchronized (mutationLock) {
            List<Registration> removed = registrations.remove(object);
            if (removed == null) return;
            var changed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<EventState, Boolean>());
            for (Registration record : removed) {
                if (record.state.priorities.get(record.priority.ordinal()).remove(record.listener) != null) {
                    changed.add(record.state);
                }
            }
            // A target may subscribe to several priorities and to both a parent and its child.
            // Share the traversal set so each affected dependency is cleared at most once.
            var visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<EventState, Boolean>());
            for (EventState state : changed) state.invalidate(visited);
        }
    }

    @Override
    public <T extends Event> T post(T event) {
        if (shutdown) return event;
        return dispatch(event, state(event.getClass()));
    }

    <T extends Event> T dispatch(T event, EventState state) {
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
        try {
            snapshot.dispatcher.dispatch(event);
        } catch (Dispatcher.Failure failure) {
            handleFailure(event, snapshot.original, failure.index, failure.getCause());
        }
        return event;
    }

    @Override
    public <T extends Event> T post(EventPriority phase, T event) {
        if (!allowPerPhasePost) throw new IllegalStateException("This bus does not allow calling phase-specific post.");
        if (shutdown) return event;
        EventState state = state(event.getClass());
        Snapshot snapshot = state.snapshot;
        if (snapshot == null) snapshot = state.resolve();
        EventListener[] listeners = snapshot.phases[phase.ordinal()];
        int index = 0;
        try {
            for (; index < listeners.length; index++) {
                listeners[index].invoke(event);
            }
        } catch (Throwable throwable) {
            handleFailure(event, listeners, index, throwable);
            throw throwable;
        }
        return event;
    }

    @Override
    public void handleException(IEventBus bus, Event event, EventListener[] listeners, int index, Throwable throwable) {
        LOGGER.error(() -> new EventBusErrorMessage(event, index, listeners, throwable));
    }

    @Override
    public void start() {
        this.shutdown = false;
    }
    private void handleFailure(Event event, EventListener[] original, int index, Throwable throwable) {
        if (exceptionHandler == null) handleException(this, event, original, index, throwable);
        else exceptionHandler.handleException(this, event, original, index, throwable);
        FastEventBus.<RuntimeException>raise(throwable);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void raise(Throwable throwable) throws E { throw (E) throwable; }

    private record Registration(EventState state, EventPriority priority, EventListener listener) {}
    static final class Snapshot {
        final EventListener[] original;
        final EventListener[][] phases;
        final Dispatcher dispatcher;
        Snapshot(Class<?> type, EventListener[] original, EventListener[][] phases) {
            this.original = original;
            this.phases = phases;
            Dispatcher generated;
            try { generated = DispatchGen.create(type, original); }
            catch (RuntimeException | LinkageError failure) {
                LOGGER.warn("[FastEvents] Cannot generate dispatcher for {}; using listener loop", type.getName(), failure);
                generated = event -> {
                    for (int i = 0; i < original.length; i++) {
                        try { original[i].invoke(event); }
                        catch (Throwable thrown) { throw new Dispatcher.Failure(thrown, i); }
                    }
                };
            }
            dispatcher = generated;
        }
    }

    static final class EventState {
        final FastEventBus owner;
        final Class<?> type;
        final EventState parent;
        final List<EventState> children = new ArrayList<>();
        final List<java.util.LinkedHashMap<EventListener, EventListener>> priorities = new ArrayList<>();
        volatile Snapshot snapshot;
        EventState(FastEventBus owner, Class<?> type, EventState parent) {
            this.owner = owner;
            this.type = type;
            this.parent = parent;
            for (int i = 0; i < PRIORITY_COUNT; i++) priorities.add(new java.util.LinkedHashMap<>());
        }
        void invalidate() {
            snapshot = null;
            for (EventState child : children) child.invalidate();
        }
        void invalidate(java.util.Set<EventState> visited) {
            if (!visited.add(this)) return;
            snapshot = null;
            for (EventState child : children) child.invalidate(visited);
        }
        void collect(int priority, List<EventListener> into) {
            into.addAll(priorities.get(priority).values());
            if (parent != null) parent.collect(priority, into);
        }
        Snapshot resolve() {
            synchronized (owner.mutationLock) {
                Snapshot cached = snapshot;
                if (cached != null) return cached;
                EventListener[][] phases = new EventListener[PRIORITY_COUNT][];
                boolean cancellable = ICancellableEvent.class.isAssignableFrom(type);
                List<EventListener> all = new ArrayList<>();
                for (int i = 0; i < phases.length; i++) {
                    List<EventListener> phase = new ArrayList<>();
                    collect(i, phase);
                    if (!cancellable) {
                        for (int j = 0; j < phase.size(); j++) {
                            if (phase.get(j) instanceof IWrapperListener wrapper) phase.set(j, wrapper.getWithoutCheck());
                        }
                    }
                    phases[i] = phase.toArray(EventListener[]::new);
                    all.addAll(phase);
                }
                Snapshot built = new Snapshot(type, all.toArray(EventListener[]::new), phases);
                snapshot = built;
                return built;
            }
        }
    }

}
