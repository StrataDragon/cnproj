# Network Port Scanner Using Socket Programming

A TCP connect port scanner built in pure Java using standard-library sockets, paired with a loopback test listener and a zero-dependency live browser visualiser.

---

## 1. Overview

This project implements a sequential IPv4 TCP port scanner (`PortScanner.java`) and a multi-port loopback test listener (`TestListener.java`). The scanner probes a contiguous port range on a target host, classifies each port as **open**, **closed**, or **filtered** from TCP handshake behaviour, maps common ports to service names, and reports exact timing.

A single `ScanListener` interface decouples scanning logic from presentation so the same engine drives both:
- **CLI mode** — prints a formatted port table and summary to the terminal.
- **GUI mode** (`--gui`) — runs a local `HttpServer` on `127.0.0.1:7070` that streams live Server-Sent Events (SSE) to a single-file browser visualiser (`gui/index.html`).

---

## 2. Problem statement

Network administrators and developers need a transparent way to verify which TCP services are listening on a host and to understand how the OS TCP/IP stack distinguishes between an accepting service, a closed port, and a dropped/filtered packet. Black-box tools hide the underlying socket calls and state transitions. This project exposes every step—host resolution, timeout-bounded `connect()`, exception classification, and socket cleanup—both in the terminal and in a live visualiser.

---

## 3. Objectives

- Demonstrate TCP connect scanning in Java using `Socket` and `InetSocketAddress` with explicit timeouts.
- Resolve hostnames to IPv4 addresses via `InetAddress.getAllByName()` and handle invalid inputs or DNS failures without leaking stack traces.
- Guarantee zero leaked file descriptors using `try-with-resources` on every probe.
- Provide a loopback-only `ServerSocket` test harness (`TestListener`) for repeatable verification.
- Mirror live terminal output, TCP handshake state, flowchart execution, and a port heatmap in an offline browser GUI via Server-Sent Events (SSE).

---

## 4. Technologies

- **Language:** Java (JDK 17 or later; tested on JDK 22.0.2), compiled with `javac -Xlint:all` (zero warnings).
- **Networking & Server:** `java.net` (`Socket`, `ServerSocket`, `InetAddress`, `Inet4Address`, `InetSocketAddress`, `ConnectException`, `SocketTimeoutException`), `com.sun.net.httpserver.HttpServer`.
- **Frontend Visualiser:** Single static file (`gui/index.html`) using inline CSS, vanilla JavaScript, `<canvas>`, inline SVG, and `EventSource`. No external libraries, frameworks, CDN assets, or Python.

---

## 5. System architecture

```mermaid
flowchart LR
    CLI["CLI / Terminal"] --> Core["PortScanner Core\nvalidateInputs() + resolveIPv4()\nscan() + scanPort()"]
    Core --> Listener["ScanListener Interface"]
    Listener --> CliOut["CliScanListener\n(stdout table & summary)"]
    Listener --> SseOut["SseScanListener\n(batched JSON SSE stream)"]
    SseOut -->|"HTTP /scan & /stop\n127.0.0.1:7070"| Browser["gui/index.html\nHeatmap · Handshake · Flow · Terminal"]
    Core <-->|"TCP SYN / SYN-ACK / RST"| Target["Target Host\n(127.0.0.1 / TestListener)"]
```

---

## 6. TCP socket & handshake classification

For each port in `[start_port, end_port]`, `scanPort()` opens a fresh `Socket` inside `try-with-resources` and calls `socket.connect(new InetSocketAddress(target, port), timeoutMs)`. Java's timed `connect()` handles the non-blocking connect and wait internally without requiring an explicit `poll()` call.

| Probe Outcome | TCP Handshake Signal | Classified State | Meaning |
| :--- | :--- | :--- | :--- |
| `connect()` succeeds | `SYN` → `SYN-ACK` → `ACK` | **OPEN** | A service is actively listening on the port |
| `ConnectException` (`"refused"`) | `SYN` → `RST` | **CLOSED** | Host is reachable, but no process is listening |
| `SocketTimeoutException` / other `IOException` | `SYN` → *(no reply within timeout)* | **FILTERED** | Packet dropped by firewall or unreachable |

---

## 7. Project structure

```text
port_scanner_project/
├── PortScanner.java    # Scanner engine, CLI mode, and --gui HTTP/SSE server
├── TestListener.java   # Loopback-only (127.0.0.1) multi-port ServerSocket helper
├── gui/
│   └── index.html      # Offline live visualiser (heatmap, handshake, flow, terminal)
├── build.sh            # Compiles with javac -Xlint:all
├── run.bat             # Windows launcher (GUI by default, or forwards CLI args)
├── run_tests.sh        # Automated test suite (CLI tests 1-6 + GUI/SSE tests 7-10)
├── outputs/            # Real captured outputs from run_tests.sh
└── screenshots/        # Headless Edge screenshots (dark & light, 1440/820/390)
```

