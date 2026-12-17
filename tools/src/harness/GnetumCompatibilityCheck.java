package harness;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import io.github.nutant.fastevents.FastEventBus;
import io.github.nutant.fastevents.FastEventsPlugin;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import java.lang.reflect.InvocationTargetException;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import static org.objectweb.asm.Opcodes.*;

/** Run Gnetum's HUD loop without a graphics context. Only the rendering dependencies are stubs. */
public final class GnetumCompatibilityCheck extends ClassLoader {
    public static final class Probe extends Event {
        int hits;
        @Override public boolean isCancelable() { return true; }
    }
    private static final String GUI = "net/minecraftforge/client/gui/overlay/ForgeGui";
    private static final String HELPER = "me/decce/gnetum/EventBusHelper";

    private Class<?> define(ClassNode node) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        return defineClass(null, bytes, 0, bytes.length);
    }

    private static ClassNode read(JarFile jar, String name) throws Exception {
        ClassNode node = new ClassNode();
        try (var stream = jar.getInputStream(jar.getJarEntry(name + ".class"))) {
            new ClassReader(stream).accept(node, 0);
        }
        return node;
    }

    private void stub(String name) {
        ClassNode node = new ClassNode();
        node.visit(V17, ACC_PUBLIC, name, null, "java/lang/Object", null);
        if (name.endsWith("/Gnetum")) node.visitField(ACC_PUBLIC | ACC_STATIC, "rendering", "Z", null, null);
        define(node);
    }

    private static int transform(ClassNode node) {
        return new FastEventsPlugin().processClassWithFlags(ILaunchPluginService.Phase.AFTER,
                node, Type.getObjectType(node.name), "classloading");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var loader = new GnetumCompatibilityCheck();
        IEventBus bus = MinecraftForge.EVENT_BUS;
        try (var jar = new JarFile(args[0])) {
            Class<?> helper = loader.define(read(jar, HELPER));
            try {
                helper.getMethod("isShutdown").invoke(null);
                throw new AssertionError("expected original cast failure");
            } catch (InvocationTargetException expected) {
                if (!(expected.getCause() instanceof ClassCastException)) throw expected;
                System.out.println("Reproduced: " + expected.getCause());
            }
            loader.stub("me/decce/gnetum/Gnetum");
            loader.stub("com/mojang/blaze3d/vertex/PoseStack");
            loader.stub("net/minecraftforge/client/event/RenderGuiOverlayEvent");
            loader.stub("net/minecraftforge/client/event/RenderGuiEvent$Pre");
            loader.stub("net/minecraftforge/client/event/RenderGuiEvent$Post");
            ClassNode mixin = read(jar, "me/decce/gnetum/mixins/ForgeGuiMixin");
            MethodNode post = mixin.methods.stream().filter(m -> m.name.equals("gnetum$postEvent")
                    && Type.getArgumentTypes(m.desc).length == 4).findFirst().orElseThrow();
            ClassNode gui = new ClassNode();
            gui.visit(V17, ACC_PUBLIC, GUI, null, "java/lang/Object", null);
            MethodVisitor init = gui.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
            init.visitVarInsn(ALOAD, 0);
            init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            init.visitInsn(RETURN);
            init.visitMaxs(1, 1);
            init.visitEnd();
            check(transform(gui) == ILaunchPluginService.ComputeFlags.NO_REWRITE, "unmodified GUI");
            for (var insn : post.instructions) {
                if (insn instanceof MethodInsnNode m && m.owner.equals(mixin.name)) m.owner = GUI;
            }
            gui.methods.add(post);
            check(transform(gui) == ILaunchPluginService.ComputeFlags.COMPUTE_MAXS, "merged HUD loop");
            check(transform(gui) == ILaunchPluginService.ComputeFlags.NO_REWRITE, "idempotence");
            for (var insn : post.instructions) {
                if (insn instanceof MethodInsnNode m) check(!HELPER.equals(m.owner), m.name);
            }
            Class<?> cls = loader.define(gui);
            Object instance = cls.getConstructor().newInstance();
            var method = cls.getDeclaredMethods()[0];
            Consumer<Probe> listener = e -> { e.hits++; e.setCanceled(true); };
            IEventBusInvokeDispatcher invoke = IEventListener::invoke;
            bus.addListener(EventPriority.NORMAL, false, Probe.class, listener);
            Probe e = new Probe();
            check((boolean) method.invoke(instance, e, invoke, null, null) && e.hits == 1, "delivery and cancellation");
            bus.shutdown();
            e = new Probe();
            check(!(boolean) method.invoke(instance, e, invoke, null, null) && e.hits == 0, "shutdown");
            bus.start();
            for (int i = 0; i < 101; i++) bus.post(new Probe());
            e = new Probe();
            check((boolean) method.invoke(instance, e, invoke, null, null) && e.hits == 1, "after generation");
            bus.unregister(listener);
            e = new Probe();
            check(!(boolean) method.invoke(instance, e, invoke, null, null) && e.hits == 0, "unregister");
            check(FastEventBus.GuiAccess.getExceptionHandler() == bus, "default handler");
            RuntimeException failure = new RuntimeException("HUD listener");
            int[] reports = {0};
            IEventBus recording = FastEventBus.build(BusBuilder.builder().setExceptionHandler((owner, event, listeners, index, error) -> {
                check(error == failure && index == 1 && listeners[0] == EventPriority.NORMAL, "exception index");
                reports[0]++;
            }));
            recording.addListener(EventPriority.NORMAL, false, Probe.class, ignored -> { throw failure; });
            try {
                method.invoke(instance, new Probe(), invoke, null, null);
                throw new AssertionError("listener exception lost");
            } catch (InvocationTargetException expected) {
                check(expected.getCause() == failure && reports[0] == 1, "exception propagation");
            }
            System.out.println("GNETUM COMPATIBILITY CHECK PASSED");
        }
    }
}
