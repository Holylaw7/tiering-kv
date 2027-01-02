#!/usr/bin/env bash
set -euo pipefail

# Maven 多模块与 CI / Dockerfile 同步防漏检门禁（Bash 3.2+ 兼容，零临时文件）：
#   R1: 根 pom.xml <modules> == 直接子目录 */pom.xml（无缺失/多余/重复）
#   R2: .github/workflows/test.yml 每处 mvn -pl/--projects 清单 == 根模块去掉唯一排除项 console-server，
#       且必须至少覆盖 1 处 JaCoCo check 与 1 处 SpotBugs check
#   R3: deploy/Dockerfile 与 deploy/Dockerfile.operator 的 COPY <mod>/pom.xml == 根全部模块（无排除/无重复）
#   R4: .github/workflows/release.yml 接入 module-sync-check.sh、tag==v<revision> 强校验、
#       mvn package 产出全部 shaded 模块 JAR 并纳入 checksums.sha256，且 Release 资产交付 tiering-agent-memory shaded JAR
#
# 退出码：
#   0 = 全部一致
#   1 = 发现至少一处集合漂移或重复
#   2 = 必需文件缺失、关键结构解析失败或未找到目标 -pl 命令（Fail-Closed，绝不静默通过）

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="${TIERINGKV_REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}"

ROOT_POM="${ROOT}/pom.xml"
TEST_YML="${ROOT}/.github/workflows/test.yml"
RELEASE_YML="${ROOT}/.github/workflows/release.yml"
DOCKERFILE_CORE="${ROOT}/deploy/Dockerfile"
DOCKERFILE_OP="${ROOT}/deploy/Dockerfile.operator"
KERNEL_PL_EXCLUSION="console-server"

DRIFT_COUNT=0

fatal() {
  echo "module-sync-check: FATAL: $*" >&2
  exit 2
}

drift() {
  echo "module-sync-check: DRIFT: $*" >&2
  DRIFT_COUNT=$((DRIFT_COUNT + 1))
}

for req in "$ROOT_POM" "$TEST_YML" "$RELEASE_YML" "$DOCKERFILE_CORE" "$DOCKERFILE_OP"; do
  if [ ! -f "$req" ]; then
    fatal "required file missing: ${req}"
  fi
done

# 规范化文本行：去 CR、去首尾空白、去空行
normalize_lines() {
  tr -d '\r' | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' | awk 'NF > 0'
}

join_csv() {
  awk 'NF > 0 { if (n++) printf ","; printf "%s", $0 } END { if (n) printf "\n" }'
}

# 比较两个已排序去重集合（参数1=标签，参数2=期望集合文本，参数3=实际集合文本）
compare_sets() {
  label="$1"
  expected_sorted="$2"
  actual_sorted="$3"

  missing="$(EXPECTED_LIST="$expected_sorted" ACTUAL_LIST="$actual_sorted" awk '
    BEGIN {
      n_act = split(ENVIRON["ACTUAL_LIST"], act_arr, "\n")
      for (i = 1; i <= n_act; i++) {
        if (length(act_arr[i]) > 0) actual[act_arr[i]] = 1
      }
      n_exp = split(ENVIRON["EXPECTED_LIST"], exp_arr, "\n")
      for (i = 1; i <= n_exp; i++) {
        if (length(exp_arr[i]) > 0 && !(exp_arr[i] in actual)) print exp_arr[i]
      }
    }
  ')"
  extra="$(EXPECTED_LIST="$expected_sorted" ACTUAL_LIST="$actual_sorted" awk '
    BEGIN {
      n_exp = split(ENVIRON["EXPECTED_LIST"], exp_arr, "\n")
      for (i = 1; i <= n_exp; i++) {
        if (length(exp_arr[i]) > 0) expected[exp_arr[i]] = 1
      }
      n_act = split(ENVIRON["ACTUAL_LIST"], act_arr, "\n")
      for (i = 1; i <= n_act; i++) {
        if (length(act_arr[i]) > 0 && !(act_arr[i] in expected)) print act_arr[i]
      }
    }
  ')"

  if [ -n "$missing" ] || [ -n "$extra" ]; then
    missing_csv="$(printf '%s\n' "$missing" | join_csv)"
    extra_csv="$(printf '%s\n' "$extra" | join_csv)"
    drift "${label} mismatch (missing=[${missing_csv:-none}] extra=[${extra_csv:-none}])"
  fi
}

