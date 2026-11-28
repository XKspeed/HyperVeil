#!/usr/bin/env python3
"""发布准备：推进版本号 + 提炼 update.md 的 latest 段。

被 GitHub Actions 在打 release 前调用，也可本地执行做验证。

行为：
1. 读取 build.gradle.kts / BuildInfo.java 的当前 versionName、versionCode；
2. 版本号：默认 patch +1（x.y.z -> x.y.z+1）；若输入参数 version 指定则用它；
3. 版本代号：始终 +1；
4. update.md：取 latest 段正文写到 release_notes.md；把 latest 标题改成新版本号，
   并在其上方插入一个新的空 latest 段；
5. 把新版本号/代号写回 build.gradle.kts 与 BuildInfo.java。

输出（供 workflow 的 steps 引用）：
    version=<新版本号>  version_code=<新代号>
"""

import argparse
import os
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GRADLE = ROOT / "app" / "build.gradle.kts"
BUILD_INFO = ROOT / "app" / "src" / "main" / "java" / "com" / "hyperautodim" / "hook" / "BuildInfo.java"
UPDATE = ROOT / "update.md"
NOTES = ROOT / ".github" / "release_notes.md"


def die(msg: str) -> None:
    print(f"错误: {msg}", file=sys.stderr)
    sys.exit(1)


def parse_current():
    gradle = GRADLE.read_text(encoding="utf-8")
    m_name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)
    m_code = re.search(r'versionCode\s*=\s*(\d+)', gradle)
    if not (m_name and m_code):
        die("无法从 build.gradle.kts 解析 versionName / versionCode")
    return m_name.group(1), int(m_code.group(1)), gradle


def next_version(current: str, override: str | None) -> str:
    if override:
        v = override.strip().lstrip("v")
        if not re.fullmatch(r"\d+\.\d+\.\d+", v):
            die(f"自定义版本号格式不合法: {override}（应为 x.y.z）")
        return v
    parts = current.split(".")
    if len(parts) != 3 or not all(p.isdigit() for p in parts):
        die(f"当前版本号无法解析: {current}")
    parts[2] = str(int(parts[2]) + 1)
    return ".".join(parts)


def split_latest(text: str):
    """返回 (heading_span, body, body_span)。latest 段 = 从 '## latest' 到下一个 '## '。"""
    m = re.search(r"(?m)^##\s+latest\s*$", text, re.IGNORECASE)
    if not m:
        die("update.md 缺少 '## latest' 段")
    nxt = re.search(r"(?m)^##\s+", text[m.end():])
    end = m.end() + (nxt.start() if nxt else len(text) - m.end())
    body = text[m.end():end].strip()
    return m, body, end


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None, help="覆盖版本号，如 1.2.0；留空则 patch +1")
    args = ap.parse_args()

    current, code, gradle = parse_current()
    version = next_version(current, args.version)
    code += 1

    if not UPDATE.exists():
        die("缺少 update.md")

    md = UPDATE.read_text(encoding="utf-8")
    m, body, end = split_latest(md)
    # 去掉注释行，得到干净的发布文案
    notes_lines = [ln for ln in body.splitlines() if not ln.strip().startswith("<!--")]
    notes = "\n".join(notes_lines).strip()
    if not notes:
        die("latest 段为空，拒绝发布")

    # 1) 归档 latest -> 新版本号（用干净正文，去掉提示注释）
    archived = f"## {version}\n\n{notes}\n\n"
    new_md = md[:m.start()] + archived + md[end:]

    # 2) 顶部插入新的空 latest 段（紧接在文件首个标题之后，若首行是 # 标题）
    fresh = "## latest\n\n<!-- 在此填写下个版本的更新内容 -->\n\n"
    lines = new_md.splitlines(keepends=True)
    insert_at = 0
    if lines and lines[0].lstrip().startswith("# "):
        insert_at = 1
        # 跳过标题后的空行
        while insert_at < len(lines) and not lines[insert_at].strip():
            insert_at += 1
    else:
        insert_at = 0
    final_md = "".join(lines[:insert_at]) + fresh + "".join(lines[insert_at:])

    # 3) 写回文件
    UPDATE.write_text(final_md, encoding="utf-8")
    NOTES.write_text(notes + "\n", encoding="utf-8")

    gradle = re.sub(r'versionCode\s*=\s*\d+', f"versionCode = {code}", gradle, count=1)
    gradle = re.sub(r'versionName\s*=\s*"[^"]+"', f'versionName = "{version}"', gradle, count=1)
    GRADLE.write_text(gradle, encoding="utf-8")

    info = BUILD_INFO.read_text(encoding="utf-8")
    info = re.sub(r'VERSION\s*=\s*"[^"]+"', f'VERSION = "{version}"', info, count=1)
    info = re.sub(r'VERSION_CODE\s*=\s*\d+', f"VERSION_CODE = {code}", info, count=1)
    BUILD_INFO.write_text(info, encoding="utf-8")

    # 4) 输出给 workflow
    print(f"version={version}")
    print(f"version_code={code}")
    print(f"previous={current}")
    out = os.environ.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a", encoding="utf-8") as f:
            f.write(f"version={version}\n")
            f.write(f"version_code={code}\n")
            f.write(f"previous={current}\n")


if __name__ == "__main__":
    main()
