import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * TCP Connect Port Scanner using Java Standard Library Sockets.
 * Supports CLI mode and a local loopback-only HTTP/SSE GUI visualiser (--gui).
 * Course: Computer Networks (VTU 24CSE153)
 */
public class PortScanner {

    public enum PortState {
        OPEN, CLOSED, FILTERED
    }

    public interface ScanListener {
        void onStart(String host, String ip, int start, int end, int timeout);
        void onStep(int port, String step);
        void onResult(int port, PortState state, String service, long micros);
        void onDone(int open, int closed, int filtered, double seconds);
    }

    private static final int DEFAULT_TIMEOUT_MS = 500;
    private static final int DEFAULT_GUI_PORT = 7070;
    private static final int MAX_DELAY_MS = 500;
    private static final String SEPARATOR = "-----------------------------------";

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

        ScanRequest(String host, int startPort, int endPort, int timeoutMs, int delayMs) {
            this.host = host;
            this.startPort = startPort;
            this.endPort = endPort;
            this.timeoutMs = timeoutMs;
            this.delayMs = delayMs;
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
     * Uses try-with-resources to guarantee the socket is closed after every probe.
     */
    static PortState scanPort(InetAddress target, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target, port), timeoutMs);
            return PortState.OPEN;
        } catch (SocketTimeoutException e) {
            return PortState.FILTERED;
        } catch (ConnectException e) {
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("refused")) {
                return PortState.CLOSED;
            }
            return PortState.FILTERED;
        } catch (IOException e) {
            return PortState.FILTERED;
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
            String host, String startStr, String endStr, String timeoutStr, String delayStr)
            throws ValidationException {
        if (host == null || host.isBlank()) {
            throw new ValidationException("Error: Host cannot be empty.");
        }
        int startPort;
        int endPort;
        int timeoutMs = DEFAULT_TIMEOUT_MS;
        int delayMs = 0;

        try {
            startPort = Integer.parseInt(startStr.trim());
            endPort = Integer.parseInt(endStr.trim());
            if (timeoutStr != null && !timeoutStr.isBlank()) {
                timeoutMs = Integer.parseInt(timeoutStr.trim());
            }
            if (delayStr != null && !delayStr.isBlank()) {
                delayMs = Integer.parseInt(delayStr.trim());
            }
        } catch (NumberFormatException e) {
            throw new ValidationException(
                    "Error: Port numbers, timeout, and delay must be valid integers.");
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
        return new ScanRequest(host.trim(), startPort, endPort, timeoutMs, delayMs);
    }

    /**
     * Executes the port scan and reports lifecycle events to the given ScanListener.
     * Returns true if completed normally, false if cancelled early.
     */
    static boolean scan(String host, InetAddress target, int startPort, int endPort,
            int timeoutMs, int delayMs, ScanListener listener, AtomicBoolean cancelled) {
        listener.onStart(host, target.getHostAddress(), startPort, endPort, timeoutMs);

        int openCount = 0;
        int closedCount = 0;
        int filteredCount = 0;
        long scanStartNs = System.nanoTime();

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

            long probeStartNs = System.nanoTime();
            PortState state = scanPort(target, port, timeoutMs);
            long micros = Math.max(1L, (System.nanoTime() - probeStartNs) / 1000L);

            if (cancelled != null && cancelled.get()) {
                return false;
            }

            if (delayMs > 0) {
                listener.onStep(port, "poll/timeout");
                listener.onStep(port, "classify");
            }

            String service = SERVICES.getOrDefault(port, "unknown");
            if (state == PortState.OPEN) {
                openCount++;
            } else if (state == PortState.CLOSED) {
                closedCount++;
            } else {
                filteredCount++;
            }
            listener.onResult(port, state, service, micros);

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

    private static final class CliScanListener implements ScanListener {
        private int totalPorts;

        @Override
        public void onStart(String host, String ip, int start, int end, int timeout) {
            this.totalPorts = end - start + 1;
            System.out.printf(Locale.US, "Scanning %s (%s) ports %d-%d, timeout %d ms%n",
                    host, ip, start, end, timeout);
            System.out.println("PORT     STATE      SERVICE");
            System.out.println(SEPARATOR);
        }

        @Override
        public void onStep(int port, String step) {
            // CLI mode does not display per-step trace
        }

        @Override
        public void onResult(int port, PortState state, String service, long micros) {
            if (state == PortState.OPEN) {
                System.out.printf(Locale.US, "%-9d%-11s%s%n", port, "open", service);
            }
        }

        @Override
        public void onDone(int open, int closed, int filtered, double seconds) {
            System.out.println(SEPARATOR);
            System.out.printf(Locale.US,
                    "Scanned %d ports in %.2f s: %d open, %d closed, %d filtered%n",
                    totalPorts, seconds, open, closed, filtered);
        }
    }

    // --- GUI HTTP + SSE Server ---

    private static final AtomicBoolean SCAN_RUNNING = new AtomicBoolean(false);
    private static final AtomicReference<AtomicBoolean> ACTIVE_CANCEL = new AtomicReference<>();

    private static void startGuiServer(int guiPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        HttpServer server = HttpServer.create(new InetSocketAddress(loopback, guiPort), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/", PortScanner::handleIndex);
        server.createContext("/scan", PortScanner::handleScan);
        server.createContext("/stop", PortScanner::handleStop);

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
        // Wait briefly so an immediate follow-up /scan sees SCAN_RUNNING == false
        long deadline = System.currentTimeMillis() + 1500L;
        while (SCAN_RUNNING.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        byte[] body = "{\"stopped\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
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
            ScanRequest req;
            try {
                req = validateInputs(
                        params.get("host"),
                        params.get("start"),
                        params.get("end"),
                        params.get("timeout"),
                        params.get("delay"));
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
                sendSse(os, "error",
                        "{\"message\":\"GUI mode only scans loopback\"}");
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
                        req.timeoutMs, req.delayMs, listener, cancelled);
                if (!completed && !listener.writeFailed) {
                    sendSse(os, "cancelled", "{\"message\":\"Scan stopped\"}");
                }
            } finally {
                ACTIVE_CANCEL.compareAndSet(cancelled, null);
                SCAN_RUNNING.set(false);
            }
        } catch (IOException ignored) {
            // Client closed connection; cancelled flag already stops the scan
        }
    }

    private static final class SseScanListener implements ScanListener {
        private static final long BATCH_INTERVAL_NS = 50_000_000L; // ~50 ms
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
        public void onResult(int port, PortState state, String service, long micros) {
            String item = String.format(Locale.US,
                    "{\"port\":%d,\"state\":%s,\"service\":%s,\"micros\":%d}",
                    port, jsonStr(state.name().toLowerCase(Locale.ROOT)),
                    jsonStr(service), micros);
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
        System.err.println("Usage: java PortScanner <host> <start_port> <end_port> [timeout_ms]");
        System.err.println("       java PortScanner --gui [gui_port]");
        System.err.println("  host        Target hostname or IPv4 address");
        System.err.println("  start_port  Starting port (1-65535)");
        System.err.println("  end_port    Ending port (1-65535, >= start_port)");
        System.err.println("  timeout_ms  Connect timeout in ms (default: " + DEFAULT_TIMEOUT_MS + ")");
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

        if (args.length < 3 || args.length > 4) {
            printUsage();
            System.exit(1);
            return;
        }

        ScanRequest req;
        try {
            req = validateInputs(
                    args[0], args[1], args[2], args.length == 4 ? args[3] : null, null);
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
                req.timeoutMs, 0, new CliScanListener(), null);
    }
}
