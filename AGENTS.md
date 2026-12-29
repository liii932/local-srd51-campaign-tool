# Repository instructions

These instructions apply to automated contributors working in this repository. Communicate clearly, preserve user work, and distinguish guidance from actions that change files or external systems.

## Prototype design and compatibility

- Support the current prototype. Retain an older reader, adapter or upgrade path only when the task requires specific data to survive across versions.
- Start with the requested behavior. Use the code and tests to establish what works today. Use the design documents to understand the choices and dependencies behind it. Revise a design when its assumptions change, explaining the trade-off and the effect on callers.
- When changing behavior, update the affected implementation, contracts and tests together. For a design proposal or documentation correction, describe the target and any implementation gap accurately.
- Within each supported run, state, rule interpretation, identity, digests, transactions and recovery must agree. Changes to real data and deployments require explicit authorization for the intended target.

## Start from repository evidence

- Start with the user's goal and the closest relevant file, command or failing case. Use [the project map](docs/agent-context.md) when you need a starting point. The local `dnd-project-start` skill helps with navigation and `dnd-codex-harness` describes optional local tools. Both live outside Git.
- Reuse current instructions, inspected sources and applicable results across steps and context recovery. Refresh information that is missing or may have changed. Verify historical claims against the current files before relying on them.
- For a question or a review, inspect the requested scope and any dependencies needed to answer it. When the user also asks for fixes, make and verify the relevant changes.
- Before editing, check the working tree and inspect staged and unstaged differences separately for affected files. Read untracked or ignored files directly. Preserve existing work, including changes alongside your own. Inspect remotes when the task involves them.
- For a substantial change, briefly explain the scope, behavior to preserve and intended checks. Continue with the authorized work. A plan or a progress update does not require sign-off.

## Agent collaboration

- Work independently by default. Follow the user's instructions about collaboration, models and review. An independent review stays with the main agent.
- When the user requests delegation, split work by dependency and file ownership. Share the relevant constraints and existing changes. If the requested capability is unavailable, explain the limitation and continue any work that can be completed independently within the request.
- The main agent reviews the combined changes and verification results. Delegation carries the same limits on external actions as the original task.

## Sources of truth

- [docs/agent-context.md](docs/agent-context.md): compact orientation and pointers; it does not override the authorities below.
- [docs/product.md](docs/product.md): product purpose, current behavior, v2 target workflow and deferred scope.
- [docs/design/v2/README.md](docs/design/v2/README.md) indexes the design by topic. [The domain map](docs/design/v2/domain-integration.md) connects current user actions to code and tests.
- [docs/architecture.md](docs/architecture.md): product scope, components, trust and transaction boundaries.
- [docs/references/srd-5.1/README.md](docs/references/srd-5.1/README.md): local SRD 5.1 source index. For original rule text, search the page-based Markdown and read only relevant pages; check ambiguous text or tables against the [local PDF](docs/references/srd-5.1.pdf). Use the official online source only when the local PDF is missing or damaged, or the task explicitly requires official-source verification; rebuild missing derived text from the local PDF. These references do not replace project implementation contracts or executable rule packages.
- [docs/rules/srd-5.1.md](docs/rules/srd-5.1.md): frozen keys, algorithms, ranges and canonical encoding for the released MySQL v1 rules. Current SQLite campaign rule bindings are documented in [docs/storage-vitality-loop.md](docs/storage-vitality-loop.md).
- [`src/main/resources/storage/campaign-schema.json`](src/main/resources/storage/campaign-schema.json): current SQLite runtime schema and seeds. Match historical database maintenance artifacts to the version that created the data.
- [docs/database.md](docs/database.md): migration and account responsibilities.
- [docs/testing.md](docs/testing.md): repeatable verification methods.
- [docs/deployment.md](docs/deployment.md): build, rollback, deployment and HTTP acceptance.

If descriptions disagree, check the relevant entry point, tests and rule package or schema. For historical data use the version that wrote it. Resolve ambiguous persisted semantics before writing affected data.

## Local command environment

