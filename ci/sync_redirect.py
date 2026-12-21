"""A sync server in front of another one that moves the sync elsewhere: it passes every request through to
`backend` except the sync's first request (`/sync/meta`), which it answers with a permanent redirect (HTTP 308)
to `location`, as a server that names a new endpoint does. The Anki core follows that redirect to any host.

Used by flow_test.py; standard library only.
"""
import http.client
import http.server
import threading
import urllib.parse

# Not passed on: they describe this hop, not the request.
HOP_HEADERS = {"host", "content-length", "transfer-encoding", "connection", "keep-alive"}


def read_body(handler):
    """The request body, also when it comes chunked (the core streams its zstd body)."""
    if handler.headers.get("Transfer-Encoding", "").lower() == "chunked":
        data = b""
        while True:
            size = int(handler.rfile.readline().split(b";")[0].strip(), 16)
            if size == 0:
                while handler.rfile.readline() not in (b"\r\n", b"\n", b""):
                    pass
                return data
            data += handler.rfile.read(size)
            handler.rfile.readline()
    return handler.rfile.read(int(handler.headers.get("Content-Length", 0)))


def start(backend, location):
    """Starts the server on a free port of all interfaces in a daemon thread; returns it (`.shutdown()` stops it)
    and its port."""
    target = urllib.parse.urlsplit(backend)

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def reply(self, status, headers, body=b""):
            self.send_response(status)
            for name, value in headers:
                self.send_header(name, value)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True

        def do_POST(self):
            body = read_body(self)
            if self.path.rstrip("/").endswith("/meta"):
                self.reply(308, [("Location", location)])
                return
            conn = http.client.HTTPConnection(target.hostname, target.port, timeout=60)
            try:
                headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP_HEADERS}
                conn.request("POST", self.path, body, headers)
                resp = conn.getresponse()
                data = resp.read()
                self.reply(resp.status, [(k, v) for k, v in resp.getheaders() if k.lower() not in HOP_HEADERS], data)
            finally:
                conn.close()

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("0.0.0.0", 0), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]
