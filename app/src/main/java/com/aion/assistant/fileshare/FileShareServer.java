package com.aion.assistant.fileshare;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯 Java SE 实现的本地 HTTP 文件管理服务器（无第三方依赖，Java 8 / Android 8.1 兼容）。
 * 安全修订点 M1-M7 在对应代码处逐条注释标明。
 */
public final class FileShareServer {

    /** M2：认证 PIN 由服务实例提供不可变快照；轮换只替换快照，不修改共享数组。 */
    public interface PinProvider {
        String getPinSnapshot();
    }

    /** M5：五项开关由外部实现，每请求动态调用，改 pref 后即时生效。 */
    public interface PermissionProvider {
        boolean browse();

        boolean download();

        boolean upload();

        boolean delete();

        boolean rename();
    }

    /** 访问日志输出（绝不传 Authorization 头内容）。 */
    public interface LogSink {
        void log(String line);
    }

    /** M7：传输开始/结束回调，Service 层据此申请/释放 WakeLock；本类不持有 WakeLock。 */
    public interface TransferCallback {
        void onTransferStart();

        void onTransferEnd();
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_HEADER_BYTES = 16 * 1024;      // M4
    private static final int MAX_FORM_BODY_BYTES = 16 * 1024;   // 修复 Bug2：POST 表单体上限 16KB
    private static final int SOCKET_TIMEOUT_MS = 10 * 1000;     // M4
    private static final long MAX_UPLOAD_BYTES = 100L * 1024L * 1024L; // M4
    private static final int MAX_WORKERS = 4;                   // M4
    private static final int QUEUE_CAPACITY = 16;               // M4
    private static final String CSRF_TOKEN = "1";
    private static final int MAX_FAILED_PER_IP = 5;             // M2
    private static final long IP_BAN_DURATION_MS = 60L * 1000L; // M2
    private static final long GLOBAL_BACKOFF_BASE_MS = 500L;    // M2
    // 修4：全局失败计数的衰减窗口 —— 超过 10 分钟无新失败则清零，避免永久退避锁死。
    private static final long GLOBAL_BACKOFF_DECAY_MS = 10L * 60L * 1000L;

    private final File rootDir;
    private final String rootCanonical;
    private final PinProvider pinProvider;
    private final PermissionProvider perm;
    private final LogSink log;
    private final TransferCallback transferCb;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private final Object authLock = new Object();
    private final java.util.Set<Socket> connections = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());
    private final ThreadLocal<Long> requestGeneration = new ThreadLocal<Long>();
    private long generation;
    private java.util.concurrent.ScheduledExecutorService deadlines;

    private boolean mayCommit() {
        Long request = requestGeneration.get();
        return request == null || (started.get() && request.longValue() == generation);
    }

    private final Map<String, FailureRecord> failuresByIp = new HashMap<String, FailureRecord>();
    private final Map<String, Long> globalRetryAfter = new HashMap<String, Long>();
    private volatile int globalFailures = 0;
    private volatile long lastGlobalFailureAt = 0L;

    private ServerSocket serverSocket;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile int boundPort = -1;

    private static final class FailureRecord {
        int count;
        long firstAt;
        long bannedUntil;
    }

    private static final TransferCallback NOOP_CALLBACK = new TransferCallback() {
        @Override
        public void onTransferStart() {
        }

        @Override
        public void onTransferEnd() {
        }
    };

    /** 保留旧构造器接口；旧调用方得到一次性的不可变 PIN 快照。 */
    public FileShareServer(File rootDir, char[] pin, PermissionProvider perm, LogSink log, TransferCallback cb) {
        this(rootDir, immutablePinProvider(pin), perm, log, cb);
    }

    /** 新服务内部工厂：认证通过实例提供者读取当前不可变快照。 */
    public static FileShareServer withPinProvider(File rootDir, PinProvider pinProvider,
                                                   PermissionProvider perm, LogSink log,
                                                   TransferCallback cb) {
        return new FileShareServer(rootDir, pinProvider, perm, log, cb);
    }

    private FileShareServer(File rootDir, PinProvider pinProvider, PermissionProvider perm,
                            LogSink log, TransferCallback cb) {
        if (rootDir == null) {
            throw new IllegalArgumentException("rootDir is null");
        }
        String initialPin = pinProvider == null ? null : pinProvider.getPinSnapshot();
        if (initialPin == null || initialPin.isEmpty()) {
            throw new IllegalArgumentException("pin provider is empty");
        }
        this.rootDir = rootDir;
        try {
            this.rootCanonical = rootDir.getCanonicalPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid rootDir", e);
        }
        this.pinProvider = pinProvider;
        this.perm = perm;
        this.log = log == null ? new LogSink() {
            @Override
            public void log(String line) {
            }
        } : log;
        this.transferCb = cb == null ? NOOP_CALLBACK : cb;
    }

    private static PinProvider immutablePinProvider(char[] pin) {
        if (pin == null || pin.length == 0) {
            throw new IllegalArgumentException("pin is empty");
        }
        final String snapshot = new String(pin);
        return new PinProvider() {
            @Override
            public String getPinSnapshot() {
                return snapshot;
            }
        };
    }

    /** 端口刚被上一条生命周期释放、内核尚未回收时允许的有界重试次数。 */
    private static final int BIND_RETRY_MAX = 8;
    /** 绑定失败后的重试间隔。 */
    private static final long BIND_RETRY_DELAY_MS = 350L;

