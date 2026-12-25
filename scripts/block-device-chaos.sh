#!/usr/bin/env bash
set -euo pipefail

# 真实块设备磁盘混沌（ADR-0101 / TD-049 + v7.3.3 M5-P1-05 安全加固）：Linux + root 环境。
# 私有 0700 mktemp 工作目录 + O_NOFOLLOW 独占读写 + loop 设备格式校验 + 严格失败退出。
# 用法：
#   sudo scripts/block-device-chaos.sh setup
#   sudo TIERINGKV_BLOCK_WORKDIR=<dir> scripts/block-device-chaos.sh disk-full|readonly|readwrite|slow|cleanup

CMD="${1:-setup}"
CURRENT_UID="$(id -u)"
SETUP_IN_PROGRESS=0
WORKDIR=""
IMAGE=""
LOOP_STATE=""
MOUNT_DIR=""

validate_private_workdir() {
  local dir="$1"
  if [ -z "$dir" ] || [ -L "$dir" ] || [ ! -d "$dir" ] || [ ! -O "$dir" ]; then
    echo "invalid or untrusted workdir: $dir" >&2
    exit 1
  fi
  local owner mode
  if ! owner=$(stat -c '%u' "$dir"); then
    echo "failed to stat workdir owner: $dir" >&2
    exit 1
  fi
  if ! mode=$(stat -c '%a' "$dir"); then
    echo "failed to stat workdir mode: $dir" >&2
    exit 1
  fi
  if [ "$owner" != "$CURRENT_UID" ] || [ "$mode" != "700" ]; then
    echo "workdir must be owned by uid=$CURRENT_UID with mode 700 (got uid=$owner mode=$mode)" >&2
    exit 1
  fi
}

validate_child_under_workdir() {
  local base="$1"
  local target="$2"
  if [ -L "$target" ]; then
    echo "refusing symlink path: $target" >&2
    exit 1
  fi
  python3 - "$base" "$target" <<'PY'
import os
import sys

base = os.path.realpath(sys.argv[1])
target = os.path.realpath(sys.argv[2])
if os.path.commonpath([base, target]) != base or target == base:
    sys.stderr.write(f"path escapes private workdir: {target}\n")
    sys.exit(1)
PY
}

validate_loop_dev() {
  local dev="$1"
  if [[ ! "$dev" =~ ^/dev/loop[0-9]+$ ]]; then
    echo "invalid loop device path: $dev" >&2
    exit 1
  fi
}

create_image_nofollow() {
  local path="$1"
  python3 - "$path" <<'PY'
import os
import sys

path = sys.argv[1]
flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
fd = os.open(path, flags, 0o600)
try:
    os.ftruncate(fd, 64 * 1024 * 1024)
finally:
    os.close(fd)
PY
}

write_loop_state_nofollow() {
  local path="$1"
  local dev="$2"
  python3 - "$path" "$dev" <<'PY'
import os
import re
import sys

path, dev = sys.argv[1], sys.argv[2]
if not re.fullmatch(r"/dev/loop[0-9]+", dev):
    sys.stderr.write(f"refusing invalid loop device: {dev}\n")
    sys.exit(1)
flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
fd = os.open(path, flags, 0o600)
try:
    os.write(fd, (dev + "\n").encode("ascii"))
    os.fsync(fd)
finally:
    os.close(fd)
PY
}

read_loop_state_nofollow() {
  local path="$1"
  local optional="${2:-required}"
  python3 - "$path" "$optional" <<'PY'
import errno
import os
import re
import stat
import sys

path, mode = sys.argv[1], sys.argv[2]
try:
    st_link = os.lstat(path)
except OSError as exc:
    if mode == "optional" and exc.errno == errno.ENOENT:
        sys.exit(0)
    sys.stderr.write(f"cannot lstat loop state {path}: {exc}\n")
    sys.exit(1)

if stat.S_ISLNK(st_link.st_mode) or not stat.S_ISREG(st_link.st_mode):
    sys.stderr.write(f"refusing non-regular or symlink loop state: {path}\n")
    sys.exit(1)

fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
try:
    st = os.fstat(fd)
    if st.st_uid != os.getuid() or not stat.S_ISREG(st.st_mode):
        sys.stderr.write(f"untrusted loop state owner/type: {path}\n")
        sys.exit(1)
    if (stat.S_IMODE(st.st_mode) & 0o077) != 0:
        sys.stderr.write(f"overly permissive loop state mode: {oct(stat.S_IMODE(st.st_mode))}\n")
        sys.exit(1)
    raw = os.read(fd, 128).decode("ascii", "strict").strip()
finally:
    os.close(fd)

if not re.fullmatch(r"/dev/loop[0-9]+", raw):
    sys.stderr.write(f"invalid loop device content in state file: {raw!r}\n")
    sys.exit(1)
sys.stdout.write(raw)
PY
}

