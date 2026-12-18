# Windows signing: one-time Azure and GitHub setup

This sets up access for the CI `windows` job in `.github/workflows/release.yml`. The job signs `recita.exe` and `ffmpeg.exe` with Azure Artifact Signing, the service formerly called Trusted Signing.

How the job gets in: it logs in to Azure with GitHub OIDC, so no secret is stored. Azure trusts only jobs that run in the GitHub environment `windows-signing` of `t0mka14/NewShare`. Spec: `docs/SPEC-windows-signing.md`.

| Field | Value |
|---|---|
| Endpoint | `https://plc.codesigning.azure.net` (Poland Central) |
| Artifact Signing account | `SAMI` |
| Certificate profile | `Recita1` |

## A. Azure (portal)

**Who does this part:** steps 2–4 need someone who can create app registrations in the directory (tenant) that owns `SAMI`, and who is Owner or User Access Administrator on the account or profile. That is usually whoever created `SAMI`, not a guest who only has the Signer role. The Signer role on a person's own account plays no part in CI: CI signs as the app registration from step 2. Whoever does steps 2–4 sends back the **Application (client) ID**, the **Directory (tenant) ID** and the certificate **Subject**.

1. **Check the profile.** Go to Artifact Signing Accounts → `SAMI` → Certificate profiles → `Recita1`.
   - [ ] The type is **Public Trust**. Private Trust is not trusted by Windows and does nothing for SmartScreen.
   - [ ] The status is **Active**, and the identity validation it uses is **Completed**.
   - [ ] Note the **Subject** (CN/O). The CI check compares the signer against it.
   - (For the CLI variant below: the **subscription ID** and **resource group** of the `SAMI` account, from its Overview page. CI does not need them.)

2. **Create an app registration.** Microsoft Entra ID → App registrations → New registration.
   - Name: `recita-github-signing`. Supported accounts: *this organizational directory only*. No redirect URI.
   - [ ] Note the **Application (client) ID** and the **Directory (tenant) ID**.
   - Do **not** create a client secret.

3. **Add the federated credential.** On the app: Certificates & secrets → Federated credentials → Add credential.
   - Scenario: *GitHub Actions deploying Azure resources*
   - Organization: `t0mka14` · Repository: `NewShare`
   - Entity type: **Environment** · Environment name: `windows-signing`
   - Name: `github-windows-signing`
   - [ ] The subject shown is exactly `repo:t0mka14/NewShare:environment:windows-signing`, and the audience is `api://AzureADTokenExchange`.

4. **Grant signing rights.** Go to `SAMI` → Certificate profiles → `Recita1` → Access control (IAM) → Add role assignment.
   - Role: **Artifact Signing Certificate Profile Signer**. Older tenants may still call it *Trusted Signing Certificate Profile Signer*.
   - Members: *User, group, or service principal* → `recita-github-signing`.
   - [ ] The assignment is listed on the profile. Assigning it on the whole `SAMI` account also works, but it is broader than needed.

### The same in the Azure CLI (optional)
```sh
SUB=<subscription-id>; RG=<resource-group>
APP_ID=$(az ad app create --display-name recita-github-signing --query appId -o tsv)
az ad sp create --id "$APP_ID"
az ad app federated-credential create --id "$APP_ID" --parameters '{
  "name": "github-windows-signing",
  "issuer": "https://token.actions.githubusercontent.com",
  "subject": "repo:t0mka14/NewShare:environment:windows-signing",
  "audiences": ["api://AzureADTokenExchange"]
}'
az role assignment create --assignee "$APP_ID" \
  --role "Artifact Signing Certificate Profile Signer" \
  --scope "/subscriptions/$SUB/resourceGroups/$RG/providers/Microsoft.CodeSigning/codeSigningAccounts/SAMI/certificateProfiles/Recita1"
az account show --query tenantId -o tsv   # the tenant ID
```

## B. GitHub (repository settings)

1. **Create the environment.** Settings → Environments → New environment `windows-signing`.
   - Deployment branches and tags: **Selected branches and tags**. Add these rules:
     - branch `old_ui`
     - branch `master`
     - tag `v*`
     - branch `windows-signing` (the feature branch for the test runs; remove it after the merge)
   - No required reviewers, because the job runs on every push to `old_ui`.
   - No custom deployment protection rules (GitHub Apps). The job uses the environment with `deployment: false`, so builds don't pile up deployment records, and custom rules need a deployment.
   - **The branch policy gates the whole `windows` job, signed or not.** The job always runs in this environment. GitHub fails a run whose ref the policy doesn't allow, before any step runs. This includes a workflow_dispatch run from any other branch.
     - To test from another branch, add it to the policy first. That's why `windows-signing` is in the list.
     - If you add a release branch or change the tag pattern in `release.yml`, add it here as well.

2. **Add the environment secrets** on the `windows-signing` environment, not as repository secrets. That way only that job can see them.
   - [ ] `AZURE_CLIENT_ID`: the Application (client) ID from A2
   - [ ] `AZURE_TENANT_ID`: the Directory (tenant) ID from A2
   - No subscription ID: the job logs in with `allow-no-subscriptions`, because signing needs only a tenant token.

   These are identifiers, not credentials. They are secrets only so the job can test whether they are present.

3. **Add the repository variable `WINDOWS_SIGN_SUBJECT`.** Go to Settings → Secrets and variables → Actions → Variables → New repository variable.
   - Value: text that the signer certificate's Subject must contain. Use the `CN=...` part of the Subject from A1, for example `CN=<the name on the profile>`. Copy it exactly, because the match is case-sensitive.
   - CI needs it whenever the `AZURE_*` secrets are set. Without it, the job fails, so that a signature from another identity can't pass the check.
   - It is a plain variable, not a secret, because the subject is printed in every signed file anyway.
   - [ ] `WINDOWS_SIGN_SUBJECT` is set.

4. **Don't add the `WINDOWS_SIGNING_REQUIRED` variable yet.** It gets turned on in increment 4, once a signed build has been proven.
   - Until then, a build without the secrets is green and unsigned, and its log says "Windows signing: off".
   - Once it is `true`, a build without the secrets or without `WINDOWS_SIGN_SUBJECT` fails.

## Done when
Every checkbox above is ticked. Then post the certificate Subject from A1 back here, so the `WINDOWS_SIGN_SUBJECT` value can be checked against it. The CI wiring (increments 2–3) does the first real sign-in, on a workflow_dispatch run from the `windows-signing` branch.