---

## 8. Build & run

### Compile

```bash
chmod +x build.sh run_tests.sh
./build.sh
```

Or directly:

```bash
javac -Xlint:all PortScanner.java TestListener.java
```

### Run CLI mode

```bash
java PortScanner [--banner] [--threads N] <host> <start_port> <end_port> [timeout_ms]
```

- `--banner`: Read up to 300 ms of banner text on open ports (sanitised, max 80 chars, `-` if silent) and display a `BANNER` column.
- `--threads N`: Scan in parallel using an `ExecutorService` with `N` threads (`1–64`, default `1`) while reporting results in ascending port order.

Example with the loopback test listener (including optional banners and `--stall` filtered demo):

```bash
# Terminal 1
java TestListener 21:"220 Demo FTP ready" 22:SSH-2.0-DemoServer 80 443 3306 8080

# Terminal 2
java PortScanner --banner --threads 8 127.0.0.1 1 1024 300
```

**Filtered demo (`--stall <port>`):** `java TestListener --stall 9292` opens a `ServerSocket` with backlog `1`, never calls `accept()`, and fills the queue with background connections so new SYNs are dropped on Linux and `connect()` times out as `FILTERED`. *(On Windows, Winsock backlog handling may still reset/queue connections rather than dropping SYNs.)*

*(Note: On Linux, binding ports `< 1024` in `TestListener` requires `sudo` or `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=0`.)*

### Run GUI mode

```bash
java PortScanner --gui
```

Then open <http://127.0.0.1:7070> in a browser (or pass a custom port: `java PortScanner --gui 7071`). On Windows, you can also double-click `run.bat` to compile, open the browser, and start the GUI server automatically.

GUI capabilities include:
- **Port Scanner:** Live heatmap, TCP handshake animation, flowchart step highlight, character-exact terminal, `--banner` toggle, `Threads` slider, **Compare** (sequential vs parallel bar chart), and **Export** (JSON + CSV).
- **Socket Lab:** Interactive loopback multi-client echo server (`/lab/*` + `/lab/events` SSE), lifecycle diagram, animated message packets, conceptual client state chips, and a **Run guided demo** script.
- **Presentation Mode:** Full-screen 7-slide walkthrough (`Present` button) with a 7:00 countdown timer, speaker notes (`N`), step jump (`S`), and live actions per slide.

---

## 9. Automated tests

Run all 10 automated checks (6 CLI + 4 GUI/SSE):

```bash
./run_tests.sh
```

| Test | Scenario | Expected Behaviour |
| :--- | :--- | :--- |
| **1** | `127.0.0.1 1 1024 300` | Exit `0`; detects `21 ftp`, `22 ssh`, `80 http`, `443 https` |
| **2** | `127.0.0.1 3000 9000 300` | Exit `0`; detects `3306 mysql`, `8080 http-alt` |
| **3** | `localhost 8000 9100 300` (listener on `8001`, `9000`) | Exit `0`; resolves `localhost (127.0.0.1)`, detects `8001`, `9000` |
| **4** | `java PortScanner` | Non-zero exit; prints usage message, no stack trace |
| **5** | `127.0.0.1 500 100` | Non-zero exit; rejects `start > end`, no stack trace |
| **6** | `nosuchhost.invalid 1 10` | Non-zero exit; prints `Cannot resolve nosuchhost.invalid`, no stack trace |
| **7** | `GET /scan` (`127.0.0.1`, `1–1024`) | SSE stream reports `21`, `22`, `80`, `443` open + `done` |
| **8** | GUI SSE `done` vs CLI Test 1 | Port counts match Test 1 CLI summary identically |
| **9** | `GET /scan?host=8.8.8.8...` | Rejected with `GUI mode only scans loopback` |
| **10** | `POST /stop` during active scan | Stops active scan cleanly; immediate follow-up scan succeeds |
| **11** | Banner grabbing (`--banner`, CLI + GUI) | Displays `220 Demo FTP ready`, `SSH-2.0-DemoServer`, and `-` on silent port 80 |
| **12** | Parallel scan (`--threads 8`) | Reports open ports `21, 22, 80` in ascending order |
| **13** | Socket Lab 3-client concurrency | Connects 3 clients simultaneously and verifies `ECHO:` replies via `/lab/events` |
| **14** | Stalled port (`--stall 9292`) | Classifies as `FILTERED` on Linux; reports `SKIP` on Windows if SYNs are not dropped |

---

## 10. Ethical note

Port scanning must **only** be performed against systems you own or have explicit written authorization to test. Unauthorized scanning of external hosts or networks may violate institutional policies and applicable laws. All tests in this project target the local loopback interface (`127.0.0.1` / `localhost`), and GUI mode strictly rejects non-loopback targets.
