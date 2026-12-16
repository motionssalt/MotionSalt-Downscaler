"""Restart a tunnel only after its process has exited.

The supervisor looks at nothing but ``tunnel.alive()`` (``proc.poll()``). It never requests the public
address and never closes, signals or replaces a process that is still running.
"""
import threading
import time
from collections import deque


class Supervisor:
    def __init__(self, tunnel, reopen, on_new=lambda t: None, log=lambda m: None, poll_every=1.0,
                 window_s=600.0, max_in_window=10, slow_s=120.0, base_s=2.0, cap_s=30.0,
                 clock=time.monotonic):
        self.tunnel, self.reopen, self.on_new, self.log = tunnel, reopen, on_new, log
        self.poll_every, self.window_s, self.max_in_window = poll_every, window_s, max_in_window
        self.slow_s, self.base_s, self.cap_s, self.clock = slow_s, base_s, cap_s, clock
        self.restarts = 0
        self.last_exit_lines = []
        self._recent = deque()
        self._halt = threading.Event()
        self._thread = None

    def delay(self, failures):
        """Seconds to wait before the next start. First restart after an exit is immediate."""
        now = self.clock()
        while self._recent and now - self._recent[0] >= self.window_s:
            self._recent.popleft()
        if len(self._recent) >= self.max_in_window:
            return self.slow_s
        n = max(failures, len(self._recent))
        return 0.0 if n == 0 else min(self.cap_s, self.base_s * 2 ** (n - 1))

    def step(self):
        """One check. Returns True when a new tunnel was installed."""
        if self.tunnel.alive():
            return False
        dead = self.tunnel
        self.last_exit_lines = list(getattr(dead, "live_tail", lambda: [])())
        self.log("The tunnel process stopped; starting a new one (your job keeps running).")
        try:
            dead.close()  # the process is already gone: this only releases pipes and the registry entry
        except Exception:  # noqa: BLE001
            pass
        failures = 0
        while not self._halt.is_set():
            if self._halt.wait(self.delay(failures)):
                return False
            self._recent.append(self.clock())
            try:
                new = self.reopen()
            except Exception as exc:  # noqa: BLE001 - never give up
                failures += 1
                self.log(f"Could not restart the tunnel yet (try {failures}): {type(exc).__name__}")
                continue
            if self._halt.is_set():
                new.close()
                return False
            self.tunnel = new
            self.restarts += 1
            try:
                self.on_new(new)
            except Exception as exc:  # noqa: BLE001
                self.log(f"New tunnel is up but announcing it failed: {type(exc).__name__}")
            return True
        return False

    def start(self):
        def loop():
            while not self._halt.wait(self.poll_every):
                try:
                    self.step()
                except Exception as exc:  # noqa: BLE001
                    self.log(f"Tunnel supervisor error: {type(exc).__name__}")

        self._thread = threading.Thread(target=loop, daemon=True, name="msd-supervisor")
        self._thread.start()

    def stop(self, timeout=4.0):
        """Stop supervising. True when the thread has finished."""
        self._halt.set()
        if self._thread:
            self._thread.join(timeout)
            return not self._thread.is_alive()
        return True
