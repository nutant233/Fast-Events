package net.nutant.mixine2e;

/** Set by the mixin when it finds the {@code IEventBus.post} call site in {@link MixinPoster}. */
public final class Flags {
    public static volatile boolean injected;

    private Flags() {
    }
}
