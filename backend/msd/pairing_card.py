"""Render the notebook pairing panel without loading network assets."""
import base64
import html
import io

from .connection import decode_code, deep_link, intent_link

STEPS = ('Install API dependencies', 'Fetch backend', 'Start server', 'Open secure tunnel')
_STYLE = '''<style>
.msd-card{color-scheme:light dark;--surface:#f4fbf9;--raised:#e3f2ee;--edge:#65837e;--ink:#14221f;--muted:#374e49;--accent:#005048;--button:#006b62;--on-button:#fff;--error:#ffdad6;--on-error:#410002;color:var(--ink);background:var(--surface);border:1px solid var(--edge);border-radius:24px;font:16px/1.5 system-ui,sans-serif;box-sizing:border-box;width:100%;max-width:480px;margin:8px auto;padding:clamp(16px,5vw,24px);overflow-wrap:anywhere;text-align:left}
@media(prefers-color-scheme:dark){.msd-card{--surface:#131f1d;--raised:#253531;--edge:#7a9a93;--ink:#e0efeb;--muted:#b6cbc6;--accent:#80d9c7;--button:#80d9c7;--on-button:#00201b;--error:#642320;--on-error:#ffdad6}}
.msd-card *{box-sizing:border-box}.msd-card h2{font-size:1.625rem;line-height:1.2;margin:8px 0}.msd-card p{color:var(--muted);margin:8px 0 16px}.msd-card .msd-brand{letter-spacing:.1em;font-size:.75rem;font-weight:750;color:var(--accent);text-transform:uppercase;display:flex;gap:8px;align-items:center}
.msd-card .msd-btn,.msd-card summary{font:inherit;font-weight:650;min-height:48px;display:flex;align-items:center;justify-content:center;text-align:center;padding:8px 14px;border-radius:24px;cursor:pointer;color:var(--accent);background:var(--raised);text-decoration:none;border:0}.msd-card .msd-primary{min-height:56px;background:var(--button);color:var(--on-button);font-size:1.0625rem}.msd-card a:focus-visible,.msd-card summary:focus-visible,.msd-card input:focus-visible,.msd-card button:focus-visible{outline:3px solid var(--accent);outline-offset:3px}
.msd-card .msd-secondary{background:transparent;text-decoration:underline}.msd-card details{margin-top:12px}.msd-card summary{justify-content:flex-start}.msd-card summary::before{content:'+';margin-right:8px}.msd-card details[open] summary::before{content:'−'}.msd-card figure{margin:12px 0 0;text-align:center}.msd-card img{display:block;width:min(168px,100%);height:auto;border-radius:8px;margin:0 auto 8px;image-rendering:pixelated}.msd-card figcaption{font-size:.875rem;color:var(--muted)}
.msd-card .msd-code{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px;align-items:center;margin:12px 0 4px}.msd-card .msd-codefield{display:block;min-width:0;position:relative}.msd-card .msd-short{position:absolute;pointer-events:none;inset:0;display:flex;align-items:center;padding:0 10px;color:var(--ink);font:14px/1 monospace;overflow:hidden;white-space:nowrap}.msd-card input:not(:focus){color:transparent}.msd-card .msd-codefield:focus-within .msd-short{display:none}.msd-card input{min-width:0;width:100%;height:48px;border:1px solid var(--edge);border-radius:12px;padding:0 10px;color:var(--ink);background:var(--raised);font:14px/1 monospace}.msd-card .msd-feedback{display:block;min-height:1.5em;font-size:.875rem;color:var(--accent)}
.msd-card ol{display:grid;gap:8px;margin:16px 0 0;padding:0;list-style:none}.msd-card li{background:var(--raised);border-radius:12px;padding:9px 12px;display:grid;grid-template-columns:20px minmax(0,1fr) auto;gap:8px;align-items:center}.msd-card small{color:var(--muted)}.msd-card .msd-indicator{color:var(--accent);width:16px;height:16px;display:flex;align-items:center;justify-content:center}.msd-card [data-active] .msd-indicator{border:2px solid var(--edge);border-top-color:var(--accent);border-radius:50%;animation:msd-spin .8s linear infinite}.msd-card .msd-error{background:var(--error);color:var(--on-error);border-radius:14px;padding:12px}.msd-card pre{white-space:pre-wrap;font:14px/1.5 monospace}@keyframes msd-spin{to{transform:rotate(1turn)}}@media(prefers-reduced-motion:reduce){.msd-card [data-active] .msd-indicator{animation:none}}
.msd-card ul.msd-fix{display:block;margin:6px 0 4px;padding:0 0 0 1.2em;list-style:disc;color:var(--muted)}.msd-card ul.msd-fix li{display:list-item;background:none;border-radius:0;padding:3px 0}
@media(max-width:300px){.msd-card .msd-code{grid-template-columns:1fr}}
.msd-card ol.msd-fix{display:block;margin:4px 0 16px;padding:0 0 0 1.4em;list-style:decimal;color:var(--muted)}.msd-card ol.msd-fix li{display:list-item;background:none;border-radius:0;padding:3px 0}
.msd-card .msd-note{background:var(--raised);color:var(--ink);border-radius:14px;padding:12px;margin:8px 0 16px}.msd-card .msd-meta{font-size:.875rem;color:var(--muted);margin:0 0 8px}
.msd-card textarea{display:block;width:100%;min-height:140px;border:1px solid var(--edge);border-radius:12px;padding:10px;color:var(--ink);background:var(--raised);font:12px/1.5 monospace;resize:vertical}.msd-card button.msd-btn{width:100%}.msd-card .msd-attempts{margin:8px 0;padding:0;list-style:none;display:grid;gap:6px}.msd-card .msd-attempts li{display:block;font-size:.875rem;color:var(--muted)}
.msd-card .msd-wake{display:flex;flex-wrap:wrap;align-items:center;gap:4px 12px;min-height:48px;color:var(--ink);margin-top:8px}.msd-card .msd-wake[hidden]{display:none}.msd-card .msd-wake input{width:24px;height:24px;min-width:24px;border:0;padding:0;accent-color:var(--button)}.msd-card .msd-wake-msg{flex-basis:100%;font-size:.8125rem;color:var(--muted)}
.msd-card .msd-brand img{width:24px;height:24px;margin:0;border-radius:0;image-rendering:auto;flex:none}
</style>'''
_BRAND = '<div class="msd-brand"><img alt="" width="24" height="24" src="data:image/svg+xml;base64,PD94bWwgdmVyc2lvbj0iMS4wIiBlbmNvZGluZz0iVVRGLTgiPz4KPHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCAxMDggMTA4IiB3aWR0aD0iMTI4IiBoZWlnaHQ9IjEyOCI+CiAgPGRlZnM+CiAgICA8bGluZWFyR3JhZGllbnQgaWQ9Im1fc2lsdmVyIiB4MT0iMCUiIHkxPSIwJSIgeDI9IjEwMCUiIHkyPSIxMDAlIj4KICAgICAgPHN0b3Agb2Zmc2V0PSIwJSIgc3RvcC1jb2xvcj0iI0ZGRkZGRiIvPgogICAgICA8c3RvcCBvZmZzZXQ9IjU1JSIgc3RvcC1jb2xvcj0iI0QyRTRGRiIvPgogICAgICA8c3RvcCBvZmZzZXQ9IjEwMCUiIHN0b3AtY29sb3I9IiM1Q0E3RkYiLz4KICAgIDwvbGluZWFyR3JhZGllbnQ+CiAgPC9kZWZzPgogIDxyZWN0IHg9IjQiIHk9IjQiIHdpZHRoPSIxMDAiIGhlaWdodD0iMTAwIiByeD0iMjQiIGZpbGw9IiMwNDA1MDgiLz4KICA8cGF0aCBmaWxsPSJ1cmwoI21fc2lsdmVyKSIgZD0iTTI5LjEyLDM1LjA0TDQ4LjU2LDUzLjIxTDQzLjI5LDU4LjM5TDM2LjU1LDUxLjc1TDM2LjU1LDY2LjU3TDI5LjEyLDczLjkzWk02Ni4xOSwzOS4yOUw3MS40NSwzOS4yOUw3MS40NSw0NC42NEw0MS41MCw3NC4xM0wzMC41Niw3NC4xM1pNNzEuODYsNDcuOTNMNzEuODYsNzQuMTNMNjQuNDMsNzQuMTNMNjQuNDMsNjIuMjJMNTguNjEsNjcuNzhMNTEuNzMsNjcuNzhaTTc2LjA3LDMzLjg3TDc4Ljg4LDMzLjg3TDc4Ljg4LDM2Ljc1TDc2LjA3LDM2Ljc1Wk03Mi4yNiwzNi44MUw3NS4xMywzNi44MUw3NS4xMywzOS43Nkw3Mi4yNiwzOS43NlpNNjguMzEsMzYuODFMNjkuOTIsMzYuODFMNjkuOTIsMzguNDJMNjguMzEsMzguNDJaTTc2LjA3LDQwLjM2TDc3LjY3LDQwLjM2TDc3LjY3LDQxLjk2TDc2LjA3LDQxLjk2Wk03My41Myw0Mi44M0w3NS4xMyw0Mi44M0w3NS4xMyw0NC41MEw3My41Myw0NC41MFoiLz4KPC9zdmc+Cg==">MotionSalt Downscaler</div>'
# Keep both user-gesture links: Android Chromium and iframe policies vary.
_COPY = '''const card=this.closest('.msd-card'),input=card.querySelector('input');const feedback=card.querySelector('output');const button=this;const select=()=>{input.focus();input.select();input.setSelectionRange(0,input.value.length)};const fallback=()=>{select();try{return document.execCommand('copy')}catch(e){return false}};const show=ok=>{clearTimeout(button.msdTimer);button.textContent=ok?'Copied':'Copy code';feedback.textContent=ok?'Connection code copied.':'Code selected. Use Copy in your browser.';if(ok){button.focus();button.msdTimer=setTimeout(()=>{button.textContent='Copy code';feedback.textContent=''},2000)}};if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(input.value).then(()=>show(true),()=>show(fallback()))}else{show(fallback())}'''

