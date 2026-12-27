#!/bin/sh
# Pure POSIX sh (dash/ash/bash compatible) JVM option resolver with cgroup v2/v1 auto-Xmx
# (Stage 3 ADR-0405 + Stage 3.5 ADR-0406 + Innovation A ADR-0407).
#
# Intended to be sourced (`. /path/to/resolve-jvm-opts.sh "$@"`) so it exports
# MALLOC_ARENA_MAX and populates JAVA_OPTS (only when JAVA_OPTS is unset/empty).
# Supports TIERING_CGROUP_ROOT and TIERING_PROC_CGROUP env overrides for unit tests.

export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"

_tk_profile="${TIERING_PROFILE:-standard}"
_tk_autopilot="${TIERING_MEMORY_AUTOPILOT:-auto}"
_tk_prev=""
for _tk_arg in "$@"; do
  if [ "$_tk_prev" = "--profile" ]; then
    _tk_profile="$_tk_arg"
    _tk_prev=""
  elif [ "$_tk_prev" = "--memory-autopilot" ]; then
    _tk_autopilot="$_tk_arg"
    _tk_prev=""
  elif [ "$_tk_arg" = "--profile" ] || [ "$_tk_arg" = "--memory-autopilot" ]; then
    _tk_prev="$_tk_arg"
  else
    case "$_tk_arg" in
      --profile=*) _tk_profile="${_tk_arg#--profile=}" ;;
      --memory-autopilot=*) _tk_autopilot="${_tk_arg#--memory-autopilot=}" ;;
    esac
    _tk_prev=""
  fi
done

_tk_profile_lower=$(printf '%s' "$_tk_profile" | tr '[:upper:]' '[:lower:]')
_tk_autopilot_lower=$(printf '%s' "$_tk_autopilot" | tr '[:upper:]' '[:lower:]')

_tk_parse_cg_mb() {
  _raw="$1"
  case "$_raw" in
    ''|*[!0-9]*) return 1 ;;
  esac
  # Filter >= 1 PB (16+ digits, e.g. Linux cgroup v1 9223372036854771712) BEFORE arithmetic
  [ "${#_raw}" -gt 15 ] && return 1
  _mb=$((_raw / 1048576))
  [ "$_mb" -ge 128 ] || return 1
  printf '%s' "$_mb"
}

_tk_detect_cg_mb() {
  _cg_root="${TIERING_CGROUP_ROOT:-/sys/fs/cgroup}"
  _proc_cg="${TIERING_PROC_CGROUP:-/proc/self/cgroup}"
  [ -d "$_cg_root" ] || return 1
  _best=0

  if [ -f "$_cg_root/cgroup.controllers" ]; then
    _rel=""
    if [ -r "$_proc_cg" ]; then
      while IFS= read -r _line; do
        case "$_line" in
          0::*) _rel="${_line#0::}"; break ;;
        esac
      done < "$_proc_cg"
    fi
    _rel="${_rel#/}"
    _dir="$_cg_root"
    if [ -n "$_rel" ] && [ -d "$_cg_root/$_rel" ]; then
      _dir="$_cg_root/$_rel"
    fi
    _guard=0
    while [ "$_guard" -lt 32 ]; do
      _guard=$((_guard + 1))
      for _fname in memory.max memory.high; do
        if [ -r "$_dir/$_fname" ]; then
          IFS= read -r _raw < "$_dir/$_fname" 2>/dev/null || _raw=""
          _mb=$(_tk_parse_cg_mb "$_raw" 2>/dev/null || true)
          if [ -n "$_mb" ]; then
            if [ "$_best" -eq 0 ] || [ "$_mb" -lt "$_best" ]; then
              _best="$_mb"
            fi
          fi
        fi
      done
      [ "$_dir" = "$_cg_root" ] && break
      _parent="${_dir%/*}"
      [ -z "$_parent" ] || [ "$_parent" = "$_dir" ] && break
      _dir="$_parent"
    done
  else
    _mroot="$_cg_root/memory"
    [ -d "$_mroot" ] || _mroot="$_cg_root"
    if [ -d "$_mroot" ]; then
      _rel=""
      if [ -r "$_proc_cg" ]; then
        while IFS= read -r _line; do
          case "$_line" in
            *:memory:*|*,memory:*|*:memory,*|*,memory,*) _rel="${_line##*:}"; break ;;
          esac
        done < "$_proc_cg"
      fi
      _rel="${_rel#/}"
      _dir="$_mroot"
      if [ -n "$_rel" ] && [ -f "$_mroot/$_rel/memory.limit_in_bytes" ]; then
        _dir="$_mroot/$_rel"
      fi
      if [ -r "$_dir/memory.limit_in_bytes" ]; then
        IFS= read -r _raw < "$_dir/memory.limit_in_bytes" 2>/dev/null || _raw=""
        _mb=$(_tk_parse_cg_mb "$_raw" 2>/dev/null || true)
        [ -n "$_mb" ] && _best="$_mb"
      fi
      if [ -r "$_dir/memory.stat" ]; then
        while IFS=' ' read -r _k _v; do
          if [ "$_k" = "hierarchical_memory_limit" ]; then
            _mb=$(_tk_parse_cg_mb "$_v" 2>/dev/null || true)
            if [ -n "$_mb" ]; then
              if [ "$_best" -eq 0 ] || [ "$_mb" -lt "$_best" ]; then
                _best="$_mb"
              fi
            fi
            break
          fi
        done < "$_dir/memory.stat"
      fi
    fi
  fi

  [ "$_best" -gt 0 ] && printf '%s' "$_best"
}

