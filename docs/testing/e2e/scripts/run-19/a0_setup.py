"""Part C set-up, step 1: the study, the clinic and the assignment (API, master login). Idempotent: whatever already exists with the name is reused.
Writes ids to the context file (key "run19": studyId, clinicId) and the clinic's site token to the secrets file (key "E2E-<MMDD>-Clinic-A"). Prints no token.
Names: "E2E <MMDD> Field types study", "E2E <MMDD> Clinic A" (test plan section 4.1)."""
from common import api
from state import master_token, update_context, set_secret, secret_key
from lib19 import names

N = names(); t = master_token()

c, r = api("GET", "/projects", t)
study = next((x for x in r if x.get("name") == N["study"]), None) if c == 200 else None
if study is None:
    c, r = api("POST", "/projects", t, {"name": N["study"], "description": "E2E run 19: typed participant fields"})
    if c not in (200, 201):
        raise SystemExit("create study -> HTTP %s %s" % (c, r))
    c, r = api("GET", "/projects", t)
    study = next(x for x in r if x.get("name") == N["study"])
    print("study created")
else:
    print("study exists")
study_id = study.get("id") or study.get("project_id")

c, r = api("GET", "/sites", t)
clinic = next((x for x in r if x.get("name") == N["clinic"]), None) if c == 200 else None
if clinic is None:
    c, r = api("POST", "/sites", t, {"name": N["clinic"], "description": "E2E run 19", "country": "Czechia"})
    if c not in (200, 201):
        raise SystemExit("create clinic -> HTTP %s %s" % (c, r))
    c, r = api("GET", "/sites", t)
    clinic = next(x for x in r if x.get("name") == N["clinic"])
    print("clinic created")
else:
    print("clinic exists")
clinic_id = clinic["id"]
set_secret(secret_key(N["clinic"]), clinic["access_token"])

c, r = api("PUT", "/projects/%s/sites/%s" % (study_id, clinic_id), t)
if c != 200:
    raise SystemExit("assign study to clinic -> HTTP %s %s" % (c, r))
print("assigned: study %s runs at clinic %s" % (study_id, clinic_id))
update_context(run19={"studyId": study_id, "clinicId": clinic_id, "studyName": N["study"], "clinicName": N["clinic"],
                      "protocolName": N["protocol"], "patientCodePrefix": N["code_prefix"], "secretsKey": secret_key(N["clinic"])})
print("context updated; clinic token saved under secrets key", secret_key(N["clinic"]))