_COPY_DIAG = '''const card=this.closest('.msd-card'),area=card.querySelector('textarea');const feedback=card.querySelector('output');const button=this;const select=()=>{const d=card.querySelector('details');if(d)d.open=true;area.focus();area.select();area.setSelectionRange(0,area.value.length)};const fallback=()=>{select();try{return document.execCommand('copy')}catch(e){return false}};const show=ok=>{clearTimeout(button.msdTimer);button.textContent=ok?'Copied':'Copy diagnostics';feedback.textContent=ok?'Diagnostics copied. They contain no code or token.':'Text selected. Use Copy in your browser.';if(ok){button.msdTimer=setTimeout(()=>{button.textContent='Copy diagnostics';feedback.textContent=''},2500)}};if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(area.value).then(()=>show(true),()=>show(fallback()))}else{show(fallback())}'''

# Optional, off by default, hidden where the browser (or the output frame) has no Screen Wake Lock.
# This is the browser's own, user-chosen feature; it simulates no input.
_WAKE = '''<label class="msd-wake" hidden><input type="checkbox" role="switch" aria-label="Keep screen awake"/><span>Keep screen awake</span><span class="msd-wake-msg" role="status" aria-live="polite"></span></label><script>(()=>{const s=document.currentScript,l=s&&s.previousElementSibling;if(!l||!("wakeLock" in navigator))return;l.hidden=false;const b=l.querySelector("input"),m=l.querySelector(".msd-wake-msg");let k=null;const take=async()=>{try{k=await navigator.wakeLock.request("screen");k.addEventListener("release",()=>{k=null});m.textContent="The screen stays on while this page is visible."}catch(e){b.checked=false;m.textContent="Not available in this browser."}};b.addEventListener("change",()=>{if(b.checked){take()}else{if(k)k.release();k=null;m.textContent=""}});document.addEventListener("visibilitychange",()=>{if(b.checked&&!k&&document.visibilityState==="visible")take()})})()</script>'''


