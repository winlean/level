#!/usr/bin/env bash
set -euo pipefail
range="${1:-HEAD~1..HEAD}"
failed=0
commit_re='^(feat|fix|refactor|docs|test|perf|build|ci|chore)(\([^)]+\))?!?:[[:space:]].+'
while IFS= read -r subject; do
  [[ -z "$subject" ]] && continue
  case "$subject" in
    Merge*|Revert*|fixup!*|squash!*) continue ;;
  esac
  if [[ ! "$subject" =~ $commit_re ]]; then
    echo "FAIL: 提交消息不符合 Conventional Commits: $subject" >&2
    failed=1
    continue
  fi
  if [[ "$subject" != *" / "* ]]; then
    echo "FAIL: 提交摘要需要中英双语且中文在前、英文在后: $subject" >&2
    failed=1
    continue
  fi
  zh_part="${subject%% / *}"
  en_part="${subject#* / }"
  if ! grep -q '[^ -~]' <<< "$zh_part" || ! grep -q '[A-Za-z]' <<< "$en_part"; then
    echo "FAIL: 提交摘要需要中文在前、英文在后: $subject" >&2
    failed=1
  fi
done < <(git log --format=%s "$range")
if [[ "$failed" -ne 0 ]]; then exit 1; fi
echo "check-commits: OK"
