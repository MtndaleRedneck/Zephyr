"""One lab playback endpoint for two real Android packages. No real PC or credentials."""
import http.server
import json
import pathlib
import ssl
import sys
import threading

phase_path, cert, key = (pathlib.Path(p) for p in sys.argv[1:])
clients = {
    "binge": ("X-BingeMote-Token", "ab" * 32),
    "zephyr": ("X-Zephyr-VLC-Remote-Token", "cd" * 32),
}
log_lock = threading.Lock()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass  # Intentional allowlist logging below: no headers or raw request data.

    def reply(self, status, response):
        raw = json.dumps(response).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def handle_request(self):
        roles = [role for role, (header, token) in clients.items() if self.headers.get(header) == token]
        if len(roles) != 1:
            return self.reply(401, {"error": "test client not recognized"})
        role = roles[0]
        phase = int(phase_path.read_text())
        if self.path == "/ping":
            return self.reply(200, {})
        if self.path == "/volume/get":
            return self.reply(200, {"volume": 50, "mute": False})
        if self.path != "/vlc/relay" or self.command != "POST":
            return self.reply(404, {})
        length = int(self.headers.get("Content-Length", "0"))
        if not 1 <= length <= 8192:
            return self.reply(400, {})
        body = json.loads(self.rfile.read(length))
        page = body.get("page")
        if body.get("query") or page not in ("playlist.json", "status.json"):
            return self.reply(400, {})
        item = 80 + phase
        playing = phase in (1, 2)
        owner = "binge" if phase == 1 else "zephyr"
        if page == "status.json":
            result = {"state": "playing" if playing else "stopped", "time": 12, "length": 3600,
                      "volume": 128, "currentplid": item if playing else -1}
        elif playing:
            result = {"uri": f"http://127.0.0.1:8901/m/{item:032x}", "itemId": item, "own": owner == role}
            if result["own"]:
                result.update(title=f"Fixture Movie {'One' if phase == 1 else 'Two'}", tapStamp=f"{item:064x}")
        else:
            result = {}
        self.reply(200, result)
        with log_lock:
            print(f"{phase} {role} {page}", flush=True)

    do_POST = do_GET = handle_request


with http.server.ThreadingHTTPServer(("127.0.0.1", 47891), Handler) as server:
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(certfile=cert, keyfile=key)
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    print("READY", flush=True)
    server.serve_forever()