def _card(state, body):
    return f'{_STYLE}<section class="msd-card" data-state="{state}" aria-label="MotionSalt connection" aria-live="polite">{_BRAND}{body}</section>'


def _attempt_text(attempt):
    if not attempt:
        return None
    provider = html.escape(str(attempt.get('provider', 'a provider')))
    n = int(attempt.get('attempt', 1))
    of = int(attempt.get('of', 1))
    if attempt.get('phase') == 'checking':
        return f"Verifying {provider} connection (attempt {n} of {of})..."
    return f"Trying {provider} (attempt {n} of {of})."


def _note(note):
    return f'<p class="msd-note" role="status">{html.escape(note)}</p>' if note else ''


_TICK = '''<script>(()=>{const s=document.currentScript,e=s?.previousElementSibling?.querySelector("[data-running-ms]");if(!e)return;const ms=Number(e.dataset.runningMs),start=performance.now();const id=setInterval(()=>{if(!e.isConnected){clearInterval(id);return}e.textContent=((ms+performance.now()-start)/1000).toFixed(1)+"s"},200)})()</script>'''


def progress_card(step, elapsed, finished=(), attempt=None, note=None):
    rows = []
    for i, name in enumerate(STEPS):
        active = i == step
        done = i < step
        icon = '✓' if done else '○' if not active else ''
        status = 'Done' if done else 'Running' if active else 'Waiting'
        seconds = elapsed if active else finished[i] if done and i < len(finished) else None
        duration = f' · {seconds:.1f}s' if seconds is not None else ''
        if active:
            duration = f' · <span data-running-ms="{int(elapsed * 1000)}">{elapsed:.1f}s</span>'
        attrs = ' data-active aria-current="step"' if active else ''
        rows.append(f'<li{attrs}><span class="msd-indicator" aria-hidden="true">{icon}</span><span>{name}</span><small>{status}{duration}</small></li>')
    title = 'Opening a secure tunnel' if step == 3 else 'Starting MotionSalt'
    text = (_attempt_text(attempt) if step == 3 else None) or (
        'Usually 5 to 15 seconds. This tries several connection methods by itself.' if step == 3
        else 'Preparing the connection. Keep this cell running.')
    return _card('connecting' if step == 3 else 'starting',
                 f'<h2>{title}</h2><p>{text}</p>{_note(note)}<ol>{"".join(rows)}</ol>') + _TICK


