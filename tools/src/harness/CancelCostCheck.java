package io.github.nutant.fastevents;

import java.util.function.Consumer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.*;

/** Compare observable delivery with Forge. Cancellation check counts are diagnostic only. */
public final class CancelCostCheck {
    @Cancelable
    public static final class Probe extends Event {
        int checks, hits, invocations;
        boolean cancel, restore;
        final StringBuilder trace = new StringBuilder();

        @Override public boolean isCancelable() {
            checks++;
            return true;
        }

        void hit(char id) {
            hits++;
            trace.append(id).append(isCanceled() ? '-' : '+');
        }
    }

    public static final class Subscriber {
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void first(Probe e) {
            e.hit('A');
            if (e.cancel) e.setCanceled(true);
        }

        @SubscribeEvent(priority = EventPriority.NORMAL, receiveCanceled = true)
        public void recover(Probe e) {
            e.hit('R');
            if (e.restore && e.isCanceled()) e.setCanceled(false);
        }

        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void last(Probe e) { e.hit('Z'); }
    }

    private static void register(IEventBus bus) {
        bus.register(new Subscriber());
        Consumer<Probe> before = e -> e.hit('B');
        Consumer<Probe> after = e -> e.hit('C');
        bus.addListener(EventPriority.HIGH, false, Probe.class, before);
        bus.addListener(EventPriority.LOW, true, Probe.class, after);
    }

    private record Delivery(String trace, int hits, int invocations, boolean result,
                            boolean canceled, EventPriority phase) {}

    private static Delivery post(IEventBus bus, Probe e, boolean wrapped, boolean repost) {
        e.trace.setLength(0);
        e.checks = e.hits = e.invocations = 0;
        boolean result = wrapped ? bus.post(e, (listener, event) -> {
            if (event != e) throw new AssertionError("invoker event identity");
            e.invocations++;
            // Forge rejects repeated phases. On reuse only, dispatch the listeners without markers.
            if (!repost || !(listener instanceof EventPriority)) listener.invoke(event);
        }) : bus.post(e);
        return new Delivery(e.trace.toString(), e.hits, e.invocations, result, e.isCanceled(), e.getPhase());
    }

    private static void compare(String label, IEventBus forge, IEventBus fast, Probe ref, Probe test,
                                boolean wrapped, boolean repost) {
        Delivery expected = post(forge, ref, wrapped, repost);
        Delivery actual = post(fast, test, wrapped, repost);
        if (!expected.equals(actual)) throw new AssertionError(label + " Forge=" + expected + " Fast=" + actual);
        System.out.printf("%s hits=%d trace=%s canceled=%s invoker=%d isCancelable(Forge/Fast)=%d/%d%n",
                label, actual.hits(), actual.trace(), actual.canceled(), actual.invocations(), ref.checks, test.checks);
    }

    private static void run(String stage, IEventBus forge, IEventBus fast, boolean wrapped) {
        String prefix = stage + (wrapped ? "/invoker/" : "/post/");
        compare(prefix + "normal", forge, fast, new Probe(), new Probe(), wrapped, false);
        Probe ref = new Probe(), test = new Probe();
        ref.cancel = test.cancel = true;
        compare(prefix + "cancel", forge, fast, ref, test, wrapped, false);
        ref.cancel = test.cancel = false;
        ref.restore = test.restore = true;
        compare(prefix + "repost-via-invoker", forge, fast, ref, test, true, true);
        ref = new Probe();
        test = new Probe();
        ref.cancel = test.cancel = ref.restore = test.restore = true;
        compare(prefix + "restore", forge, fast, ref, test, wrapped, false);
    }

    public static void main(String[] args) {
        FastEventBus fast = (FastEventBus) MinecraftForge.EVENT_BUS;
        IEventBus forge = BusBuilder.builder().build();
        register(forge);
        register(fast);
        run("initial", forge, fast, false);
        run("initial", forge, fast, true);
        var state = fast.stateFor(Probe.class);
        while (state.snapshot.mode == FastEventBus.Snapshot.WARMUP) fast.post(new Probe());
        if (state.snapshot.dispatcher == null) throw new AssertionError("generated path unavailable");
        run("generated", forge, fast, false);
        run("generated", forge, fast, true);
        System.out.println("CANCEL COST CHECK PASSED");
    }
}
