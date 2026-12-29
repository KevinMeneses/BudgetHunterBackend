# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

BudgetHunter Backend is a collaborative budget tracking application API built with Kotlin, Spring Boot 4.2, and JPA. The project enables users to create budgets, manage budget entries, and collaborate with other users on shared budgets.

## Tech Stack

- **Language**: Kotlin 2.4.21 (JVM target 17)
- **Framework**: Spring Boot 4.2.1 (Spring Framework 7, Spring Security 7, Hibernate 7) with Spring Data JPA, Spring Validation
- **JSON**: Jackson 3 (`tools.jackson.*`; the annotations stay in `com.fasterxml.jackson.annotation`). jjwt-jackson still brings its own Jackson 2 for JWT parsing only
- **Database**: H2 (development), PostgreSQL (production)
- **Testing**: JUnit 6, MockK 1.14, Spring Security Test (Boot 4 test slices live in their own modules: `spring-boot-starter-webmvc-test`, `-security-test`, `-restclient-test`, `spring-boot-resttestclient`)
- **Build Tool**: Gradle with Kotlin DSL

## Build Commands

```bash
# Build the project
./gradlew build

# Run the application
./gradlew bootRun

# Run tests
./gradlew test

# Run a single test class
./gradlew test --tests "FullyQualifiedClassName"

# Run a single test method
./gradlew test --tests "FullyQualifiedClassName.testMethodName"

# Clean build
./gradlew clean build

# Lint (ktlint + detekt) and auto-format
./gradlew ktlintCheck detekt
./gradlew ktlintFormat

# Coverage report + 80% line floor (Kover)
./gradlew koverHtmlReport koverVerify
```

`./gradlew check` runs lint, tests and the coverage floor — the same gates as CI.
Existing lint violations are frozen in `config/ktlint/baseline.xml` and
`config/detekt/baseline.xml`; new code must pass without touching them.

Tests always run under the `debug` profile (H2 in-memory, rate limiting off), pinned by
`src/test/resources/application.properties`. Without it they would inherit
`spring.profiles.active=production` from the main config and fail to start for lack of a
PostgreSQL server.

⚠️ That file **shadows** `src/main/resources/application.properties` — same name on the
classpath, test resources win, main is never loaded. Any property added to the main file
must be mirrored there or the tests will silently run against a different configuration
than production. `spring.jpa.open-in-view=false` is mirrored for exactly this reason:
it exists to prevent transaction leaks in the streaming endpoints, so the SSE tests must
run with it off too.

## CI/CD (`.github/workflows/`)

- `ci.yml` — every PR and push to main: lint, tests + coverage, shellcheck, compose
  validation, actionlint, dependency review.
- `codeql.yml` — CodeQL security analysis (PRs, main, weekly).
- `claude-code-review.yml` — once the other checks pass, Claude reviews the PR and comments on it.
  Needs the `CLAUDE_CODE_OAUTH_TOKEN` secret (`claude setup-token`); skips drafts, Dependabot and forks.
- `deploy.yml` — manual (*Actions → Deploy → Run workflow*), deploys any branch/tag/SHA by
  running `deploy.sh` with secrets from the `production` environment. See the header of the
  file for the required secrets.

## Database Architecture

The application uses a relational database with the following core entities:

### Core Models (in `src/main/kotlin/com/budgethunter/model/`)

1. **User** - Primary entity for user authentication and identification
   - PK: `email` (String)
   - Fields: `name`, `password`, `privacyPolicyVersion` + `privacyPolicyAcceptedAt` (see "Privacy policy acceptance")
   - Relationships: One-to-many with `UserBudget`

2. **Budget** - Represents a budget that can be shared among multiple users
   - PK: `id` (Long, auto-generated)
   - Fields: `name`, `amount` (BigDecimal), `ownerEmail` (FK to users, not null; see "Budget ownership")
   - Relationships: One-to-many with `UserBudget` and `BudgetEntry`

