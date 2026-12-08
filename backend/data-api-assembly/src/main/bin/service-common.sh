#!/usr/bin/env bash
# Shared service lifecycle helper sourced by control-plane.sh and data-plane.sh

set -euo pipefail

service_is_running() {
  local pid_file="$1"
  if [ -f "${pid_file}" ]; then
    local pid
    pid="$(cat "${pid_file}" 2>/dev/null || true)"
    if [ -n "${pid}" ] && kill -0 "${pid}" 2>/dev/null; then
      return 0
    fi
  fi
  return 1
}

service_start() {
  local name="$1"
  local jar_path="$2"
  local conf_file="$3"
  local jvm_opts="$4"
  local port="$5"
  local health_path="$6"

  local pid_file="${RUN_DIR}/${name}.pid"
  local log_file="${LOG_DIR}/${name}.out"

  if service_is_running "${pid_file}"; then
    echo "[INFO] ${name} is already running (PID=$(cat "${pid_file}"))."
    return 0
  fi

  if [ ! -f "${jar_path}" ]; then
    echo "[ERROR] JAR not found: ${jar_path}" >&2
    exit 1
  fi

  echo "[INFO] Starting ${name} on port ${port}..."
  # shellcheck disable=SC2086
  nohup "${JAVA_BIN}" ${jvm_opts} \
    -Dserver.port="${port}" \
    -jar "${jar_path}" \
    --spring.config.additional-location="optional:file:${conf_file}" \
    >> "${log_file}" 2>&1 < /dev/null &

  local pid=$!
  echo "${pid}" > "${pid_file}"

  local elapsed=0
  local health_url="http://127.0.0.1:${port}${health_path}"
  while [ "${elapsed}" -lt "${START_WAIT_SECONDS}" ]; do
    if ! kill -0 "${pid}" 2>/dev/null; then
      echo "[ERROR] ${name} exited unexpectedly during startup. Check ${log_file}:" >&2
      tail -n 30 "${log_file}" >&2 || true
      rm -f "${pid_file}"
      exit 1
    fi
    if command -v curl >/dev/null 2>&1; then
      if curl -fsS --max-time 2 "${health_url}" >/dev/null 2>&1; then
        echo "[OK] ${name} started successfully (PID=${pid}, health=${health_url})."
        return 0
      fi
    else
      sleep 2
      echo "[OK] ${name} started (PID=${pid}; curl unavailable to verify ${health_url})."
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  echo "[WARN] ${name} (PID=${pid}) did not report healthy within ${START_WAIT_SECONDS}s. Check ${log_file}." >&2
  return 1
}

service_stop() {
  local name="$1"
  local pid_file="${RUN_DIR}/${name}.pid"

  if ! service_is_running "${pid_file}"; then
    rm -f "${pid_file}"
    echo "[INFO] ${name} is not running."
    return 0
  fi

  local pid
  pid="$(cat "${pid_file}")"
  echo "[INFO] Stopping ${name} gracefully (PID=${pid})..."
  kill -TERM "${pid}" 2>/dev/null || true

  local elapsed=0
  while [ "${elapsed}" -lt "${STOP_WAIT_SECONDS}" ]; do
    if ! kill -0 "${pid}" 2>/dev/null; then
      rm -f "${pid_file}"
      echo "[OK] ${name} stopped cleanly."
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  echo "[WARN] ${name} (PID=${pid}) did not stop within ${STOP_WAIT_SECONDS}s; sending SIGKILL..."
  kill -KILL "${pid}" 2>/dev/null || true
  rm -f "${pid_file}"
  echo "[OK] ${name} killed."
}

service_status() {
  local name="$1"
  local port="$2"
  local health_path="$3"
  local pid_file="${RUN_DIR}/${name}.pid"

  if service_is_running "${pid_file}"; then
    local pid
    pid="$(cat "${pid_file}")"
    local health="UNKNOWN"
    if command -v curl >/dev/null 2>&1; then
      if curl -fsS --max-time 2 "http://127.0.0.1:${port}${health_path}" >/dev/null 2>&1; then
        health="UP"
      else
        health="DOWN"
      fi
    fi
    echo "[RUNNING] ${name} (PID=${pid}, port=${port}, probe=${health})"
    return 0
  else
    echo "[STOPPED] ${name}"
    return 1
  fi
}

dispatch_service_command() {
  local action="${1:-}"
  shift || true
  case "${action}" in
    start)   service_start "$@" ;;
    stop)    service_stop "$1" ;;
    restart) service_stop "$1"; service_start "$@" ;;
    status)  service_status "$1" "$5" "$6" ;;
    *)
      echo "Usage: $0 {start|stop|restart|status}" >&2
      exit 2
      ;;
  esac
}
