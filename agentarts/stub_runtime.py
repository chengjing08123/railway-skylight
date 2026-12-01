# -*- coding: utf-8 -*-
"""stub_runtime.py —— 本地「运行时」桩，供后端 /api/agent/chat 联调

把 agentarts 的真实入口 `dispatch.handle_invocation` 暴露成 HTTP 的
`POST /invocations`，形状与 AgentArts 运行时一致：

    POST /invocations  {"mode":"CHAT","text":"...","round":1}
    -> {"status":"tool_call","tool_calls":[...],"mode":"CHAT","round":1}

为什么要它：后端宿主的两轮逻辑（查窗 → 回灌 → 跑 PRE_REVIEW）必须调运行时。
云端网关要 IAM 签名和网关地址，本地没有；这个桩让联调能把**除签名以外的
整条链路**跑通——它跑的就是线上那份 dispatch，不是另写的假实现。

    python stub_runtime.py 9000
    java -Dagent.runtime.url=http://127.0.0.1:9000/invocations -jar app.jar

不写库、不落盘；RENDER_MODE=template 时走规则兜底，不调模型。
"""
from __future__ import annotations

import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import dispatch  # noqa: E402

MAX_BODY = 1 << 20


def handle_invocation(payload: dict) -> dict:
    """把一次调用原样交给 dispatch，异常也收敛成运行时形状。"""
    try:
        out = dispatch.handle_invocation(payload)
        if not isinstance(out, dict):
            return {"status": "error", "reply": "运行时返回了非对象结果。"}
        return out
    except Exception as exc:                      # 任何异常都不抛给调用方
        return {"status": "error", "reply": f"运行时异常：{type(exc).__name__}"}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _send(self, code: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:                     # 健康检查
        if self.path.rstrip("/") in ("/ping", "/healthz", ""):
            self._send(200, {"status": "ok", "role": "stub-runtime"})
        else:
            self._send(404, {"status": "error", "reply": "not found"})

    def do_POST(self) -> None:
        if self.path.rstrip("/") not in ("/invocations", "/"):
            self._send(404, {"status": "error", "reply": "not found"})
            return
        try:
            raw = self._read_body()
            if not raw:
                self._send(400, {"status": "error", "reply": "空请求体或超长。"})
                return
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                self._send(400, {"status": "error", "reply": "请求体必须是对象。"})
                return
        except Exception:
            self._send(400, {"status": "error", "reply": "请求体不是合法 JSON。"})
            return
        self._send(200, handle_invocation(payload))

    def _read_body(self) -> bytes:
        """同时支持 Content-Length 与 chunked（Spring RestClient 默认走 chunked）。"""
        te = (self.headers.get("Transfer-Encoding") or "").lower()
        if "chunked" in te:
            parts: list[bytes] = []
            total = 0
            while True:
                line = self.rfile.readline().strip()
                if not line:
                    break
                size = int(line.split(b";")[0], 16)
                if size == 0:
                    self.rfile.readline()
                    break
                total += size
                if total > MAX_BODY:
                    raise ValueError("body too large")
                parts.append(self.rfile.read(size))
                self.rfile.read(2)              # 每块后面的 CRLF
            return b"".join(parts)
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > MAX_BODY:
            return b""
        return self.rfile.read(length)

    def log_message(self, fmt: str, *args) -> None:   # 只打方法/路径/状态，不打 payload
        sys.stderr.write("[stub] %s\n" % (fmt % args))


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 9000
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    print(f"stub runtime listening on http://127.0.0.1:{port}/invocations", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
