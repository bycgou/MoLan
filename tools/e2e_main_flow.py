#!/usr/bin/env python3
"""MoLan 主数据流 E2E：卷纲 → 存书 → 章纲 → SSE 流式写作。

用途：第二段「卷纲→章纲→章节生成链路」的复跑脚本，事件流落盘作为对照实验的事件基线。
所有口令只经命令行参数/--passfile 传入，不落盘到本仓库。

用法：
  MOLAN_BASE=http://127.0.0.1:21160/xingpengbo/api \
  python3 tools/e2e_main_flow.py --username xpb_s3 --passfile ~/.xpb_s3_pass \
      --novel-name "..." --genre xianxia --sse-log docs/e2e_sse_log_2026-12-04.log
"""
import argparse
import json
import os
import sys
import time
import http.client
import urllib.parse

BASE = os.environ.get("MOLAN_BASE", "http://127.0.0.1:21160")
# context-path 随部署而变（如 /xingpengbo/api），必须从 BASE 的路径段取，
# 否则 http_json 只用主机端口、路径前缀被丢弃，请求直接 404
CTX = os.environ.get("MOLAN_CTX") or urllib.parse.urlparse(BASE).path.rstrip("/")


def http_json(method, path, body=None, token=None, timeout=3600):
    parsed = urllib.parse.urlparse(BASE)
    conn = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=timeout)
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = json.dumps(body).encode("utf-8") if body is not None else None
    conn.request(method, path, body=data, headers=headers)
    resp = conn.getresponse()
    raw = resp.read().decode("utf-8")
    conn.close()
    try:
        payload = json.loads(raw)
    except json.JSONDecodeError:
        print(f"[ERROR] {method} {path} -> HTTP {resp.status} 非 JSON: {raw[:500]}", file=sys.stderr)
        sys.exit(1)
    if payload.get("code") not in (0, 200):
        print(f"[ERROR] {method} {path} -> {payload.get('code')} {payload.get('message')}", file=sys.stderr)
        print(f"[DEBUG] {raw[:800]}", file=sys.stderr)
        sys.exit(1)
    return payload.get("data")


