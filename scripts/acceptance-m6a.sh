#!/usr/bin/env bash
# 只复用恢复演练的进程/HTTP 驱动；绝不透传任意手工恢复选项。
set -eu
if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != --regression ]; }; then
  echo '用法：bash scripts/acceptance-m6a.sh [--regression]' >&2
  exit 2
fi
exec bash "$(dirname "$0")/restore-drill.sh" --m6a "$@"
