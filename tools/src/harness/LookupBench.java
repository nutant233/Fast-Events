package io.github.nutant.fastevents;

import java.util.Arrays;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.IEventBus;

/** One scenario per JVM; native mode never touches FastEventBus implementation types. */
public final class LookupBench {
    public static final class E extends Event { long value; }
    static volatile long sink;

    public static void main(String[] args) {
        final String mode = args[0];
        final boolean nativeMode = "native".equals(mode);
        final IEventBus bus = nativeMode ? BusBuilder.builder().build() : FastEventBus.build(BusBuilder.builder());
        for (int i = 0; i < 8; i++) bus.addListener(E.class, event -> event.value++);
        final E event = new E();
        final FastEventBus fast = nativeMode ? null : (FastEventBus) bus;
        final FastEventBus.EventState state = nativeMode ? null : fast.state(E.class);
        final FastDispatch.Holder holder = nativeMode ? null : FastDispatch.holder();
        final Runnable action = switch (mode) {
            case "native", "bus" -> () -> bus.post(event);
            case "state" -> () -> fast.state(E.class);
            case "fixed" -> () -> FastDispatch.postFixed(bus, event, holder);
            case "holder" -> () -> FastDispatch.post(bus, event, holder);
            case "direct-dispatch" -> () -> FastEventBus.dispatch(event, state);
            default -> throw new IllegalArgumentException(mode);
        };
        final int iterations = 2_000_000;
        for (int round = 0; round < 10; round++) for (int i = 0; i < iterations / 4; i++) action.run();
        final double[] samples = new double[7];
        for (int round = 0; round < samples.length; round++) {
            long start = System.nanoTime();
            for (int i = 0; i < iterations; i++) action.run();
            samples[round] = (System.nanoTime() - start) / (double) iterations;
        }
        Arrays.sort(samples);
        sink = event.value;
        System.out.printf("%s %.2f ns/op min=%.2f sink=%d%n", mode, samples[3], samples[0], sink);
    }
}
