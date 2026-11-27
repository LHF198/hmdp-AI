#!/usr/bin/env bash
# Plan C: 可复现秒杀并发验证与对账脚本（仅操作隔离环境与指定测试券）
set -euo pipefail

BASE_URL="${BASE_URL:-http://127.0.0.1:8081}"
VOUCHER_ID="${VOUCHER_ID:-}"
TOKENS_FILE="${TOKENS_FILE:-}"
CONCURRENCY="${CONCURRENCY:-10}"
REQUESTS="${REQUESTS:-50}"
REDIS_HOST="${REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_DB="${REDIS_DB:-15}"
MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_DB="${MYSQL_DB:-hmdp}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${HMDP_DB_PASSWORD:-1234}"
RUN_ID="seckill-$(date +%Y%m%d-%H%M%S)"
OUT_DIR="docs/eval"

usage() {
  cat <<EOF
用法:
  VOUCHER_ID=<id> TOKENS_FILE=<tokens.txt> $0 [--concurrency 10] [--requests 50] [--base-url http://127.0.0.1:8081]

说明:
  1. TOKENS_FILE 每行一个已登录用户的 authorization token，避免把登录耗时混入下单吞吐。
  2. 记录请求耗时（受理 P50/P95/P99）、业务受理/拒绝统计，并在结束后核对 Redis 剩余库存、Pending/DLQ 与 MySQL 订单/库存。
  3. 报告输出至 ${OUT_DIR}/seckill-bench-<runId>.md，原始请求明细输出至 ${OUT_DIR}/seckill-bench-<runId>.csv。
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --base-url) BASE_URL="${2:-}"; shift 2 ;;
    --voucher-id) VOUCHER_ID="${2:-}"; shift 2 ;;
    --tokens-file) TOKENS_FILE="${2:-}"; shift 2 ;;
    --concurrency) CONCURRENCY="${2:-}"; shift 2 ;;
    --requests) REQUESTS="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage; exit 2 ;;
  esac
done

if [[ -z "$VOUCHER_ID" || -z "$TOKENS_FILE" || ! -f "$TOKENS_FILE" ]]; then
  echo "错误：必须指定有效 VOUCHER_ID 与存在的 TOKENS_FILE" >&2
  usage
  exit 2
fi

mkdir -p "$OUT_DIR"
RAW_CSV="${OUT_DIR}/${RUN_ID}.csv"
REPORT_MD="${OUT_DIR}/${RUN_ID}.md"

BEFORE_REDIS_STOCK="$(redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DB" GET "seckill:stock:${VOUCHER_ID}" || echo "NA")"
BEFORE_DB_STOCK="$(mysql --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" --password="$MYSQL_PASSWORD" -N -B "$MYSQL_DB" -e "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=${VOUCHER_ID};" 2>/dev/null || echo "NA")"
BEFORE_DB_ORDERS="$(mysql --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" --password="$MYSQL_PASSWORD" -N -B "$MYSQL_DB" -e "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=${VOUCHER_ID};" 2>/dev/null || echo "NA")"

echo "idx,http_code,latency_ms,success,error_msg,order_id" > "$RAW_CSV"
START_MS=$(python3 - <<'PY'
import time
print(int(time.time() * 1000))
PY
)

python3 - "$BASE_URL" "$VOUCHER_ID" "$TOKENS_FILE" "$CONCURRENCY" "$REQUESTS" "$RAW_CSV" <<'PY'
import concurrent.futures
import csv
import json
import sys
import time
import urllib.request
import urllib.error

base_url, voucher_id, tokens_file, conc, reqs, out_csv = (
    sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5]), sys.argv[6]
)
with open(tokens_file, 'r', encoding='utf-8') as f:
    tokens = [line.strip() for line in f if line.strip()]
if not tokens:
    raise SystemExit("TOKENS_FILE 为空")

url = f"{base_url.rstrip('/')}/voucher-order/seckill/{voucher_id}"

def fire(i):
    tok = tokens[i % len(tokens)]
    req = urllib.request.Request(url, method='POST', headers={'authorization': tok})
    t0 = time.perf_counter()
    http_code = 0
    success = False
    err_msg = ''
    order_id = ''
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            http_code = resp.status
            body = json.loads(resp.read().decode('utf-8'))
            success = bool(body.get('success'))
            err_msg = str(body.get('errorMsg') or '')
            order_id = str(body.get('data') or '') if success else ''
    except urllib.error.HTTPError as e:
        http_code = e.code
        err_msg = f"HTTP_{e.code}"
    except Exception as e:
        err_msg = str(e)
    latency_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return [i, http_code, latency_ms, success, err_msg, order_id]

