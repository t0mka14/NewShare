"""C6 / C7 on the web, through the real editor. Usage: c67_edit_protocol.py c6|c7
c6: Handedness option 1 label "Left-handed" -> "Left hand", code kept ("left").
c7: Diagnosis: remove option "Healthy control", add "Multiple system atrophy" (code MSA); needs two options at least, so add first, then remove.
Opens the newest version of the protocol, edits the identifiers dialog, saves (a new protocol version / id), updates the context.
Screenshot C6-/C7-identifiers-dialog. Run a3_site_config.py c6 / c7 afterwards."""
import os, sys
from pe import *
from state import context, update_context
from lib19 import names, latest_protocol

stage = sys.argv[1]; assert stage in ("c6", "c7")
N = names(); ctx = context()["run19"]
pid, row = latest_protocol(ctx["studyId"], N["protocol"])
s = Sess("master", w=1280, h=1000); p = s.page
s.go("/studies/%s/protocols/%s" % (ctx["studyId"], pid), wait=2500)
p.click('[data-testid=edit-identifiers]'); p.wait_for_timeout(500)
dlg = p.get_by_role("dialog")
def card(name):
    return dlg.get_by_test_id("custom-identifier").filter(has=p.locator('input[value="%s"]' % name)).first
if stage == "c6":
    c = card("handedness")
    c.get_by_label("Option 1: label").fill("Left hand")
    code = c.get_by_label("Option 1: saved code").input_value()
    print("code after label change:", code)
    assert code == "left", "the saved code changed with the label"
else:
    c = card("diagnosis")
    c.get_by_test_id("add-field-option").click()
    c.get_by_label("Option 3: label").fill("Multiple system atrophy"); c.get_by_label("Option 3: saved code").fill("MSA")
    c.get_by_label("Option 2: label").locator("xpath=ancestor::div[@data-testid='custom-field-option']").get_by_role("button", name="Remove option").click()
    print("options now:", [i.input_value() for i in c.locator('[data-testid=custom-field-option] input').all()])
p.set_viewport_size({"width": 1280, "height": 2600}); p.wait_for_timeout(300)
s.shot(stage.upper() + "-identifiers-dialog", full=False)
p.set_viewport_size({"width": 1280, "height": 1000})
p.click('[data-testid=modal-save]'); p.wait_for_timeout(500)
if p.locator('[data-testid=protocol-save]').is_disabled():
    s.close(); sys.exit("Save is disabled: the edit changed nothing (is the protocol already at stage %s?)" % stage)
p.click('[data-testid=protocol-save]'); p.wait_for_timeout(1200)
d = p.locator('[role="dialog"] .ui-btn-primary')
if d.count(): d.first.click()
p.wait_for_timeout(2500); s.close()
npid, nrow = latest_protocol(ctx["studyId"], N["protocol"])
print("saved: protocol id %s -> %s, version %s -> %s" % (pid, npid, row.get("version"), nrow.get("version")))
assert npid != pid, "no new version saved"
update_context(run19={"protocolId": npid, "protocolVersion": nrow.get("version"), "stage": stage})
