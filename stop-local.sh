#!/bin/sh
# Stop the local website started by start-local.sh.
set -e
cd "$(dirname "$0")"

PID_FILE=run-logs/server.pid
SERVER_JAR="$PWD/build/tasks/_server_executableJarJvm/server-jvm-executable.jar"
if [ ! -f "$PID_FILE" ]; then
  echo "The local server is not running."
  exit 0
fi

PID=$(cat "$PID_FILE")
case "$PID" in
  ''|*[!0-9]*) echo "Invalid server PID in $PID_FILE." >&2; exit 1 ;;
esac

server_running() {
  case "$(ps -ww -p "$PID" -o args= 2>/dev/null || true)" in
    *" -jar $SERVER_JAR") return 0 ;;
    *) return 1 ;;
  esac
}

if server_running; then
  kill "$PID"
  i=0
  while [ "$i" -lt 15 ] && server_running; do
    sleep 1
    i=$((i + 1))
  done
  if server_running; then
    echo "The server is still shutting down (pid $PID)." >&2
    exit 1
  fi
  echo "Stopped swjtu.club."
else
  echo "The local server is not running."
fi
rm -f "$PID_FILE"
