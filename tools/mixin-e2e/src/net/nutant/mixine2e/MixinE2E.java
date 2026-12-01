package net.nutant.mixine2e;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.common.Mod;

/**
 * End-to-end check that a Mixin targeting an {@code IEventBus.post} call site still applies, and that the
 * class is rewritten afterwards (so the post goes through {@code FastDispatch}).
 */
@Mod("mixine2e")
public final class MixinE2E {

    public MixinE2E() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, MixinE2E::onStarted);
    }

    private static void onStarted(final ServerStartedEvent event) {
        try {
            run();
        } catch (final Throwable throwable) {
            System.out.println("[MIXIN-E2E] FATAL " + throwable);
            throwable.printStackTrace();
        } finally {
            System.out.flush();
            try {
                Thread.sleep(1000L);
            } catch (final InterruptedException ignored) {
            }
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }

    private static void run() throws Exception {
        final Class<?> dispatch = Class.forName("io.github.nutant.fastevents.FastDispatch");
        final java.lang.reflect.Method debug = dispatch.getMethod("debugDispatchers");
        final int before = (Integer) debug.invoke(null);

        MixinPoster.post();

        final int after = (Integer) debug.invoke(null);
        System.out.println("[MIXIN-E2E] mixin injector found the post call site: " + Flags.injected);
        System.out.println("[MIXIN-E2E] post site rewritten after Mixin (dispatcher created): "
                + (after > before) + " (" + before + " -> " + after + ")");
        System.out.println("[MIXIN-E2E] DONE");
    }
}
