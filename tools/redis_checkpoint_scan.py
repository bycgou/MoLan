#!/usr/bin/env python3
"""Redis 检查点轮询器：在生成链路运行期间抓取检查点键。

检查点由 StateCheckpointService 写入，键形如
``xpb:novel:checkpoint:{novelId}:{chapterNum}:{nodeName}``，TTL 1 小时；
生成成功后 GraphRunner 会调用 clearCheckpoints 清掉。
因此必须在生成进行中轮询才能抓到键，本脚本即为此用途。

口令只经环境变量 STUDENT_REDIS_USER / STUDENT_REDIS_PASSWORD 注入，不落盘。

用法：
  python3 tools/redis_checkpoint_scan.py --seconds 240 --out docs/evidence/redis_checkpoint_scan.log
"""
import argparse
import os
import socket
import time


def _resp(*args):
    out = b"*%d\r\n" % len(args)
    for a in args:
        a = a.encode() if isinstance(a, str) else a
        out += b"$%d\r\n%s\r\n" % (len(a), a)
    return out


class Redis:
    def __init__(self, host, port, user, password):
        self.sock = socket.create_connection((host, port), timeout=15)
        self.sock.settimeout(15)
        self.buf = b""
        self.cmd("AUTH", user, password)

    def _fill(self):
        chunk = self.sock.recv(65536)
        if not chunk:
            raise ConnectionError("Redis 连接已关闭")
        self.buf += chunk

    def _read_line(self):
        while b"\r\n" not in self.buf:
            self._fill()
        line, self.buf = self.buf.split(b"\r\n", 1)
        return line

    def _read_exact(self, n):
        while len(self.buf) < n + 2:
            self._fill()
        data, self.buf = self.buf[:n], self.buf[n + 2:]
        return data

    def _read_reply(self):
        line = self._read_line()
        tag, body = line[:1], line[1:]
        if tag == b"+":
            return body.decode()
        if tag == b"-":
            raise RuntimeError(body.decode())
        if tag == b":":
            return int(body)
        if tag == b"$":
            n = int(body)
            if n == -1:
                return None
            return self._read_exact(n).decode(errors="replace")
        if tag == b"*":
            n = int(body)
            if n == -1:
                return None
            return [self._read_reply() for _ in range(n)]
        raise RuntimeError(f"无法解析的 RESP 响应: {line!r}")

    def cmd(self, *args):
        self.sock.sendall(_resp(*args))
        return self._read_reply()

    def keys(self, pattern):
        # SCAN 游标必须跟到 0 为止，否则大 keyspace 下会漏键
        cursor, out = "0", []
        while True:
            cursor, batch = self.cmd("SCAN", cursor, "MATCH", pattern, "COUNT", "1000")
            out.extend(batch)
            if cursor == "0":
                break
        return out

    def ttl(self, key):
        return self.cmd("TTL", key)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pattern", default="xpb:novel:checkpoint:*")
    ap.add_argument("--seconds", type=int, default=240)
    ap.add_argument("--interval", type=float, default=1.0)
    ap.add_argument("--out", default="/tmp/redis_checkpoint_scan.log")
    args = ap.parse_args()

    host = os.environ.get("STUDENT_REDIS_HOST", "127.0.0.1")
    port = int(os.environ.get("STUDENT_REDIS_PORT", "6379"))
    user = os.environ["STUDENT_REDIS_USER"]
    password = os.environ["STUDENT_REDIS_PASSWORD"]

    r = Redis(host, port, user, password)
    print(f"[scan] pattern={args.pattern} window={args.seconds}s interval={args.interval}s")

    seen = {}
    deadline = time.time() + args.seconds
    with open(args.out, "w", encoding="utf-8") as log:
        log.write(f"# Redis checkpoint scan pattern={args.pattern} "
                  f"start={time.strftime('%Y-%m-%d %H:%M:%S')} window={args.seconds}s\n")
        while time.time() < deadline:
            ts = time.strftime("%H:%M:%S")
            for k in r.keys(args.pattern):
                if k not in seen:
                    ttl = r.ttl(k)
                    seen[k] = ttl
                    log.write(f"[{ts}] NEW key={k} ttl={ttl}s\n")
                    log.flush()
                    print(f"[{ts}] {k} (ttl={ttl}s)")
            time.sleep(args.interval)

        log.write(f"\n# distinct checkpoint keys observed = {len(seen)}\n")
        for k, ttl in seen.items():
            log.write(f"#   {k}  (ttl_at_discovery={ttl}s)\n")
    print(f"[scan] distinct keys observed = {len(seen)} -> {args.out}")
    for k, ttl in seen.items():
        print(f"  {k}  (ttl_at_discovery={ttl}s)")
    return 0 if seen else 1


if __name__ == "__main__":
    raise SystemExit(main())
