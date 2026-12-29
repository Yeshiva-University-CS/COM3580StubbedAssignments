#!/usr/bin/env bash
# ==============================================================================
# devpulse-env.sh — Cross-platform Podman Compose lifecycle script for DevPulse
#
# Expected companion file: compose.yaml in the same directory as this script
# (override via COMPOSE_FILE=/path/to/compose.yaml).
#
# Usage:
#   ./devpulse-env.sh vm-setup          One-time macOS/Hyper-V VM init & >=4GB check
#   ./devpulse-env.sh up                Cleanly reset/remove prior DevPulse containers,
#                                       start fresh Redis & Neo4j, and wait until ready
#   ./devpulse-env.sh down              Stop containers AND delete anonymous /data volumes
#   ./devpulse-env.sh reset             Alias for 'up' (full clean slate)
#   ./devpulse-env.sh check             Verify Redis config and Neo4j Bolt connectivity
#   ./devpulse-env.sh status            Show container status
#   ./devpulse-env.sh logs [redis|neo4j] Follow container logs (default: both)
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-${SCRIPT_DIR}/compose.yaml}"
COMPOSE_PROJECT="${COMPOSE_PROJECT:-devpulse}"

REDIS_CONTAINER="devpulse-redis"
NEO4J_CONTAINER="devpulse-neo4j"

# Prefer podman-compose over a stale docker-compose binary when installed,
# unless the caller explicitly configured PODMAN_COMPOSE_PROVIDER.
if [[ -z "${PODMAN_COMPOSE_PROVIDER:-}" ]] && command -v podman-compose >/dev/null 2>&1; then
  export PODMAN_COMPOSE_PROVIDER="podman-compose"
fi
export PODMAN_COMPOSE_WARNING_LOGS="${PODMAN_COMPOSE_WARNING_LOGS:-false}"

# Target VM memory for macOS/Hyper-V Podman machines (MB) and the minimum
# guest-reported MemTotal (MiB) we expect inside the engine. A 4096 MB VM
# reports ~3850-3950 MiB to Linux after kernel reservation, so 3500 MiB avoids
# false warnings while still catching default 2048 MB VMs.
MIN_VM_MEM_MB=4096
MIN_VM_CPUS=2
MIN_GUEST_MEM_MIB=3500

REDIS_WAIT_ATTEMPTS=15
REDIS_WAIT_SLEEP=1
NEO4J_WAIT_ATTEMPTS=45
NEO4J_WAIT_SLEEP=2

# ------------------------------------------------------------------------------
# Helper functions
# ------------------------------------------------------------------------------

die() {
  echo "ERROR: $*" >&2
  exit 1
}

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "Required command '$1' not found in PATH."
}

require_compose_file() {
  [[ -f "$COMPOSE_FILE" ]] || die "Compose file not found: $COMPOSE_FILE"
}

is_linux() {
  [[ "$(uname -s)" == "Linux" ]]
}

compose() {
  podman compose -p "$COMPOSE_PROJECT" -f "$COMPOSE_FILE" "$@"
}

# Returns the default Podman machine name (with Podman's trailing '*' stripped),
# or empty string if no machine exists.
default_vm_name() {
  local line
  # Prefer the starred default machine if one exists; otherwise take the first listed.
  # Strip \r so Windows Git Bash / MSYS2 output from podman.exe parses cleanly.
  line="$(podman machine ls --format '{{.Name}}' 2>/dev/null | tr -d '\r' | grep '\*$' | head -n 1 || true)"
  if [[ -z "$line" ]]; then
    line="$(podman machine ls --format '{{.Name}}' 2>/dev/null | tr -d '\r' | head -n 1 || true)"
  fi
  echo "${line%\*}"
}

# Checks whether the compose provider (podman-compose or docker-compose) works.
check_compose_provider() {
  if ! podman compose version >/dev/null 2>&1; then
    die "'podman compose' failed. Install a compose provider (e.g., podman-compose or Podman Desktop's compose plugin)."
  fi
}

