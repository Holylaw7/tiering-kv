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

  if [ -n "$_tk_cg_mb" ] && [ "$_tk_cg_mb" -le 1536 ]; then
    # <= 1.5 GiB 容器（512Mi / 1Gi）：自动切 G1GC 紧凑堆防 OOM，彻底免手动调参
    _tk_xms=$((_tk_cg_mb / 16))
    [ "$_tk_xms" -lt 32 ] && _tk_xms=32
    [ "$_tk_xms" -gt 64 ] && _tk_xms=64
    _tk_xmx=$((_tk_cg_mb * 42 / 100))
    [ "$_tk_xmx" -lt 128 ] && _tk_xmx=128
    [ "$_tk_xmx" -gt 640 ] && _tk_xmx=640
    JAVA_OPTS="-XX:+UseG1GC -Xms${_tk_xms}m -Xmx${_tk_xmx}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
  elif [ -n "$_tk_cg_mb" ] && [ "$_tk_cg_mb" -le 3072 ]; then
    # 1.5 GiB ~ 3 GiB 容器（2Gi）：按 46% 限额设 -Xmx，尊重 compact(G1GC) vs standard/perf(ZGC)
    _tk_xmx=$((_tk_cg_mb * 46 / 100))
    case "$_tk_profile_lower" in
      compact|low-memory|low_memory)
        JAVA_OPTS="-XX:+UseG1GC -Xms64m -Xmx${_tk_xmx}m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseZGC -Xms256m -Xmx${_tk_xmx}m -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
    esac
  else
    case "$_tk_profile_lower" in
      compact|low-memory|low_memory)
        JAVA_OPTS="-XX:+UseG1GC -Xms64m -Xmx512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 $_tk_common"
        ;;
      performance|perf)
        JAVA_OPTS="-XX:+UseZGC -Xms512m -Xmx2g -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
      standard|default)
        JAVA_OPTS="-XX:+UseZGC -Xms256m -Xmx1g -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
      *)
        JAVA_OPTS="-XX:+UseZGC -Xms256m -Xmx1g -XX:+ZUncommit -XX:ZUncommitDelay=30 $_tk_common"
        ;;
    esac
  fi
fi
