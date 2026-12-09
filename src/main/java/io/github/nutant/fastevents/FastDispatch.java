package io.github.nutant.fastevents;

import net.jodah.typetools.TypeResolver;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@SuppressWarnings("unused")
public final class FastDispatch {

    static final IEventListener[] EMPTY = new IEventListener[0];

    static final boolean AUDIT = Boolean.getBoolean("fastevents.audit");

    static final boolean DIAG = Boolean.getBoolean("fastevents.diag");

    private static final Logger LOGGER = LogManager.getLogger("FastEvents");

    private static final ArrayList<Holder> HOLDERS = new ArrayList<>();

    private static final ConcurrentHashMap<Key, Entry> DISPATCHERS = new ConcurrentHashMap<>();

    private static long generation; // Guarded by HOLDERS; also detects reentrant invalidation.

    private static final ConcurrentHashMap<Object, List<Registration>> REGISTERED = new ConcurrentHashMap<>();

    private FastDispatch() {
    }

    public static Holder holder() {
        final Holder holder = new Holder();
        synchronized (HOLDERS) {
            HOLDERS.add(holder);
        }
        return holder;
    }

    public static boolean hasListeners(final IEventBus bus, final Class<? extends Event> type, final Holder holder) {
        if (holder == null) {
            return true;
        }
        final Binding cached = lookup(holder, type);
        if (cached != null) {
            return (AUDIT ? auditForType(bus, type, holder, cached) : cached.dispatcher) != Dispatcher.EMPTY;
        }
        final Dispatcher dispatcher = resolveForType(bus, type, holder);
        return dispatcher == null || dispatcher != Dispatcher.EMPTY;
    }

    public static boolean post(final IEventBus bus, final Event event, final Holder holder) {
        final Dispatcher dispatcher = peek(bus, event, holder);
        if (dispatcher == null) {
            return bus.post(event);
        }
        try {
            return dispatcher.dispatch(event);
        } catch (final Dispatcher.Failure failure) {
            handleException(bus, event, holder, dispatcher, failure);
            return false;
        }
    }

    public static void postVoid(final IEventBus bus, final Event event, final Holder holder) {
        final Dispatcher dispatcher = peek(bus, event, holder);
        if (dispatcher == null) {
            bus.post(event);
            return;
        }
        try {
            dispatcher.dispatch(event);
        } catch (final Dispatcher.Failure failure) {
            handleException(bus, event, holder, dispatcher, failure);
        }
    }
    public static boolean postWrapped(final IEventBus bus, final Event event,
                                      final IEventBusInvokeDispatcher invoker, final Holder holder) {
        final Dispatcher dispatcher = peek(bus, event, holder);
        if (dispatcher == null) {
            return bus.post(event, invoker);
        }
        try {
            return dispatcher.dispatchAndCancelled(event, invoker);
        } catch (final Dispatcher.Failure failure) {
            handleException(bus, event, holder, dispatcher, failure);
            return false;
        }
    }