# Ensures the Podman engine is reachable (starting the default VM if stopped on
# macOS/Windows) and checks that the engine has enough RAM for Redis + Neo4j.
ensure_podman_ready() {
  require_cmd podman

  if ! podman info >/dev/null 2>&1; then
    if is_linux; then
      die "Cannot reach Podman on Linux. Verify your Podman installation with 'podman info'."
    fi

    local vm
    vm="$(default_vm_name)"
    if [[ -z "$vm" ]]; then
      die "No Podman machine exists yet. Run: $0 vm-setup"
    fi

    echo "==> Podman machine '${vm}' is stopped; starting it..."
    podman machine start "$vm"
  fi

  # Warn if the container engine has less than MIN_GUEST_MEM_MIB RAM (e.g. a
  # default 2 GB Podman VM will OOM-kill Neo4j during graph benchmarks).
  local mem_bytes mem_mib
  mem_bytes="$(podman info --format '{{.Host.MemTotal}}' 2>/dev/null | tr -d '\r' || true)"
  if [[ "$mem_bytes" =~ ^[0-9]+$ ]]; then
    mem_mib=$(( mem_bytes / 1024 / 1024 ))
    if (( mem_mib < MIN_GUEST_MEM_MIB )); then
      echo "WARNING: Podman engine reports only ${mem_mib} MiB RAM (< ${MIN_GUEST_MEM_MIB} MiB)." >&2
      echo "         Neo4j may be OOM-killed. On macOS/Hyper-V run: $0 vm-setup" >&2
      echo "         On Windows WSL2, raise memory in %USERPROFILE%\\.wslconfig." >&2
    fi
  else
    echo "NOTE: Could not parse Podman MemTotal ('${mem_bytes}'); skipping RAM floor check." >&2
  fi
}

# Stops and removes all containers and anonymous volumes belonging to this
# assignment, without touching unrelated containers on the host/VM.
cleanup_assignment_containers() {
  # 1. Discover all assignment containers FIRST (known names + any compose-labeled
  #    or devpulse-prefixed stragglers) BEFORE calling compose down, because Python
  #    podman-compose's 'down -v' omits '-v' on 'podman rm' and detaches anonymous
  #    image volumes (/data) as orphans if it removes the containers first.
  local name_re="^([0-9a-f]+_)?${COMPOSE_PROJECT}[-_]"
  local target_cids cid cname
  target_cids="$(
    {
      for cname in "$REDIS_CONTAINER" "$NEO4J_CONTAINER"; do
        podman inspect --type container --format '{{.Id}}' "$cname" 2>/dev/null || true
      done
      podman ps -a --filter "label=com.docker.compose.project=${COMPOSE_PROJECT}" --format '{{.ID}}' 2>/dev/null || true
      podman ps -a --filter "label=io.podman.compose.project=${COMPOSE_PROJECT}" --format '{{.ID}}' 2>/dev/null || true
      podman ps -a --format '{{.ID}} {{.Names}}' 2>/dev/null | tr -d '\r' | while IFS=' ' read -r cid cname; do
        cname="${cname#/}"
        if [[ "$cname" =~ $name_re ]]; then
          printf '%s\n' "$cid"
        fi
      done
    } | tr -d '\r' | awk 'NF' | sort -u
  )"

  # 2. Record 64-hex anonymous volumes mounted on those containers, then force-remove
  #    the containers with -fv so Podman deletes their anonymous volumes directly.
  local anon_vols=""
  if [[ -n "$target_cids" ]]; then
    anon_vols="$(
      while IFS= read -r cid; do
        [[ -n "$cid" ]] || continue
        podman inspect --type container "$cid" \
          --format '{{range .Mounts}}{{if eq .Type "volume"}}{{println .Name}}{{end}}{{end}}' 2>/dev/null || true
      done <<< "$target_cids" | tr -d '\r' | grep -E '^[0-9a-f]{64}$' | sort -u || true
    )"

    while IFS= read -r cid; do
      [[ -n "$cid" ]] && podman rm -fv --ignore "$cid" >/dev/null 2>&1 || true
    done <<< "$target_cids"
  fi

  # 3. Clean up compose pod/network metadata (suppressing harmless cold-start
  #    'no such container/pod' noise from podman-compose).
  if [[ -f "$COMPOSE_FILE" ]] && podman compose version >/dev/null 2>&1; then
    compose down -v >/dev/null 2>&1 || true
  fi
  podman pod rm -f --ignore "pod_${COMPOSE_PROJECT}" >/dev/null 2>&1 || true
  podman network rm -f "${COMPOSE_PROJECT}_default" >/dev/null 2>&1 || true

  # 4. Belt-and-suspenders: delete any captured anonymous volumes that survived rm -fv.
  if [[ -n "$anon_vols" ]]; then
    local vol
    while IFS= read -r vol; do
      [[ -n "$vol" ]] && podman volume rm -f "$vol" >/dev/null 2>&1 || true
    done <<< "$anon_vols"
  fi
}

