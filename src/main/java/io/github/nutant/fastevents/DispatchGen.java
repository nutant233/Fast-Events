package io.github.nutant.fastevents;

import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.api.*;
import org.objectweb.asm.*;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Unroll the native wrappers, retaining their identity, filters and index in the Forge array. */
final class DispatchGen implements Opcodes {
    private static final String DISPATCHER = Type.getInternalName(Dispatcher.class);
    private static final String FAILURE = Type.getInternalName(Dispatcher.Failure.class);
    private static final String LISTENER = Type.getInternalName(IEventListener.class);
    private static final String LISTENER_DESC = Type.getDescriptor(IEventListener.class);
    private static final String EVENT_DESC = Type.getDescriptor(Event.class);
    private static final String INVOKER = Type.getInternalName(IEventBusInvokeDispatcher.class);
    private static final String INVOKER_DESC = Type.getDescriptor(IEventBusInvokeDispatcher.class);
    private static final String EVENT = Type.getInternalName(Event.class);
    private static final String GENERIC = Type.getInternalName(IGenericEvent.class);
    private static final String CONSUMER = Type.getInternalName(Consumer.class);
    private static final String CTOR = "([Ljava/lang/Object;)V";
    private static final AtomicInteger ID = new AtomicInteger();
    private static final int CHUNK = Math.max(1, Integer.getInteger("fastevents.steps", 64));

    private DispatchGen() {}

    static final class Target {
        final Object action, filter;
        final boolean receiveCanceled;

        Target(Object action, boolean receiveCanceled, Object filter) {
            this.action = action;
            this.receiveCanceled = receiveCanceled;
            this.filter = filter;
        }
    }

    private static final class Asm {
        static final Field HANDLER = field("handler"), INFO = field("subInfo"), FILTER = field("filter");

        private static Field field(String name) {
            try {
                Field field = ASMEventHandler.class.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return null;
            }
        }

        static Target unwrap(IEventListener wrapper) {
            if (HANDLER == null || INFO == null || FILTER == null) return null;
            try {
                Object action = HANDLER.get(wrapper);
                SubscribeEvent info = (SubscribeEvent) INFO.get(wrapper);
                return action == null ? null : new Target(action, info.receiveCanceled(), FILTER.get(wrapper));
            } catch (IllegalAccessException unavailable) {
                return null;
            }
        }
    }

    static Dispatcher create(IEventListener[] listeners, boolean trackPhases, Target[] targets, boolean mayCancel) {
        List<Object> args = new ArrayList<>();
        String name = "io/github/nutant/fastevents/Gen" + ID.getAndIncrement();
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V1_8, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, name, null, "java/lang/Object", new String[]{DISPATCHER});
        MethodVisitor ctor = cw.visitMethod(ACC_PUBLIC, "<init>", CTOR, null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        for (int i = 0; i < listeners.length; i++) {
            if (!trackPhases && listeners[i] instanceof EventPriority) continue;
            bind(cw, ctor, name, args, "f" + i, LISTENER, listeners[i]);
            if (listeners[i].getClass() == ASMEventHandler.class) targets[i] = Asm.unwrap(listeners[i]);
            Target target = targets[i];
            if (target == null) continue;
            bind(cw, ctor, name, args, "t" + i, target.action instanceof Consumer ? CONSUMER : LISTENER, target.action);
            if (target.filter != null) bind(cw, ctor, name, args, "g" + i, "java/lang/Object", target.filter);
        }
        end(ctor);
        emit(cw, name, listeners, trackPhases, targets, mayCancel);
        emit(cw, name, listeners, trackPhases, null, mayCancel);
        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        if (Boolean.getBoolean("fastevents.dump")) {
            try {
                java.nio.file.Files.write(java.nio.file.Paths.get(name.replace('/', '.') + ".class"), bytes);
            } catch (java.io.IOException ignored) { }
        }
        try {
            Class<?> generated = new Loader().define(name.replace('/', '.'), bytes);
            return (Dispatcher) generated.getConstructor(Object[].class).newInstance((Object) args.toArray());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot define dispatcher", failure);
        }
    }

    private static void bind(ClassWriter cw, MethodVisitor ctor, String owner, List<Object> args,
                             String name, String type, Object value) {
        String desc = "L" + type + ";";
        cw.visitField(ACC_PRIVATE | ACC_FINAL, name, desc, null, null).visitEnd();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitLdcInsn(args.size());
        ctor.visitInsn(AALOAD);
        ctor.visitTypeInsn(CHECKCAST, type);
        ctor.visitFieldInsn(PUTFIELD, owner, name, desc);
        args.add(value);
    }

