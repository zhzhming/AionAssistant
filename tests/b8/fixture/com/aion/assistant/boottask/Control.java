package com.aion.assistant.boottask;import java.util.concurrent.*; public class Control {
 public static void reset(){OwnedShell.unknown=false;OwnedShell.mode="normal";OwnedShell.calls=0;OwnedShell.entered=new CountDownLatch(1);OwnedShell.release=new CountDownLatch(1);}
 public static void mode(String s){OwnedShell.mode=s;}public static int calls(){return OwnedShell.calls;}public static void quarantine(){OwnedShell.unknown=true;}
 public static void entered()throws Exception{if(!OwnedShell.entered.await(8,TimeUnit.SECONDS))throw new AssertionError("no owned entry");}public static void release(){OwnedShell.release.countDown();}
}