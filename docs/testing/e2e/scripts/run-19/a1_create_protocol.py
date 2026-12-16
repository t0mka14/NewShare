"""Part C set-up, steps 1-3 (web side): create the protocol "E2E <MMDD> Field types" with one phonation task, and the six custom
fields of the web repo's field-types test plan (section 5.1) through the real web editor, set the file name template, save. Run a2_add_czech.py next.
Screenshots: A1-identifiers-dialog (fields + live preview), A1-identifiers-preview, A1-file-name-dialog, A1-editor-saved.
Needs a0_setup.py first (context ids) and login.py (auth.json). E2E_SAVE=0 stops before the protocol Save (dry run).
Refuses to create a second protocol with the same name unless E2E_FORCE=1 (a Save of an existing one makes a new version, not a copy)."""
import os, sys, json
from pe import *                 # Sess, new_protocol, add_task (common/)
from state import context, update_context
from lib19 import names, CUSTOM, TEMPLATE, latest_protocol

N = names(); ctx = context().get("run19") or sys.exit("run a0_setup.py first")
study = ctx["studyId"]
SAVE = os.environ.get("E2E_SAVE", "1") == "1"
pid, _ = latest_protocol(study, N["protocol"])
if pid and SAVE and os.environ.get("E2E_FORCE") != "1":
    sys.exit("protocol %r already exists (id %s); not creating another (E2E_FORCE=1 overrides)" % (N["protocol"], pid))

s = Sess("master", w=1280, h=1000); p = s.page
new_protocol(s, study, N["protocol"], "en")
print("editor url:", p.url)
add_task(s, "phonation")                       # one phonation task, default settings
p.click('[data-testid=edit-identifiers]'); p.wait_for_timeout(500)
dlg = p.get_by_role("dialog")

# Participant code is already ticked and required in a new protocol: check it, do not assume.
pc = dlg.locator("label.checkbox-option", has_text="patient_code").first
if not pc.locator("input").first.is_checked():
    pc.locator("input").first.check()
print("patient_code ticked:", pc.locator("input").first.is_checked())

for f in CUSTOM:
    p.click('[data-testid=add-custom-identifier]'); p.wait_for_timeout(150)
    card = dlg.get_by_test_id("custom-identifier").last
    card.get_by_label(re.compile("^Name")).fill(f["name"])
    card.get_by_label(re.compile("^Label")).fill(f["label"])
    card.get_by_test_id("custom-field-type").select_option(f["type"])
    if f["type"] in ("single", "multiple"):
        for i, (label, code) in enumerate(f["options"], 1):
            if i > 2:
                card.get_by_test_id("add-field-option").click()
            card.get_by_label("Option %d: label" % i).fill(label)
            if code:
                card.get_by_label("Option %d: saved code" % i).fill(code)
        if f["type"] == "single" and f.get("display") == "dropdown":
            card.get_by_label("Dropdown").check()
    if f["type"] == "number":
        if f.get("decimals"):
            card.get_by_label("Allow decimals").check()
        card.get_by_label("Minimum").fill(f["min"]); card.get_by_label("Maximum").fill(f["max"])
        if f.get("unit"):
            card.get_by_label("Unit").fill(f["unit"])
    if f.get("required"):
        card.get_by_label("Required", exact=True).check()
    p.wait_for_timeout(100)

# Screenshots of the dialog: a tall viewport so most cards and the preview are in one picture, then the preview alone.
p.set_viewport_size({"width": 1280, "height": 2600}); p.wait_for_timeout(300)
s.shot("A1-identifiers-dialog", full=False)
dlg.get_by_test_id("identifier-preview").screenshot(path=os.path.join(SHOTS, "A1-identifiers-preview.png"))
p.set_viewport_size({"width": 1280, "height": 1000}); p.wait_for_timeout(200)
print("preview: radios %d, checkboxes %d, selects %d, number inputs %d" % tuple(
    dlg.get_by_test_id("identifier-preview").locator(q).count() for q in ('input[type=radio]', 'input[type=checkbox]', 'select', 'input[type=number]')))
p.click('[data-testid=modal-save]'); p.wait_for_timeout(500)
if dlg.count():
    s.shot("A1-identifiers-dialog-error", full=False)
    sys.exit("identifiers dialog did not close: " + dlg.inner_text()[-400:])

p.click('[data-testid=edit-file-name]'); p.wait_for_timeout(400)
p.fill('.file-name-input', TEMPLATE); p.wait_for_timeout(200)
print("file name example:", p.locator('.file-name-editor code').last.inner_text())
s.shot("A1-file-name-dialog", full=False)
p.click('[data-testid=modal-save]'); p.wait_for_timeout(400)
s.shot("A1-editor-before-save")
if not SAVE:
    s.close(); sys.exit(0)

posts = []
p.on("response", lambda r: posts.append(r) if r.request.method == "POST" and re.search(r"/api/protocols$", r.url.split("?")[0]) else None)
p.click('[data-testid=protocol-save]'); p.wait_for_timeout(1200)
dlg2 = p.locator('[role="dialog"] .ui-btn-primary')
if dlg2.count():
    s.shot("A1-save-confirm", full=False); dlg2.first.click()
p.wait_for_timeout(2500)
print("after save url:", p.url, "| errors:", s.errors[:3])
s.shot("A1-editor-saved")
pid, row = latest_protocol(study, N["protocol"])
if not pid:
    sys.exit("protocol not found after Save")
s.close()
pid, row = latest_protocol(study, N["protocol"])
update_context(run19={"protocolId": pid, "protocolVersion": row.get("version")})
print("protocol saved: id %s version %s" % (pid, row.get("version")))
