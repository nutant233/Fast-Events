package io.github.nutant.fastevents;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.Type;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

public final class FastEventsPlugin implements ILaunchPluginService {

    private static final Logger LOGGER = LogManager.getLogger("FastEvents");


    private static final EnumSet<Phase> HANDLE = EnumSet.of(Phase.AFTER);
    private static final EnumSet<Phase> SKIP = EnumSet.noneOf(Phase.class);

    /**
     * Internal-name prefixes that are left alone, from {@code -Dfastevents.exclude=a.b,c.d}.
     */
    private static final String[] EXCLUDED = excluded();

    private static String[] excluded() {
        final String property = System.getProperty("fastevents.exclude", "").trim();
        if (property.isEmpty()) {
            return new String[0];
        }
        final List<String> prefixes = new ArrayList<>();
        for (final String raw : property.split(",")) {
            final String prefix = raw.trim().replace('.', '/');
            if (!prefix.isEmpty()) {
                prefixes.add(prefix);
            }
        }
        final String[] result = prefixes.toArray(new String[0]);
        LOGGER.info("[FastEvents] not touching classes under {}", String.join(", ", result));
        return result;
    }

    private static boolean isExcluded(final String internalName) {
        for (final String prefix : EXCLUDED) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String name() {
        return "fastevents";
    }

    @Override
    public EnumSet<Phase> handlesClass(final Type classType, final boolean isEmpty) {
        if (isEmpty) return SKIP;
        final String internalName = classType.getInternalName();
        if (internalName.indexOf('/') < 0) return SKIP;
        if (!PostCallRewriter.BUS_OWNER.equals(internalName) && EXCLUDED.length > 0 && isExcluded(internalName))
            return SKIP;
        return HANDLE;
    }

    @Override
    public int processClassWithFlags(final Phase phase, final ClassNode classNode, final Type classType, final String reason) {
        if (ForgeBusRewriter.rewrite(classNode)) return ComputeFlags.COMPUTE_MAXS;
        boolean cached = cacheListenerList(classNode);
        if (PostCallRewriter.referencesBus(classNode) && new PostCallRewriter().rewrite(classNode) > 0) {
            // Preserve frames: hierarchy lookups may load client-only classes on servers (#7).
            return ComputeFlags.COMPUTE_MAXS;
        }
        return cached ? ComputeFlags.COMPUTE_MAXS : ComputeFlags.NO_REWRITE;
    }

    private static final String LIST = "net/minecraftforge/eventbus/ListenerList";
    private static final String CACHED = "io/github/nutant/fastevents/CachedListenerList";

    static boolean cacheListenerList(ClassNode node) {
        MethodNode init = null;
        String field = null;
        for (var method : node.methods) {
            if (method.name.equals("<clinit>")) init = method;
            if (method.name.equals("getListenerList") && method.desc.equals("()L" + LIST + ";")) {
                // Fixed sites reuse this list, so the getter must return the same field unconditionally.
                var insn = method.instructions.getFirst();
                while (insn != null && insn.getOpcode() < 0) insn = insn.getNext();
                if (!(insn instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETSTATIC
                        || !read.owner.equals(node.name) || !read.desc.equals("L" + LIST + ";")) return false;
                insn = read.getNext();
                while (insn != null && insn.getOpcode() < 0) insn = insn.getNext();
                if (insn == null || insn.getOpcode() != Opcodes.ARETURN) return false;
                for (var f : node.fields) {
                    if (f.name.equals(read.name) && (f.access & Opcodes.ACC_FINAL) != 0) field = read.name;
                }
            }
        }
        if (init == null || field == null) return false;
        // Forge emits NEW, DUP, LDC, getSuperclass, getListenerList, <init>, PUTSTATIC.
        for (var insn : init.instructions) {
            if (!(insn instanceof FieldInsnNode store) || store.getOpcode() != Opcodes.PUTSTATIC
                    || !store.owner.equals(node.name) || !store.name.equals(field)) continue;
            if (store.getPrevious() instanceof MethodInsnNode ctor && ctor.owner.equals(LIST)
                    && ctor.name.equals("<init>") && ctor.desc.equals("(L" + LIST + ";)V")
                    && ctor.getPrevious() instanceof MethodInsnNode helper && helper.name.equals("getListenerList")
                    && helper.getPrevious() instanceof MethodInsnNode parent && parent.name.equals("getSuperclass")
                    && parent.getPrevious() instanceof LdcInsnNode type && type.cst.equals(Type.getObjectType(node.name))
                    && type.getPrevious().getOpcode() == Opcodes.DUP
                    && type.getPrevious().getPrevious() instanceof TypeInsnNode alloc
                    && alloc.getOpcode() == Opcodes.NEW && alloc.desc.equals(LIST)) {
                alloc.desc = ctor.owner = CACHED;
                return true;
            }
        }
        return false;
    }
}
