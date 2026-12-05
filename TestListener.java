import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Loopback-only TCP test listener supporting:
 * - Optional per-port banners: <port>:<banner>
 * - Optional --stall <port> mode (backlog 1, never accepts, fills queue)
 */
public class TestListener {

    private static void closeAllSockets(List<ServerSocket> servers, List<Socket> clients) {
        for (Socket s : clients) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        for (ServerSocket ss : servers) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            System.err.println("Usage: java TestListener [--stall <port>] <port[:banner]> ...");
            System.exit(1);
        }

        Map<Integer, String> portBanners = new LinkedHashMap<>();
        List<Integer> stallPorts = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--stall".equals(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("Error: --stall requires a port number.");
                    System.exit(1);
                }
                try {
                    int p = Integer.parseInt(args[++i]);
                    if (p < 1 || p > 65535) {
                        System.err.println("Error: Port out of range (1-65535): " + p);
                        System.exit(1);
                    }
                    stallPorts.add(p);
                } catch (NumberFormatException e) {
                    System.err.println("Error: Invalid --stall port: " + args[i]);
                    System.exit(1);
                }
                continue;
            }

            int colon = arg.indexOf(':');
            String portPart = colon >= 0 ? arg.substring(0, colon) : arg;
            String banner = colon >= 0 ? arg.substring(colon + 1) : null;
            try {
                int port = Integer.parseInt(portPart);
                if (port < 1 || port > 65535) {
                    System.err.println("Error: Port out of range (1-65535): " + port);
                    System.exit(1);
                }
                portBanners.put(port, banner);
            } catch (NumberFormatException e) {
                System.err.println("Error: Invalid port number: " + portPart);
                System.exit(1);
            }
        }

        InetAddress loopback;
        try {
            loopback = InetAddress.getByName("127.0.0.1");
        } catch (IOException e) {
            System.err.println("Error: Failed to resolve loopback address: " + e.getMessage());
            System.exit(1);
            return;
        }

        List<ServerSocket> serverSockets = new ArrayList<>();
        List<Socket> stallFillers = new ArrayList<>();

        for (Map.Entry<Integer, String> entry : portBanners.entrySet()) {
            int port = entry.getKey();
            try {
                ServerSocket ss = new ServerSocket(port, 50, loopback);
                serverSockets.add(ss);
                String banner = entry.getValue();
                Thread worker = new Thread(() -> {
                    while (!ss.isClosed()) {
                        try (Socket client = ss.accept()) {
                            if (banner != null && !banner.isEmpty()) {
                                OutputStream out = client.getOutputStream();
                                out.write((banner + "\r\n").getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            }
                        } catch (IOException e) {
                            if (ss.isClosed()) {
                                break;
                            }
                        }
                    }
                }, "listener-" + port);
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                System.err.println("Error: Cannot bind 127.0.0.1:" + port + " - " + e.getMessage());
                closeAllSockets(serverSockets, stallFillers);
                System.exit(1);
            }
        }

        for (int stallPort : stallPorts) {
            try {
                // Backlog 1 and never calling accept() so queue fills and new SYNs drop on Linux
                ServerSocket ss = new ServerSocket(stallPort, 1, loopback);
                serverSockets.add(ss);
                for (int k = 0; k < 8; k++) {
                    Socket filler = new Socket();
                    try {
                        filler.connect(new InetSocketAddress(loopback, stallPort), 150);
                        stallFillers.add(filler);
                    } catch (IOException e) {
                        try {
                            filler.close();
                        } catch (IOException ignored) {
                        }
                        break;
                    }
                }
            } catch (IOException e) {
                System.err.println("Error: Cannot bind stalled 127.0.0.1:" + stallPort + " - " + e.getMessage());
                closeAllSockets(serverSockets, stallFillers);
                System.exit(1);
            }
        }

        Runtime.getRuntime().addShutdownHook(
                new Thread(() -> closeAllSockets(serverSockets, stallFillers)));

        System.out.println("TestListener listening on 127.0.0.1 ports: "
                + portBanners.keySet() + (stallPorts.isEmpty() ? "" : " stall=" + stallPorts));
        System.out.flush();

        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeAllSockets(serverSockets, stallFillers);
        }
    }
}