check_duplicates() {
  label="$1"
  raw_list="$2"
  dups="$(printf '%s\n' "$raw_list" | awk 'NF>0' | sort | uniq -d | join_csv)"
  if [ -n "$dups" ]; then
    drift "${label} contains duplicate module(s): [${dups}]"
  fi
}

# ==================== R1: 根 pom.xml <modules> <-> 直接子目录 */pom.xml ====================

ROOT_MODULES_RAW="$(awk '
  {
    line = $0
    gsub(/\r/, "", line)
    if (in_comment) {
      if (match(line, /-->/)) {
        line = substr(line, RSTART + RLENGTH)
        in_comment = 0
      } else {
        next
      }
    }
    while (match(line, /<!--/)) {
      before = substr(line, 1, RSTART - 1)
      rest = substr(line, RSTART + 4)
      if (match(rest, /-->/)) {
        line = before substr(rest, RSTART + 3)
      } else {
        line = before
        in_comment = 1
        break
      }
    }
    if (line ~ /<modules>/) {
      in_modules = 1
    }
    if (in_modules) {
      tmp = line
      while (match(tmp, /<module>[^<]+<\/module>/)) {
        m = substr(tmp, RSTART + 8, RLENGTH - 17)
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", m)
        if (length(m) > 0) print m
        tmp = substr(tmp, RSTART + RLENGTH)
      }
    }
    if (line ~ /<\/modules>/) {
      in_modules = 0
    }
  }
' "$ROOT_POM" | normalize_lines)"

if [ -z "$ROOT_MODULES_RAW" ]; then
  fatal "failed to parse <modules> from pom.xml"
fi

check_duplicates "pom.xml <modules>" "$ROOT_MODULES_RAW"
ROOT_MODULES_SORTED="$(printf '%s\n' "$ROOT_MODULES_RAW" | sort -u)"

# 枚举实际含 pom.xml 的直接子目录
DIR_MODULES_RAW=""
for subpom in "$ROOT"/*/pom.xml; do
  if [ -f "$subpom" ]; then
    subpath="${subpom%/pom.xml}"
    mod_name="${subpath##*/}"
    DIR_MODULES_RAW="${DIR_MODULES_RAW}${mod_name}
"
  fi
done
DIR_MODULES_RAW="$(printf '%s' "$DIR_MODULES_RAW" | normalize_lines)"

if [ -z "$DIR_MODULES_RAW" ]; then
  fatal "no child module pom.xml found under ${ROOT}"
fi

DIR_MODULES_SORTED="$(printf '%s\n' "$DIR_MODULES_RAW" | sort -u)"
compare_sets "R1 pom.xml:<modules> vs */pom.xml" "$ROOT_MODULES_SORTED" "$DIR_MODULES_SORTED"

while IFS= read -r mod; do
  [ -z "$mod" ] && continue
  if [ ! -f "${ROOT}/${mod}/pom.xml" ]; then
    drift "R1 pom.xml declares module '${mod}' but ${mod}/pom.xml does not exist"
  fi
done <<EOF
$ROOT_MODULES_SORTED
EOF

# 校验唯一允许排除项 console-server 确实存在于根 modules
if ! printf '%s\n' "$ROOT_MODULES_SORTED" | grep -Fxq "$KERNEL_PL_EXCLUSION"; then
  fatal "expected exclusion '${KERNEL_PL_EXCLUSION}' not found in pom.xml <modules>"
fi

KERNEL_MODULES_SORTED="$(printf '%s\n' "$ROOT_MODULES_SORTED" | awk -v ex="$KERNEL_PL_EXCLUSION" '$0 != ex' | sort -u)"
if [ -z "$KERNEL_MODULES_SORTED" ]; then
  fatal "derived kernel module set is empty"
fi

# ==================== R2: .github/workflows/test.yml mvn -pl/--projects ====================

