#!/usr/bin/env bash
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

mkdir -p outputs

LISTENER_PID=""
cleanup() {
    if [ -n "${LISTENER_PID}" ] && kill -0 "${LISTENER_PID}" 2>/dev/null; then
        kill "${LISTENER_PID}" 2>/dev/null || true
        wait "${LISTENER_PID}" 2>/dev/null || true
    fi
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

echo "=== Compiling with -Xlint:all ==="
./build.sh

PASS_COUNT=0
FAIL_COUNT=0
RESULTS=()

record_result() {
    local id="$1"
    local desc="$2"
    local status="$3"
    local detail="$4"
    if [ "$status" = "PASS" ]; then
        PASS_COUNT=$((PASS_COUNT + 1))
    else
        FAIL_COUNT=$((FAIL_COUNT + 1))
    fi
    RESULTS+=("$(printf "%-6s | %-40s | %-4s | %s" "$id" "$desc" "$status" "$detail")")
}

has_no_stacktrace() {
    local file="$1"
    ! grep -qE "Exception in thread|at PortScanner\.|java\.lang\.|java\.net\." "$file"
}

echo ""
echo "=== Starting TestListener (21 22 80 443 3306 8080) ==="
start_listener "outputs/listener_1.log" 21 22 80 443 3306 8080 || {
    echo "Hint on Linux: ports < 1024 require root (sudo ./run_tests.sh) or:"
    echo "  sudo sysctl -w net.ipv4.ip_unprivileged_port_start=0"
    exit 1
}
cat outputs/listener_1.log

# Test 1: 127.0.0.1 ports 1-1024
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
    record_result "Test 1" "127.0.0.1 1-1024 (timeout 300ms)" "FAIL" "exit=$rc1 (check outputs/test1_well_known.txt)"
fi

# Test 2: 127.0.0.1 ports 3000-9000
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
    record_result "Test 2" "127.0.0.1 3000-9000 (timeout 300ms)" "FAIL" "exit=$rc2 (check outputs/test2_registered.txt)"
fi

stop_listener

echo ""
echo "=== Starting separate TestListener (8001 9000) ==="
start_listener "outputs/listener_2.log" 8001 9000
cat outputs/listener_2.log

# Test 3: localhost ports 8000-9100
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
    record_result "Test 3" "localhost 8000-9100 (timeout 300ms)" "FAIL" "exit=$rc3 (check outputs/test3_localhost.txt)"
fi

stop_listener

# Test 4: Missing arguments -> usage message, non-zero exit
java PortScanner > outputs/test4_usage.txt 2>&1
rc4=$?
strip_cr outputs/test4_usage.txt
if [ $rc4 -ne 0 ] \
    && grep -q "Usage: java PortScanner" outputs/test4_usage.txt \
    && has_no_stacktrace outputs/test4_usage.txt; then
    record_result "Test 4" "Missing arguments (usage)" "PASS" "exit=$rc4, usage printed"
else
    record_result "Test 4" "Missing arguments (usage)" "FAIL" "exit=$rc4 (check outputs/test4_usage.txt)"
fi

# Test 5: Invalid port range (start > end), non-zero exit
java PortScanner 127.0.0.1 500 100 > outputs/test5_invalid_range.txt 2>&1
rc5=$?
strip_cr outputs/test5_invalid_range.txt
if [ $rc5 -ne 0 ] \
    && grep -q "Invalid port range" outputs/test5_invalid_range.txt \
    && has_no_stacktrace outputs/test5_invalid_range.txt; then
    record_result "Test 5" "Invalid range (500 > 100)" "PASS" "exit=$rc5, rejected cleanly"
else
    record_result "Test 5" "Invalid range (500 > 100)" "FAIL" "exit=$rc5 (check outputs/test5_invalid_range.txt)"
fi

# Test 6: Unresolvable hostname, non-zero exit
java PortScanner nosuchhost.invalid 1 10 > outputs/test6_dns_error.txt 2>&1
rc6=$?
strip_cr outputs/test6_dns_error.txt
if [ $rc6 -ne 0 ] \
    && grep -q "Cannot resolve nosuchhost.invalid:" outputs/test6_dns_error.txt \
    && has_no_stacktrace outputs/test6_dns_error.txt; then
    record_result "Test 6" "Unresolvable host (nosuchhost.invalid)" "PASS" "exit=$rc6, clean error"
else
    record_result "Test 6" "Unresolvable host (nosuchhost.invalid)" "FAIL" "exit=$rc6 (check outputs/test6_dns_error.txt)"
fi

echo ""
echo "=== Test Summary ==="
printf "%-6s | %-40s | %-4s | %s\n" "Test" "Scenario" "Result" "Details"
echo "-------+------------------------------------------+------+----------------------------------"
for line in "${RESULTS[@]}"; do
    echo "$line"
done
echo ""
echo "Total: ${PASS_COUNT} passed, ${FAIL_COUNT} failed."

if [ "$FAIL_COUNT" -ne 0 ]; then
    exit 1
fi