if [ -z "${JAVA_OPTS:-}" ]; then
  _tk_common="-Djdk.nio.maxCachedBufferSize=262144 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"
  _tk_cg_mb=""
  if [ "$_tk_autopilot_lower" != "off" ]; then
    _tk_cg_mb=$(_tk_detect_cg_mb 2>/dev/null || true)
  fi

  # v7.3.4 双账本预算红线（OD-6=A）：
  # 严格约束 -Xmx + 堆外 BlockCache + -XX:MaxDirectMemorySize <= 容器内存限额 75%：
  #   - <= 4 GiB 小机默认 G1GC（仅显式 --profile performance 在 >1.5 GiB 时启用分代 ZGC）；
  #   - >= 8 GiB 大内存低延迟场景默认启用 Java 25 分代 ZGC（-XX:+UseZGC）。
  if [ -n "$_tk_cg_mb" ] && [ "$_tk_cg_mb" -le 1536 ]; then
    # <= 1.5 GiB 容器（512Mi / 1Gi）：G1GC 紧凑堆 + 显式 MaxDirectMemorySize（总预算 <= 75%）
    _tk_xms=$((_tk_cg_mb / 16))
    [ "$_tk_xms" -lt 32 ] && _tk_xms=32
    [ "$_tk_xms" -gt 64 ] && _tk_xms=64
    _tk_xmx=$((_tk_cg_mb * 42 / 100))
    [ "$_tk_xmx" -lt 128 ] && _tk_xmx=128
    [ "$_tk_xmx" -gt 640 ] && _tk_xmx=640
    _tk_direct=$((_tk_cg_mb * 24 / 100))
    [ "$_tk_direct" -lt 96 ] && _tk_direct=96
    [ "$_tk_direct" -gt 360 ] && _tk_direct=360
    JAVA_OPTS="-XX:+UseG1GC -Xms${_tk_xms}m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
  elif [ -n "$_tk_cg_mb" ] && [ "$_tk_cg_mb" -le 4096 ]; then
    # 1.5 GiB ~ 4 GiB 小机（2Gi / 4Gi）：默认 G1GC；显式 performance 使用分代 ZGC；总预算 <= 75%
    _tk_xmx=$((_tk_cg_mb * 45 / 100))
    _tk_direct=$((_tk_cg_mb * 22 / 100))
    [ "$_tk_direct" -lt 256 ] && _tk_direct=256
    case "$_tk_profile_lower" in
      performance|perf)
        JAVA_OPTS="-XX:+UseZGC -Xms256m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseG1GC -Xms128m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
    esac
  elif [ -n "$_tk_cg_mb" ] && [ "$_tk_cg_mb" -lt 8192 ]; then
    # 4 GiB ~ 8 GiB 中型容器：默认 G1GC，performance 启用分代 ZGC；总预算 <= 75%
    _tk_xmx=$((_tk_cg_mb * 46 / 100))
    _tk_direct=$((_tk_cg_mb * 19 / 100))
    [ "$_tk_direct" -gt 1536 ] && _tk_direct=1536
    case "$_tk_profile_lower" in
      performance|perf)
        JAVA_OPTS="-XX:+UseZGC -Xms512m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseG1GC -Xms256m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
    esac
  elif [ -n "$_tk_cg_mb" ]; then
    # >= 8 GiB 低延迟容器：默认 Java 25 分代 ZGC（compact 仍保留 G1GC）；总预算 <= 75%
    _tk_xmx=$((_tk_cg_mb * 50 / 100))
    [ "$_tk_xmx" -gt 8192 ] && _tk_xmx=8192
    _tk_direct=$((_tk_cg_mb * 18 / 100))
    [ "$_tk_direct" -lt 512 ] && _tk_direct=512
    [ "$_tk_direct" -gt 2048 ] && _tk_direct=2048
    case "$_tk_profile_lower" in
      compact|low-memory|low_memory)
        JAVA_OPTS="-XX:+UseG1GC -Xms256m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseZGC -Xms512m -Xmx${_tk_xmx}m -XX:MaxDirectMemorySize=${_tk_direct}m -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
    esac
  else
    # 无有限 cgroup 限额（物理机/裸机）：compact/standard 默认 G1GC，performance 启用 Java 25 分代 ZGC
    case "$_tk_profile_lower" in
      compact|low-memory|low_memory)
        JAVA_OPTS="-XX:+UseG1GC -Xms64m -Xmx512m -XX:MaxDirectMemorySize=256m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
      performance|perf)
        JAVA_OPTS="-XX:+UseZGC -Xms512m -Xmx2g -XX:MaxDirectMemorySize=1g -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseG1GC -Xms256m -Xmx1g -XX:MaxDirectMemorySize=512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
    esac
  fi
fi