# ------------------------------------------------------------------------------
# Subcommands
# ------------------------------------------------------------------------------

cmd_vm_setup() {
  require_cmd podman

  if is_linux; then
    echo "==> Native Linux detected; no Podman machine VM is needed."
    return 0
  fi

  local vm
  vm="$(default_vm_name)"

  # Case 1: Fresh install — initialize a new VM with at least 4 GB RAM.
  if [[ -z "$vm" ]]; then
    echo "==> Initializing default Podman machine (${MIN_VM_MEM_MB} MB RAM, ${MIN_VM_CPUS} CPUs)..."
    # Note: on Windows WSL2, --memory/--cpus are ignored or unsupported by the WSL provider;
    # fall back to plain init if needed.
    if ! podman machine init --memory "$MIN_VM_MEM_MB" --cpus "$MIN_VM_CPUS"; then
      echo "NOTE: Provider rejected --memory/--cpus (normal on Windows WSL2). Retrying plain init..." >&2
      podman machine init
    fi
    podman machine start
    echo "==> Podman machine initialized and started."
    return 0
  fi

  # Case 2: Existing VM — inspect current memory so we NEVER shrink a larger VM
  # and NEVER unnecessarily bounce a VM that already meets the requirement.
  local cur_mem vm_type
  vm_type="$(podman machine inspect "$vm" --format '{{.VMType}}' 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]' || true)"
  cur_mem="$(podman machine inspect "$vm" --format '{{.Resources.Memory}}' 2>/dev/null | tr -d '\r' || true)"

  if [[ "$vm_type" == "wsl" ]]; then
    echo "==> Windows WSL2 Podman machine '${vm}' detected."
    echo "    WSL2 memory is managed via %USERPROFILE%\\.wslconfig (not 'podman machine set --memory')."
    podman machine start "$vm" 2>/dev/null || true
    return 0
  fi

  if [[ "$cur_mem" =~ ^[0-9]+$ ]]; then
    if (( cur_mem >= MIN_VM_MEM_MB )); then
      echo "==> Podman machine '${vm}' already has ${cur_mem} MB RAM (>= ${MIN_VM_MEM_MB} MB). No resize needed."
      if ! podman info >/dev/null 2>&1; then
        podman machine start "$vm"
      fi
      return 0
    fi
    echo "==> Podman machine '${vm}' has ${cur_mem} MB RAM (< ${MIN_VM_MEM_MB} MB)."
  else
    echo "==> Could not determine current RAM for '${vm}' ('${cur_mem}'); attempting to set ${MIN_VM_MEM_MB} MB."
  fi

  echo "==> Stopping '${vm}' (this stops any containers currently running inside it), resizing to ${MIN_VM_MEM_MB} MB, and restarting..."
  podman machine stop "$vm" || true
  podman machine set --memory "$MIN_VM_MEM_MB" "$vm"
  podman machine start "$vm"
  echo "==> Podman machine '${vm}' is running with ${MIN_VM_MEM_MB} MB RAM."
}

