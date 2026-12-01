package io.github.nutant.fastevents;

import org.objectweb.asm.tree.ClassNode;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Rewrites {@code IEventBus} call sites in Mixin-target classes after Mixin has applied its injectors, so no
 * injector (on {@code post}, {@code register}, {@code addListener}, {@code unregister} or the event
 * constructor) can ever see the rewritten bytecode. Implemented reflectively to avoid a compile-time Mixin
 * dependency, and registered as a Mixin {@code IExtension}.
 *
 * <p>The launch plugin deliberately skips Mixin-target classes, so Mixin sees the original call sites; this
 * extension then rewrites them from {@code IExtension.postApply}, which Mixin invokes once per target class
 * after all of that class's mixins have been applied.</p>
 */
final class MixinPostRewrite {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private MixinPostRewrite() {
    }

    /** Idempotent; safe to call again if Mixin was not bootstrapped the first time. */
    static void register() {
        if (REGISTERED.get()) {
            return;
        }
        synchronized (MixinPostRewrite.class) {
            if (REGISTERED.get()) {
                return;
            }
            try {
                final ClassLoader loader = MixinPostRewrite.class.getClassLoader();
                final Object environment = Class.forName("org.spongepowered.asm.mixin.MixinEnvironment", false, loader)
                        .getMethod("getDefaultEnvironment").invoke(null);
                final Object transformer = environment.getClass().getMethod("getActiveTransformer").invoke(environment);
                if (transformer == null) {
                    return;
                }
                final Object extensions = transformer.getClass().getMethod("getExtensions").invoke(transformer);
                final Class<?> extensionType = Class.forName(
                        "org.spongepowered.asm.mixin.transformer.ext.IExtension", false, loader);
                final Object extension = Proxy.newProxyInstance(loader, new Class<?>[]{ extensionType },
                        new RewriterInvocationHandler());
                extensions.getClass().getMethod("add", extensionType).invoke(extensions, extension);
                REGISTERED.set(true);
            } catch (final Throwable ignored) {
                // Mixin absent or not bootstrapped yet; retried on the next class.
            }
        }
    }

    private static final class RewriterInvocationHandler implements InvocationHandler {
        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) {
            final String name = method.getName();
            if ("checkActive".equals(name)) {
                return Boolean.TRUE;
            }
            if ("postApply".equals(name) && args != null && args.length == 1) {
                try {
                    final Object context = args[0];
                    final Object node = context.getClass().getMethod("getClassNode").invoke(context);
                    if (node instanceof ClassNode) {
                        new PostCallRewriter().rewrite((ClassNode) node);
                    }
                } catch (final Throwable ignored) {
                    // one class failing to rewrite must not break the whole apply
                }
            }
            return null;
        }
    }
}
