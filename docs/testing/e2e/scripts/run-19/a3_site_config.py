"""Part C set-up, step 4 and the re-checks after C6 / C7: GET /api/site-config/<clinic token>, check the typed fields.
Usage: a3_site_config.py [base|c6|c7] [out.json]   (default base). Exit 1 on any failed check. Prints no token.
Checks: protocol present once; per field name, type, display, required, options (value, label via strings.en), min/max/decimals/unit;
the code of "Třes" is "tres"; the file name template; the text field patient_code has no "type" key; label strings exist."""
import sys, json
from lib19 import *
from state import redact

stage = sys.argv[1] if len(sys.argv) > 1 else "base"
out = sys.argv[2] if len(sys.argv) > 2 else None
N = names(); cfg = fetch_config()
if out:
    open(out, "w", encoding="utf-8").write(redact(json.dumps(cfg, ensure_ascii=False, indent=2)))
prots = [p for p in cfg["protocols"] if p["name"] == N["protocol"]]
fails = []
def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what)
    if not ok: fails.append(what)
check(len(prots) == 1, "protocol %r served once (found %d)" % (N["protocol"], len(prots)))
if not prots: sys.exit(1)
pr = prots[0]; strings = cfg["strings"].get("en", {})
check(sorted(cfg["languages"]) == ["cs", "en"] and sorted(cfg["strings"]) == ["cs", "en"], "languages cs + en, strings for both")
fields = {f["name"]: f for f in pr["patientFields"]}
check(list(fields) == ["patient_code"] + [f["name"] for f in CUSTOM], "field order %s" % list(fields))
check(pr.get("recordingsFileName") == TEMPLATE, "file name template")
check("type" not in fields["patient_code"] and fields["patient_code"]["required"] is True, "patient_code: no type key, required")
for f in CUSTOM:
    g = fields.get(f["name"], {}); n = f["name"]
    check(g.get("type") == TYPE_API[f["type"]], "%s type %s" % (n, g.get("type")))
    check(g.get("required") is bool(f["required"]), "%s required=%s" % (n, g.get("required")))
    check(all(cfg["strings"][l].get(g.get("labelKey")) == f["label"] for l in cfg["strings"]), "%s label %r (same in every language)" % (n, strings.get(g.get("labelKey"))))
    if f["type"] == "single":
        check(g.get("display") == f["display"].upper(), "%s display %s" % (n, g.get("display")))
    if f["type"] in ("single", "multiple"):
        want = SYMPTOMS if n == "symptoms" else LABELS[stage][n]
        got = [(o["value"], strings.get(o["labelKey"])) for o in g.get("options", [])]
        check(got == want, "%s options %s" % (n, got))
        check(all([cfg["strings"][l].get(o["labelKey"]) for o in g["options"]] == [x[1] for x in want] for l in cfg["strings"]), "%s option labels equal in every language" % n)
    if f["type"] == "number":
        check((g.get("min"), g.get("max"), g.get("decimals"), g.get("unit")) ==
              (float(f["min"]), float(f["max"]), f["decimals"], f.get("unit")),
              "%s min/max/decimals/unit = %s/%s/%s/%s" % (n, g.get("min"), g.get("max"), g.get("decimals"), g.get("unit")))
sym = fields["symptoms"]["options"][0]
check(sym["value"] == "tres" and strings.get(sym["labelKey"]) == "Třes", "code of 'Třes' is %r" % sym["value"])
print("configVersion", cfg["configVersion"], "| languages", cfg["languages"], "| string languages", list(cfg["strings"]))
print("RESULT", "FAILED (%d)" % len(fails) if fails else "all checks passed (%s)" % stage)
sys.exit(1 if fails else 0)
