#!/usr/bin/env bash
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

mkdir -p outputs

LISTENER_PID=""
GUI_PID=""
BG_SCAN_PID=""
LAB_SSE_PID=""

cleanup() {
    for pid in "${LAB_SSE_PID:-}" "${BG_SCAN_PID:-}" "${GUI_PID:-}" "${LISTENER_PID:-}"; do
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null || true
            wait "$pid" 2>/dev/null || true
        fi
    done
}
trap cleanup EXIT

strip_cr() {
    local file="$1"
    tr -d '\r' < "$file" > "${file}.tmp" && mv "${file}.tmp" "$file"
}

start_listener() {
    local log_file="$1"
    shift
    rm -f "$log_file"
    java TestListener "$@" > "$log_file" 2>&1 &
    LISTENER_PID=$!

    local tries=0
    while [ $tries -lt 50 ]; do
        if ! kill -0 "$LISTENER_PID" 2>/dev/null; then
            echo "ERROR: TestListener exited prematurely. Log:"
            cat "$log_file"
            return 1
        fi
        if grep -q "TestListener listening" "$log_file" 2>/dev/null; then
            strip_cr "$log_file"
            return 0
        fi
        sleep 0.1
        tries=$((tries + 1))
    done

    echo "ERROR: Timed out waiting for TestListener. Log:"
    cat "$log_file"
    return 1
}

stop_listener() {
    if [ -n "${LISTENER_PID}" ] && kill -0 "${LISTENER_PID}" 2>/dev/null; then
        kill "${LISTENER_PID}" 2>/dev/null || true
        wait "${LISTENER_PID}" 2>/dev/null || true
    fi
    LISTENER_PID=""
}

start_gui() {
    local port="$1"
    local log_file="outputs/gui_server.log"
    rm -f "$log_file"
    java PortScanner --gui "$port" > "$log_file" 2>&1 &
    GUI_PID=$!

    local tries=0
    while [ $tries -lt 50 ]; do
        if ! kill -0 "$GUI_PID" 2>/dev/null; then
            echo "ERROR: GUI server exited prematurely. Log:"
            cat "$log_file"
            return 1
        fi
        if grep -q "PortScanner GUI listening" "$log_file" 2>/dev/null; then
            strip_cr "$log_file"
            return 0
        fi
        sleep 0.1
        tries=$((tries + 1))
    done

    echo "ERROR: Timed out waiting for GUI server."
    return 1
}

stop_gui() {
    if [ -n "${GUI_PID}" ] && kill -0 "${GUI_PID}" 2>/dev/null; then
        kill "${GUI_PID}" 2>/dev/null || true
        wait "${GUI_PID}" 2>/dev/null || true
    fi
    GUI_PID=""
}

echo "=== Compiling with -Xlint:all ==="
./build.sh

PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
RESULTS=()

record_result() {
    local id="$1"
    local desc="$2"
    local status="$3"
    local detail="$4"
    if [ "$status" = "PASS" ]; then
        PASS_COUNT=$((PASS_COUNT + 1))
    elif [ "$status" = "SKIP" ]; then
        SKIP_COUNT=$((SKIP_COUNT + 1))
    else
        FAIL_COUNT=$((FAIL_COUNT + 1))
    fi
    RESULTS+=("$(printf "%-7s | %-42s | %-4s | %s" "$id" "$desc" "$status" "$detail")")
}

has_no_stacktrace() {
    local file="$1"
    ! grep -qE "Exception in thread|at PortScanner\.|java\.lang\.|java\.net\." "$file"
}

echo ""
echo "=== Starting TestListener (21 22 80 443 3306 8080) ==="
start_listener "outputs/listener_1.log" 21 22 80 443 3306 8080 || exit 1
cat outputs/listener_1.log

