import socket
import threading
import time

import uvicorn

from .server import create_app


def find_free_port(start=8000, end=8100):
    for p in range(start, end):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", p))
                return p
            except OSError:
                continue
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class ServerHandle:
    def __init__(self, server, thread, port):
        self.server, self.thread, self.port = server, thread, port

    def stop(self):
        self.server.should_exit = True
        self.thread.join(timeout=10)


def start_server(ctx, host="127.0.0.1", port=None):
    port = port or find_free_port()
    cfg = uvicorn.Config(create_app(ctx), host=host, port=port, log_level="warning",
                         access_log=False, ws_ping_interval=20, ws_ping_timeout=20)
    server = uvicorn.Server(cfg)
    th = threading.Thread(target=server.run, daemon=True, name="msd-uvicorn")
    th.start()
    for _ in range(100):
        if server.started:
            break
        time.sleep(0.1)
    else:
        raise RuntimeError("server did not start in 10 seconds")
    ctx.bus.info("system", "server", f"API server listening on 127.0.0.1:{port}")
    return ServerHandle(server, th, port)
