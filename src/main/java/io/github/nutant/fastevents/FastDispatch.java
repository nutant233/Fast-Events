package io.github.nutant.fastevents;

import net.neoforged.bus.EventBus;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.IEventExceptionHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@SuppressWarnings("unused")
public final class FastDispatch {

    static final EventListener[] EMPTY = new EventListener[0];

    static final boolean AUDIT = Boolean.getBoolean("fastevents.audit");

    private static final Logger LOGGER = LogManager.getLogger("FastEvents");

    private static final ArrayList<Holder> HOLDERS = new ArrayList<>();

    private static final ConcurrentHashMap<Key, Entry> DISPATCHERS = new ConcurrentHashMap<>();

    private static long generation;

    private static volatile boolean missingHolderReported;

    private FastDispatch() {
    }

    public static Holder holder() {
        final Holder holder = new Holder();
        synchronized (HOLDERS) {
            HOLDERS.add(holder);
        }
        return holder;
    }

    /**
     * Answers whether the following {@code post} has anything to do: a cache hit answers from the cached
     * dispatcher (one volatile read, no second lookup pattern), a miss resolves once so that "nobody listens"
     * is answered without ever building the event.
     */
    public static boolean hasListeners(final IEventBus bus, final Class<? extends Event> type,
                                       final Holder holder) {
        if (holder == null) {
            missingHolder();
            return true;
        }
        final Binding cached = lookup(holder, type);
        if (cached != null) {
            final Dispatcher dispatcher = AUDIT ? audit(bus, type, holder, cached) : cached.dispatcher;
            return dispatcher == null || dispatcher != Dispatcher.EMPTY;
        }
        final Dispatcher dispatcher = resolve(bus, type, holder);
        return dispatcher == null || dispatcher != Dispatcher.EMPTY;
    }

    public static <T extends Event> T post(final IEventBus bus, final T event, final Holder holder) {
        final Dispatcher dispatcher = peek(bus, event, holder);
        if (dispatcher == null) {
            return bus.post(event);
        }
        try {
            dispatcher.dispatch(event);
        } catch (final Dispatcher.Failure failure) {
            handleException(bus, event, holder, dispatcher, failure);
        }
        return event;
    }

    public static void register(final IEventBus bus, final Object target) {
        bus.register(target);
        invalidateSubscriptions(bus, target);
    }

    public static void unregister(final IEventBus bus, final Object target) {
        bus.unregister(target);
        invalidateSubscriptions(bus, target);
    }

    /**
     * Drops only the dispatchers of the event classes the object subscribes to. A registration that cannot be
     * attributed to any class falls back to a soft invalidation, which keeps every generated dispatcher.
     */
    /**
     * Invalidates only the event class a consumer listens to, resolved the same way the bus resolves it
     * ({@code TypeResolver}). Unknown consumers fall back to the soft invalidation.
     */
    private static void invalidateConsumer(final IEventBus bus, final Consumer<?> consumer) {
        final Class<?> type = resolveConsumerType(consumer);
        if (type != null && Event.class.isAssignableFrom(type)) {
            invalidateClass(type, bus);
        } else {
            invalidateSoft();
        }
    }

