# gh-copilot-org-user-aic-usage-viewer

Per-user GitHub Copilot AI-credit usage viewer for a single GitHub Organization.

## Prerequisites

| Tool | Version |
|------|---------|
| Java | 21 (tested with Eclipse Temurin 21) |
| Maven | 3.9+ |
| PostgreSQL | 17 (for caching past months' usage) |
| Docker / Docker Compose | Required for `mvn test` / `mvn verify` (Testcontainers `postgres:17-alpine`) and containerized startup |

> **Note:** The build requires Java 21. Make sure `JAVA_HOME` points to a JDK 21 installation.
> ```sh
> export JAVA_HOME=/path/to/jdk-21
> export PATH=$JAVA_HOME/bin:$PATH
> ```

## Configuration

The application reads GitHub settings via **MicroProfile Config** (environment variables take precedence over the properties file):

| Property | Environment variable | Description |
|----------|---------------------|-------------|
| `github.pat` | `GITHUB_PAT` | Personal Access Token with **Organization administration: read** permission |
| `github.org` | `GITHUB_ORG` | Target GitHub Organization login (e.g. `my-org`) |
| `github.api.maxConcurrency` | `GITHUB_API_MAX_CONCURRENCY` | Maximum concurrent GitHub API requests for the per-user view (default: `6`; non-positive or invalid values fall back to `6`) |

Edit `src/main/resources/META-INF/microprofile-config.properties` to supply defaults, or export the environment variables before running.

### PostgreSQL DataSource

WildFly 42 is provisioned with `wildfly-datasources-galleon-pack` (`datasources-web-server` and `postgresql-datasource` layers) and exposes the DataSource at JNDI name `java:jboss/datasources/PostgreSQLDS` (bundled driver: `org.postgresql.jdbc` `42.7.13`). Flyway migrations under `src/main/resources/db/migration/` run automatically on application startup against this DataSource.

| Environment variable | System property | Default | Description |
|----------------------|-----------------|---------|-------------|
| `POSTGRESQL_URL` | `org.wildfly.datasources.postgresql.connection-url` | `jdbc:postgresql://<host>:<port>/<database>` | Full JDBC URL (overrides host/port/database below) |
| `POSTGRESQL_HOST` | `org.wildfly.datasources.postgresql.host` | `localhost` | PostgreSQL server host (also checks `POSTGRESQL_SERVICE_HOST`, `OPENSHIFT_POSTGRESQL_DB_HOST`) |
| `POSTGRESQL_PORT` | `org.wildfly.datasources.postgresql.port` | `5432` | PostgreSQL server port (also checks `POSTGRESQL_SERVICE_PORT`, `OPENSHIFT_POSTGRESQL_DB_PORT`) |
| `POSTGRESQL_DATABASE` | `org.wildfly.datasources.postgresql.database` | _(required unless `POSTGRESQL_URL` is set)_ | PostgreSQL database name (also checks `OPENSHIFT_POSTGRESQL_DB_NAME`) |
| `POSTGRESQL_USER` | `org.wildfly.datasources.postgresql.user-name` | _(required)_ | Database username (also checks `OPENSHIFT_POSTGRESQL_DB_USERNAME`) |
| `POSTGRESQL_PASSWORD` | `org.wildfly.datasources.postgresql.password` | _(required)_ | Database password (also checks `OPENSHIFT_POSTGRESQL_DB_PASSWORD`) |
| `POSTGRESQL_JNDI` | `org.wildfly.datasources.postgresql.jndi-name` | `java:jboss/datasources/PostgreSQLDS` | Override JNDI name (note: app expects `java:jboss/datasources/PostgreSQLDS`) |
| `POSTGRESQL_DATASOURCE` | `org.wildfly.datasources.postgresql.datasource` | `PostgreSQLDS` | DataSource suffix used in the default JNDI name (also checks `OPENSHIFT_POSTGRESQL_DATASOURCE`) |
| `POSTGRESQL_ENABLED` | `org.wildfly.datasources.postgresql.enabled` | `true` | Enable/disable the provisioned DataSource |
| `POSTGRESQL_JTA` | `org.wildfly.datasources.postgresql.jta` | `true` | Enable JTA enlistment |
| `POSTGRESQL_TX_ISOLATION` | `org.wildfly.datasources.postgresql.transaction-isolation` | `TRANSACTION_READ_COMMITTED` | JDBC transaction isolation level |
| `POSTGRESQL_MIN_POOL_SIZE` | `org.wildfly.datasources.postgresql.min-pool-size` | `0` | Minimum connection pool size |
| `POSTGRESQL_MAX_POOL_SIZE` | `org.wildfly.datasources.postgresql.max-pool-size` | `20` | Maximum connection pool size |
| `POSTGRESQL_IDLE_TIMEOUT_MINUTES` | `org.wildfly.datasources.postgresql.idle-timeout-minutes` | `30` | Pool idle connection timeout (minutes) |

## Build

```sh
# Compile and run all tests (requires a running Docker-compatible container runtime for Testcontainers)
mvn test

# Package the WildFly Bootable JAR (skips tests)
mvn package -Dmaven.test.skip=true

# Run tests and build the Bootable JAR (requires a running Docker-compatible container runtime for Testcontainers)
mvn verify
```

The Bootable JAR is produced at `target/gh-copilot-org-user-aic-usage-viewer-bootable.jar`.

## Run

```sh
export GITHUB_PAT=ghp_your_token_here
export GITHUB_ORG=your-org-name
export POSTGRESQL_HOST=localhost
export POSTGRESQL_PORT=5432
export POSTGRESQL_DATABASE=copilot_usage
export POSTGRESQL_USER=copilot
export POSTGRESQL_PASSWORD=secret

java -jar target/gh-copilot-org-user-aic-usage-viewer-bootable.jar
```

## Run with Docker Compose

Copy `.env.example` to `.env` (ignored by Git) and fill in the required secrets:

```sh
cp .env.example .env
# Edit .env to set GITHUB_PAT, GITHUB_ORG, and POSTGRESQL_PASSWORD
docker compose up --build
```

Or pass the required variables inline:

```sh
GITHUB_PAT=ghp_your_token_here \
GITHUB_ORG=your-org-name \
POSTGRESQL_PASSWORD=your_db_password \
docker compose up --build
```

The web UI binds to `0.0.0.0` (`APP_BIND_ADDRESS`, default `0.0.0.0`) on port `8080` (`APP_PORT`) so it accepts intranet / cross-host access by default; set `APP_BIND_ADDRESS=127.0.0.1` in `.env` for loopback-only access. PostgreSQL binds to loopback (`127.0.0.1:5432`) by default. Because the application has no built-in authentication, expose it only within a trusted intranet or behind an authenticating reverse proxy (for example, TLS + SSO/basic auth).

To start only PostgreSQL for local `java -jar` development (`GITHUB_PAT` and `GITHUB_ORG` are not required for this command, only `POSTGRESQL_PASSWORD`):

```sh
POSTGRESQL_PASSWORD=your_db_password docker compose up -d postgres

export GITHUB_PAT=ghp_your_token_here
export GITHUB_ORG=your-org-name
export POSTGRESQL_HOST=localhost
export POSTGRESQL_PORT=5432
export POSTGRESQL_DATABASE=copilot_usage
export POSTGRESQL_USER=copilot
export POSTGRESQL_PASSWORD=your_db_password

java -jar target/gh-copilot-org-user-aic-usage-viewer-bootable.jar
```

The application starts on **http://localhost:8080**. Open it in a browser and:

1. Enter a GitHub login name.
2. Enter a month in `YYYY-MM` format (current month or earlier).
3. Click **Search**.

## Architecture

```
domain/
  model/          – UsageItem, DailyUsage, MonthlyUsageReport, OrgCreditPoolOverview,
                    CopilotBillingInfo, UsageDataSource
  repository/     – UsageRepository interface

infrastructure/
  github/         – GitHubBillingClient (MicroProfile REST Client)
                    GitHubApiUsageRepository (live API, fixed-delay retry)
  database/       – DatabaseMigrationRunner (Flyway startup observer)
                    DatabaseUsageRepository (PostgreSQL read-through cache for past months)

resources/
  db/migration/   – Flyway SQL migrations (user_usage_items, user_fetch_manifest, org_pool_usage,
                    org_daily_usage_items, org_daily_fetch_manifest)

service/
  CopilotUsageService  – input validation, repository selection, force-refresh, INFO/ERROR logging
  GitHubApiException   – carries HTTP status + safe summary (no token exposure)
  ValidationException  – invalid login / year-month

faces/
  UsageBean            – JSF @ViewScoped backing bean for per-user usage search
  OrgCreditPoolBean    – JSF @ViewScoped backing bean for org credit pool overview

webapp/
  index.xhtml          – PrimeFaces search form + result table + source/re-fetch footer
  org-credit-pool.xhtml – PrimeFaces org credit pool overview + source/re-fetch footer
```

### Key design decisions

* **`UsageRepository` interface** – routes the current UTC month to `GitHubApiUsageRepository` (live, never persisted) and past months to `DatabaseUsageRepository` (PostgreSQL read-through cache).
* **Cache policy & empty-month handling** – `user_fetch_manifest` tracks fetched non-empty `(org, login, year_month)` keys (holding `fetched_at` and serving as the `FOR UPDATE` lock row for atomic replacement of `user_usage_items`). Empty per-user reports (0 usage items) are not persisted to prevent cache pollution from non-existent logins, and a newer empty force-refresh removes any previously cached entry for that key. Org-level `org_daily_fetch_manifest` tracks fetched `(org, year_month)` keys (normalized case-insensitively) including empty past months so they are served from PostgreSQL instead of re-querying the API.
* **Org pool cache scope** – `org_pool_usage` caches monthly usage totals and the additional-budget snapshot (`additional_budget_credits`, `prevent_further_usage`). Live seat-derived `totalPoolCapacity` and `CopilotBillingInfo` are never persisted. Daily org-wide usage for past months' trend charts is cached separately in `org_daily_usage_items` / `org_daily_fetch_manifest`.
* **Manual re-fetch from UI** – both pages display the data provenance (`Source: Database` or `Source: GitHub API`) alongside the fetch timestamp. A **Re-fetch from API** button appears only when displaying a past-month result loaded from the database cache; empty past-month user searches on `index.xhtml` are not cached and therefore show `Source: GitHub API` without a **Re-fetch from API** button. Clicking it performs an AJAX postback without redirecting, fetches fresh data from the GitHub API, overwrites the cached row(s) unless a newer snapshot already won in PostgreSQL, and displays the winning snapshot.
* **PostgreSQL availability** – PostgreSQL is required at application startup (for Flyway migrations) and for all past-month lookups and re-fetches. If PostgreSQL becomes unavailable at runtime, past-month queries fail closed (returning an error rather than silently bypassing the cache), while current-month lookups continue to query the GitHub API directly without touching PostgreSQL.
* **Cached data serving & PAT revocation policy** – past-month cache hits intentionally serve data directly from PostgreSQL without calling the GitHub API to reduce API traffic. Because cached rows are not re-authorized against GitHub on every read, revoking or narrowing `GITHUB_PAT` does not invalidate already-cached data. Enforce access control at the viewer/network/database boundary (keep the app on a trusted intranet, restrict `APP_BIND_ADDRESS=127.0.0.1`, or place it behind an authenticating reverse proxy). When revoking visibility to previously cached data, follow this exact sequence: **(1) stop the application, (2) truncate/clear the cached PostgreSQL tables (`user_usage_items`, `user_fetch_manifest`, `org_pool_usage`, `org_daily_usage_items`, `org_daily_fetch_manifest`) while the application remains stopped, and (3) restart the application with the intended credentials/access restrictions**. This clears both persisted snapshots and open server-side JSF `@ViewScoped` state without reopening a cache-write race (truncating DB tables while keeping the app online only clears persisted snapshots, leaving already-open browser views holding their previously rendered state on denied refreshes).
* **Automatic schema migrations** – Flyway (`flyway-core` + `flyway-database-postgresql`) migrates the PostgreSQL schema (`V1`–`V4`) at CDI `ApplicationScoped` startup via `DatabaseMigrationRunner`.
* **Per-day API calls** – the GitHub AI-credit usage API (`GET /organizations/{org}/settings/billing/ai_credit/usage`) is called once per day of the requested month (up to today in UTC for the current month; full month for past months) to produce a daily breakdown and trend charts. Requests run concurrently on virtual threads (`ManagedExecutorService`) bounded by `github.api.maxConcurrency` (default `6`). For the current UTC month, the user budget lookup and Copilot billing → seat lookup run in parallel with the daily usage requests.
* **Fixed-delay retry** – up to 2 retries with a fixed 1-second delay on HTTP 429 / 5xx; non-retryable errors (4xx except 429) are surfaced immediately.
* **Token never exposed** – the PAT is injected server-side only; it is masked in logs and never sent to the browser.

## API reference

`GET /organizations/{org}/settings/billing/ai_credit/usage`  
GitHub API version: **2026-03-10**  
Required permission: **Organization administration: read**

`GET /organizations/{org}/settings/billing/budgets`  
GitHub API version: **2026-03-10**  
Required permission: **Organization administration: read**

The budgets API returns `budget_amount` in USD. The organization credit pool
converts it at **1 USD = 100 AI credits** before calculating or displaying
additional-budget usage.

The user page shows the matching user's AI-credit budget capacity, remaining
credits, and usage progress for the current UTC month only. It prefers a
user-scoped budget and falls back to the organization's universal
`multi_user_customer` budget. Budget amounts are converted from USD at the same
rate; universal-budget consumption comes from the API's effective per-user
budget state. Usage Report, Applicable Budget Summary, and Daily Breakdown are
separate panels. When neither budget is set, the entire Applicable Budget Summary
panel is hidden. If budget lookup fails, the panel instead shows "Not Available".

`GET /orgs/{org}/copilot/billing/seats` (paginated) and
`GET /orgs/{org}/members/{username}/copilot` supply seat assignment timestamps.
Included credits are prorated per seat from its UTC assignment date through the
last day of the month, inclusive, rounding down to whole AI credits before
summing the organization pool. For example, a Business seat assigned on
November 2, 2026 receives `floor(1900 * 29 / 30) = 1836` credits; seats assigned
on or before November 1 receive 1900 credits.

The user page displays these seat-included credits separately from included
credits already used, including when no usage has been recorded. They count
toward the shared organization pool rather than limiting that user's usage.
Seat-included credits are displayed only
for the current UTC month: the seat APIs return current assignments, not a
historical record of removed or reassigned seats. If Copilot billing information
is unavailable (an HTTP 404 or empty response), the user page still displays
usage and shows the seat-included credits as "Unavailable", with a warning and a diagnostic
log. Other API errors are reported normally.

The organization pool page performs Copilot billing/plan validation and seat
lookups, and calculates included capacity, remaining credits, and usage rate,
only for the current UTC month. For past months these values are unavailable,
historical usage and the additional-budget snapshot are served from PostgreSQL
(with zero GitHub API calls on cache hits), and current billing or seat
endpoints are not queried.

## License

[MIT](LICENSE) © 2026 Takayuki Maruyama
