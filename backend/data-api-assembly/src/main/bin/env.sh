#!/usr/bin/env bash
# Data API Platform — Centralized runtime environment configuration
# Production secrets MUST be supplied via environment / KMS; no insecure defaults are baked in.

BIN_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export BASE_DIR="$(cd "${BIN_DIR}/.." && pwd)"
export LIB_DIR="${BASE_DIR}/lib"
export CONF_DIR="${BASE_DIR}/conf"
export LOG_DIR="${BASE_DIR}/logs"
export RUN_DIR="${BASE_DIR}/run"

mkdir -p "${LOG_DIR}" "${RUN_DIR}"

# Java executable resolution (requires Java 17+)
if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
  export JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
  export JAVA_BIN="$(command -v java)"
else
  echo "[ERROR] Java 17+ not found. Please set JAVA_HOME or add java to PATH." >&2
  exit 1
fi

# Service ports
export CONTROL_PLANE_PORT="${CONTROL_PLANE_PORT:-8080}"
export DATA_PLANE_PORT="${DATA_PLANE_PORT:-8081}"

# JVM tuning options
export CONTROL_PLANE_JVM_OPTS="${CONTROL_PLANE_JVM_OPTS:--Xms512m -Xmx1024m -XX:+UseG1GC -Dfile.encoding=UTF-8}"
export DATA_PLANE_JVM_OPTS="${DATA_PLANE_JVM_OPTS:--Xms1g -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -Dfile.encoding=UTF-8}"

# Platform MySQL 8.0 metadata & partitioned access_log database
export DATA_API_MYSQL_HOST="${DATA_API_MYSQL_HOST:-127.0.0.1}"
export DATA_API_MYSQL_PORT="${DATA_API_MYSQL_PORT:-13306}"
export DATA_API_MYSQL_DB="${DATA_API_MYSQL_DB:-data_api_platform}"
export DATA_API_MYSQL_USER="${DATA_API_MYSQL_USER:-root}"
export DATA_API_MYSQL_PASSWORD="${DATA_API_MYSQL_PASSWORD:-}"

# Platform Redis 7
export DATA_API_REDIS_HOST="${DATA_API_REDIS_HOST:-127.0.0.1}"
export DATA_API_REDIS_PORT="${DATA_API_REDIS_PORT:-6379}"
export DATA_API_REDIS_PASSWORD="${DATA_API_REDIS_PASSWORD:-}"
export DATA_API_REDIS_DB="${DATA_API_REDIS_DB:-0}"

# Security keys — REQUIRED externally on start (no built-in fallback defaults!)
export DATA_API_AES_KEY_VERSION="${DATA_API_AES_KEY_VERSION:-v1}"
export DATA_API_AES_MASTER_KEY="${DATA_API_AES_MASTER_KEY:-}"
export DATA_API_JWT_SECRET="${DATA_API_JWT_SECRET:-}"
export DATA_API_INIT_ADMIN_PASSWORD="${DATA_API_INIT_ADMIN_PASSWORD:-}"
export DATA_API_GATEWAY_PUBLIC_BASE_URL="${DATA_API_GATEWAY_PUBLIC_BASE_URL:-http://127.0.0.1:8081}"

# Startup / shutdown wait limits (seconds)
export START_WAIT_SECONDS="${START_WAIT_SECONDS:-45}"
export STOP_WAIT_SECONDS="${STOP_WAIT_SECONDS:-30}"

require_production_secrets() {
  local missing=0
  if [ -z "${DATA_API_AES_MASTER_KEY}" ]; then
    echo "[ERROR] DATA_API_AES_MASTER_KEY is required (generate with: openssl rand -base64 32)." >&2
    missing=1
  fi
  if [ -z "${DATA_API_JWT_SECRET}" ] || [ "${#DATA_API_JWT_SECRET}" -lt 32 ]; then
    echo "[ERROR] DATA_API_JWT_SECRET is required and must be >= 32 characters (generate with: openssl rand -hex 32)." >&2
    missing=1
  fi
  if [ "${missing}" -ne 0 ]; then
    exit 1
  fi
}
