package net.nutant.mixine2e.mixin;

import net.nutant.mixine2e.Flags;
import net.nutant.mixine2e.MixinPoster;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Injects at the {@code IEventBus.post} call site inside {@link MixinPoster}. This only works if Fast-Events
 * left the class untouched in the launch phase; the class is expected to be rewritten later, from the Mixin
 * {@code IExtension.postApply} hook. {@code post} returns boolean, hence {@code CallbackInfoReturnable}.
 */
@Mixin(MixinPoster.class)
public class MixinPosterMixin {

    @Inject(method = "post", at = @At(value = "INVOKE",
            target = "Lnet/minecraftforge/eventbus/api/IEventBus;post(Lnet/minecraftforge/eventbus/api/Event;)Z"))
    private static void mixine2e$postSite(final CallbackInfoReturnable<Boolean> callback) {
        Flags.injected = true;
    }
}
