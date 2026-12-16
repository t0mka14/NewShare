"""Helpers shared by newer runs (first user: run 19). Works on Windows and Linux.

- context / secrets files (see test-plan section 4.3): read with utf-8-sig (older files have a BOM), written without one.
  The secrets file must be named *secrets.json: that name is gitignored (docs/testing/e2e/reports/*-secrets.json).
- admin login (one rate-limited POST) into auth.json / tokens.json of E2E_STATE_DIR
- redact(): installation IDs and every secret value, for text that goes into a report
- blackout_ids(): Playwright snippet that hides installation IDs on a web page before a screenshot
Nothing here prints a token or a password.
"""
import datetime, json, os, re
from common import BASE, SP, CONTEXT, SECRETS, api

UUID_RE = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.I)

def mmdd():
    """The MMDD part of the E2E names. E2E_MMDD wins, so a run that spans midnight keeps one value."""
    return os.environ.get("E2E_MMDD") or datetime.date.today().strftime("%m%d")

def read_json(path, default=None):
    if not os.path.exists(path):
        return default
    return json.load(open(path, encoding="utf-8-sig"))

def write_json(path, data):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.write("\n")

def _merge(dst, src):
    for k, v in src.items():
        if isinstance(v, dict) and isinstance(dst.get(k), dict):
            _merge(dst[k], v)
        else:
            dst[k] = v
    return dst

def context():
    return read_json(CONTEXT, {})

def update_context(**patch):
    """Deep-merge `patch` into the context file and return the result. No secrets in here: ids and names only."""
    d = _merge(context(), patch)
    write_json(CONTEXT, d)
    return d

def secrets():
    return read_json(SECRETS, {})

def set_secret(key, value):
    if not os.path.basename(SECRETS).endswith("secrets.json"):
        raise SystemExit("E2E_SECRETS must be named *secrets.json (that name is gitignored)")
    d = secrets()
    d[key] = value
    write_json(SECRETS, d)

def secret_key(name):
    """Key of a clinic in the secrets file: its name with spaces replaced by dashes (as run 06 does)."""
    return name.replace(" ", "-")

def login(email=None, password=None, who="master"):
    """One admin login -> auth.json and tokens.json in E2E_STATE_DIR (the login endpoint is rate limited: call once)."""
    email = email or os.environ.get("E2E_EMAIL", "master@test.com")
    password = password or os.environ.get("E2E_PASSWORD")
    if not password:
        raise SystemExit("set E2E_PASSWORD (the master password is in the test plan, section 2)")
    c, r = api("POST", "/auth/admin/login", body={"email": email, "password": password})
    if c != 200 or not isinstance(r, dict) or "token" not in r:
        raise SystemExit("login failed: HTTP %s" % c)
    auth = read_json(os.path.join(SP, "auth.json"), {})
    toks = read_json(os.path.join(SP, "tokens.json"), {})
    auth[who] = {"user": r["user"], "token": r["token"]}
    toks[who] = r["token"]
    write_json(os.path.join(SP, "auth.json"), auth)
    write_json(os.path.join(SP, "tokens.json"), toks)
    return r["user"]

def master_token():
    """The master login token from tokens.json; logs in once if the file is missing and E2E_PASSWORD is set."""
    p = os.path.join(SP, "tokens.json")
    if not os.path.exists(p):
        login()
    return read_json(p)["master"]

def redact(text):
    text = UUID_RE.sub("<installationId>", text)
    for k, v in secrets().items():
        if isinstance(v, str) and len(v) >= 8:
            text = text.replace(v, "<token:%s>" % k)
    return text

BLACKOUT_JS = """()=>{const w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);const n=[];while(w.nextNode())n.push(w.currentNode);
 n.forEach(t=>{ if(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i.test(t.nodeValue)||/^\\s*[0-9a-f]{8}\\u2026\\s*$/i.test(t.nodeValue)){t.parentElement.style.background='#000';t.parentElement.style.color='#000';}});}"""

def blackout_ids(page):
    page.evaluate(BLACKOUT_JS)
