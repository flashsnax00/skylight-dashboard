#!/usr/bin/env python3
"""Mutiny OS host for Raspberry Pi.

Runs in the background on the Pi and does what the Android app used to:
  * serves the dashboard to the kiosk browser at http://127.0.0.1:8737 (this Pi only)
  * looks for a new dashboard when it starts and every 6 hours, downloads it, and checks it against
    the release signing key (the same check the Android app made) before it can ever run
  * waits to be asked ("Update now" on the dashboard), keeps the old version, and goes back to it
    if the new one doesn't report in within 3 minutes
  * reports Wi-Fi and joins networks (through NetworkManager's nmcli)
  * closes the kiosk when asked, leaving the Raspberry Pi desktop

Only Python's standard library and the openssl and nmcli commands, which come with Raspberry Pi OS.
"""
import base64, hashlib, http.server, json, os, re, shutil, socketserver, subprocess, sys, tempfile, threading, time, urllib.request

VERSION = '1.0'
HOME = os.path.expanduser(os.environ.get('MUTINY_HOME', '~/mutiny'))
PORT = int(os.environ.get('MUTINY_PORT', '8737'))
MANIFEST_URL = os.environ.get('MUTINY_MANIFEST', 'https://flashsnax00.github.io/skylight-dashboard/manifest.json')
CHECK_EVERY = 6 * 3600
TRIAL_SECONDS = int(os.environ.get('MUTINY_TRIAL', '180'))

CURRENT = os.path.join(HOME, 'dashboard.html')        # what the kiosk shows
PREVIOUS = os.path.join(HOME, 'dashboard-previous.html')
STAGED = os.path.join(HOME, 'dashboard-next.html')     # downloaded, checked, waiting for "Update now"
STATE = os.path.join(HOME, 'state.json')
PUBKEY_PEM = os.path.join(HOME, 'public_key.pem')       # written by the installer from tools/public_key.txt
RESTART_FLAG = os.path.join(HOME, 'restart-kiosk')      # tells the kiosk launcher to start the browser again

lock = threading.Lock()
state = {'lastCheck': 0, 'error': '', 'latest': 0, 'ready': 0, 'notes': '', 'rolledBack': 0, 'skip': [], 'trial': None, 'checking': False}


def log(*a):
    print(time.strftime('%Y-%m-%d %H:%M:%S'), *a, flush=True)


def load_state():
    try:
        state.update(json.load(open(STATE)))
    except Exception:
        pass
    state['checking'] = False


def save_state():
    tmp = STATE + '.tmp'
    with open(tmp, 'w') as f:
        json.dump(state, f)
    os.replace(tmp, STATE)


def version_of(path):
    try:
        with open(path, 'rb') as f:
            m = re.search(rb'const APP_VERSION = (\d+);', f.read())
        return int(m.group(1)) if m else 0
    except Exception:
        return 0


def fetch(url, limit=40_000_000):
    req = urllib.request.Request(url + ('&' if '?' in url else '?') + 't=%d' % time.time(), headers={'User-Agent': 'MutinyHost/' + VERSION})
    with urllib.request.urlopen(req, timeout=60) as r:
        data = r.read(limit + 1)
    if len(data) > limit:
        raise ValueError('download too big')
    return data


def signature_ok(data, sig_b64):
    """ECDSA P-256 / SHA-256 over the file, checked with openssl against the public key."""
    with tempfile.TemporaryDirectory() as d:
        f, s = os.path.join(d, 'file'), os.path.join(d, 'sig')
        open(f, 'wb').write(data)
        open(s, 'wb').write(base64.b64decode(sig_b64))
        r = subprocess.run(['openssl', 'dgst', '-sha256', '-verify', PUBKEY_PEM, '-signature', s, f], capture_output=True, text=True)
        return r.returncode == 0 and 'Verified OK' in r.stdout


