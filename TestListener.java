import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Loopback-only TCP test listener that opens ServerSockets on the given ports,
 * accepts incoming connections, and immediately closes them until interrupted.
 */
public class TestListener {

    private static void closeAll(List<ServerSocket> sockets) {
        for (ServerSocket ss : sockets) {
            try {
                ss.close();
            } catch (IOException ignored) {
                // Best-effort cleanup on exit
            }
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            System.err.println("Usage: java TestListener <port1> [port2 ...]");
            System.exit(1);
        }

        List<Integer> ports = new ArrayList<>();
        for (String arg : args) {
            try {
                int port = Integer.parseInt(arg);
                if (port < 1 || port > 65535) {
                    System.err.println("Error: Port out of range (1-65535): " + port);
                    System.exit(1);
                }
                ports.add(port);
            } catch (NumberFormatException e) {
                System.err.println("Error: Invalid port number: " + arg);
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
        for (int port : ports) {
            try {
                ServerSocket ss = new ServerSocket(port, 50, loopback);
                serverSockets.add(ss);
            } catch (IOException e) {
                System.err.println("Error: Cannot bind 127.0.0.1:" + port + " - " + e.getMessage());
                closeAll(serverSockets);
                System.exit(1);
            }
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> closeAll(serverSockets)));

        for (ServerSocket ss : serverSockets) {
            Thread worker = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        // Immediately close accepted probe connection
                        ss.accept().close();
                    } catch (IOException e) {
                        if (ss.isClosed()) {
                            break;
                        }
                    }
                }
            }, "listener-" + ss.getLocalPort());
            worker.setDaemon(true);
            worker.start();
        }

        System.out.println("TestListener listening on 127.0.0.1 ports: " + String.join(", ", args));
        System.out.flush();

        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeAll(serverSockets);
        }
    }
}
