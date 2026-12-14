#!/usr/bin/env bash
set -euo pipefail

PLATFORM_PORT="${PLATFORM_PORT:-18080}"
echo "[INFO] 正在触发演示样例初始化 (NORMAL / F1+入库 / K1 / F3 / X1)..."
curl -fsS -X POST "http://127.0.0.1:${PLATFORM_PORT}/lab/seed" -H "X-Lab: local"
echo ""
echo "[DONE] 初始化完成，请刷新工作台查看报告与知识卡片。"