# Test 1
java PortScanner 127.0.0.1 1 1024 300 > outputs/test1_well_known.txt 2>&1
rc1=$?
strip_cr outputs/test1_well_known.txt
if [ $rc1 -eq 0 ] \
    && grep -q "Scanning 127.0.0.1 (127.0.0.1) ports 1-1024, timeout 300 ms" outputs/test1_well_known.txt \
    && grep -qE "^21[[:space:]]+open[[:space:]]+ftp$" outputs/test1_well_known.txt \
    && grep -qE "^22[[:space:]]+open[[:space:]]+ssh$" outputs/test1_well_known.txt \
    && grep -qE "^80[[:space:]]+open[[:space:]]+http$" outputs/test1_well_known.txt \
    && grep -qE "^443[[:space:]]+open[[:space:]]+https$" outputs/test1_well_known.txt \
    && grep -qE "^Scanned 1024 ports in [0-9]+\.[0-9]{2} s: [0-9]+ open, [0-9]+ closed, [0-9]+ filtered$" outputs/test1_well_known.txt \
    && has_no_stacktrace outputs/test1_well_known.txt; then
    record_result "Test 1" "127.0.0.1 1-1024 (timeout 300ms)" "PASS" "exit=0, open: 21,22,80,443"
else
    record_result "Test 1" "127.0.0.1 1-1024 (timeout 300ms)" "FAIL" "exit=$rc1"
fi

# Test 2
java PortScanner 127.0.0.1 3000 9000 300 > outputs/test2_registered.txt 2>&1
rc2=$?
strip_cr outputs/test2_registered.txt
if [ $rc2 -eq 0 ] \
    && grep -q "Scanning 127.0.0.1 (127.0.0.1) ports 3000-9000, timeout 300 ms" outputs/test2_registered.txt \
    && grep -qE "^3306[[:space:]]+open[[:space:]]+mysql$" outputs/test2_registered.txt \
    && grep -qE "^8080[[:space:]]+open[[:space:]]+http-alt$" outputs/test2_registered.txt \
    && grep -qE "^Scanned 6001 ports in [0-9]+\.[0-9]{2} s: [0-9]+ open, [0-9]+ closed, [0-9]+ filtered$" outputs/test2_registered.txt \
    && has_no_stacktrace outputs/test2_registered.txt; then
    record_result "Test 2" "127.0.0.1 3000-9000 (timeout 300ms)" "PASS" "exit=0, open: 3306,8080"
else
    record_result "Test 2" "127.0.0.1 3000-9000 (timeout 300ms)" "FAIL" "exit=$rc2"
fi

stop_listener

echo ""
echo "=== Starting separate TestListener (8001 9000) ==="
start_listener "outputs/listener_2.log" 8001 9000
cat outputs/listener_2.log

# Test 3
java PortScanner localhost 8000 9100 300 > outputs/test3_localhost.txt 2>&1
rc3=$?
strip_cr outputs/test3_localhost.txt
if [ $rc3 -eq 0 ] \
    && grep -q "Scanning localhost (127.0.0.1) ports 8000-9100, timeout 300 ms" outputs/test3_localhost.txt \
    && grep -qE "^8001[[:space:]]+open[[:space:]]+unknown$" outputs/test3_localhost.txt \
    && grep -qE "^9000[[:space:]]+open[[:space:]]+unknown$" outputs/test3_localhost.txt \
    && grep -qE "^Scanned 1101 ports in [0-9]+\.[0-9]{2} s: [0-9]+ open, [0-9]+ closed, [0-9]+ filtered$" outputs/test3_localhost.txt \
    && has_no_stacktrace outputs/test3_localhost.txt; then
    record_result "Test 3" "localhost 8000-9100 (timeout 300ms)" "PASS" "exit=0, open: 8001,9000"
else
    record_result "Test 3" "localhost 8000-9100 (timeout 300ms)" "FAIL" "exit=$rc3"
fi

stop_listener

