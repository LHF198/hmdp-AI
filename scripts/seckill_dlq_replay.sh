#!/usr/bin/env bash
# 秒杀 Stream Pending / DLQ 只读核对与显式原订单 ID 重放工具
# 默认 --dry-run 只读检查；执行重放必须显式传入 --replay --order-id <id> --redis-db <db> --confirm-test-env
set -euo pipefail

REDIS_HOST="${REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_DB="${REDIS_DB:-15}"
STREAM_ORDERS="${STREAM_ORDERS:-stream.orders}"
STREAM_GROUP="${STREAM_GROUP:-g1}"
STREAM_DLQ="${STREAM_DLQ:-stream.orders.dlq}"

MODE="dry-run"
ORDER_ID=""
CONFIRM_TEST_ENV="false"

usage() {
  cat <<EOF
用法:
  $0 [--dry-run] [--redis-host 127.0.0.1] [--redis-port 6379] [--redis-db 15]
  $0 --replay --order-id <ORDER_ID> --redis-db <DB>=15 --confirm-test-env

说明:
  1. 默认模式为 --dry-run，只读输出 Stream 长度、Pending 摘要和 DLQ 最近 20 条记录。
  2. --replay 仅从 DLQ 匹配原 orderId 并以原订单 ID 重新 XADD 到 ${STREAM_ORDERS}，
     不重新执行 seckill.lua，不再次预扣 Redis 库存。
  3. 安全防护：拒绝在 Redis DB 0 或 1 上执行写操作；生产/日常库请人工核对后单独审批。
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) MODE="dry-run"; shift ;;
    --replay) MODE="replay"; shift ;;
    --order-id) ORDER_ID="${2:-}"; shift 2 ;;
    --redis-host) REDIS_HOST="${2:-}"; shift 2 ;;
    --redis-port) REDIS_PORT="${2:-}"; shift 2 ;;
    --redis-db) REDIS_DB="${2:-}"; shift 2 ;;
    --confirm-test-env) CONFIRM_TEST_ENV="true"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage; exit 2 ;;
  esac
done

redis_cmd() {
  redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DB" "$@"
}

echo "=== Redis 秒杀队列核对 (${REDIS_HOST}:${REDIS_PORT} db=${REDIS_DB}) ==="
echo "Main Stream (${STREAM_ORDERS}) XLEN: $(redis_cmd XLEN "$STREAM_ORDERS")"
echo "DLQ  Stream (${STREAM_DLQ}) XLEN: $(redis_cmd XLEN "$STREAM_DLQ")"
echo "--- Pending 摘要 (${STREAM_GROUP}) ---"
redis_cmd XPENDING "$STREAM_ORDERS" "$STREAM_GROUP" || true
echo "--- DLQ 最近 20 条 ---"
DLQ_DUMP="$(redis_cmd XREVRANGE "$STREAM_DLQ" + - COUNT 20 || true)"
if [[ -z "$DLQ_DUMP" ]]; then
  echo "(DLQ 为空)"
else
  echo "$DLQ_DUMP"
fi

if [[ "$MODE" == "dry-run" ]]; then
  echo "=== Dry-run 完成（未做任何写入） ==="
  exit 0
fi

if [[ -z "$ORDER_ID" || ! "$ORDER_ID" =~ ^[0-9]+$ ]]; then
  echo "错误：--replay 必须提供纯数字 --order-id" >&2
  exit 2
fi

if [[ "$CONFIRM_TEST_ENV" != "true" ]]; then
  echo "错误：写操作需要显式传入 --confirm-test-env" >&2
  exit 2
fi

if [[ "$REDIS_DB" == "0" || "$REDIS_DB" == "1" ]]; then
  echo "拒绝：禁止对日常 Redis DB ${REDIS_DB} 自动重放，请使用隔离测试库（如 db=15）" >&2
  exit 3
fi

MATCH_LINE="$(redis_cmd --raw XRANGE "$STREAM_DLQ" - + | awk -v target="$ORDER_ID" '
  BEGIN { RS=""; FS="\n" }
  {
    msg=""; oid=""; uid=""; vid="";
    for (i=1; i<=NF; i++) {
      if (i == 1) msg=$i;
      if ($i == "orderId" && (i+1)<=NF) oid=$(i+1);
      if ($i == "userId" && (i+1)<=NF) uid=$(i+1);
      if ($i == "voucherId" && (i+1)<=NF) vid=$(i+1);
    }
    if (oid == target && uid != "" && vid != "") {
      print msg "|" oid "|" uid "|" vid;
      exit 0;
    }
  }
')"

if [[ -z "$MATCH_LINE" ]]; then
  echo "未在 ${STREAM_DLQ} 中找到可重放的 orderId=${ORDER_ID} 记录（需同时包含 userId/voucherId）" >&2
  exit 4
fi

IFS='|' read -r DLQ_MSG_ID FOUND_OID FOUND_UID FOUND_VID <<< "$MATCH_LINE"
NEW_STREAM_ID="$(redis_cmd XADD "$STREAM_ORDERS" '*' userId "$FOUND_UID" voucherId "$FOUND_VID" id "$FOUND_OID")"
echo "已按原订单 ID 重投到 ${STREAM_ORDERS}: dlqMsgId=${DLQ_MSG_ID}, orderId=${FOUND_OID}, userId=${FOUND_UID}, voucherId=${FOUND_VID}, newStreamId=${NEW_STREAM_ID}"
