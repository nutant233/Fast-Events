// Java 8 smoke test and micro benchmark for the 1.16.5 build.
// Compiled to Java 8 bytecode and run on the Java 8 runtime that 1.16.5 actually uses, so the
// ClassLoader-based dispatcher definition (the only Java-8-specific code path) is exercised for real.
// The numbers printed here are the ones quoted in this branch's README.
package smoke;

import io.github.nutant.fastevents.FastDispatch;
import net.minecraftforge.eventbus.api.Cancelable;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

public final class Smoke {

    private static final boolean SKIP_BENCH = "1".equals(System.getenv("FASTEVENTS_SKIP_BENCH"));
    private static int failures;
    static long sink;

    private Smoke() {
    }

    public static void main(final String[] args) throws Exception {
        final IEventBus bus = io.github.nutant.fastevents.FastEventBus.build(net.minecraftforge.eventbus.api.BusBuilder.builder());

        final int[] hits = {0};
        for (int i = 0; i < 8; i++) {
            bus.addListener(EventPriority.NORMAL, false, Plain.class, e -> hits[0]++);
        }
        FastDispatch.post(new Plain(), FastDispatch.holder());
        check(hits[0] == 8, "8 consumer listeners dispatch, got " + hits[0]);

        final List<String> order = new ArrayList<String>();
        bus.addListener(EventPriority.HIGH, false, Ordered.class, e -> order.add("high"));
        bus.addListener(EventPriority.LOW, false, Ordered.class, e -> order.add("low"));
        bus.addListener(EventPriority.NORMAL, false, Ordered.class, e -> order.add("normal"));
        FastDispatch.post(new Ordered(), FastDispatch.holder());
        check(order.equals(Arrays.asList("high", "normal", "low")), "priority order, got " + order);

        final int[] cancelledHits = {0};
        bus.addListener(EventPriority.NORMAL, false, Cancellable.class, e -> cancelledHits[0]++);
        final Cancellable cancelled = new Cancellable();
        cancelled.setCanceled(true);
        check(FastDispatch.post(cancelled, FastDispatch.holder()), "cancelled post returns true");
        check(cancelledHits[0] == 0, "cancelled event skips normal listeners, got " + cancelledHits[0]);

        final int[] lateHits = {0};
        FastDispatch.post(new LateJoin(), FastDispatch.holder());
        bus.addListener(EventPriority.NORMAL, false, LateJoin.class, e -> lateHits[0]++);
        FastDispatch.post(new LateJoin(), FastDispatch.holder());
        check(lateHits[0] == 1, "listener registered after the first dispatch fires, got " + lateHits[0]);

        FastDispatch.Holder fixed = FastDispatch.holder();
        for (int i = 0; i < 100; i++) FastDispatch.postFixed(new Plain(), fixed);
        check(hits[0] == 808 && ((io.github.nutant.fastevents.FastEventBus) bus).activeDispatchers() == 1,
                "Java 8 generated dispatcher executes");
        final int before = hits[0];
        FastDispatch.post(new Plain(), null);
        check(hits[0] == before + 8, "null holder falls back to the vanilla post");

        final IEventBus privateBus = new net.minecraftforge.eventbus.EventBus(
                net.minecraftforge.eventbus.api.BusBuilder.builder());
        final int[] privateHits = {0};
        privateBus.addListener(EventPriority.NORMAL, false, Plain.class, e -> privateHits[0]++);
        privateBus.post(new Plain());
        check(privateHits[0] == 1, "a private bus keeps its own listeners, got " + privateHits[0]);

        loaderMechanism();

        System.out.println();
        System.out.println("Java " + System.getProperty("java.version"));
        if (!SKIP_BENCH) System.out.println("one thread, ns per post, 8 listeners unless stated");
        consumers(bus);
        subscribers(bus);
        wide(bus, 128, 60_000);
        wide(bus, 512, 20_000);

        System.out.println();
        System.out.println(failures == 0 ? "SMOKE PASSED" : ("SMOKE FAILED: " + failures));
        System.exit(failures == 0 ? 0 : 1);
    }