    private static Class<?> resolveConsumerType(final Consumer<?> consumer) {
        try {
            final Class<?> resolver = Class.forName("net.jodah.typetools.TypeResolver");
            final java.lang.reflect.Method resolve = resolver.getMethod("resolveRawArgument",
                    Class.class, Class.class);
            final Object resolved = resolve.invoke(null, Consumer.class, consumer.getClass());
            if (resolved instanceof Class<?> type && !type.getName().contains("TypeResolver$Unknown")) {
                return type;
            }
        } catch (final Throwable failed) {
            // the bus bundles the resolver, so this only happens when it is missing or renamed
        }
        return null;
    }
    private static void invalidateSubscriptions(final IEventBus bus, final Object target) {
        boolean targeted = false;
        for (final Class<? extends Event> type : subscribedTypes(target instanceof Class<?> cls ? cls : target.getClass())) {
            invalidateClass(type, bus);
            targeted = true;
        }
        if (!targeted) {
            invalidateSoft();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Class<? extends Event>> subscribedTypes(final Class<?> owner) {
        final List<Class<? extends Event>> types = new ArrayList<>();
        for (Class<?> current = owner; current != null && current != Object.class; current = current.getSuperclass()) {
            for (final java.lang.reflect.Method method : current.getDeclaredMethods()) {
                if (method.getParameterCount() != 1
                        || !method.isAnnotationPresent(net.neoforged.bus.api.SubscribeEvent.class)) {
                    continue;
                }
                try {
                    final Class<?> parameter = method.getParameterTypes()[0];
                    if (Event.class.isAssignableFrom(parameter)) {
                        types.add((Class<? extends Event>) parameter);
                    }
                } catch (final Throwable ignored) {
                    // an event class that cannot be loaded here stays unattributed, which only means the
                    // caller falls back to the soft invalidation
                }
            }
        }
        return types;
    }

    public static <T extends Event> void addListener(final IEventBus bus, final Consumer<T> consumer) {
        bus.addListener(consumer);
        invalidateConsumer(bus, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final Class<T> eventType,
                                                     final Consumer<T> consumer) {
        bus.addListener(eventType, consumer);
        invalidateClass(eventType, bus);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final Consumer<T> consumer) {
        bus.addListener(priority, consumer);
        invalidateConsumer(bus, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final Class<T> eventType, final Consumer<T> consumer) {
        bus.addListener(priority, eventType, consumer);
        invalidateClass(eventType, bus);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final boolean receiveCanceled, final Consumer<T> consumer) {
        bus.addListener(priority, receiveCanceled, consumer);
        invalidateConsumer(bus, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final boolean receiveCanceled, final Class<T> eventType,
                                                     final Consumer<T> consumer) {
        bus.addListener(priority, receiveCanceled, eventType, consumer);
        invalidateClass(eventType, bus);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final boolean receiveCanceled,
                                                     final Consumer<T> consumer) {
        bus.addListener(receiveCanceled, consumer);
        invalidateConsumer(bus, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final boolean receiveCanceled,
                                                     final Class<T> eventType, final Consumer<T> consumer) {
        bus.addListener(receiveCanceled, eventType, consumer);
        invalidateClass(eventType, bus);
    }

    private static Dispatcher peek(final IEventBus bus, final Event event, final Holder holder) {
        if (holder == null) {
            missingHolder();
            return null;
        }
        final Class<?> type = event.getClass();
        final Binding cached = lookup(holder, type);
        if (cached == null) {
            if (AUDIT) {
                final Object cache = holder.cache;
                if (cache != null) {
                    LOGGER.warn("[FastEvents] dispatcher rebound to {} at a call site that already cached {}",
                            type, cache instanceof Binding ? ((Binding) cache).type : "other event classes");
                }
            }
            return resolve(bus, type, holder);
        }
        return AUDIT ? audit(bus, type, holder, cached) : cached.dispatcher;
    }

    private static void missingHolder() {
        if (missingHolderReported) {
            return;
        }
        missingHolderReported = true;
        LOGGER.error("[FastEvents] a call site has no holder instance, it falls back to IEventBus.post",
                new Throwable("holder missing"));
    }

    /**
     * The binding this call site has cached for {@code type}, or null. Small call sites keep an immutable
     * chain; sites that post many event classes switch to a {@link java.util.concurrent.ConcurrentHashMap} so
     * nothing has to be re-resolved (and re-allocated) per post.
     */
    private static Binding lookup(final Holder holder, final Class<?> type) {
        final Object cache = holder.cache;
        if (cache == null) {
            return null;
        }
        if (cache instanceof Binding) {
            return ((Binding) cache).find(type);
        }
        return ((java.util.concurrent.ConcurrentHashMap<Class<?>, Binding>) cache).get(type);
    }

    /**
     * Publishes a freshly built binding. The cache is swapped in through a single volatile write, so a post
     * from another thread either sees the previous cache, which makes it resolve again, or the new one. It can
     * never observe a half-updated cache, which is what produced ArrayIndexOutOfBoundsException and
     * mis-dispatches before.
     */
    private static void publish(final Holder holder, final Class<?> type, final EventListener[] original,
                                final Dispatcher dispatcher) {
        final Object cache = holder.cache;
        if (cache == null) {
            holder.cache = new Binding(type, original, dispatcher, null);
            return;
        }
        if (cache instanceof Binding) {
            final Binding chain = (Binding) cache;
            final Binding existing = chain.find(type);
            if (existing != null || chain.depth() < CHAIN_LIMIT) {
                holder.cache = chain.push(type, original, dispatcher);
                return;
            }
            // too many event classes for this call site: switch to a map and stop re-resolving
            final java.util.concurrent.ConcurrentHashMap<Class<?>, Binding> map = new java.util.concurrent.ConcurrentHashMap<>();
            for (Binding current = chain; current != null; current = current.next) {
                map.put(current.type, current);
            }
            map.put(type, new Binding(type, original, dispatcher, null));
            holder.cache = map;
            return;
        }
        ((java.util.concurrent.ConcurrentHashMap<Class<?>, Binding>) cache)
                .put(type, new Binding(type, original, dispatcher, null));
    }

    private static EventListener[] originalOf(final Holder holder, final Dispatcher dispatcher) {
        final Object cache = holder.cache;
        if (cache == null) {
            return EMPTY;
        }
        if (cache instanceof Binding) {
            for (Binding current = (Binding) cache; current != null; current = current.next) {
                if (current.dispatcher == dispatcher) {
                    return current.original == null ? EMPTY : current.original;
                }
            }
            return EMPTY;
        }
        for (final Binding binding : ((java.util.concurrent.ConcurrentHashMap<Class<?>, Binding>) cache).values()) {
            if (binding.dispatcher == dispatcher) {
                return binding.original == null ? EMPTY : binding.original;
            }
        }
        return EMPTY;
    }

    private static void handleException(final IEventBus bus, final Event event, final Holder holder,
                                        final Dispatcher dispatcher, final Dispatcher.Failure failure) {
        final IEventExceptionHandler handler = Access.exceptionHandler(bus);
        if (handler != null) {
            handler.handleException(bus, event, originalOf(holder, dispatcher), failure.index, failure.getCause());
        }
        FastDispatch.sneakyThrow(failure.getCause());
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> void sneakyThrow(final Throwable throwable) throws T {
        throw (T) throwable;
    }

    public static void invalidate() {
        synchronized (HOLDERS) {
            generation++;
            for (final Holder holder : HOLDERS) {
                clear(holder);
            }
            DISPATCHERS.clear();
        }
    }

    /**
     * Drops the per-call-site cache but keeps the generated dispatcher classes: a registration we cannot
     * attribute to an event class only costs a re-check of the listener array on the next post, never a rebuild
     * of every generated dispatcher.
     */
    static void invalidateSoft() {
        synchronized (HOLDERS) {
            generation++;
            for (final Holder holder : HOLDERS) {
                clear(holder);
            }
        }
    }

    /** Drops only the caches of dispatchers handling {@code type}. */
    static void invalidateClass(final Class<?> type, final IEventBus bus) {
        synchronized (HOLDERS) {
            generation++;
            for (final Holder holder : HOLDERS) {
                if (matches(holder, type)) {
                    clear(holder);
                }
            }
            DISPATCHERS.keySet().removeIf(key -> key.bus == bus && type.isAssignableFrom(key.type));
        }
    }

    private static void clear(final Holder holder) {
        holder.cache = null;
    }

    private static boolean matches(final Holder holder, final Class<?> type) {
        final Object cache = holder.cache;
        if (cache == null) {
            return false;
        }
        if (cache instanceof Binding) {
            for (Binding current = (Binding) cache; current != null; current = current.next) {
                if (current.type != null && type.isAssignableFrom(current.type)) {
                    return true;
                }
            }
            return false;
        }
        for (final Binding binding : ((ConcurrentHashMap<Class<?>, Binding>) cache).values()) {
            if (binding.type != null && type.isAssignableFrom(binding.type)) {
                return true;
            }
        }
        return false;
    }

    private static Dispatcher resolve(final IEventBus bus, final Class<?> type, final Holder holder) {
        synchronized (HOLDERS) {
            for (;;) {
                if (Access.shutdown(bus)) return null;
                final long before = generation;
                final EventListener[] original = Access.listeners(bus, type);
                if (before != generation) continue;
                if (original == null) return null;
                final Key key = new Key(bus, type);
                Entry entry = DISPATCHERS.get(key);
                if (entry == null || entry.original != original) {
                    entry = new Entry(original, DispatchGen.create(type, original));
                    if (before != generation) continue;
                    DISPATCHERS.put(key, entry);
                }
                if (before != generation) continue;
                publish(holder, type, original, entry.dispatcher);
                return entry.dispatcher;
            }
        }
    }

    private static Dispatcher audit(final IEventBus bus, final Class<?> type, final Holder holder,
                                    final Binding cached) {
        final EventListener[] original = cached.original == null ? EMPTY : cached.original;
        final EventListener[] current = Access.listeners(bus, type);
        if (current != original) {
            System.err.println("[FastEvents] stale listener array for " + type.getName()
                    + " (" + original.length + " -> " + (current == null ? -1 : current.length)
                    + "); late registration detected");
            return resolve(bus, type, holder);
        }
        return cached.dispatcher;
    }

    public static int debugDispatchers() {
        return DISPATCHERS.size();
    }

    /**
     * One call site's cache, replaced atomically. Either an immutable {@link Binding} chain while the site
     * only posts a few event classes, or a {@link java.util.concurrent.ConcurrentHashMap} once it posts more
     * than {@link #CHAIN_LIMIT} of them. See {@link #publish} for why it must not be updated field by field.
     */
    public static final class Holder {
        volatile Object cache;
    }

    /** Above this many event classes at one call site the chain is replaced by a map. */
    static final int CHAIN_LIMIT = 4;

    /** Immutable: what one call site resolved for one event class, plus the other classes it saw earlier. */
    static final class Binding {
        final Class<?> type;
        final EventListener[] original;
        final Dispatcher dispatcher;
        final Binding next;

        Binding(final Class<?> type, final EventListener[] original, final Dispatcher dispatcher, final Binding next) {
            this.type = type;
            this.original = original;
            this.dispatcher = dispatcher;
            this.next = next;
        }

        Binding find(final Class<?> type) {
            for (Binding current = this; current != null; current = current.next) {
                if (current.type == type) {
                    return current;
                }
            }
            return null;
        }

        int depth() {
            int depth = 0;
            for (Binding current = this; current != null; current = current.next) {
                depth++;
            }
            return depth;
        }

        /**
         * Returns a new snapshot with {@code type} in front. The previous entries are copied so the result is
         * fully immutable; the caller promotes to a map instead of calling this once the chain is full.
         */
        Binding push(final Class<?> type, final EventListener[] original, final Dispatcher dispatcher) {
            if (this.type == type && this.original == original && this.dispatcher == dispatcher) {
                return this;
            }
            final int capacity = CHAIN_LIMIT - 1;
            final Class<?>[] types = new Class<?>[capacity];
            final EventListener[][] originals = new EventListener[capacity][];
            final Dispatcher[] dispatchers = new Dispatcher[capacity];
            int count = 0;
            for (Binding current = this; current != null && count < capacity; current = current.next) {
                if (current.type == type) {
                    continue;
                }
                types[count] = current.type;
                originals[count] = current.original;
                dispatchers[count] = current.dispatcher;
                count++;
            }
            Binding result = new Binding(type, original, dispatcher, null);
            for (int i = count - 1; i >= 0; i--) {
                result = new Binding(types[i], originals[i], dispatchers[i], result);
            }
            return result;
        }
    }

    private static final class Entry {
        final EventListener[] original;
        final Dispatcher dispatcher;

        Entry(final EventListener[] original, final Dispatcher dispatcher) {
            this.original = original;
            this.dispatcher = dispatcher;
        }
    }

    private static final class Key {
        final IEventBus bus;
        final Class<?> type;

        Key(final IEventBus bus, final Class<?> type) {
            this.bus = bus;
            this.type = type;
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Key key && key.bus == bus && key.type == type;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(bus) * 31 + type.hashCode();
        }
    }

    static final class Access {
        static final MethodHandle LISTENERS;
        static final MethodHandle SHUTDOWN;
        static final MethodHandle EXCEPTION_HANDLER;

        static {
            MethodHandle listeners = null;
            MethodHandle shutdown = null;
            MethodHandle exceptionHandler = null;
            try {
                final MethodHandles.Lookup lookup =
                        MethodHandles.privateLookupIn(EventBus.class, MethodHandles.lookup());
                listeners = lookup.findVirtual(EventBus.class, "getListenerList",
                        MethodType.methodType(ListenerList.class, Class.class));
                shutdown = lookup.findGetter(EventBus.class, "shutdown", boolean.class);
                exceptionHandler = lookup.findGetter(EventBus.class, "exceptionHandler",
                        IEventExceptionHandler.class);
            } catch (final Throwable failed) {
                LogManager.getLogger("FastEvents").error(
                        "[FastEvents] cannot reach the event bus internals, this install is inactive", failed);
            }
            LISTENERS = listeners;
            SHUTDOWN = shutdown;
            EXCEPTION_HANDLER = exceptionHandler;
        }

        static EventListener[] listeners(final IEventBus bus, final Class<?> type) {
            final MethodHandle handle = LISTENERS;
            if (handle == null || !(bus instanceof EventBus impl)) {
                return null;
            }
            try {
                final ListenerList list = (ListenerList) handle.invokeExact(impl, (Class<?>) type);
                return list.getListeners();
            } catch (final Throwable failed) {
                return null;
            }
        }

        static boolean shutdown(final IEventBus bus) {
            final MethodHandle handle = SHUTDOWN;
            if (handle == null || !(bus instanceof EventBus impl)) {
                return false;
            }
            try {
                return (boolean) handle.invokeExact(impl);
            } catch (final Throwable failed) {
                return false;
            }
        }

        static IEventExceptionHandler exceptionHandler(final IEventBus bus) {
            final MethodHandle handle = EXCEPTION_HANDLER;
            if (handle == null || !(bus instanceof EventBus impl)) {
                return bus instanceof IEventExceptionHandler handler ? handler : null;
            }
            try {
                return (IEventExceptionHandler) handle.invokeExact(impl);
            } catch (final Throwable failed) {
                return null;
            }
        }
    }
}
