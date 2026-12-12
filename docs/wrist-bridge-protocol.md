# Webhook Drop & Wrist Reply Bridge Protocol

Stow's optional **Webhook & Wrist Bridge** settings (under **Settings -> Webhook & Wrist Bridge…**, off by default) connect watch dictations and Wear OS voice-reply notifications to any private HTTPS endpoint (for example, a tailnet-only server bound to `127.0.0.1` and published privately with `tailscale serve`).

All URLs must use `https://`. No hostnames, tokens, or endpoints are hardcoded in Stow.

## 1. Webhook Drop (Phone Stow -> Server)

When **Drop Webhook URL** is set and **Auto-drop watch transcripts** is enabled, Phone Stow POSTs every watch-originated transcript (both Bluetooth handoff and standalone LTE Cloud Sync) as JSON with `Authorization: Bearer <token>` (if configured):

```json
{
  "note_id": "w_1700000000000_abcd1234",
  "text": "Check the pump discharge flange bolts tomorrow morning",
  "recorded_at": 1700000000000,
  "duration_seconds": 8,
  "route": "Watch mic",
  "model": "whisper-large-v3-turbo",
  "target": "note",
  "task_created_on_watch": false,
  "task_created_on_phone": false,
  "task_handled_by_client": false
}
```

When Phone Stow created (or reconciled) a Vikunja task before posting the webhook, `"task_created_on_phone": true`, `"task_handled_by_client": true`, and `"task_id": <id>` are included.