def sse_stream(path, body, token, log_path):
    """POST 到 SSE 端点，逐事件落盘，返回事件类型列表。"""
    parsed = urllib.parse.urlparse(BASE)
    conn = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=900)
    headers = {
        "Content-Type": "application/json",
        "Authorization": "Bearer " + token,
        "Accept": "text/event-stream",
    }
    conn.request("POST", path, body=json.dumps(body).encode("utf-8"), headers=headers)
    resp = conn.getresponse()
    if resp.status != 200:
        print(f"[ERROR] SSE {path} -> HTTP {resp.status}: {resp.read()[:300]!r}", file=sys.stderr)
        sys.exit(1)

    events = []
    with open(log_path, "w", encoding="utf-8") as log:
        log.write(f"# SSE stream: {path} @ {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        log.write(f"# body={json.dumps(body, ensure_ascii=False)}\n\n")
        event_name, data_lines = None, []
        while True:
            line = resp.read(1)
            # 注意：bytes[-1] 返回 int，必须用切片 line[-1:] 才能与 b"\n" 正确比较
            while line and line[-1:] != b"\n":
                chunk = resp.read(1)
                if not chunk:
                    break
                line += chunk
            if not line:
                break
            text = line.decode("utf-8", errors="replace").rstrip("\r\n")
            log.write(text + "\n")
            log.flush()
            if text == "":
                if event_name is not None or data_lines:
                    data = "\n".join(data_lines)
                    events.append((event_name or "message", len(data)))
                    print(f"  [{time.strftime('%H:%M:%S')}] event={event_name or 'message'} data_len={len(data)}")
                    event_name, data_lines = None, []
            elif text.startswith("event:"):
                event_name = text[len("event:"):].strip()
            elif text.startswith("data:"):
                data_lines.append(text[len("data:"):].lstrip())
    # 流结束时 flush 最后一个事件（服务端在 complete 后不再发空行）
    if event_name is not None or data_lines:
        data = "\n".join(data_lines)
        events.append((event_name or "message", len(data)))
        print(f"  [{time.strftime('%H:%M:%S')}] event={event_name or 'message'} data_len={len(data)} (final)")
    conn.close()
    return events


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--username", required=True)
    ap.add_argument("--passfile", required=True)
    ap.add_argument("--novel-name", required=True)
    ap.add_argument("--genre", default="xianxia")
    ap.add_argument("--total-outline", default=None)
    ap.add_argument("--world-setting", default=None)
    ap.add_argument("--sse-log", default="docs/e2e_sse_log.log")
    ap.add_argument("--chapter-num", type=int, default=1)
    args = ap.parse_args()

    with open(args.passfile) as f:
        password = f.read().strip()

    total_outline = args.total_outline or (
        "主角沈观澜自幼体弱，在青梧剑宗做杂役弟子。三百年一次的天象异动夜，"
        "他在藏经阁废墟中捡到一块刻满残缺铭文的灰石。此后他修剑的速度远超同门，"
        "却始终无法参透铭文的来历。卷一围绕「灰石现世、宗门大比、旧仇上门」展开，"
        "结尾引出灰石与三百年前那场被宗门掩盖的灭门旧案的关联。"
    )
    world_setting = args.world_setting or (
        "九州修真界，灵气三百年一潮。宗门林立，散修为末。剑道分九境，"
        "破境需心剑共鸣。三百年前「青梧灭门旧案」被各大宗门联合封印，官方口径是山洪。"
    )

    print(f"[1/5] 登录 {args.username} ...")
    login = http_json("POST", f"{CTX}/auth/login",
                      {"username": args.username, "password": password})
    token = login["token"]
    print(f"      userId={login['userId']}")

    active_cfg = http_json("GET", f"{CTX}/llm-config/active", token=token)
    cfg_id = active_cfg["configId"] if active_cfg else None
    print(f"[2/5] 活动 LLM 配置: {cfg_id} ({active_cfg and active_cfg.get('modelName')})")

    settings = {
        "novelName": args.novel_name,
        "genre": args.genre,
        # novel_type / tone / taboo_list 在 MySQL 里是 JSON 列，前端按 JSON 数组字符串提交
        "novelType": json.dumps(["长篇"], ensure_ascii=False),
        "tone": json.dumps(["沉稳", "克制", "带一丝冷幽默"], ensure_ascii=False),
        "tabooList": json.dumps(["政治敏感", "宗教敏感"], ensure_ascii=False),
        "totalOutline": total_outline,
        "worldSetting": world_setting,
        "llmConfigId": cfg_id,
    }

    print("[3/5] 生成卷纲 ...")
    t0 = time.time()
    arcs = http_json("POST", f"{CTX}/wizard/generate-volume-outlines", settings, token=token)
    print(f"      得到 {len(arcs)} 卷，耗时 {time.time()-t0:.1f}s")
    for a in arcs:
        print(f"      - {a.get('arcName')}: 第{a.get('startChapter')}~{a.get('endChapter')}章 "
              f"(rhythm={a.get('rhythmTag')}/{a.get('rhythmIntensity')})")

    print("[4/5] 保存小说 + 生成第 1 卷章纲 ...")
    save_req = dict(settings)
    save_req["arcs"] = arcs
    novel = http_json("POST", f"{CTX}/wizard/save", save_req, token=token)
    novel_id = novel["novelId"]
    print(f"      novelId={novel_id}")

    outlines = http_json("POST", f"{CTX}/wizard/novel/{novel_id}/arc/0/chapter-outlines", token=token)
    print(f"      得到 {len(outlines)} 章章纲")
    http_json("PUT", f"{CTX}/wizard/novel/{novel_id}/arc/0/chapter-outlines", outlines, token=token)
    print("      章纲已确认入库")

    target = next((o for o in outlines if o.get("chapterNum") == args.chapter_num), outlines[0])
    print(f"[5/5] SSE 流式写作 第{target['chapterNum']}章「{target.get('chapterTitle')}」 -> {args.sse_log}")
    body = {
        "novelId": novel_id,
        "chapterNum": target["chapterNum"],
        "outline": target.get("outline"),
        "llmConfigId": cfg_id,
    }
    t0 = time.time()
    events = sse_stream(f"{CTX}/chapter/stream-write", body, token, args.sse_log)
    elapsed = time.time() - t0

    names = [e[0] for e in events]
    print(f"\n=== SSE 事件统计（总耗时 {elapsed:.1f}s）===")
    from collections import Counter
    for name, cnt in Counter(names).items():
        print(f"  {name}: {cnt}")
    complete = "complete" in names
    error = "error" in names
    print(f"complete={complete} error={error}")
    print(f"novelId={novel_id}")
    if not complete or error:
        sys.exit(2)


if __name__ == "__main__":
    main()
