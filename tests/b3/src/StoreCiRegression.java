import android.content.Context;
import android.content.SharedPreferences;
import com.aion.assistant.boottask.BootTask;
import com.aion.assistant.boottask.BootTaskStore;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;

/** Store-only contract tests: NO Receiver, Executor, agent, clock changes, or commands. */
public class StoreCiRegression {
 static int checks;
 static final String ID="boot_identity_v2",RUN="boot_run_id_v2",STATE="boot_run_state_v2";
 static final String K="kernel:aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",N="kernel:bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
 static void ck(boolean value,String message){if(!value)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
 static class Prefs implements SharedPreferences {
  final Map<String,Object> mem=new HashMap<>(),disk=new HashMap<>();
  final List<Map<String,Object>> commits=new ArrayList<>();
  int seq,failAt=-1,throwAt=-1;
  synchronized void seed(String key,Object value){mem.put(key,value);disk.put(key,value);}
  synchronized void reload(){mem.clear();mem.putAll(disk);failAt=-1;throwAt=-1;}
  public synchronized String getString(String key,String fallback){Object value=mem.get(key);return value==null?fallback:(String)value;}
  public synchronized long getLong(String key,long fallback){Object value=mem.get(key);return value==null?fallback:((Number)value).longValue();}
  public Editor edit(){return new E();}
  class E implements Editor {
   final Map<String,Object> values=new HashMap<>();
   public Editor putString(String key,String value){values.put(key,value);return this;}
   public Editor putLong(String key,long value){values.put(key,value);return this;}
   public boolean commit(){synchronized(Prefs.this){seq++;mem.putAll(values);commits.add(new HashMap<>(mem));if(seq==throwAt)throw new IllegalStateException("injected commit failure");if(seq==failAt)return false;disk.putAll(values);return true;}}
   public void apply(){synchronized(Prefs.this){mem.putAll(values);disk.putAll(values);}}
  }
 }
 static class Fixture {
  final Prefs p=new Prefs();final Context context=new Context();BootTaskStore store;
  Fixture()throws Exception{context.storage=p;restart();}
  void restart()throws Exception{p.reload();Field field=BootTaskStore.class.getDeclaredField("sInstance");field.setAccessible(true);field.set(null,null);store=BootTaskStore.getInstance(context);}
 }
 static void identityMatrix()throws Exception{
  String[][] rows={
   {K,K,"0"},{K,"count:7","0"},{"count:7",K,"0"},
   {K,K+"|count:7","0"},{"count:7",K+"|count:7","0"},
   {K+"|count:7",K,"0"},{K+"|count:7","count:7","0"},
   {K+"|count:7",N+"|count:7","0"},{K+"|count:7",K+"|count:8","0"},
   {K+"|count:7",N+"|count:8","1"},{K,N,"1"},{"count:7","count:8","1"},
   {K+"|count:7",N,"1"},{K+"|count:7","count:8","1"},
   {K,N+"|count:8","1"},{"count:7",N+"|count:8","1"},
   {K+"|count:7","count:7|"+N,"0"},{K+"|count:7","count:8|"+K,"0"},
   {K+"|count:7","count:8|"+N,"1"},{"malformed",N+"|count:8","0"}
  };
  int index=0;
  for(String state:new String[]{"TRIGGERED","RUNNING","FINISHED","UNKNOWN"})for(String[] row:rows){
   Fixture f=new Fixture();String old="old-"+index++;f.p.seed(ID,row[0]);f.p.seed(RUN,old);f.p.seed(STATE,state);
   String result=f.store.claimBootRun(row[1],1);boolean allow=row[2].equals("1");
   ck((result!=null)==allow,"matrix "+state+" "+row[0]+" -> "+row[1]+" allow="+allow);
   if(allow){ck(!old.equals(result)&&"TRIGGERED".equals(f.p.disk.get(STATE)),"new boot gets new durable TRIGGERED run");ck(row[1].equals(f.p.disk.get(ID))&&Long.valueOf(1).equals(f.p.disk.get("boot_trigger_elapsed_v2")),"new identity and elapsed committed together");ck(f.p.seq==1,"one atomic claim commit");}
   else {ck(old.equals(f.p.disk.get(RUN))&&state.equals(f.p.disk.get(STATE)),"veto preserves runId and state");ck(row[0].equals(f.p.disk.get(ID)),"veto preserves old evidence");ck(f.p.seq==0,"veto performs no commit");}
  }
 }
 static void sourceSequences()throws Exception{
  String[][] chains={
   {"count:7",K+"|count:7",K,null,"count:7",K+"|count:7"},
   {K,K+"|count:7","count:7",null,K,K+"|count:7"},
   {K+"|count:7","count:7",null,K,K+"|count:7"}
  };
  for(String[] chain:chains){Fixture f=new Fixture();String run=f.store.claimBootRun(chain[0],10);ck(run!=null,"initial evidence may claim");ck(f.store.markBootRunStarted(run)&&f.store.finishBootRun(run,"done",true),"initial run completes");int commits=f.p.seq;
   for(int i=1;i<chain.length;i++){ck(f.store.claimBootRun(chain[i],i)==null,"loss/recovery/disjoint evidence does not replay: "+chain[i]);ck(commits==f.p.seq&&run.equals(f.p.disk.get(RUN))&&chain[0].equals(f.p.disk.get(ID)),"rejection preserves durable evidence without commit");}
  }
 }
 static void restarts()throws Exception{
  for(String state:new String[]{"TRIGGERED","RUNNING","FINISHED","UNKNOWN"}){
   Fixture f=new Fixture();String run=f.store.claimBootRun(K+"|count:7",5);
   if(!state.equals("TRIGGERED"))ck(f.store.markBootRunStarted(run),"enter RUNNING before "+state);
   if(state.equals("FINISHED")||state.equals("UNKNOWN"))ck(f.store.finishBootRun(run,"result",state.equals("FINISHED")),"finish as "+state);
   int commits=f.p.seq;f.restart();ck(f.store.claimBootRun(K+"|count:7",2)==null,"restart never replays "+state);
   ck(commits==f.p.seq&&run.equals(f.p.disk.get(RUN))&&state.equals(f.p.disk.get(STATE)),"restart preserves exact durable state "+state);
   String next=f.store.claimBootRun(N+"|count:8",0);ck(next!=null&&!next.equals(run),"new shared-source boot allowed after "+state);
   ck(!f.store.finishBootRun(run,"stale",true),"stale run cannot overwrite new boot");
  }
 }
 interface Operation {Object run()throws Exception;}
 static void expectPersistenceFailure(Operation op,boolean throwing,String label)throws Exception{
  boolean threw=false;Object result=null;try{result=op.run();}catch(IllegalStateException expected){threw=true;}
  ck(threw==throwing,label+" throws exactly when injected");if(!throwing)ck(result==null||Boolean.FALSE.equals(result),label+" returns no success");
 }
 static void commits()throws Exception{
  for(boolean throwing:new boolean[]{false,true}){
   Fixture f=new Fixture();if(throwing)f.p.throwAt=1;else f.p.failAt=1;
   expectPersistenceFailure(()->f.store.claimBootRun(K+"|count:7",5),throwing,"claim");
   ck(!f.p.disk.containsKey(STATE),"failed claim has no durable run");ck("TRIGGERED".equals(f.p.mem.get(STATE)),"failed claim may update memory");
   ck(f.store.claimBootRun(K+"|count:7",6)==null,"failed claim memory suppresses same-process retry");
   f.restart();ck(f.store.claimBootRun(K+"|count:7",1)!=null,"unpersisted and unexecuted claim can retry after restart");
  }
  for(boolean throwing:new boolean[]{false,true}){
   Fixture f=new Fixture();String run=f.store.claimBootRun(K+"|count:7",5);if(throwing)f.p.throwAt=2;else f.p.failAt=2;
   expectPersistenceFailure(()->f.store.markBootRunStarted(run),throwing,"RUNNING");
   ck("TRIGGERED".equals(f.p.disk.get(STATE))&&"RUNNING".equals(f.p.mem.get(STATE)),"failed RUNNING keeps durable TRIGGERED despite changed memory");
   f.restart();ck(f.store.claimBootRun(K+"|count:7",2)==null,"failed RUNNING durable claim prevents replay");
   ck(f.store.finishBootRun(run,"uncertain",false)&&"UNKNOWN".equals(f.p.disk.get(STATE)),"UNKNOWN cleanup may durably finish previous claim");
  }
  for(boolean completed:new boolean[]{false,true})for(boolean throwing:new boolean[]{false,true}){
   Fixture f=new Fixture();String run=f.store.claimBootRun(K+"|count:7",5);ck(f.store.markBootRunStarted(run),"durable RUNNING established");if(throwing)f.p.throwAt=3;else f.p.failAt=3;
   expectPersistenceFailure(()->f.store.finishBootRun(run,"result",completed),throwing,"final "+completed);
   ck("RUNNING".equals(f.p.disk.get(STATE)),"failed final write leaves durable RUNNING");
   ck((completed?"FINISHED":"UNKNOWN").equals(f.p.mem.get(STATE)),"failed final write may update memory");
   f.restart();ck(f.store.claimBootRun(K+"|count:7",1)==null,"failed final write cannot replay after restart");
  }
  for(boolean throwing:new boolean[]{false,true}){
   Fixture f=new Fixture();String run=f.store.claimBootRun(K+"|count:7",1);if(throwing){f.p.throwAt=2;f.p.failAt=3;}else{f.p.failAt=2;f.p.throwAt=3;}
   expectPersistenceFailure(()->f.store.markBootRunStarted(run),throwing,"RUNNING double-failure");
   expectPersistenceFailure(()->f.store.finishBootRun(run,"unknown",false),!throwing,"cleanup double-failure");
   ck("TRIGGERED".equals(f.p.disk.get(STATE)),"double-failure keeps durable TRIGGERED");f.restart();ck(f.store.claimBootRun(K+"|count:7",2)==null,"double-failure never replays after restart");
  }
 }
 static void concurrency()throws Exception{
  Fixture f=new Fixture();CountDownLatch start=new CountDownLatch(1);List<String> winners=new CopyOnWriteArrayList<>();List<Throwable> failures=new CopyOnWriteArrayList<>();List<Thread> threads=new ArrayList<>();
  for(int i=0;i<32;i++){Thread t=new Thread(()->{try{start.await();String run=f.store.claimBootRun(K+"|count:7",1);if(run!=null)winners.add(run);}catch(Throwable error){failures.add(error);}},"store-ci-"+i);t.setDaemon(true);threads.add(t);t.start();}
  start.countDown();for(Thread t:threads){t.join(10000);ck(!t.isAlive(),"claim worker terminates");}
  ck(failures.isEmpty(),"all concurrent worker exceptions propagated");ck(winners.size()==1&&f.p.seq==1,"32 threads persist exactly one winner");
  String run=winners.get(0);ck(f.store.markBootRunStarted(run)&&f.store.finishBootRun(run,"done",true),"winner completes");
  ck(f.store.claimBootRun(K+"|count:7",2)==null,"finished concurrent boot never reclaims");
  ck(f.store.claimBootRun(N+"|count:7",3)==null&&f.store.claimBootRun(K+"|count:8",3)==null,"contradictory shared evidence cannot create another winner");
 }
 static void invalidAndModel()throws Exception{
  Fixture f=new Fixture();ck(f.store.claimBootRun(null,1)==null&&f.store.claimBootRun("",1)==null&&f.store.claimBootRun(K,-1)==null,"null/empty identity and negative elapsed fail closed");
  ck(!f.store.markBootRunStarted(null)&&!f.store.markBootRunStarted("wrong"),"invalid run cannot start");ck(!f.store.finishBootRun(null,"",true)&&!f.store.finishBootRun("wrong","",true),"invalid run cannot finish");ck(f.p.seq==0,"invalid calls never commit");
  BootTask task=f.store.addTask("model smoke","not-executed");ck(task!=null&&f.store.getTaskCount()==1&&f.store.getEnabledCount()==1,"actual model survives Store JSON roundtrip");
  ck("not-executed".equals(f.store.getTask(task.getId()).getCommand()),"actual model command preserved without execution");
  String run=f.store.claimBootRun(K+"|count:7",0);ck(run!=null,"elapsed zero allowed");ck(!f.store.markBootRunStarted("wrong"),"foreign runId cannot start");ck(f.store.markBootRunStarted(run),"own run starts");ck(!f.store.markBootRunStarted(run),"RUNNING cannot enter RUNNING twice");
  ck(!f.store.finishBootRun("wrong","stale",true),"foreign runId cannot finish");ck(f.store.finishBootRun(run,"done",true),"own run finishes");
 }
 public static void main(String[]args)throws Exception{
  String mode=args[0];switch(mode){case"identity-matrix":identityMatrix();break;case"source-sequences":sourceSequences();break;case"restart-states":restarts();break;case"commit-boundaries":commits();break;case"concurrency":concurrency();break;case"invalid-model":invalidAndModel();break;default:throw new AssertionError(mode);}
  System.out.println("RESULT PASS "+mode+" checks="+checks);
 }
}
