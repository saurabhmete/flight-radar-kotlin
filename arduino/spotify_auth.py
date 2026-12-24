#!/usr/bin/env python3
"""
Spotify login for the display: gets a refresh token and saves it in config.h.
Run it once for setup, and again if Spotify revokes the login.

Requirements:  pip install requests
Usage:         python3 spotify_auth.py

Spotify Dashboard setup:
  1. Go to https://developer.spotify.com/dashboard and create an app.
  2. Under "Redirect URIs" add:  http://127.0.0.1:8888/callback
     HTTP is allowed for loopback IPs (127.0.0.1). Do NOT use "localhost" —
     Spotify's new policy (April 2025) requires the explicit IPv4 loopback address.
  3. Run this script and follow the prompts.
"""

import webbrowser
import urllib.parse
import http.server
import threading
import base64
import pathlib
import re
import sys

try:
    import requests
except ImportError:
    sys.exit("Install requests first:  pip install requests")

CONFIG = pathlib.Path(__file__).resolve().parent / "flight_radar_display" / "config.h"


def read_define(name):
    """Value of a #define in config.h, or None if missing or still the example text."""
    if not CONFIG.exists():
        return None
    m = re.search(rf'^#define {name}\s+"(.*)"', CONFIG.read_text(), re.M)
    return m[1] if m and m[1] and not m[1].startswith("your_") else None


def save_defines(values):
    """Replace the values in config.h, leaving everything else as it is."""
    text = CONFIG.read_text()
    for name, value in values.items():
        text, n = re.subn(rf'^(#define {name}\s+)".*"', lambda m: f'{m[1]}"{value}"', text, flags=re.M)
        if n != 1:
            return False
    CONFIG.write_text(text)
    return True


CLIENT_ID     = read_define("SPOTIFY_CLIENT_ID")     or input("Client ID:     ").strip()
CLIENT_SECRET = read_define("SPOTIFY_CLIENT_SECRET") or input("Client Secret: ").strip()
REDIRECT_URI  = "http://127.0.0.1:8888/callback"
SCOPE         = "user-read-playback-state user-modify-playback-state"

# ── Open auth page ────────────────────────────────────────────────────────────
params = urllib.parse.urlencode({
    "client_id":     CLIENT_ID,
    "response_type": "code",
    "redirect_uri":  REDIRECT_URI,
    "scope":         SCOPE,
})
webbrowser.open(f"https://accounts.spotify.com/authorize?{params}")
print("\nBrowser opened — log in and click Agree.")
print("The script will continue automatically once you approve...\n")

# ── Local server catches the redirect ─────────────────────────────────────────
auth_code = None

class _Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        global auth_code
        qs        = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        auth_code = qs.get("code", [None])[0]
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"<h1>Done! You can close this tab and return to the terminal.</h1>")

    def log_message(self, *_):
        pass

srv = http.server.HTTPServer(("localhost", 8888), _Handler)
threading.Thread(target=srv.handle_request, daemon=True).start()

# Block until code arrives (or user hits Ctrl-C)
import time
while auth_code is None:
    time.sleep(0.2)

if not auth_code:
    sys.exit("No auth code received.")

# ── Exchange code for tokens ──────────────────────────────────────────────────
creds = base64.b64encode(f"{CLIENT_ID}:{CLIENT_SECRET}".encode()).decode()
r = requests.post(
    "https://accounts.spotify.com/api/token",
    headers={
        "Authorization": f"Basic {creds}",
        "Content-Type":  "application/x-www-form-urlencoded",
    },
    data={
        "grant_type":  "authorization_code",
        "code":         auth_code,
        "redirect_uri": REDIRECT_URI,
    },
)

data = r.json()
if "refresh_token" not in data:
    sys.exit(f"Token exchange failed: {data}")

new_values = {
    "SPOTIFY_CLIENT_ID":     CLIENT_ID,
    "SPOTIFY_CLIENT_SECRET": CLIENT_SECRET,
    "SPOTIFY_REFRESH_TOKEN": data["refresh_token"],
}
if CONFIG.exists() and save_defines(new_values):
    print(f"Saved the new login in {CONFIG}")
    print("Now send it to the display:  ./flash.sh ota")
else:
    print(f"Could not update {CONFIG}. Add these lines to it yourself:\n")
    for name, value in new_values.items():
        print(f'#define {name} "{value}"')
