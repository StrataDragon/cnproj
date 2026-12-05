import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * TCP Connect Port Scanner using Java Standard Library Sockets.
 * Supports CLI mode (--banner, --threads N), local HTTP/SSE GUI (--gui),
 * and an interactive loopback Socket Lab for teaching client-server sockets.
 */
public class PortScanner {

    public enum PortState {
        OPEN, CLOSED, FILTERED
    }

    public interface ScanListener {
        void onStart(String host, String ip, int start, int end, int timeout);
        void onStep(int port, String step);
        void onResult(int port, PortState state, String service, long micros, String banner);
        void onDone(int open, int closed, int filtered, double seconds);
    }

    private static final int DEFAULT_TIMEOUT_MS = 500;
    private static final int DEFAULT_GUI_PORT = 7070;
    private static final int MAX_DELAY_MS = 500;
    private static final int MAX_THREADS = 64;
    private static final int BANNER_TIMEOUT_MS = 300;
    private static final int BANNER_MAX_CHARS = 80;
    private static final String SEPARATOR = "-----------------------------------";
    private static final String BANNER_SEPARATOR = "--------------------------------------------------";

    private static final Map<Integer, String> SERVICES = Map.ofEntries(
            Map.entry(21, "ftp"),
            Map.entry(22, "ssh"),
            Map.entry(23, "telnet"),
            Map.entry(25, "smtp"),
            Map.entry(53, "domain"),
            Map.entry(80, "http"),
            Map.entry(110, "pop3"),
            Map.entry(143, "imap"),
            Map.entry(443, "https"),
            Map.entry(3306, "mysql"),
            Map.entry(5432, "postgresql"),
            Map.entry(8080, "http-alt")
    );

    private static final class ScanRequest {
        final String host;
        final int startPort;
        final int endPort;
        final int timeoutMs;
        final int delayMs;
        final boolean grabBanner;
        final int threads;

        ScanRequest(String host, int startPort, int endPort, int timeoutMs,
                int delayMs, boolean grabBanner, int threads) {
            this.host = host;
            this.startPort = startPort;
            this.endPort = endPort;
            this.timeoutMs = timeoutMs;
            this.delayMs = delayMs;
            this.grabBanner = grabBanner;
            this.threads = threads;
        }
    }

    private static final class ProbeOutcome {
        final PortState state;
        final long micros;
        final String banner;

        ProbeOutcome(PortState state, long micros, String banner) {
            this.state = state;
            this.micros = micros;
            this.banner = banner;
        }
    }

    private static final class ValidationException extends Exception {
        private static final long serialVersionUID = 1L;

        ValidationException(String message) {
            super(message);
        }
    }

    /**
     * Probes a single TCP port on the target IPv4 address with the given timeout.
     */
    static PortState scanPort(InetAddress target, int port, int timeoutMs) {
        return probePort(target, port, timeoutMs, false).state;
    }

