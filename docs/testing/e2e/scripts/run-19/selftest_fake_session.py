"""SELF-TEST of check_session.py / check_upload.py without the app (not a run step). Builds a hand-made session folder shaped like the app's
(participant.json, examination.json, clips/, master/, archive/<code>_<sid>.zip) with the C3 values, and with --upload sends its ZIP to the
server as a fake computer (fixed fake installation id, the run's clinic token, appVersion "0.0-e2e-selftest"). The session then stays on the
server (no delete API), under the patient code E2E<MMDD>-FT-<n>: use a --n the real run does not use (default 9).
Usage: selftest_fake_session.py --out <dir> [--n 9] [--upload]. Prints the session id; never prints the token."""
import argparse, hashlib, io, json, os, secrets as rnd, struct, urllib.request, urllib.error, zipfile, datetime
from common import BASE
from state import context
from lib19 import names, expected_fields, TEMPLATE, clinic_token

ap = argparse.ArgumentParser(); ap.add_argument("--out", required=True); ap.add_argument("--n", default="9"); ap.add_argument("--upload", action="store_true")
a = ap.parse_args()
N = names(); fields = expected_fields("c3", a.n); code = fields["patient_code"]
sid = rnd.token_hex(16); inst = "00000000-0000-4000-8000-0000e2e0aaaa"
now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")
clip = "%s_left_32_2020-01-31_0_PHONATION_Rep1.wav" % code
def wav(ms):
    n = 48 * ms; x = 12345; data = bytearray()
    for _ in range(n):                                   # noise, not silence: the server checks the compression ratio
        x = (x * 1103515245 + 12345) & 0xFFFFFFFF; data += struct.pack("<h", (x >> 16) - 32768)
    return b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, 48000, 96000, 2, 16) + b"data" + struct.pack("<I", len(data)) + bytes(data)
cap = {"sampleRate": 48000, "bits": 16, "channels": 1}
exam = {"sessionId": sid, "installationId": inst, "protocolName": N["protocol"], "protocolProject": N["study"], "configVersion": "2026-12-16.000000",
        "startedAt": now, "endedAt": now, "captureFormat": cap,
        "tasks": [{"taskIndex": 0, "type": "VOCAL", "subtype": "PHONATION", "repetition": 1, "takes": 1, "clipFile": "clips/" + clip}],
        "videoTakes": [], "hardware": {"micUses": [{"openedAt": now, "deviceId": "m", "deviceName": "m", "description": "d", "inputGainPercent": 80, "captureFormat": cap}]},
        "processing": {"status": "Done", "processedAt": now, "timelineUsed": "original"}}
ev = lambda ty, o, ti=None, rep=None, tk=None: {"type": ty, "sampleOffset": o, "wallClock": now, "taskIndex": ti, "repetition": rep, "take": tk}
tl = {"sessionId": sid, "sampleRate": 48000, "events": [ev("SESSION_RECORDING_STARTED", 0), ev("TASK_SCREEN_ENTERED", 0, 0, 1), ev("START_BUTTON_PRESSED", 4800, 0, 1, 1),
      ev("STOP_BUTTON_PRESSED", 14400, 0, 1, 1), ev("TASK_COMPLETED", 19200, 0, 1, 1), ev("SESSION_RECORDING_STOPPED", 24000)]}
snap = {"schemaVersion": 1, "configVersion": exam["configVersion"], "siteName": "E2E", "protocols": [{"name": N["protocol"], "version": 1, "project": N["study"],
        "recordingsFileName": TEMPLATE, "patientFields": [{"name": k, "required": k == "patient_code"} for k in fields],
        "tasks": [{"type": "VOCAL", "subtype": "PHONATION", "nrepetition": 1, "recordVideo": False}]}]}
J = lambda o: json.dumps(o).encode()
files = {"master/session_master.wav": wav(500), "clips/" + clip: wav(100), "examination.json": J(exam),
         "participant.json": J({"version": 1, "fields": fields, "createdAt": now}), "task_configuration_snapshot.json": J(snap), "timeline_original.json": J(tl)}
man = {"sessionId": sid, "configVersion": exam["configVersion"], "generatedAt": now,
       "files": [{"path": p, "sha256": hashlib.sha256(d).hexdigest()} for p, d in files.items()]}
buf = io.BytesIO()
with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
    for p, d in files.items(): z.writestr(p, d)
    z.writestr("manifest.json", J(man))
zb = buf.getvalue()
folder = os.path.join(a.out, "%s_%s_%s" % (datetime.date.today(), code, sid)); os.makedirs(os.path.join(folder, "archive"), exist_ok=True)
for p, d in files.items():
    os.makedirs(os.path.dirname(os.path.join(folder, p)) or folder, exist_ok=True); open(os.path.join(folder, p), "wb").write(d)
open(os.path.join(folder, "archive", "%s_%s.zip" % (code, sid)), "wb").write(zb)
print("session folder:", folder); print("sessionId:", sid)
if a.upload:
    parts = [("installationId", inst), ("sessionId", sid), ("zipSha256", hashlib.sha256(zb).hexdigest()), ("siteToken", clinic_token()), ("appVersion", "0.0-e2e-selftest")]
    bd = "----e2e" + rnd.token_hex(8); body = b""
    for k, v in parts: body += ('--%s\r\nContent-Disposition: form-data; name="%s"\r\n\r\n%s\r\n' % (bd, k, v)).encode()
    body += ('--%s\r\nContent-Disposition: form-data; name="zip"; filename="%s_%s.zip"\r\nContent-Type: application/zip\r\n\r\n' % (bd, code, sid)).encode() + zb + ("\r\n--%s--\r\n" % bd).encode()
    rq = urllib.request.Request(BASE + "/api/upload", data=body, method="POST", headers={"Content-Type": "multipart/form-data; boundary=" + bd})
    try: r = urllib.request.urlopen(rq, timeout=60); print("upload HTTP", r.status, r.read()[:200].decode())
    except urllib.error.HTTPError as e: print("upload HTTP", e.code, e.read()[:300].decode())
