"""Colab session lifetime: local server, automatic startup tunnel chain and the status cards.

`run()` never raises into the notebook. Every failure becomes a card with plain-language reasons,
numbered steps and a redacted "Copy diagnostics" text. There is no provider choice: the chain
(cloudflared http2, cloudflared quic, pinggy, localhost.run) runs by itself, in order.
"""
import os
import tempfile
import threading
import time
import urllib.request
from contextlib import ExitStack

from . import failure
from . import pairing_card as cards
from .blackbox import BlackBox, INTERVAL_S as BLACKBOX_INTERVAL, Rendezvous, rv_url_from_env
from .connection import encode_code
from .keepalive import STATUS_EVERY, KeepAlive
from .context import Context
from . import priority
from .launcher import start_server
from .supervisor import Supervisor
from .tunnel import Registry, Timeouts, kill_leftovers, open_tunnel
from .tunnel_bin import ensure_cloudflared, verify_binary
from .tunnel_diag import UNKNOWN, Redactor, TunnelFailure, format_probe, probe_network


def _default_display():
    try:
        from IPython.display import HTML, display
        handle = display(HTML(""), display_id=True)
        return lambda card: handle.update(HTML(card))
    except Exception:  # noqa: BLE001 - no notebook: cards simply go nowhere
        return lambda card: None


def _default_status_display():
    """A second display slot, below the card, for the one-line live status (updated in place)."""
    try:
        from IPython.display import HTML, display
        handle = display(HTML(""), display_id=True)
        return lambda html: handle.update(HTML(html))
    except Exception:  # noqa: BLE001
        return lambda html: None


def colab_unassign():
    """Release this Colab runtime (GPU, RAM, disk and the usage quota stop being consumed).

    `google.colab.runtime.unassign()` is Colab's documented call for a notebook to disconnect and delete its own
    runtime. It never returns on success: the virtual machine is gone, so everything must be flushed first.
    Raises ImportError outside Colab."""
    from google.colab import runtime  # noqa: PLC0415 - only exists inside Colab
    runtime.unassign()


def release_runtime(releaser=None, log=lambda message: None):
    """-> 'released' (call made) | 'unavailable' (not in Colab) | 'failed' (call raised). Never raises."""
    try:
        (releaser or colab_unassign)()
        return "released"
    except ImportError:
        return "unavailable"
    except Exception as exc:  # noqa: BLE001
        log(f"Releasing the Colab runtime failed: {type(exc).__name__}: {str(exc)[:160]}")
        return "failed"


def usable_dir(preferred, fallback_prefix="msd-content-"):
    """`preferred` if it can be created and written, else a private temp dir (so a missing or read-only
    /content, e.g. outside Colab, never stops the session)."""
    try:
        os.makedirs(preferred, exist_ok=True)
        probe = os.path.join(preferred, f".msd-write-test-{os.getpid()}")
        with open(probe, "w") as handle:
            handle.write("ok")
        os.remove(probe)
        return str(preferred)
    except OSError:
        return tempfile.mkdtemp(prefix=fallback_prefix)


class StepClock:
    """Monotonic time for the sequential server and tunnel stages."""

    def __init__(self, stages, clock=None):
        durations = dict(stages)
        self.finished = [durations.get("install"), durations.get("backend")]
        self.clock = clock or time.monotonic
        self.started = self.clock()

    def elapsed(self):
        return self.clock() - self.started

    def advance(self):
        now = self.clock()
        self.finished.append(now - self.started)
        self.started = now

    def card(self, *, attempt=None, note=None):
        return cards.progress_card(len(self.finished), self.elapsed(), self.finished, attempt=attempt, note=note)


