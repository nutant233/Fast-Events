package io.github.nutant.fastevents;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Tells whether a class is targeted by any loaded Mixin config, without a compile-time dependency on Mixin.
 *
 * <p>This mod rewrites {@code IEventBus.post} call sites (and guards the event constructor) as a launch
 * plugin, in the same transformation phase as Mixin. If a mixin targets a class we already rewrote, its
 * {@code @At(INVOKE, target = "...IEventBus;post...")} or {@code @At("NEW")} injectors no longer find the
 * original instruction and Mixin fails the injection with {@code require = 1}. Leaving Mixin targets alone
 * fixes that; the only cost is those classes keeping the vanilla dispatch.</p>
 */
final class MixinAware {

    private static final Method GET_CONFIGS = method("org.spongepowered.asm.mixin.Mixins", "getConfigs");
    private static final Method GET_TARGETS = method("org.spongepowered.asm.mixin.transformer.IMixinConfig", "getTargets");

    private static int lastConfigCount = -1;
    private static volatile Set<String> targets = Collections.emptySet();

    private MixinAware() {
    }

    static boolean isTarget(final String internalName) {
        if (GET_CONFIGS == null || GET_TARGETS == null) {
            return false;
        }
        try {
            final Object configs = GET_CONFIGS.invoke(null);
            if (!(configs instanceof Set)) {
                return false;
            }
            final Set<?> set = (Set<?>) configs;
            // Rebuild when the number of configs changes; covers configs registered after startup.
            if (set.size() != lastConfigCount) {
                targets = collect(set);
                lastConfigCount = set.size();
            }
            return targets.contains(internalName.replace('/', '.'));
        } catch (final Throwable ignored) {
            // Mixin not bootstrapped yet means it cannot inject either, so there is nothing to protect.
            return false;
        }
    }

    private static Set<String> collect(final Set<?> configs) {
        final Set<String> result = new HashSet<>();
        for (final Object config : configs) {
            try {
                final Object names = GET_TARGETS.invoke(config);
                if (names instanceof Set) {
                    for (final Object name : (Set<?>) names) {
                        if (name instanceof String) {
                            result.add((String) name);
                        }
                    }
                }
            } catch (final Throwable ignored) {
                // one broken config must not hide the rest
            }
        }
        return result;
    }

    private static Method method(final String owner, final String name) {
        try {
            return Class.forName(owner, false, MixinAware.class.getClassLoader()).getMethod(name);
        } catch (final Throwable ignored) {
            return null;
        }
    }
}
