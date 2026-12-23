import com.aion.assistant.fileshare.FileShareServer;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.Permission;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class AuditNetwork {
 static final FileShareServer.PermissionProvider ALL = new FileShareServer.PermissionProvider(){public boolean browse(){return true;} public boolean download(){return true;} public boolean upload(){return true;} public boolean delete(){return true;} public boolean rename(){return true;}};
 static FileShareServer server(Path root){return new FileShareServer(root.toFile(), "482163".toCharArray(), ALL, s->{}, null);}
 static Object call(Object obj,String name,Class<?>[] types,Object... args)throws Exception{Method m=obj.getClass().getDeclaredMethod(name,types);m.setAccessible(true);try{return m.invoke(obj,args);}catch(InvocationTargetException e){throw new RuntimeException(e.getCause());}}
 static Object field(Object o,String n)throws Exception{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(o);}
 static void set(Object o,String n,Object v)throws Exception{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);f.set(o,v);}
 static final class Segments extends InputStream{
  byte[][] parts;int a,b; Segments(byte[]...p){parts=p;}
  public int read(){while(a<parts.length&&b==parts[a].length){a++;b=0;}return a==parts.length?-1:parts[a][b++]&255;}
  public int read(byte[]v,int off,int len){while(a<parts.length&&b==parts[a].length){a++;b=0;}if(a==parts.length)return -1;int n=Math.min(len,parts[a].length-b);System.arraycopy(parts[a],b,v,off,n);b+=n;return n;}
 }
 static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
 static void multipart(Path root)throws Exception{
  FileShareServer s=server(root);String boundary="--AuditBoundary";
  String h=boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test.txt\"\r\nContent-Type: application/octet-stream\r\n\r\n";
  String body="alpha beta";String tail="\r\n"+boundary+"--\r\n";
  for(int mode=0;mode<2;mode++){
   byte[] all=bytes(h+body+tail);InputStream in=mode==0?new ByteArrayInputStream(all):new Segments(bytes(h.substring(0,boundary.length()+10)),bytes(h.substring(boundary.length()+10)+body+tail));
   Path temp=Files.createTempFile(root,"parser-",".tmp");Object r=call(s,"streamMultipartFile",new Class[]{InputStream.class,File.class,byte[].class,long.class},in,temp.toFile(),bytes(boundary),(long)all.length);
   System.out.println("multipart_"+(mode==0?"single":"fragmented")+" accepted="+(r!=null)+" bytes="+Files.size(temp)+" content_equal="+Arrays.equals(Files.readAllBytes(temp),bytes(body)));
  }
  String content="alpha\r\n"+boundary+"X_not_a_delimiter\r\nomega";byte[] all=bytes(h+content+tail);Path temp=Files.createTempFile(root,"prefix-",".tmp");Object r=call(s,"streamMultipartFile",new Class[]{InputStream.class,File.class,byte[].class,long.class},new ByteArrayInputStream(all),temp.toFile(),bytes(boundary),(long)all.length);
  System.out.println("multipart_embedded_prefix accepted="+(r!=null)+" actual_bytes="+Files.size(temp)+" expected_bytes="+bytes(content).length);
 }
 static void paths(Path root)throws Exception{
  FileShareServer s=server(root);for(String name:new String[]{"normal.txt","plus+literal.txt","percent%.txt"}){
   Files.write(root.resolve(name),bytes("ok"));String q="path="+URLEncoder.encode(name,"UTF-8");Map p=(Map)call(s,"parseQuery",new Class[]{String.class},q);File f=(File)call(s,"resolveFile",new Class[]{String.class},p.get("path"));
   System.out.println("path_roundtrip "+name+" exact="+(f!=null&&f.getCanonicalFile().equals(root.resolve(name).toFile().getCanonicalFile()))+" resolved="+(f==null?"NULL":f.getName()));
  }
  String hugeCR="\r".repeat(10000)+"A\n";byte[] r=(byte[])call(s,"readLineBytes",new Class[]{InputStream.class,int.class},new ByteArrayInputStream(bytes(hugeCR)),16);System.out.println("header_wire_budget accepted_bytes=10002 limit=16 result_bytes="+(r==null?-1:r.length));
 }
 static class FakeSocket extends Socket{
  final InputStream in;final ByteArrayOutputStream out=new ByteArrayOutputStream();volatile boolean closed;
  FakeSocket(InputStream i){in=i;}public InetAddress getInetAddress(){try{return InetAddress.getByName("127.0.0.1");}catch(Exception e){throw new RuntimeException(e);}}
  public boolean isClosed(){return closed;}public void setSoTimeout(int x){}public void setTcpNoDelay(boolean x){}public InputStream getInputStream(){return in;}public OutputStream getOutputStream(){return out;}public void close(){closed=true;}
 }
 static final class Gated extends InputStream{
  CountDownLatch entered,release;ByteArrayInputStream data;boolean first=true;
  Gated(CountDownLatch e,CountDownLatch r,String text){entered=e;release=r;data=new ByteArrayInputStream(bytes(text));}
  public int read(){if(first){first=false;entered.countDown();boolean done=false;while(!done)try{release.await();done=true;}catch(InterruptedException e){}}return data.read();}
 }
 static final class FakeServerSocket extends ServerSocket{
  final Queue<Socket> sockets;volatile boolean closed;FakeServerSocket(List<Socket>x)throws Exception{sockets=new ConcurrentLinkedQueue<>(x);}
  public Socket accept()throws IOException{while(!closed){Socket s=sockets.poll();if(s!=null)return s;try{Thread.sleep(1);}catch(InterruptedException e){}}throw new SocketException("closed");}
  public boolean isClosed(){return closed;}public void close(){closed=true;}
 }
 static void stop(Path root)throws Exception{
  FileShareServer s=server(root);Path victim=root.resolve("stop-test.txt");Files.write(victim,bytes("temporary"));CountDownLatch entered=new CountDownLatch(4),release=new CountDownLatch(1);List<Socket> sockets=new ArrayList<>();
  String auth=Base64.getEncoder().encodeToString(bytes("aion:482163"));String read="GET / HTTP/1.1\r\nHost: localhost\r\nAuthorization: Basic "+auth+"\r\n\r\n";
  String write="POST /delete?path=stop-test.txt HTTP/1.1\r\nHost: localhost\r\nOrigin: http://localhost\r\nX-Aion-CSRF: 1\r\nAuthorization: Basic "+auth+"\r\nContent-Length: 0\r\n\r\n";
  for(int i=0;i<7;i++)sockets.add(new FakeSocket(i<4?new Gated(entered,release,i==0?write:read):new ByteArrayInputStream(bytes(read))));
  ThreadPoolExecutor pool=new ThreadPoolExecutor(4,4,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16));set(s,"workers",pool);set(s,"serverSocket",new FakeServerSocket(sockets));((AtomicBoolean)field(s,"started")).set(true);
  Thread at=new Thread(()->{try{call(s,"acceptLoop",new Class[]{});}catch(Exception e){throw new RuntimeException(e);}});at.setDaemon(true);set(s,"acceptThread",at);at.start();
  if(!entered.await(3,TimeUnit.SECONDS))throw new RuntimeException("workers not entered");long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(pool.getQueue().size()<3&&System.nanoTime()<until)Thread.yield();
  long t=System.nanoTime();s.stop();long ms=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-t);int closed=0;for(Socket x:sockets)if(x.isClosed())closed++;
  System.out.println("stop_return duration_ms="+ms+" closed="+closed+" total="+sockets.size()+" active="+pool.getActiveCount()+" queued_after="+pool.getQueue().size());
  release.countDown();pool.awaitTermination(3,TimeUnit.SECONDS);boolean postWrite=!Files.exists(victim);int queuedOpen=0;for(int i=4;i<7;i++)if(!sockets.get(i).isClosed())queuedOpen++;
  System.out.println("stop_after_release write_executed_after_stop="+postWrite+" queued_sockets_unclosed="+queuedOpen+" active_response="+((FakeSocket)sockets.get(0)).out.toString("UTF-8").split("\\r\\n")[0]);
  for(Socket x:sockets)x.close();
 }
 public static void main(String[]args)throws Exception{Path root=Files.createDirectories(Paths.get(args[0]));multipart(root);paths(root);stop(root);}
}
