#!/usr/bin/env python
"""Aice 外部 AI 用户的最小客户端（仅标准库）。

凭证来自应用根的 .env.ai（由 scripts/aice_ai_connect.ps1 生成）：

    AICE_BASE_URL=http://127.0.0.1:1008
    AICE_SPACE=personal
    AICE_API_KEY=ak_...

子命令：

    access                          读取空间授权探针
    models                          模型发现
    search "关键词" --mode rrf       检索（fts / vector / rrf）
    ask "问题"                       流式问答（SSE，打印 token 与引用）
    ingest --target a/b.md ...      提交候选正文到 pending/，等待人工批准

外部 Key 永远不能批准、拒绝或读取待审正文，审批只能由人在桌面完成。
"""

from __future__ import annotations

import argparse
import json
import os
import socket
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ENV_NAME = ".env.ai"
DEFAULT_SPACE = "personal"


class AiceError(RuntimeError):
    def __init__(self, status: int, code, message: str, retry_after: str | None = None):
        self.status = status
        self.code = code
        self.message = message
        self.retry_after = retry_after
        super().__init__(f"HTTP {status}" + (f" code={code}" if code is not None else "") + f": {message}")


def _setup_console() -> None:
    """被捕获/重定向时用 UTF-8；交互终端保持系统编码，避免 Windows 控制台乱码。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            if not stream.isatty():
                stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass


def load_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.is_file():
        return values
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        values[key.strip()] = value
    return values


class AiceClient:
    def __init__(self, base_url: str, api_key: str, space: str):
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.space = space or DEFAULT_SPACE

    # ---------- HTTP ----------
    def _open(self, method: str, path: str, payload=None, timeout: int = 60, accept: str = "application/json"):
        url = self.base_url + path
        data = None
        headers = {"X-API-Key": self.api_key, "Accept": accept}
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        request = urllib.request.Request(url, data=data, method=method, headers=headers)
        try:
            return urllib.request.urlopen(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            body = error.read().decode("utf-8", "replace")
            code = message = None
            try:
                parsed = json.loads(body)
                code = parsed.get("code")
                message = parsed.get("message")
            except Exception:
                message = body.strip() or None
            if not message:
                message = error.reason
            if error.code == 429:
                message = (message or "请求过于频繁") + (
                    f"（等待 {error.headers.get('Retry-After')} 秒）"
                    if error.headers.get("Retry-After")
                    else ""
                )
            raise AiceError(error.code, code, str(message), error.headers.get("Retry-After")) from None
        except urllib.error.URLError as error:
            raise AiceError(0, None, f"无法连接 {url}: {error.reason}") from None
        except socket.timeout:
            raise AiceError(0, None, f"请求超时: {url}") from None

    def _json(self, method: str, path: str, payload=None, timeout: int = 60):
        response = self._open(method, path, payload, timeout)
        raw = response.read()
        try:
            body = json.loads(raw.decode("utf-8"))
        except Exception:
            raise AiceError(response.status, None, "响应不是合法 JSON") from None
        if isinstance(body, dict) and body.get("code") not in (0, None):
            raise AiceError(response.status, body.get("code"), str(body.get("message")))
        return body.get("data") if isinstance(body, dict) and "data" in body else body

    # ---------- 业务 ----------
    def access(self):
        return self._json("GET", f"/v1/spaces/{urllib.parse.quote(self.space)}/access")

    def models(self):
        query = urllib.parse.urlencode({"space": self.space})
        return self._json("GET", f"/v1/models?{query}")

    def retrieve(self, query: str, mode: str = "rrf", top_k: int = 5):
        return self._json(
            "POST",
            "/v1/retrieve",
            {"query": query, "space": self.space, "topK": top_k, "mode": mode},
            timeout=90,
        )

    def document(self, path: str):
        query = urllib.parse.urlencode({"space": self.space, "path": path})
        return self._json("GET", f"/v1/vault/document?{query}")

    def ingest(self, target_path: str, content: str, base_hash=None, operation="WRITE",
               reason="", client_id="aice-ai-client"):
        payload = {
            "clientId": client_id,
            "space": self.space,
            "targetPath": target_path,
            "baseHash": base_hash,
            "content": content,
            "operation": operation,
            "reason": reason,
        }
        return self._json("POST", "/v1/ingest", payload, timeout=60)

    def resolve_model(self, preferred=None) -> str:
        """未显式指定模型时，取模型目录第一项，避免把文档占位符 aice-chat 当成实例 id。"""
        if preferred:
            return preferred
        catalog = self.models() or []
        if not catalog:
            raise AiceError(0, None, "模型目录为空，无法问答")
        return str(catalog[0].get("id"))

    def chat(self, query: str, mode: str = "rrf", top_k: int = 5, model: str | None = None,
             persona_id=None, conversation_id=None, web: bool = False, timeout: int = 300):
        """返回 (事件迭代器, 响应对象)；迭代器产出 (event, dict)。"""
        payload = {
            "query": query,
            "space": self.space,
            "mode": mode,
            "topK": top_k,
            "model": self.resolve_model(model),
            "web": bool(web),
        }
        if persona_id is not None:
            payload["personaId"] = persona_id
        if conversation_id:
            payload["conversationId"] = conversation_id
        response = self._open("POST", "/v1/chat", payload, timeout=timeout, accept="text/event-stream")
        return iter_sse(response), response


def iter_sse(response):
    event = "message"
    data_lines: list[str] = []

    def flush():
        nonlocal data_lines
        if not data_lines:
            return None
        raw = "\n".join(data_lines)
        data_lines = []
        try:
            return json.loads(raw)
        except Exception:
            return {"_raw": raw}

    while True:
        line = response.readline()
        if not line:
            break
        text = line.decode("utf-8", "replace").rstrip("\r\n")
        if text == "":
            if data_lines:
                payload = flush()
                if payload is not None:
                    yield event, payload
            event = "message"
            continue
        if text.startswith(":"):
            continue
        if text.startswith("event:"):
            event = text[6:].lstrip(" ").strip() or "message"
        elif text.startswith("data:"):
            data_lines.append(text[5:].lstrip(" "))
    if data_lines:
        payload = flush()
        if payload is not None:
            yield event, payload


# ---------- 展示 ----------
def show_access(data) -> None:
    print(f"空间: {data.get('space')}  权限: {data.get('scope')}")


def show_models(models) -> None:
    if not models:
        print("(没有可用模型)")
        return
    for item in models:
        cap = item.get("capability") or {}
        print(f"- {item.get('id')}  stream={cap.get('stream')} tools={cap.get('tools')} context={cap.get('context')}")


def show_chunks(data) -> None:
    chunks = (data or {}).get("chunks") or []
    print(f"mode={(data or {}).get('mode')}  命中 {len(chunks)} 条")
    for index, chunk in enumerate(chunks, 1):
        heading = chunk.get("heading_path") or chunk.get("headingPath") or ""
        start = chunk.get("line_start") or chunk.get("lineStart")
        end = chunk.get("line_end") or chunk.get("lineEnd")
        score = chunk.get("score")
        doc = chunk.get("doc_id") or chunk.get("docId") or ""
        text = (chunk.get("text") or "").strip().replace("\r", "")
        snippet = text if len(text) <= 160 else text[:160] + "…"
        print(f"[{index}] {doc} L{start}-L{end} score={score} {heading}")
        if snippet:
            print(f"    {snippet}")


def citation_label(item: dict) -> str:
    number = item.get("number") or item.get("index")
    path = item.get("path") or item.get("docPath") or item.get("doc_id") or item.get("docId") or item.get("file")
    start = item.get("lineStart") or item.get("line_start")
    end = item.get("lineEnd") or item.get("line_end")
    heading = item.get("headingPath") or item.get("heading_path") or ""
    where = f"{path}" if path else "(未知来源)"
    if start is not None:
        where += f" L{start}-L{end}"
    if heading:
        where += f" · {heading}"
    return f"[{number}] {where}"


def run_chat(client: AiceClient, args) -> int:
    events, _response = client.chat(
        args.query,
        mode=args.mode,
        top_k=args.top,
        model=args.model,
        persona_id=args.persona,
        conversation_id=args.conversation,
        web=args.web,
    )
    streamed: list[str] = []
    citations: list[dict] = []
    final = None
    error = None
    conversation_id = None

    try:
        for event, payload in events:
            if event == "meta":
                conversation_id = payload.get("conversationId") or conversation_id
            elif event == "token":
                text = payload.get("text") or ""
                streamed.append(text)
                if not args.json:
                    sys.stdout.write(text)
                    sys.stdout.flush()
            elif event == "reasoning":
                continue
            elif event == "citations":
                citations = payload.get("citations") or []
            elif event == "error":
                error = payload
            elif event == "done":
                final = payload
            else:
                continue
    except Exception as failure:  # 网络中断也按失败终态处理
        error = {"code": 502, "message": f"流读取失败: {failure}"}

    if not args.json:
        if streamed and not (final and not final.get("refused") and not error):
            sys.stdout.write("\n")
        sys.stdout.flush()
        print()

    answer = final.get("answer") if final else "".join(streamed)
    refused = bool(final.get("refused")) if final else True
    if error:
        print(f"!! 错误 code={error.get('code')} {error.get('message')}", file=sys.stderr)
    if final and final.get("truncated"):
        print("!! 输出达到上限，答案被截断", file=sys.stderr)
    if final and final.get("unreferenced"):
        print("!! 本次回答未使用本地资料（联网/通用知识）", file=sys.stderr)
    if citations:
        if not args.json:
            print("引用:")
            for item in citations:
                print("  " + citation_label(item))
    if not args.json:
        print(f"拒答={refused} 会话={conversation_id or args.conversation or '-'}")
    else:
        print(json.dumps({
            "answer": answer,
            "refused": refused,
            "citations": citations,
            "conversationId": conversation_id,
            "error": error,
        }, ensure_ascii=False, indent=2))
    return 0 if (final and not refused and not error) else 2


def main(argv=None) -> int:
    _setup_console()
    parser = argparse.ArgumentParser(description="Aice 外部 AI 用户客户端（REST/SSE）")
    parser.add_argument("--env", default=None, help="凭证文件路径，默认应用根 .env.ai")
    parser.add_argument("--base-url", default=None)
    parser.add_argument("--space", default=None)
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("access", help="读取空间授权探针")
    sub.add_parser("models", help="模型发现")

    search = sub.add_parser("search", help="检索记忆库")
    search.add_argument("query")
    search.add_argument("--mode", choices=["fts", "vector", "rrf"], default="rrf")
    search.add_argument("--top", type=int, default=5)
    search.add_argument("--json", action="store_true")

    document = sub.add_parser("document", help="读取绑定空间内整篇 Markdown")
    document.add_argument("path")
    document.add_argument("--json", action="store_true")

    ask = sub.add_parser("ask", help="流式问答")
    ask.add_argument("query")
    ask.add_argument("--mode", choices=["fts", "vector", "rrf"], default="rrf")
    ask.add_argument("--top", type=int, default=5)
    ask.add_argument("--model", default=None, help="模型 id；省略时取 /v1/models 第一项")
    ask.add_argument("--persona", type=int, default=None)
    ask.add_argument("--conversation", default=None)
    ask.add_argument("--web", action="store_true", help="允许无本地资料时用通用知识回答")
    ask.add_argument("--json", action="store_true")

    ingest = sub.add_parser("ingest", help="提交候选正文到 pending/（需人工批准）")
    ingest.add_argument("--target", required=True, help="空间内相对 .md 路径")
    ingest.add_argument("--content", default=None)
    ingest.add_argument("--content-file", default=None)
    ingest.add_argument("--base-hash", default=None, help="已有文件的当前完整 SHA256；新文件省略")
    ingest.add_argument("--operation", choices=["WRITE", "DELETE", "CONFIG"], default="WRITE")
    ingest.add_argument("--reason", default="")
    ingest.add_argument("--client-id", default="aice-ai-client")

    args = parser.parse_args(argv)

    root = Path(__file__).resolve().parent.parent
    env_path = Path(args.env) if args.env else root / ENV_NAME
    values = load_env(env_path)
    values.update({k: v for k, v in {
        "AICE_BASE_URL": args.base_url,
        "AICE_SPACE": args.space,
    }.items() if v})

    api_key = os.environ.get("AICE_API_KEY") or values.get("AICE_API_KEY")
    base_url = os.environ.get("AICE_BASE_URL") or values.get("AICE_BASE_URL") or "http://127.0.0.1:1008"
    space = os.environ.get("AICE_SPACE") or values.get("AICE_SPACE") or DEFAULT_SPACE

    if not api_key:
        print(f"缺少凭证：{env_path} 不存在或没有 AICE_API_KEY。\n"
              "先运行 scripts/aice_ai_connect.ps1，或设置环境变量 AICE_API_KEY。", file=sys.stderr)
        return 1

    client = AiceClient(base_url, api_key, space)
    try:
        if args.command == "access":
            show_access(client.access())
        elif args.command == "models":
            show_models(client.models())
        elif args.command == "search":
            data = client.retrieve(args.query, args.mode, args.top)
            if args.json:
                print(json.dumps(data, ensure_ascii=False, indent=2))
            else:
                show_chunks(data)
        elif args.command == "ask":
            return run_chat(client, args)
        elif args.command == "document":
            data = client.document(args.path)
            if args.json:
                print(json.dumps(data, ensure_ascii=False, indent=2))
            else:
                print(data.get("content", ""))
                print(f"hash: {data.get('hash')}")
        elif args.command == "ingest":
            content = args.content
            if args.content_file:
                content = Path(args.content_file).read_text(encoding="utf-8")
            if content is None:
                content = sys.stdin.read()
            if not content:
                print("正文为空", file=sys.stderr)
                return 1
            result = client.ingest(args.target, content, args.base_hash, args.operation,
                                   args.reason, args.client_id)
            print(json.dumps(result, ensure_ascii=False, indent=2))
            print("已暂存；请在桌面「审批」页人工确认后才会写入 Markdown。", file=sys.stderr)
        return 0
    except AiceError as error:
        print(str(error), file=sys.stderr)
        return 3
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
