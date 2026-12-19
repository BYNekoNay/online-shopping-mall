#!/usr/bin/env bash
# =============================================================================
# 演示环境一键重置脚本（E-3，docs/35 阶段 E）
# -----------------------------------------------------------------------------
# 用法：
#   ./scripts/reset-demo.sh            # Docker 方式（默认，容器 mall-mysql）
#   ./scripts/reset-demo.sh --local    # 本地 MySQL（需 mysql 客户端）
#
# 功能：drop 重建 mall 库 → 导入 V1__init_schema.sql（30 表）→
#       backend/scripts/seed-test-data.sql（三端演示账号/分类/店铺/商品/SKU/订单/
#       促销/优惠券/积分商品/推荐结果等全量演示数据）→
#       触发一次推荐预热（可选 --warmup，调用后端刷新接口）。
# 幂等：可重复执行；演示前执行恢复到干净可演示状态。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SQL_DIR="$ROOT_DIR/backend/src/main/resources/sql"
DATA_SQL="$ROOT_DIR/backend/scripts/seed-test-data.sql"
SCHEMA_SQL="$SQL_DIR/V1__init_schema.sql"
MODE="docker"
WARMUP=""
for arg in "$@"; do
  case "$arg" in
    --local) MODE="local" ;;
    --warmup) WARMUP="warmup" ;;
  esac
done
# 密码允许为空（本地 root 常无密码）；docker 模式未显式指定时默认 root123
MYSQL_PASSWORD="${MYSQL_ROOT_PASSWORD:-}"
if [[ "$MODE" == "docker" && -z "$MYSQL_PASSWORD" ]]; then
  MYSQL_PASSWORD="root123"
fi
MYSQL_DATABASE="${MYSQL_DATABASE:-mall}"
# 第7批 P2-23：库名仅允许安全标识符字符，避免覆盖变量导致 SQL 拼接注入/语法错误
if [[ ! "$MYSQL_DATABASE" =~ ^[A-Za-z0-9_]+$ ]]; then
  echo "[reset-demo] 错误：MYSQL_DATABASE 仅允许字母/数字/下划线: $MYSQL_DATABASE"
  exit 1
fi

if [[ ! -f "$SCHEMA_SQL" || ! -f "$DATA_SQL" ]]; then
  echo "[reset-demo] 错误：找不到 SQL 文件"
  echo "  schema: $SCHEMA_SQL"
  echo "  data  : $DATA_SQL"
  exit 1
fi

echo "======================================================"
echo " 演示环境重置（mode=$MODE, db=$MYSQL_DATABASE）"
echo "======================================================"

# 第7批 P2-23：密码改经 MYSQL_PWD 环境变量传递，不再出现在命令行参数/进程列表
export MYSQL_PWD="$MYSQL_PASSWORD"

run_mysql() {
  # $@ 为附加参数或目标库名；--default-character-set=utf8mb4 防止中文乱码/超长
  if [[ "$MODE" == "local" ]]; then
    mysql --default-character-set=utf8mb4 -uroot "$@"
  else
    docker exec -i -e MYSQL_PWD="$MYSQL_PASSWORD" mall-mysql \
      mysql --default-character-set=utf8mb4 -uroot "$@"
  fi
}

# 第7批 P2-23：V1 与种子文件内含硬编码 `mall` 库名；当 MYSQL_DATABASE 被覆盖时
# 在导入管道中同步替换 CREATE DATABASE / USE，保证建库、建表、种子数据落在同一个库
run_sql_file() {
  local file="$1"
  local db="$2"
  sed -E \
    -e "s/^USE mall;/USE \`${db}\`;/" \
    -e "s/^CREATE DATABASE IF NOT EXISTS mall /CREATE DATABASE IF NOT EXISTS \`${db}\` /" \
    "$file" | run_mysql "$db"
}

echo "[1/4] 重建数据库 $MYSQL_DATABASE ..."
run_mysql <<SQL
DROP DATABASE IF EXISTS \`$MYSQL_DATABASE\`;
CREATE DATABASE \`$MYSQL_DATABASE\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
SQL

echo "[2/4] 导入表结构（V1__init_schema.sql，30 张表）..."
run_sql_file "$SCHEMA_SQL" "$MYSQL_DATABASE"

echo "[3/4] 导入初始化数据（backend/scripts/seed-test-data.sql）..."
run_sql_file "$DATA_SQL" "$MYSQL_DATABASE"

echo "[4/4] 校验表数量..."
TABLE_COUNT="$(run_mysql "$MYSQL_DATABASE" -N -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$MYSQL_DATABASE';")"
echo "  当前表数量: $TABLE_COUNT（预期 30）"

# 可选：推荐预热（调用后端刷新接口，需容器启动）
if [[ "$WARMUP" == "warmup" && -n "${DEMO_ADMIN_TOKEN:-}" ]]; then
  echo "[可选] 触发推荐预热..."
  BACKEND_URL="${BACKEND_URL:-http://localhost:8080}"
  curl -sf -X POST "$BACKEND_URL/api/admin/recommend/refresh" -H "Authorization: Bearer $DEMO_ADMIN_TOKEN" \
    >/dev/null 2>&1 && echo "  推荐预热完成" || echo "  预热跳过（后端未启动或 token 无效，不影响演示）"
else
  if [[ "$WARMUP" == "warmup" ]]; then
    echo "[可选] 预热跳过（未设置 DEMO_ADMIN_TOKEN，不影响演示）"
  fi
fi

echo ""
echo "✅ 演示环境重置完成！"
echo "  管理员: admin / Admin@2026（V1 建表时创建）"
echo "  消费者: testuser / Mall@2026（seed-test-data.sql 创建）"
echo "  商家：merchant_digital / Mall@2026（已通过审核，可直接进商家端）"
echo "  待审核商家：merchant_pending / Mall@2026（管理员审核演示用）"
echo "  浏览器访问: http://localhost（或 docker-compose 配置的端口）"
