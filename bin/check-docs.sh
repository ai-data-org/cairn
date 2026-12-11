#!/usr/bin/env bash
# 检查仓库里的 HTML 文档是不是「能正确打开的完整文档」。
#
# 这个脚本存在的原因是一条真实踩过的坑：docs/ossie-primer.html 是从
# Artifact 片段直接落盘的 —— 没有 <!DOCTYPE>、没有 charset 声明。
# 文件本身是合法 UTF-8，但浏览器拿不到编码声明就按系统默认猜，
# 中文环境猜成 GBK，整个页面乱码。而**在 UTF-8 默认环境的机器上看
# 不出任何问题**，所以本地怎么测都发现不了。
#
# 检查四条，都对应「打开会坏」：
#   0. 文件是合法 UTF-8        —— 必须在最前：编码坏了后面几条的工具会自己报错
#   1. 有 <!DOCTYPE html>      —— 否则浏览器进 quirks 模式，布局会怪
#   2. 有 <meta charset>       —— 否则中文乱码（核心问题）
#   3. 有 <html> / <head> / <body> —— 片段式文件的结构
#
# 用法：
#   ./bin/check-docs.sh              # 检查所有 docs/ 下的 html
#   ./bin/check-docs.sh a.html b.html # 只检查指定文件
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# 要检查哪些文件：优先用参数，否则扫 docs/ 下全部 html
if [[ $# -gt 0 ]]; then
  FILES=("$@")
else
  # nullglob：没有匹配时不留一个字面量 '*.html'
  shopt -s nullglob
  FILES=(docs/*.html)
  shopt -u nullglob
fi

if [[ ${#FILES[@]} -eq 0 ]]; then
  echo "没有 HTML 文档需要检查。" >&2
  exit 0
fi

failed=0

for f in "${FILES[@]}"; do
  if [[ ! -f "$f" ]]; then
    echo "✗ $f: 文件不存在" >&2
    failed=1
    continue
  fi

  problems=()

  # ── 0. 先确认是合法 UTF-8 ──
  # **必须最先做。** 后面几条都用 grep/tr 处理文本，而它们在非法字节上
  # 会自己报错退出（实测 GBK 文件让 tr 抛 "Illegal byte sequence"），
  # 于是用户看到的是工具的错误而不是我们的诊断。
  if ! iconv -f UTF-8 -t UTF-8 "$f" >/dev/null 2>&1; then
    problems+=("不是合法的 UTF-8 —— 文件可能在非 UTF-8 环境里被编辑过")
    # 编码都坏了，后面的结构检查没有意义，直接报这一条
    echo "✗ $f" >&2
    for p in "${problems[@]}"; do echo "    - $p" >&2; done
    failed=1
    continue
  fi

  # ── 1. doctype ──
  # 只看文件开头，不在全文里搜 —— <!DOCTYPE> 出现在正文的代码示例里不算数
  head_bytes=$(head -c 200 "$f" | tr '[:lower:]' '[:upper:]')
  if [[ "$head_bytes" != *"<!DOCTYPE HTML"* ]]; then
    problems+=("缺少 <!DOCTYPE html> —— 浏览器会进 quirks 模式")
  fi

  # ── 2. charset ──
  # 大小写、单双引号都算。这是最关键的一条：没有它中文就乱码
  if ! grep -qiE '<meta[^>]+charset' "$f"; then
    problems+=("缺少 <meta charset=\"UTF-8\"> —— 非 UTF-8 默认环境的浏览器会乱码")
  fi

  # ── 3. 基本骨架 ──
  # 用 grep -q 精确到标签名后跟空白或 '>'，避免把 <header> 当成 <head>
  for tag in html head body; do
    if ! grep -qiE "<$tag([[:space:]>])" "$f"; then
      problems+=("缺少 <$tag>")
    fi
    if ! grep -qi "</$tag>" "$f"; then
      problems+=("缺少 </$tag>")
    fi
  done

  if [[ ${#problems[@]} -eq 0 ]]; then
    echo "✓ $f"
  else
    echo "✗ $f" >&2
    for p in "${problems[@]}"; do
      echo "    - $p" >&2
    done
    failed=1
  fi
done

if [[ $failed -ne 0 ]]; then
  echo "" >&2
  echo "HTML 文档检查未通过。修法参考 docs/ossie-primer.html 的头部：" >&2
  echo '  <!DOCTYPE html>' >&2
  echo '  <html lang="zh-CN">' >&2
  echo '  <head>' >&2
  echo '  <meta charset="UTF-8">' >&2
  echo '  ...' >&2
  exit 1
fi

echo ""
echo "全部通过（${#FILES[@]} 个文件）。"