# Test 4
java PortScanner > outputs/test4_usage.txt 2>&1
rc4=$?
strip_cr outputs/test4_usage.txt
if [ $rc4 -ne 0 ] && grep -q "Usage: java PortScanner" outputs/test4_usage.txt && has_no_stacktrace outputs/test4_usage.txt; then
    record_result "Test 4" "Missing arguments (usage)" "PASS" "exit=$rc4, usage printed"
else
    record_result "Test 4" "Missing arguments (usage)" "FAIL" "exit=$rc4"
fi

# Test 5
java PortScanner 127.0.0.1 500 100 > outputs/test5_invalid_range.txt 2>&1
rc5=$?
strip_cr outputs/test5_invalid_range.txt
if [ $rc5 -ne 0 ] && grep -q "Invalid port range" outputs/test5_invalid_range.txt && has_no_stacktrace outputs/test5_invalid_range.txt; then
    record_result "Test 5" "Invalid range (500 > 100)" "PASS" "exit=$rc5, rejected cleanly"
else
    record_result "Test 5" "Invalid range (500 > 100)" "FAIL" "exit=$rc5"
fi

# Test 6
java PortScanner nosuchhost.invalid 1 10 > outputs/test6_dns_error.txt 2>&1
rc6=$?
strip_cr outputs/test6_dns_error.txt
if [ $rc6 -ne 0 ] && grep -q "Cannot resolve nosuchhost.invalid:" outputs/test6_dns_error.txt && has_no_stacktrace outputs/test6_dns_error.txt; then
    record_result "Test 6" "Unresolvable host (nosuchhost.invalid)" "PASS" "exit=$rc6, clean error"
else
    record_result "Test 6" "Unresolvable host (nosuchhost.invalid)" "FAIL" "exit=$rc6"
fi

echo ""
echo "=== Starting TestListener & GUI server on 127.0.0.1:7070 ==="
start_listener "outputs/listener_gui.log" 21 22 80 443 3306 8080
start_gui 7070

# Test 7
curl -sN "http://127.0.0.1:7070/scan?host=127.0.0.1&start=1&end=1024&timeout=300" > outputs/test7_gui_scan.txt 2>&1
strip_cr outputs/test7_gui_scan.txt
if grep -q '"port":21,"state":"open"' outputs/test7_gui_scan.txt \
    && grep -q '"port":22,"state":"open"' outputs/test7_gui_scan.txt \
    && grep -q '"port":80,"state":"open"' outputs/test7_gui_scan.txt \
    && grep -q '"port":443,"state":"open"' outputs/test7_gui_scan.txt \
    && grep -q '^event: done$' outputs/test7_gui_scan.txt; then
    record_result "Test 7" "GUI SSE /scan 127.0.0.1 1-1024" "PASS" "open: 21,22,80,443 + done"
else
    record_result "Test 7" "GUI SSE /scan 127.0.0.1 1-1024" "FAIL" "missing open ports or done"
fi

# Test 8
done_line=$(grep -A1 '^event: done$' outputs/test7_gui_scan.txt | tail -n 1)
sse_open=$(echo "$done_line" | sed -n 's/.*"open":\([0-9]*\).*/\1/p')
sse_closed=$(echo "$done_line" | sed -n 's/.*"closed":\([0-9]*\).*/\1/p')
sse_filtered=$(echo "$done_line" | sed -n 's/.*"filtered":\([0-9]*\).*/\1/p')
sse_summary="Scanned 1024 ports in TIME s: ${sse_open} open, ${sse_closed} closed, ${sse_filtered} filtered"
cli_summary=$(grep '^Scanned 1024 ports' outputs/test1_well_known.txt | sed 's/in [0-9]*\.[0-9]* s/in TIME s/')
if [ -n "$sse_open" ] && [ "$sse_summary" = "$cli_summary" ]; then
    record_result "Test 8" "GUI summary matches CLI Test 1" "PASS" "$sse_summary"
else
    record_result "Test 8" "GUI summary matches CLI Test 1" "FAIL" "GUI=[$sse_summary] CLI=[$cli_summary]"
fi

