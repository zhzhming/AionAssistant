package com.aion.assistant.fileshare;
import java.util.*;
import java.util.concurrent.*;
import android.content.Context;
public class FileSharePrefs {
 public static volatile boolean enabled=true;
 public static volatile Context blockContext;
 public static volatile CountDownLatch readEntered, readRelease;
 public static volatile boolean blockOnce, logThrows;
 public static final List<String> logs=new CopyOnWriteArrayList<>();
 public static boolean isEnabled(Context c) {
  if(c==blockContext && blockOnce) { blockOnce=false; readEntered.countDown(); FileShareServer.await(readRelease); }
  return enabled;
 }
 public static void setEnabled(Context c,boolean b) { enabled=b; }
 public static boolean isBrowse(Context c) { return true; }
 public static boolean isDownload(Context c) { return true; }
 public static boolean isUpload(Context c) { return false; }
 public static boolean isDelete(Context c) { return false; }
 public static boolean isRename(Context c) { return false; }
 public static String getRootPath(Context c) { return "/tmp"; }
 public static final java.util.concurrent.atomic.AtomicInteger logAttempts = new java.util.concurrent.atomic.AtomicInteger();
 public static void appendLog(Context c,String s) { logAttempts.incrementAndGet(); if(logThrows) throw new IllegalStateException("injected preferences log failure"); logs.add(s); }
}
