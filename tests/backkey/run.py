"""Compile real preference and service entry methods against synchronous Android stubs."""
from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run

base = Path('app/src/main/java/com/aion/assistant/backkey')
with TemporaryDirectory() as d:
    def put(name, body):
        path = Path(d, name.replace('.', '/') + '.java')
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body)

    put('android.util.Log', '''package android.util; public class Log {
        public static void i(String t,String s){} public static void w(String t,String s){}
        public static void e(String t,String s){} }''')
    put('android.content.SharedPreferences', '''package android.content;
    public class SharedPreferences {
        public interface OnSharedPreferenceChangeListener{}
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l){}
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l){}
        java.util.Map<String,Object> m=new java.util.HashMap<>();
        public boolean getBoolean(String k,boolean v){return (Boolean)m.getOrDefault(k,v);}
        public int getInt(String k,int v){return (Integer)m.getOrDefault(k,v);}
        public SharedPreferences edit(){return this;} public void apply(){}
        public SharedPreferences putBoolean(String k,boolean v){m.put(k,v);return this;}
        public SharedPreferences putInt(String k,int v){m.put(k,v);return this;}
    }''')
    put('android.content.Context', '''package android.content;
    public class Context {
        public static final int MODE_PRIVATE=0;
        public int mode, calls;
        public Context getApplicationContext(){return this;}
        SharedPreferences prefs=new SharedPreferences();
        public SharedPreferences getSharedPreferences(String name,int m){return prefs;}
        public Object startForegroundService(Object i){
            calls++;
            if(mode==1)throw new IllegalStateException();
            if(mode==2)return null;
            return i;
        }
        public Object startService(Object i){throw new AssertionError();}
        public void stopService(Object i){}
    }''')
    pkg = 'com.aion.assistant.backkey'
    put(pkg+'.BackKeyPrefs', (base/'BackKeyPrefs.java').read_text())
    s = (base/'BackKeyService.java').read_text()
    display = s[s.index('    private static volatile boolean displayFailed;'):s.index('    /** 触发点击判定')]
    entries = s[s.index('    private static final java.util.concurrent.locks.ReentrantLock REQUEST_LOCK'):
                s.index('    // ----',s.index('private static boolean startServiceInternal'))]
    put(pkg+'.BackKeyService', '''package com.aion.assistant.backkey;
    import android.content.*; import android.util.Log;
    class Intent {Intent(Context c,Class<?> k){}}
    class Build {static class VERSION{static int SDK_INT=27;} static class VERSION_CODES{static int O=26;}}
    public class BackKeyService {static String TAG="";''' + display + entries + '}')
    put('Check', '''import android.content.Context; import com.aion.assistant.backkey.*;
    public class Check {
        public static void main(String[] args) throws Exception {
            java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch resume=new java.util.concurrent.CountDownLatch(1);
            Context blocked=new Context(){
                public Object startForegroundService(Object i){
                    calls++; entered.countDown();
                    try { if(!resume.await(4,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError(); }
                    catch(InterruptedException e){throw new AssertionError(e);}
                    return null;
                }
            };
            BackKeyPrefs.setEnabled(blocked,true); BackKeyPrefs.setBallHidden(blocked,true);
            java.util.concurrent.FutureTask<Boolean> request=new java.util.concurrent.FutureTask<>(()->BackKeyService.start(blocked));
            new Thread(request).start();
            assert entered.await(2,java.util.concurrent.TimeUnit.SECONDS);
            BackKeyService.startIfEnabled(blocked);
            assert !request.isDone() && blocked.calls==1;
            java.util.concurrent.FutureTask<Void> stop=new java.util.concurrent.FutureTask<>(()->BackKeyService.stop(blocked),null);
            new Thread(stop).start(); resume.countDown();
            assert !request.get(); stop.get();
            assert !BackKeyPrefs.isEnabled(blocked) && BackKeyPrefs.isBallHidden(blocked);
            System.out.println("PASS backkey: auto skips pending start; stop wins after rejection");
            assert !BackKeyService.start(null);
            int[] updates={0}; Runnable observer=()->updates[0]++;
            BackKeyService.observeDisplay(observer,true);
            Context auto=new Context();auto.mode=1;
            BackKeyService.startIfEnabled(auto);
            assert auto.calls==0 && !BackKeyService.displayFailed();
            BackKeyPrefs.setEnabled(auto,true); BackKeyPrefs.setBallHidden(auto,true);
            BackKeyService.startIfEnabled(auto);
            assert auto.calls==1 && !BackKeyService.displayFailed();
            BackKeyPrefs.setBallHidden(auto,false);
            BackKeyService.startIfEnabled(auto);
            assert auto.calls==2 && BackKeyService.displayFailed() && updates[0]==1;
            auto.mode=2; BackKeyService.startIfEnabled(auto);
            assert auto.calls==3 && BackKeyService.displayFailed() && updates[0]==1;
            auto.mode=0; BackKeyService.startIfEnabled(auto);
            assert auto.calls==4 && BackKeyService.displayFailed() && updates[0]==1;
            BackKeyService.observeDisplay(observer,false);
            System.out.println("PASS auto rejection: off, hidden, retry until attached");
            for(boolean enabled:new boolean[]{false,true}) for(boolean hidden:new boolean[]{false,true}){
                for(int mode=0; mode<3; mode++){
                    Context c=new Context(); c.mode=mode;
                    BackKeyPrefs.setEnabled(c,enabled); BackKeyPrefs.setBallHidden(c,hidden);
                    BackKeyService.startIfEnabled(c);
                    assert c.calls==(enabled?1:0);
                    assert BackKeyPrefs.isEnabled(c)==enabled && BackKeyPrefs.isBallHidden(c)==hidden;
                    assert BackKeyService.start(c)==(mode==0);
                    assert c.calls==(enabled?2:1);
                    if(mode!=0){
                        assert BackKeyPrefs.isEnabled(c)==enabled && BackKeyPrefs.isBallHidden(c)==hidden;
                        c.mode=0; assert BackKeyService.start(c);
                    }
                    assert BackKeyPrefs.isEnabled(c) && !BackKeyPrefs.isBallHidden(c);
                    BackKeyService.stop(c); assert !BackKeyPrefs.isEnabled(c);
                }
            }
            System.out.println("PASS backkey: 12 combinations, auto restore, rejection, retry, stop");
        }
    }''')
    run(['javac','--release','8','-d',d,'-sourcepath',d,str(Path(d,'Check.java'))], check=True)
    run(['java','-ea','-cp',d,'Check'], check=True)