is_regular_nofollow() {
  local path="$1"
  python3 - "$path" <<'PY'
import os, stat, sys
try:
    st = os.lstat(sys.argv[1])
except OSError:
    sys.exit(1)
sys.exit(0 if (not stat.S_ISLNK(st.st_mode) and stat.S_ISREG(st.st_mode)) else 1)
PY
}

cleanup_resources() {
  local failed=0
  if [ -n "$MOUNT_DIR" ] && [ ! -L "$MOUNT_DIR" ] && [ -d "$MOUNT_DIR" ]; then
    if mountpoint -q "$MOUNT_DIR"; then
      if ! umount "$MOUNT_DIR"; then
        echo "failed to umount $MOUNT_DIR" >&2
        failed=1
      fi
    fi
  fi

  if command -v dmsetup >/dev/null 2>&1; then
    if dmsetup info tiering-kv-slow >/dev/null 2>&1; then
      if ! dmsetup remove tiering-kv-slow; then
        echo "failed to remove dmsetup device tiering-kv-slow" >&2
        failed=1
      fi
    fi
  fi

  local loop_dev=""
  if [ -n "$LOOP_STATE" ]; then
    if ! loop_dev=$(read_loop_state_nofollow "$LOOP_STATE" "optional"); then
      echo "failed to read loop state safely during cleanup" >&2
      failed=1
    fi
  fi

  if [ -n "$loop_dev" ]; then
    validate_loop_dev "$loop_dev"
    if [ "$failed" -eq 0 ]; then
      if ! losetup -d "$loop_dev"; then
        echo "failed to detach loop device $loop_dev" >&2
        failed=1
      else
        rm -f "$LOOP_STATE"
      fi
    fi
  elif [ -n "$IMAGE" ] && is_regular_nofollow "$IMAGE"; then
    local attached
    if attached=$(losetup -j "$IMAGE" | cut -d: -f1); then
      if [ -n "$attached" ]; then
        while IFS= read -r dev; do
          [ -z "$dev" ] && continue
          validate_loop_dev "$dev"
          if ! losetup -d "$dev"; then
            echo "failed to detach loop device $dev" >&2
            failed=1
          fi
        done <<< "$attached"
      fi
    else
      echo "failed to query loop devices for $IMAGE" >&2
      failed=1
    fi
  fi

  if [ "$failed" -eq 0 ]; then
    if [ -n "$IMAGE" ] && [ ! -L "$IMAGE" ]; then
      rm -f "$IMAGE"
    fi
    if [ -n "$MOUNT_DIR" ] && [ ! -L "$MOUNT_DIR" ] && [ -d "$MOUNT_DIR" ]; then
      rmdir "$MOUNT_DIR"
    fi
    if [ -n "$WORKDIR" ] && [ ! -L "$WORKDIR" ] && [ -d "$WORKDIR" ]; then
      rmdir "$WORKDIR"
    fi
  fi
  return "$failed"
}

cleanup_on_abort() {
  local rc=$?
  trap - EXIT INT TERM
  if [ "${SETUP_IN_PROGRESS:-0}" -eq 1 ]; then
    cleanup_resources
  fi
  exit "$rc"
}

trap cleanup_on_abort EXIT INT TERM

if [ "$CMD" = "setup" ]; then
  WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/tiering-kv-block.XXXXXXXX")
  chmod 0700 "$WORKDIR"
  validate_private_workdir "$WORKDIR"
  IMAGE="$WORKDIR/block.img"
  LOOP_STATE="$WORKDIR/loop.dev"
  MOUNT_DIR="$WORKDIR/mnt"
else
  WORKDIR="${TIERINGKV_BLOCK_WORKDIR:-}"
  if [ -z "$WORKDIR" ]; then
    echo "TIERINGKV_BLOCK_WORKDIR is required for '$CMD' (run 'setup' first)" >&2
    exit 1
  fi
  validate_private_workdir "$WORKDIR"
  IMAGE="$WORKDIR/block.img"
  LOOP_STATE="$WORKDIR/loop.dev"
  MOUNT_DIR="$WORKDIR/mnt"
