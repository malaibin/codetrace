#!/usr/bin/env bash
set -euo pipefail

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE_DIR"

JAVA_BIN="${JAVA_BIN:-java}"
PLATFORM_PORT="${PLATFORM_PORT:-18080}"
ORDER_PORT="${ORDER_PORT:-18101}"
PAYMENT_PORT="${PAYMENT_PORT:-18102}"
TICKET_PORT="${TICKET_PORT:-18103}"

mkdir -p run logs data/logs tmp

if ! command -v "$JAVA_BIN" >/dev/null 2>&1; then
  echo "[ERROR] 未找到 java 命令，请安装 JDK 21 或通过 JAVA_BIN=/path/to/java bash start.sh 指定"
  exit 1
fi

JAVA_VER="$("$JAVA_BIN" -version 2>&1 | head -n 1)"
echo "[INFO] 使用 Java: $JAVA_VER"

start_proc() {
  local name="$1"
  local jar="$2"
  local mem="$3"
  shift 3
  local pid_file="run/${name}.pid"
  if [[ -f "$pid_file" ]] && kill -0 "$(cat "$pid_file")" 2>/dev/null; then
    echo "[SKIP] $name 已在运行 (PID $(cat "$pid_file"))"
    return
  fi
  nohup "$JAVA_BIN" $mem -Dfile.encoding=UTF-8 -Djava.io.tmpdir="${BASE_DIR}/tmp" \
    -jar "$jar" \
    --spring.config.additional-location="file:${BASE_DIR}/config/application.yml" \
    "$@" \
    >"logs/${name}.out" 2>&1 &
  echo $! >"$pid_file"
  echo "[START] $name (PID $!)"
}

wait_http() {
  local name="$1"
  local url="$2"
  for _ in $(seq 1 60); do
    if curl -fsS --max-time 2 "$url" >/dev/null 2>&1; then
      echo "[READY] $name -> $url"
      return 0
    fi
    sleep 1
  done
  echo "[ERROR] $name 启动超时，请查看 logs/${name}.out"
  tail -n 30 "logs/${name}.out" || true
  return 1
}

# 启动 3 个业务微服务进程（共用 codetrace-lab.jar，各自独立连接池）
start_proc "order" "codetrace-lab.jar" "-Xms64m -Xmx192m" \
  --server.port="$ORDER_PORT" \
  --ct.lab.service=order \
  --ct.lab.urls.order="http://127.0.0.1:${ORDER_PORT}" \
  --ct.lab.urls.payment="http://127.0.0.1:${PAYMENT_PORT}" \
  --ct.lab.urls.ticket="http://127.0.0.1:${TICKET_PORT}"

start_proc "payment" "codetrace-lab.jar" "-Xms64m -Xmx192m" \
  --server.port="$PAYMENT_PORT" \
  --ct.lab.service=payment \
  --ct.lab.urls.order="http://127.0.0.1:${ORDER_PORT}" \
  --ct.lab.urls.payment="http://127.0.0.1:${PAYMENT_PORT}" \
  --ct.lab.urls.ticket="http://127.0.0.1:${TICKET_PORT}"

start_proc "ticket" "codetrace-lab.jar" "-Xms64m -Xmx192m" \
  --server.port="$TICKET_PORT" \
  --ct.lab.service=ticket \
  --ct.lab.urls.order="http://127.0.0.1:${ORDER_PORT}" \
  --ct.lab.urls.payment="http://127.0.0.1:${PAYMENT_PORT}" \
  --ct.lab.urls.ticket="http://127.0.0.1:${TICKET_PORT}"

# 启动诊断工作台 + 靶场控制台 + 监控告警 + 模拟邮箱进程
start_proc "platform" "codetrace-platform.jar" "-Xms128m -Xmx512m" \
  --server.port="$PLATFORM_PORT" \
  --ct.platform.lab-urls.order="http://127.0.0.1:${ORDER_PORT}" \
  --ct.platform.lab-urls.payment="http://127.0.0.1:${PAYMENT_PORT}" \
  --ct.platform.lab-urls.ticket="http://127.0.0.1:${TICKET_PORT}"

wait_http "order" "http://127.0.0.1:${ORDER_PORT}/actuator/health"
wait_http "payment" "http://127.0.0.1:${PAYMENT_PORT}/actuator/health"
wait_http "ticket" "http://127.0.0.1:${TICKET_PORT}/actuator/health"
wait_http "platform" "http://127.0.0.1:${PLATFORM_PORT}/api/overview"

echo ""
echo "=========================================="
echo " CodeTrace 启动完成！"
echo " 诊断工作台 : http://<服务器IP>:${PLATFORM_PORT}/"
echo " 靶场控制台 : http://<服务器IP>:${PLATFORM_PORT}/lab/"
echo " 通知收件箱 : http://<服务器IP>:${PLATFORM_PORT}/mail/"
echo " 初始化样例 : bash seed.sh  (或在靶场页点一键初始化)"
echo "=========================================="