3. **UserBudget** - Junction table for many-to-many relationship between User and Budget
   - Composite PK: `UserBudgetId` (budgetId, userEmail)
   - Enables collaborative budgets where multiple users can access the same budget

4. **BudgetEntry** - Individual income/expense entries within a budget
   - PK: `id` (Long, auto-generated)
   - FK: `budget`, `createdBy` (optional), `updatedBy` (optional)
   - Fields: `amount`, `description`, `category`, `type` (INCOME/EXPENSE enum)
   - Audit fields: `creationDate`, `modificationDate`

### Key Architectural Patterns

- **Composite Keys**: `UserBudget` uses an `@Embeddable` composite key (`UserBudgetId`) to represent the many-to-many relationship
- **Lazy Loading**: All `@ManyToOne` relationships use `FetchType.LAZY` to prevent N+1 queries
- **Audit Trail**: `BudgetEntry` tracks who created/updated entries with optional `createdBy`/`updatedBy` references
- **Enums**: `EntryType` enum distinguishes between INCOME and EXPENSE entries

## Database Configuration

The application uses **profile-based database configuration**:

### Development (`debug` profile - default)
- **Database**: H2 in-memory database
- **Console**: Access at `http://localhost:8080/h2-console` when app is running
- **JDBC URL**: `jdbc:h2:mem:budgethunter`
- **Username**: `sa`
- **Password**: (empty)
- **Schema**: Auto-generated via `spring.jpa.hibernate.ddl-auto=update`
- **Configuration**: `application-debug.properties`

### Production (`production` profile)
- **Database**: PostgreSQL 13+ (`gen_random_uuid()` in V5 is built in from 13)
- **JDBC URL**: Configurable via `DATABASE_URL` environment variable
- **Schema**: Available in `database/schema.sql`
- **Connection Pool**: HikariCP with optimized settings
- **Configuration**: `application-production.properties`
- **See**: `DEPLOYMENT.md` for full production setup guide

### Switching Profiles

```bash
# Via application.properties (change spring.profiles.active)
spring.profiles.active=production

# Via environment variable
export SPRING_PROFILES_ACTIVE=production

# Via command line
./gradlew bootRun --args='--spring.profiles.active=production'
```

## Code Organization

```
src/main/kotlin/com/budgethunter/
├── BudgetHunterApplication.kt    # Main Spring Boot application
├── model/                         # JPA entities
│   ├── User.kt
│   ├── Budget.kt
│   ├── UserBudget.kt
│   └── BudgetEntry.kt            # also EntryCategory (the closed category list, OTHER, UNCATEGORIZED)
├── categorization/                # automatic entry categorization (see below)
├── receipts/                      # AI receipt reading and the monthly scans per plan (see below)
├── sharing/                       # shared-budget limits per plan (see "Sharing limits")
├── privacy/                       # the privacy policy version (see "Public pages", "Privacy policy acceptance")
├── billing/                       # store purchases through RevenueCat (see "Store purchases")
└── deletion/                      # account deletion from the public page /eliminar-cuenta (see "Account deletion")
```

## Authentication and sessions

- **Access token:** JWT (`JwtUtil`), 24 h (`JWT_EXPIRATION`), with the claim `ver` = `users.token_version` when it was
  issued. `JwtAuthenticationFilter` reads the account's version on every request (the one query it already made) and
  rejects a token of a missing account or another version. Tokens without `ver` count as 0. Raising the version ends
  every session; the filter puts the token's version in `Authentication.credentials` (`SessionCredentials`, read with
  `sessionTokenVersion()`).
