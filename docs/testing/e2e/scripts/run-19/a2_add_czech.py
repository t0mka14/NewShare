"""Add the Czech language variant to the protocol (needed for C9) and save: a new protocol version. Idempotent: does nothing if cs is served.
Custom field labels and options are one text for every language, so cs carries the same labels; only the app's own texts change.
Run after a1_create_protocol.py (a draft cannot take a variant), before the app is started. Then a3_site_config.py base."""
import sys
from pe import *
from state import context, update_context
from lib19 import names, latest_protocol, fetch_config

N = names(); ctx = context()["run19"]
if "cs" in fetch_config().get("languages", []):
    sys.exit("cs is already served; nothing to do")
pid, row = latest_protocol(ctx["studyId"], N["protocol"])
s = Sess("master", w=1280, h=1000); p = s.page
s.go("/studies/%s/protocols/%s" % (ctx["studyId"], pid), wait=2500)
p.locator("label.protocol-lang-pill").filter(has_text="cs").click(); p.wait_for_timeout(500)
p.get_by_role("dialog").get_by_role("button", name="Add").click(); p.wait_for_timeout(800)
p.click('[data-testid=protocol-save]'); p.wait_for_timeout(1200)
if p.locator('[role="dialog"] .ui-btn-primary').count(): p.locator('[role="dialog"] .ui-btn-primary').first.click()
p.wait_for_timeout(2500); s.shot("A2-editor-cs-added", full=False); s.close()
npid, nrow = latest_protocol(ctx["studyId"], N["protocol"])
update_context(run19={"protocolId": npid, "protocolVersion": nrow.get("version")})
print("saved: protocol id %s -> %s, version %s -> %s; languages now %s" % (pid, npid, row.get("version"), nrow.get("version"), fetch_config().get("languages")))