    // Reproduces the 1.16.5 class loader shape: a child loader (like modlauncher's TransformingClassLoader)
    // whose parent is the system class loader, and a class that only exists in a jar appended to that parent
    // at runtime - exactly what FastEventsPlugin.expose() does with the mod's own jar.
    private static void loaderMechanism() {
        final String probeDir = System.getProperty("fastevents.probe.dir");
        if (probeDir == null) {
            return;
        }
        try {
            final ClassLoader system = ClassLoader.getSystemClassLoader();
            final boolean hiddenBefore = !visible(system, "probe.Probe");
            final File jar = jarOf(probeDir);
            final Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
            addURL.setAccessible(true);
            addURL.invoke(system, jar.toURI().toURL());
            final ClassLoader gameLike = new URLClassLoader(new URL[0], system);
            final Class<?> probe = Class.forName("probe.Probe", true, gameLike);
            check(hiddenBefore, "probe class is invisible before the jar is appended");
            check(probe.getClassLoader() == system, "a child loader like the game's delegates to the parent");
            check("probe-ok".equals(probe.getMethod("hello").invoke(null)), "the appended jar is loadable and usable");
            new io.github.nutant.fastevents.FastEventsPlugin();
            check(true, "launch plugin initialises without throwing");
        } catch (final Throwable throwable) {
            check(false, "class loader mechanism: " + throwable);
        }
    }

    private static boolean visible(final ClassLoader loader, final String name) {
        try {
            Class.forName(name, false, loader);
            return true;
        } catch (final Throwable notVisible) {
            return false;
        }
    }

    private static File jarOf(final String classDir) throws Exception {
        final File dir = new File(classDir);
        final File jar = File.createTempFile("fastevents-probe", ".jar");
        jar.deleteOnExit();
        final JarOutputStream out = new JarOutputStream(new FileOutputStream(jar));
        addToJar(out, dir, dir);
        out.close();
        return jar;
    }

