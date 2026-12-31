package com.aion.assistant.fileshare;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class FileShareServer {
 public interface PinProvider { String getPinSnapshot(); }
 public interface PermissionProvider { boolean browse(); boolean download(); boolean upload(); boolean delete(); boolean rename(); }
 public interface LogSink { void log(String s); }
 public interface TransferCallback { void onTransferStart(); void onTransferEnd(); }
 public enum Outcome { SUCCESS, IO, RUNTIME, ERROR }
 public static class Plan {
  public final Outcome outcome;
  public final CountDownLatch entered = new CountDownLatch(1), release;
  public final CountDownLatch ctorEntered = new CountDownLatch(1), ctorRelease;
  public boolean stopThrows, ctorThrows, portThrows;
  public volatile FileShareServer instance;
  public Plan(Outcome o, boolean block) { this(o,block,false); }
  public Plan(Outcome o, boolean block, boolean blockCtor) { outcome=o; release=new CountDownLatch(block?1:0); ctorRelease=new CountDownLatch(blockCtor?1:0); }
 }
 public static final Queue<Plan> plans = new ConcurrentLinkedQueue<>();
 public static final List<FileShareServer> created = new CopyOnWriteArrayList<>();
 public final char[] pin;
 public final PinProvider pinProvider;
 public final Plan plan;
 public final AtomicInteger stopCalls = new AtomicInteger();
 public volatile boolean running;
 public final TransferCallback cb;
 public static FileShareServer withPinProvider(File f,PinProvider provider,PermissionProvider a,LogSink l,TransferCallback c) {
  Plan plan=plans.remove(); FileShareServer server=new FileShareServer(plan,f,provider,c); return server;
 }
 private FileShareServer(Plan p,File f,PinProvider provider,TransferCallback c) {
  plan=p; pinProvider=provider; pin=provider.getPinSnapshot().toCharArray(); cb=c; plan.instance=this; created.add(this);
  plan.ctorEntered.countDown(); await(plan.ctorRelease);
  if(plan.ctorThrows) throw new IllegalArgumentException("injected constructor runtime");
 }
 static void await(CountDownLatch l) { try { if(!l.await(8,TimeUnit.SECONDS)) throw new AssertionError("test gate timeout"); } catch(InterruptedException e) { throw new AssertionError(e); } }
 public void start(int port) throws IOException {
  if(port!=8088) throw new AssertionError("unexpected port");
  plan.entered.countDown(); await(plan.release);
  switch(plan.outcome) {
   case IO: throw new IOException("injected delayed bind failure");
   case RUNTIME: throw new IllegalStateException("injected delayed runtime failure");
   case ERROR: throw new AssertionError("injected delayed error");
   default: running=true;
  }
 }
 public void stop() { stopCalls.incrementAndGet(); running=false; if(plan.stopThrows) throw new IllegalStateException("injected stop failure"); }
 public int getPort() { if(plan.portThrows) throw new IllegalStateException("injected getPort failure"); return 8088; }
}