def run(binary=None, *, content_dir="/content", log_dir="/content/logs", display_card=None, wait=True,
        boot=None, started=None, timeouts=None, opener=None, ensure_binary=None, probe=None,
        poll_every=1.0, rv_url=None, heartbeat_every=BLACKBOX_INTERVAL, display_status=None, status_every=STATUS_EVERY,
        releaser=None):
    """Start the API, open a public tunnel, show the connection card and keep it alive.

    binary: path of a cloudflared program the notebook already fetched (verified again before use).
    boot: facts from the notebook for diagnostics and cards (ref, ref_note, stages, gpu, note).
    opener/ensure_binary/probe: injection points for tests; production uses the real ones.
    """
    original_content = str(content_dir)
    content_dir = usable_dir(original_content)
    if content_dir != original_content and str(log_dir).startswith(original_content):
        log_dir = content_dir + str(log_dir)[len(original_content):]
    log_dir = usable_dir(log_dir, "msd-logs-") if not os.path.isdir(log_dir) else log_dir
    boot = dict(boot or {})
    started = time.monotonic() if started is None else started
    display_card = display_card or _default_display()
    timeouts = timeouts or Timeouts()
    opener = opener or open_tunnel
    ensure_binary = ensure_binary or ensure_cloudflared
    probe = probe or probe_network
    redact = Redactor()
    state = {"ctx": None}

    def show(card):
        try:
            display_card(card)
        except Exception:  # noqa: BLE001 - a display problem must never stop the session
            pass

    def elapsed():
        return time.monotonic() - started

    def log(message):
        ctx = state["ctx"]
        if ctx is not None:
            ctx.bus.info("system", "connection", redact(message))

    def fail(kind, headline=None, likely=None, steps=None, attempts=(), probe_lines=(), tail=(), extra=()):
        what, why, todo = failure.explain(kind)
        text = failure.build_diagnostics(redact, headline=headline or what, kind=kind, attempts=attempts,
                                         probe_lines=probe_lines, tail=tail, boot=boot, extra=extra)
        show(cards.failure_card(redact(headline or what), likely or why, steps or todo, text, attempts, probe_lines))

    def tunnel_failed(exc, headline=None, steps=None, likely=None):
        try:
            lines = format_probe(probe())
        except Exception:  # noqa: BLE001
            lines = ["The network check could not run."]
        last = exc.attempts[-1].detail.splitlines() if exc.attempts else []
        fail(exc.kind, headline=headline, likely=likely, steps=steps, attempts=exc.attempts,
             probe_lines=lines, tail=last)

    note = boot.get("note")
    steps = StepClock(boot.get("stages") or ())
    with ExitStack() as stack:
        try:
            show(steps.card(note=note))
            priority.warm()  # probe nice/ionice once, before any tunnel exists
            registry = Registry(content_dir)
            registry.kill_stale(log=lambda m: None)  # processes of an earlier run of this cell
            ctx = Context(content_dir=content_dir, log_dir=log_dir)
            state["ctx"] = ctx
            redact.add(ctx.token)
            stack.callback(ctx.close)
            stop = threading.Event()
            ctx.shutdown_cb = stop.set
            try:
                server = start_server(ctx)
            except Exception as exc:  # noqa: BLE001
                fail(UNKNOWN, headline="The local MotionSalt API did not start.",
                     likely="The server inside this Colab runtime could not start.",
                     extra=[f"server error: {type(exc).__name__}: {str(exc)[:200]}"])
                return
            stack.callback(server.stop)
            log(f"Local server ready in {elapsed():.2f}s")
            steps.advance()
            show(steps.card(note=note))

            # Resolve cloudflared; a missing binary only disables the cloudflared strategies.
            cf_path, cf_error = None, None
            try:
                good, version = (verify_binary(binary) if binary else (False, ""))
                cf_path, version = (binary, version) if good else ensure_binary(content_dir, log=log)
                boot["cloudflared"] = str(version)[:120]
            except TunnelFailure as exc:
                cf_error = str(exc)
                log("cloudflared is not usable: " + cf_error[:160])
            except Exception as exc:  # noqa: BLE001
                cf_error = f"{type(exc).__name__}: {str(exc)[:160]}"

            def status(progress):
                if progress.get("phase") in ("opening", "checking"):
                    show(steps.card(attempt=progress, note=note))

            def open_one(on_status):
                return opener(server.port, binary=cf_path, binary_error=cf_error, timeouts=timeouts,
                              redact=redact, registry=registry, on_status=on_status, log=log)

            try:
                tunnel = open_one(status)
            except TunnelFailure as exc:
                tunnel_failed(exc)
                return
            current = {"tunnel": tunnel, "sup": None}
            stack.callback(lambda: current["tunnel"].close())
            log(f"Tunnel ready via {tunnel.label} in {elapsed():.2f}s")
            base = rv_url_from_env() if rv_url is None else rv_url
            rendezvous = Rendezvous(base, ctx.session_id, ctx.token)
            box = BlackBox(ctx, rendezvous, redact, interval=heartbeat_every)
            box.url = tunnel.url
            box.tunnel = lambda: {"alive": current["tunnel"].alive(), "provider": current["tunnel"].label,
                                  "restarts": current["sup"].restarts if current["sup"] else 0,
                                  "exit_code": current["tunnel"].exit_code()}
            box.cf_lines = lambda: (current["sup"].last_exit_lines if current["sup"] else []) + \
                current["tunnel"].live_tail()
            # One-second vitals for the phone: reads counters only (see msd/vitals.py).
            ctx.vitals.redact = redact
            ctx.vitals.tunnel = box.tunnel
            # `rv` goes into the code only if the Worker really took the registration.
            registered = bool(base) and rendezvous.put(tunnel.url, box.snapshot())
            code = encode_code(tunnel.url, ctx.token, ctx.session_id, rv=base if registered else None)
            show(cards.pairing_card(code, tunnel.label, notice=note))
            if not wait:
                return
            if base:
                ctx.on_job_change = box.poke
                box.install_handlers()
                box.start()
                stack.callback(box.stop)
            state["box"] = box

            def keep_alive():
                while not stop.wait(30):
                    req = urllib.request.Request(f"http://127.0.0.1:{server.port}/api/v1/health",
                                                 headers={"Authorization": "Bearer " + ctx.token})
                    try:
                        with urllib.request.urlopen(req, timeout=3):
                            pass
                    except OSError:
                        ctx.bus.warn("system", "connection", "Local API health check failed")

            thread = threading.Thread(target=keep_alive, daemon=True, name="msd-keepalive")
            thread.start()

            def finish():
                stop.set()
                thread.join(4)

            stack.callback(finish)

            def reopen():
                return opener(server.port, binary=cf_path, binary_error=cf_error,
                              timeouts=Timeouts(rounds=1) if timeouts.rounds > 1 else timeouts,
                              redact=redact, registry=registry, on_status=lambda e: None, log=log)

            def announce(new):
                current["tunnel"] = new
                box.url = new.url
                ok = bool(base) and rendezvous.put(new.url, box.snapshot())
                fresh = encode_code(new.url, ctx.token, ctx.session_id, rv=base if (ok or registered) else None)
                show(cards.pairing_card(fresh, new.label, notice=(
                    "The address changed. The app reconnects by itself; if it does not, pair with this code.")))
                ctx.bus.warn("system", "connection", f"Tunnel restarted via {new.label}; new address ready.")
                box.poke()

            sup = Supervisor(tunnel, reopen, on_new=announce, poll_every=poll_every,
                             log=lambda m: ctx.bus.warn("system", "connection", redact(m)))
            current["sup"] = sup

            def end_supervisor():
                if not sup.stop():
                    kill_leftovers(content_dir)  # a restart was still in progress

            stack.callback(end_supervisor)
            sup.start()
            # The cell stays "executing" for the whole life of the server. Each pass does cheap, genuine work
            # at normal priority (heavy children are niced): count loop lag, refresh ONE status line every
            # ~25 s. It never probes, closes or replaces the tunnel, the server or a worker.
            if display_status is None and wait:
                status_out = _default_status_display()
            else:
                status_out = display_status
            ka = KeepAlive(ctx, status_out, tunnel=box.tunnel, every=status_every)
            state["ka"] = ka
            ctx.keepalive = ka
            while not stop.wait(poll_every):
                ka.tick(poll_every)
            box.final("user_stopped")
            ka.stopped("Session stopped.")
        except KeyboardInterrupt:
            if state.get("box"):
                state["box"].final("cell_interrupted")
            if state.get("ka"):
                state["ka"].stopped("Session stopped.")
            show(cards.stopped_card())
        except TunnelFailure as exc:
            tunnel_failed(exc)
        except Exception as exc:  # noqa: BLE001 - the notebook must never show a traceback
            fail(UNKNOWN, headline="MotionSalt hit an unexpected problem while starting.",
                 likely="An internal step failed. This is usually temporary.",
                 extra=[f"error: {type(exc).__name__}: {str(exc)[:240]}"])
    # The user pressed Stop in the app: everything above is closed (jobs cancelled, tunnel and server stopped,
    # final status sent). Only now is it safe to release the runtime, because that destroys this machine.
    ended = state["ctx"]
    if ended is not None and ended.stopping and ended.release_runtime:
        show(cards.session_ended_card(True))
        outcome = release_runtime(releaser, log=lambda m: None)
        if outcome != "released":
            show(cards.session_ended_card(False, outcome))
        return outcome