- Follow the host's tool selection instructions. Where provided, consult `use-local-tool-paths` before choosing tools and reuse verified paths. If a tool is missing, check its documented fallback or make a targeted lookup. Keep network and package source settings intact.
- In Linux or WSL, run native tools directly in Bash. On a Windows host, follow the registered WSL launcher instructions for Linux commands. Use PowerShell for Windows scripts, administration and Windows-specific builds.
- Keep one Git implementation throughout a task and let `.gitattributes` handle line endings. Review actual diffs and file contents. Use digests where a contract, security check, artifact audit or the user requires them.
- Routine local checks can proceed within the task and platform permissions. An unavailable local helper need only affect steps that actually depend on it. For repository checks, use the direct commands in [docs/testing.md](docs/testing.md).

## Product and security boundaries

- The tool has one DM, whose entry remains loopback-only at `http://127.0.0.1:8080`. The SQLite application also has a default-disabled player HTTPS entry on an exactly configured private, link-local or loopback IPv4 address and port `8443`.
- Player access uses campaign membership, individual approval and a separate session; it does not provide global player accounts. Public access, anonymous display, `/display` and `/api/public/*` remain unsupported. Enabling a listener, device certificate trust or firewall access follows the separate authorization and deployment requirements below.
- Client input is untrusted. Dice, selected candidates, derived modifiers, algorithms, canonical identities, row versions and audit results are server-owned unless a documented API declares a bounded input.
- Validate a complete request, frozen catalog, target set and optimistic versions before consuming randomness or writing audit rows.
- Enforce Unicode policies by code point, normalize to NFC where required and reject C0/C1 controls. Do not substitute Java `String.length()`.
- Unknown, duplicate, unpublished, malformed or unsupported frozen rules fail closed with stable business errors.
- Authoritative state, root event, snapshots, effects, field changes, versions and idempotency results commit or roll back together.
- Repositories designed for a caller-owned transaction must not commit or roll it back.

## Stable contracts