def failure_card(headline, likely, steps, diagnostics, attempts=(), probe_lines=()):
    fix = ''.join(f'<li>{html.escape(x)}</li>' for x in steps)
    tried = ''.join(
        f'<li>{html.escape(a.label)}: {html.escape(a.kind.replace("_", " "))}</li>' for a in attempts)
    tried_block = f'<p class="msd-meta">Connection methods tried:</p><ul class="msd-attempts">{tried}</ul>' if tried else ''
    probe = f'<p class="msd-meta">Network check:</p><pre>{html.escape(chr(10).join(probe_lines))}</pre>' if probe_lines else ''
    copy = html.escape(_COPY_DIAG, quote=True)
    return _card('error', f'<h2>Could not connect</h2><p class="msd-error" role="alert">{html.escape(headline)}</p>'
                 f'<p><strong>Likely reason:</strong> {html.escape(likely)}</p>'
                 f'<p><strong>What to do:</strong></p><ol class="msd-fix">{fix}</ol>'
                 f'<button class="msd-btn msd-primary" type="button" onclick="{copy}">Copy diagnostics</button>'
                 '<output class="msd-feedback" role="status" aria-live="polite"></output>'
                 f'<details><summary>Show details</summary>{tried_block}{probe}'
                 f'<textarea readonly aria-label="Diagnostics" onfocus="this.select()">{html.escape(diagnostics)}</textarea></details>')


def error_card(message, details, steps=None, likely='Something unexpected stopped the start.'):
    """Generic failure card (any stage). `details` is the already redacted technical text."""
    return failure_card(message, likely, steps or ['Run this cell again.',
                        'Still failing? Choose Runtime > Disconnect and delete runtime, connect again and run this cell.',
                        'Open Show details, tap Copy diagnostics and send the text to the developer.'], details)


