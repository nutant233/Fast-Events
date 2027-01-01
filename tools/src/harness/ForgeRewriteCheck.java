package harness;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import io.github.nutant.fastevents.*;
import net.minecraftforge.eventbus.api.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import java.util.jar.JarFile;

/** Exercise the actual builder chain without bootstrapping unrelated Minecraft classes. */
public final class ForgeRewriteCheck extends ClassLoader {
    public static final class Probe extends Event { public int hits; }
    public static void main(String[] args) throws Exception {
        ClassNode node = new ClassNode();
        try (var jar = new JarFile(args[0]); var stream = jar.getInputStream(jar.getJarEntry(PostCallRewriter.BUS_OWNER + ".class"))) {
            new ClassReader(stream).accept(node, 0);
        }
        int flags = new FastEventsPlugin().processClassWithFlags(ILaunchPluginService.Phase.AFTER, node,
                Type.getObjectType(node.name), "classloading");
        if (flags != ILaunchPluginService.ComputeFlags.COMPUTE_MAXS || ForgeBusRewriter.rewrite(node))
            throw new AssertionError("expected exactly one factory substitution");
        node.methods.removeIf(m -> !m.name.equals("<clinit>"));
        node.fields.removeIf(f -> !f.name.equals("EVENT_BUS"));
        MethodNode init = node.methods.get(0);
        for (var i : init.instructions.toArray()) {
            if (i instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC && field.name.equals("EVENT_BUS")) {
                while (i.getNext() != null) init.instructions.remove(i.getNext());
                init.instructions.add(new InsnNode(Opcodes.RETURN));
                break;
            }
        }
        init.localVariables = null;
        init.tryCatchBlocks.clear();
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Class<?> forge = new ForgeRewriteCheck().defineClass(null, bytes, 0, bytes.length);
        IEventBus saved = (IEventBus) forge.getField("EVENT_BUS").get(null);
        if (!(saved instanceof FastEventBus)) throw new AssertionError(saved.getClass());
        var holder = FastDispatch.holder();
        saved.addListener(EventPriority.NORMAL, false, Probe.class, e -> e.hits++);
        Probe stopped = new Probe();
        FastDispatch.postFixed(saved, stopped, holder);
        if (stopped.hits != 0) throw new AssertionError("startShutdown lost");
        saved.start();
        for (int i = 0; i < 101; i++) {
            Probe e = new Probe();
            FastDispatch.postFixed(saved, e, holder);
            if (e.hits != 1) throw new AssertionError("probe " + i);
        }
        saved.addListener(EventPriority.NORMAL, false, Probe.class, e -> e.hits++);
        Probe late = new Probe();
        FastDispatch.postFixed(saved, late, holder);
        if (late.hits != 2) throw new AssertionError("late registration");
        System.out.println("FORGE INITIALIZER PASSED " + saved.getClass().getName());
    }
}