- **Refresh token:** one per account (`users.refresh_token`), replaced by every sign-in (`UserService.issueSession`).
- **Google linking** (`sign_in_with_google`): matched by `google_subject`, else by the verified email. Linking by email
  an account that has a password and no subject yet **removes the password**, leaves it `GOOGLE`, raises
  `token_version` and ends its open SSE streams (`SessionsEndedEvent` -> `ReactiveSseService`, after commit); the
  response has `passwordRemoved: true` and `sharedBudgets` (each budget the account shares with someone, its owner and
  other members). Memberships are **not** removed (to a real user who shares budgets that would look like a bug): the
  app lists them and asks the user to remove the ones they do not recognise. Only a shared default budget is cleared,
  so SMS entries the app records on its own do not land where the user never chose. Why: sign-up never verifies the email, so that password may belong to someone
  who registered the victim's address first and waits for them to link it ("pre-account hijacking"); Google has just
  proven who owns the email, and the squatter could have shared the account's budgets with an account of their own
  to keep reading what the owner records there. The owner sets a new password without the old one (`POST /api/users/password`, allowed
  while `password` is null). Accounts already found by subject, including ones that set a password after signing in
  with Google, and accounts without a password are linked as before. Accounts linked before this rule keep their
  password: `database/reports/password_and_google_accounts.sql` counts them.
- **Link notice until acknowledged:** the link also sets `users.link_notice_pending` (V10). While it is set, every
  Google sign-in answers `passwordRemoved: true` again, with `sharedBudgets` read anew, without ending sessions again:
  the first answer can be lost (no connection, app killed mid-request) and the user would never learn the password is
  gone. The app clears it with `DELETE /api/users/me/link-notice` once it has stored the notice
  (`GoogleLinkNoticeService`); setting a password clears it too. Older apps never acknowledge, so for them it stays
  set, which only repeats a field they ignore. A repeat does not clear the default budget again: that happens only at
  the link, and the user may have chosen a shared one since.
- **Races:** `User` is `@DynamicUpdate`, so a save writes only what it changed (a preference saved at the moment of
  the link cannot put the password back). The link and `setPassword` lock the row (`lockForUpdate`), and
  `setPassword` rechecks the token's version under the lock.
- **SSE streams** are authenticated when they open only. `streamEntries` rechecks the token's version and the
  membership at every heartbeat (`StreamAccessGuard`, 15 s) and ends the stream when either fails.

## Budget ownership

`budgets.owner_email` (`V6__add_budget_owner.sql`) is the budget's creator and is always a member too.

- **Owner:** the only one who deletes the budget for everyone (`DELETE /api/budgets/{id}`) or removes other
  members (`DELETE .../collaborators/{email}`, 403 for anyone else). Cannot leave (409); nobody can remove them.
- **Any other member:** leaves with `DELETE .../collaborators/me` (or their own email). Their
  `DELETE /api/budgets/{id}` is also leaving, with the same 204: installed apps send it whenever a user "deletes"
  a budget, shared or not. Any member may add collaborators.
- Responses: `BudgetResponse.ownerEmail`, `isOwner` on the collaborators list (`BudgetMemberResponse`) and on
  `CollaboratorResponse`. All optional for clients.
- **Sharing limits:** additions count against the owner's plan; see "Sharing limits".
- **Accounts:** the FK has no ON DELETE action, so an owner's account cannot be deleted until its budgets are
  handed over (`BudgetService.handOverOwnedBudgets`, or `database/delete_account.sql` by hand): to the member who
  created the oldest entry, else the lowest email; deleted if nobody else is in it. The same rule V6 used for
  budgets that predate ownership (`database/reports/budget_owner_preview.sql` counts them per rule).
