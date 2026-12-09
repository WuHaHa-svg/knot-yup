#!/usr/bin/env bash
# KnotYup 构建缓存清理脚本
#
# 用法：./scripts/clean.sh [light]
#   无参数      → 全清 Rust target（cargo clean），最彻底，下次编译全量重建
#   light       → 只清增量缓存（incremental/），下次编译保留 deps，速度快
#
# 背景：cargo 每次编译会在 target/debug/deps 留下带哈希的旧 .rlib/.rmeta，
# incremental/ 也按编译次数累积。长期不清理会膨胀到 10G+。
# target/ 是纯构建产物，删除后下次编译自动重建，不影响源码。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "清理前占用："
du -sh "$ROOT" 2>/dev/null || true

MODE="${1:-}"
if [ "$MODE" = "light" ]; then
  echo "→ 轻量清理：只删 incremental/ 缓存"
  find "$ROOT" -type d -path "*/target/*/incremental" -prune -exec rm -rf {} + 2>/dev/null || true
else
  echo "→ 全量清理：cargo clean"
  for proj in "$ROOT/knot-core" "$ROOT/knot-desktop/src-tauri"; do
    if [ -f "$proj/Cargo.toml" ]; then
      echo "  clean: $proj"
      (cd "$proj" && cargo clean)
    fi
  done
  # Android 构建产物（Gradle）
  if [ -d "$ROOT/knot-android/app/build" ]; then
    echo "  清除 knot-android/app/build"
    rm -rf "$ROOT/knot-android/app/build"
  fi
fi

echo "清理后占用："
du -sh "$ROOT" 2>/dev/null || true
echo "完成。"
