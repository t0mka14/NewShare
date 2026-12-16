"""C10 set-up: the protocol "E2E <MMDD> Plain fields" in the run's own study, through the real web editor, with UNTYPED fields only (what a
protocol saved before the typed fields looks like to the app): Participant code (catalogue, required), Sex (catalogue, required, served as
radios) and one custom text field "visit_code" (label "Visit code", placeholder "V01", pattern V[0-9]{2}, required). One phonation task.
Then checks /site-config: the protocol is served once and NO field has a "type" key. Refuses to create it twice (E2E_FORCE=1 overrides).
The demo protocol of the Paris clinic is typed on the current server, so it cannot show the old behaviour (F-19-7). Run after a0_setup.py;
the app picks the protocol in its picker (the clinic has two protocols from now on). Screenshots A4-identifiers-dialog, A4-editor-saved."""
import os, sys
from pe import *
from state import context, update_context
from lib19 import names, latest_protocol, fetch_config

N = names(); ctx = context().get("run19") or sys.exit("run a0_setup.py first")
study = ctx["studyId"]
pid, _ = latest_protocol(study, N["plain"])
if pid and os.environ.get("E2E_FORCE") != "1":
    sys.exit("protocol %r already exists (id %s); not creating another (E2E_FORCE=1 overrides)" % (N["plain"], pid))
s = Sess("master", w=1280, h=1000); p = s.page
new_protocol(s, study, N["plain"], "en")
add_task(s, "phonation")
p.click('[data-testid=edit-identifiers]'); p.wait_for_timeout(500)
dlg = p.get_by_role("dialog")
for std in ("patient_code", "sex"):
    box = dlg.locator("label.checkbox-option", has_text=std).first.locator("input").first
    if not box.is_checked():
        box.check()
    print(std, "ticked:", box.is_checked())
p.click('[data-testid=add-custom-identifier]'); p.wait_for_timeout(200)
card = dlg.get_by_test_id("custom-identifier").last
card.get_by_label(re.compile("^Name")).fill("visit_code")
card.get_by_label(re.compile("^Label")).fill("Visit code")
card.get_by_test_id("custom-field-type").select_option("text")
card.get_by_label("Placeholder").fill("V01")
card.get_by_label(re.compile("^Allowed format")).fill("V[0-9]{2}")
card.get_by_label("Required", exact=True).check()
p.wait_for_timeout(200)
p.set_viewport_size({"width": 1280, "height": 1800}); p.wait_for_timeout(300)
s.shot("A4-identifiers-dialog", full=False)
p.set_viewport_size({"width": 1280, "height": 1000}); p.wait_for_timeout(200)
p.click('[data-testid=modal-save]'); p.wait_for_timeout(500)
if dlg.count():
    s.shot("A4-identifiers-dialog-error", full=False)
    sys.exit("identifiers dialog did not close: " + dlg.inner_text()[-400:])
p.click('[data-testid=protocol-save]'); p.wait_for_timeout(1200)
if p.locator('[role="dialog"] .ui-btn-primary').count():
    p.locator('[role="dialog"] .ui-btn-primary').first.click()
p.wait_for_timeout(2500); s.shot("A4-editor-saved"); s.close()
pid, row = latest_protocol(study, N["plain"])
if not pid:
    sys.exit("protocol not found after Save")
update_context(run19={"plainProtocolId": pid, "plainProtocolVersion": row.get("version")})
cfg = fetch_config()
prots = [x for x in cfg["protocols"] if x["name"] == N["plain"]]
fails = []
def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what)
    if not ok: fails.append(what)
check(len(prots) == 1, "protocol %r served once (found %d)" % (N["plain"], len(prots)))
if prots:
    f = {x["name"]: x for x in prots[0]["patientFields"]}
    check(list(f) == ["patient_code", "sex", "visit_code"], "fields %s" % list(f))
    check(all("type" not in x for x in f.values()), "no field has a type key: %s" % {k: x.get("type") for k, x in f.items()})
    v = f.get("visit_code", {})
    check(v.get("placeholder") == "V01" and v.get("regex") == "V[0-9]{2}" and v.get("required") is True, "visit_code placeholder/regex/required = %s/%s/%s" % (v.get("placeholder"), v.get("regex"), v.get("required")))
    check(f.get("patient_code", {}).get("required") is True and f.get("sex", {}).get("required") is True, "patient_code and sex required")
print("protocol saved: id %s version %s" % (pid, row.get("version")))
print("RESULT", "FAILED (%d)" % len(fails) if fails else "all checks passed")
sys.exit(1 if fails else 0)