    /**
     * 新建并绑定 ServerSocket：捕获 {@link java.net.BindException} 最多重试 BIND_RETRY_MAX 次，
     * 每次间隔 BIND_RETRY_DELAY_MS（上一实例刚关闭时内核可能仍占用端口）。
     * 线程被中断则恢复中断标记并立即抛出；超上限原样抛出。
     */
    private static ServerSocket bindServerSocket(int port) throws IOException {
        for (int attempt = 0; ; attempt++) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                return ss;
            } catch (java.net.BindException be) {
                closeQuietly(ss);
                if (attempt >= BIND_RETRY_MAX || Thread.currentThread().isInterrupted()) {
                    throw be;
                }
                try {
                    Thread.sleep(BIND_RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw be;
                }
            } catch (IOException ioe) {
                closeQuietly(ss);
                throw ioe;
            }
        }
    }

    /** 绑定到指定端口；失败抛 IOException，由调用方处理，不自动跳端口。 */
    public void start(int port) throws IOException {
        if (port < 1 || port > 65535) {
            throw new IOException("invalid port: " + port);
        }
        // 修3：首次开启时共享根目录可能不存在，确保 mkdirs，失败明确抛 IOException。
        if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory()) {
            throw new IOException("cannot create root dir: " + rootDir.getAbsolutePath());
        }
        synchronized (lifecycleLock) {
            if (!started.compareAndSet(false, true)) {
                throw new IOException("already started");
            }
            ServerSocket ss = null;
            try {
                ss = bindServerSocket(port);
                this.serverSocket = ss;
                generation++;
                deadlines = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "fileshare-deadlines"); t.setDaemon(true); return t;
                });
                this.boundPort = ss.getLocalPort();
                final ThreadFactory factory = new ThreadFactory() {
                    private int index = 0;

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "aion-fileshare-" + (++index));
                        t.setDaemon(true);
                        return t;
                    }
                };
                // M4：固定 4 工作线程 + 容量 16 的有界队列，拒绝策略由 handleConnection 兜底关闭 socket。
                this.workers = new ThreadPoolExecutor(MAX_WORKERS, MAX_WORKERS, 0L,
                        TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(QUEUE_CAPACITY),
                        factory, new ThreadPoolExecutor.AbortPolicy());
                this.acceptThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop();
                    }
                }, "aion-fileshare-accept");
                this.acceptThread.setDaemon(true);
                this.acceptThread.start();
                writeLog("server started on port " + boundPort);
            } catch (Throwable t) {
                started.set(false);
                closeQuietly(ss);
                this.serverSocket = null;
                this.workers = null;
                this.boundPort = -1;
                if (t instanceof IOException) {
                    throw (IOException) t;
                }
                throw new IOException("start failed", t);
            }
        }
    }

    /** 关闭监听 socket、中断工作线程池并释放资源；可重复调用。 */
    public void stop() {
        synchronized (lifecycleLock) {
            if (!started.getAndSet(false)) {
                return;
            }
            generation++;
            for (Socket connection : connections) closeQuietly(connection);
            connections.clear();
            if (deadlines != null) { deadlines.shutdownNow(); deadlines = null; }
            ServerSocket ss = serverSocket;
            serverSocket = null;
            if (ss != null) {
                // 关闭监听 socket 让阻塞在 accept() 的线程抛 SocketException 退出，避免端口/线程泄漏。
                closeQuietly(ss);
            }
            Thread at = acceptThread;
            acceptThread = null;
            if (at != null) {
                at.interrupt();
            }
            ExecutorService pool = workers;
            workers = null;
            if (pool != null) {
                pool.shutdownNow();
            }
            synchronized (authLock) {
                failuresByIp.clear();
                globalRetryAfter.clear();
            }
            boundPort = -1;
            writeLog("server stopped");
        }
    }

    public int getPort() {
        return boundPort;
    }

    /**
     * M1：枚举所有非回环、已启用、IPv4 地址，供 UI 显示候选 URL；禁止硬编码 IP。
     */
    public static String[] listCandidateIPs() {
        List<String> result = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            if (nifs != null) {
                while (nifs.hasMoreElements()) {
                    NetworkInterface nif = nifs.nextElement();
                    try {
                        if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                            continue;
                        }
                    } catch (SocketException e) {
                        continue;
                    }
                    Enumeration<InetAddress> addresses = nif.getInetAddresses();
                    while (addresses != null && addresses.hasMoreElements()) {
                        InetAddress addr = addresses.nextElement();
                        byte[] raw = addr.getAddress();
                        if (addr.isLoopbackAddress() || raw == null || raw.length != 4) {
                            continue;
                        }
                        result.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Throwable t) {
            // 枚举失败时返回已收集到的结果，不影响服务本身。
        }
        return result.toArray(new String[result.size()]);
    }

    private void acceptLoop() {
        while (started.get()) {
            Socket socket = null;
            try {
                ServerSocket ss = serverSocket;
                if (ss == null || ss.isClosed()) {
                    break;
                }
                socket = ss.accept();
                final Socket accepted = socket;
                socket = null;
                synchronized (lifecycleLock) {
                    if (!started.get() || workers == null || deadlines == null) {
                        closeQuietly(accepted); continue;
                    }
                    final long acceptedGeneration = generation;
                    connections.add(accepted);
                    final java.util.concurrent.ScheduledFuture<?> expiry = deadlines.schedule(
                            () -> closeQuietly(accepted), 120, TimeUnit.SECONDS);
                    try {
                        workers.execute(() -> {
                            requestGeneration.set(acceptedGeneration);
                            try { handleConnection(accepted); }
                            finally {
                                requestGeneration.remove(); expiry.cancel(false);
                                connections.remove(accepted);
                            }
                        });
                    } catch (RejectedExecutionException e) {
                        expiry.cancel(false); connections.remove(accepted); closeQuietly(accepted);
                    }
                }
            } catch (SocketException e) {
                if (!started.get()) {
                    break;
                }
                writeLog("accept error: " + e.getMessage());
            } catch (IOException e) {
                if (!started.get()) {
                    break;
                }
                writeLog("accept error: " + e.getMessage());
            } catch (Throwable t) {
                if (!started.get()) {
                    break;
                }
                writeLog("accept fatal: " + t);
            } finally {
                if (socket != null) {
                    closeQuietly(socket);
                }
            }
        }
    }

    /** 单个连接的完整处理：M1 来源过滤 → M4 边界 → M2 鉴权 → 限流 → 路由。 */
    private void handleConnection(Socket socket) {
        String clientIp = "<unknown>";
        try {
            if (socket == null || socket.isClosed()) {
                return;
            }
            InetAddress peer = socket.getInetAddress();
            String ip = peer == null ? "" : peer.getHostAddress();
            // M1：只接受私网/链路本地来源 IP；其余直接关闭连接（不响应）。
            if (!isAllowedSource(peer)) {
                writeLog("blocked source " + safeIp(ip));
                return;
            }
            clientIp = ip;
            socket.setSoTimeout(SOCKET_TIMEOUT_MS); // M4：慢连接靠 SoTimeout 防拖死。
            socket.setTcpNoDelay(true);
            java.util.concurrent.ScheduledFuture<?> headerExpiry;
            synchronized (lifecycleLock) {
                if (!mayCommit() || deadlines == null) return;
                headerExpiry = deadlines.schedule(() -> closeQuietly(socket), 15, TimeUnit.SECONDS);
            }
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            RequestLine requestLine = readRequestLine(in);
            if (requestLine == null) {
                return;
            }
            Map<String, String> headers = readHeaders(in);
            if (headers == null) {
                return;
            }
            headerExpiry.cancel(false);
            synchronized (lifecycleLock) { if (!mayCommit()) return; }
            String host = header(headers, "Host");
            writeLog(clientIp + " " + requestLine.method + " " + safePath(requestLine.target)
                    + " host=" + safeHeader(host));

            // M2：全局失败指数退避 + per-IP 连续失败封禁，必须先过这两关再验 PIN。
            String backoff = globalBackoffDecision(clientIp);
            if (backoff != null) {
                writeResponse(out, 429, "Too Many Requests", null,
                        "retry-after".equals(backoff) ? text("Too Many Requests") : text("Global backoff"), "text/plain; charset=utf-8");
                return;
            }
            int ipCheck = ipFailureDecision(clientIp);
            if (ipCheck == 1) {
                writeResponse(out, 429, "Too Many Requests", null, text("Too Many Requests"), "text/plain; charset=utf-8");
                return;
            }
            if (!checkBasicAuth(headers)) {
                recordFailure(clientIp);
                Map<String, String> h = new LinkedHashMap<String, String>();
                h.put("WWW-Authenticate", "Basic realm=\"aion\"");
                writeResponse(out, 401, "Unauthorized", h, text("Unauthorized"), "text/plain; charset=utf-8");
                return;
            }
            clearFailure(clientIp);

            // M4：Expect: 100-continue 明确回 100 后再读 body。
            if ("100-continue".equalsIgnoreCase(header(headers, "Expect"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(UTF8));
                out.flush();
            }
            dispatch(socket, in, out, requestLine, headers, clientIp);
        } catch (SocketTimeoutException e) {
            writeLog(clientIp + " timeout");
        } catch (Throwable t) {
            writeLog(clientIp + " connection error: " + t);
        } finally {
            closeQuietly(socket); // M4：一请求一连接，连接始终关闭。
        }
    }

    /** M1：127/8、10/8、172.16/12、192.168/16、169.254/16 之外一律拒绝。 */
    private static boolean isAllowedSource(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        byte[] b = addr.getAddress();
        if (b == null || b.length != 4) {
            return false; // IPv6 不在白名单。
        }
        int a = b[0] & 0xff;
        int c = b[1] & 0xff;
        if (a == 127) {
            return true;
        }
        if (a == 10) {
            return true;
        }
        if (a == 172 && c >= 16 && c <= 31) {
            return true;
        }
        if (a == 192 && c == 168) {
            return true;
        }
        if (a == 169 && c == 254) {
            return true;
        }
        return false;
    }

    /** 纯 Java SE Base64 解码（Basic 鉴权用，避免依赖 android.jar 运行时实现）。 */
    private static byte[] decodeBase64(String s) {
        if (s == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length() * 3 / 4 + 4);
        int acc = 0;
        int bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') {
                break;
            }
            int v;
            if (c >= 'A' && c <= 'Z') {
                v = c - 'A';
            } else if (c >= 'a' && c <= 'z') {
                v = c - 'a' + 26;
            } else if (c >= '0' && c <= '9') {
                v = c - '0' + 52;
            } else if (c == '+') {
                v = 62;
            } else if (c == '/') {
                v = 63;
            } else if (c == '\r' || c == '\n' || c == ' ' || c == '\t') {
                continue;
            } else {
                return null;
            }
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    /** M2：Basic base64("aion:<pin>")，用户名必须是 aion；常量时间比对。 */
    private boolean checkBasicAuth(Map<String, String> headers) {
        String value = header(headers, "Authorization");
        if (value == null || !value.regionMatches(true, 0, "Basic ", 0, 6)) {
            return false;
        }
        String encoded = value.substring(6).trim();
        byte[] decoded = decodeBase64(encoded);
        if (decoded == null) {
            return false;
        }
        String pair = new String(decoded, UTF8);
        int colon = pair.indexOf(':');
        if (colon < 0) {
            return false;
        }
        String user = pair.substring(0, colon);
        String supplied = pair.substring(colon + 1);
        // M2：用户名必须是 aion，PIN 用 MessageDigest.isEqual 常量时间比对。
        String expectedPin = pinProvider.getPinSnapshot();
        if (expectedPin == null) {
            return false;
        }
        byte[] expected = expectedPin.getBytes(UTF8);
        byte[] actual = supplied.getBytes(UTF8);
        return "aion".equals(user) && MessageDigest.isEqual(expected, actual);
    }

    /** M2：全局失败轻限流 —— 仅限制未鉴权高频试探，上限 1 秒，避免其他设备输错 PIN 锁死车主。 */
    private String globalBackoffDecision(String clientIp) {
        synchronized (authLock) {
            long nowCheck = System.currentTimeMillis();
            if (globalFailures > 0 && lastGlobalFailureAt > 0L
                    && nowCheck - lastGlobalFailureAt > GLOBAL_BACKOFF_DECAY_MS) {
                globalFailures = 0;
                lastGlobalFailureAt = 0L;
                globalRetryAfter.clear();
            }
            int failures = globalFailures;
            if (failures < 5) {
                return null;
            }
            nowCheck = System.currentTimeMillis();
            Long until = globalRetryAfter.get(clientIp);
            if (until != null && nowCheck < until.longValue()) {
                return "retry-after";
            }
            // 全局轻限流封顶 1000ms（单 IP 连续失败由 ipFailureDecision 封禁 60 秒）。
            long backoff = Math.min(GLOBAL_BACKOFF_BASE_MS << Math.min(failures - 5, 1), 1000L);
            long next = nowCheck + backoff;
            globalRetryAfter.put(clientIp, Long.valueOf(next));
            // 清理过期表项，防止长期运行内存增长。
            if (globalRetryAfter.size() > 256) {
                List<String> dead = new ArrayList<String>();
                for (Map.Entry<String, Long> e : globalRetryAfter.entrySet()) {
                    if (e.getValue().longValue() <= nowCheck) {
                        dead.add(e.getKey());
                    }
                }
                for (String k : dead) {
                    globalRetryAfter.remove(k);
                }
            }
            return null;
        }
    }

    /** M2：per-IP 连续失败计数，>=5 次封 60 秒返回 429。 */
    private int ipFailureDecision(String clientIp) {
        synchronized (authLock) {
            FailureRecord r = failuresByIp.get(clientIp);
            if (r == null) {
                return 0;
            }
            long now = System.currentTimeMillis();
            if (r.bannedUntil > 0L) {
                if (now < r.bannedUntil) {
                    return 1;
                }
                failuresByIp.remove(clientIp);
                return 0;
            }
            // 超过 10 分钟无失败则重置窗口，避免历史失败永久累积。
            if (now - r.firstAt > 10L * 60L * 1000L) {
                failuresByIp.remove(clientIp);
                return 0;
            }
            return 0;
        }
    }

    /** M2：记录失败；不写 PIN、不写 Authorization 头。 */
    private void recordFailure(String clientIp) {
        synchronized (authLock) {
            long now = System.currentTimeMillis();
            FailureRecord r = failuresByIp.get(clientIp);
            if (r == null) {
                r = new FailureRecord();
                r.firstAt = now;
                failuresByIp.put(clientIp, r);
            }
            r.count++;
            if (r.count >= MAX_FAILED_PER_IP) {
                r.bannedUntil = now + IP_BAN_DURATION_MS;
            }
            globalFailures++;
            lastGlobalFailureAt = now;
            if (globalFailures > 1000) {
                globalFailures = 1000; // 上限，防止溢出。
            }
        }
    }

    /** M2：成功认证清零该 IP 计数，并解除全局轻限流以免车主受其他 IP 输错影响。 */
    private void clearFailure(String clientIp) {
        synchronized (authLock) {
            failuresByIp.remove(clientIp);
            globalRetryAfter.clear();
            globalFailures = 0;
            lastGlobalFailureAt = 0L;
        }
    }

    /** 路由分发：M5 每个路由前动态调用 perm 对应方法。 */
    private void dispatch(Socket socket, InputStream in, OutputStream out,
                          RequestLine requestLine, Map<String, String> headers, String clientIp) {
        String target = requestLine.target;
        int q = target.indexOf('?');
        String pathOnly = q >= 0 ? target.substring(0, q) : target;
        String query = q >= 0 ? target.substring(q + 1) : "";
        Map<String, String> params = parseQuery(query);
        try {
            // 修复 Bug2：POST + application/x-www-form-urlencoded 的表单体并入 params。
            // CSRF 校验仍在各写 handler 内、读 body 之前基于 headers 完成；
            // 读完后 handleDelete/handleRename 的 drainBody 立即 EOF，不会阻塞。
            if ("POST".equals(requestLine.method)) {
                String ct = header(headers, "Content-Type");
                if (ct != null && ct.toLowerCase(Locale.US).startsWith("application/x-www-form-urlencoded")) {
                    params.putAll(parseFormBody(in, headers, clientIp));
                }
            }
            if ("GET".equals(requestLine.method) && "/".equals(pathOnly)) {
                // M5：browse 开关，每请求动态读取。
                if (perm == null || !perm.browse()) {
                    writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                    return;
                }
                handleBrowse(out, params, headers);
                return;
            }
            if ("GET".equals(requestLine.method) && "/file".equals(pathOnly)) {
                // M5：download 开关，每请求动态读取。
                if (perm == null || !perm.download()) {
                    writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                    return;
                }
                handleDownload(socket, in, out, params, headers, clientIp);
                return;
            }
            if ("POST".equals(requestLine.method) && "/upload".equals(pathOnly)) {
                // M5：upload 开关，每请求动态读取。
                if (perm == null || !perm.upload()) {
                    writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                    return;
                }
                handleUpload(in, out, headers, clientIp);
                return;
            }
            if ("POST".equals(requestLine.method) && "/delete".equals(pathOnly)) {
                // M5：delete 开关，每请求动态读取。
                if (perm == null || !perm.delete()) {
                    writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                    return;
                }
                handleDelete(in, out, params, headers, clientIp);
                return;
            }
            if ("POST".equals(requestLine.method) && "/rename".equals(pathOnly)) {
                // M5：rename 开关，每请求动态读取。
                if (perm == null || !perm.rename()) {
                    writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                    return;
                }
                handleRename(in, out, params, headers, clientIp);
                return;
            }
            writeResponse(out, 404, "Not Found", null, text("Not Found"), "text/plain; charset=utf-8");
        } catch (Throwable t) {
            writeLog(clientIp + " request error: " + t);
            try {
                writeResponse(out, 500, "Internal Server Error", null,
                        text("Internal Server Error"), "text/plain; charset=utf-8");
            } catch (Throwable ignored) {
                // 连接可能已断，忽略。
            }
        }
    }

    /** M3：所有写操作必须同时具备 X-Aion-CSRF: 1 且与 Host 一致的 Origin/Referer。 */
    private boolean checkCsrf(Map<String, String> headers) {
        if (!CSRF_TOKEN.equals(header(headers, "X-Aion-CSRF"))) {
            return false;
        }
        String host = normalizeHost(header(headers, "Host"));
        if (host == null) {
            return false;
        }
        String origin = header(headers, "Origin");
        String referer = header(headers, "Referer");
        String candidate = origin != null ? origin : referer;
        if (candidate == null) {
            return false;
        }
        return host.equals(normalizeHost(candidate));
    }

    private static String normalizeHost(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        // 去 userinfo，去 IPv6 方括号，统一小写与默认端口形式。
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        if (s.startsWith("[") && s.indexOf(']') > 0) {
            int rb = s.indexOf(']');
            s = s.substring(1, rb); // IPv6 字面量去方括号。
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':', colon + 1) < 0) {
                s = s.substring(0, colon); // 忽略端口号：Origin/Referer 常不带端口。
            }
        }
        return s.toLowerCase(Locale.US);
    }

    /** M3：Host 用于 CSRF 比对，规范化为不含端口的主机名。
     *  非阻塞观察：normalizeHost 忽略端口，靠 X-Aion-CSRF 自定义头兜底，此处不改逻辑。 */
    private static String normalizeHostForCompare(String value) {
        return normalizeHost(value);
    }

    /** GET /：目录列表（含上级、条目、大小、时间、链接标注及按开关显示的操作）。 */
    private void handleBrowse(OutputStream out, Map<String, String> params, Map<String, String> headers) {
        String raw = param(params, "path");
        File dir = resolveDirectory(raw);
        if (dir == null) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        File[] children = dir.listFiles();
        List<File> entries = new ArrayList<File>();
        if (children != null) {
            for (File child : children) {
                try {
                    // M6：symlink 越界的不列出/不跟随；越界判断以 canonical 为准。
                    String canonical = child.getCanonicalPath();
                    if (!isInsideRoot(canonical)) {
                        continue;
                    }
                    entries.add(child);
                } catch (IOException e) {
                    // 无法解析 canonical 的条目跳过。
                }
            }
        }
        Collections.sort(entries, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        boolean canDownload = perm != null && perm.download();
        boolean canUpload = perm != null && perm.upload();
        boolean canDelete = perm != null && perm.delete();
        boolean canRename = perm != null && perm.rename();

        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">");
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">");
        sb.append("<title>Aion Files</title>");
        sb.append("<style>");
        sb.append("body{font-family:system-ui,-apple-system,sans-serif;margin:14px;background:#f6f7f9;color:#1d2430;font-size:16px;line-height:1.5}");
        sb.append("h1{font-size:22px;margin:0 0 8px}p{margin:6px 0}a{color:#1769d6}");
        sb.append("ul{list-style:none;padding:0;margin:10px 0}li{background:#fff;border:1px solid #e3e7ee;border-radius:10px;padding:10px 12px;margin:8px 0;word-break:break-all}");
        sb.append("small{display:block;color:#6b7280;font-size:12px;margin-top:2px}");
        sb.append("button,.upbtn{display:inline-block;min-height:44px;padding:8px 16px;margin:4px 4px 0 0;border:0;border-radius:8px;background:#1769d6;color:#fff;font-size:16px;font-weight:600;cursor:pointer}");
        sb.append(".up{background:#fff;border:1px solid #e3e7ee;border-radius:12px;padding:12px;margin:12px 0}");
        sb.append(".up input[type=file]{display:block;width:100%;margin:8px 0 12px;font-size:16px}");
        sb.append("#upMsg{display:block;margin-top:8px;color:#1769d6;font-size:14px}");
        sb.append("</style></head><body>");
        sb.append("<h1>Aion Files</h1>");
        // M3：路径与文件名全部 HTML 转义（& < > " '）。
        sb.append("<p>目录: ").append(html(raw == null ? "" : raw)).append("</p>");
        try {
            String relative = dir.getCanonicalPath().substring(rootCanonical.length());
            // 修2：relative 形如 "/sub/a"，上级为 "/sub"；根（相对路径为空或 "/"）不显示上级链接。
            // 原实现把当前目录自身当作 parent，导致 ".. (上级)" 指回自己。
            String parent = null;
            if (relative.length() > 1) {
                int lastSlash = Math.max(relative.lastIndexOf('/'), relative.lastIndexOf('\\'));
                parent = lastSlash <= 0 ? "" : relative.substring(0, lastSlash);
            }
            if (parent != null) {
                sb.append("<p><a href=\"/?path=")
                        .append(html(urlEncode(parent.startsWith("/") || parent.startsWith("\\") ? parent.substring(1) : parent)))
                        .append("\">.. (上级)</a></p>");
            }
        } catch (IOException e) {
            // 根目录时不显示上级链接。
        }
        if (canUpload) {
            sb.append("<div class=\"up\"><b>上传图片 / 视频到车机</b>");
            sb.append("<form id=\"up\"><input type=\"file\" id=\"f\" multiple accept=\"image/*,video/*\">");
            sb.append("<button class=\"upbtn\" type=\"submit\" id=\"upBtn\">上传</button></form>");
            sb.append("<span id=\"upMsg\"></span></div>");
        }
        sb.append("<ul>");
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        for (File child : entries) {
            String name = child.getName();
            String shown = html(name) + (isSymlink(child) && isOutsideRootQuiet(child) ? " (链接)" : "");
            String childPath = relativePath(child);
            String encoded = urlEncode(childPath);
            sb.append("<li>");
            if (child.isDirectory()) {
                sb.append("<a href=\"/?path=").append(html(encoded)).append("\">").append(shown).append("/</a>");
            } else {
                sb.append(shown);
                if (canDownload) {
                    sb.append(" <a href=\"/file?path=").append(html(encoded)).append("\">下载</a>");
                }
            }
            sb.append(" <small>").append(child.isDirectory() ? "DIR" : Long.toString(child.length()))
                    .append(" · ").append(fmt.format(new Date(child.lastModified()))).append("</small>");
            if (canDelete) {
                sb.append(" <button onclick=\"aionDel(").append(jsString(encoded)).append(")\">删除</button>");
            }
            if (canRename) {
                sb.append(" <button onclick=\"aionRen(").append(jsString(encoded)).append(")\">重命名</button>");
            }
            sb.append("</li>");
        }
        sb.append("</ul>");
        // M3：用 fetch 携带自定义 X-Aion-CSRF 头；token 固定 "1"，真正校验依靠 Origin/Referer + 头。
        sb.append("<script>");
        sb.append("var TOKEN='1';");
        sb.append("function aionHeaders(){return {'X-Aion-CSRF':TOKEN,'Content-Type':'application/x-www-form-urlencoded; charset=UTF-8'};}");
        sb.append("function aionDel(p){if(!confirm('删除?'))return;fetch('/delete?path='+encodeURIComponent(p),{method:'POST',credentials:'same-origin',headers:aionHeaders()}).then(function(){location.reload();});}");
        sb.append("function aionRen(p){var n=prompt('新名称');if(!n)return;var b='from='+encodeURIComponent(p)+'&to='+encodeURIComponent(n);fetch('/rename',{method:'POST',credentials:'same-origin',headers:aionHeaders(),body:b}).then(function(){location.reload();});}");
        if (canUpload) {
            sb.append("var upFiles=[];");
            sb.append("function aionUploadNext(){");
            sb.append("if(!upFiles.length){document.getElementById('upMsg').textContent='上传成功！';setTimeout(function(){location.reload();},500);return;}");
            sb.append("var f=upFiles.shift();var msg=document.getElementById('upMsg');msg.textContent='正在上传…（'+f.name+'）';");
            sb.append("var fd=new FormData();fd.append('file',f);");
            sb.append("fetch('/upload',{method:'POST',credentials:'same-origin',headers:{'X-Aion-CSRF':TOKEN},body:fd}).then(function(r){");
            sb.append("if(r.status===200){aionUploadNext();return;}");
            sb.append("if(r.status===409){msg.textContent='车机已有同名文件，请先重命名或删除旧文件';}");
            sb.append("else{r.text().then(function(t){msg.textContent=t||('上传失败：'+r.status);});}");
            sb.append("document.getElementById('upBtn').disabled=false;document.getElementById('f').disabled=false;}).catch(function(e){");
            sb.append("msg.textContent='上传失败：'+e;document.getElementById('upBtn').disabled=false;document.getElementById('f').disabled=false;});}");
            sb.append("document.getElementById('up').onsubmit=function(e){e.preventDefault();var list=document.getElementById('f').files;if(!list.length)return;upFiles=Array.prototype.slice.call(list);document.getElementById('upBtn').disabled=true;document.getElementById('f').disabled=true;aionUploadNext();};");
        }
        sb.append("</script></body></html>");
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Cache-Control", "no-store");
        writeResponse(out, 200, "OK", h, sb.toString().getBytes(UTF8), "text/html; charset=utf-8");
    }

    /** GET /file：流式下载，Range 支持单段，附件下载 + nosniff。 */
    private void handleDownload(Socket socket, InputStream in, OutputStream out,
                                Map<String, String> params, Map<String, String> headers, String clientIp) {
        File file = resolveFile(param(params, "path"));
        if (file == null) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        if (!file.exists() || !file.isFile()) {
            writeResponse(out, 404, "Not Found", null, text("Not Found"), "text/plain; charset=utf-8");
            return;
        }
        long size = file.length();
        long start = 0L;
        long end = size - 1L;
        boolean partial = false;
        String range = header(headers, "Range");
        if (range != null && range.length() > 0) {
            String spec = range.trim();
            // M4：多段（含逗号）不支持，返回 416。
            if (!spec.regionMatches(true, 0, "bytes=", 0, 6) || spec.indexOf(',') >= 0) {
                writeInvalidRange(out, size);
                return;
            }
            String value = spec.substring(6).trim();
            int dash = value.indexOf('-');
            if (dash < 0) {
                writeInvalidRange(out, size);
                return;
            }
            String left = value.substring(0, dash).trim();
            String right = value.substring(dash + 1).trim();
            try {
                if (left.length() == 0) {
                    // 支持 bytes=-N 后缀形式。
                    if (right.length() == 0) {
                        writeInvalidRange(out, size);
                        return;
                    }
                    long suffix = Long.parseLong(right);
                    if (suffix <= 0L || suffix > size) {
                        writeInvalidRange(out, size);
                        return;
                    }
                    start = size - suffix;
                    end = size - 1L;
                } else {
                    start = Long.parseLong(left);
                    if (right.length() > 0) {
                        end = Long.parseLong(right);
                    }
                    if (start < 0L || end < start || start >= size) {
                        writeInvalidRange(out, size);
                        return;
                    }
                    if (end >= size) {
                        end = size - 1L;
                    }
                }
            } catch (NumberFormatException e) {
                writeInvalidRange(out, size);
                return;
            }
            partial = true;
        }
        long length = end - start + 1L;
        Map<String, String> h = new LinkedHashMap<String, String>();
        // M3：强制附件下载 + nosniff，避免 XSS。
        h.put("Content-Disposition", "attachment; filename*=UTF-8''" + urlEncode(file.getName()));
        h.put("X-Content-Type-Options", "nosniff");
        h.put("Content-Type", "application/octet-stream");
        h.put("Accept-Ranges", "bytes");
        if (partial) {
            h.put("Content-Range", "bytes " + start + "-" + end + "/" + size);
        }
        writeHeaders(out, partial ? 206 : 200, partial ? "Partial Content" : "OK", h, length);
        FileInputStream fis = null;
        boolean startedTransfer = false;
        try {
            fis = new FileInputStream(file);
            if (fis.skip(start) != start) {
                throw new IOException("skip failed");
            }
            // M7：上传/下载流传输开始通知 Service 管理 WakeLock。
            transferCb.onTransferStart();
            startedTransfer = true;
            copyExactly(new BufferedInputStream(fis), out, length);
        } catch (Throwable t) {
            writeLog(clientIp + " download failed: " + t);
        } finally {
            if (startedTransfer) {
                // M7：结束（含异常）在 finally 中通知，绝不漏释放。
                try {
                    transferCb.onTransferEnd();
                } catch (Throwable ignored) {
                }
            }
            closeQuietly(fis);
        }
    }

    private void writeInvalidRange(OutputStream out, long size) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Content-Range", "bytes */" + size);
        writeResponse(out, 416, "Range Not Satisfiable", h, text("Invalid Range"), "text/plain; charset=utf-8");
    }

    /** POST /upload：multipart 流式解析，临时文件 + 原子 rename。 */
    private void handleUpload(InputStream in, OutputStream out, Map<String, String> headers, String clientIp) {
        if (!checkCsrf(headers)) {
            // M3：缺失/不匹配的 CSRF 头或 Origin/Referer 一律 403。
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        String contentType = header(headers, "Content-Type");
        String boundary = extractBoundary(contentType);
        if (boundary == null) {
            writeResponse(out, 400, "Bad Request", null, text("Missing boundary"), "text/plain; charset=utf-8");
            return;
        }
        String lengthHeader = header(headers, "Content-Length");
        long contentLength;
        try {
            contentLength = Long.parseLong(lengthHeader == null ? "-1" : lengthHeader.trim());
        } catch (NumberFormatException e) {
            contentLength = -1L;
        }
        // M4：Content-Length 必填、上限 100MB、剩余空间检查。
        if (contentLength < 0L || contentLength > MAX_UPLOAD_BYTES) {
            writeResponse(out, 413, "Payload Too Large", null, text("Invalid or too large Content-Length"),
                    "text/plain; charset=utf-8");
            return;
        }
        if (rootDir.getUsableSpace() < contentLength) {
            writeResponse(out, 507, "Insufficient Storage", null, text("Insufficient storage"),
                    "text/plain; charset=utf-8");
            return;
        }
        File temp = null;
        boolean startedTransfer = false;
        try {
            temp = File.createTempFile("aion-upload-", ".tmp", rootDir);
            // M7：上传从网络读取 body 前通知 Service，结束（含异常）在 finally 中通知。
            transferCb.onTransferStart();
            startedTransfer = true;
            byte[] boundaryBytes = ("--" + boundary).getBytes(UTF8);
            MultipartResult result = streamMultipartFile(in, temp, boundaryBytes, contentLength);
            if (result == null) {
                writeResponse(out, 400, "Bad Request", null, text("No file field"), "text/plain; charset=utf-8");
                return;
            }
            // M6：上传文件名净化：去 / 和 \、去 ..、取 basename、长度>200 截断、净化后为空拒绝。
            String safeName = sanitizeFileName(result.fileName);
            if (safeName == null) {
                writeResponse(out, 400, "Bad Request", null, text("Invalid file name"), "text/plain; charset=utf-8");
                return;
            }
            File target = resolveFile(safeName);
            if (target == null) {
                writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                return;
            }
            int committed = commitMove(temp, target);
            if (committed != 200) {
                writeResponse(out, committed, committed == 409 ? "Conflict" : "Service Unavailable",
                        null, text("Upload not committed"), "text/plain; charset=utf-8");
                return;
            }
            temp = null;
            writeResponse(out, 200, "OK", null, text("Uploaded: " + safeName), "text/plain; charset=utf-8");
        } catch (Throwable t) {
            writeLog(clientIp + " upload failed: " + t);
            writeResponse(out, 500, "Internal Server Error", null, text("Upload failed"), "text/plain; charset=utf-8");
        } finally {
            if (startedTransfer) {
                try {
                    transferCb.onTransferEnd();
                } catch (Throwable ignored) {
                }
            }
            // M4：任何异常路径都清理临时文件。
            if (temp != null && temp.exists() && !temp.delete()) {
                temp.deleteOnExit();
            }
        }
    }

    /** multipart 流式解析：按 boundary 分块读，边读边写文件，绝不整包载入内存。 */
    private MultipartResult streamMultipartFile(InputStream in, File temp,
                                                byte[] boundary, long contentLength) throws IOException {
        // The form emits exactly one file part. Consume each byte once, with a bounded
        // header and a rolling delimiter window; never treat a boundary prefix as EOF.
        final long[] remaining = { contentLength };
        InputStream body = new InputStream() {
            @Override public int read() throws IOException {
                if (remaining[0] <= 0) return -1;
                int value = in.read();
                if (value < 0) throw new IOException("truncated multipart body");
                remaining[0]--; return value;
            }
            @Override public int read(byte[] data, int off, int len) throws IOException {
                if (remaining[0] <= 0) return -1;
                int count = in.read(data, off, (int) Math.min(len, remaining[0]));
                if (count < 0) throw new IOException("truncated multipart body");
                remaining[0] -= count; return count;
            }
        };
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        byte[] terminator = {13, 10, 13, 10};
        while (state < 4) {
            int value = body.read();
            if (value < 0 || head.size() >= MAX_HEADER_BYTES) return null;
            head.write(value);
            state = value == terminator[state] ? state + 1 : (value == 13 ? 1 : 0);
        }
        byte[] headers = head.toByteArray();
        byte[] opening = (new String(boundary, UTF8) + "\r\n").getBytes(UTF8);
        if (headers.length < opening.length + 4) return null;
        for (int i = 0; i < opening.length; i++) if (headers[i] != opening[i]) return null;
        String name = extractPartFileName(new String(headers, opening.length,
                headers.length - opening.length - 4, UTF8));
        if (name == null) return null;
        byte[] delimiter = ("\r\n" + new String(boundary, UTF8)).getBytes(UTF8);
        int keep = delimiter.length + 3;
        byte[] carry = new byte[keep];
        int carryLength = 0;
        byte[] incoming = new byte[8192];
        try (FileOutputStream output = new FileOutputStream(temp)) {
            while (true) {
                int n = body.read(incoming);
                if (n < 0) return null;
                if (n == 0) continue;
                byte[] chunk = new byte[carryLength + n];
                System.arraycopy(carry, 0, chunk, 0, carryLength);
                System.arraycopy(incoming, 0, chunk, carryLength, n);
                for (int i = 0; i + delimiter.length + 2 <= chunk.length; i++) {
                    boolean match = true;
                    for (int j = 0; j < delimiter.length; j++) {
                        if (chunk[i + j] != delimiter[j]) { match = false; break; }
                    }
                    if (!match) continue;
                    int suffix = i + delimiter.length;
                    if (chunk[suffix] == '-' && chunk[suffix + 1] == '-') {
                        int after = suffix + 2;
                        // --boundary--X is literal file data, not a valid closing delimiter.
                        if (after == chunk.length) {
                            if (remaining[0] != 0) continue;
                        } else {
                            if (chunk[after] != 13) continue;
                            if (after + 1 == chunk.length) continue;
                            if (chunk[after + 1] != 10) continue;
                        }
                        output.write(chunk, 0, i);
                        // A closing delimiter permits only optional CRLF. Reject declared
                        // truncation, additional parts or arbitrary trailing bytes.
                        ByteArrayOutputStream tail = new ByteArrayOutputStream(2);
                        tail.write(chunk, suffix + 2, chunk.length - suffix - 2);
                        if (tail.size() > 2) return null;
                        int value;
                        while ((value = body.read()) >= 0) {
                            if (tail.size() >= 2) return null;
                            tail.write(value);
                        }
                        byte[] ending = tail.toByteArray();
                        if (ending.length != 0 && !(ending.length == 2
                                && ending[0] == 13 && ending[1] == 10)) return null;
                        return new MultipartResult(name);
                    }
                    if (chunk[suffix] == 13 && chunk[suffix + 1] == 10) return null;
                    // Not a MIME delimiter: keep the complete literal prefix as file data.
                }
                int flush = Math.max(0, chunk.length - keep);
                output.write(chunk, 0, flush);
                carryLength = chunk.length - flush;
                System.arraycopy(chunk, flush, carry, 0, carryLength);
            }
        }
    }

    private static final class MultipartResult {
        final String fileName;

        MultipartResult(String fileName) {
            this.fileName = fileName;
        }
    }

    private static int indexOf(byte[] data, int length, byte[] pattern) {
        if (pattern.length == 0 || length < pattern.length) {
            return -1;
        }
        for (int i = 0; i <= length - pattern.length; i++) {
            boolean ok = true;
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        return indexOf(data, data.length, pattern);
    }

    private static int findCRLFCRLF(byte[] buf, int from) {
        for (int i = from; i + 3 < buf.length; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static String extractBoundary(String contentType) {
        if (contentType == null) {
            return null;
        }
        String[] parts = contentType.split(";");
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.regionMatches(true, 0, "boundary=", 0, 9)) {
                String b = p.substring(9).trim();
                if (b.length() >= 2 && b.charAt(0) == '"' && b.charAt(b.length() - 1) == '"') {
                    b = b.substring(1, b.length() - 1);
                }
                return b.length() > 0 ? b : null;
            }
        }
        return null;
    }

    private static String extractPartFileName(String partHeaders) {
        String[] lines = partHeaders.split("\r\n");
        for (String line : lines) {
            if (!line.regionMatches(true, 0, "Content-Disposition:", 0, 20)) {
                continue;
            }
            String[] tokens = line.substring(20).split(";");
            for (int i = 1; i < tokens.length; i++) {
                String t = tokens[i].trim();
                if (t.regionMatches(true, 0, "filename=", 0, 9)) {
                    String name = t.substring(9).trim();
                    if (name.length() >= 2 && name.charAt(0) == '"' && name.charAt(name.length() - 1) == '"') {
                        name = name.substring(1, name.length() - 1);
                    }
                    return name;
                }
            }
        }
        return null;
    }

    /** POST /delete：只删文件/空目录，不递归；需 CSRF。 */
    private void handleDelete(InputStream in, OutputStream out, Map<String, String> params,
                              Map<String, String> headers, String clientIp) {
        if (!checkCsrf(headers)) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        drainBody(in, headers, clientIp);
        File file = resolveFile(param(params, "path"));
        if (file == null) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        // 修1：根目录禁止删除 —— 空 path、"."、".." 解析到 canonical root 一律 403。
        try {
            if (isInsideRoot(file.getCanonicalPath())
                    && new File(rootCanonical).getCanonicalPath().equals(file.getCanonicalPath())) {
                writeResponse(out, 403, "Forbidden", null, text("Cannot delete root directory"),
                        "text/plain; charset=utf-8");
                return;
            }
        } catch (IOException e) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        if (!file.exists()) {
            writeResponse(out, 404, "Not Found", null, text("Not Found"), "text/plain; charset=utf-8");
            return;
        }
        if (file.isDirectory()) {
            // M6：非空目录返回 409，不递归删除。
            String[] kids = file.list();
            if (kids != null && kids.length > 0) {
                writeResponse(out, 409, "Conflict", null, text("Directory not empty"), "text/plain; charset=utf-8");
                return;
            }
        }
        boolean deleted;
        synchronized (lifecycleLock) { deleted = mayCommit() && file.delete(); }
        if (!deleted) {
            writeResponse(out, 503, "Service Unavailable", null, text("Delete not committed"),
                    "text/plain; charset=utf-8");
            return;
        }
        writeResponse(out, 200, "OK", null, text("Deleted"), "text/plain; charset=utf-8");
    }

    /** POST /rename：目标存在拒绝；CSRF 校验。 */
    private void handleRename(InputStream in, OutputStream out, Map<String, String> params,
                              Map<String, String> headers, String clientIp) {
        if (!checkCsrf(headers)) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        drainBody(in, headers, clientIp);
        File from = resolveFile(param(params, "from"));

        // 修1：源为根目录时禁止重命名（空 path / "." / ".." 解析到 root 一律 403）。
        try {
            if (from != null && isInsideRoot(from.getCanonicalPath())
                    && new File(rootCanonical).getCanonicalPath().equals(from.getCanonicalPath())) {
                writeResponse(out, 403, "Forbidden", null, text("Cannot rename root directory"),
                        "text/plain; charset=utf-8");
                return;
            }
        } catch (IOException e) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        String toRaw = param(params, "to");
        if (from == null || toRaw == null) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        String safeName = sanitizeFileName(toRaw);
        if (safeName == null) {
            writeResponse(out, 400, "Bad Request", null, text("Invalid target name"), "text/plain; charset=utf-8");
            return;
        }
        // 修5：目标 = from 的同目录 + 净化后的文件名，canonical 白名单校验确保仍在 root 内。
        File to = new File(from.getParentFile(), safeName);
        try {
            if (!isInsideRoot(to.getCanonicalPath())) {
                writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
                return;
            }
        } catch (IOException e) {
            writeResponse(out, 403, "Forbidden", null, text("Forbidden"), "text/plain; charset=utf-8");
            return;
        }
        if (!from.exists()) {
            writeResponse(out, 404, "Not Found", null, text("Not Found"), "text/plain; charset=utf-8");
            return;
        }
        File parent = to.getParentFile();
        int committed = parent == null || !parent.isDirectory() ? 409 : commitMove(from, to);
        if (committed != 200) {
            writeResponse(out, committed, committed == 409 ? "Conflict" : "Service Unavailable",
                    null, text("Rename not committed"), "text/plain; charset=utf-8");
            return;
        }
        writeResponse(out, 200, "OK", null, text("Renamed"), "text/plain; charset=utf-8");
    }

    /** No network I/O while holding the lifecycle/commit lock. Shares one lock with stop. */
    private int commitMove(File source, File target) {
        synchronized (lifecycleLock) {
            if (!mayCommit()) return 503;
            if (target.exists()) return 409;
            return source.renameTo(target) ? 200 : 503;
        }
    }

    /** M4：非上传 POST 的 body 必须被消费/丢弃，避免影响连接关闭。
     *  修复 Bug2：urlencoded 表单体已由 dispatch 精确按 Content-Length 读完，直接返回，
     *  避免再尝试从已耗尽的流读取而在慢速/异常连接上触发超时等待。 */
    private void drainBody(InputStream in, Map<String, String> headers, String clientIp) {
        String ct = header(headers, "Content-Type");
        if (ct != null && ct.toLowerCase(Locale.US).startsWith("application/x-www-form-urlencoded")) {
            return;
        }
        try {
            String cl = header(headers, "Content-Length");
            long remaining = cl == null ? 0L : Long.parseLong(cl.trim());
            if (remaining < 0L || remaining > MAX_UPLOAD_BYTES) {
                return;
            }
            byte[] buf = new byte[8192];
            while (remaining > 0L) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) {
                    break;
                }
                remaining -= n;
            }
        } catch (Throwable t) {
            writeLog(clientIp + " drain failed: " + t);
        }
    }

    /**
     * M6：路径校验核心。
     * URLDecoder.decode 一次 → 双重编码兜底再 decode 一次；拒绝 null 字节、绝对路径注入；
     * 拼到 root 后 getCanonicalPath() 必须以 rootCanonical + 分隔符开头或等于 rootCanonical。
     */
    private File resolveFile(String raw) {
        if (raw == null) {
            return null;
        }
        String decoded = raw;
        if (decoded.indexOf('\0') >= 0 || isAbsoluteInjection(decoded)) {
            return null;
        }
        try {
            File candidate = new File(rootDir, decoded);
            String canonical = candidate.getCanonicalPath();
            if (!isInsideRoot(canonical)) {
                return null;
            }
            // M6：symlink 最终目标越界的不跟随。
            if (isSymlink(candidate)) {
                String linkTarget = candidate.getCanonicalPath();
                if (!isInsideRoot(linkTarget)) {
                    return null;
                }
            }
            return candidate;
        } catch (Throwable t) {
            return null;
        }
    }

    /** M6：目录路径解析，结果必须是 root 内目录且不是越界 symlink。 */
    private File resolveDirectory(String raw) {
        if (raw == null || raw.length() == 0) {
            return rootDir;
        }
        File f = resolveFile(raw);
        if (f == null || !f.isDirectory() || !f.canRead()) {
            return null;
        }
        return f;
    }

    /** 非阻塞观察：只标注 canonical 越界的链接；/sdcard fuse 软链仍在 root 内，不误标。 */
    private boolean isOutsideRootQuiet(File file) {
        try {
            return !isInsideRoot(file.getCanonicalPath());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isInsideRoot(String canonical) throws IOException {
        // 非阻塞观察：Android /sdcard 是 fuse 软链导致 root 直接子项 canonical 与 absolute 不一致，
        // 这里以 canonical 是否仍落在 root 内为白名单，显示层据此避免误标"(链接)"。
        String normalizedRoot = new File(rootCanonical).getCanonicalPath();
        return normalizedRoot.equals(canonical) || canonical.startsWith(normalizedRoot + File.separator);
    }

    private static boolean isAbsoluteInjection(String s) {
        if (s.length() == 0) {
            return false;
        }
        if (s.charAt(0) == '/' || s.charAt(0) == '\\') {
            return true;
        }
        if (s.length() >= 2 && s.charAt(1) == ':') {
            return true; // C:\ 风格或 X: 盘符注入。
        }
        if (s.indexOf(":\\") >= 0) {
            return true;
        }
        return false;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    /** M6：文件名净化 —— 去 / 和 \、去 ..、取 basename、长度>200 截断、净化后为空拒绝。 */
    private static String sanitizeFileName(String name) {
        if (name == null) {
            return null;
        }
        String s = name;
        if (s == null || s.indexOf('\0') >= 0) {
            return null;
        }
        for (int pass = 0; pass < 2; pass++) {
            s = s.replace("/", "").replace("\\", "").replace("..", "");
            int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
            if (slash >= 0) {
                s = s.substring(slash + 1);
            }
        }
        s = s.replace("..", "").trim();
        if (s.length() == 0 || ".".equals(s) || "..".equals(s)) {
            return null;
        }
        if (s.length() > 200) {
            s = s.substring(0, 200);
        }
        return s;
    }

    /** M6：symlink 判断不依赖高版本 NIO —— canonical 与 absolute 不一致即视为链接/跳转。 */
    private static boolean isSymlink(File file) {
        try {
            return !file.getCanonicalPath().equals(file.getAbsolutePath());
        } catch (Throwable t) {
            return false;
        }
    }

    private String relativePath(File file) {
        try {
            String canonical = file.getCanonicalPath();
            String rel = canonical.substring(new File(rootCanonical).getCanonicalPath().length());
            while (rel.startsWith("/") || rel.startsWith("\\")) {
                rel = rel.substring(1);
            }
            return rel;
        } catch (IOException e) {
            return file.getName();
        }
    }

    // ===== HTTP 基础读写 =====

    private static final class RequestLine {
        final String method;
        final String target;

        RequestLine(String method, String target) {
            this.method = method;
            this.target = target;
        }
    }

    private RequestLine readRequestLine(InputStream in) throws IOException {
        byte[] line = readLineBytes(in, MAX_HEADER_BYTES);
        if (line == null) {
            return null;
        }
        String s = new String(line, UTF8).trim();
        String[] parts = s.split(" ");
        if (parts.length < 2) {
            return null;
        }
        return new RequestLine(parts[0].toUpperCase(Locale.US), parts[1]);
    }

    /** M4：请求头读取上限 16KB，超限返回 null（调用方直接关闭连接）。 */
    private Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        final InputStream source = in;
        InputStream bounded = new InputStream() {
            int count;
            @Override public int read() throws IOException {
                if (count >= MAX_HEADER_BYTES) throw new IOException("headers too large");
                int value = source.read(); if (value >= 0) count++; return value;
            }
        };
        int total = 0;
        while (true) {
            byte[] line = readLineBytes(bounded, MAX_HEADER_BYTES);
            if (line == null) {
                return null;
            }
            total += line.length + 2;
            if (total > MAX_HEADER_BYTES) {
                return null;
            }
            if (line.length == 0) {
                break;
            }
            int colon = indexOfByte(line, (byte) ':');
            if (colon > 0) {
                String key = new String(line, 0, colon, UTF8).trim();
                String value = new String(line, colon + 1, line.length - colon - 1, UTF8).trim();
                headers.put(lower(key), value);
            }
        }
        return headers;
    }

    private static byte[] readLineBytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int c;
        int wireBytes = 0;
        while ((c = in.read()) >= 0) {
            if (++wireBytes > limit) return null;
            if (c == '\n') {
                break;
            }
            if (c == '\r') {
                continue;
            }
            buf.write(c);
            if (buf.size() > limit) {
                return null;
            }
        }
        if (c < 0 && buf.size() == 0) {
            return null;
        }
        return buf.toByteArray();
    }

    private static int indexOfByte(byte[] data, byte value) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static String header(Map<String, String> headers, String name) {
        return headers == null ? null : headers.get(lower(name));
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.US);
    }

    /** 修复 Bug2：按 Content-Length 精确读取表单体（上限 16KB），按 key=value&... 解析。 */
    private Map<String, String> parseFormBody(InputStream in, Map<String, String> headers, String clientIp) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        long declared;
        try {
            String cl = header(headers, "Content-Length");
            declared = cl == null ? 0L : Long.parseLong(cl.trim());
        } catch (NumberFormatException e) {
            writeLog(clientIp + " invalid Content-Length for form body");
            return result;
        }
        if (declared <= 0L || declared > MAX_FORM_BODY_BYTES) {
            return result; // 超限直接不解析，保持空 params（handler 返回 403），避免 DoS。
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream((int) declared);
        byte[] chunk = new byte[1024];
        long remaining = declared;
        while (remaining > 0L) {
            int n;
            try {
                n = in.read(chunk, 0, (int) Math.min(chunk.length, remaining));
            } catch (IOException e) {
                writeLog(clientIp + " form body read failed: " + e);
                break;
            }
            if (n < 0) {
                break;
            }
            buf.write(chunk, 0, n);
            remaining -= n;
        }
        return parseQuery(new String(buf.toByteArray(), UTF8));
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        if (query == null || query.length() == 0) {
            return result;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            result.put(decode(key) == null ? key : decode(key), decode(value) == null ? value : decode(value));
        }
        return result;
    }

    private static String param(Map<String, String> params, String name) {
        return params == null ? null : params.get(name);
    }

    /** 所有响应统一 Connection: close。 */
    private void writeResponse(OutputStream out, int status, String reason, Map<String, String> extra,
                               byte[] body, String contentType) {
        Map<String, String> h = extra == null ? new LinkedHashMap<String, String>()
                : new LinkedHashMap<String, String>(extra);
        if (contentType != null && !h.containsKey("Content-Type")) {
            h.put("Content-Type", contentType);
        }
        h.put("Connection", "close");
        try {
            writeHeaders(out, status, reason, h, body == null ? 0 : body.length);
            if (body != null && body.length > 0) {
                out.write(body);
            }
            out.flush();
        } catch (Throwable t) {
            writeLog("response write failed: " + t);
        }
    }

    /** 流式响应头写入；大文件下载用已知剩余长度，不走 byte[] 整体。 */
    private void writeHeaders(OutputStream out, int status, String reason, Map<String, String> extra,
                              long contentLength) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        Map<String, String> h = extra == null ? new LinkedHashMap<String, String>()
                : new LinkedHashMap<String, String>(extra);
        h.put("Connection", "close");
        h.put("Content-Length", Long.toString(contentLength));
        for (Map.Entry<String, String> e : h.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        try {
            out.write(sb.toString().getBytes(UTF8));
            out.flush();
        } catch (Throwable t) {
            writeLog("headers write failed: " + t);
        }
    }

    private static void copyExactly(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buf = new byte[16384];
        long remaining = length;
        while (remaining > 0L) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new IOException("unexpected EOF during download");
            }
            out.write(buf, 0, n);
            remaining -= n;
        }
        out.flush();
    }

    private static byte[] text(String s) {
        return s.getBytes(UTF8);
    }

    /** M3：HTML 转义 & < > " '。 */
    private static String html(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                case '\'':
                    sb.append("&#39;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String jsString(String s) {
        if (s == null) {
            return "''";
        }
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '\'') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.append('\'').toString();
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Throwable t) {
            return "";
        }
    }

    private void writeLog(String line) {
        try {
            // M2：日志只记录方法/路径/IP，绝不记录 Authorization 头或 PIN。
            log.log(line);
        } catch (Throwable ignored) {
        }
    }

    private static String safeIp(String ip) {
        if (ip == null) {
            return "<unknown>";
        }
        return ip.replace('\r', ' ').replace('\n', ' ');
    }

    private static String safeHeader(String value) {
        if (value == null) {
            return "-";
        }
        String s = value.replace('\r', ' ').replace('\n', ' ');
        return s.length() > 128 ? s.substring(0, 128) : s;
    }

    private static String safePath(String target) {
        if (target == null) {
            return "-";
        }
        String s = target.replace('\r', ' ').replace('\n', ' ');
        return s.length() > 256 ? s.substring(0, 256) : s;
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}
