package com.aion.assistant.boottask;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Application-owned Shell/batch lifetime. Activity instances only observe immutable snapshots. */
public final class TaskRunManager {
    public interface Work { String run() throws Exception; }
    public static final class Snapshot {
        public final String runId, kind, state, output;
        public final boolean active;
        Snapshot(String id, String kind, String state, String output, boolean active) {
            this.runId=id; this.kind=kind; this.state=state; this.output=tail(output); this.active=active;
        }
    }
    private static final String[] KINDS = {"shell", "batch", "boot", "cleanup"};
    private static TaskRunManager instance;
    public static synchronized TaskRunManager get(Context context) {
        if (instance == null) instance = new TaskRunManager(context.getApplicationContext());
        return instance;
    }
    private final CountDownLatch loaded = new CountDownLatch(1);
    private final Map<String,Snapshot> latest = new HashMap<>();
    private Job owner;
    private boolean ready, quarantined;
    private static final class Job {
        final String id=UUID.randomUUID().toString(), kind;
        volatile boolean cancelled;
        Thread worker;
        Job(String kind) { this.kind=kind; }
    }
    private TaskRunManager(Context app) {
        // Obtaining preferences may load from disk: do that on the loader, never main.
        try {
            Thread loader = new Thread(() -> restore(app), "aion-job-restore");
            loader.setDaemon(true); loader.start();
        } catch (Throwable failure) {
            ready=true; quarantined=true; loaded.countDown();
        }
    }
    private SharedPreferences storage;
    private void restore(Context app) {
        try {
            SharedPreferences p=app.getSharedPreferences("aion_owned_runs_v1", Context.MODE_PRIVATE);
            synchronized (this) {
                storage=p;
                for (String kind: KINDS) {
                    String state=p.getString(kind+".state", "");
                    if (state.isEmpty()) continue;
                    String id=p.getString(kind+".id", "");
                    String output=p.getString(kind+".output", "");
                    if (inFlight(state)) {
                        state="UNKNOWN";
                        output=tail(output+"\n[进程重建：上次在途作业结果/残留 UNKNOWN，不自动重跑；须先人工核实]\n");
                        quarantined=true;
                        save(new Snapshot(id,kind,state,output,false));
                    }
                    if ("UNKNOWN".equals(state)) quarantined=true;
                    latest.put(kind,new Snapshot(id,kind,state,output,false));
                }
                ready=true;
            }
        } catch (Throwable failure) { synchronized(this) { quarantined=true; ready=true; } }
        finally { loaded.countDown(); }
    }
    private static boolean inFlight(String state) {
        return "TRIGGERED".equals(state)||"RUNNING".equals(state)||"CANCEL_REQUESTED".equals(state);
    }
    public boolean awaitReady(long millis) {
        try { return loaded.await(millis,TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }
    public synchronized boolean isBusy() { return !ready || owner!=null || quarantined; }
    public synchronized boolean isQuarantined() { return quarantined; }
    public synchronized Snapshot snapshot(String kind) { return latest.get(kind); }
    public synchronized String activeKind() { return owner == null ? "" : owner.kind; }

    /** Never queues another job behind an active batch. Rejection means no Work was run. */
    public synchronized boolean submit(String kind, Work work, Runnable finished) {
        if (!ready || quarantined || owner!=null || work==null || !validKind(kind)) return false;
        Job job=new Job(kind);
        owner=job;
        latest.put(kind,new Snapshot(job.id,kind,"TRIGGERED","任务已受理，等待持久化",true));
        try {
            job.worker=new Thread(() -> execute(job,work,finished), "aion-run-"+kind);
            job.worker.setDaemon(true);
            job.worker.start(); return true;
        }
        catch (Throwable failure) {
            latest.put(kind,new Snapshot(job.id,kind,"FAILED","工作线程未启动，未执行命令",false));
            owner=null;
            return false;
        }
    }
    private static boolean validKind(String kind) {
        for (String item: KINDS) if (item.equals(kind)) return true;
        return false;
    }
    /** Cancellation interrupts the actual owner. Busy is held until cleanup and final commit. */
    public synchronized boolean cancel(String runId) {
        if (owner==null || !owner.id.equals(runId)) return false;
        owner.cancelled=true;
        Snapshot old=latest.get(owner.kind);
        latest.put(owner.kind,new Snapshot(owner.id,owner.kind,"CANCEL_REQUESTED",old.output,true));
        owner.worker.interrupt();
        return true;
    }
    private void execute(Job job, Work work, Runnable finished) {
        String output="", state="UNKNOWN";
        try {
            Snapshot triggered=new Snapshot(job.id,job.kind,"TRIGGERED","作业已触发",true);
            if (!save(triggered)) throw new IllegalStateException("TRIGGERED 未能持久化，未启动命令");
            Snapshot running=new Snapshot(job.id,job.kind,"RUNNING","作业执行中",true);
            if (!save(running)) throw new IllegalStateException("RUNNING 未能持久化，未启动命令");
            synchronized(this) { latest.put(job.kind,running); }
            if (job.cancelled) output="命令启动前已取消";
            else output=work.run();
            state=BootTaskExecutor.isShellQuarantined() ? "UNKNOWN" : job.cancelled ? "CANCELLED" : "FINISHED";
        } catch (Throwable failure) {
            output=tail(output+"\n[作业 UNKNOWN："+failure.getClass().getSimpleName()+"："+failure.getMessage()+"]");
        } finally {
            // Clear interruption only for final storage; never unlock merely because cancel was requested.
            boolean interrupted=Thread.interrupted();
            Snapshot result=new Snapshot(job.id,job.kind,state,output,false);
            try {
                if (!save(result)) result=new Snapshot(job.id,job.kind,"UNKNOWN",output+"\n[最终记录未持久化]",false);
            } catch(Throwable failure) {
                result=new Snapshot(job.id,job.kind,"UNKNOWN",output+"\n[最终记录保存异常]",false);
            }
            synchronized(this) {
                latest.put(job.kind,result);
                if ("UNKNOWN".equals(result.state)) quarantined=true;
                if (owner==job) owner=null;
            }
            try { if (finished!=null) finished.run(); }
            finally { if (interrupted) Thread.currentThread().interrupt(); }
        }
    }
    private boolean save(Snapshot value) {
        return storage.edit().putString(value.kind+".id",value.runId)
                .putString(value.kind+".state",value.state).putString(value.kind+".output",tail(value.output)).commit();
    }
    private static String tail(String text) {
        if (text==null) return "";
        return text.length()>65536 ? text.substring(text.length()-65536) : text;
    }
}
