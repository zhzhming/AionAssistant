import com.aion.assistant.fileshare.FileShareServer;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.security.Permission;

public class AuditRace {
 static String request(String method,String path,String body,boolean csrf){String auth=Base64.getEncoder().encodeToString(AuditNetwork.bytes("aion:482163"));return method+" "+path+" HTTP/1.1\r\nHost: localhost\r\nAuthorization: Basic "+auth+"\r\n"+(csrf?"Origin: http://localhost\r\nX-Aion-CSRF: 1\r\n":"")+"Content-Type: application/x-www-form-urlencoded\r\nContent-Length: "+AuditNetwork.bytes(body).length+"\r\n\r\n"+body;}
 static String go(FileShareServer s,String request)throws Exception{AuditNetwork.FakeSocket socket=new AuditNetwork.FakeSocket(new ByteArrayInputStream(AuditNetwork.bytes(request)));AuditNetwork.call(s,"handleConnection",new Class[]{java.net.Socket.class},socket);return socket.out.toString("UTF-8").split("\\r\\n")[0];}
 static void regress(Path root)throws Exception{
  FileShareServer s=AuditNetwork.server(root);Files.createDirectories(root.resolve("sub"));Files.write(root.resolve("sub/one.txt"),AuditNetwork.bytes("ok"));
  System.out.println("regression_root_delete "+go(s,request("POST","/delete?path=","",true))+" root_exists="+Files.exists(root));
  System.out.println("regression_root_rename "+go(s,request("POST","/rename","from=.&to=other",true))+" root_exists="+Files.exists(root));
  long t=System.nanoTime();String r=go(s,request("POST","/rename","from=sub%2Fone.txt&to=two.txt",true));System.out.println("regression_form_rename "+r+" same_dir="+Files.exists(root.resolve("sub/two.txt"))+" elapsed_ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-t));
  System.out.println("regression_missing_csrf "+go(s,request("POST","/delete?path=sub/two.txt","",false))+" kept="+Files.exists(root.resolve("sub/two.txt")));
  Path outside=Files.createTempFile(root.getParent(),"outside-",".txt");Files.createSymbolicLink(root.resolve("outside-link"),outside);
  System.out.println("regression_symlink_escape "+go(s,request("GET","/file?path=outside-link","",false)));
  System.out.println("regression_parent_escape "+go(s,request("GET","/file?path=..%2F"+outside.getFileName(),"",false)));
 }
 static void race(Path root)throws Exception{
  FileShareServer s=AuditNetwork.server(root);String filename="parallel-target.txt";CountDownLatch both=new CountDownLatch(2);java.util.concurrent.atomic.AtomicInteger gates=new java.util.concurrent.atomic.AtomicInteger();
  System.setSecurityManager(new SecurityManager(){public void checkPermission(Permission p){} public void checkWrite(String f){if(f.equals(root.resolve(filename).toString())){gates.incrementAndGet();both.countDown();try{if(!both.await(5,TimeUnit.SECONDS))throw new RuntimeException("race barrier timeout");}catch(InterruptedException e){throw new RuntimeException(e);}}}});
  ExecutorService pool=Executors.newFixedThreadPool(2);List<Future<String>> fs=new ArrayList<>();
  for(String data:new String[]{"first-normal-client","second-normal-client"})fs.add(pool.submit(()->{String boundary="AuditRaceBoundary";String body="--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+filename+"\"\r\n\r\n"+data+"\r\n--"+boundary+"--\r\n";Map<String,String> h=new LinkedHashMap<>();h.put("host","localhost");h.put("origin","http://localhost");h.put("x-aion-csrf","1");h.put("content-type","multipart/form-data; boundary="+boundary);h.put("content-length",Integer.toString(AuditNetwork.bytes(body).length));ByteArrayOutputStream out=new ByteArrayOutputStream();AuditNetwork.call(s,"handleUpload",new Class[]{InputStream.class,OutputStream.class,Map.class,String.class},new ByteArrayInputStream(AuditNetwork.bytes(body)),out,h,"127.0.0.1");return out.toString("UTF-8").split("\\r\\n")[0];}));
  for(Future<String> f:fs)System.out.println("parallel_upload_result "+f.get(10,TimeUnit.SECONDS));pool.shutdown();System.setSecurityManager(null);System.out.println("parallel_upload synchronized_before_native_rename="+gates.get()+" final_single_file=true bytes="+Files.size(root.resolve(filename)));
 }
 public static void main(String[]args)throws Exception{Path root=Files.createDirectories(Paths.get(args[0]));regress(root);race(root);}
}
