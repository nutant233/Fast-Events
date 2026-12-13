package io.github.nutant.fastevents;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** The only construction site we replace is MinecraftForge's EVENT_BUS initializer. */
public final class ForgeBusRewriter {
    public static final String FACTORY = "io/github/nutant/fastevents/FastEventBus";
    private static final String BUILDER = "net/minecraftforge/eventbus/api/BusBuilder";
    private static final String BUILD_DESC = "()" + PostCallRewriter.BUS_DESC;

    public static boolean rewrite(final ClassNode node) {
        if (!PostCallRewriter.BUS_OWNER.equals(node.name)) return false;
        MethodInsnNode candidate = null;

        for (final MethodNode method : node.methods) {
            if (!"<clinit>".equals(method.name) || !"()V".equals(method.desc)) continue;
            for (AbstractInsnNode insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) insn;
                if (call.getOpcode() == Opcodes.INVOKEVIRTUAL
                        && BUILDER.equals(call.owner) && "build".equals(call.name)
                        && BUILD_DESC.equals(call.desc)) {
                    AbstractInsnNode next = call.getNext();
                    while (next != null && next.getOpcode() < 0) next = next.getNext();
                    if (!(next instanceof FieldInsnNode)) continue;
                    FieldInsnNode field = (FieldInsnNode) next;
                    if (field.getOpcode() == Opcodes.PUTSTATIC
                            && PostCallRewriter.BUS_OWNER.equals(field.owner)
                            && PostCallRewriter.BUS_FIELD.equals(field.name)
                            && PostCallRewriter.BUS_DESC.equals(field.desc)) {
                        if (candidate != null) return false;
                        candidate = call;
                    }
                }
            }
        }
        // Fail closed if a future MinecraftForge changes the construction shape.
        if (candidate == null) return false;
        candidate.setOpcode(Opcodes.INVOKESTATIC);
        candidate.owner = FACTORY;
        candidate.desc = "(L" + BUILDER + ";)" + PostCallRewriter.BUS_DESC;
        candidate.itf = false;
        return true;
    }
}