def stopped_card():
    return _card('stopped', '<h2>Session stopped</h2><p>The cell was stopped, so the app can no longer connect. '
                 'Run this cell again to start a new session.</p>')


def session_ended_card(releasing, outcome=None):
    """Shown after the app's Stop. `releasing`: the Colab runtime is being released now."""
    if releasing:
        return _card('stopped', '<h2>Session ended</h2><p>The app stopped this session. Releasing the Colab runtime '
                     'so the GPU and your usage quota are freed.</p>')
    if outcome == 'unavailable':
        return _card('stopped', '<h2>Session ended</h2><p>The app stopped this session. This is not a Colab runtime, '
                     'so nothing was released.</p>')
    return _card('stopped', '<h2>Session ended</h2><p>The app stopped this session, but Colab did not release the runtime. '
                 'Choose <b>Runtime &gt; Disconnect and delete runtime</b> to free the GPU.</p>')

_GUIDE = (
    '<details class="msd-guide" open><summary>How to use the app</summary>'
    '<ol class="msd-fix">'
    '<li><b>Connect.</b> Tap <b>Continue to App</b> above. Keep this cell running the whole time.</li>'
    '<li><b>Add your video.</b> In the app, start a new job and choose your video:'
    '<ul class="msd-fix"><li><b>Under 200 MB:</b> tap <b>Upload from phone</b> and pick the file. It goes straight from your phone to Colab.</li>'
    '<li><b>Over 200 MB, or if the upload fails:</b> open Colab, tap the folder icon (Files) on the left, '
    'find the <b>MotionSalt_Input</b> folder, open its menu and choose <b>Upload</b>. '
    'If the file lands in <b>content</b> instead, drag it into <b>MotionSalt_Input</b>. '
    'Wait until the upload bar finishes, then in the app tap <b>Pick from Colab files</b> and <b>Refresh</b>.</li></ul></li>'
    '<li><b>Choose settings and start.</b> Pick your preset, then start the job and watch progress in the app.</li>'
    '<li><b>Get the result.</b> When it finishes, download it from the app. It is saved in DCIM/MotionSalt Downscaler.</li>'
    '<li><b>When you are done,</b> use <b>Stop</b> in the app so Colab releases the GPU.</li>'
    '</ol></details>'
)


def pairing_card(code, provider=None, notice=None):
    import qrcode  # imported late so the other cards work before the packages are installed

    decode_code(code)
    img = io.BytesIO()
    qrcode.make(deep_link(code)).save(img, format='PNG')
    qr = base64.b64encode(img.getvalue()).decode('ascii')
    shown = html.escape(code[:14] + '…' + code[-8:], quote=True)
    escaped = html.escape(code, quote=True)
    intent = html.escape(intent_link(code), quote=True)
    direct = html.escape(deep_link(code), quote=True)
    copy = html.escape(_COPY, quote=True)
    via = f'<p class="msd-meta">Connected through {html.escape(provider)}.</p>' if provider else ''
    return _card('connected', f'''<h2>Connected</h2>{_note(notice)}<p>Keep this cell running. Continue on your Android phone.</p>{via}
<a class="msd-btn msd-primary" href="{intent}" target="_blank" rel="noopener noreferrer">Continue to App</a>
<a class="msd-btn msd-secondary" href="{direct}" target="_blank" rel="noopener noreferrer">Open directly</a>
<div class="msd-code"><span class="msd-codefield"><input type="text" readonly aria-label="Connection code" value="{escaped}" onfocus="this.select()"/><span class="msd-short" aria-hidden="true">{shown}</span></span><button class="msd-btn" type="button" onclick="{copy}">Copy code</button></div>
<output class="msd-feedback" role="status" aria-live="polite"></output>
{_WAKE}
<p>If the button does nothing, copy the code and paste it in the app. Keep the code private.</p>
{_GUIDE}
<details><summary>Pair another device</summary><figure><img alt="Pairing QR code" src="data:image/png;base64,{qr}" width="168" height="168"/><figcaption>Scan from another phone running the app.</figcaption></figure></details>''')
