package test;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.Event;

public final class PostSemantics {
    public static int steps;
    public static void nested() {
        MinecraftForge.EVENT_BUS.post(new Sample(argument()));
    }
    private static int argument() {
        steps = steps * 10 + 1;
        MinecraftForge.EVENT_BUS.post(new Sample(0));
        steps = steps * 10 + 2;
        return 3;
    }
    public static void logout(Integer player) {
        MinecraftForge.EVENT_BUS.post(new Sample(player == null ? 0 : player > 0 ? player : 0));
    }
    public static void throwing() {
        MinecraftForge.EVENT_BUS.post(new Sample(1 / zero()));
    }
    private static int zero() { steps++; return 0; }
    public static class Sample extends Event {
        public Sample(int value) {
            Counters.constructions++;
        }
    }
}
