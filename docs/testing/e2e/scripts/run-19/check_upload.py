"""C5: the uploaded session on the server. Usage: check_upload.py <sessionId> [c3|c6] [--n 1]   (E2E_HEADLESS=1 for headless)
1. API detail (master): status valid; before any reveal, participant.fields has the patient code and every other value null (maskedKeys).
2. Web UI: open #/recordings/<id>, screenshot C5-before-show-n<N> (only the code visible), press "Show values", screenshot C5-after-show-n<N>,
   read the values from the page and compare them with the expected codes (the web shows stored codes, not labels).
Pressing "Show values" is audited on the server (one reveal per run). Installation IDs are blacked out in the screenshots. Exit 1 on failure."""
import argparse, os, re, sys
from playwright.sync_api import sync_playwright
from common import api, BASE
from state import master_token, read_json, blackout_ids
from lib19 import names, expected_fields
import ui   # SHOTS, SP

ap = argparse.ArgumentParser(); ap.add_argument("sid"); ap.add_argument("case", nargs="?", default="c3"); ap.add_argument("--n", default="1")
a = ap.parse_args(); exp = expected_fields(a.case, a.n)
fails = []
def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what)
    if not ok: fails.append(what)

t = master_token()
c, r = api("GET", "/uploads/" + a.sid, t)
check(c == 200, "GET /uploads/<id> HTTP %s" % c)
if c != 200: sys.exit(1)
check(r.get("status") == "valid", "server status %r (reason %r)" % (r.get("status"), r.get("invalidReason")))
pa = r["participant"]; flds = pa["fields"]
check(flds.get("patient_code") == exp["patient_code"], "before reveal: patient_code visible = %r" % flds.get("patient_code"))
others = {k: v for k, v in flds.items() if k != "patient_code" and k != "visit_number"}
check(all(v is None for v in others.values()) and set(others) == set(pa["maskedKeys"]), "before reveal: every other value is null, masked: %s" % sorted(pa["maskedKeys"]))
for k in exp:
    if k != "patient_code": check(k in flds, "field %s was uploaded (key present)" % k)

with sync_playwright() as pw:
    b = pw.chromium.launch(headless=os.environ.get("E2E_HEADLESS", "1") == "1")
    p = b.new_context(viewport={"width": 1440, "height": 1200}).new_page()
    import json
    auth = read_json(os.path.join(ui.SP, "auth.json"))["master"]
    p.add_init_script("(()=>{try{localStorage.setItem('appLanguage','en');localStorage.setItem('adminUser',%s);localStorage.setItem('adminToken',%s)}catch(e){}})()" % (json.dumps(json.dumps(auth["user"])), json.dumps(auth["token"])))
    p.goto(BASE + "/#/recordings/" + a.sid); p.reload(); p.wait_for_timeout(2500)
    card = p.locator("section.recd-card").filter(has=p.locator("dl.recd-fields")).first
    def read():
        return {dt.inner_text().strip(): dd.inner_text().strip() for dt, dd in zip(card.locator("dt").all(), card.locator("dd").all())}
    before = read()
    print("shown before:", before)
    visible = [k for k, v in before.items() if not re.fullmatch(r"[••]+", v)]
    check(len(visible) == 1 and exp["patient_code"] in before.values(), "UI before Show values: only the participant code is visible (%d visible)" % len(visible))
    blackout_ids(p); p.screenshot(path=os.path.join(ui.SHOTS, "C5-before-show-n%s.png" % a.n), full_page=True)
    p.get_by_role("button", name="Show values").click(); p.wait_for_timeout(1500)
    after = read(); print("shown after:", after)
    vals = list(after.values())
    for k, v in exp.items():
        check(v in vals, "UI after Show values: %s = %r" % (k, v))
    check(not any(re.fullmatch(r"[••]+", v) for v in vals), "UI after: nothing masked any more")
    blackout_ids(p); p.screenshot(path=os.path.join(ui.SHOTS, "C5-after-show-n%s.png" % a.n), full_page=True)
    b.close()
print("RESULT", "FAILED (%d)" % len(fails) if fails else "all checks passed")
sys.exit(1 if fails else 0)
