#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
START_DOCKER=0
CONTAINER_NAME=""

usage() {
  cat <<'EOF'
Usage: scripts/test-mysql-timeout.sh [--docker] [-- <gradle args>]

Without --docker, uses AIWATCH_TEST_MYSQL_URL (default: jdbc:mysql://127.0.0.1:3306/am?...).
With --docker, starts a temporary MySQL 8 container, runs the test, and removes the container.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --docker)
      START_DOCKER=1
      shift
      ;;
    --)
      shift
      break
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      break
      ;;
  esac
done

if [[ $START_DOCKER == 1 ]]; then
  if ! command -v docker >/dev/null 2>&1; then
    echo "docker is required for --docker" >&2
    exit 1
  fi
  CONTAINER_NAME="aiwatch-mysql-timeout-test-$$"
  docker run -d --rm \
    --name "$CONTAINER_NAME" \
    -p 127.0.0.1:0:3306 \
    -e MYSQL_ROOT_PASSWORD=root \
    -e MYSQL_DATABASE=am \
    -e MYSQL_USER=am \
    -e MYSQL_PASSWORD=am \
    -v "$ROOT/server/src/main/resources/sql/schema.sql:/docker-entrypoint-initdb.d/schema.sql:ro" \
    mysql:8.0 >/dev/null
  cleanup() {
    docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
  }
  trap cleanup EXIT

  ready=0
  for _ in $(seq 1 90); do
    if docker exec "$CONTAINER_NAME" mysql -uam -pam -e 'SELECT 1' am >/dev/null 2>&1; then
      ready=1
      break
    fi
    sleep 1
  done
  if [[ $ready != 1 ]]; then
    docker logs "$CONTAINER_NAME" >&2 || true
    echo "MySQL did not become ready" >&2
    exit 1
  fi
  HOST_PORT="$(docker port "$CONTAINER_NAME" 3306/tcp | head -n1 | sed 's/.*://')"
  export AIWATCH_TEST_MYSQL_URL="jdbc:mysql://127.0.0.1:${HOST_PORT}/am?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
  # 给 Docker 端口转发与 MySQL 初始化一点稳定时间；mysql 查询成功已覆盖数据库/账号/ schema 就绪。
  sleep 2
fi

export AIWATCH_TEST_MYSQL_URL="${AIWATCH_TEST_MYSQL_URL:-jdbc:mysql://127.0.0.1:3306/am?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai}"
cd "$ROOT/server"
./gradlew mysqlTimeoutIntegrationTest "$@"
