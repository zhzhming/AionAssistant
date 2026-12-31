import com.aion.assistant.fileshare.FileShareServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Strict post-fix contracts. Reuses original evidence helpers without modifying production. */
public final class NetworkRegression {
    static int passed, failed;
    interface Check { void run() throws Exception; }
    static void require(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    static byte[] b(String s) { return AuditNetwork.bytes(s); }
    static void test(String id, Check check) {
        try { check.run(); passed++; System.out.println("PASS " + id); }
        catch (Throwable e) { failed++; System.out.println("FAIL " + id + " :: " + e); e.printStackTrace(System.out); }
    }
    static Object invoke(Object s, String name, Class<?>[] types, Object... args) throws Exception {
        return AuditNetwork.call(s, name, types, args);
    }
    static FileShareServer server(Path root) throws Exception {
        Files.createDirectories(root);
        return AuditNetwork.server(root);
    }
    static final String BOUNDARY = "--AuditBoundary";
    static final String HEAD = BOUNDARY + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test.txt\"\r\nContent-Type: application/octet-stream\r\n\r\n";
    static final String TAIL = "\r\n" + BOUNDARY + "--\r\n";
    static void parsed(FileShareServer s, Path root, InputStream in, byte[] wire, byte[] content, String tag) throws Exception {
        Path tmp = Files.createTempFile(root, "part-", ".tmp");
        try {
            Object result = invoke(s, "streamMultipartFile", new Class[]{InputStream.class, File.class, byte[].class, long.class}, in, tmp.toFile(), b(BOUNDARY), (long)wire.length);
            require(result != null, tag + " rejected legal multipart");
            byte[] actual = Files.readAllBytes(tmp);
            require(Arrays.equals(actual, content), tag + " bytes=" + actual.length + " expected=" + content.length);
        } finally { Files.deleteIfExists(tmp); }
    }
    static void authSnapshotAndNegatives(Path root) throws Exception {
        char[] callerPin = "482163".toCharArray();
        FileShareServer legacy = new FileShareServer(root.toFile(), callerPin,
                AuditNetwork.ALL, line -> {}, null);
        callerPin[0] = '9';
        java.util.function.Function<String, Boolean> legacyCheck = encoded -> {
            Map<String,String> h = new HashMap<>();
            if (encoded != null) h.put("authorization", encoded);
            try { return (Boolean) invoke(legacy, "checkBasicAuth", new Class[]{Map.class}, h); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        require(legacyCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("aion:482163"))),
                "legacy constructor snapshots caller PIN immutably");
        require(!legacyCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("aion:982163"))),
                "mutating caller PIN cannot change server credential");
        require(!legacyCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("other:482163"))),
                "wrong username rejected");
        require(!legacyCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("aion:000000"))),
                "wrong PIN rejected");
        require(!legacyCheck.apply("Basic !!!"), "malformed base64 rejected");
        require(!legacyCheck.apply(null), "missing authorization rejected");

        final java.util.concurrent.atomic.AtomicReference<String> current =
                new java.util.concurrent.atomic.AtomicReference<>("482163");
        FileShareServer dynamic = FileShareServer.withPinProvider(root.toFile(), current::get,
                AuditNetwork.ALL, line -> {}, null);
        java.util.function.Function<String, Boolean> dynamicCheck = encoded -> {
            Map<String,String> h = new HashMap<>(); h.put("authorization", encoded);
            try { return (Boolean) invoke(dynamic, "checkBasicAuth", new Class[]{Map.class}, h); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        current.set("739105");
        require(!dynamicCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("aion:482163"))),
                "rotated PIN immediately rejects prior credential");
        require(dynamicCheck.apply("Basic " + Base64.getEncoder().encodeToString(b("aion:739105"))),
                "rotated PIN immediately accepts new credential");
    }
    static void multipart(Path root) throws Exception {
        FileShareServer s = server(root);
        byte[] content = b("alpha beta"), wire = b(HEAD + "alpha beta" + TAIL);
        parsed(s, root, new ByteArrayInputStream(wire), wire, content, "single-read control");
        int count = 0;
        // Every cut through opening boundary, headers, CRLF terminator, body and closing boundary.
        for (int cut = 1; cut < wire.length; cut++) {
            parsed(s, root, new AuditNetwork.Segments(Arrays.copyOfRange(wire, 0, cut), Arrays.copyOfRange(wire, cut, wire.length)), wire, content, "two-segment cut=" + cut);
            count++;
        }
        byte[][] singles = new byte[wire.length][];
        for (int i = 0; i < wire.length; i++) singles[i] = new byte[]{wire[i]};
        parsed(s, root, new AuditNetwork.Segments(singles), wire, content, "one-byte reads");
        System.out.println("DETAIL multipart exhaustive_two_segment_cases=" + count + " one_byte_case=1");
    }
    static void prefixes(Path root) throws Exception {
        FileShareServer s = server(root);
        // Every candidate below is payload, NOT a legal MIME boundary delimiter.
        String[] suffixes = {"X_not_a_delimiter", "-X", "\rX", "--X", "\nX"};
        int cases = 0;
        for (String suffix : suffixes) {
            String text = "alpha\r\n" + BOUNDARY + suffix + "\r\nomega";
            byte[] wire = b(HEAD + text + TAIL), content = b(text);
            parsed(s, root, new ByteArrayInputStream(wire), wire, content, "embedded suffix=" + suffix.replace("\r", "CR").replace("\n", "LF"));
            int start = b(HEAD + "alpha").length;
            int end = b(HEAD + "alpha\r\n" + BOUNDARY + suffix).length;
            for (int cut = start; cut <= end; cut++) {
                parsed(s, root, new AuditNetwork.Segments(Arrays.copyOfRange(wire, 0, cut), Arrays.copyOfRange(wire, cut, wire.length)), wire, content, "candidate cut=" + cut);
                cases++;
            }
        }
        System.out.println("DETAIL prefix_fragment_cases=" + cases);
    }
    static String auth() { return Base64.getEncoder().encodeToString(b("aion:482163")); }
    static byte[] request(String method, String path, String type, byte[] body) {
        byte[] header = b(method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Basic " + auth() + "\r\nOrigin: http://localhost\r\nX-Aion-CSRF: 1\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\n\r\n");
        byte[] wire = Arrays.copyOf(header, header.length + body.length);
        System.arraycopy(body, 0, wire, header.length, body.length); return wire;
    }
    static String upload(FileShareServer s, String filename, String data) throws Exception {
        String boundary = "AuditUploadBoundary";
        byte[] body = b("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n\r\n" + data + "\r\n--" + boundary + "--\r\n");
        AuditNetwork.FakeSocket socket = new AuditNetwork.FakeSocket(new ByteArrayInputStream(request("POST", "/upload", "multipart/form-data; boundary=" + boundary, body)));
        invoke(s, "handleConnection", new Class[]{Socket.class}, socket);
        return socket.out.toString("UTF-8").split("\r\n", 2)[0];
    }
    static void markRunning(FileShareServer s) throws Exception {
        // No listen/bind: emulate active lifecycle for direct in-memory HTTP calls.
        ((AtomicBoolean)AuditNetwork.field(s, "started")).set(true);
        // Revised server schedules absolute deadlines, unlike the historical evidence.
        try {
            if (AuditNetwork.field(s,"deadlines")==null) AuditNetwork.set(s,"deadlines",Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"test-deadlines");t.setDaemon(true);return t;}));
        } catch (NoSuchFieldException historicalServer) { /* baseline has no deadline field */ }
    }
    static void paths(Path root) throws Exception {
        FileShareServer s = server(root);
        String[] names = {"normal.txt", "plus+literal.txt", "percent%.txt", "encoded%2B.txt", "literal%20.txt", "space name.txt", "中文+%.txt"};
        List<String> errors = new ArrayList<>();
        for (String name : names) {
            Files.write(root.resolve(name), b("original:" + name));
            // Exact browser-link contract: URLEncoder -> parseQuery -> resolveFile.
            Map<?,?> query = (Map<?,?>)invoke(s, "parseQuery", new Class[]{String.class}, "path=" + URLEncoder.encode(name, "UTF-8"));
            File actual = (File)invoke(s, "resolveFile", new Class[]{String.class}, query.get("path"));
            if (actual == null || !actual.getCanonicalFile().equals(root.resolve(name).toFile().getCanonicalFile())) errors.add(name + " -> " + actual);
        }
        require(errors.isEmpty(), "URL path decoded more than once: " + errors);
    }
    static void filenames(Path root) throws Exception {
        FileShareServer s = server(root); markRunning(s);
        try {
            for (String name : new String[]{"plus+literal.txt", "percent%.txt", "encoded%2B.txt", "literal%20.txt"}) {
                String response = upload(s, name, "upload:" + name);
                require(response.contains(" 200 "), name + " status=" + response);
                Path expected = root.resolve(name);
                require(Files.exists(expected), "multipart filename changed: " + name);
                require(Arrays.equals(Files.readAllBytes(expected), b("upload:" + name)), "wrong upload content " + name);
            }
        } finally { s.stop(); }
    }
    static final class CloseAwareGate extends InputStream {
        final CountDownLatch entered, release;
        final ByteArrayInputStream data;
        volatile boolean closed;
        boolean first = true;
        CloseAwareGate(CountDownLatch e, CountDownLatch r, byte[] wire) { entered=e; release=r; data=new ByteArrayInputStream(wire); }
        public int read() throws IOException {
            if (first) {
                first=false; entered.countDown();
                boolean interrupted=false;
                for (;;) { try { release.await(); break; } catch (InterruptedException e) { interrupted=true; } }
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (closed) throw new SocketException("closed by server");
            return data.read();
        }
        public void close() { closed=true; release.countDown(); }
    }
    static final class ClosingSocket extends AuditNetwork.FakeSocket {
        ClosingSocket(InputStream in) { super(in); }
        public void close() {
            super.close();
            try { in.close(); } catch (IOException ignored) { }
        }
    }
    static void stopConnections(Path root) throws Exception {
        FileShareServer s = server(root);
        Path victim = root.resolve("stop-test.txt"); Files.write(victim, b("keep"));
        CountDownLatch entered=new CountDownLatch(4);
        List<CloseAwareGate> gates = new ArrayList<>();
        List<Socket> sockets = new ArrayList<>();
        byte[] read=request("GET", "/", "text/plain", new byte[0]);
        byte[] write=request("POST", "/delete?path=stop-test.txt", "application/x-www-form-urlencoded", new byte[0]);
        for (int i=0; i<7; i++) {
            if (i<4) { CloseAwareGate gate=new CloseAwareGate(entered,new CountDownLatch(1),i==0?write:read); gates.add(gate); sockets.add(new ClosingSocket(gate)); }
            else sockets.add(new ClosingSocket(new ByteArrayInputStream(read)));
        }
        ThreadFactory factory=r->{ Thread t=new Thread(r,"test-fileshare-worker"); t.setDaemon(true); return t; };
        ThreadPoolExecutor pool=new ThreadPoolExecutor(4,4,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<Runnable>(16),factory);
        AuditNetwork.set(s,"workers",pool);
        AuditNetwork.set(s,"serverSocket",new AuditNetwork.FakeServerSocket(sockets));
        markRunning(s);
        AtomicReference<Throwable> acceptError=new AtomicReference<>();
        Thread accept=new Thread(()->{try { invoke(s,"acceptLoop",new Class[]{}); } catch(Throwable e){acceptError.set(e);}}, "test-fileshare-accept");
        accept.setDaemon(true); AuditNetwork.set(s,"acceptThread",accept); accept.start();
        try {
            require(entered.await(5,TimeUnit.SECONDS),"setup: four handlers not reading");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(pool.getQueue().size()!=3 && System.nanoTime()<deadline) Thread.yield();
            require(pool.getQueue().size()==3,"setup: three accepted sockets not queued");
            long start=System.nanoTime(); s.stop();
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            int closed=0; for(Socket socket:sockets) if(socket.isClosed()) closed++;
            for(CloseAwareGate gate:gates) gate.release.countDown();
            boolean terminated=pool.awaitTermination(5,TimeUnit.SECONDS); accept.join(1000);
            boolean kept=Files.exists(victim);
            System.out.println("DETAIL stop closed_at_return="+closed+"/7 victim_preserved="+kept+" terminated="+terminated+" elapsed_ms="+elapsed);
            require(acceptError.get()==null,"accept loop error: "+acceptError.get());
            require(closed==7 && kept && terminated,"N01 accepted sockets leaked or write executed after stop: closed="+closed+" victim="+kept+" terminated="+terminated);
            s.stop(); // idempotence
        } finally {
            for(CloseAwareGate gate:gates) gate.release.countDown(); for(Socket socket:sockets) socket.close();
            pool.shutdownNow(); s.stop(); accept.join(1000);
        }
    }
    static void concurrentNames(Path root, int rounds) throws Exception {
        FileShareServer s=server(root); markRunning(s);
        ExecutorService pool=Executors.newFixedThreadPool(2,r->{Thread t=new Thread(r,"test-upload");t.setDaemon(true);return t;});
        try {
            for (int round=0; round<rounds; round++) {
                final String name="same-"+round+".txt";
                final String[] payload={"first-normal-client-"+round,"second-normal-client-"+round};
                CountDownLatch ready=new CountDownLatch(2), go=new CountDownLatch(1);
                List<Future<String>> jobs=new ArrayList<>();
                for (int i=0;i<2;i++) {
                    final int client=i;
                    jobs.add(pool.submit(()->{ready.countDown(); require(go.await(5,TimeUnit.SECONDS),"start gate timeout"); return upload(s,name,payload[client]);}));
                }
                require(ready.await(5,TimeUnit.SECONDS),"workers not ready"); go.countDown();
                String a=jobs.get(0).get(10,TimeUnit.SECONDS), c=jobs.get(1).get(10,TimeUnit.SECONDS);
                int winner=a.contains(" 200 ") ? 0 : c.contains(" 200 ") ? 1 : -1;
                require((a.contains(" 200 ") && c.contains(" 409 ")) || (c.contains(" 200 ") && a.contains(" 409 ")),"round="+round+" expected one 200 and one 409, got ["+a+", "+c+"]");
                require(winner>=0 && Arrays.equals(Files.readAllBytes(root.resolve(name)),b(payload[winner])),"successful client's file overwritten round="+round);
            }
            System.out.println("DETAIL concurrent_upload_rounds="+rounds+" scheduling=stress_not_exhaustive");
        } finally { pool.shutdownNow(); s.stop(); }
    }
    static void missingTerminator(Path root) throws Exception {
        FileShareServer s=server(root);
        for(String text:new String[]{HEAD+"body", HEAD+"body\r\n"+BOUNDARY+"X"}) {
            byte[] wire=b(text); Path tmp=Files.createTempFile(root,"incomplete-",".tmp");
            try {
                Object result=invoke(s,"streamMultipartFile",new Class[]{InputStream.class,File.class,byte[].class,long.class},new ByteArrayInputStream(wire),tmp.toFile(),b(BOUNDARY),(long)wire.length);
                require(result==null,"accepted upload without legal closing boundary");
            } finally { Files.deleteIfExists(tmp); }
        }
    }
    static final class BlockingOutput extends OutputStream {
        final CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
        public void write(int value) throws IOException {
            entered.countDown();
            try { if(!release.await(10,TimeUnit.SECONDS)) throw new IOException("test write gate timed out"); }
            catch(InterruptedException e) { throw new IOException(e); }
        }
    }
    static void responseLock(Path root) throws Exception {
        FileShareServer s=server(root); markRunning(s);
        Files.write(root.resolve("existing.txt"),b("keep"));
        String boundary="ResponseBoundary";
        byte[] body=b("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"existing.txt\"\r\n\r\ndata\r\n--"+boundary+"--\r\n");
        BlockingOutput output=new BlockingOutput();
        Socket socket=new AuditNetwork.FakeSocket(new ByteArrayInputStream(request("POST","/upload","multipart/form-data; boundary="+boundary,body))) {
            public OutputStream getOutputStream() { return output; }
        };
        ExecutorService pool=Executors.newFixedThreadPool(2,r->{Thread t=new Thread(r,"test-response-lock");t.setDaemon(true);return t;});
        try {
            Future<?> handler=pool.submit(()->{try{invoke(s,"handleConnection",new Class[]{Socket.class},socket);}catch(Exception e){throw new RuntimeException(e);}});
            require(output.entered.await(5,TimeUnit.SECONDS),"setup: conflict response not reached");
            Future<?> stop=pool.submit(s::stop);
            boolean stopped;
            try { stop.get(1000,TimeUnit.MILLISECONDS); stopped=true; } catch(TimeoutException blocked) { stopped=false; }
            output.release.countDown(); handler.get(5,TimeUnit.SECONDS); stop.get(5,TimeUnit.SECONDS);
            require(stopped,"stop blocked by conflict response write under lifecycle lock (>1000ms)");
            require(Arrays.equals(Files.readAllBytes(root.resolve("existing.txt")),b("keep")),"existing file overwritten");
        } finally { output.release.countDown(); pool.shutdownNow(); s.stop(); }
    }
    @SuppressWarnings("unchecked")
    static void stoppedCommit(Path root) throws Exception {
        FileShareServer s=server(root); markRunning(s);
        ThreadLocal<Long> requestGeneration;
        long generation;
        try { requestGeneration=(ThreadLocal<Long>)AuditNetwork.field(s,"requestGeneration"); generation=((Number)AuditNetwork.field(s,"generation")).longValue(); }
        catch(NoSuchFieldException missing) { s.stop(); throw new AssertionError("no stale-request generation protection field; use legacy stop reproduction"); }
        s.stop(); requestGeneration.set(generation);
        try {
            String boundary="StoppedBoundary";
            byte[] body=b("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"late.txt\"\r\n\r\nlate\r\n--"+boundary+"--\r\n");
            Map<String,String> headers=new LinkedHashMap<>();
            headers.put("host","localhost"); headers.put("origin","http://localhost"); headers.put("x-aion-csrf","1");
            headers.put("content-type","multipart/form-data; boundary="+boundary); headers.put("content-length",Integer.toString(body.length));
            ByteArrayOutputStream response=new ByteArrayOutputStream();
            invoke(s,"handleUpload",new Class[]{InputStream.class,OutputStream.class,Map.class,String.class},new ByteArrayInputStream(body),response,headers,"127.0.0.1");
            require(!Files.exists(root.resolve("late.txt")),"old-generation upload committed after stop");
            require(!response.toString("UTF-8").contains(" 200 "),"stopped upload reported success");
        } finally { requestGeneration.remove(); s.stop(); }
    }
    public static void main(String[] args) throws Exception {
        Path root=Paths.get(args[0]); Files.createDirectories(root);
        int rounds=args.length>1?Integer.parseInt(args[1]):64;
        require(rounds>0 && rounds<=10000,"rounds must be 1..10000");
        test("N02_auth_snapshot_and_negative_credentials",()->authSnapshotAndNegatives(root.resolve("auth")));
        test("N02_multipart_all_split_positions",()->multipart(root.resolve("multipart")));
        test("N03_boundary_prefix_payload",()->prefixes(root.resolve("prefixes")));
        test("N03_missing_terminal_boundary",()->missingTerminator(root.resolve("incomplete")));
        test("N04_query_path_single_decode",()->paths(root.resolve("paths")));
        test("N04_multipart_filename_literal",()->filenames(root.resolve("filenames")));
        test("N01_stop_active_and_queued_sockets",()->stopConnections(root.resolve("stop")));
        test("N07_same_name_concurrent_upload",()->concurrentNames(root.resolve("race"),rounds));
        test("N01_stale_generation_no_commit",()->stoppedCommit(root.resolve("stale")));
        test("N01_conflict_response_not_under_lifecycle_lock",()->responseLock(root.resolve("response-lock")));
        System.out.println("RESULT passed="+passed+" failed="+failed);
        if(failed!=0) System.exit(1);
    }
}
