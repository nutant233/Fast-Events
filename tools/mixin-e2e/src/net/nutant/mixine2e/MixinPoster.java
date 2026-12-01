package net.nutant.mixine2e;

import net.minecraftforge.common.MinecraftForge;

/** Mixin target: the launch plugin must leave this class alone so the mixin below can inject into it. */
public final class MixinPoster {
    private MixinPoster() {
    }

    public static boolean post() {
        return MinecraftForge.EVENT_BUS.post(new MixinTargetEvent());
    }
}
