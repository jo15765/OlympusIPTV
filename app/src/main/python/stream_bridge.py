import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from streamlink import Streamlink
from streamlink.exceptions import NoPluginError

_lock = threading.Lock()
_server = None
_stream = None
_thread = None


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        return

    def do_GET(self):
        stream = _stream
        if stream is None:
            self.send_error(503)
            return
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            while True:
                chunk = stream.read(32 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            return


def stop():
    global _server, _stream, _thread
    with _lock:
        server = _server
        stream = _stream
        _server = None
        _stream = None
        _thread = None
    if server is not None:
        server.shutdown()
        server.server_close()
    if stream is not None:
        try:
            stream.close()
        except Exception:
            pass


def start(url, user_agent, referer, proxy=""):
    global _server, _stream, _thread
    stop()
    session = Streamlink()
    headers = {}
    if user_agent:
        headers["User-Agent"] = user_agent
    if referer:
        headers["Referer"] = referer
    if headers:
        session.set_option("http-headers", headers)
    if proxy:
        session.set_option("http-proxy", proxy)
    streams = None
    try:
        streams = session.streams(url)
    except NoPluginError:
        streams = None
    if not streams:
        direct = url if url.startswith("httpstream://") else "httpstream://" + url
        streams = session.streams(direct)
    if not streams:
        raise RuntimeError("Streamlink found no stream")
    chosen = streams.get("best") or streams.get("worst") or next(iter(streams.values()))
    opened = chosen.open()
    server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    with _lock:
        _stream = opened
        _server = server
        _thread = thread
    thread.start()
    host, port = server.server_address
    return "http://%s:%s/live.ts" % (host, port)