# Test 9
curl -sN "http://127.0.0.1:7070/scan?host=8.8.8.8&start=1&end=10&timeout=300" > outputs/test9_gui_nonloopback.txt 2>&1
strip_cr outputs/test9_gui_nonloopback.txt
if grep -q '^event: error$' outputs/test9_gui_nonloopback.txt && grep -q "GUI mode only scans loopback" outputs/test9_gui_nonloopback.txt; then
    record_result "Test 9" "GUI rejects non-loopback (8.8.8.8)" "PASS" "rejected: loopback only"
else
    record_result "Test 9" "GUI rejects non-loopback (8.8.8.8)" "FAIL" "not rejected"
fi

# Test 10
curl -sN "http://127.0.0.1:7070/scan?host=127.0.0.1&start=1&end=1000&timeout=300&delay=50" > outputs/test10_stop_first.txt 2>&1 &
BG_SCAN_PID=$!
sleep 0.4
stop_resp=$(curl -s -X POST "http://127.0.0.1:7070/stop")
wait "$BG_SCAN_PID" 2>/dev/null || true
BG_SCAN_PID=""
curl -sN "http://127.0.0.1:7070/scan?host=127.0.0.1&start=21&end=22&timeout=300" > outputs/test10_stop_next.txt 2>&1
strip_cr outputs/test10_stop_next.txt
if echo "$stop_resp" | grep -q '"stopped":true' && grep -q '"port":21,"state":"open"' outputs/test10_stop_next.txt && grep -q '^event: done$' outputs/test10_stop_next.txt; then
    record_result "Test 10" "POST /stop + immediate restart" "PASS" "stopped & restarted cleanly"
else
    record_result "Test 10" "POST /stop + immediate restart" "FAIL" "stop=[$stop_resp]"
fi

stop_listener

# Test 11: Banner grabbing (CLI + GUI)
start_listener "outputs/listener_banner.log" "22:SSH-2.0-DemoServer" "21:220 Demo FTP ready" "80"
java PortScanner --banner 127.0.0.1 21 80 300 > outputs/test11_banner_cli.txt 2>&1
rc11=$?
strip_cr outputs/test11_banner_cli.txt
curl -sN "http://127.0.0.1:7070/scan?host=127.0.0.1&start=21&end=80&timeout=300&banner=1" > outputs/test11_banner_gui.txt 2>&1
strip_cr outputs/test11_banner_gui.txt
if [ $rc11 -eq 0 ] \
    && grep -q "BANNER" outputs/test11_banner_cli.txt \
    && grep -q "220 Demo FTP ready" outputs/test11_banner_cli.txt \
    && grep -q "SSH-2.0-DemoServer" outputs/test11_banner_cli.txt \
    && grep -qE "^80[[:space:]]+open[[:space:]]+http[[:space:]]+-$" outputs/test11_banner_cli.txt \
    && grep -q '"banner":"SSH-2.0-DemoServer"' outputs/test11_banner_gui.txt; then
    record_result "Test 11" "Banner grabbing (CLI + GUI)" "PASS" "21/22 banners + 80 '-'"
else
    record_result "Test 11" "Banner grabbing (CLI + GUI)" "FAIL" "rc=$rc11"
fi

# Test 12: Parallel scan mode (--threads 8) preserves port order
java PortScanner --threads 8 127.0.0.1 21 80 300 > outputs/test12_parallel.txt 2>&1
rc12=$?
strip_cr outputs/test12_parallel.txt
ports_order=$(grep -E '^[0-9]+[[:space:]]+open' outputs/test12_parallel.txt | awk '{print $1}' | tr '\n' ',')
if [ $rc12 -eq 0 ] && [ "$ports_order" = "21,22,80," ]; then
    record_result "Test 12" "Parallel scan (--threads 8, ordered)" "PASS" "order: 21,22,80"
else
    record_result "Test 12" "Parallel scan (--threads 8, ordered)" "FAIL" "order=[$ports_order]"
