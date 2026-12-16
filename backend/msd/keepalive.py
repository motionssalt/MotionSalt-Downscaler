"""The executing cell's own light work: a live status line and a loop-lag meter (keep-alive round, K1).

The notebook cell stays in the "executing" state for the whole life of the server (see `colab.run`).
Once a minute is far too coarse to be useful, so about every 25 s it updates ONE status line in place
(a display handle: bounded output, nothing accumulates). This is genuine kernel work and genuine
output, exactly what a person running a long cell would have. It is not simulated user input.

`KeepAlive.tick()` never touches the tunnel, the server or a worker: it reads a few counters.
"""
import html
import time

STATUS_EVERY = 25.0


def _span(seconds):
    seconds = int(max(0, seconds))
    h, rest = divmod(seconds, 3600)
    m, s = divmod(rest, 60)
    return f"{h} h {m:02d} min" if h else (f"{m} min {s:02d} s" if m else f"{s} s")


def status_html(uptime_s, busy, tunnel_ok, provider, clock_text, lag_ms):
    parts = ["MotionSalt is running", "up " + _span(uptime_s), "working" if busy else "idle",
             "tunnel " + ("ok" if tunnel_ok else "stopped") + (f" ({html.escape(provider)})" if provider else ""),
             clock_text]
    return ('<div class="msd-status" role="status" aria-live="off" style="font:13px/1.4 system-ui,sans-serif;'
            'color:#4a635e;margin:2px 0 8px;max-width:480px;margin-inline:auto" data-lag-ms="%d">%s</div>'
            % (lag_ms, " &middot; ".join(parts)))


class KeepAlive:
    def __init__(self, ctx, show=None, *, tunnel=None, every=STATUS_EVERY, clock=time.monotonic, wall=time.time):
        self.ctx, self.show, self.tunnel = ctx, show, tunnel or (lambda: {})
        self.every, self.clock, self.wall = every, clock, wall
        self.started = clock()
        self.last_tick = self.started
        self.last_status = None
        self.updates = 0
        self.max_lag_ms = 0
        self.last_lag_ms = 0

    def busy(self):
        try:
            return bool(self.ctx.activity.active())
        except Exception:  # noqa: BLE001
            return False

    def tick(self, expected=1.0):
        """Call about once per `expected` seconds from the cell's own loop. Returns True if a status was shown."""
        now = self.clock()
        lag = max(0.0, (now - self.last_tick) - expected)
        self.last_tick = now
        self.last_lag_ms = int(lag * 1000)
        self.max_lag_ms = max(self.max_lag_ms, self.last_lag_ms)
        if self.last_status is not None and now - self.last_status < self.every:
            return False
        self.last_status = now
        if self.show is None:
            return False
        try:
            info = self.tunnel() or {}
            stamp = time.strftime("%H:%M:%S UTC", time.gmtime(self.wall()))
            self.show(status_html(now - self.started, self.busy(), info.get("alive", True),
                                  info.get("provider"), "updated " + stamp, self.last_lag_ms))
            self.updates += 1
            return True
        except Exception:  # noqa: BLE001 - a display problem must never end the session
            return False

    def stopped(self, text="Session stopped."):
        if self.show is not None:
            try:
                self.show('<div class="msd-status" role="status" style="font:13px system-ui,sans-serif;color:#4a635e;'
                          'max-width:480px;margin-inline:auto">%s</div>' % html.escape(text))
            except Exception:  # noqa: BLE001
                pass
