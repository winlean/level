#!/usr/bin/env bash
set -euo pipefail

ROOT=$(git rev-parse --show-toplevel 2>/dev/null || pwd)
cd "$ROOT"
BASELINE_DIR="gradle/rule-baseline"
RECORD="${RULES_RECORD_BASELINE:-0}"
FAILED=0
mkdir -p "$BASELINE_DIR"

fail() { printf 'FAIL: %s\n' "$*" >&2; FAILED=1; }

record_or_fail() {
  local kind="$1" entry="$2" message="$3"
  local bf="$BASELINE_DIR/$kind"
  if [[ "$RECORD" == "1" ]]; then
    touch "$bf"
    if ! grep -Fxq -- "$entry" "$bf"; then
      printf '%s\n' "$entry" >> "$bf"
      sort -u "$bf" -o "$bf"
    fi
    return
  fi
  if [[ ! -f "$bf" ]] || ! grep -Fxq -- "$entry" "$bf"; then
    fail "$message"
  fi
}

# 1. TYPESAFE_PROJECT_ACCESSORS
if [[ -f settings.gradle.kts ]] && grep -q 'include(' settings.gradle.kts; then
  if ! grep -q 'TYPESAFE_PROJECT_ACCESSORS' settings.gradle.kts; then
    fail "settings.gradle.kts 未启用 TYPESAFE_PROJECT_ACCESSORS"
  fi
fi

# 2. Gradle 模块名 kebab-case
if [[ -f settings.gradle.kts ]]; then
  while IFS= read -r mod; do
    [[ -z "$mod" ]] && continue
    IFS=':' read -r -a parts <<< "$mod"
    for seg in "${parts[@]}"; do
      [[ -z "$seg" ]] && continue
      if [[ ! "$seg" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]]; then
        record_or_fail "non-kebab-modules.txt" "$mod" "Gradle 模块名不是 kebab-case: $mod"
      fi
    done
  done < <(grep -oE ':[a-zA-Z0-9:_-]+' settings.gradle.kts | sed 's/^://' | sort -u)
fi
if [[ -f gradle/storm-modules.txt ]]; then
  while IFS= read -r line; do
    line="${line%%#*}"
    name=$(awk '{print $1}' <<< "$line" | tr -d '[:space:]')
    [[ -z "$name" ]] && continue
    if [[ ! "$name" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]]; then
      record_or_fail "non-kebab-modules.txt" "$name" "Gradle 模块名不是 kebab-case: $name"
    fi
  done < gradle/storm-modules.txt
fi

# 3. 版本目录别名 kebab-case（level-rule-* 例外：嵌套访问器需要）
if [[ -f gradle/libs.versions.toml ]]; then
  while IFS= read -r key; do
    [[ -z "$key" ]] && continue
    case "$key" in level-rule-*) continue ;; esac
    if [[ ! "$key" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]]; then
      record_or_fail "non-kebab-aliases.txt" "$key" "版本目录别名不是 kebab-case: $key"
    fi
  done < <(awk '/^\[/{sec=$0} /^[A-Za-z0-9_-]+[ \t]*=/{if(sec=="[libraries]"||sec=="[plugins]"){key=$0; sub(/[ \t]*=.*/,"",key); print key}}' gradle/libs.versions.toml | sort -u)
fi

# 4. 禁止新增自维护 Python 脚本
while IFS= read -r f; do
  [[ -z "$f" ]] && continue
  record_or_fail "python-files.txt" "$f" "禁止新增自维护 Python 脚本: $f"
done < <(find . -type f -name '*.py' \
  -not -path './.git/*' -not -path './build/*' -not -path './*/build/*' \
  -not -path './node_modules/*' -not -path './*/node_modules/*' \
  -not -path './upstream/*' -not -path './*/upstream/*' \
  -not -path './thirdparty/*' -not -path './*/thirdparty/*' \
  -not -path './pylib/*' -not -path './*/pylib/*' \
  -not -path './.gradle/*' -not -path './.gradle-home/*' \
  -not -path './.venv/*' -not -path './*/ohos/*' 2>/dev/null | sed 's|^\./||' | sort || true)

# 5. 中英文 README 成对
while IFS= read -r f; do
  [[ -z "$f" ]] && continue
  dir=$(dirname "$f")
  if [[ "$dir" == "." ]]; then en="README_EN.md"; else en="$dir/README_EN.md"; fi
  if [[ ! -f "$en" ]]; then
    record_or_fail "missing-readme-en.txt" "$f" "缺少英文版文档: $en"
  fi
done < <(find . -type f -name 'README.md' \
  -not -path './.git/*' -not -path './build/*' -not -path './*/build/*' \
  -not -path './node_modules/*' -not -path './*/node_modules/*' \
  -not -path './upstream/*' -not -path './*/upstream/*' \
  -not -path './thirdparty/*' -not -path './*/thirdparty/*' 2>/dev/null | sed 's|^\./||' | sort || true)

# 6. 版本配置中的 SNAPSHOT（存量基线化）
while IFS= read -r f; do
  [[ -z "$f" ]] && continue
  record_or_fail "snapshot-files.txt" "$f" "版本配置仍含 SNAPSHOT，请使用 alpha/beta/rc 阶段号: $f"
done < <(grep -rl 'SNAPSHOT' . \
  --include='*.gradle.kts' --include='*.gradle' --include='*.toml' --include='*.properties' \
  --exclude-dir=.git --exclude-dir=build --exclude-dir=node_modules \
  --exclude-dir=upstream --exclude-dir=thirdparty --exclude-dir=.gradle --exclude-dir=.gradle-home \
  2>/dev/null | sed 's|^\./||' | sort || true)

# 7. 发布版本与 tag 格式
semver_re='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-(alpha|beta|rc)\.[1-9][0-9]*)?$'
if [[ -n "${RELEASE_VERSION:-}" ]]; then
  if [[ ! "$RELEASE_VERSION" =~ $semver_re ]]; then
    fail "RELEASE_VERSION 不是合法版本号: $RELEASE_VERSION"
  fi
fi
if [[ -n "${GITHUB_REF_NAME:-}" && "$GITHUB_REF_NAME" == v* ]]; then
  tag_ver="${GITHUB_REF_NAME#v}"
  if [[ ! "$tag_ver" =~ $semver_re ]]; then
    fail "发布标签不是合法版本号: $GITHUB_REF_NAME"
  fi
  if [[ -n "${RELEASE_VERSION:-}" && "$tag_ver" != "$RELEASE_VERSION" ]]; then
    fail "发布标签与 RELEASE_VERSION 不一致: $GITHUB_REF_NAME vs $RELEASE_VERSION"
  fi
fi

if [[ "$FAILED" -ne 0 ]]; then
  exit 1
fi
echo "verify-rules: OK"