    private static void emit(ClassWriter cw, String owner, IEventListener[] listeners, boolean trackPhases, Target[] targets, boolean mayCancel) {
        boolean wrapped = targets == null;
        String method = wrapped ? "dispatchWrapped" : "dispatch";
        String desc = "(" + EVENT_DESC + (wrapped ? INVOKER_DESC : "") + ")V";
        MethodVisitor entry = cw.visitMethod(ACC_PUBLIC, method, desc, null, null);
        entry.visitCode();
        for (int from = 0; from < listeners.length; from += CHUNK) {
            MethodVisitor body = entry;
            if (listeners.length > CHUNK) {
                body = cw.visitMethod(ACC_PRIVATE, method + from, desc, null, null);
                body.visitCode();
                entry.visitVarInsn(ALOAD, 0);
                entry.visitVarInsn(ALOAD, 1);
                if (wrapped) entry.visitVarInsn(ALOAD, 2);
                entry.visitMethodInsn(INVOKESPECIAL, owner, method + from, desc, false);
            }
            int to = Math.min(listeners.length, from + CHUNK);
            for (int i = from; i < to; i++) {
                if (!trackPhases && listeners[i] instanceof EventPriority) continue;
                emitStep(body, owner, i, wrapped, wrapped ? null : targets[i], mayCancel);
            }
            if (body != entry) end(body);
        }
        end(entry);
    }

    private static void filter(MethodVisitor mv, String owner, int index, Label next) {
        mv.visitVarInsn(ALOAD, 1);
        mv.visitTypeInsn(CHECKCAST, GENERIC);
        mv.visitMethodInsn(INVOKEINTERFACE, GENERIC, "getGenericType", "()Ljava/lang/reflect/Type;", true);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, owner, "g" + index, "Ljava/lang/Object;");
        mv.visitJumpInsn(IF_ACMPNE, next);
    }

    private static void emitStep(MethodVisitor mv, String owner, int index, boolean wrapped, Target target, boolean mayCancel) {
        Label start = new Label(), end = new Label(), handler = new Label(), next = new Label();
        mv.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        mv.visitLabel(start);
        boolean consumer = target != null && target.action instanceof Consumer;
        if (target != null) {
            // Forge applies the generic predicate first for consumers, last for ASM handlers.
            if (consumer && target.filter != null) filter(mv, owner, index, next);
            if (mayCancel && !target.receiveCanceled) {
                Label invoke = new Label();
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(INVOKEVIRTUAL, EVENT, "isCanceled", "()Z", false);
                mv.visitJumpInsn(IFEQ, invoke);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(INVOKEVIRTUAL, EVENT, "isCancelable", "()Z", false);
                mv.visitJumpInsn(IFNE, next);
                mv.visitLabel(invoke);
            }
            if (!consumer && target.filter != null) filter(mv, owner, index, next);
        }
        if (wrapped) mv.visitVarInsn(ALOAD, 2);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, owner, (target == null ? "f" : "t") + index,
                consumer ? Type.getDescriptor(Consumer.class) : LISTENER_DESC);
        mv.visitVarInsn(ALOAD, 1);
        if (consumer) mv.visitMethodInsn(INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
        else mv.visitMethodInsn(INVOKEINTERFACE, wrapped ? INVOKER : LISTENER, "invoke",
                "(" + (wrapped ? LISTENER_DESC : "") + EVENT_DESC + ")V", true);
        mv.visitLabel(end);
        mv.visitJumpInsn(GOTO, next);
        mv.visitLabel(handler);
        mv.visitVarInsn(ASTORE, 3);
        mv.visitTypeInsn(NEW, FAILURE);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitLdcInsn(index);
        mv.visitMethodInsn(INVOKESPECIAL, FAILURE, "<init>", "(Ljava/lang/Throwable;I)V", false);
        mv.visitInsn(ATHROW);
        mv.visitLabel(next);
    }

    private static void end(MethodVisitor mv) {
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // A loader per generation allows obsolete classes to be unloaded on Java 8.
    private static final class Loader extends ClassLoader {
        Loader() { super(DispatchGen.class.getClassLoader()); }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
    }
}