    private static Dispatcher peek(final IEventBus bus, final Event event, final Holder holder) {
        if (holder == null) {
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
            return resolve(bus, event, holder);
        }
        return AUDIT ? audit(bus, event, holder, cached) : cached.dispatcher;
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
    private static void publish(final Holder holder, final Class<?> type, final IEventListener[] original,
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

    private static IEventListener[] originalOf(final Holder holder, final Dispatcher dispatcher) {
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
        if (bus instanceof EventBus) {
            final EventBus impl = (EventBus) bus;
            impl.handleException(impl, event, originalOf(holder, dispatcher), failure.index, failure.getCause());
        }
        FastDispatch.sneakyThrow(failure.getCause());
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> void sneakyThrow(final Throwable throwable) throws T {
        throw (T) throwable;
    }

    public static <T extends Event> void addListener(final IEventBus bus, final Consumer<T> consumer) {
        addListener(bus, EventPriority.NORMAL, false, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final Consumer<T> consumer) {
        addListener(bus, priority, false, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final boolean receiveCancelled, final Consumer<T> consumer) {
        final Class<T> eventType = resolveType(consumer);
        if (eventType == null) {
            bus.addListener(priority, receiveCancelled, consumer);
            invalidateSoft();
            return;
        }
        addListener(bus, priority, receiveCancelled, eventType, consumer);
    }

    public static <T extends Event> void addListener(final IEventBus bus, final EventPriority priority,
                                                     final boolean receiveCancelled, final Class<T> eventType,
                                                     final Consumer<T> consumer) {
        if (optimizable(bus, eventType)) {
            final int id = busId(bus);
            if (id >= 0) {
                final ListenerList list = EventListenerHelper.getListenerList(eventType);
                final ConsumerListener<T> listener = new ConsumerListener<>(consumer, receiveCancelled);
                REGISTERED.compute(consumer, (key, registrations) -> {
                    list.register(id, priority, listener);
                    final List<Registration> result = registrations == null ? new ArrayList<>(2) : registrations;
                    result.add(new Registration(list, eventType, listener));
                    return result;
                });
                invalidateClass(eventType, id);
                return;
            }
        }
        bus.addListener(priority, receiveCancelled, eventType, consumer);
        final int id = busId(bus);
        if (id >= 0) {
            invalidateClass(eventType, id);
        } else {
            invalidateSoft();
        }
    }

    public static <T extends GenericEvent<? extends F>, F> void addGenericListener(final IEventBus bus,
                                                                                   final Class<F> filter,
                                                                                   final Consumer<T> consumer) {
        addGenericListener(bus, filter, EventPriority.NORMAL, false, consumer);
    }

    public static <T extends GenericEvent<? extends F>, F> void addGenericListener(final IEventBus bus,
                                                                                   final Class<F> filter,
                                                                                   final EventPriority priority,
                                                                                   final Consumer<T> consumer) {
        addGenericListener(bus, filter, priority, false, consumer);
    }

    public static <T extends GenericEvent<? extends F>, F> void addGenericListener(final IEventBus bus,
                                                                                   final Class<F> filter,
                                                                                   final EventPriority priority,
                                                                                   final boolean receiveCancelled,
                                                                                   final Consumer<T> consumer) {
        final Class<T> eventType = resolveType(consumer);
        if (eventType == null) {
            bus.addGenericListener(filter, priority, receiveCancelled, consumer);
            invalidateSoft();
            return;
        }
        addGenericListener(bus, filter, priority, receiveCancelled, eventType, consumer);
    }

    public static <T extends GenericEvent<? extends F>, F> void addGenericListener(final IEventBus bus,
                                                                                   final Class<F> filter,
                                                                                   final EventPriority priority,
                                                                                   final boolean receiveCancelled,
                                                                                   final Class<T> eventType,
                                                                                   final Consumer<T> consumer) {
        if (optimizable(bus, eventType)) {
            final int id = busId(bus);
            if (id >= 0) {
                final ListenerList list = EventListenerHelper.getListenerList(eventType);
                final ConsumerListener<T> listener = new ConsumerListener<>(consumer, receiveCancelled, filter);
                REGISTERED.compute(consumer, (key, registrations) -> {
                    list.register(id, priority, listener);
                    final List<Registration> result = registrations == null ? new ArrayList<>(2) : registrations;
                    result.add(new Registration(list, eventType, listener));
                    return result;
                });
                invalidateClass(eventType, id);
                return;
            }
        }
        bus.addGenericListener(filter, priority, receiveCancelled, eventType, consumer);
        final int id = busId(bus);
        if (id >= 0) {
            invalidateClass(eventType, id);
        } else {
            invalidateSoft();
        }
    }

    public static void register(final IEventBus bus, final Object target) {
        bus.register(target);
        final int id = busId(bus);
        if (id < 0) {
            invalidateSoft();
            return;
        }
        boolean targeted = false;
        for (final Class<? extends Event> type : subscribedTypes(target instanceof Class<?> ? (Class<?>) target : target.getClass())) {
            invalidateClass(type, id);
            targeted = true;
        }
        if (!targeted) {
            invalidateSoft();
        }
    }

    public static void unregister(final IEventBus bus, final Object object) {
        final int id = busId(bus);
        final List<Registration> ours = REGISTERED.remove(object);
        boolean targeted = false;
        if (ours != null) {
            if (id >= 0) {
                for (final Registration registration : ours) {
                    registration.list.unregister(id, registration.listener);
                    invalidateClass(registration.type, id);
                }
                targeted = true;
            }
        }
        bus.unregister(object);
        if (id < 0) {
            invalidateSoft();
            return;
        }
        // the object's own @SubscribeEvent methods are gone now: drop only the dispatchers of their classes
        for (final Class<? extends Event> type : subscribedTypes(object instanceof Class<?> ? (Class<?>) object : object.getClass())) {
            invalidateClass(type, id);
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
                if (method.getParameterCount() != 1 || !method.isAnnotationPresent(SubscribeEvent.class)) {
                    continue;
                }
                try {
                    final Class<?> parameter = method.getParameterTypes()[0];
                    if (Event.class.isAssignableFrom(parameter)) {
                        types.add((Class<? extends Event>) parameter);
                    }
                } catch (final Throwable ignored) {
                    // a client-only event parameter cannot be loaded on a dedicated server, so it stays
                    // unattributed and the caller falls back to the soft invalidation
                }
            }
        }
        return types;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Event> Class<T> resolveType(final Consumer<T> consumer) {
        try {
            final Class<?> type = TypeResolver.resolveRawArgument(Consumer.class, consumer.getClass());
            if (type == null || type == TypeResolver.Unknown.class) {
                return null;
            }
            return (Class<T>) type;
        } catch (final Throwable ignored) {
            return null;
        }
    }

    private static void report(final Class<? extends Event> type, final IEventListener[] listeners) {
        final StringBuilder summary = new StringBuilder();
        for (final IEventListener listener : listeners) {
            if (listener == null || listener instanceof EventPriority) {
                continue;
            }
            if (summary.length() > 0) {
                summary.append(", ");
            }
            summary.append(listener.listenerName()).append(" (").append(listener.getClass().getName()).append(')');
            if (listener instanceof ConsumerListener || listener instanceof DirectListener) {
                continue;
            }
            LOGGER.warn("[FastEvents] listener {} ({}) on {} was registered through a non-rewritten call site",
                    listener.listenerName(), listener.getClass().getName(), type.getName());
        }
        System.err.println("[FastEvents] dispatch for " + type.getName() + ": " + listeners.length + " listener(s): " + summary);
    }

    private static boolean optimizable(final IEventBus bus, final Class<?> eventType) {
        return Access.OK
                && eventType != Event.class
                && bus instanceof EventBus;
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
     * Drops the per-call-site cache but keeps the generated dispatcher classes. Used when a registration we
     * cannot attribute to an event class happens: the next post re-checks the listener array and only rebuilds
     * a dispatcher when the array really changed, so the generated classes are not thrown away.
     */
    static void invalidateSoft() {
        synchronized (HOLDERS) {
            generation++;
            for (final Holder holder : HOLDERS) {
                clear(holder);
            }
        }
    }

    static void invalidateClass(final Class<?> type, final int busId) {
        synchronized (HOLDERS) {
            generation++;
            for (final Holder holder : HOLDERS) {
                if (matches(holder, type)) {
                    clear(holder);
                }
            }
            DISPATCHERS.keySet().removeIf(key -> key.busId == busId && type.isAssignableFrom(key.type));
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
        for (final Binding binding : ((java.util.concurrent.ConcurrentHashMap<Class<?>, Binding>) cache).values()) {
            if (binding.type != null && type.isAssignableFrom(binding.type)) {
                return true;
            }
        }
        return false;
    }

    private static Dispatcher resolve(final IEventBus bus, final Event event, final Holder holder) {
        synchronized (HOLDERS) {
            for (;;) {
                if (isShutdown(bus)) return null;
                final int id = busId(bus);
                if (id < 0) return null;
                final long before = generation;
                final Dispatcher result = resolve(bus, event.getClass(), id,
                        event.getListenerList().getListeners(id), holder, before);
                if (before == generation) return result;
            }
        }
    }

    private static Dispatcher resolveForType(final IEventBus bus, final Class<? extends Event> type,
                                             final Holder holder) {
        // Only cold resolution/publication is serialized with invalidation. Cache hits stay lock-free.
        synchronized (HOLDERS) {
            for (;;) {
                if (isShutdown(bus)) return null;
                final int id = busId(bus);
                if (id < 0) return null;
                final long before = generation;
                final Dispatcher result = resolve(bus, type, id,
                        EventListenerHelper.getListenerList(type).getListeners(id), holder, before);
                if (before == generation) return result;
            }
        }
    }

    private static Dispatcher resolve(final IEventBus bus, final Class<? extends Event> type, final int id,
                                      final IEventListener[] original, final Holder holder, final long before) {
        final Key key = new Key(type, id);
        Entry entry = DISPATCHERS.get(key);
        if (entry == null || entry.original != original) {
            synchronized (DISPATCHERS) {
                entry = DISPATCHERS.get(key);
                if (entry == null || entry.original != original) {
                    final IEventListener[] flattened = Flatten.apply(original);
                    if (DIAG) {
                        report(type, flattened);
                    }
                    entry = new Entry(original, DispatchGen.create(type, flattened));
                    if (generation != before) return null;
                    DISPATCHERS.put(key, entry);
                }
            }
        }
        if (generation != before) return null;
        publish(holder, type, original, entry.dispatcher);
        return entry.dispatcher;
    }

    private static Dispatcher audit(final IEventBus bus, final Event event, final Holder holder,
                                    final Binding cached) {
        final int id = busId(bus);
        final IEventListener[] original = cached.original == null ? EMPTY : cached.original;
        final IEventListener[] current = event.getListenerList().getListeners(id);
        if (current != original) {
            LOGGER.error("[FastEvents] stale listener array for {} ({} -> {}); late registration detected", event.getClass().getName(), original.length, current.length);
            return resolve(bus, event, holder);
        }
        return cached.dispatcher;
    }

    private static Dispatcher auditForType(final IEventBus bus, final Class<? extends Event> type,
                                           final Holder holder, final Binding cached) {
        final int id = busId(bus);
        if (id < 0) return null;
        final IEventListener[] current = EventListenerHelper.getListenerList(type).getListeners(id);
        return current != cached.original ? resolveForType(bus, type, holder) : cached.dispatcher;
    }

    private static int busId(final IEventBus bus) {
        if (Access.OK && bus instanceof EventBus) {
            return Access.UNSAFE.getInt((EventBus) bus, Access.BUSID);
        }
        return Probe.probe(bus);
    }

    static boolean isShutdown(final IEventBus bus) {
        return Access.OK && bus instanceof EventBus
                && Access.UNSAFE.getBooleanVolatile((EventBus) bus, Access.SHUTDOWN);
    }

    public static int debugGenericSteps() {
        return DispatchGen.GENERIC_STEPS.get();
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
        final IEventListener[] original;
        final Dispatcher dispatcher;
        final Binding next;

        Binding(final Class<?> type, final IEventListener[] original, final Dispatcher dispatcher, final Binding next) {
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
        Binding push(final Class<?> type, final IEventListener[] original, final Dispatcher dispatcher) {
            if (this.type == type && this.original == original && this.dispatcher == dispatcher) {
                return this;
            }
            final int capacity = CHAIN_LIMIT - 1;
            final Class<?>[] types = new Class<?>[capacity];
            final IEventListener[][] originals = new IEventListener[capacity][];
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

    static final class Entry {
        final IEventListener[] original;
        final Dispatcher dispatcher;

        Entry(final IEventListener[] original, final Dispatcher dispatcher) {
            this.original = original;
            this.dispatcher = dispatcher;
        }
    }

    static final class Registration {
        final ListenerList list;
        final Class<?> type;
        final IEventListener listener;

        Registration(final ListenerList list, final Class<?> type, final IEventListener listener) {
            this.list = list;
            this.type = type;
            this.listener = listener;
        }
    }

    static final class Key {
        final Class<?> type;
        final int busId;

        Key(final Class<?> type, final int busId) {
            this.type = type;
            this.busId = busId;
        }

        @Override
        public boolean equals(final Object other) {
            if (!(other instanceof Key)) {
                return false;
            }
            final Key key = (Key) other;
            return key.type == type && key.busId == busId;
        }

        @Override
        public int hashCode() {
            return type.hashCode() * 31 + busId;
        }
    }

    static final class ConsumerListener<T extends Event> implements IEventListener {
        final Consumer<T> consumer;
        final boolean receiveCancelled;
        final Object filter;

        ConsumerListener(final Consumer<T> consumer, final boolean receiveCancelled) {
            this(consumer, receiveCancelled, null);
        }

        ConsumerListener(final Consumer<T> consumer, final boolean receiveCancelled, final Object filter) {
            this.consumer = consumer;
            this.receiveCancelled = receiveCancelled;
            this.filter = filter;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void invoke(final Event event) {
            if (!receiveCancelled && event.isCancelable() && event.isCanceled()) {
                return;
            }
            if (filter != null && filter != ((IGenericEvent<?>) event).getGenericType()) {
                return;
            }
            consumer.accept((T) event);
        }

        @Override
        public String listenerName() {
            return consumer.getClass().getName();
        }
    }

    static final class DirectListener implements IEventListener {
        final IEventListener target;
        final Object filter;
        final String name;
        final boolean receiveCancelled;
        final ASMEventHandler original;

        DirectListener(final IEventListener target, final String name, final boolean receiveCancelled,
                       final Object filter, final ASMEventHandler original) {
            this.target = target;
            this.name = name;
            this.receiveCancelled = receiveCancelled;
            this.filter = filter;
            this.original = original;
        }

        static DirectListener of(final ASMEventHandler handler) {
            try {
                final Object target = Access.UNSAFE.getObject(handler, Access.ASM_HANDLER);
                final Object subInfo = Access.UNSAFE.getObject(handler, Access.ASM_SUBINFO);
                if (!(target instanceof IEventListener) || !(subInfo instanceof SubscribeEvent)) {
                    return null;
                }
                final IEventListener listener = (IEventListener) target;
                final SubscribeEvent info = (SubscribeEvent) subInfo;
                final Object filter = Access.UNSAFE.getObject(handler, Access.ASM_FILTER);
                return new DirectListener(listener, handler.toString(), info.receiveCanceled(), filter, handler);
            } catch (final Throwable ignored) {
                return null;
            }
        }

        @Override
        public void invoke(final Event event) {
            if (filter != null) {
                original.invoke(event);
                return;
            }
            if (!receiveCancelled && event.isCancelable() && event.isCanceled()) {
                return;
            }
            target.invoke(event);
        }

        @Override
        public String listenerName() {
            return name;
        }
    }

    static final class Flatten {
        static IEventListener[] apply(final IEventListener[] src) {
            if (!Access.FLATTEN_OK) {
                return src;
            }
            IEventListener[] dst = null;
            for (int i = 0; i < src.length; i++) {
                if (!(src[i] instanceof ASMEventHandler)) {
                    continue;
                }
                final ASMEventHandler handler = (ASMEventHandler) src[i];
                final DirectListener direct = DirectListener.of(handler);
                if (direct == null) {
                    continue;
                }
                if (dst == null) {
                    dst = src.clone();
                }
                dst[i] = direct;
            }
            return dst == null ? src : dst;
        }
    }

    static final class Access {
        static final sun.misc.Unsafe UNSAFE;
        static final long BUSID;
        static final long SHUTDOWN;
        static final long ASM_HANDLER;
        static final long ASM_FILTER;
        static final long ASM_SUBINFO;
        static final boolean OK;
        static final boolean FLATTEN_OK;

        static {
            sun.misc.Unsafe unsafe;
            long busId = -1;
            long shutdown = -1;
            long handler = -1;
            long filter = -1;
            long subInfo = -1;
            try {
                final java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                unsafe = (sun.misc.Unsafe) field.get(null);
                busId = unsafe.objectFieldOffset(EventBus.class.getDeclaredField("busID"));
                shutdown = unsafe.objectFieldOffset(EventBus.class.getDeclaredField("shutdown"));
                handler = unsafe.objectFieldOffset(ASMEventHandler.class.getDeclaredField("handler"));
                filter = unsafe.objectFieldOffset(ASMEventHandler.class.getDeclaredField("filter"));
                subInfo = unsafe.objectFieldOffset(ASMEventHandler.class.getDeclaredField("subInfo"));
            } catch (final Throwable ignored) {
                unsafe = null;
            }
            UNSAFE = unsafe;
            BUSID = unsafe == null ? -1 : busId;
            SHUTDOWN = unsafe == null ? -1 : shutdown;
            ASM_HANDLER = unsafe == null ? -1 : handler;
            ASM_FILTER = unsafe == null ? -1 : filter;
            ASM_SUBINFO = unsafe == null ? -1 : subInfo;
            OK = unsafe != null && BUSID >= 0 && SHUTDOWN >= 0;
            FLATTEN_OK = unsafe != null && ASM_HANDLER >= 0 && ASM_FILTER >= 0 && ASM_SUBINFO >= 0;
        }
    }

    private static final class Probe extends Event {
        private static final Object LOCK = new Object();
        private static final Probe INSTANCE = new Probe();
        private static volatile int captured = -1;

        private static final ListenerList CAPTURE = new ListenerList() {
            @Override
            public IEventListener[] getListeners(final int id) {
                captured = id;
                return EMPTY;
            }
        };

        @Override
        public ListenerList getListenerList() {
            return CAPTURE;
        }

        @Override
        public boolean isCancelable() {
            return false;
        }

        static int probe(final IEventBus bus) {
            synchronized (LOCK) {
                captured = -1;
                try {
                    bus.post(INSTANCE);
                } catch (final Throwable ignored) {
                    return -1;
                }
                return captured;
            }
        }
    }
}
