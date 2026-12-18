"""
log_receiver.py — 接收手機「遊戲自動」App 透過 Tailscale 傳來的記錄與截圖

存放位置：與本檔同一層的 GameAuto\\GameAuto\\<遊戲>\\<開始時間>\\<檔名>
（和 adb pull 拉下來的位置相同，新舊記錄會放在一起）

只接受 Tailscale 網段（100.64.0.0/10）與本機的連線。
執行：python log_receiver.py        （預設 port 8770）
"""
import ipaddress
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote

PORT = int(os.environ.get("GAMEAUTO_PORT", "8770"))
BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "GameAuto", "GameAuto")
ALLOWED = [ipaddress.ip_network("100.64.0.0/10"), ipaddress.ip_network("127.0.0.0/8")]
MAX_BYTES = 30 * 1024 * 1024
VERSION = "1.001"


def log(msg):
    line = time.strftime("[%Y-%m-%d %H:%M:%S] ") + msg
    print(line, flush=True)
    try:
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "log_receiver.log"), "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def safe_path(rel):
    """把 /upload/<遊戲>/<開始時間>/<檔名> 轉成 BASE 底下的安全路徑；不合法回傳 None"""
    parts = [unquote(p) for p in rel.split("/") if p]
    if len(parts) != 3:
        return None
    for p in parts:
        if p in (".", "..") or any(c in p for c in '/\\:*?"<>|') or len(p) > 120:
            return None
    path = os.path.abspath(os.path.join(BASE, *parts))
    if not path.startswith(os.path.abspath(BASE) + os.sep):
        return None
    return path


class Handler(BaseHTTPRequestHandler):
    server_version = "GameAutoReceiver/" + VERSION

    def _allowed(self):
        try:
            ip = ipaddress.ip_address(self.client_address[0])
            return any(ip in n for n in ALLOWED)
        except ValueError:
            return False

    def _reply(self, code, text):
        body = text.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self._allowed():
            return self._reply(403, "forbidden")
        if self.path.rstrip("/") in ("", "/ping"):
            return self._reply(200, "ok " + VERSION)
        return self._reply(404, "not found")

    def do_PUT(self):
        if not self._allowed():
            log(f"拒絕非 Tailscale 連線：{self.client_address[0]}")
            return self._reply(403, "forbidden")
        if not self.path.startswith("/upload/"):
            return self._reply(404, "not found")
        path = safe_path(self.path[len("/upload/"):])
        if path is None:
            log(f"不合法的路徑：{self.path}")
            return self._reply(400, "bad path")
        try:
            n = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            n = -1
        if n < 0 or n > MAX_BYTES:
            return self._reply(413, "too large")
        data = self.rfile.read(n)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = path + ".part"
        with open(tmp, "wb") as f:
            f.write(data)
        os.replace(tmp, path)
        rel = os.path.relpath(path, BASE)
        if not rel.endswith("run.log.txt"):
            log(f"收到 {rel}（{n:,} bytes）")
        return self._reply(200, "ok")

    do_POST = do_PUT

    def log_message(self, fmt, *args):
        pass


def main():
    os.makedirs(BASE, exist_ok=True)
    try:
        srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    except OSError as e:
        log(f"無法開啟 port {PORT}：{e}（可能已經在執行中）")
        sys.exit(1)
    log(f"log_receiver v{VERSION} 啟動：port {PORT}，存放到 {BASE}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        log("停止")


if __name__ == "__main__":
    main()
