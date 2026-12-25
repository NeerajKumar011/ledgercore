# Phase 6A Log — GitHub Actions CI

## 1. Goal & Date
- **Date:** 2026-12-26
- **Goal:** Add GitHub Actions CI (`.github/workflows/ci.yml`) running `./mvnw -B test` on Temurin 25 with Maven cache and Testcontainers on `ubuntu-latest`, ensure tests require neither `.env` nor `keys/`, ensure `mvnw` has LF line endings and executable permissions, and add the CI badge to `README.md`.

## 2. Files Created / Modified
- `.github/workflows/ci.yml` (created): Workflow triggered on `push` to `main` and `pull_request`, using `actions/checkout@v4`, `actions/setup-java@v4` (`temurin` `25`, `cache: maven`), `chmod +x mvnw`, and `./mvnw -B test`. (`dashboard/` does not exist in this repository, so no Node job was added.)
- `src/test/java/com/ledgercore/TestcontainersConfiguration.java` (modified): Generates a throwaway 32-byte `AUDIT_HMAC_KEY` (`ledgercore.audit.hmac-key`) via `SecureRandom` alongside the temporary 2048-bit RSA PEM keys (`ledgercore.jwt.private-key-path`, `ledgercore.jwt.public-key-path`) so all integration tests pass in CI without `.env` or `keys/`.
- `.gitattributes` (modified): Added `mvnw text eol=lf` to enforce LF line endings for `mvnw`.
- `README.md` (modified): Added the GitHub Actions CI status badge linking to `NeerajKumar011/ledgercore/actions/workflows/ci.yml`.
- `docs/phases/6A_LOG.md` (created): This phase log.
- `docs/AGENT_REPORT.md` (modified): Updated current status and appended Entry 26.

## 3. Decisions & Verification
- Verified `mvnw` already has LF line endings (`CRLF count: 0 LF count: 295`), and its git index mode is `100644` (non-executable). Added `chmod +x mvnw` in `.github/workflows/ci.yml` and documented `git update-index --chmod=+x mvnw` in Manual Steps below.
- Verified tests run without `.env` by running:
  Command: `$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test -Dtest="LedgercoreApplicationTests,JwksAndAnalystIntegrationTest" "-Dspring.config.import="`
  ```text
  [INFO] Results:
  [INFO]
  [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
  [INFO]
  [INFO] ------------------------------------------------------------------------
  [INFO] BUILD SUCCESS
  [INFO] ------------------------------------------------------------------------
  [INFO] Total time:  01:04 min
  [INFO] Finished at: 2026-12-26T00:03:36+05:30
  [INFO] ------------------------------------------------------------------------
  ```

## 4. What Is NOT Verified Until Pushed
- Actual execution of `.github/workflows/ci.yml` on GitHub Actions `ubuntu-latest` (Temurin 25 setup, Maven dependency caching, `./mvnw -B test` with Testcontainers on GitHub's Docker runner, and live CI badge rendering in `README.md`) cannot be verified until pushed to GitHub.

## 5. Manual Steps for the User
1. Mark `mvnw` executable in Git:
   ```powershell
   git update-index --chmod=+x mvnw
   ```
2. Review changes (`git status`, `git diff`), then stage, commit, and push to trigger GitHub Actions CI:
   ```powershell
   git add -A
   git commit -m "ci: add GitHub Actions workflow and throwaway test secrets (Phase 6A)"
   git push
   ```
3. Open the **Actions** tab on GitHub (`https://github.com/NeerajKumar011/ledgercore/actions`) and confirm the **CI** workflow passes green on `ubuntu-latest`.