- When retaining an existing database, preserve its applied migration history and use a forward migration; never edit checksums to hide a mismatch. A prototype schema replacement may instead use a new initialization path and an explicitly authorized reset/rebuild. Coordinate its code, manifests, tests and documentation; no fixed historical migration range dictates the future schema design.
- Keep the identities, canonical/archive values, algorithms, fields, event/effect types and digests of supported rules consistent across readers, writers and runtime. Reject unsupported formats explicitly.
- SQLite campaigns use the bundled standard combination or accepted custom packages. Develop and verify individual mechanics against their actual callers. The [complete SRD release criteria](docs/rules/srd-5.1-complete.md#6-完成判定) apply to releasing that rule family and enabling its archive format.
- Preserve `com.dndtool`, Maven coordinates, supported environment-variable contracts and retained rule identities unless a dedicated migration plan explicitly changes them.
- Keep database credentials, Connector/J secrets, certificates, Tomcat external configuration, logs, backups and real save data outside Git and WAR.

## Implementation workflow

Choose checks by what changed. Combine the relevant rows for mixed changes. See [the testing guide](docs/testing.md) for commands and [the mechanism guide](docs/design/v2/mechanism-integration-checklist.md) for worked examples.

| Change | Verification |
|---|---|
| Documentation, guidance or templates only | Check accuracy, links and formatting against the relevant sources. |
| Playable rule content or its observable behavior | Run affected author scenarios with the independent Python/JDK runner and a compatible WAR. Use the updated WAR when the application also changed. |
| Offline DRAFT catalog content | Run the independent Python catalog vector. |
| Application behavior | Add or update focused tests and run the affected tests, including callers of changed shared contracts. For JUnit use `mvn '-Dtest=RelatedTest,OtherRelatedTest' test`. |
| Production code or packaged resources | Audit WAR size, SHA-256, entry count, required assets and forbidden or sensitive files. Review configuration and resource changes for secrets. |

Keep request parsing, service validation, persistence and catalog responsibilities distinct. Cover normal behavior and the relevant failure paths, including invalid frozen data, stale versions, duplicate requests and atomic rollback. Run the full application suite only on explicit user request. Reuse valid results across merge, release and deployment. Choose a clean build when stale output could affect the artifact.

Document changed behavior, design or procedures where readers use them. Update indexes when their links, entry points or scope change. Keep one-off execution results in the change report.

## Public repository content

- Write public documentation as current contracts and repeatable procedures. Do not preserve migration timelines, dated acceptance claims, local IP addresses, certificate failures, terminal transcripts or machine-specific paths as project guidance.
- Replace obsolete descriptions rather than append a version-by-version narrative. Keep historical version details only when needed to explain current supported behavior, an explicitly required compatibility boundary or a database transition procedure; use Git history for superseded designs, implementation attempts and change chronology. Keep current behavior and target design explicit without turning project documentation into a changelog. Editing guidance does not authorize external database changes.
- Keep community entry files at the repository root. Put durable documentation under `docs/`, external configuration examples under `config/` and reusable maintenance tools under `tools/`.
- Keep captures, logs, dumps and temporary recovery material out of public documentation. When cleanup is in scope, extract durable instructions and preserve user-owned material.
- Use conventional root filenames; use lowercase ASCII kebab-case for documentation, scripts, helper SQL and directories; use responsibility-based PascalCase names for Java types. Keep applied Flyway filenames unchanged when retaining their database history.
- Treat code renames as domain changes: check destination conflicts and atomically update filenames, type names, imports, tests, registrations, reflection strings, configuration and documentation. Do not mechanically remove `Stage` from persisted operation names, digest domains or migration references.
- Keep outstanding work visible when revising a checklist. Preserve unresolved items or link their existing Issues or Milestones. Create or update GitHub records only when authorized.
- A normal deletion removes a file only from the current tree, not from reachable Git history. If credentials, private data or other material requiring historical removal is found, stop and request a dedicated incident and history-rewrite plan.

## Database and deployment

- Do not execute DML, DDL, migrations, grants or real business writes without explicit authorization for that external state change.
- Migrator, application, read-only verifier and integration-test accounts have distinct responsibilities; never broaden the application account as a shortcut.
- A SQL file in the repository is not evidence that it ran. Migration, verification, grant and deployment are separate checkpoints.
- Follow [docs/deployment.md](docs/deployment.md); do not invent a second deployment method.
- Build and audit before deployment. Back up the complete active root application before replacement and verify candidate/active hashes.
- Do not start or stop Tomcat, replace `ROOT.war` or perform browser writes without the required authorization and recovery boundary.

## Git hygiene

- Never use reset, checkout, clean or destructive bulk formatting to make a dirty tree look clean.
- Inspect both staged and unstaged diffs; a file can contain older staged content and newer working-tree edits.
- Preserve the user's staged and unstaged split. When staging is requested, stage only the authorized changes. For a file with mixed edits, review and select the relevant hunks.
- Before reporting staging complete, run `git diff --cached --check`, list staged names and identify pre-existing staged work.
- Do not commit, amend, push, rebase, create/switch branches, rewrite history or force-push without explicit authorization.
- Do not stage build outputs, logs, secrets, backups or private captured data.

## GitHub collaboration

- Treat fetching, pushing, opening or updating a pull request, creating Issues or Milestones, merging and deleting remote branches as separate external checkpoints. Perform only the checkpoints the user has authorized.
- Prefer one descriptive branch and one cohesive pull request for a bounded migration. Automated contributor branches use the `codex/` prefix unless the user specifies another name.
- Before pushing, fetch the intended remote, confirm the base branch has not advanced unexpectedly, verify the working tree is clean and push only the named branch. Never use `--all`, `--mirror` or force push as a shortcut, and never publish backup/original refs.
- In the PR description, summarize the change, preserved contracts, observed test results, applicable WAR audit, and whether any database or deployment actions were performed.
- Review the final GitHub diff and verify that all required checks have passed before merging.
- Use the current GitHub account. Under the [normal PR rules](CONTRIBUTING.md), once `liii932` approves the current revision and all other requirements pass, any collaborator with write access can merge into `main`.
- If already signed in as `liii932` and the owner requests a merge into `main`, use the account's PR-only bypass when approval is the only blocker. Run `gh pr merge` with `--admin --match-head-commit <reviewed-sha>`.
- After merging, fetch with pruning and fast-forward the local base branch. When cleaning up, delete only the merged feature branch. For a squash merge, verify tree or patch equivalence before deleting the branch.

## Completion report

Lead with the result or review findings. For edits, summarize the affected behavior or guidance, checks actually run, relevant gaps and staging state. Include author scenarios, WAR audit results, database or deployment actions and remaining decisions when relevant. Distinguish work completed locally from any pending external action.