def check_for_update():
    with lock:
        if state['checking']:
            return
        state['checking'] = True
    try:
        man = json.loads(fetch(MANIFEST_URL, 200_000))
        v = int(man['version'])
        state['latest'] = v
        have = version_of(CURRENT)
        if v > have and v not in state['skip'] and v != state['ready']:
            url = MANIFEST_URL.rsplit('/', 1)[0] + '/' + man['file']
            data = fetch(url)
            if len(data) != int(man['size']) or hashlib.sha256(data).hexdigest() != man['sha256']:
                raise ValueError('the download was damaged; will try again later')
            if not signature_ok(data, man['sig']):
                raise ValueError(f'v{v} is not signed with your key, so it was not installed')
            if version_of_bytes(data) != v:
                raise ValueError('version number mismatch in the download')
            tmp = STAGED + '.tmp'
            open(tmp, 'wb').write(data)
            os.replace(tmp, STAGED)
            state['ready'], state['notes'] = v, str(man.get('notes', ''))[:600]
            log(f'v{v} downloaded and checked; waiting for "Update now"')
        state['error'] = ''
    except Exception as e:
        state['error'] = f'Update check failed: {e}'[:300]
        log(state['error'])
    finally:
        state['lastCheck'] = int(time.time() * 1000)
        state['checking'] = False
        save_state()


def version_of_bytes(data):
    m = re.search(rb'const APP_VERSION = (\d+);', data)
    return int(m.group(1)) if m else 0


def apply_update():
    with lock:
        v = state['ready']
        if not v or not os.path.exists(STAGED):
            return False
        if os.path.exists(CURRENT):
            shutil.copyfile(CURRENT, PREVIOUS)
        os.replace(STAGED, CURRENT)
        state['ready'], state['trial'] = 0, {'version': v, 'since': time.time()}
        save_state()
    log(f'switched to v{v}; on trial for {TRIAL_SECONDS} s')
    return True


def watch_trial():
    """A new version has 3 minutes to report in (the dashboard calls /api/ready); if it doesn't, go back."""
    while True:
        time.sleep(10)
        t = state.get('trial')
        if t and time.time() - t['since'] > TRIAL_SECONDS:
            with lock:
                if os.path.exists(PREVIOUS):
                    os.replace(PREVIOUS, CURRENT)
                state['rolledBack'] = t['version']
                state['skip'] = sorted(set(state['skip'] + [t['version']]))[-10:]
                state['trial'] = None
                save_state()
            log(f'v{t["version"]} did not start properly; went back to v{version_of(CURRENT)}')
            restart_kiosk()


def restart_kiosk():
    open(RESTART_FLAG, 'w').close()
    subprocess.run(['pkill', '-f', 'mutiny-chromium'], capture_output=True)


def exit_kiosk():
    """Close the kiosk browser for good (until the desktop icon or a restart brings it back)."""
    try:
        os.remove(RESTART_FLAG)
    except FileNotFoundError:
        pass
    open(os.path.join(HOME, 'stay-on-desktop'), 'w').close()
    subprocess.run(['pkill', '-f', 'mutiny-chromium'], capture_output=True)


def nm(*args, timeout=30):
    try:
        r = subprocess.run(['nmcli', *args], capture_output=True, text=True, timeout=timeout)
        return r.returncode, r.stdout, r.stderr.strip()
    except FileNotFoundError:
        return 1, '', 'NetworkManager (nmcli) is not available on this Pi'
    except subprocess.TimeoutExpired:
        return 1, '', 'Wi-Fi took too long to answer'


def split_terse(line):
    # nmcli -t escapes ':' inside fields as '\:'
    return [p.replace('\\:', ':') for p in re.split(r'(?<!\\):', line)]


def wifi_status():
    try:
        online = subprocess.run(['nmcli', '-t', '-f', 'CONNECTIVITY', 'general'], capture_output=True, text=True, timeout=5).stdout.strip()
        code, out, _ = nm('-t', '-f', 'ACTIVE,SSID,SIGNAL', 'device', 'wifi', 'list', '--rescan', 'no', timeout=8)
        active = next((split_terse(l) for l in out.splitlines() if l.startswith('yes:')), None)
        connected = online in ('full', 'limited', 'portal')
        if active:
            return {'connected': connected, 'wifi': True, 'ssid': active[1], 'rssi': round(int(active[2] or 0) / 2 - 100), 'locationAllowed': True}
        return {'connected': connected, 'wifi': False, 'locationAllowed': True}
    except Exception:
        return {'connected': True, 'locationAllowed': True}


def wifi_scan():
    code, out, err = nm('-t', '-f', 'IN-USE,SSID,SIGNAL,SECURITY', 'device', 'wifi', 'list', '--rescan', 'yes', timeout=30)
    if code:
        return {'networks': [], 'error': err or 'Wi-Fi scan failed'}
    best = {}
    for line in out.splitlines():
        use, ssid, sig, sec = (split_terse(line) + ['', '', '', ''])[:4]
        if not ssid:
            continue
        n = {'ssid': ssid, 'signal': int(sig or 0), 'secure': bool(sec and sec != '--'), 'active': use.strip() == '*'}
        if ssid not in best or n['signal'] > best[ssid]['signal'] or n['active']:
            best[ssid] = n
    nets = sorted(best.values(), key=lambda n: (not n['active'], -n['signal']))[:20]
    return {'networks': nets}


