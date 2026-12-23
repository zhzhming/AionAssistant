package android.system;
/** Host native-kill adapter: Java caller interruption must not abort the syscall stand-in. */
public class Os {
 public static volatile int killCalls,probeCalls;
 public static void kill(int p,int s)throws ErrnoException{
  if(p>=-1)throw new AssertionError("unsafe pid "+p);
  if(s==9)killCalls++;else if(s==0)probeCalls++;else throw new AssertionError("unexpected signal");
  final ErrnoException[] failure=new ErrnoException[1];
  Thread helper=new Thread(()->{try{
   // GNU kill and BusyBox parse negative PGIDs differently. Call the host syscall
   // through Python's stdlib and preserve the exact errno; no CLI signal guessing.
   String code="import os,sys\ntry: os.kill(int(sys.argv[1]),int(sys.argv[2]))\nexcept OSError as e: sys.exit(e.errno)\n";
   Process k=new ProcessBuilder("python3","-c",code,""+p,""+s).redirectErrorStream(true).start();
   String msg=new String(k.getInputStream().readAllBytes());int rc=k.waitFor();
   if(rc!=0)failure[0]=new ErrnoException(msg,rc);
  }catch(Exception e){failure[0]=new ErrnoException(e.toString(),1);}},"host-native-kill");
  helper.setDaemon(true);helper.start();boolean interrupted=false;
  for(;;)try{helper.join();break;}catch(InterruptedException e){interrupted=true;}
  if(interrupted)Thread.currentThread().interrupt();
  if(failure[0]!=null)throw failure[0];
 }
}
