"""Read-only check of a local session folder (or an extracted ZIP). Usage: check_session.py <session dir> [c3|c6] [--n 1] [--expect k=v ...] [--clip NAME]
participant.json "fields" must be a map of strings that equals the case's expected values; keys not listed must be absent or "".
Case c3 (steps C3/C4): the full form, clip <code>_left_32_2020-01-31_0_PHONATION_Rep1.wav. Case c6 (C6): only code and handedness=left,
clip starts with <code>_left_ and ends _0_PHONATION_Rep1.wav. <code> = E2E<MMDD>-FT-<n>. Also reports examination.json clipFile names,
the clips on disk, the ZIP's participant.json (if archive/*.zip exists) and the participant.json inside it (must be identical).
Exit 1 on a failed check. Prints no token or installation id."""
import argparse, glob, json, os, sys, zipfile
from state import read_json
from lib19 import names, expected_fields

ap = argparse.ArgumentParser(); ap.add_argument("dir"); ap.add_argument("case", nargs="?", default="c3")
ap.add_argument("--n", default="1"); ap.add_argument("--expect", action="append", default=[]); ap.add_argument("--clip")
a = ap.parse_args()
code = "%s-%s" % (names()["code_prefix"], a.n)
exp = expected_fields(a.case, a.n)
if a.case == "c3":
    clip = ("exact", "%s_left_32_2020-01-31_0_PHONATION_Rep1.wav" % code)
else:
    clip = ("fix", code + "_left_", "_0_PHONATION_Rep1.wav")
for e in a.expect:
    k, v = e.split("=", 1); exp[k] = v
if a.clip: clip = ("exact", a.clip)
fails = []
def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what)
    if not ok: fails.append(what)

d = a.dir
pj = read_json(os.path.join(d, "participant.json"))
check(pj is not None, "participant.json exists")
if pj is None: sys.exit(1)
f = pj.get("fields", {})
check(isinstance(f, dict) and all(isinstance(v, str) for v in f.values()), "fields is a map of strings")
for k, v in exp.items():
    check(f.get(k) == v, "%s = %r (expected %r)" % (k, f.get(k), v))
extra = {k: v for k, v in f.items() if k not in exp and v != ""}
check(not extra, "no other non-blank values%s" % ("" if not extra else ": %s" % extra))
clips = sorted(os.path.basename(x) for x in glob.glob(os.path.join(d, "clips", "*.wav")))
print("clips on disk:", clips)
if clip[0] == "exact":
    check(clip[1] in clips, "clip %s present" % clip[1])
else:
    check(any(c.startswith(clip[1]) and c.endswith(clip[2]) for c in clips), "a clip %s*%s present" % (clip[1], clip[2]))
ex = read_json(os.path.join(d, "examination.json"), {})
cf = [t.get("clipFile") for t in ex.get("tasks", []) if t.get("clipFile")]
print("examination clipFile:", cf)
check(all(os.path.basename(c) in clips for c in cf) and bool(cf), "every examination clipFile exists on disk")
for z in glob.glob(os.path.join(d, "archive", "*.zip")):
    zp = json.loads(zipfile.ZipFile(z).read("participant.json").decode("utf-8-sig"))
    check(zp.get("fields") == f, "participant.json inside the ZIP equals the folder's")
    names_ = zipfile.ZipFile(z).namelist()
    check(any(n.endswith(clips[0]) for n in names_) if clips else False, "first clip is inside the ZIP")
print("RESULT", "FAILED (%d)" % len(fails) if fails else "all checks passed")
sys.exit(1 if fails else 0)
