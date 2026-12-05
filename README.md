# Network Port Scanner Using Socket Programming (Java)

**Course:** Computer Networks (VTU 24CSE153)  
**Language:** Java (JDK 17+; tested on JDK 22) using only the Java Standard Library (`java.net`, `java.io`, `java.util`)

## Project Structure

- `PortScanner.java` — Single-threaded IPv4 TCP connect port scanner (`PortState` enum, timeout-bounded `Socket.connect()`, service lookup table, `System.nanoTime()` timing).
- `TestListener.java` — Loopback-only (`127.0.0.1`) multi-port `ServerSocket` helper that accepts and immediately closes incoming connections until interrupted (`Ctrl+C`).
- `build.sh` — Compiles both `.java` files with `javac -Xlint:all`.
- `run_tests.sh` — Automated test runner that starts `TestListener`, runs all 6 test cases, saves outputs to `outputs/*.txt`, and prints a pass/fail summary.
- `outputs/` — Captured output files from running `run_tests.sh`.

## Build

```bash
chmod +x build.sh run_tests.sh
./build.sh
```

Or compile directly:

```bash
javac -Xlint:all PortScanner.java TestListener.java
```

## Usage

```bash
java PortScanner <host> <start_port> <end_port> [timeout_ms]
```

- `host`: Target hostname or IPv4 address (resolved via `InetAddress.getAllByName()`, selecting the first `Inet4Address`).
- `start_port` / `end_port`: Port range (`1 <= start_port <= end_port <= 65535`).
- `timeout_ms`: Optional connect timeout in milliseconds (default: `500`).

### Manual Loopback Test

Terminal 1 (start listener on loopback ports):
```bash
java TestListener 21 22 80 443 3306 8080
```
*(Note: On Linux, binding ports `< 1024` requires `sudo` or `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=0`.)*

Terminal 2 (run scanner):
```bash
java PortScanner 127.0.0.1 1 1024 300
```

## Automated Tests

```bash
./run_tests.sh
```

Covers:
1. `java PortScanner 127.0.0.1 1 1024 300` — detects open ports `21`, `22`, `80`, `443`.
2. `java PortScanner 127.0.0.1 3000 9000 300` — detects open ports `3306`, `8080`.
3. `java PortScanner localhost 8000 9100 300` (with listener on `8001`, `9000`) — detects `8001`, `9000`.
4. `java PortScanner` — prints usage message and exits non-zero.
5. `java PortScanner 127.0.0.1 500 100` — rejects invalid port range and exits non-zero.
6. `java PortScanner nosuchhost.invalid 1 10` — prints host resolution error cleanly and exits non-zero.

## Ethical Note

Port scanning should **only** be performed against systems you own or have explicit written authorization to test. Unauthorized scanning of external networks or hosts may violate institutional policies and applicable laws. All tests in this project exclusively target the local loopback interface (`127.0.0.1` / `localhost`).
