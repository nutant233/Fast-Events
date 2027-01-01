package io.github.nutant.fastevents;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

public final class PostCallRewriter {

    public static final String BUS_OWNER = "net/minecraftforge/common/MinecraftForge";
    public static final String BUS_FIELD = "EVENT_BUS";
    public static final String BUS_DESC = "Lnet/minecraftforge/eventbus/api/IEventBus;";
    public static final String EVENTBUS = "net/minecraftforge/eventbus/api/IEventBus";
    public static final String EVENT_DESC = "Lnet/minecraftforge/eventbus/api/Event;";
    public static final String POST_DESC = "(" + EVENT_DESC + ")Z";
    private static final String INVOKER_DESC = "Lnet/minecraftforge/eventbus/api/IEventBusInvokeDispatcher;";
    private static final String WRAPPED_POST_DESC = "(" + EVENT_DESC + INVOKER_DESC + ")Z";

    public static final String HELPER = "io/github/nutant/fastevents/FastDispatch";
    public static final String HOLDER_DESC = "L" + HELPER + "$Holder;";

    public static final String FIELD_PREFIX = "fastevents$h";

    public int postSites;
    public int holders;

    public static boolean referencesBus(final ClassNode classNode) {
        for (final MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode field && insn.getOpcode() == Opcodes.GETSTATIC
                        && BUS_OWNER.equals(field.owner) && BUS_FIELD.equals(field.name)) {
                    return true;
                }
            }
        }
        return false;
    }

    public int rewrite(final ClassNode classNode) {
        this.postSites = 0;
        this.holders = 0;
        for (final MethodNode method : classNode.methods) {
            if (method.instructions == null || method.instructions.size() == 0) {
                continue;
            }
            rewriteMethod(classNode, method);
        }
        if (this.postSites > 0) initHolders(classNode);
        return this.postSites;
    }

    private void rewriteMethod(final ClassNode classNode, final MethodNode method) {
        if (!mentionsTarget(method)) {
            return;
        }

        final Frame<SourceValue>[] frames;
        try {
            frames = new Analyzer<>(new SourceInterpreter()).analyze(classNode.name, method);
        } catch (final AnalyzerException | RuntimeException ignored) {
            return;
        }

        boolean addedHolder = false;
        final AbstractInsnNode[] snapshot = method.instructions.toArray();
        for (int i = 0; i < snapshot.length; i++) {
            final AbstractInsnNode insn = snapshot[i];
            if (!(insn instanceof MethodInsnNode call) || insn.getOpcode() != Opcodes.INVOKEINTERFACE) {
                continue;
            }
            if (!EVENTBUS.equals(call.owner) || !isRewriteTarget(call)) {
                continue;
            }
            final Frame<SourceValue> frame = frames[i];
            if (frame == null) {
                continue;
            }

            SourceValue busSource = receiver(frame, call.desc);
            if (!isForgeBus(busSource)) continue;
            // Keep the receiver through argument evaluation so existing branch frames stay valid.
            // The static helper consumes it together with the original arguments and the holder.

            final String fieldName = holderName(method, this.holders++);
            addHolderField(classNode, fieldName);

            method.instructions.insertBefore(call, new FieldInsnNode(Opcodes.GETSTATIC, classNode.name, fieldName, HOLDER_DESC));
            if (WRAPPED_POST_DESC.equals(call.desc)) {
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "postWrapped",
                        "(" + BUS_DESC + EVENT_DESC + INVOKER_DESC + HOLDER_DESC + ")Z", false));
                this.postSites++;
                addedHolder = true;
                continue;
            }
            SourceValue argument = frame.getStack(frame.getStackSize() - 1);
            AbstractInsnNode source = argument.insns.size() == 1 ? argument.insns.iterator().next() : null;
            if (source != null && source.getOpcode() == Opcodes.DUP) source = source.getPrevious();
            boolean fixed = source != null && source.getOpcode() == Opcodes.NEW;
            final MethodInsnNode replacement = new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, fixed ? "postFixed" : "post",
                    "(" + BUS_DESC + EVENT_DESC + HOLDER_DESC + ")Z", false);
            method.instructions.set(call, replacement);
            this.postSites++;
            addedHolder = true;

        }

        if (addedHolder) {
            method.maxStack += 2;
        }
    }

    private static SourceValue receiver(final Frame<SourceValue> frame, final String desc) {
        final int arguments = Type.getArgumentTypes(desc).length;
        final int index = frame.getStackSize() - 1 - arguments;
        return index < 0 ? null : frame.getStack(index);
    }

    private static boolean mentionsTarget(final MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call && insn.getOpcode() == Opcodes.INVOKEINTERFACE
                    && EVENTBUS.equals(call.owner) && isRewriteTarget(call)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRewriteTarget(final MethodInsnNode call) {
        return "post".equals(call.name) && (POST_DESC.equals(call.desc) || WRAPPED_POST_DESC.equals(call.desc));
    }

    private static boolean isForgeBus(final SourceValue value) {
        if (value == null || value.insns.size() != 1) {
            return false;
        }
        final AbstractInsnNode source = value.insns.iterator().next();
        if (source.getOpcode() != Opcodes.GETSTATIC || !(source instanceof FieldInsnNode field)) {
            return false;
        }
        return BUS_OWNER.equals(field.owner) && BUS_FIELD.equals(field.name) && BUS_DESC.equals(field.desc);
    }

    private static String holderName(final MethodNode method, final int site) {
        return FIELD_PREFIX + "$" + sanitize(method.name) + "$" + site;
    }

    private static String sanitize(final String methodName) {
        final StringBuilder builder = new StringBuilder(methodName.length() + 8);
        for (int i = 0; i < methodName.length(); i++) {
            final char c = methodName.charAt(i);
            final boolean plain = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '_' || c == '$';
            if (plain) {
                builder.append(c);
            } else {
                builder.append('$').append(Character.forDigit(c >> 4 & 0xF, 16))
                        .append(Character.forDigit(c & 0xF, 16));
            }
        }
        return builder.toString();
    }

    private static void addHolderField(final ClassNode classNode, final String fieldName) {
        final boolean iface = (classNode.access & Opcodes.ACC_INTERFACE) != 0;
        classNode.fields.add(new FieldNode((iface ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PRIVATE) | Opcodes.ACC_STATIC
                | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC, fieldName, HOLDER_DESC, null, null));
    }

    private void initHolders(final ClassNode classNode) {
        final InsnList snippet = new InsnList();
        for (final FieldNode field : classNode.fields) {
            if (!field.name.startsWith(FIELD_PREFIX) || !HOLDER_DESC.equals(field.desc)) {
                continue;
            }
            snippet.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "holder", "()" + HOLDER_DESC, false));
            snippet.add(new FieldInsnNode(Opcodes.PUTSTATIC, classNode.name, field.name, HOLDER_DESC));
        }
        if (snippet.size() == 0) {
            return;
        }

        MethodNode clinit = null;
        for (final MethodNode method : classNode.methods) {
            if ("<clinit>".equals(method.name)) {
                clinit = method;
                break;
            }
        }
        if (clinit == null) {
            clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            clinit.instructions.add(snippet);
            clinit.instructions.add(new InsnNode(Opcodes.RETURN));
            clinit.maxStack = 1;
            classNode.methods.add(clinit);
        } else {
            clinit.instructions.insert(snippet);
            if (clinit.maxStack < 1) {
                clinit.maxStack = 1;
            }
        }
    }
}
