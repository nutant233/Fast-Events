package harness;

import io.github.nutant.fastevents.*;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.CheckClassAdapter;
import java.io.*;
import java.util.jar.JarFile;

/** Reads real NeoForge bytecode, without loading or initializing NeoForge/Minecraft. */
public final class NeoForgeRewriteCheck {
    static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static ClassNode read(byte[] bytes) {
        ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, 0); return node;
    }
    static int count(ClassNode node, String owner, String name) {
        int n = 0;
        for (MethodNode method : node.methods) for (AbstractInsnNode insn : method.instructions)
            if (insn instanceof MethodInsnNode call && owner.equals(call.owner) && name.equals(call.name)) n++;
        return n;
    }
    public static void main(String[] args) throws Exception {
        require(args.length == 1, "pass the exact NeoForge universal.jar");
        byte[] bytes;
        try (JarFile jar = new JarFile(args[0]); InputStream in = jar.getInputStream(jar.getJarEntry(PostCallRewriter.BUS_OWNER + ".class"))) {
            bytes = in.readAllBytes();
        }
        ClassNode node = read(bytes);
        require(!PostCallRewriter.referencesBus(node), "real NeoForge must exercise pre-filter special path");
        require(count(node, "net/neoforged/bus/api/BusBuilder", "build") == 1, "original build count");
        int originalInstructions = node.methods.stream().mapToInt(m -> m.instructions.size()).sum();
        int flags = new FastEventsPlugin().processClassWithFlags(ILaunchPluginService.Phase.AFTER, node,
                Type.getObjectType(node.name), "offline");
        require(flags == ILaunchPluginService.ComputeFlags.COMPUTE_MAXS, "plugin must run before referencesBus");
        require(count(node, "net/neoforged/bus/api/BusBuilder", "build") == 0, "original build removed");
        require(count(node, NeoForgeBusRewriter.FACTORY, "build") == 1, "factory installed exactly once");
        require(count(node, "net/neoforged/bus/api/BusBuilder", "startShutdown") == 1, "shutdown setting retained");
        require(count(node, "net/neoforged/bus/api/BusBuilder", "classChecker") == 1, "checker setting retained");
        require(node.methods.stream().mapToInt(m -> m.instructions.size()).sum() == originalInstructions, "only the invocation changes");
        require(!NeoForgeBusRewriter.rewrite(node), "rewrite is idempotent");
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(new CheckClassAdapter(writer));
        ClassNode roundtrip = read(writer.toByteArray());
        require(count(roundtrip, NeoForgeBusRewriter.FACTORY, "build") == 1, "emitted class factory count");
        // Unexpected shapes must not be partially rewritten.
        ClassNode invalid = read(bytes);
        for (MethodNode method : invalid.methods) for (AbstractInsnNode insn : method.instructions)
            if (insn instanceof FieldInsnNode field && PostCallRewriter.BUS_FIELD.equals(field.name)) field.name = "OTHER_BUS";
        require(!NeoForgeBusRewriter.rewrite(invalid), "unexpected assignment must fail closed");
        require(count(invalid, "net/neoforged/bus/api/BusBuilder", "build") == 1, "fallback keeps native construction");
        // The production plugin must preserve frames for ordinary post rewrites.
        ClassNode posts;
        try (InputStream in = NeoForgeRewriteCheck.class.getResourceAsStream("PostRewriteCheck$Target.class")) {
            posts = read(in.readAllBytes());
        }
        int postFlags = new FastEventsPlugin().processClassWithFlags(ILaunchPluginService.Phase.AFTER,
                posts, Type.getObjectType(posts.name), "offline");
        require(postFlags == ILaunchPluginService.ComputeFlags.COMPUTE_MAXS, "post rewrite must preserve frames");
        require(count(posts, PostCallRewriter.HELPER, "postFixed") == 6, "plugin rewrites every recognized post");
        require(count(posts, PostCallRewriter.EVENTBUS, "post") == 0, "no recognized native posts remain");
        ClassWriter postWriter = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        posts.accept(new CheckClassAdapter(postWriter));
        require(count(read(postWriter.toByteArray()), PostCallRewriter.HELPER, "postFixed") == 6, "post bytecode roundtrip");
        try (JarFile jar = new JarFile(args[0]); InputStream in = jar.getInputStream(jar.getJarEntry("net/neoforged/neoforge/client/ClientHooks.class"))) {
            ClassNode hooks = read(in.readAllBytes());
            // Keep the entire class: frame recomputation can resolve types in unrelated methods.
            int flagsForHooks = new FastEventsPlugin().processClassWithFlags(ILaunchPluginService.Phase.AFTER,
                    hooks, Type.getObjectType(hooks.name), "offline");
            require(flagsForHooks == ILaunchPluginService.ComputeFlags.COMPUTE_MAXS, "preserve logout frames");
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String first, String second) {
                    throw new AssertionError("Unexpected hierarchy lookup: " + first + " / " + second);
                }
            };
            hooks.accept(cw);
            ClassNode result = read(cw.toByteArray());
            result.methods.removeIf(m -> !m.name.equals("firePlayerLogout"));
            require(result.methods.size() == 1, "real ClientHooks.firePlayerLogout");
            require(count(result, PostCallRewriter.HELPER, "postFixed") == 1, "logout transformed");
            int frames = 0;
            for (MethodNode method : result.methods) for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof FrameNode frame && frame.stack != null) {
                    if (frame.stack.contains(PostCallRewriter.EVENTBUS)) frames++;
                }
            }
            require(frames > 0, "logout frames preserve the bus receiver");
            System.out.println("ClientHooks.firePlayerLogout frames checked: " + frames);
        }
        ClassNode overloaded = new ClassNode();
        overloaded.version = Opcodes.V17;
        overloaded.name = "test/Overloaded";
        for (String descriptor : new String[]{"()V", "(I)V"}) {
            MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "post", descriptor, null, null);
            method.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, PostCallRewriter.BUS_OWNER, PostCallRewriter.BUS_FIELD, PostCallRewriter.BUS_DESC));
            method.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
            method.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, PostCallRewriter.EVENTBUS, "post", PostCallRewriter.POST_DESC, true));
            method.instructions.add(new InsnNode(Opcodes.POP));
            method.instructions.add(new InsnNode(Opcodes.RETURN));
            method.maxStack = 2;
            method.maxLocals = descriptor.equals("()V") ? 0 : 1;
            overloaded.methods.add(method);
        }
        require(new PostCallRewriter().rewrite(overloaded) == 2, "both overloads rewritten");
        require(overloaded.fields.size() == 2, "overloads have independent Holder fields");
        require(!overloaded.fields.get(0).name.equals(overloaded.fields.get(1).name), "Holder names unique");
        System.out.println("NEOFORGE REWRITE CHECK PASSED: real universal.jar, build 1 -> 0, factory 0 -> 1, settings retained, plugin pre-filter, idempotent, ASM validation, unsupported shape fallback");
    }
}