    private static void addToJar(final JarOutputStream out, final File root, final File file) throws Exception {
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (final File child : children) {
                    addToJar(out, root, child);
                }
            }
            return;
        }
        final String name = root.toURI().relativize(file.toURI()).getPath();
        out.putNextEntry(new JarEntry(name));
        final InputStream in = new FileInputStream(file);
        final byte[] buffer = new byte[8192];
        for (int read = in.read(buffer); read > 0; read = in.read(buffer)) {
            out.write(buffer, 0, read);
        }
        in.close();
        out.closeEntry();
    }

    private static void consumers(final IEventBus bus) {
        final IEventBus vanilla = net.minecraftforge.eventbus.api.BusBuilder.builder().build();
        final int[] vanillaHits = {0};
        for (int i = 0; i < 8; i++) {
            vanilla.addListener(EventPriority.NORMAL, false, ConsumerV.class, e -> vanillaHits[0]++);
        }
        final int[] fastHits = {0};
        for (int i = 0; i < 8; i++) {
            bus.addListener(EventPriority.NORMAL, false, ConsumerF.class, e -> fastHits[0]++);
        }
        final FastDispatch.Holder holder = FastDispatch.holder();
        report("addListener(consumer)", 200_000, 500_000,
                run(500_000, 200_000, new Runnable() {
                    @Override
                    public void run() {
                        vanilla.post(new ConsumerV());
                    }
                }),
                run(500_000, 200_000, new Runnable() {
                    @Override
                    public void run() {
                        FastDispatch.post(new ConsumerF(), holder);
                    }
                }));
        check(vanillaHits[0] == fastHits[0], "both paths dispatched the same number of events");
    }

    private static void subscribers(final IEventBus bus) {
        final IEventBus vanilla = net.minecraftforge.eventbus.api.BusBuilder.builder().build();
        vanilla.register(new SubscriberV());
        bus.register(new SubscriberF());
        final FastDispatch.Holder holder = FastDispatch.holder();
        report("@SubscribeEvent", 200_000, 500_000,
                run(500_000, 200_000, new Runnable() {
                    @Override
                    public void run() {
                        vanilla.post(new SubV());
                    }
                }),
                run(500_000, 200_000, new Runnable() {
                    @Override
                    public void run() {
                        FastDispatch.post(new SubF(), holder);
                    }
                }));
    }

    private static void wide(final IEventBus bus, final int count, final int iterations) {
        final IEventBus vanilla = net.minecraftforge.eventbus.api.BusBuilder.builder().build();
        for (int i = 0; i < count; i++) {
            vanilla.addListener(EventPriority.NORMAL, false, WideV.class, e -> sink += 1);
        }
        for (int i = 0; i < count; i++) {
            bus.addListener(EventPriority.NORMAL, false, WideF.class, e -> sink += 1);
        }
        final FastDispatch.Holder holder = FastDispatch.holder();
        final int warmup = 20_000;
        report(count + " listeners", warmup, iterations,
                run(iterations, warmup, new Runnable() {
                    @Override
                    public void run() {
                        vanilla.post(new WideV());
                    }
                }),
                run(iterations, warmup, new Runnable() {
                    @Override
                    public void run() {
                        FastDispatch.post(new WideF(), holder);
                    }
                }));
    }

    private static void report(final String label, final int warmup, final int iterations,
                               final long vanilla, final long fast) {
        if (SKIP_BENCH) return;
        System.out.println(String.format("%-22s vanilla %9.1f ns   Fast-Events %8.1f ns   (%d warmup, %d iterations)",
                label, vanilla / (double) iterations, fast / (double) iterations, warmup, iterations));
    }

    private static long run(final int iterations, final int warmup, final Runnable body) {
        if (SKIP_BENCH) {
            // Exercise generation and one subsequent dispatch, without timing either path.
            for (int i = 0; i < 101; i++) body.run();
            return 0;
        }
        for (int i = 0; i < warmup; i++) {
            body.run();
        }
        final long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            body.run();
        }
        return System.nanoTime() - start;
    }

    private static void check(final boolean condition, final String message) {
        if (condition) {
            System.out.println("  [ok]   " + message);
        } else {
            failures++;
            System.out.println("  [FAIL] " + message);
        }
    }

    public static class Plain extends Event {
    }

    public static class Ordered extends Event {
    }

    public static class LateJoin extends Event {
    }

    public static class ConsumerV extends Event {
    }

    public static class ConsumerF extends Event {
    }

    public static class SubV extends Event {
    }

    public static class SubF extends Event {
    }

    public static class WideV extends Event {
    }

    public static class WideF extends Event {
    }

    @Cancelable
    public static class Cancellable extends Event {
        @Override
        public boolean isCancelable() {
            return true;
        }
    }

    public static final class SubscriberV {
        @SubscribeEvent public void a(final SubV event) { sink += 1; }
        @SubscribeEvent public void b(final SubV event) { sink += 1; }
        @SubscribeEvent public void c(final SubV event) { sink += 1; }
        @SubscribeEvent public void d(final SubV event) { sink += 1; }
        @SubscribeEvent public void e(final SubV event) { sink += 1; }
        @SubscribeEvent public void f(final SubV event) { sink += 1; }
        @SubscribeEvent public void g(final SubV event) { sink += 1; }
        @SubscribeEvent public void h(final SubV event) { sink += 1; }
    }

    public static final class SubscriberF {
        @SubscribeEvent public void a(final SubF event) { sink += 1; }
        @SubscribeEvent public void b(final SubF event) { sink += 1; }
        @SubscribeEvent public void c(final SubF event) { sink += 1; }
        @SubscribeEvent public void d(final SubF event) { sink += 1; }
        @SubscribeEvent public void e(final SubF event) { sink += 1; }
        @SubscribeEvent public void f(final SubF event) { sink += 1; }
        @SubscribeEvent public void g(final SubF event) { sink += 1; }
        @SubscribeEvent public void h(final SubF event) { sink += 1; }
    }
}
