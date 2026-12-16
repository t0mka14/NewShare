"""Run 19 shared definitions: names, the six custom fields of section 5.1 of the web repo's field-types test plan, and what the
config and a session must look like at each stage. Ids come from the context file, never from code."""
import json
from common import api
from state import mmdd, context, update_context, master_token, read_json

def names():
    m = mmdd()
    return dict(study="E2E %s Field types study" % m, clinic="E2E %s Clinic A" % m, protocol="E2E %s Field types" % m, plain="E2E %s Plain fields" % m, code_prefix="E2E%s-FT" % m)

# What the editor gets (the order is the order of the form). `options`: (label, code typed by the script or None = leave the suggested code).
TEMPLATE = "${field.patient_code}_${field.handedness}_${field.updrs}_${field.diagnosis_date}_${taskIndex}_${task.subtype}_Rep${repetition}"
CUSTOM = [
    dict(name="handedness", label="Handedness", type="single", display="radio", required=True,
         options=[("Left-handed", "left"), ("Right-handed", "right")]),
    dict(name="diagnosis", label="Diagnosis", type="single", display="dropdown", required=False,
         options=[("Parkinson's disease", "PD"), ("Healthy control", "HC")]),
    dict(name="symptoms", label="Symptoms", type="multiple", required=False,
         options=[("Třes", None), ("Rigidity", None), ("Bradykinesia", None)]),
    dict(name="weight", label="Weight", type="number", required=False, min="30.5", max="250", decimals=True, unit="kg"),
    dict(name="updrs", label="MDS-UPDRS III", type="number", required=False, min="0", max="132", decimals=False),
    dict(name="diagnosis_date", label="Date of diagnosis", type="date", required=False),
]
TYPE_API = {"single": "SINGLE_CHOICE", "multiple": "MULTIPLE_CHOICE", "number": "NUMBER", "date": "DATE"}

# Option codes expected in /site-config, per stage. Stage "base" is the protocol as created; "c6" has the label of the first
# handedness option changed (code kept); "c7" has "Healthy control" removed and "Multiple system atrophy" added to Diagnosis.
LABELS = {
    "base": {"handedness": [("left", "Left-handed"), ("right", "Right-handed")],
             "diagnosis": [("PD", "Parkinson's disease"), ("HC", "Healthy control")]},
}
LABELS["c6"] = {**LABELS["base"], "handedness": [("left", "Left hand"), ("right", "Right-handed")]}
LABELS["c7"] = {**LABELS["c6"], "diagnosis": [("PD", "Parkinson's disease"), ("MSA", "Multiple system atrophy")]}
SYMPTOMS = [("tres", "Třes"), ("rigidity", "Rigidity"), ("bradykinesia", "Bradykinesia")]

def study_protocols(study_id):
    c, r = api("GET", "/projects/%s/protocols" % study_id, master_token())
    if c != 200:
        raise SystemExit("GET /projects/%s/protocols -> HTTP %s" % (study_id, c))
    return r if isinstance(r, list) else r.get("protocols", r.get("rows", []))

def latest_protocol(study_id, name):
    """(id, row) of the newest saved version of the protocol with this name. Every Save creates a new protocol id."""
    rows = [p for p in study_protocols(study_id) if (p.get("name") or p.get("protocol_name")) == name]
    if not rows:
        return None, None
    def key(p): return (p.get("is_current") or 0, p.get("version") or 0, p.get("id") or p.get("protocol_id") or 0)
    p = max(rows, key=key)
    return p.get("id") or p.get("protocol_id"), p

def clinic_token():
    from state import secrets, secret_key
    return secrets()[secret_key(names()["clinic"])]

def fetch_config():
    c, r = api("GET", "/site-config/" + clinic_token())
    if c != 200:
        raise SystemExit("GET /site-config -> HTTP %s" % c)
    return r

def expected_fields(case, n="1"):
    """participant.json values per case: c3 = the full form of step C3, c6 = code + handedness only (step C6)."""
    code = "%s-%s" % (names()["code_prefix"], n)
    if case == "c3":
        return {"patient_code": code, "handedness": "left", "diagnosis": "PD", "symptoms": "tres;bradykinesia",
                "weight": "72.5", "updrs": "32", "diagnosis_date": "2020-01-31"}
    return {"patient_code": code, "handedness": "left"}