- **Locks:** a change of membership that depends on the owner (leave, remove, a member's DELETE) locks the budget
  row shared (`findByIdForMembershipChange`); handing over locks it exclusively, so the member chosen cannot be
  leaving at the same moment.

## Sharing limits (per plan)

Package `sharing/` (`SharingLimitService`). No table of its own: everything is counted from `user_budgets` and
`budgets.owner_email`. Plan decisions and reasons: `docs/plans/sharing-limits.md`.

- **Whose plan:** the budget **owner's**, read with `User.planAt(now)`, whoever adds (any member still may).
  FREE: `SHARING_FREE_SHARED_BUDGETS` (1) shared budgets, each with `SHARING_FREE_COLLABORATORS_PER_BUDGET` (1)
  members besides the owner. PREMIUM: no limit. Defaults in `SharingConfig`.
- **Shared** = a budget one *owns* with any member besides the owner. Budgets one is invited to never count.
- **Only additions are stopped** (`addCollaborator`, after its 404/409 checks): `402` `SharingErrorResponse`, code
  `SHARING_LIMIT_REACHED`, `sharing.limitType` `SHARED_BUDGETS` | `COLLABORATORS_PER_BUDGET`, `plan` (owner's),
  `limit`, `used`, `callerIsOwner`. Nothing is ever taken away: what was shared before, while PREMIUM, or handed
  over on account deletion stays, even past the limit; removing and leaving always work.
- **Concurrency:** `lockForAddition` locks the owner's `users` row (`PESSIMISTIC_WRITE`, `FOR NO KEY UPDATE` on
  PostgreSQL, so FK checks still pass), then the budget row shared; same order as account deletion. All
  additions against one owner, from any budget or member, run one at a time. It returns a `LockedOwner` (internal
  constructor), which `checkCanAddMember` requires, so the count cannot run without the lock. In between,
  `addCollaborator` checks "already a member" (`AlreadyCollaboratorException`, an `IllegalStateException`, so
  409), so the same person added twice at once gets 409, not 402.
- **Status:** `GET /api/billing/status` (and `POST /sync`) carry `sharing` (`SharingStatusResponse`):
  `sharedBudgetsLimit`, `sharedBudgetsUsed`, `collaboratorsPerBudgetLimit`, `plan`; a **null limit = unlimited**.
  Optional for clients.

## Public pages

`src/main/resources/static/privacidad.html` is the privacy policy (Spanish, Colombian law: Ley 1581 de 2012), served
at `/privacidad` (`WebMvcConfig.addViewControllers`, public in `SecurityConfig`). The Play Store listing and the app
link to it, so keep the URL. It describes what the app and this server really do with personal data: update it
when that changes (a new provider, a new field sent to the AI, a longer log retention, ...).

`static/privacy.html`, at `/privacy`, is its English translation, for the English Play listing; each page links to
the other. The Spanish one is the policy accepted in the app and the one that governs (the English page says so):
any change to the policy goes into both. `PrivacyPolicyPageTest` checks that the translation shows the same version
and date ("Last updated: <Month> <day>, <year>").

**Google Play's Data safety form** (filled in Play Console, outside the repos) must match it. It declares no data
"shared" because Google (Gemini) and RevenueCat are service providers acting on our behalf, which Play does not count
as sharing: that rests on section 4 ("Con quién los compartimos", "Who we share it with" in `/privacy`), which lists
only such providers. A new provider, a provider that uses the data for its own purposes, a new data type or a change
in retention changes the form too, and usually the policy with its version (`PRIVACY_POLICY_VERSION`, see below).
What was declared is recorded in the app repository, `KevinMeneses/BudgetHunter`, `docs/plans/monetization.md`
("Before release").

**The policy's version** is the date of its "Última actualización", `YYYY-MM-DD`, kept once in code:
`privacy/PrivacyPolicy.kt` (`PRIVACY_POLICY_VERSION`). The page shows it too (`<span id="policy-version">`), and
`PrivacyPolicyPageTest` fails unless the page's date, the version it shows and the constant agree. Changing the
policy = change all three together; every account is then asked to accept again (see below).

`static/eliminar-cuenta.html`, at `/eliminar-cuenta`, is where Google Play sends people to delete their account
without the app (see "Account deletion"). It must say what deletion does exactly as `AccountDeletionService` does
it, and that it does not cancel a store subscription: keep the page, the privacy policy and the service in step.
The pages are self-contained (inline CSS and JS) and use the contact address of the privacy policy.

## Privacy policy acceptance

Proof that each user authorized the processing of their data (Ley 1581 de 2012). `users.privacy_policy_version` and
`users.privacy_policy_accepted_at` (`V8__add_privacy_policy_acceptance.sql`), both null = never accepted (every
account created before this). The date is always the server's.

- **Where it is recorded:** `POST /api/users/sign_up` and `POST /api/users/sign_in_with_google` take an optional
  `acceptedPrivacyPolicyVersion` (optional so installed app builds keep working). Only the current version counts;
  any other is ignored, not rejected. Google records it when it creates the account or when the account lacks the
  current version. `POST /api/users/me/privacy-policy` `{"version"}` records it for the signed-in account: only the
  current version, anything else is 400. That is how existing accounts, and all of them after a policy change, accept.
- **First acceptance wins:** accepting a version already accepted keeps its first date
  (`PrivacyPolicyAcceptanceRepository.recordAcceptance` updates only when the stored version differs; `PrivacyPolicyService` serves the endpoint).
- **Only that query writes them** once the account exists: both columns are `updatable = false` in `User`, so the
  `save()` of an entity read earlier (sign-in, preferences) cannot write back the nulls it read. At creation they
  go in with the `INSERT`.
- **`GET /api/users/me`** carries `privacyPolicy` (`PrivacyPolicyStatus`): `currentVersion`, `acceptedVersion`,
  `acceptedAt`. The app asks for acceptance when the two versions differ. Optional for clients.
- **Nothing is blocked** server-side for accounts that have not accepted: that would cut off old app builds. The app
  asks; a server-side block is a later decision.
- **Account deletion** removes both with the `users` row (`AccountDeletionService`, `database/delete_account.sql`);
  nothing else points at them. On purpose, and said so on both public pages (privacy policy section 6,
  `/eliminar-cuenta`): keeping the proof would mean keeping the email of an account its owner asked to delete.

## Account deletion

`DELETE /api/users/me` (`AccountDeletionService`), one transaction: lock the user row with a native `FOR UPDATE`
(so nothing new is attached to the account meanwhile; `PESSIMISTIC_WRITE` is `FOR NO KEY UPDATE` on PostgreSQL), hand over its budgets, clear it as author of entries (`created_by`/`updated_by` NULL),
delete its memberships and `ai_usage`, then the user. Each step is explicit rather than left to production's
`ON DELETE` actions, which the H2 schema of the tests lacks. The JWT filter only accepts tokens of existing
accounts, so its sessions end at once. No re-authentication beyond the access token: the app confirms first.
A store subscription is not cancelled (only the store can); the app must tell PREMIUM users to cancel it there.
`database/delete_account.sql` does the same by hand; keep the two in step.

**From the web** (package `deletion/`, `WebAccountDeletionController`, public in `SecurityConfig`): the page
`/eliminar-cuenta` posts `delete_with_credentials` (email + password, checked like `sign_in`) or
`delete_with_google` (ID token from Google Identity Services, checked like `sign_in_with_google`: the account linked
to the subject, else the verified email). Both need `confirm: true` (400 otherwise), then call
`AccountDeletionService.deleteAccount`, and answer `WebAccountDeletionResponse` with the plan it had and
`cancelSubscriptionInStore` (PREMIUM), which the page turns into "cancel it in Google Play".
- **No account enumeration:** unknown email, wrong password and an account without a password are all
  `401 INVALID_CREDENTIALS`, after one bcrypt comparison each (a dummy hash when there is none). Google answers
  `401 INVALID_GOOGLE_TOKEN` or `404 NO_ACCOUNT` (the caller already proved who they are).
- **Attempts** (`DeletionAttemptLimiter`, Bucket4j via `PerAccountRateLimiter`, on in every profile): per hour, 20 per
  IP (`X-Real-IP`, set by Nginx) and 5 per email for the password form, every attempt counted; then
  `429 TOO_MANY_ATTEMPTS`. Config `ACCOUNT_DELETION_MAX_ATTEMPTS_PER_IP` / `_PER_EMAIL`, defaults in
  `WebAccountDeletionConfig`.
- **Google button:** `GET /api/users/delete_account/config` gives `GOOGLE_OAUTH_WEB_CLIENT_ID`, else the first of
  `GOOGLE_OAUTH_CLIENT_IDS`; null hides it. Its origin must be authorized in Google Cloud (DEPLOYMENT.md).
- **Logs:** nothing logs the bodies (`RequestLoggingInterceptor` logs method, path, status and principal); errors log
  only their code. A test checks the password and the token never reach the output.

## Automatic categorization

Entries are saved with a `category` that may be absent; none means `UNCATEGORIZED` ("Sin categoría" in the
app). `POST /api/budgets/{id}/entries/categorize` (the app calls it from a confirmation dialog on the metrics
screen) categorizes the budget's `UNCATEGORIZED` entries before it returns. Design notes and decisions:
`docs/plans/auto-categorization.md`. The rules worth remembering:

- **Eligible:** the entry is `UNCATEGORIZED` **and** its creator has `users.ai_processing_enabled = true` right now
  (`null` counts as off). The caller must have it on too (403 otherwise). There is no "who chose it" marker:
  anything that already has a category, `OTHER` included, is never touched.
- **`UNCATEGORIZED` is not `OTHER`, and is not `null`.** `OTHER` is an answer ("looked at it, nothing fits"; only
  the remote classifier may give it, `CategoryResolver` discards it from the rules); `null` would crash older
  app builds. `UNCATEGORIZED` is never part of `EntryCategory.ALL`, the list the AI chooses from.
- **Layers** (`CategoryResolver`): `RuleBasedClassifier` (whole-word ES/EN keywords, precision over recall) ->
  `CategoryCache` (in-memory LRU) -> `GeminiCategoryClassifier`. Only the normalised description is sent.
- **Safe by construction:** each result is one conditional `UPDATE` (`BudgetEntryRepository.applyAutoCategory`)
  that matches only while the entry is still `UNCATEGORIZED` with the same description, so a concurrent edit by
  a person wins. The service is deliberately not `@Transactional` (it makes an HTTP call).
- **Monthly allowance** (`CategorizationQuotaService`, `ai_usage.categorized_entries`, V7): FREE 50, PREMIUM 1000
  (fair use) per UTC month, plan read with `User.planAt(now)`. The unit is a distinct normalised description *sent
  to Gemini* (Gemini is asked once per text, however many entries carry it); rules and cache are free. Charged to
  the **caller**, not the entries' creators. `CategoryResolver.resolve(descriptions, RemoteBudget)` reserves
  before asking, with a conditional `UPDATE ... WHERE used + n <= limit` (retried with what is left when it loses
  a race), sends only what was granted (first come, oldest entries first), and gives back descriptions Gemini did
  not answer (error, timeout, its quota, no key); an `OTHER` counts. Past the limit there is **no 402**: the run
  answers 200 with the rest pending, `quotaExceeded: true` (only if still used up after the give-backs, so a
  Gemini failure is not reported as "out of quota") and `usage` (both optional for clients); counter
  `categorization.entries{result=quota_exceeded}`.
- **Usage:** `GET /api/ai/usage` (`AiUsageController`) has both monthly counters (receipt fields named as in
  `AiUsageResponse`, null for a feature turned off). `GET /api/receipts/usage` is unchanged (the app uses it).
- **Config:** `GEMINI_API_KEY` (empty = the server never calls Gemini), `GEMINI_MODEL`,
  `GEMINI_MAX_REQUESTS_PER_MINUTE`, `CATEGORIZATION_ENABLED`, `CATEGORIZATION_FREE_MONTHLY_ENTRIES` (50),
  `CATEGORIZATION_PREMIUM_MONTHLY_ENTRIES` (1000); defaults live in `CategorizationConfig`, so nothing
  needs mirroring in the test `application.properties`. Counters: `categorization.*` (see MONITORING.md).
- `CategoryGuide` holds the one-line category meanings both prompts use (categorization and receipts).

## Receipts and plans (monetization)

The app no longer calls Gemini: `POST /api/receipts/extract` (package `receipts/`) takes the file Base64-encoded,
asks Gemini (`GeminiReceiptExtractor`, prompt kept here) and answers what it read. Nothing is stored.

- **Plans:** `users.plan` is `FREE` or `PREMIUM` (`model/Plan.kt`); everyone starts `FREE`. The store purchase
  (RevenueCat, see "Store purchases" below) is what sets `PREMIUM`. Always read the plan through
  `User.planAt(now)`: a `PREMIUM` past `plan_expires_at` is `FREE`.
- **Quota:** `ai_usage` holds receipt scans (and AI categorizations, see above) per account and UTC month ('YYYY-MM'), one row per month, so nothing
  resets. The row is created with a native `INSERT ... WHERE NOT EXISTS`, never by saving the entity (a merge
  could write 0 over a counter another request just raised). `ReceiptQuotaService` takes a scan *before* asking the AI with a conditional `UPDATE ... WHERE
  receipt_scans < limit` (no race) and gives it back when the AI fails on its side (`ReceiptFailure`). A file
  that is not a receipt still counts. Past the limit: `402` with code `AI_QUOTA_EXCEEDED` and the usage.
  `GET /api/receipts/usage` returns the month's count.
- **Checks before counting** (`ReceiptFileValidator`): type, padded Base64, size from length and padding, and the
  first bytes must match the type (JPEG/PNG/WEBP/`%PDF`); no full decode. Then `ScanRateLimiter`: scans per account
  per minute (failed scans are refunded, so this stops free retries; the IP limiter trusts `X-Forwarded-For`).
- **Errors:** `ReceiptErrorResponse` with a `code` (`TOO_MANY_SCANS` 429, `TOO_LARGE` 413, `UNSUPPORTED_TYPE` 415, `AI_BLOCKED` 422,
  `AI_INVALID_RESPONSE`/`AI_REJECTED` 502, `AI_UNAVAILABLE`/`AI_BUSY` 503, `AI_TIMEOUT` 504).
- **Config:** `RECEIPTS_FREE_MONTHLY_SCANS` (10), `RECEIPTS_PREMIUM_MONTHLY_SCANS` (200, fair use),
  `RECEIPTS_MAX_SCANS_PER_USER_PER_MINUTE` (6), `RECEIPTS_MAX_CONCURRENT_SCANS` (8), `RECEIPTS_GEMINI_MODEL`, `RECEIPTS_GEMINI_FALLBACK_MODEL` (asked on a 5xx, transport error, 429 or timeout from
  the main one, after a 1 s pause; empty = retry the main one, except after a 429 or timeout),
  `RECEIPTS_GEMINI_THINKING_LEVEL` (`low`: Gemini 3's default reasoning made receipts time out),
  `RECEIPTS_GEMINI_TIMEOUT_SECONDS` (30), `RECEIPTS_MAX_REQUESTS_PER_MINUTE`, `RECEIPTS_ENABLED`; defaults in `ReceiptConfig`.
  Shares `GEMINI_API_KEY` (empty = every scan answers 503 and is given back). Counter: `receipts.scans`.
- Nginx needs `client_max_body_size 20m` on that path (see `setup-ssl.sh`, DEPLOYMENT.md).
- **Models** (Nov 2026, measured from the droplet): main `gemini-3.5-flash-lite` (~0.6 s), fallback `gemini-3.6-flash`
  (6-20 s). `gemini-3.8-flash`, the app's old model, answered 503 "high demand" to nearly every call, sometimes
  after 44 s: that, not the network, made scans time out at 30 s. Check Google's deprecations page before
  changing a model id; `-latest` aliases and previews are avoided on purpose (they change without notice).
- The Gemini client for receipts is pinned to HTTP/1.1 (`ReceiptConfig`). It was added while chasing those timeouts
  and kept because it costs nothing for one request per call.

## Store purchases (RevenueCat)

Package `billing/`. Google Play / App Store sell the subscription, RevenueCat tracks it, the server decides.

- **Ids:** each account has a random `users.billing_id` (set on creation, never changes, `V5__add_billing.sql`).
  It is the RevenueCat app user id; the app gets it from `GET /api/billing/status` and calls `Purchases.logIn`.
  Never use the email there (it would reach RevenueCat and the stores).
- **Never trust an event's content.** `POST /api/webhooks/revenuecat` (public in `SecurityConfig`, checked against
  `REVENUECAT_WEBHOOK_AUTHORIZATION` in constant time) only says *which* accounts to look at (`app_user_id`,
  `original_app_user_id`, `aliases`, `transferred_from/to`); `BillingService` then asks RevenueCat's REST API
  (`RevenueCatClient`, `GET /v1/subscribers/{id}`, secret key) and writes the result with
  `UserRepository.updatePlan` (only the plan columns, so it cannot undo a concurrent preference change).
  `POST /api/billing/sync` does the same on demand, for right after a purchase or a restore (5 per account per
  minute, then 429: each call spends the shared secret key's RevenueCat quota, which the webhook needs too).
  An event refreshes at most 5 ids, one after another (5 s timeout each); a failure answers 503 and the retry
  refreshes them all again. Two refreshes of one account
  at once (a sync and a webhook) are last-write-wins; both wrote RevenueCat's state of a moment ago, and the next
  event or sync heals a stale one.
- **Expiry:** `plan_expires_at` = the entitlement's `expires_date`, or its `grace_period_expires_date` if later;
  null = does not run out. A RevenueCat failure answers 503 (`BillingUnavailableException`); RevenueCat retries.
- **Config:** `REVENUECAT_SECRET_API_KEY`, `REVENUECAT_WEBHOOK_AUTHORIZATION`, `REVENUECAT_ENTITLEMENT_ID`
  (`premium`); defaults in `BillingConfig`. Setup steps in DEPLOYMENT.md.

## Deployment

### Local Development
```bash
./gradlew bootRun
```
Access H2 console at http://localhost:8080/h2-console

### Production Deployment

See **DEPLOYMENT.md** for comprehensive production deployment guide including:
- PostgreSQL database setup
- Docker deployment options
- Environment variable configuration
- Security checklist
- Troubleshooting guide

Quick production deployment with Docker Compose:
```bash
# Copy and configure environment variables
cp .env.example .env
# Edit .env with your secure values

# Start PostgreSQL + Application
docker-compose up -d
```

## Project Status

✅ **Production-Ready Features:**
- Complete RESTful API (12 endpoints)
- JWT authentication with refresh tokens
- Budget management and collaboration
- Real-time updates via Server-Sent Events (SSE, proxy-buffering safe, no self-echo)
- **AI receipt reading** (`POST /api/receipts/extract`) with FREE/PREMIUM plans and monthly scans
- **Automatic entry categorization** on demand (`POST /api/budgets/{id}/entries/categorize`): keyword rules, cache, Gemini Flash-Lite; see below
- Rate limiting (Token Bucket algorithm)
- OpenAPI/Swagger documentation
- Pagination support
- PostgreSQL production support
- Docker deployment ready
- **SSL/HTTPS with Let's Encrypt** (auto-renewing certificates)
- **Custom domain** (budgethunter.duckdns.org)
- **Nginx reverse proxy** with security headers
- Health check endpoints (Actuator with liveness/readiness probes)
- Request/response logging with file rotation
- **Automated deployment scripts** (deploy.sh, setup-ssl.sh)
- Comprehensive test coverage (300+ tests)

See **PROGRESS.md** for detailed implementation status and roadmap.