def wifi_connect(ssid, password):
    if not ssid or len(ssid) > 64 or len(password) > 128:
        return {'ok': False, 'error': 'That network name or password is not valid.'}
    args = ['device', 'wifi', 'connect', ssid] + (['password', password] if password else [])
    code, out, err = nm(*args, timeout=45)
    if code:
        msg = 'Wrong password, or the network refused the connection.' if re.search(r'secret|password|802-1x|auth', err, re.I) else (err or 'Could not join.')
        return {'ok': False, 'error': msg[:200]}
    return {'ok': True}


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = 'MutinyHost/' + VERSION

    def log_message(self, *a):
        pass

    def send(self, code, body, ctype='application/json'):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def local_only(self):
        if self.client_address[0] not in ('127.0.0.1', '::1'):
            self.send(403, {'error': 'this Pi only'})
            return False
        return True

    def body(self):
        n = min(int(self.headers.get('Content-Length') or 0), 10_000)
        try:
            return json.loads(self.rfile.read(n) or b'{}')
        except Exception:
            return {}

    def do_GET(self):
        if not self.local_only():
            return
        path = self.path.split('?')[0]
        if path in ('/', '/index.html'):
            try:
                return self.send(200, open(CURRENT, 'rb').read(), 'text/html; charset=utf-8')
            except FileNotFoundError:
                return self.send(503, b'<h1>Mutiny OS is not installed yet</h1>', 'text/html')
        if path == '/api/status':
            return self.send(200, {'update': {
                'shell': f'Mutiny host {VERSION} (Raspberry Pi)', 'source': MANIFEST_URL, 'lastCheck': state['lastCheck'],
                'latest': state['latest'], 'ready': state['ready'], 'notes': state['notes'], 'error': state['error'],
                'checking': state['checking'], 'rolledBack': state['rolledBack'], 'current': version_of(CURRENT)},
                'wifi': wifi_status()})
        if path == '/api/wifi/scan':
            return self.send(200, wifi_scan())
        self.send(404, {'error': 'not found'})

    def do_POST(self):
        if not self.local_only():
            return
        path, b = self.path.split('?')[0], self.body()
        # a page from elsewhere can't post here (the browser sends its Origin); only the dashboard itself can
        origin = self.headers.get('Origin')
        if origin and origin not in (f'http://127.0.0.1:{PORT}', f'http://localhost:{PORT}'):
            return self.send(403, {'error': 'not from the dashboard'})
        if path == '/api/check':
            threading.Thread(target=check_for_update, daemon=True).start()
            return self.send(200, {'ok': True})
        if path == '/api/apply':
            return self.send(200, {'ok': apply_update()})
        if path == '/api/ready':
            t = state.get('trial')
            if t and int(b.get('version') or 0) == t['version']:
                state['trial'] = None
                save_state()
                log(f'v{t["version"]} started properly')
            return self.send(200, {'ok': True})
        if path == '/api/wifi/connect':
            return self.send(200, wifi_connect(str(b.get('ssid', '')), str(b.get('password', ''))))
        if path == '/api/exit':
            self.send(200, {'ok': True})
            threading.Timer(0.5, exit_kiosk).start()
            return
        self.send(404, {'error': 'not found'})


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def checker():
    time.sleep(45)   # let the network come up after boot
    while True:
        check_for_update()
        time.sleep(CHECK_EVERY)


def main():
    os.makedirs(HOME, exist_ok=True)
    load_state()
    if '--install-latest' in sys.argv:   # used once by the installer: fetch and check the newest version, then exit
        check_for_update()
        if state['ready'] and apply_update():
            state['trial'] = None
            save_state()
            print(f'Installed dashboard v{version_of(CURRENT)}')
            return
        sys.exit(state['error'] or 'Could not install the dashboard')
    threading.Thread(target=checker, daemon=True).start()
    threading.Thread(target=watch_trial, daemon=True).start()
    log(f'Mutiny host {VERSION} on http://127.0.0.1:{PORT}, dashboard v{version_of(CURRENT)}')
    Server(('127.0.0.1', PORT), Handler).serve_forever()


if __name__ == '__main__':
    main()
