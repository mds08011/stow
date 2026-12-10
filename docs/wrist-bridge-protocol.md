# Webhook Drop & Wrist Reply Bridge Protocol

Stow's optional **Webhook & Wrist Bridge** settings (under **Settings -> Webhook & Wrist Bridge…**, off by default) connect watch dictations and Wear OS voice-reply notifications to any private HTTPS endpoint (for example, a tailnet-only server published with `tailscale serve`).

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
  "task_created_on_watch": false
}
```

- **Idempotency:** Receivers should deduplicate by `note_id`. Phone Stow keeps failed drops in a durable offline retry queue (up to 50 items) and retries automatically on transient errors (`429`, `5xx`, or offline).
- **Task mode:** When Vikunja is configured in Settings, Stow Wear exposes a `Note` / `Task` toggle. In standalone LTE mode, the watch creates the Vikunja task directly over HTTPS and sets `"task_created_on_watch": true` so neither Phone Stow nor your webhook server creates a duplicate.

## 2. Wrist Reply Bridge (Server <-> Phone Stow <-> Wear OS)

When **Bridge SSE URL** is set and **Enable Wrist Reply Bridge** is checked, Phone Stow runs an opt-in `dataSync` foreground service holding an authenticated `text/event-stream` connection with automatic reconnect.

### Server -> Phone Stow (`event: prompt`)

Send a standard SSE event with a single JSON payload:

```text
event: prompt
data: {"id":"req-101","title":"Build Check","body":"Merge branch to main?","reply_url":"https://your-host.ts.net/reply","actions":["Approve","Hold"],"expires_at":1700000900000}

```

- `id`, `body`, and `reply_url` are required.
- `reply_url` **must share the same HTTPS scheme, host, and port** as the configured Bridge SSE URL (cross-origin `reply_url` values are ignored so bearer tokens cannot be redirected).
- `actions` accepts up to 2 short quick-action labels in addition to the built-in **Reply** (`RemoteInput`) voice-reply action.
- `expires_at` (optional, epoch milliseconds) causes Phone Stow to ignore already-expired prompts and refuse late wrist replies so a delayed "Yes" can never answer a stale question.
- Send periodic `: keepalive` comment lines (for example, every 25 seconds) to keep NAT/proxy connections warm.

### Phone Stow -> Server (POST to `reply_url`)

When the user speaks a voice reply or taps a quick action on their watch (or phone), Phone Stow POSTs JSON to `reply_url` with `Authorization: Bearer <token>`:

```json
{
  "id": "req-101",
  "action": "reply",
  "reply_text": "Yes, go ahead and merge it",
  "replied_at": 1700000123456
}
```

For quick-action button taps, `action` is the tapped button label (for example, `"Approve"`) and `reply_text` is `""`.

## 3. Minimal Reference Server (Python stdlib, bind to Tailscale / loopback)

Run behind `tailscale serve https / http://127.0.0.1:8765` so your phone reaches it over private HTTPS with zero public exposure:

```python
#!/usr/bin/env python3
"""Minimal local reference server for Stow Webhook Drop + Wrist Reply Bridge."""
import json, os, queue, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = os.environ["STOW_BRIDGE_TOKEN"]
SUBSCRIBERS = []
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def _authed(self):
        return self.headers.get("Authorization") == f"Bearer {TOKEN}"

    def do_GET(self):
        if self.path != "/events" or not self._authed():
            self.send_error(401 if not self._authed() else 404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        q = queue.Queue()
        with LOCK:
            SUBSCRIBERS.append(q)
        try:
            while True:
                try:
                    msg = q.get(timeout=25)
                    self.wfile.write(f"event: prompt\ndata: {json.dumps(msg)}\n\n".encode())
                except queue.Empty:
                    self.wfile.write(b": keepalive\n\n")
                self.wfile.flush()
        except BrokenPipeError:
            pass
        finally:
            with LOCK:
                SUBSCRIBERS.remove(q)

    def do_POST(self):
        if not self._authed():
            self.send_error(401)
            return
        length = int(self.headers.get("Content-Length", "0"))
        payload = json.loads(self.rfile.read(length).decode() or "{}")
        if self.path == "/drop":
            print("DROP:", payload, flush=True)
        elif self.path == "/reply":
            print("REPLY:", payload, flush=True)
        elif self.path == "/push":
            with LOCK:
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
