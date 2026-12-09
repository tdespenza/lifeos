# Contributing to LifeOS

## Requirements

To build and run this project locally you need:

* **JDK 25** — the project targets a Java 25 toolchain (see [ADR-001](docs/adr/ADR-001-use-java-25.md)). [SDKMAN](https://sdkman.io/) is the easiest way to install one (e.g. Temurin 25): `sdk install java 25.0.3-tem`.
  * Gradle itself needs JVM **17+** just to launch — if your default `java` on `PATH` is older, either `sdk default java 25.0.3-tem` or set `JAVA_HOME` to a 17+ JDK before running `./gradlew`.
* **Docker** — for local PostgreSQL + Redis via `infrastructure/docker-compose/`.
* **Git**.

No local Gradle install is required — use the wrapper (`./gradlew`), which pins the exact Gradle version the project builds with.

The desktop shell requires `LIFEOS_API_BASE_URL` to be an HTTPS origin, such as
`https://api.example.com`, with a certificate trusted by the Java runtime. It does
not fall back to the local HTTP gateway. Configure a TLS gateway before using
desktop authentication; paths, credentials, queries, and fragments are not
valid in this setting. For the local stack, follow the [local HTTPS gateway setup](docs/clients.md#local-https-gateway).
For a gateway already trusted by your JDK, set the origin when launching:

```bash
LIFEOS_API_BASE_URL=https://api.example.com ./gradlew :clients:desktop-client:run
```

Replace the example origin with your gateway. Access tokens stay in memory and
saved sign-ins use the OS credential vault.

Desktop startup requires a user-owned home on a local filesystem. The default
Keychain must be available on macOS. Windows requires Credential Manager and a
local NTFS profile. Linux requires libsecret (`libsecret-1.so.0`), a user D-Bus
session, and an unlocked persistent Secret Service collection. If a second
instance shares the configured origin, close the first and restart. See
[ADR-052](docs/adr/ADR-052-desktop-session-coordination.md) for recovery behavior.

In a macOS graphical login session with Xcode Command Line Tools installed,
run `./gradlew -PlifeosMacDesktopJourney=true :clients:desktop-client:test`.
The test uses the normal JavaFX startup, a scratch Keychain, and a TLS fixture
bound to a private Unix-domain socket.

## Getting started

If you already have a local database, keep its matching
`infrastructure/docker-compose/.env` and `.gradle/postgres-local-password`
and skip the fresh setup below. If only one of these files exists, restore
the matching configuration before starting the database. The setup block
leaves both files alone if either is present.

```bash
if [[ -e infrastructure/docker-compose/.env || -L infrastructure/docker-compose/.env ||
      -e .gradle/postgres-local-password || -L .gradle/postgres-local-password ]]; then
    printf '%s\n' 'Keeping existing local database configuration. Use the credentials that match your database.'
else
    mkdir -p .gradle &&
    (
        umask 077
        set -o noclobber
        cat infrastructure/docker-compose/.env.example > infrastructure/docker-compose/.env &&
        openssl rand -hex 32 > .gradle/postgres-local-password
    )
fi
```

For fresh setup, edit the PostgreSQL assignments in
`infrastructure/docker-compose/.env` to match this example. Replace the
password placeholder with the single line of hex text in
`.gradle/postgres-local-password`.

```dotenv
LIFEOS_POSTGRES_USER=lifeos_local
LIFEOS_POSTGRES_PASSWORD=replace_with_the_generated_hex_password
LIFEOS_POSTGRES_CREDENTIAL_FILE=../../.gradle/postgres-local-password
```

Compose resolves the relative credential path from the directory containing
`docker-compose.yml`, including when the checkout path contains spaces. The
generated hex value can be read unchanged by Compose and Bash. Keep these
local credentials out of version control. Replace the derived service
credentials only after provisioning their roles and grants.

```bash
# Start local PostgreSQL and Redis.
docker compose --env-file infrastructure/docker-compose/.env \
    -f infrastructure/docker-compose/docker-compose.yml up -d --wait postgres redis

# Make the same bootstrap-derived datasource values available to bootRun in this shell.
set -a
source infrastructure/docker-compose/.env
set +a

# build and run all tests
./gradlew build

# run a single service
./gradlew :services:identity-service:bootRun
./gradlew :services:task-goal-service:bootRun
```

The Spring Boot services intentionally have no production datasource defaults. Their datasource
URL, user name, and password must be non-blank at startup. The stock local bootstrap creates every
bounded-context database under `LIFEOS_POSTGRES_USER` / `LIFEOS_POSTGRES_PASSWORD`, so the template
derives each service datasource credential from that login; simply choosing separate service user
names will not create database roles. Production deployments may use separate least-privilege
roles, but must provision each role and grant it access before supplying the corresponding
secret-manager values. Test profiles supply isolated H2 settings and do not use these values.

See [README.md](README.md) for the project overview. The full product vision, architecture, and
roadmap live in `REQUIREMENTS.md` at the repo root — it's intentionally gitignored (a project-local
planning document, not a build input), so a fresh clone won't have it and doesn't need it to build,
run, or test the code. Its substance is mirrored across tracked documentation you *do* have:
`docs/adr/`, `docs/interview/`, `docs/architecture/current-state.md`, `docs/epics.md`, and
README.md's own feature/status summary. If you need the source document itself rather than its
tracked summaries, that requires the project owner.

## Documentation conventions

* **Architecture Decision Records** live in `docs/adr/`. Per [CLAUDE.md](CLAUDE.md) / [AGENTS.md](AGENTS.md), create or update an ADR whenever a decision affects architecture, data models, scaling strategy, security model, deployment model, external dependencies, API contracts, messaging, persistence, AI providers, or blockchain assumptions.
* Each `docs/` subdirectory (`algorithms/`, `api/`, `architecture/`, `benchmarks/`, `concurrency/`, `diagrams/`, `interview/`) should describe what's *actually built*, not the aspirational target — call out explicitly what's planned-but-not-implemented rather than blending the two. `docs/benchmarks/` in particular must never contain invented numbers; log a benchmark there only once it's actually been run.
* **Epics and stories** live in `docs/epics.md`, decomposing `REQUIREMENTS.md`/ADRs into FRs, NFRs, epics, stories, acceptance criteria, and traceability maps. See [`docs/PROJECT_MANAGEMENT.md`](docs/PROJECT_MANAGEMENT.md) for how that document relates to GitHub Issues and the project board — `docs/epics.md` is the source of truth for requirements and FR coverage; the LifeOS Roadmap board is the source of truth for progress; issues reference both rather than owning either.

## Branching model

This repo follows [Git Flow](https://nvie.com/posts/a-successful-git-branching-model/), using two long-lived branches and three supporting branch types:

* **`main`** — production-ready code only; every commit here should correspond to a release. Protected: PR required, no force-pushes, no deletion.
* **`dev`** — the integration branch (Git Flow's "develop"). This is the repo's default branch — day-to-day work targets `dev`, not `main`. Protected the same way as `main`.
* **`feature/*`** — new work. Branch from `dev`, PR back into `dev`.
* **`release/*`** — release preparation. The [Prepare Release workflow](.github/workflows/prepare-release.yml) creates this branch from `dev`, calculates the next SemVer, updates the root `build.gradle.kts`, and opens the PR into `main`.
* **`hotfix/*`** — urgent fixes to production. Branch from `main`, PR into `main`, same version-bump convention as `release/*`.

Both `main` and `dev` require 0 approvals to merge (so a solo maintainer isn't locked out), but every PR still goes through review — see below.

Both protected branches must also require the **Branch is up to date** status check from
[`.github/workflows/pr-branch-up-to-date.yml`](.github/workflows/pr-branch-up-to-date.yml),
with GitHub's **Require branches to be up to date before merging** option enabled. This
strict branch-protection setting is what prevents a previously passing PR from merging
after new commits land on its base branch; the workflow independently fails a PR whose
base commit is not an ancestor of its head. Configure the same rule for both `main` and
`dev` under Settings → Branches (or Repository rulesets).

### Release automation

To request a normal release, add exactly one of `release:patch`, `release:minor`, or `release:major` to the PR being merged into `dev`. After the merge, [Prepare Release](.github/workflows/prepare-release.yml) calculates the next version from the latest release tag, creates `release/vX.Y.Z`, updates `build.gradle.kts`, and opens the release PR into `main`. The same workflow can be started manually with a bump choice from the Actions tab.

Merging a release or hotfix PR into `main` triggers [`.github/workflows/release.yml`](.github/workflows/release.yml) once [CI](.github/workflows/ci.yml) finishes on that exact commit — release automation never runs off an unverified build. It validates that the version is stable SemVer and newer than the latest release, creates or repairs the `vX.Y.Z` tag and GitHub Release idempotently, then opens a synchronization PR into `dev` that advances the development version to the next `-SNAPSHOT`. The synchronization PR is needed because this repo squash-merges every PR; it is not a fast-forward.

The workflows need the repository setting **Allow GitHub Actions to create and approve pull requests** enabled under Settings → Actions → General. PRs created by the default `GITHUB_TOKEN` can also start in GitHub's approval-required state; approve the workflow run in the PR before relying on its CI result. Main remains PR-protected throughout this process — automation prepares and validates the release, but does not bypass the production branch guard.

## Branching and pull requests

* Branch off the latest `dev` (or `main`, for a `hotfix/*`), not off an old already-merged branch — this repo squash-merges every PR, which rewrites history on the target branch. Reusing a stale local branch after a squash-merge causes already-merged files to reappear as "new" in a later PR's diff (a real issue hit during development here). Fetch first, then branch: `git fetch origin dev && git checkout -b feature/your-branch origin/dev` — skipping the fetch can silently branch off a stale local copy.
* PRs are squash-merged only (`allow_merge_commit` and `allow_rebase_merge` are disabled repo-wide); branches are auto-deleted on merge.
* A PR must be updated after its base branch advances. The merge button remains blocked
  until the **Branch is up to date** check passes again.
* Pull requests run standard CI and branch-freshness checks. No automated AI code review action is configured.

## Testing

Every meaningful change should include tests or a documented reason why tests don't apply — see [CLAUDE.md](CLAUDE.md)'s "Implement With Verification" section. Run `./gradlew build` before opening a PR; it compiles and runs the full test suite.

Run `bash scripts/test-pr-branch-up-to-date-workflow.sh` when changing the branch freshness
workflow to validate its API-only trust boundary and merge-blocking contract.
