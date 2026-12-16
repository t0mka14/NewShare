"""Set (or clear) siteToken in the app's settings.json WITHOUT printing it. Stop the app first. Works with any data dir.
Usage: set_site_token.py --data-dir <dir with config/> [--key <secrets key>|--clear] [--drop-installation-id]
Default key: the run's clinic (context run19.secretsKey). Reads the token from the secrets file (E2E_SECRETS). Creates settings.json if absent.
--drop-installation-id: a device is bound to the first clinic it contacts (HTTP 409 for another one); use it when the data dir was used with another clinic."""
import argparse, json, os
from state import context, secrets, read_json
ap = argparse.ArgumentParser(); ap.add_argument("--data-dir", default=os.environ.get("E2E_DATA_DIR"))
ap.add_argument("--key"); ap.add_argument("--paris", action="store_true", help="the published demo token of the Paris clinic (test plan section 2)"); ap.add_argument("--clear", action="store_true"); ap.add_argument("--drop-installation-id", action="store_true")
a = ap.parse_args()
if not a.data_dir: raise SystemExit("--data-dir (or E2E_DATA_DIR) required: the app's data folder, e.g. <repo>/app/data")
p = os.path.join(a.data_dir, "config", "settings.json"); os.makedirs(os.path.dirname(p), exist_ok=True)
d = read_json(p, {})
if a.clear: d.pop("siteToken", None); what = "removed"
else:
    if a.paris: d["siteToken"] = "paris000paris000paris000paris000"; what = "set to the published Paris demo token"
    else:
      key = a.key or context()["run19"]["secretsKey"]
      d["siteToken"] = secrets()[key]; what = "set from secrets key %s" % key
if a.drop_installation_id: d.pop("installationId", None)
with open(p, "w", encoding="utf-8", newline="\n") as f: f.write(json.dumps(d, ensure_ascii=False))
print("siteToken", what, "| installationId", "dropped" if a.drop_installation_id else "kept", "| keys now:", sorted(d))