with concurrent.futures.ThreadPoolExecutor(max_workers=conc) as pool:
    rows = list(pool.map(fire, range(reqs)))

with open(out_csv, 'a', newline='', encoding='utf-8') as f:
    csv.writer(f).writerows(rows)
PY

END_MS=$(python3 - <<'PY'
import time
print(int(time.time() * 1000))
PY
)

sleep 2

AFTER_REDIS_STOCK="$(redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DB" GET "seckill:stock:${VOUCHER_ID}" || echo "NA")"
PENDING_SUMMARY="$(redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DB" XPENDING "stream.orders" "g1" || echo "NA")"
DLQ_LEN="$(redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DB" XLEN "stream.orders.dlq" || echo "NA")"
AFTER_DB_STOCK="$(mysql --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" --password="$MYSQL_PASSWORD" -N -B "$MYSQL_DB" -e "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=${VOUCHER_ID};" 2>/dev/null || echo "NA")"
AFTER_DB_ORDERS="$(mysql --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" --password="$MYSQL_PASSWORD" -N -B "$MYSQL_DB" -e "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=${VOUCHER_ID};" 2>/dev/null || echo "NA")"

python3 - "$RAW_CSV" "$REPORT_MD" "$RUN_ID" "$BASE_URL" "$VOUCHER_ID" "$CONCURRENCY" "$REQUESTS" "$((END_MS - START_MS))" "$BEFORE_REDIS_STOCK" "$AFTER_REDIS_STOCK" "$BEFORE_DB_STOCK" "$AFTER_DB_STOCK" "$BEFORE_DB_ORDERS" "$AFTER_DB_ORDERS" "$DLQ_LEN" "$PENDING_SUMMARY" <<'PY'
import csv, math, sys

(raw_csv, report_md, run_id, base_url, vid, conc, reqs, elapsed_ms,
 b_rs, a_rs, b_ds, a_ds, b_do, a_do, dlq_len, pending_sum) = sys.argv[1:]

rows = list(csv.DictReader(open(raw_csv, encoding='utf-8')))
latencies = sorted(float(r['latency_ms']) for r in rows)
accepted = sum(1 for r in rows if r['success'] == 'True')
http_errors = sum(1 for r in rows if r['http_code'] != '200')
biz_rejected = len(rows) - accepted - http_errors

def pct(arr, p):
    if not arr:
        return 0.0
    idx = min(len(arr) - 1, max(0, math.ceil(len(arr) * p) - 1))
    return arr[idx]

sec = max(float(elapsed_ms) / 1000.0, 0.001)
tps = round(len(rows) / sec, 2)

with open(report_md, 'w', encoding='utf-8') as f:
    f.write(f"# 秒杀并发与对账记录 ({run_id})\n\n")
    f.write(f"- 目标地址: `{base_url}` | 券 ID: `{vid}` | 并发: `{conc}` | 总请求: `{reqs}` | 总耗时: `{elapsed_ms} ms`\n")
    f.write(f"- 原始记录: `{raw_csv}`\n\n")
    f.write("## 受理与延迟指标\n\n")
    f.write("| 指标 | 实测值 |\n|---|---|\n")
    f.write(f"| 请求吞吐 | {tps} req/s |\n")
    f.write(f"| 受理成功数 (A) | {accepted} |\n")
    f.write(f"| 业务拒绝数 | {biz_rejected} |\n")
    f.write(f"| HTTP/网络异常数 | {http_errors} |\n")
    f.write(f"| 受理 P50 | {pct(latencies, 0.50)} ms |\n")
    f.write(f"| 受理 P95 | {pct(latencies, 0.95)} ms |\n")
    f.write(f"| 受理 P99 | {pct(latencies, 0.99)} ms |\n\n")
    f.write("## 库存与订单对账\n\n")
    f.write("| 核对项 | 压测前 | 压测后 |\n|---|---|---|\n")
    f.write(f"| Redis 剩余库存 | {b_rs} | {a_rs} |\n")
    f.write(f"| MySQL 剩余库存 | {b_ds} | {a_ds} |\n")
    f.write(f"| MySQL 订单数 | {b_do} | {a_do} |\n")
    f.write(f"| DLQ 长度 | - | {dlq_len} |\n\n")
    f.write(f"Pending 摘要: `{pending_sum}`\n")
PY

echo "压测报告已生成: ${REPORT_MD}"