TEST_YML_PL_ENTRIES="$(awk '
  function flush_cmd() {
    if (buf == "") return
    if (buf ~ /(^|[[:space:]])mvn[[:space:]]/) {
      csv = ""
      if (match(buf, /(^|[[:space:]])(-pl|--projects)[[:space:]]+[^[:space:]]+/)) {
        tok = substr(buf, RSTART, RLENGTH)
        sub(/^[[:space:]]*(-pl|--projects)[[:space:]]+/, "", tok)
        csv = tok
      } else if (match(buf, /(^|[[:space:]])(-pl|--projects)=[^[:space:]]+/)) {
        tok = substr(buf, RSTART, RLENGTH)
        sub(/^[[:space:]]*(-pl|--projects)=/, "", tok)
        csv = tok
      }
      if (csv != "") {
        gsub(/^["'\'']|["'\'']$/, "", csv)
        kind = "other"
        if (buf ~ /jacoco-maven-plugin:check/) kind = "jacoco"
        else if (buf ~ /spotbugs-maven-plugin:check/) kind = "spotbugs"
        printf "%d\t%s\t%s\n", start_nr, kind, csv
      }
    }
    buf = ""
    start_nr = 0
  }
  {
    line = $0
    gsub(/\r/, "", line)
    if (buf == "" && line ~ /^[[:space:]]*#/) next
    if (buf == "") start_nr = NR
    if (line ~ /\\[[:space:]]*$/) {
      sub(/\\[[:space:]]*$/, " ", line)
      buf = buf line
    } else {
      buf = buf line
      flush_cmd()
    }
  }
  END {
    flush_cmd()
  }
' "$TEST_YML")"

if [ -z "$TEST_YML_PL_ENTRIES" ]; then
  fatal "no mvn -pl/--projects commands found in .github/workflows/test.yml"
fi

JACOCO_PL_COUNT=0
SPOTBUGS_PL_COUNT=0

while IFS="$(printf '\t')" read -r line_no kind csv; do
  [ -z "$line_no" ] && continue
  if [ "$kind" = "jacoco" ]; then
    JACOCO_PL_COUNT=$((JACOCO_PL_COUNT + 1))
  elif [ "$kind" = "spotbugs" ]; then
    SPOTBUGS_PL_COUNT=$((SPOTBUGS_PL_COUNT + 1))
  fi

  actual_raw="$(printf '%s\n' "$csv" | tr ',' '\n' | normalize_lines)"
  if [ -z "$actual_raw" ]; then
    fatal ".github/workflows/test.yml:${line_no} has empty -pl module list"
  fi
  check_duplicates "R2 .github/workflows/test.yml:${line_no} (${kind})" "$actual_raw"
  actual_sorted="$(printf '%s\n' "$actual_raw" | sort -u)"
  compare_sets "R2 .github/workflows/test.yml:${line_no} (${kind})" "$KERNEL_MODULES_SORTED" "$actual_sorted"
done <<EOF
$TEST_YML_PL_ENTRIES
EOF

if [ "$JACOCO_PL_COUNT" -lt 1 ]; then
  fatal "expected at least 1 JaCoCo check mvn -pl command in .github/workflows/test.yml, found ${JACOCO_PL_COUNT}"
fi
if [ "$SPOTBUGS_PL_COUNT" -lt 1 ]; then
  fatal "expected at least 1 SpotBugs check mvn -pl command in .github/workflows/test.yml, found ${SPOTBUGS_PL_COUNT}"
fi

# ==================== R3: deploy/Dockerfile* COPY <mod>/pom.xml ====================

check_dockerfile_poms() {
  df_path="$1"
  df_rel="$2"

  df_mods_raw="$(awk '
    {
      line = $0
      gsub(/\r/, "", line)
      if (line ~ /^[[:space:]]*#/) next
      if (line ~ /^[[:space:]]*[Cc][Oo][Pp][Yy][[:space:]]+/) {
        sub(/^[[:space:]]*[Cc][Oo][Pp][Yy][[:space:]]+/, "", line)
        # 跳过多阶段复制 COPY --from=...
        if (line ~ /^--from=/) next
        # 去除其余 --flag=... 选项
        while (line ~ /^--[^[:space:]]+[[:space:]]+/) {
          sub(/^--[^[:space:]]+[[:space:]]+/, "", line)
        }
        n = split(line, parts, /[[:space:]]+/)
        if (n >= 2) {
          for (i = 1; i < n; i++) {
            src = parts[i]
            sub(/^\.\//, "", src)
            if (src ~ /^[^\/]+\/pom\.xml$/) {
              mod = src
              sub(/\/pom\.xml$/, "", mod)
              print mod
            }
          }
        }
      }
    }
  ' "$df_path" | normalize_lines)"

  if [ -z "$df_mods_raw" ]; then
    fatal "failed to parse any COPY <mod>/pom.xml entries in ${df_rel}"
  fi
  check_duplicates "R3 ${df_rel} COPY <mod>/pom.xml" "$df_mods_raw"
  df_mods_sorted="$(printf '%s\n' "$df_mods_raw" | sort -u)"
  compare_sets "R3 ${df_rel} COPY <mod>/pom.xml" "$ROOT_MODULES_SORTED" "$df_mods_sorted"
}

check_dockerfile_poms "$DOCKERFILE_CORE" "deploy/Dockerfile"
check_dockerfile_poms "$DOCKERFILE_OP" "deploy/Dockerfile.operator"

# ==================== R4: .github/workflows/release.yml 制品打包、校验与 tag 一致性 ====================

RELEASE_YML_NORM="$(tr -d '\r' < "$RELEASE_YML")"

if ! printf '%s\n' "$RELEASE_YML_NORM" | grep -Fq "scripts/module-sync-check.sh"; then
  drift "R4 .github/workflows/release.yml missing scripts/module-sync-check.sh gate"
fi
if ! printf '%s\n' "$RELEASE_YML_NORM" | grep -Fq "scripts/version-check.sh"; then
  drift "R4 .github/workflows/release.yml missing scripts/version-check.sh gate"
fi
if ! printf '%s\n' "$RELEASE_YML_NORM" | grep -Eq '(--expect-tag|GITHUB_REF_NAME.*v\$\{?POM_REV\}?)'; then
  drift "R4 .github/workflows/release.yml missing GITHUB_REF_NAME == v<revision> tag identity check"
fi

PKG_LINE="$(printf '%s\n' "$RELEASE_YML_NORM" | grep -nE 'mvn[[:space:]].*[[:space:]]package([[:space:]]|$)' | head -n 1 | cut -d: -f1 || true)"
SUM_LINE="$(printf '%s\n' "$RELEASE_YML_NORM" | grep -nF 'target/checksums.sha256' | head -n 1 | cut -d: -f1 || true)"
if [ -z "$PKG_LINE" ]; then
  drift "R4 .github/workflows/release.yml missing mvn package step for runtime shaded JARs"
elif [ -n "$SUM_LINE" ] && [ "$PKG_LINE" -ge "$SUM_LINE" ]; then
  drift "R4 .github/workflows/release.yml must run mvn package (line ${PKG_LINE}) before checksums.sha256 (line ${SUM_LINE})"
fi

if ! printf '%s\n' "$RELEASE_YML_NORM" | grep -Fq "tiering-agent-memory/target/tiering-agent-memory-*-shaded.jar"; then
  drift "R4 .github/workflows/release.yml missing tiering-agent-memory shaded JAR in GitHub Release assets"
fi

SHADED_MODULES_RAW=""
while IFS= read -r mod; do
  [ -z "$mod" ] && continue
  mod_pom="${ROOT}/${mod}/pom.xml"
  if [ -f "$mod_pom" ] && grep -Fq "<artifactId>maven-shade-plugin</artifactId>" "$mod_pom"; then
    SHADED_MODULES_RAW="${SHADED_MODULES_RAW}${mod}
"
    if ! printf '%s\n' "$RELEASE_YML_NORM" | grep -Fq "${mod}-\${POM_REV}-shaded.jar"; then
      drift "R4 .github/workflows/release.yml missing shaded artifact verification for module '${mod}'"
    fi
  fi
done <<EOF
$ROOT_MODULES_SORTED
EOF

SHADED_COUNT="$(printf '%s' "$SHADED_MODULES_RAW" | normalize_lines | awk 'NF>0 { c++ } END { print c+0 }')"
if [ "$SHADED_COUNT" -lt 1 ]; then
  fatal "failed to discover any maven-shade-plugin modules under ${ROOT}"
fi

if [ "$DRIFT_COUNT" -gt 0 ]; then
  echo "module-sync-check: FAILED (${DRIFT_COUNT} drift item(s))" >&2
  exit 1
fi

ROOT_COUNT="$(printf '%s\n' "$ROOT_MODULES_SORTED" | awk 'NF>0 { c++ } END { print c+0 }')"
KERNEL_COUNT="$(printf '%s\n' "$KERNEL_MODULES_SORTED" | awk 'NF>0 { c++ } END { print c+0 }')"
echo "module-sync-check: OK (root=${ROOT_COUNT}, kernel-pl=${KERNEL_COUNT}, jacoco-pl=${JACOCO_PL_COUNT}, spotbugs-pl=${SPOTBUGS_PL_COUNT}, dockerfiles=2, release-shaded=${SHADED_COUNT})"
