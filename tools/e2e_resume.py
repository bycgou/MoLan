#!/usr/bin/env python3
"""E2E 续跑：对已保存的小说生成第 1 卷章纲 → 确认入库 → SSE 流式写作第 1 章。

拆分自 e2e_main_flow.py，用于长耗时步骤单独重跑（避免整体超时）。

用法：
  python3 tools/e2e_resume.py --username xpb_s3 --passfile ~/.xpb_s3_pass \
      --novel-id fe4321... --sse-log /tmp/e2e_sse_log_2026-12-04.log
"""
import argparse
import sys
import time
from collections import Counter

from e2e_main_flow import CTX, http_json, sse_stream


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--username", required=True)
    ap.add_argument("--passfile", required=True)
    ap.add_argument("--novel-id", required=True)
    ap.add_argument("--arc-index", type=int, default=0)
    ap.add_argument("--chapter-num", type=int, default=1)
    ap.add_argument("--sse-log", default="/tmp/e2e_sse.log")
    ap.add_argument("--skip-outlines", action="store_true",
                    help="跳过章纲生成，直接用 --outline-file 的章纲做流式写作")
    ap.add_argument("--outline-file", default=None, help="章纲文本文件（配合 --skip-outlines）")
    args = ap.parse_args()

    with open(args.passfile) as f:
        password = f.read().strip()

    print(f"[1/3] 登录 {args.username} ...")
    login = http_json("POST", f"{CTX}/auth/login",
                      {"username": args.username, "password": password}, timeout=30)
    token = login["token"]

    active_cfg = http_json("GET", f"{CTX}/llm-config/active", token=token, timeout=30)
    cfg_id = active_cfg["configId"] if active_cfg else None
    print(f"      活动 LLM 配置: {cfg_id}")

    if args.skip_outlines:
        with open(args.outline_file, encoding="utf-8") as f:
            outline_text = f.read()
        target = {"chapterNum": args.chapter_num, "chapterTitle": f"第{args.chapter_num}章",
                  "outline": outline_text}
        print(f"[2/3] 跳过章纲生成，使用 --outline-file（{len(outline_text)} 字）")
    else:
        print(f"[2/3] 生成第 {args.arc_index} 卷章纲 ...")
        t0 = time.time()
        outlines = http_json("POST", f"{CTX}/wizard/novel/{args.novel_id}/arc/{args.arc_index}/chapter-outlines",
                             token=token, timeout=3600)
        print(f"      得到 {len(outlines)} 章章纲，耗时 {time.time()-t0:.1f}s")
        for o in outlines[:6]:
            print(f"      - 第{o.get('chapterNum')}章 {o.get('chapterTitle')}")

        http_json("PUT", f"{CTX}/wizard/novel/{args.novel_id}/arc/{args.arc_index}/chapter-outlines",
                  outlines, token=token, timeout=60)
        print("      章纲已确认入库")

        target = next((o for o in outlines if o.get("chapterNum") == args.chapter_num), outlines[0])
    print(f"[3/3] SSE 流式写作 第{target['chapterNum']}章「{target.get('chapterTitle')}」 -> {args.sse_log}")
    body = {
        "novelId": args.novel_id,
        "chapterNum": target["chapterNum"],
        "outline": target.get("outline"),
        "llmConfigId": cfg_id,
    }
    t0 = time.time()
    events = sse_stream(f"{CTX}/chapter/stream-write", body, token, args.sse_log)
    elapsed = time.time() - t0

    names = [e[0] for e in events]
    print(f"\n=== SSE 事件统计（总耗时 {elapsed:.1f}s）===")
    for name, cnt in Counter(names).items():
        print(f"  {name}: {cnt}")
    complete = "complete" in names
    error = "error" in names
    print(f"complete={complete} error={error}")
    if not complete or error:
        sys.exit(2)


if __name__ == "__main__":
    main()