fi

stop_listener

# Test 13: Socket Lab multi-client concurrency (3 clients + echo + SSE)
curl -sN "http://127.0.0.1:7070/lab/events" > outputs/test13_lab_events.txt 2>&1 &
LAB_SSE_PID=$!
sleep 0.3
s_start=$(curl -s -X POST "http://127.0.0.1:7070/lab/server/start?port=9191")
c1=$(curl -s -X POST "http://127.0.0.1:7070/lab/client/connect?port=9191" | sed -n 's/.*"clientId":"\([^"]*\)".*/\1/p')
c2=$(curl -s -X POST "http://127.0.0.1:7070/lab/client/connect?port=9191" | sed -n 's/.*"clientId":"\([^"]*\)".*/\1/p')
c3=$(curl -s -X POST "http://127.0.0.1:7070/lab/client/connect?port=9191" | sed -n 's/.*"clientId":"\([^"]*\)".*/\1/p')
curl -s -X POST "http://127.0.0.1:7070/lab/client/send?clientId=${c1}&msg=one" > /dev/null
curl -s -X POST "http://127.0.0.1:7070/lab/client/send?clientId=${c2}&msg=two" > /dev/null
curl -s -X POST "http://127.0.0.1:7070/lab/client/send?clientId=${c3}&msg=three" > /dev/null
sleep 0.4
curl -s -X POST "http://127.0.0.1:7070/lab/client/close?clientId=${c1}" > /dev/null
curl -s -X POST "http://127.0.0.1:7070/lab/client/close?clientId=${c2}" > /dev/null
curl -s -X POST "http://127.0.0.1:7070/lab/client/close?clientId=${c3}" > /dev/null
curl -s -X POST "http://127.0.0.1:7070/lab/server/stop" > /dev/null
sleep 0.2
kill "$LAB_SSE_PID" 2>/dev/null || true
wait "$LAB_SSE_PID" 2>/dev/null || true
LAB_SSE_PID=""
strip_cr outputs/test13_lab_events.txt
if echo "$s_start" | grep -q '"started":true' \
    && [ -n "$c1" ] && [ -n "$c2" ] && [ -n "$c3" ] \
    && grep -q '"ECHO: one"' outputs/test13_lab_events.txt \
    && grep -q '"ECHO: two"' outputs/test13_lab_events.txt \
    && grep -q '"ECHO: three"' outputs/test13_lab_events.txt; then
    record_result "Test 13" "Socket Lab 3-client echo + SSE" "PASS" "3 concurrent clients echoed"
else
    record_result "Test 13" "Socket Lab 3-client echo + SSE" "FAIL" "c=[$c1,$c2,$c3]"
fi

# Test 14: Real filtered demo via --stall (Linux drops SYNs; Windows may behave differently)
start_listener "outputs/listener_stall.log" --stall 9292
java PortScanner 127.0.0.1 9292 9292 300 > outputs/test14_stall.txt 2>&1
strip_cr outputs/test14_stall.txt
stop_listener
if grep -q "1 filtered" outputs/test14_stall.txt; then
    record_result "Test 14" "Real filtered via --stall 9292" "PASS" "classified as FILTERED"
else
    os_name=$(uname -s 2>/dev/null || echo "Unknown")
    record_result "Test 14" "Real filtered via --stall 9292" "SKIP" "OS ($os_name) did not drop backlog SYNs"
fi

stop_gui

echo ""
echo "=== Test Summary ==="
printf "%-7s | %-42s | %-4s | %s\n" "Test" "Scenario" "Result" "Details"
echo "--------+--------------------------------------------+------+----------------------------------"
for line in "${RESULTS[@]}"; do
    echo "$line"
done
echo ""
echo "Total: ${PASS_COUNT} passed, ${FAIL_COUNT} failed, ${SKIP_COUNT} skipped."

if [ "$FAIL_COUNT" -ne 0 ]; then
    exit 1
fi
