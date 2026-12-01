package net.nutant.mixine2e;

import net.minecraftforge.eventbus.api.Event;

/** Posted only by {@link MixinPoster}, so a dispatcher for it can only come from the rewritten call site. */
public final class MixinTargetEvent extends Event {
    public MixinTargetEvent() {
    }

    @Override
    public boolean isCancelable() {
        return false;
    }
}
