package io.github.nutant.fastevents;
import net.neoforged.bus.api.*;
import java.util.*;
public final class ByteStateBench {
 public static class E extends Event { long value; }
 static volatile long sink;
 public static void main(String[] args) {
  String mode=args[0];int count=Integer.parseInt(args[1]);
  IEventBus bus=mode.equals("native")?BusBuilder.builder().build():FastEventBus.build(BusBuilder.builder());
  for(int i=0;i<count;i++)bus.addListener(E.class,e->e.value++);
  E e=new E();FastDispatch.Holder holder=FastDispatch.holder();
  if(mode.equals("loop"))for(int c=0;c<3;c++){for(int i=0;i<100;i++)bus.post(e);java.util.function.Consumer<E> l=x->{};bus.addListener(E.class,l);bus.unregister(l);}
  Runnable call=switch(mode){case "fixed"->()->FastDispatch.postFixed(bus, e,holder);case "holder"->()->FastDispatch.post(bus, e,holder);default->()->bus.post(e);};
  int n=1000000;for(int r=0;r<10;r++)for(int i=0;i<n/4;i++)call.run();double[] samples=new double[7];
  for(int r=0;r<7;r++){long t=System.nanoTime();for(int i=0;i<n;i++)call.run();samples[r]=(System.nanoTime()-t)/(double)n;}
  Arrays.sort(samples);sink=e.value;System.out.printf(Locale.ROOT,"RESULT %s %d %.2f%n",mode,count,samples[3]);
 }
}
