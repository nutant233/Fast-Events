package harness;

import io.github.nutant.fastevents.PostCallRewriter;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;

/** Executes rewritten posts to verify event initialization and argument failure semantics. */
public final class PostRewriteCheck {
    public static int hits;
    public static int arguments;
    public static int constructions;
    public static final class Initializing extends Event {
        static { NeoForge.EVENT_BUS.addListener(Initializing.class, event -> hits++); }
    }
    public static final class ArgumentEvent extends Event {
        public ArgumentEvent(int value) {
            constructions++;
            if (value < 0) throw new IllegalArgumentException("constructor failure");
        }
    }
    public static int argument() { return ++arguments; }
    public static final class Target {
        public static void logout(Integer player) {
            NeoForge.EVENT_BUS.post(new ArgumentEvent(player == null ? 0 : player > 0 ? player : 0));
        }
        public static void effects() { NeoForge.EVENT_BUS.post(new ArgumentEvent(argument())); }
        public static void constructorFailure() { NeoForge.EVENT_BUS.post(new ArgumentEvent(-1)); }
        public static void initialize() { NeoForge.EVENT_BUS.post(new Initializing()); }
        public static void divide(int divisor) { NeoForge.EVENT_BUS.post(new ArgumentEvent(1 / divisor)); }
        public static void array(int[] values) { NeoForge.EVENT_BUS.post(new ArgumentEvent(values[0])); }
    }
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static final class Loader extends ClassLoader {
        Loader() { super(PostRewriteCheck.class.getClassLoader()); }
        Class<?> define(byte[] bytes) { return defineClass(Target.class.getName(), bytes, 0, bytes.length); }
    }
    public static void main(String[] args) throws Exception {
        // Production initializes the global bus before transformed posting sites execute.
        Class.forName(NeoForge.class.getName(), true, NeoForge.class.getClassLoader());
        ClassNode node = new ClassNode();
        try (InputStream in = PostRewriteCheck.class.getResourceAsStream("PostRewriteCheck$Target.class")) {
            new ClassReader(in).accept(node, 0);
        }
        int flags = new io.github.nutant.fastevents.FastEventsPlugin().processClassWithFlags(
                cpw.mods.modlauncher.serviceapi.ILaunchPluginService.Phase.AFTER, node,
                org.objectweb.asm.Type.getObjectType(node.name), "classloading");
        long posts = node.methods.stream().flatMap(m -> java.util.Arrays.stream(m.instructions.toArray()))
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call && PostCallRewriter.HELPER.equals(call.owner)
                        && call.name.startsWith("post")).count();
        require(posts == 6, "all six posts rewritten");
        ClassWriter writer = new ClassWriter(flags == cpw.mods.modlauncher.serviceapi.ILaunchPluginService.ComputeFlags.COMPUTE_FRAMES
                ? ClassWriter.COMPUTE_FRAMES : ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        Class<?> target = new Loader().define(writer.toByteArray());
        target.getMethod("effects").invoke(null);
        target.getMethod("effects").invoke(null);
        require(arguments == 2 && constructions == 2, "empty cold and cached posts must evaluate arguments and constructors");
        try {
            target.getMethod("constructorFailure").invoke(null);
            throw new AssertionError("constructor failure must not be skipped");
        } catch (InvocationTargetException expected) {
            require(expected.getCause() instanceof IllegalArgumentException, "constructor failure preserved");
        }
        var logout = target.getMethod("logout", Integer.class);
        logout.invoke(null, (Object) null);
        logout.invoke(null, -1);
        logout.invoke(null, 1);
        require(constructions == 6, "all three argument branches construct the event");
        target.getMethod("initialize").invoke(null);
        require(hits == 1, "static initialization registration must run before dispatch");
        try {
            target.getMethod("divide", int.class).invoke(null, 0);
            throw new AssertionError("division by zero must not be skipped");
        } catch (InvocationTargetException expected) {
            require(expected.getCause() instanceof ArithmeticException, "division failure preserved");
        }
        try {
            target.getMethod("array", int[].class).invoke(null, (Object) new int[0]);
            throw new AssertionError("array bounds failure must not be skipped");
        } catch (InvocationTargetException expected) {
            require(expected.getCause() instanceof ArrayIndexOutOfBoundsException, "array failure preserved");
        }
        System.out.println("POST REWRITE CHECK PASSED: real transformed execution, class-loader initialization, argument and constructor side effects, constructor/arithmetic/array failures");
    }
}
