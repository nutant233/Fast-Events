package io.github.nutant.fastevents;

import cpw.mods.modlauncher.Launcher;
import cpw.mods.modlauncher.LaunchPluginHandler;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.LinkedHashMap;

public final class FastEventsLocator implements IModFileCandidateLocator {

    private static final Logger LOGGER = LogManager.getLogger("FastEvents");

    public FastEventsLocator() {
        inject();
    }

    @Override
    public void findCandidates(final ILaunchContext context, final IDiscoveryPipeline pipeline) {
        inject();
    }

    static void inject() {
        try {
            final Object launcher = Launcher.INSTANCE;
            if (launcher == null) {
                // Not running under ModLauncher (e.g. the offline harness): nothing to inject into.
                return;
            }
            final Object handler = UnsafeAccess.read(launcher, Launcher.class, "launchPlugins");
            if (!(handler instanceof LaunchPluginHandler pluginHandler)) {
                fail("unexpected launch plugin handler", null);
                return;
            }
            final Object plugins = UnsafeAccess.read(pluginHandler, LaunchPluginHandler.class, "plugins");
            if (!(plugins instanceof Map map)) {
                fail("unexpected launch plugin map", null);
                return;
            }
            final ILaunchPluginService existing = (ILaunchPluginService) map.get("fastevents");
            if (existing != null) {
                return;
            }
            final Map<String, ILaunchPluginService> ordered = new LinkedHashMap<>(map);
            ordered.put("fastevents", new FastEventsPlugin());
            UnsafeAccess.write(pluginHandler, LaunchPluginHandler.class, "plugins", ordered);
            LOGGER.info("[FastEvents] launch plugin order: {}", String.join(", ", ordered.keySet()));
        } catch (final Exception | LinkageError throwable) {
            fail("cannot inject the launch plugin", throwable);
        }
    }

    private static void fail(final String reason, final Throwable throwable) {
        LOGGER.error("[FastEvents] {}, this install is inactive; put the jar on the launch classpath instead",
                reason, throwable);
    }

    static final class UnsafeAccess {
        private static final sun.misc.Unsafe UNSAFE;
        private static final boolean OK;

        static {
            sun.misc.Unsafe unsafe = null;
            try {
                final Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                unsafe = (sun.misc.Unsafe) field.get(null);
            } catch (final ReflectiveOperationException | SecurityException ignored) {
            }
            UNSAFE = unsafe;
            OK = unsafe != null;
        }

        static void write(final Object target, final Class<?> owner, final String name, final Object value) throws Exception {
            if (!OK) throw new IllegalStateException("Unsafe is unavailable");
            UNSAFE.putObject(target, UNSAFE.objectFieldOffset(owner.getDeclaredField(name)), value);
        }

        static Object read(final Object target, final Class<?> owner, final String name) throws Exception {
            if (!OK) {
                throw new IllegalStateException("Unsafe is unavailable");
            }
            final long offset = UNSAFE.objectFieldOffset(owner.getDeclaredField(name));
            return UNSAFE.getObject(target, offset);
        }
    }
}
