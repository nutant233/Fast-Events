package io.github.nutant.fastevents;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Gnetum 2.5.2 inlines Forge's post loop into ForgeGui to filter individual HUD callbacks. */
final class GnetumCompat implements Opcodes {
    private static final String HELPER = "me/decce/gnetum/EventBusHelper";
    private static final String BRIDGE = "io/github/nutant/fastevents/FastEventBus$GuiAccess";
    private static final String LIST = "net/minecraftforge/eventbus/ListenerList";
    private static final String API = "net/minecraftforge/eventbus/api/";

    static boolean rewrite(ClassNode node) {
        if (!"net/minecraftforge/client/gui/overlay/ForgeGui".equals(node.name)) return false;
        boolean changed = false;
        for (MethodNode method : node.methods) {
            if (!method.name.contains("gnetum$postEvent")) continue;
            // Match the complete listener lookup before redirecting any helper in this method.
            MethodInsnNode id = null;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == INVOKESTATIC
                        && HELPER.equals(call.owner) && call.name.equals("getBusID") && call.desc.equals("()I")) {
                    id = call;
                    break;
                }
            }
            if (id == null || !(id.getPrevious() instanceof MethodInsnNode list)
                    || list.getOpcode() != INVOKEVIRTUAL || !list.owner.equals(API + "Event")
                    || !list.name.equals("getListenerList") || !list.desc.equals("()L" + LIST + ";")
                    || !(id.getNext() instanceof MethodInsnNode get) || get.getOpcode() != INVOKEVIRTUAL
                    || !get.owner.equals(LIST) || !get.name.equals("getListeners")
                    || !get.desc.equals("(I)[L" + API + "IEventListener;")) continue;
            method.instructions.remove(list);
            method.instructions.remove(id);
            method.instructions.set(get, new MethodInsnNode(INVOKESTATIC, BRIDGE, "listeners",
                    "(L" + API + "Event;)[L" + API + "IEventListener;", false));
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == INVOKESTATIC && HELPER.equals(call.owner)) {
                    switch (call.name + call.desc) {
                        case "isShutdown()Z", "isTrackPhases()Z", "isCheckTypesOnDispatch()Z",
                             "getBaseType()Ljava/lang/Class;", "getExceptionHandler()Lnet/minecraftforge/eventbus/api/IEventExceptionHandler;" -> call.owner = BRIDGE;
                    }
                }
            }
            changed = true;
        }
        return changed;
    }
}