- **Single task creator per note:** If `"task_handled_by_client": true` (meaning either the watch or Phone Stow already created the task), the webhook receiver must **not** create a second task. When Vikunja is configured on the phone, Phone Stow holds the webhook until phone task creation settles (reconciling `[stow_note_id:<note_id>]` on retries after uncertain network responses) so the receiver never races it.
- **Idempotency & crash-safe receiver rules:** Commit the unique `note_id` and its pending destinations in a durable local ledger before returning HTTP `200`. Phone Stow keeps failed drops in a synchronously committed offline retry queue (up to 50 items) and retries on `429`, `5xx`, or offline errors.
- **Daily capture note safety:** Use a single writer for any daily append-only capture file, include an explicit `note_id` marker inside each appended block so crash recovery can check whether the block already landed before re-appending, and derive the calendar day (in the user's local timezone) from `recorded_at` so a next-day retry still lands in the original day's file.

## 2. Wrist Reply Bridge (Server <-> Phone Stow <-> Wear OS)

When **Bridge SSE URL** is set and **Enable Wrist Reply Bridge** is checked, Phone Stow runs an opt-in `dataSync` foreground service holding an authenticated `text/event-stream` connection with a 75-second read timeout, `Last-Event-ID` replay cursor, and automatic reconnect.

### Server -> Phone Stow (`event: prompt`)

Send a standard SSE event with an `id:` line and a single JSON payload:

```text
id: req-101
event: prompt
data: {"id":"req-101","title":"Build Check","body":"Merge branch to main?","reply_url":"https://your-host.ts.net/reply","actions":["Approve","Hold"],"expires_at":1700000900000}

```

- `id`, `body`, and `reply_url` are required.
- `reply_url` **must share the same HTTPS scheme, host, and port** as the configured Bridge SSE URL (cross-origin `reply_url` values are ignored so bearer tokens cannot be redirected).
- `actions` accepts up to 2 short quick-action labels in addition to the built-in **Reply** (`RemoteInput`) voice-reply action.
- `expires_at` (optional, epoch milliseconds) causes Phone Stow to ignore already-expired prompts, prune expired queued replies, and refuse late wrist replies. Servers should also enforce `expires_at` server-side.
- **Heartbeat & replay cursor:** Send `: keepalive` comment lines every <= 25 seconds (Phone Stow closes and reconnects streams silent for 75 seconds to recover from half-open Doze/NAT sockets). On reconnect, Phone Stow sends `Last-Event-ID: <last_id>`; servers should replay any unexpired, unanswered prompts after that cursor.

### Phone Stow -> Server (POST to `reply_url`)

When the user speaks a voice reply or taps a quick action on their watch (or phone), Phone Stow durably persists the reply to its local retry queue before returning from the receiver, then POSTs JSON to `reply_url` with `Authorization: Bearer <token>`:

```json
{
  "id": "req-101",
  "action": "reply",
  "reply_text": "Yes, go ahead and merge it",
  "replied_at": 1700000123456
}
```

- For quick-action button taps, `action` is the tapped button label (for example, `"Approve"`) and `reply_text` is `""`.
- **Accept once:** Servers should accept each prompt `id` at most once and return HTTP `409 Conflict` if a retried reply arrives for an already-answered prompt (Phone Stow treats `2xx` and `409` as settled and `410` as expired, while retrying `408`/`429`/`5xx`/offline until `expires_at`).

## 3. Hardened Deployment & Minimal Reference Server

Keep the receiver bound strictly to `127.0.0.1` behind private `tailscale serve` (never exposed publicly), require `Authorization: Bearer <token>` on **every** route (`/drop`, `/events`, `/reply`, `/push`), bound request body sizes, and run under a dedicated unprivileged systemd service with:

- `User=<dedicated-user>` and protected token file (`LoadCredential=` or mode `0600`)
- `NoNewPrivileges=yes`, `PrivateTmp=yes`, `ProtectSystem=strict`
- `ReadWritePaths=` restricted strictly to the receiver's state ledger and capture directory

Run behind `tailscale serve https / http://127.0.0.1:8765`:

```python
#!/usr/bin/env python3
"""Minimal hardened local reference server for Stow Webhook Drop + Wrist Reply Bridge."""
import hmac, json, os, queue, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = os.environ["STOW_BRIDGE_TOKEN"]
MAX_BODY_BYTES = 65_536
SUBSCRIBERS = []
OUTSTANDING = {}  # prompt_id -> payload (unexpired, unanswered)
ANSWERED = set()
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def _authed(self):
        expected = f"Bearer {TOKEN}"
        got = self.headers.get("Authorization", "")
        return bool(TOKEN) and hmac.compare_digest(got, expected)

    def _read_json(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return None, 400
        if length < 0 or length > MAX_BODY_BYTES:
            return None, 413
        raw = self.rfile.read(length).decode("utf-8") if length else "{}"
        try:
            parsed = json.loads(raw)
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None, 400
        if not isinstance(parsed, dict):
            return None, 400
        return parsed, 200

    def do_GET(self):
        if not self._authed():
            self.send_error(401)
            return
        if self.path != "/events":
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        q = queue.Queue()
        now_ms = int(time.time() * 1000)
        last_event_id = (self.headers.get("Last-Event-ID") or "").strip()
        with LOCK:
            for pid, msg in list(OUTSTANDING.items()):
                exp = int(msg.get("expires_at", 0) or 0)
                if exp and now_ms > exp:
                    OUTSTANDING.pop(pid, None)
                elif pid not in ANSWERED and pid != last_event_id:
                    q.put(msg)
            SUBSCRIBERS.append(q)
        try:
            while True:
                try:
                    msg = q.get(timeout=25)
                    pid = msg.get("id", "")
                    frame = f"id: {pid}\nevent: prompt\ndata: {json.dumps(msg)}\n\n"
                    self.wfile.write(frame.encode("utf-8"))
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                self.wfile.flush()
        except BrokenPipeError:
            pass
        finally:
            with LOCK:
                if q in SUBSCRIBERS:
                    SUBSCRIBERS.remove(q)

    def do_POST(self):
        if not self._authed():
            self.send_error(401)
            return
        payload, err = self._read_json()
        if err != 200:
            self.send_error(err)
            return
        if self.path == "/drop":
            print("DROP:", payload, flush=True)
        elif self.path == "/reply":
            pid = str(payload.get("id", "")).strip()
            now_ms = int(time.time() * 1000)
            with LOCK:
                if pid in ANSWERED:
                    self.send_error(409)
                    return
                prompt = OUTSTANDING.get(pid)
                exp = int(prompt.get("expires_at", 0) or 0) if prompt else 0
                if exp and now_ms > exp:
                    OUTSTANDING.pop(pid, None)
                    self.send_error(410)
                    return
                ANSWERED.add(pid)
                OUTSTANDING.pop(pid, None)
            print("REPLY:", payload, flush=True)
        elif self.path == "/push":
            pid = str(payload.get("id", "")).strip()
            with LOCK:
                if pid:
                    OUTSTANDING[pid] = payload
                for q in list(SUBSCRIBERS):
                    q.put(payload)
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'{"ok":true}')


ThreadingHTTPServer(("127.0.0.1", 8765), Handler).serve_forever()
```
