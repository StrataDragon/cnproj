import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;

/**
 * TCP Connect Port Scanner using Java Standard Library Sockets.
 * Course: Computer Networks (VTU 24CSE153)
 */
public class PortScanner {

    public enum PortState {
        OPEN, CLOSED, FILTERED
    }

    private static final int DEFAULT_TIMEOUT_MS = 500;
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

    private static InetAddress resolveIPv4(String host) throws UnknownHostException {
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (addr instanceof Inet4Address) {
                return addr;
            }
        }
        throw new UnknownHostException("No IPv4 address found");
    }

    private static void printUsage() {
        System.err.println("Usage: java PortScanner <host> <start_port> <end_port> [timeout_ms]");
        System.err.println("  host        Target hostname or IPv4 address");
        System.err.println("  start_port  Starting port (1-65535)");
        System.err.println("  end_port    Ending port (1-65535, >= start_port)");
        System.err.println("  timeout_ms  Connect timeout in ms (default: " + DEFAULT_TIMEOUT_MS + ")");
    }

    public static void main(String[] args) {
        if (args.length < 3 || args.length > 4) {
            printUsage();
            System.exit(1);
        }

        String host = args[0];
        int startPort;
        int endPort;
        int timeoutMs = DEFAULT_TIMEOUT_MS;

        try {
            startPort = Integer.parseInt(args[1]);
            endPort = Integer.parseInt(args[2]);
            if (args.length == 4) {
                timeoutMs = Integer.parseInt(args[3]);
            }
        } catch (NumberFormatException e) {
            System.err.println("Error: Port numbers and timeout must be valid integers.");
            System.exit(1);
            return;
        }

        if (startPort < 1 || endPort > 65535 || startPort > endPort) {
            System.err.println("Error: Invalid port range (" + startPort + "-" + endPort
                    + "). Must satisfy 1 <= start_port <= end_port <= 65535.");
            System.exit(1);
        }
        if (timeoutMs <= 0) {
            System.err.println("Error: Timeout must be a positive integer.");
            System.exit(1);
        }

        InetAddress target;
        try {
            target = resolveIPv4(host);
        } catch (UnknownHostException e) {
            String reason = (e.getMessage() != null && !e.getMessage().isEmpty())
                    ? e.getMessage() : "Unknown host";
            System.err.println("Cannot resolve " + host + ": " + reason);
            System.exit(1);
            return;
        }

        System.out.printf(Locale.US, "Scanning %s (%s) ports %d-%d, timeout %d ms%n",
                host, target.getHostAddress(), startPort, endPort, timeoutMs);
        System.out.println("PORT     STATE      SERVICE");
        System.out.println(SEPARATOR);

        int openCount = 0;
        int closedCount = 0;
        int filteredCount = 0;
        long startNs = System.nanoTime();

        for (int port = startPort; port <= endPort; port++) {
            PortState state = scanPort(target, port, timeoutMs);
            if (state == PortState.OPEN) {
                openCount++;
                String service = SERVICES.getOrDefault(port, "unknown");
                System.out.printf(Locale.US, "%-9d%-11s%s%n", port, "open", service);
            } else if (state == PortState.CLOSED) {
                closedCount++;
            } else {
                filteredCount++;
            }
        }

        double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
        int total = endPort - startPort + 1;
        System.out.println(SEPARATOR);
        System.out.printf(Locale.US,
                "Scanned %d ports in %.2f s: %d open, %d closed, %d filtered%n",
                total, elapsedSec, openCount, closedCount, filteredCount);
    }
}