fi

case "$CMD" in
  setup)
    SETUP_IN_PROGRESS=1
    create_image_nofollow "$IMAGE"
    LOOP_DEV=$(losetup -f)
    validate_loop_dev "$LOOP_DEV"
    losetup "$LOOP_DEV" "$IMAGE"
    write_loop_state_nofollow "$LOOP_STATE" "$LOOP_DEV"
    # -m 0：保留块归零（ADR-0350 容器级演练修正），确保 ENOSPC 对 root 与非 root 均真实生效
    mkfs.ext4 -q -m 0 "$LOOP_DEV"
    mkdir -m 0700 "$MOUNT_DIR"
    if [ -L "$MOUNT_DIR" ] || [ ! -O "$MOUNT_DIR" ]; then
      echo "untrusted mount directory: $MOUNT_DIR" >&2
      exit 1
    fi
    validate_child_under_workdir "$WORKDIR" "$MOUNT_DIR"
    mount "$LOOP_DEV" "$MOUNT_DIR"
    # 严禁 0777 世界可写；仅授权目标运行属主/组（默认调用者或显式指定的容器 UID:GID）0770 访问
    MOUNT_OWNER="${TIERINGKV_BLOCK_MOUNT_OWNER:-${SUDO_UID:-$CURRENT_UID}:${SUDO_GID:-$(id -g)}}"
    chown "$MOUNT_OWNER" "$MOUNT_DIR"
    chmod 0770 "$MOUNT_DIR"
    SETUP_IN_PROGRESS=0
    echo "TIERINGKV_BLOCK_WORKDIR=$WORKDIR"
    echo "TIERINGKV_BLOCK_MOUNT=$MOUNT_DIR"
    echo "TIERINGKV_BLOCK_DEVICE_READY=true"
    ;;
  disk-full)
    validate_child_under_workdir "$WORKDIR" "$MOUNT_DIR"
    if ! mountpoint -q "$MOUNT_DIR"; then
      echo "mount directory is not mounted: $MOUNT_DIR" >&2
      exit 1
    fi
    DD_RC=0
    DD_OUTPUT=""
    if DD_OUTPUT=$(dd if=/dev/zero of="$MOUNT_DIR/fill.bin" bs=1K 2>&1); then
      echo "disk fill unexpectedly exited 0 without hitting ENOSPC" >&2
      exit 1
    else
      DD_RC=$?
    fi
    if ! AVAIL_BLOCKS=$(stat -f --format=%a "$MOUNT_DIR"); then
      echo "failed to stat available blocks on $MOUNT_DIR" >&2
      exit 1
    fi
    if [[ ! "$AVAIL_BLOCKS" =~ ^[0-9]+$ ]]; then
      echo "unexpected stat output for available blocks: $AVAIL_BLOCKS" >&2
      exit 1
    fi
    if [ "$AVAIL_BLOCKS" -gt 1 ]; then
      echo "disk fill incomplete (dd rc=$DD_RC, free blocks=$AVAIL_BLOCKS): $DD_OUTPUT" >&2
      exit 1
    fi
    echo "TIERINGKV_BLOCK_DISK_FULL=true"
    ;;
  readonly)
    validate_child_under_workdir "$WORKDIR" "$MOUNT_DIR"
    mount -o remount,ro "$MOUNT_DIR"
    ;;
  readwrite)
    validate_child_under_workdir "$WORKDIR" "$MOUNT_DIR"
    mount -o remount,rw "$MOUNT_DIR"
    ;;
  slow)
    LOOP_DEV=$(read_loop_state_nofollow "$LOOP_STATE" "required")
    validate_loop_dev "$LOOP_DEV"
    if ! command -v dmsetup >/dev/null 2>&1; then
      echo "TIERINGKV_BLOCK_SLOW=SKIPPED"
      exit 0
    fi
    dmsetup create tiering-kv-slow --table \
      "0 $(blockdev --getsz "$LOOP_DEV") delay $LOOP_DEV 0 50"
    ;;
  cleanup)
    cleanup_resources
    ;;
  *)
    echo "unknown command: ${CMD}" >&2
    exit 1
    ;;
esac
