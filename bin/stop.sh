#!/bin/bash

# Data Model Governance - Simple Linux/macOS Stop Script
# Stops the application running in the same directory

echo "=========================================="
echo "Data Model Governance - Stopping"
echo "=========================================="

# Get script directory
cd "$(dirname "$0")"

# Function to stop by port
stop_by_port() {
    if command -v lsof >/dev/null 2>&1; then
        PID=$(lsof -ti:8080 2>/dev/null)
        if [ -n "$PID" ]; then
            echo "Found process using port 8080: $PID"
            kill -TERM $PID
            sleep 2
            return 0
        fi
    elif command -v netstat >/dev/null 2>&1; then
        PID=$(netstat -tlnp 2>/dev/null | grep ":8080" | awk '{print $7}' | cut -d'/' -f1)
        if [ -n "$PID" ] && [ "$PID" != "-" ]; then
            echo "Found process using port 8080: $PID"
            kill -TERM $PID
            sleep 2
            return 0
        fi
    fi
    return 1
}

# Function to stop by process name
stop_by_name() {
    for pid in $(ps aux | grep "[d]ata-model" | grep java | awk '{print $2}'); do
        echo "Found data-model process: $pid"
        kill -TERM $pid
        sleep 2
    done
}

# Try to stop application
echo "Stopping application..."

if stop_by_port; then
    echo "Application stop command sent"
else
    echo "Trying to stop by process name..."
    stop_by_name
fi

# Wait and verify
sleep 3

# Check if still running
if command -v lsof >/dev/null 2>&1; then
    if lsof -ti:8080 >/dev/null 2>&1; then
        echo "WARNING: Application may still be running on port 8080"
    else
        echo "SUCCESS: Application stopped successfully"
    fi
elif command -v netstat >/dev/null 2>&1; then
    if netstat -tlnp 2>/dev/null | grep ":8080" >/dev/null; then
        echo "WARNING: Application may still be running on port 8080"
    else
        echo "SUCCESS: Application stopped successfully"
    fi
else
    echo "Could not verify application status"
fi

echo "=========================================="

# ===== Stop dmg-cpp engine (server + worker) =====
# Java @PreDestroy 只停 dmg-server；dmg-worker 是 server fork 出来的独立进程，
# server 被杀后 worker 会残留，必须在这里显式清理，否则下次启动会占端口/资源。
DEPLOY_ROOT="$(cd .. && pwd)"   # 脚本开头已 cd 到 bin 目录

list_engine_pids() {
  for name in dmg-worker dmg-server; do
    if command -v pgrep >/dev/null 2>&1; then
      pids=$(pgrep -x "$name" 2>/dev/null || true)
    else
      pids=""
    fi
    if [ -z "$pids" ]; then
      pids=$(ps -eo pid=,comm= 2>/dev/null | awk -v n="$name" '$2 == n || $2 ~ ("/" n "$") {print $1}')
    fi
    if [ -z "$pids" ]; then
      # 最后兜底：某些 ps 实现（如 Git Bash）只输出完整命令行，且列序不同
      header=$(ps aux 2>/dev/null | head -1)
      case "$header" in
        *PID*PPID*) pidcol=1 ;;   # Git Bash/MSYS: PID PPID PGID ...
        *)          pidcol=2 ;;   # Linux: USER PID ...
      esac
      pids=$(ps aux 2>/dev/null | awk -v n="$name" -v c="$pidcol" \
             '$0 ~ ("[[:space:]/]" n "([[:space:]]|$)") {print $c}')
    fi
    [ -n "$pids" ] && printf '%s\n' "$pids"
  done
}

signal_engines() {
  sig="$1"
  label="$2"
  for pid in $(list_engine_pids); do
    echo "$label pid $pid ($sig)"
    kill -"$sig" "$pid" 2>/dev/null || true
  done
}

signal_engines TERM "Stopping dmg-cpp engine"
sleep 2
signal_engines KILL "Force stopping dmg-cpp engine"

# 再确认一次，避免 server 退出前又拉起新 worker
for pid in $(list_engine_pids); do
  echo "Force stopping leftover dmg-cpp engine pid $pid (KILL)"
  kill -KILL "$pid" 2>/dev/null || true
done

if list_engine_pids | grep -q .; then
  echo "WARNING: dmg-cpp engine still running: $(list_engine_pids | tr '\n' ' ')"
else
  echo "SUCCESS: dmg-cpp engine processes stopped"
fi

# ===== Stop MATLAB daemon engines (follow application lifecycle) =====
RUN_DIR="$DEPLOY_ROOT/run"
for f in "$RUN_DIR"/matlab-daemon-*.pid; do
  [ -f "$f" ] || continue
  while read -r pid; do
    [ -n "$pid" ] || continue
    if ps -p "$pid" -o comm= 2>/dev/null | grep -qi "MATLAB"; then
      echo "Stopping MATLAB daemon engine pid $pid"
      kill -9 "$pid"
    fi
  done < "$f"
  rm -f "$f"
done
