package harness;

import io.github.nutant.fastevents.CachedListenerList;
import io.github.nutant.fastevents.FastDispatch;
import io.github.nutant.fastevents.FastEventBus;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.BusBuilder;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventListenerHelper;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.GenericEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.IEventListener;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 一次 JVM 只测一个场景。之前把多个场景放同一个 JVM 里跑，共享的 invoke 调用点会被
 * 前面的场景污染，最后一个场景的数值会莫名其妙翻倍，所以改成"一个用例一个进程"。
 */
public final class Bench {

    private static final int WARMUP = Integer.getInteger("bench.warmup", 6);
    private static final int ROUNDS = Integer.getInteger("bench.rounds", 7);
    private static final int POSTS = Integer.getInteger("bench.posts", 2_000_000);
    private static final long WINDOW = Long.getLong("bench.windowMs", 0) * 1_000_000L;
    private static final long[] startsUs = new long[ROUNDS];
    private static final long[] operations = new long[ROUNDS];
    private static boolean plainList;
    private static String which;
    private static long sink;
    private static Object escape;

    public static void main(String[] args) {
        which = args.length > 0 ? args[0] : "eight-native";
        boolean nativeBus = which.endsWith("-native");
        plainList = nativeBus || which.endsWith("-plain") || Boolean.getBoolean("bench.plainList");
        if (which.equals("generation-first") || which.equals("generation-warm")) {
            generation(which.equals("generation-first"));
            return;
        }
        IEventBus bus = nativeBus ? BusBuilder.builder().build() : MinecraftForge.EVENT_BUS;
        FastDispatch.Holder holder = FastDispatch.holder();
        switch (which) {
            case "empty-native", "empty-fast", "empty-fixed" -> posts(1, 0, switch (which) {
                case "empty-native" -> () -> { if (bus.post(new EmptyEvent())) sink++; };
                case "empty-fixed" -> () -> { if (FastDispatch.postFixed(bus, new EmptyEvent(), holder)) sink++; };
                default -> () -> { if (FastDispatch.post(bus, new EmptyEvent(), holder)) sink++; };
            });
            case "one-native", "one-fast", "one-fixed" -> {
                bus.addListener(EventPriority.NORMAL, false, OneEvent.class, e -> sink++);
                posts(1, 1, switch (which) {
                    case "one-native" -> () -> { if (bus.post(new OneEvent())) sink++; };
                    case "one-fixed" -> () -> { if (FastDispatch.postFixed(bus, new OneEvent(), holder)) sink++; };
                    default -> () -> { if (FastDispatch.post(bus, new OneEvent(), holder)) sink++; };
                });
            }
            case "eight-native", "eight-fast", "eight-dispatch-only", "eight-bus", "eight-plain" -> {
                registerEight(bus);
                posts(1, 8, switch (which) {
                    case "eight-native", "eight-bus" -> () -> { if (bus.post(new EightEvent())) sink++; };
                    case "eight-fast" -> () -> { if (FastDispatch.postFixed(bus, new EightEvent(), holder)) sink++; };
                    default -> () -> { if (FastDispatch.post(bus, new EightEvent(), holder)) sink++; };
                });
            }
            case "eight-markers-native", "eight-markers" -> {
                for (EventPriority priority : new EventPriority[]{
                        EventPriority.HIGHEST, EventPriority.HIGHEST, EventPriority.HIGH, EventPriority.HIGH,
                        EventPriority.NORMAL, EventPriority.NORMAL, EventPriority.LOW, EventPriority.LOWEST}) {
                    bus.addListener(priority, false, MarkedEvent.class, e -> sink++);
                }
                posts(1, 8, nativeBus
                        ? () -> { if (bus.post(new MarkedEvent())) sink++; }
                        : () -> { if (FastDispatch.post(bus, new MarkedEvent(), holder)) sink++; });
            }
            case "asm-native", "asm-fast" -> {
                bus.register(new AsmListener());
                posts(1, 8, nativeBus
                        ? () -> { if (bus.post(new AsmEvent())) sink++; }
                        : () -> { if (FastDispatch.post(bus, new AsmEvent(), holder)) sink++; });
            }
            case "arg1-native", "arg1-fast" -> {
                Arg1Listener listener = new Arg1Listener();
                bus.addListener(listener::a);
                bus.addListener(listener::b);
                bus.addListener(listener::c);
                bus.addListener(listener::d);
                bus.addListener(listener::e);
                bus.addListener(listener::f);
                bus.addListener(listener::g);
                bus.addListener(listener::h);
                posts(1, 8, nativeBus
                        ? () -> { if (bus.post(new Arg1Event())) sink++; }
                        : () -> { if (FastDispatch.post(bus, new Arg1Event(), holder)) sink++; });
            }
            case "generic-native", "generic-fast", "generic-miss-native", "generic-miss-fast" -> {
                bus.register(new Generic8());
                boolean miss = which.startsWith("generic-miss");
                Class<?> filter = miss ? Integer.class : String.class;
                posts(1, miss ? 0 : 8, nativeBus
                        ? () -> { if (bus.post(new GenericBenchEvent<>(filter))) sink++; }
                        : () -> { if (FastDispatch.post(bus, new GenericBenchEvent<>(filter), holder)) sink++; });
            }
            case "alloc" -> time("allocation", POSTS, 1, 1, () -> {
                escape = new EightEvent();
                sink++;
            });
            // ClassLoaderFactory caches the wrapper by Method, including for subclasses.
            case "asm-wrapper-gen", "asm-wrapper-cache" -> time("lookup", POSTS, 1, 1, () -> {
                try {
                    escape = WrapperFactory.INSTANCE.wrapper(REG_METHOD);
                    sink++;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            case "lambda-gen" -> time("creation", POSTS, 1, 1, () -> {
                try {
                    escape = (IEventListener) LAMBDA_FACTORY.invokeExact(new RegListener());
                    sink++;
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            });
            case "asm-parse" -> time("class", 10_000, 1, 1, () -> {
                var node = new org.objectweb.asm.tree.ClassNode();
                new org.objectweb.asm.ClassReader(PARSE_BYTES).accept(node, 0);
                escape = node;
                sink++;
            });
            case "wide-native", "wide-fast" -> {
                int count = args.length > 1 ? Integer.parseInt(args[1]) : 100;
                for (int i = 0; i < count; i++) {
                    bus.addListener(EventPriority.NORMAL, false, WideEvent.class, e -> sink++);
                }
                time("post", POSTS / 10, 1, count, nativeBus
                        ? () -> { if (bus.post(new WideEvent())) sink++; }
                        : () -> { if (FastDispatch.post(bus, new WideEvent(), holder)) sink++; });
            }
            case "alt-native", "alt-shared", "alt-split", "alt3-native", "alt3-shared", "alt3-split",
                    "multi16-native", "multi16-shared", "multi16-split", "multi16-plain" -> {
                int types = which.startsWith("multi16") ? 16 : which.startsWith("alt3") ? 3 : 2;
                int listeners = types == 16 ? 2 : 8;
                FastDispatch.Holder[] holders = new FastDispatch.Holder[types];
                for (int i = 0; i < types; i++) {
                    holders[i] = which.endsWith("-split") ? FastDispatch.holder() : holder;
                    for (int j = 0; j < listeners; j++) {
                        bus.addListener(EventPriority.NORMAL, false, MULTI_TYPES[i], e -> sink++);
                    }
                }
                posts(types, listeners, nativeBus ? () -> {
                    for (int i = 0; i < types; i++) {
                        if (bus.post(MULTI_FACTORIES[i].get())) sink++;
                    }
                } : () -> {
                    for (int i = 0; i < types; i++) {
                        if (FastDispatch.post(bus, MULTI_FACTORIES[i].get(), holders[i])) sink++;
                    }
                });
            }
            case "churn-impact" -> {
                registerEight(bus);
                FastDispatch.Holder[] holders = new FastDispatch.Holder[8];
                for (int i = 0; i < holders.length; i++) {
                    holders[i] = FastDispatch.holder();
                    for (int j = 0; j < 100; j++) FastDispatch.post(bus, new EightEvent(), holders[i]);
                }
                checkDispatchers(1);
                Consumer<ChurnEvent> consumer = e -> sink++;
                for (int round = 0; round < 200; round++) {
                    bus.addListener(EventPriority.NORMAL, false, ChurnEvent.class, consumer);
                    bus.unregister(consumer);
                }
                checkDispatchers(1);
                posts(holders.length, 8, () -> {
                    for (var site : holders) FastDispatch.post(bus, new EightEvent(), site);
                });
            }
            case "dispatcher-churn", "churn-native", "churn-fast" -> {
                int cycles = args.length > 1 ? Integer.parseInt(args[1]) : 500;
                Consumer<ChurnEvent> consumer = e -> sink++;
                // After three invalidations the fast bus stays in loop mode.
                time("cycle", cycles, 1, 100, () -> {
                    bus.addListener(EventPriority.NORMAL, false, ChurnEvent.class, consumer);
                    for (int i = 0; i < 100; i++) bus.post(new ChurnEvent());
                    bus.unregister(consumer);
                });
            }
            case "unregister-n10", "unregister-n1000" -> {
                final int count = which.endsWith("1000") ? 1_000 : 10;
                final ListenerList list = new ListenerList();
                for (int i = 0; i < count; i++) {
                    list.register(0, EventPriority.NORMAL, e -> sink += 1);
                }
                final IEventListener probe = e -> sink += 2;
                time("cycle", 20_000, 1, 0, () -> {
                    list.register(0, EventPriority.NORMAL, probe);
                    list.unregister(0, probe);
                });
            }
            case "unregister-all", "unregister-one" -> {
                for (int i = 0; i < 1_000; i++) {
                    new ListenerList();
                }
                final ListenerList list = new ListenerList();
                final IEventListener listener = e -> sink += 0;
                if ("unregister-all".equals(which)) {
                    time("cycle", 500, 1, 0, () -> {
                        list.register(0, EventPriority.NORMAL, listener);
                        ListenerList.unregisterAll(0, listener);
                    });
                } else {
                    time("cycle", 20_000, 1, 0, () -> {
                        list.register(0, EventPriority.NORMAL, listener);
                        list.unregister(0, listener);
                    });
                }
            }
            default -> throw new IllegalArgumentException("unknown case " + which);
        }
    }

    private static void registerEight(IEventBus bus) {
        for (int i = 0; i < 8; i++) bus.addListener(EventPriority.NORMAL, false, EightEvent.class, e -> sink++);
    }

    private static void checkDispatchers(int expected) {
        int active = FastDispatch.debugDispatchers();
        if (active != expected) throw new AssertionError(which + " expected " + expected + " dispatchers, got " + active);
    }

    // The controller releases both processes only after they have reached the same round.
    private static void ready(int round) {
        if (WINDOW == 0) return;
        System.out.println("READY " + round);
        try {
            if (System.in.read() != 'g') throw new IllegalStateException("Benchmark controller disconnected");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        if (round >= 0) {
            Instant now = Instant.now();
            startsUs[round] = now.getEpochSecond() * 1_000_000L + now.getNano() / 1000;
        }
    }

    private static void generation(boolean first) {
        long[] samples = new long[first ? 1 : ROUNDS];
        for (int round = first ? 0 : -WARMUP; round < samples.length; round++) {
            // Each bus owns fresh state. Re-registering on one bus would hit permanent fallback.
            IEventBus bus = FastEventBus.build(BusBuilder.builder());
            registerEight(bus);
            long before = sink;
            for (int i = 0; i < 99; i++) bus.post(new EightEvent());
            checkDispatchers(0);
            ready(round);
            long start = System.nanoTime();
            bus.post(new EightEvent());
            long elapsed = System.nanoTime() - start;
            checkDispatchers(1);
            checkHits(before, 800);
            if (round >= 0) {
                samples[round] = elapsed;
                operations[round] = 1;
            }
        }
        report("generation", samples);
    }

    private static void posts(int perIteration, int listeners, Runnable body) {
        time("post", POSTS / perIteration, perIteration, listeners, body);
    }

    private static void time(String unit, int iterations, int perIteration, int hits, Runnable body) {
        long[] samples = new long[ROUNDS];
        for (int round = -WARMUP; round < ROUNDS; round++) {
            int batch = WINDOW == 0 ? (round < 0 ? iterations / 2 : iterations)
                    : Math.min(8192, Math.max(1, iterations / 64));
            long count = 0;
            long before = sink;
            ready(round);
            long start = System.nanoTime();
            long elapsed;
            do {
                for (int i = 0; i < batch; i++) body.run();
                count += batch;
                elapsed = System.nanoTime() - start;
            } while (elapsed < WINDOW);
            checkHits(before, count * perIteration * hits);
            if (round >= 0) {
                samples[round] = elapsed;
                operations[round] = count * perIteration;
            }
        }
        if (!which.endsWith("-native")) {
            if (unit.equals("post")) {
                int expected = which.startsWith("empty-") ? 0 : which.equals("churn-impact") ? 1 : perIteration;
                checkDispatchers(expected);
            } else if (unit.equals("cycle")) {
                checkDispatchers(0);
            }
        }
        report(unit, samples);
    }

    private static void checkHits(long before, long expected) {
        if (sink - before != expected)
            throw new AssertionError(which + " expected " + expected + " hits, got " + (sink - before));
    }

    private static void report(String unit, long[] samples) {
        if (WINDOW != 0) {
            int n = samples.length;
            System.out.printf(Locale.ROOT, "PAIR {\"unit\":\"%s\",\"operations\":%s,\"elapsedNs\":%s,\"startsUs\":%s,\"java\":\"%s\"}%n",
                    unit, Arrays.toString(Arrays.copyOf(operations, n)), Arrays.toString(samples),
                    Arrays.toString(Arrays.copyOf(startsUs, n)), Runtime.version());
            return;
        }
        System.out.printf(Locale.ROOT, "SAMPLES {\"unit\":\"%s\",\"operations\":%d,\"elapsedNs\":%s,\"java\":\"%s\"}%n",
                unit, operations[0], Arrays.toString(samples), Runtime.version());
        Arrays.sort(samples);
        int mid = samples.length / 2;
        double median = (samples[mid] + samples[(samples.length - 1) / 2]) / (2.0 * operations[0]);
        System.out.printf(Locale.ROOT, "%-24s %.3f ns/%s (sink=%d)%n", which, median, unit, sink);
    }

    private static ListenerList listenerList() {
        ListenerList parent = EventListenerHelper.getListenerList(Event.class);
        return plainList ? new ListenerList(parent) : new CachedListenerList(parent);
    }

    public static class EmptyEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class EightEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class AsmEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static final class AsmListener {
        @SubscribeEvent public void a(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void b(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void c(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void d(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void e(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void f(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void g(AsmEvent e) { sink += 1; }
        @SubscribeEvent public void h(AsmEvent e) { sink += 1; }
    }

    public static final class Generic8 {
        @SubscribeEvent public void a(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void b(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void c(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void d(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void e(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void f(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void g(GenericBenchEvent<String> e) { sink += 1; }
        @SubscribeEvent public void h(GenericBenchEvent<String> e) { sink += 1; }
    }

    public static class GenericBenchEvent<T> extends GenericEvent<T> {
        public static final ListenerList LL = listenerList();

        public GenericBenchEvent() { super(); }

        public GenericBenchEvent(final Class<T> type) { super(type); }

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    private static final Method REG_METHOD = regMethod();

    private static final byte[] PARSE_BYTES = parseBytes();

    private static byte[] parseBytes() {
        try (java.io.InputStream in = Bench.class.getClassLoader()
                .getResourceAsStream("harness/Bench$AsmListener.class")) {
            return in.readAllBytes();
        } catch (final Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static final MethodHandle LAMBDA_FACTORY = lambdaFactory();

    private static Method regMethod() {
        try {
            return RegListener.class.getDeclaredMethod("onReg", RegEvent.class);
        } catch (final Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static MethodHandle lambdaFactory() {
        try {
            final MethodHandle handle = MethodHandles.lookup().unreflect(REG_METHOD);
            final MethodType factoryType = MethodType.methodType(IEventListener.class, RegListener.class);
            return LambdaMetafactory.metafactory(MethodHandles.lookup(), "invoke", factoryType,
                    MethodType.methodType(void.class, Event.class), handle,
                    MethodType.methodType(void.class, RegEvent.class)).getTarget();
        } catch (final Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    static final class WrapperFactory extends net.minecraftforge.eventbus.ClassLoaderFactory {
        static final WrapperFactory INSTANCE = new WrapperFactory();

        Class<?> wrapper(final Method method) throws Exception {
            return createWrapper(method);
        }
    }

    public static final class RegListener {
        @SubscribeEvent public void onReg(final RegEvent event) { }
    }

    public static class RegEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class ChurnEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class WideEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class Arg1Event extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static final class Arg1Listener {
        public void a(Arg1Event e) { sink += 1; }
        public void b(Arg1Event e) { sink += 1; }
        public void c(Arg1Event e) { sink += 1; }
        public void d(Arg1Event e) { sink += 1; }
        public void e(Arg1Event e) { sink += 1; }
        public void f(Arg1Event e) { sink += 1; }
        public void g(Arg1Event e) { sink += 1; }
        public void h(Arg1Event e) { sink += 1; }
    }

    public static class MarkedEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class OneEvent extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    // Sixteen distinct event classes, each with its own listener list.
    public static class MultiEvent0 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent1 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent2 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent3 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent4 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent5 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent6 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent7 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent8 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent9 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent10 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent11 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent12 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent13 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent14 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    public static class MultiEvent15 extends Event {
        public static final ListenerList LL = listenerList();

        @Override public ListenerList getListenerList() { return LL; }
        @Override public boolean isCancelable() { return false; }
    }

    static final Class<? extends Event>[] MULTI_TYPES = new Class[]{
            MultiEvent0.class, MultiEvent1.class, MultiEvent2.class, MultiEvent3.class,
            MultiEvent4.class, MultiEvent5.class, MultiEvent6.class, MultiEvent7.class,
            MultiEvent8.class, MultiEvent9.class, MultiEvent10.class, MultiEvent11.class,
            MultiEvent12.class, MultiEvent13.class, MultiEvent14.class, MultiEvent15.class};

    static final java.util.function.Supplier<Event>[] MULTI_FACTORIES = new java.util.function.Supplier[]{
            MultiEvent0::new, MultiEvent1::new, MultiEvent2::new, MultiEvent3::new,
            MultiEvent4::new, MultiEvent5::new, MultiEvent6::new, MultiEvent7::new,
            MultiEvent8::new, MultiEvent9::new, MultiEvent10::new, MultiEvent11::new,
            MultiEvent12::new, MultiEvent13::new, MultiEvent14::new, MultiEvent15::new};
}