    private static ProbeOutcome probePort(
            InetAddress target, int port, int timeoutMs, boolean grabBanner) {
        long startNs = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target, port), timeoutMs);
            String banner = "-";
            if (grabBanner) {
                banner = readBanner(socket);
            }
            long micros = Math.max(1L, (System.nanoTime() - startNs) / 1000L);
            return new ProbeOutcome(PortState.OPEN, micros, banner);
        } catch (SocketTimeoutException e) {
            long micros = Math.max(1L, (System.nanoTime() - startNs) / 1000L);
            return new ProbeOutcome(PortState.FILTERED, micros, "-");
        } catch (ConnectException e) {
            long micros = Math.max(1L, (System.nanoTime() - startNs) / 1000L);
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("refused")) {
                return new ProbeOutcome(PortState.CLOSED, micros, "-");
            }
            return new ProbeOutcome(PortState.FILTERED, micros, "-");
        } catch (IOException e) {
            long micros = Math.max(1L, (System.nanoTime() - startNs) / 1000L);
            return new ProbeOutcome(PortState.FILTERED, micros, "-");
        }
    }

    private static String readBanner(Socket socket) {
        try {
            socket.setSoTimeout(BANNER_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) {
                return "-";
            }
            while (n > 0 && (buf[n - 1] == '\r' || buf[n - 1] == '\n')) {
                n--;
            }
            if (n == 0) {
                return "-";
            }
            int len = Math.min(n, BANNER_MAX_CHARS);
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                int b = buf[i] & 0xFF;
                sb.append((b >= 0x20 && b <= 0x7E) ? (char) b : '.');
            }
            String out = sb.toString().trim();
            return out.isEmpty() ? "-" : out;
        } catch (IOException e) {
            return "-";
        }
    }

    static InetAddress resolveIPv4(String host) throws UnknownHostException {
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (addr instanceof Inet4Address) {
                return addr;
            }
        }
        throw new UnknownHostException("No IPv4 address found");
    }

    private static ScanRequest validateInputs(
            String host, String startStr, String endStr, String timeoutStr,
            String delayStr, boolean grabBanner, String threadsStr)
            throws ValidationException {
        if (host == null || host.isBlank()) {
            throw new ValidationException("Error: Host cannot be empty.");
        }
        int startPort;
        int endPort;
        int timeoutMs = DEFAULT_TIMEOUT_MS;
        int delayMs = 0;
        int threads = 1;

        try {
            startPort = Integer.parseInt(startStr.trim());
            endPort = Integer.parseInt(endStr.trim());
            if (timeoutStr != null && !timeoutStr.isBlank()) {
                timeoutMs = Integer.parseInt(timeoutStr.trim());
            }
            if (delayStr != null && !delayStr.isBlank()) {
                delayMs = Integer.parseInt(delayStr.trim());
            }
            if (threadsStr != null && !threadsStr.isBlank()) {
                threads = Integer.parseInt(threadsStr.trim());
            }
        } catch (NumberFormatException e) {
            throw new ValidationException(
                    "Error: Port numbers, timeout, delay, and threads must be valid integers.");
        }

        if (startPort < 1 || endPort > 65535 || startPort > endPort) {
            throw new ValidationException("Error: Invalid port range (" + startPort + "-" + endPort
                    + "). Must satisfy 1 <= start_port <= end_port <= 65535.");
        }
        if (timeoutMs <= 0) {
            throw new ValidationException("Error: Timeout must be a positive integer.");
        }
        if (delayMs < 0 || delayMs > MAX_DELAY_MS) {
            throw new ValidationException(
                    "Error: Delay must be between 0 and " + MAX_DELAY_MS + " ms.");
        }
        if (threads < 1 || threads > MAX_THREADS) {
            throw new ValidationException(
                    "Error: Threads must be between 1 and " + MAX_THREADS + ".");
        }
        return new ScanRequest(host.trim(), startPort, endPort, timeoutMs, delayMs, grabBanner, threads);
    }

    /**
     * Executes the port scan (sequentially or with an ExecutorService) and reports
     * results in ascending port order to the ScanListener.
     */
    static boolean scan(String host, InetAddress target, int startPort, int endPort,
            int timeoutMs, int delayMs, boolean grabBanner, int threads,
            ScanListener listener, AtomicBoolean cancelled) {
        listener.onStart(host, target.getHostAddress(), startPort, endPort, timeoutMs);

        long scanStartNs = System.nanoTime();
        if (threads <= 1) {
            int openCount = 0;
            int closedCount = 0;
            int filteredCount = 0;
            for (int port = startPort; port <= endPort; port++) {
                if (cancelled != null && cancelled.get()) {
                    return false;
                }
                if (delayMs > 0) {
                    listener.onStep(port, "socket()");
                    listener.onStep(port, "set non-blocking");
                    listener.onStep(port, "connect()");
                } else {
                    listener.onStep(port, "connect()");
                }

                ProbeOutcome outcome = probePort(target, port, timeoutMs, grabBanner);
                if (cancelled != null && cancelled.get()) {
                    return false;
                }
                if (delayMs > 0) {
                    listener.onStep(port, "poll/timeout");
                    listener.onStep(port, "classify");
                }

                String service = SERVICES.getOrDefault(port, "unknown");
                if (outcome.state == PortState.OPEN) {
                    openCount++;
                } else if (outcome.state == PortState.CLOSED) {
                    closedCount++;
                } else {
                    filteredCount++;
                }
                listener.onResult(port, outcome.state, service, outcome.micros, outcome.banner);

                if (delayMs > 0) {
                    listener.onStep(port, "close");
                    listener.onStep(port, "next port");
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            double elapsedSec = (System.nanoTime() - scanStartNs) / 1_000_000_000.0;
            listener.onDone(openCount, closedCount, filteredCount, elapsedSec);
            return true;
        }

        // Parallel scan mode with ordered result emission
        int total = endPort - startPort + 1;
        ProbeOutcome[] ordered = new ProbeOutcome[total];
        AtomicInteger nextToEmit = new AtomicInteger(0);
        AtomicInteger openCount = new AtomicInteger(0);
        AtomicInteger closedCount = new AtomicInteger(0);
        AtomicInteger filteredCount = new AtomicInteger(0);
        Object emitLock = new Object();

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(threads, total));
        List<Future<?>> futures = new ArrayList<>(total);
        try {
            for (int idx = 0; idx < total; idx++) {
                final int port = startPort + idx;
                final int slot = idx;
                futures.add(pool.submit(() -> {
                    if (cancelled != null && cancelled.get()) {
                        return;
                    }
                    ProbeOutcome outcome = probePort(target, port, timeoutMs, grabBanner);
                    if (outcome.state == PortState.OPEN) {
                        openCount.incrementAndGet();
                    } else if (outcome.state == PortState.CLOSED) {
                        closedCount.incrementAndGet();
                    } else {
                        filteredCount.incrementAndGet();
                    }
                    synchronized (emitLock) {
                        ordered[slot] = outcome;
                        while (nextToEmit.get() < total) {
                            int cur = nextToEmit.get();
                            ProbeOutcome ready = ordered[cur];
                            if (ready == null) {
                                break;
                            }
                            if (cancelled != null && cancelled.get()) {
                                return;
                            }
                            int p = startPort + cur;
                            listener.onStep(p, "connect()");
                            listener.onResult(p, ready.state,
                                    SERVICES.getOrDefault(p, "unknown"),
                                    ready.micros, ready.banner);
                            ordered[cur] = null;
                            nextToEmit.incrementAndGet();
                        }
                    }
                }));
            }

            for (Future<?> f : futures) {
                if (cancelled != null && cancelled.get()) {
                    pool.shutdownNow();
                    return false;
                }
                try {
                    f.get();
                } catch (Exception e) {
                    if (cancelled != null && cancelled.get()) {
                        pool.shutdownNow();
                        return false;
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }

        if (cancelled != null && cancelled.get()) {
            return false;
        }
        double elapsedSec = (System.nanoTime() - scanStartNs) / 1_000_000_000.0;
        listener.onDone(openCount.get(), closedCount.get(), filteredCount.get(), elapsedSec);
        return true;
    }

    private static final class CliScanListener implements ScanListener {
        private final boolean showBanner;
        private int totalPorts;

        CliScanListener(boolean showBanner) {
            this.showBanner = showBanner;
        }

        @Override
        public void onStart(String host, String ip, int start, int end, int timeout) {
            this.totalPorts = end - start + 1;
            System.out.printf(Locale.US, "Scanning %s (%s) ports %d-%d, timeout %d ms%n",
                    host, ip, start, end, timeout);
            if (showBanner) {
                System.out.println("PORT     STATE      SERVICE    BANNER");
                System.out.println(BANNER_SEPARATOR);
            } else {
                System.out.println("PORT     STATE      SERVICE");
                System.out.println(SEPARATOR);
            }
        }

        @Override
        public void onStep(int port, String step) {
        }

        @Override
        public void onResult(int port, PortState state, String service, long micros, String banner) {
            if (state == PortState.OPEN) {
                if (showBanner) {
                    System.out.printf(Locale.US, "%-9d%-11s%-11s%s%n", port, "open", service, banner);
                } else {
                    System.out.printf(Locale.US, "%-9d%-11s%s%n", port, "open", service);
                }
            }
        }

        @Override
        public void onDone(int open, int closed, int filtered, double seconds) {
            System.out.println(showBanner ? BANNER_SEPARATOR : SEPARATOR);
            System.out.printf(Locale.US,
                    "Scanned %d ports in %.2f s: %d open, %d closed, %d filtered%n",
                    totalPorts, seconds, open, closed, filtered);
        }
    }

    // --- GUI HTTP + SSE Server & Socket Lab ---

    private static final AtomicBoolean SCAN_RUNNING = new AtomicBoolean(false);
    private static final AtomicReference<AtomicBoolean> ACTIVE_CANCEL = new AtomicReference<>();

    private static void startGuiServer(int guiPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        HttpServer server = HttpServer.create(new InetSocketAddress(loopback, guiPort), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/", PortScanner::handleIndex);
        server.createContext("/scan", PortScanner::handleScan);
        server.createContext("/stop", PortScanner::handleStop);
        server.createContext("/lab/server/start", PortScanner::handleLabServerStart);
        server.createContext("/lab/server/stop", PortScanner::handleLabServerStop);
        server.createContext("/lab/client/connect", PortScanner::handleLabClientConnect);
        server.createContext("/lab/client/send", PortScanner::handleLabClientSend);
        server.createContext("/lab/client/close", PortScanner::handleLabClientClose);
        server.createContext("/lab/events", PortScanner::handleLabEvents);

        server.start();
        System.out.printf(Locale.US,
                "PortScanner GUI listening on http://127.0.0.1:%d (loopback only)%n", guiPort);
        System.out.flush();
    }

    private static void handleIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            sendPlain(exchange, 404, "Not Found");
            return;
        }
        Path htmlPath = Paths.get("gui", "index.html");
        if (!Files.isRegularFile(htmlPath)) {
            sendPlain(exchange, 404, "gui/index.html not found");
            return;
        }
        byte[] bytes = Files.readAllBytes(htmlPath);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/html; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void handleStop(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        AtomicBoolean cancel = ACTIVE_CANCEL.get();
        if (cancel != null) {
            cancel.set(true);
        }
        long deadline = System.currentTimeMillis() + 1500L;
        while (SCAN_RUNNING.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        sendJson(exchange, 200, "{\"stopped\":true}");
    }

    private static void handleScan(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }

        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);

        try (OutputStream os = exchange.getResponseBody()) {
            Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
            String bannerParam = params.get("banner");
            boolean grabBanner = "1".equals(bannerParam) || "true".equalsIgnoreCase(bannerParam);

            ScanRequest req;
            try {
                req = validateInputs(
                        params.get("host"),
                        params.get("start"),
                        params.get("end"),
                        params.get("timeout"),
                        params.get("delay"),
                        grabBanner,
                        params.get("threads"));
            } catch (ValidationException e) {
                sendSse(os, "error", "{\"message\":" + jsonStr(e.getMessage()) + "}");
                return;
            }

            InetAddress target;
            try {
                target = resolveIPv4(req.host);
            } catch (UnknownHostException e) {
                String reason = (e.getMessage() != null && !e.getMessage().isEmpty())
                        ? e.getMessage() : "Unknown host";
                sendSse(os, "error", "{\"message\":"
                        + jsonStr("Cannot resolve " + req.host + ": " + reason) + "}");
                return;
            }

            if (!target.isLoopbackAddress()) {
                sendSse(os, "error", "{\"message\":\"GUI mode only scans loopback\"}");
                return;
            }

            if (!SCAN_RUNNING.compareAndSet(false, true)) {
                sendSse(os, "error",
                        "{\"message\":\"A scan is already running. Stop it first.\"}");
                return;
            }

            AtomicBoolean cancelled = new AtomicBoolean(false);
            ACTIVE_CANCEL.set(cancelled);
            try {
                SseScanListener listener = new SseScanListener(os, cancelled, req.delayMs);
                boolean completed = scan(req.host, target, req.startPort, req.endPort,
                        req.timeoutMs, req.delayMs, req.grabBanner, req.threads,
                        listener, cancelled);
                if (!completed && !listener.writeFailed) {
                    sendSse(os, "cancelled", "{\"message\":\"Scan stopped\"}");
                }
            } finally {
                ACTIVE_CANCEL.compareAndSet(cancelled, null);
                SCAN_RUNNING.set(false);
            }
        } catch (IOException ignored) {
        }
    }

    private static final class SseScanListener implements ScanListener {
        private static final long BATCH_INTERVAL_NS = 50_000_000L;
        private static final int MAX_BATCH_SIZE = 256;

        private final OutputStream os;
        private final AtomicBoolean cancelled;
        private final int delayMs;
        private final List<String> batch = new ArrayList<>();
        private long lastFlushNs = System.nanoTime();
        private long lastStepNs = 0L;
        volatile boolean writeFailed = false;

        SseScanListener(OutputStream os, AtomicBoolean cancelled, int delayMs) {
            this.os = os;
            this.cancelled = cancelled;
            this.delayMs = delayMs;
        }

        private void emit(String event, String json) {
            if (writeFailed) {
                return;
            }
            try {
                sendSse(os, event, json);
            } catch (IOException e) {
                writeFailed = true;
                cancelled.set(true);
            }
        }

        private void flushBatch(boolean force) {
            if (batch.isEmpty() || writeFailed) {
                return;
            }
            long now = System.nanoTime();
            if (!force && delayMs == 0
                    && (now - lastFlushNs) < BATCH_INTERVAL_NS
                    && batch.size() < MAX_BATCH_SIZE) {
                return;
            }
            String joined = "{\"results\":[" + String.join(",", batch) + "]}";
            batch.clear();
            lastFlushNs = now;
            emit("result", joined);
        }

        @Override
        public void onStart(String host, String ip, int start, int end, int timeout) {
            String json = String.format(Locale.US,
                    "{\"host\":%s,\"ip\":%s,\"start\":%d,\"end\":%d,\"timeout\":%d}",
                    jsonStr(host), jsonStr(ip), start, end, timeout);
            emit("start", json);
        }

        @Override
        public void onStep(int port, String step) {
            long now = System.nanoTime();
            if (delayMs == 0 && (now - lastStepNs) < BATCH_INTERVAL_NS) {
                return;
            }
            lastStepNs = now;
            String json = String.format(Locale.US,
                    "{\"port\":%d,\"step\":%s}", port, jsonStr(step));
            emit("step", json);
        }

        @Override
        public void onResult(int port, PortState state, String service, long micros, String banner) {
            String item = String.format(Locale.US,
                    "{\"port\":%d,\"state\":%s,\"service\":%s,\"micros\":%d,\"banner\":%s}",
                    port, jsonStr(state.name().toLowerCase(Locale.ROOT)),
                    jsonStr(service), micros, jsonStr(banner));
            batch.add(item);
            flushBatch(delayMs > 0);
        }

        @Override
        public void onDone(int open, int closed, int filtered, double seconds) {
            flushBatch(true);
            String json = String.format(Locale.US,
                    "{\"open\":%d,\"closed\":%d,\"filtered\":%d,\"seconds\":%.2f}",
                    open, closed, filtered, seconds);
            emit("done", json);
        }
    }

    // --- Socket Lab Backend ---

    private static final int DEFAULT_LAB_PORT = 9191;
    private static final List<OutputStream> LAB_SSE_CLIENTS = new CopyOnWriteArrayList<>();
    private static final AtomicReference<ServerSocket> LAB_SERVER = new AtomicReference<>();
    private static final List<Socket> LAB_SERVER_CONNS = new CopyOnWriteArrayList<>();
    private static final Map<String, Socket> LAB_CLIENTS = new ConcurrentHashMap<>();
    private static final AtomicInteger LAB_CLIENT_SEQ = new AtomicInteger(0);
    private static final AtomicInteger LAB_SERVER_CONN_SEQ = new AtomicInteger(0);

    private static void emitLabEvent(String actor, String type, String clientId, String detail) {
        String json = String.format(Locale.US,
                "{\"actor\":%s,\"type\":%s,\"clientId\":%s,\"detail\":%s,\"ts\":%d}",
                jsonStr(actor), jsonStr(type), jsonStr(clientId),
                jsonStr(detail), System.currentTimeMillis());
        for (OutputStream os : LAB_SSE_CLIENTS) {
            try {
                synchronized (os) {
                    sendSse(os, "lab", json);
                }
            } catch (IOException e) {
                LAB_SSE_CLIENTS.remove(os);
            }
        }
    }

    private static void handleLabEvents(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);

        OutputStream os = exchange.getResponseBody();
        LAB_SSE_CLIENTS.add(os);
        try {
            synchronized (os) {
                sendSse(os, "ready", "{\"ok\":true}");
            }
            while (LAB_SSE_CLIENTS.contains(os)) {
                Thread.sleep(500);
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            LAB_SSE_CLIENTS.remove(os);
            try {
                os.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void handleLabServerStart(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        int port = DEFAULT_LAB_PORT;
        if (params.containsKey("port") && !params.get("port").isBlank()) {
            try {
                port = Integer.parseInt(params.get("port").trim());
            } catch (NumberFormatException e) {
                sendJson(exchange, 400, "{\"error\":\"Invalid port number\"}");
                return;
            }
        }
        if (port < 1024 || port > 65535) {
            sendJson(exchange, 400, "{\"error\":\"Lab server port must be 1024-65535\"}");
            return;
        }
        if (LAB_SERVER.get() != null) {
            sendJson(exchange, 409, "{\"error\":\"Lab server is already running\"}");
            return;
        }

        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            ServerSocket ss = new ServerSocket();
            emitLabEvent("server", "socket-created", "", "new ServerSocket()");
            ss.bind(new InetSocketAddress(loopback, port), 50);
            emitLabEvent("server", "bound", "", "127.0.0.1:" + port);
            LAB_SERVER.set(ss);
            emitLabEvent("server", "listening", "", "Listening on 127.0.0.1:" + port);

            Thread acceptThread = new Thread(() -> {
                while (!ss.isClosed()) {
                    emitLabEvent("server", "accept-blocking", "", "Waiting in accept()");
                    try {
                        Socket conn = ss.accept();
                        LAB_SERVER_CONNS.add(conn);
                        String connId = "s" + LAB_SERVER_CONN_SEQ.incrementAndGet();
                        int remotePort = conn.getPort();
                        emitLabEvent("server", "accepted", connId,
                                "Accepted " + connId + " from 127.0.0.1:" + remotePort);
                        Thread worker = new Thread(
                                () -> handleLabServerConn(connId, conn), "lab-srv-" + connId);
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException e) {
                        if (ss.isClosed()) {
                            break;
                        }
                    }
                }
            }, "lab-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();

            sendJson(exchange, 200, "{\"started\":true,\"port\":" + port + "}");
        } catch (IOException e) {
            sendJson(exchange, 500, "{\"error\":" + jsonStr(e.getMessage()) + "}");
        }
    }

    private static void handleLabServerConn(String connId, Socket conn) {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                OutputStream out = conn.getOutputStream()) {
            String line;
            while ((line = in.readLine()) != null) {
                emitLabEvent("server", "recv", connId, line);
                String reply = "ECHO: " + line;
                out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                emitLabEvent("server", "send", connId, reply);
            }
        } catch (IOException ignored) {
        } finally {
            LAB_SERVER_CONNS.remove(conn);
            try {
                conn.close();
            } catch (IOException ignored) {
            }
            emitLabEvent("server", "client-closed", connId, connId + " disconnected");
        }
    }

    private static void handleLabServerStop(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        ServerSocket ss = LAB_SERVER.getAndSet(null);
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        for (Socket s : LAB_SERVER_CONNS) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        LAB_SERVER_CONNS.clear();
        emitLabEvent("server", "closed", "", "ServerSocket closed");
        sendJson(exchange, 200, "{\"stopped\":true}");
    }

    private static void handleLabClientConnect(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        int port = DEFAULT_LAB_PORT;
        if (params.containsKey("port") && !params.get("port").isBlank()) {
            try {
                port = Integer.parseInt(params.get("port").trim());
            } catch (NumberFormatException e) {
                sendJson(exchange, 400, "{\"error\":\"Invalid port\"}");
                return;
            }
        }
        if (port < 1 || port > 65535) {
            sendJson(exchange, 400, "{\"error\":\"Port must be 1-65535\"}");
            return;
        }

        String clientId = "c" + LAB_CLIENT_SEQ.incrementAndGet();
        Socket sock = new Socket();
        emitLabEvent("client", "socket-created", clientId, "new Socket()");
        emitLabEvent("client", "connect-start", clientId, "connect(127.0.0.1:" + port + ")");
        try {
            sock.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1000);
            LAB_CLIENTS.put(clientId, sock);
            emitLabEvent("client", "connected", clientId,
                    "Connected 127.0.0.1:" + sock.getLocalPort() + " -> :" + port);

            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        emitLabEvent("client", "recv", clientId, line);
                    }
                } catch (IOException ignored) {
                } finally {
                    if (LAB_CLIENTS.remove(clientId) != null) {
                        try {
                            sock.close();
                        } catch (IOException ignored) {
                        }
                        emitLabEvent("client", "closed", clientId, clientId + " closed");
                    }
                }
            }, "lab-cli-" + clientId);
            reader.setDaemon(true);
            reader.start();

            sendJson(exchange, 200,
                    "{\"clientId\":" + jsonStr(clientId)
                            + ",\"port\":" + port
                            + ",\"localPort\":" + sock.getLocalPort() + "}");
        } catch (IOException e) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
            emitLabEvent("client", "closed", clientId, "Connect failed: " + e.getMessage());
            sendJson(exchange, 502, "{\"error\":" + jsonStr(e.getMessage()) + "}");
        }
    }

    private static void handleLabClientSend(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String clientId = params.get("clientId");
        String msg = params.getOrDefault("msg", "");
        Socket sock = clientId != null ? LAB_CLIENTS.get(clientId) : null;
        if (sock == null || sock.isClosed()) {
            sendJson(exchange, 404, "{\"error\":\"Client not connected\"}");
            return;
        }
        try {
            OutputStream out = sock.getOutputStream();
            out.write((msg + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            emitLabEvent("client", "send", clientId, msg);
            sendJson(exchange, 200, "{\"sent\":true}");
        } catch (IOException e) {
            sendJson(exchange, 500, "{\"error\":" + jsonStr(e.getMessage()) + "}");
        }
    }

    private static void handleLabClientClose(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendPlain(exchange, 405, "Method Not Allowed");
            return;
        }
        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        String clientId = params.get("clientId");
        Socket sock = clientId != null ? LAB_CLIENTS.remove(clientId) : null;
        if (sock == null) {
            sendJson(exchange, 404, "{\"error\":\"Client not found\"}");
            return;
        }
        emitLabEvent("client", "close-start", clientId, "Closing " + clientId);
        try {
            sock.close();
        } catch (IOException ignored) {
        }
        emitLabEvent("client", "closed", clientId, clientId + " closed");
        sendJson(exchange, 200, "{\"closed\":true}");
    }

    // --- Helpers ---

    private static void sendSse(OutputStream os, String event, String data) throws IOException {
        String payload = "event: " + event + "\ndata: " + data + "\n\n";
        os.write(payload.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void sendPlain(HttpExchange exchange, int status, String msg)
            throws IOException {
        byte[] bytes = msg.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static String jsonStr(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static void printUsage() {
        System.err.println("Usage: java PortScanner [--banner] [--threads N] <host> <start_port> <end_port> [timeout_ms]");
        System.err.println("       java PortScanner --gui [gui_port]");
        System.err.println("  host        Target hostname or IPv4 address");
        System.err.println("  start_port  Starting port (1-65535)");
        System.err.println("  end_port    Ending port (1-65535, >= start_port)");
        System.err.println("  timeout_ms  Connect timeout in ms (default: " + DEFAULT_TIMEOUT_MS + ")");
        System.err.println("  --banner    Read up to 300 ms banner on open ports");
        System.err.println("  --threads N Parallel worker threads (1-" + MAX_THREADS + ", default: 1)");
        System.err.println("  gui_port    Loopback HTTP port for --gui (default: " + DEFAULT_GUI_PORT + ")");
    }

    public static void main(String[] args) {
        if (args.length >= 1 && "--gui".equals(args[0])) {
            int guiPort = DEFAULT_GUI_PORT;
            if (args.length > 2) {
                printUsage();
                System.exit(1);
                return;
            }
            if (args.length == 2) {
                try {
                    guiPort = Integer.parseInt(args[1]);
                    if (guiPort < 1 || guiPort > 65535) {
                        System.err.println("Error: GUI port must be between 1 and 65535.");
                        System.exit(1);
                        return;
                    }
                } catch (NumberFormatException e) {
                    System.err.println("Error: GUI port must be a valid integer.");
                    System.exit(1);
                    return;
                }
            }
            try {
                startGuiServer(guiPort);
            } catch (IOException e) {
                System.err.println("Error: Failed to start GUI server: " + e.getMessage());
                System.exit(1);
            }
            return;
        }

        boolean grabBanner = false;
        String threadsStr = "1";
        List<String> pos = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--banner".equals(a)) {
                grabBanner = true;
            } else if ("--threads".equals(a)) {
                if (i + 1 >= args.length) {
                    System.err.println("Error: --threads requires an integer argument.");
                    System.exit(1);
                    return;
                }
                threadsStr = args[++i];
            } else {
                pos.add(a);
            }
        }

        if (pos.size() < 3 || pos.size() > 4) {
            printUsage();
            System.exit(1);
            return;
        }

        ScanRequest req;
        try {
            req = validateInputs(
                    pos.get(0), pos.get(1), pos.get(2),
                    pos.size() == 4 ? pos.get(3) : null, null, grabBanner, threadsStr);
        } catch (ValidationException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }

        InetAddress target;
        try {
            target = resolveIPv4(req.host);
        } catch (UnknownHostException e) {
            String reason = (e.getMessage() != null && !e.getMessage().isEmpty())
                    ? e.getMessage() : "Unknown host";
            System.err.println("Cannot resolve " + req.host + ": " + reason);
            System.exit(1);
            return;
        }

        scan(req.host, target, req.startPort, req.endPort,
                req.timeoutMs, 0, req.grabBanner, req.threads,
                new CliScanListener(req.grabBanner), null);
    }
}
