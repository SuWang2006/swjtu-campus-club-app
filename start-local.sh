#!/bin/sh
# Start the local website. Usage: ./start-local.sh [port]
set -e
cd "$(dirname "$0")"

PORT="${1:-${PORT:-8080}}"
case "$PORT" in
  ''|*[!0-9]*) echo "Enter a port from 1 to 65535." >&2; exit 1 ;;
esac
if [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
  echo "Enter a port from 1 to 65535." >&2
  exit 1
fi

if [ -z "${JAVA_HOME:-}" ]; then
  if [ -x "$HOME/.local/opt/jdk-21/Contents/Home/bin/java" ]; then
    export JAVA_HOME="$HOME/.local/opt/jdk-21/Contents/Home"
  elif [ -x "$HOME/.local/opt/jdk-21/bin/java" ]; then
    export JAVA_HOME="$HOME/.local/opt/jdk-21"
  fi
fi
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if ! command -v "$JAVA_BIN" >/dev/null 2>&1; then
  echo "Install JDK 21 or set JAVA_HOME to your JDK." >&2
  exit 1
fi

PID_FILE=run-logs/server.pid
START_LOCK=run-logs/start.lock
SERVER_JAR="$PWD/build/tasks/_server_executableJarJvm/server-jvm-executable.jar"
mkdir -p run-logs
if ! mkdir "$START_LOCK" 2>/dev/null; then
  echo "A start is already in progress." >&2
  exit 1
fi
trap 'rmdir "$START_LOCK"' EXIT
trap 'exit 1' HUP INT TERM

if [ -f "$PID_FILE" ]; then
  PID=$(cat "$PID_FILE")
  case "$PID" in
    ''|*[!0-9]*) ;;
    *)
      case "$(ps -ww -p "$PID" -o args= 2>/dev/null || true)" in
        *" -jar $SERVER_JAR")
          echo "swjtu.club is already running (pid $PID)."
          exit 0 ;;
      esac
      ;;
  esac
fi

URL="http://127.0.0.1:$PORT/login"
if curl --noproxy '*' -s --max-time 2 -o /dev/null "$URL"; then
  echo "Port $PORT already has a web server. Choose another port or stop that server first." >&2
  exit 1
fi

export PORT
./kotlin package -m server -f executable-jar

nohup "$JAVA_BIN" --enable-native-access=ALL-UNNAMED -jar "$SERVER_JAR" > run-logs/server.log 2>&1 </dev/null &
PID=$!
echo "$PID" > "$PID_FILE"

i=0
while [ "$i" -lt 90 ]; do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "The server exited. See run-logs/server.log." >&2
    tail -20 run-logs/server.log >&2
    exit 1
  fi
  if curl --noproxy '*' -fs --max-time 2 -o /dev/null "$URL"; then
    echo "swjtu.club is up at http://localhost:$PORT (pid $PID)."
    echo "Log: $PWD/run-logs/server.log"
    exit 0
  fi
  i=$((i + 1))
  sleep 1
done

echo "Timed out waiting for http://localhost:$PORT. See run-logs/server.log." >&2
exit 1
