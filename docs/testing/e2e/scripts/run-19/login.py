"""One master login (rate limited) -> auth.json + tokens.json in E2E_STATE_DIR. Needs E2E_PASSWORD (E2E_EMAIL, default master@test.com).
The password is in the test plan section 2 / the web repo's deploy/local/README.md; never write it into a file in the repo."""
from state import login
u = login()
print("login ok:", u.get("role"))