cmd_check() {
  require_cmd podman

  echo "==> Waiting for Redis (${REDIS_CONTAINER})..."
  local i ping_out=""
  for i in $(seq 1 "$REDIS_WAIT_ATTEMPTS"); do
    if ping_out="$(podman exec "$REDIS_CONTAINER" redis-cli PING 2>/dev/null | tr -d '\r')" && [[ "$ping_out" == "PONG" ]]; then
      break
    fi
    sleep "$REDIS_WAIT_SLEEP"
  done
  if [[ "$ping_out" != "PONG" ]]; then
    die "Redis did not respond with PONG within $((REDIS_WAIT_ATTEMPTS * REDIS_WAIT_SLEEP))s. Run: $0 logs redis"
  fi

  local maxmem policy
  maxmem="$(podman exec "$REDIS_CONTAINER" redis-cli --raw CONFIG GET maxmemory | tr -d '\r' | tail -n 1)"
  policy="$(podman exec "$REDIS_CONTAINER" redis-cli --raw CONFIG GET maxmemory-policy | tr -d '\r' | tail -n 1)"
  echo "    PING=${ping_out}, maxmemory=${maxmem}, maxmemory-policy=${policy}"
  if ! [[ "$maxmem" =~ ^[0-9]+$ ]] || (( maxmem <= 0 )); then
    die "Redis maxmemory is not configured (> 0); got '${maxmem}'."
  fi
  if [[ "$policy" != "noeviction" ]]; then
    die "Redis maxmemory-policy must be 'noeviction'; got '${policy}'."
  fi

  echo "==> Waiting for Neo4j Bolt (${NEO4J_CONTAINER})..."
  local neo4j_out
  for i in $(seq 1 "$NEO4J_WAIT_ATTEMPTS"); do
    if neo4j_out="$(podman exec "$NEO4J_CONTAINER" cypher-shell "RETURN 'NEO4J_OK' AS status;" 2>/dev/null)"; then
      printf '%s\n' "$neo4j_out"
      echo "==> Ready: Redis on redis://127.0.0.1:6379 | Neo4j Bolt on bolt://127.0.0.1:7687 | Browser on http://localhost:7474"
      return 0
    fi
    sleep "$NEO4J_WAIT_SLEEP"
  done

  die "Neo4j did not become ready within $((NEO4J_WAIT_ATTEMPTS * NEO4J_WAIT_SLEEP))s. Run: $0 logs neo4j"
}

cmd_up() {
  require_compose_file
  ensure_podman_ready
  check_compose_provider

  echo "==> Shutting down and removing any previous '${COMPOSE_PROJECT}' containers..."
  cleanup_assignment_containers

  echo "==> Starting fresh DevPulse services from ${COMPOSE_FILE}..."
  compose up -d
  cmd_check
}

cmd_down() {
  require_compose_file
  require_cmd podman
  if ! podman info >/dev/null 2>&1; then
    echo "==> Podman engine is not running; nothing to tear down."
    return 0
  fi

  # CRITICAL: -v removes anonymous volumes declared by the official redis and
  # neo4j images (/data). Without -v, orphaned volumes accumulate on disk and
  # can leak stale state if containers are recreated in place.
  echo "==> Stopping DevPulse services and removing anonymous data volumes..."
  cleanup_assignment_containers
}

cmd_reset() {
  cmd_up
}

cmd_status() {
  require_compose_file
  require_cmd podman
  check_compose_provider

  compose ps
}

cmd_logs() {
  require_compose_file
  require_cmd podman
  check_compose_provider

  local service="${1:-}"
  if [[ -n "$service" ]]; then
    compose logs -f "$service"
  else
    compose logs -f
  fi
}

usage() {
  cat <<EOF
Usage: $(basename "$0") <command> [args]

Commands:
  vm-setup            One-time macOS/Windows VM init or resize to >= ${MIN_VM_MEM_MB} MB RAM
  up                  Remove any prior DevPulse containers/volumes, start fresh Redis + Neo4j, and wait until ready
  down                Stop containers and wipe anonymous /data volumes (-v)
  reset               Alias for 'up' (clean restart with empty Redis and Neo4j state)
  check               Verify Redis maxmemory/noeviction and Neo4j Bolt readiness
  status              Show compose container status
  logs [redis|neo4j]  Tail logs for one service or both
EOF
}

# ------------------------------------------------------------------------------
# Main dispatch
# ------------------------------------------------------------------------------

case "${1:-}" in
  vm-setup) cmd_vm_setup ;;
  up)       cmd_up ;;
  down)     cmd_down ;;
  reset)    cmd_reset ;;
  check)    cmd_check ;;
  status)   cmd_status ;;
  logs)     cmd_logs "${2:-}" ;;
  -h|--help|help|"") usage ;;
  *)        echo "Unknown command: $1" >&2; usage; exit 1 ;;
esac
