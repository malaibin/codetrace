#!/usr/bin/env bash
set -euo pipefail

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE_DIR"

for name in order payment ticket platform; do
  pid_file="run/${name}.pid"
  if [[ -f "$pid_file" ]] && kill -0 "$(cat "$pid_file")" 2>/dev/null; then
    echo "[UP]   $name (PID $(cat "$pid_file"))"
  else
    echo "[DOWN] $name"
  fi
done
