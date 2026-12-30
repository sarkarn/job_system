# Kheya: design and roadmap

> This plan was started before the project was named Kheya (Phase 8). Older sections use the old names: the `job-system.*` settings are now `kheya.*`, the `JOB_*` environment variables are `KHEYA_*`, the `com.nns.job.system` package is `io.github.sarkarn.kheya`, the `job.*` metrics are `kheya.*`, and every endpoint under `/api/` is now under `/api/v1/`.

This plan turns the job system from a code-only parallel task runner into a job platform with two kinds of job:

- **Task jobs** work as they do today: tasks written in Java run in parallel.
- **Pipeline jobs** are defined in config. Each one reads from a source, transforms the records and writes them to a destination, one page at a time. Java is needed only when config can't express the job.

Most of the ideas in Phases 0–5 come from the `functionapp_based` proof of concept, and those in Phases 6 and 7 from the Cronicle scheduler. Phases 8 and 9 prepare the project for an open-source release, with a few small features taken from PowerJob and from working alongside Airflow. The application stays on Spring Boot.

---

## 1. Decisions

| # | Decision | Choice | Why |
|---|---|---|---|
| D1 | Build on Spring Batch, or extend our own framework | **Extend our own framework: our own executors, no Spring Batch** (decided) | We keep the existing Job → Task → lifecycle model and our own `JobExecutor`/`JobTaskExecutor`, with full control over threading, statuses, watermarks, checkpoints and the write log. Chunking, skip/retry and restart are built into our own engine (Phases 1 and 3). |
| D2 | Runtime | **Spring Boot 4.2, Java 21, Gradle 9** (chosen in Phase 0; Boot 3.5 was already out of open-source support) | Boot 2.2 and Java 8 have reached end of life. Spring's `CronExpression` needs Spring 5.3 or later. The old code also used JDK-internal classes (Nashorn, CORBA) that newer JDKs have removed. |
| D3 | Database | **PostgreSQL for running the app; H2 only for fast unit tests. Flyway for the schema.** | Upserts, savepoints and write-log queries need a real database. Today the schema comes from Hibernate generating it automatically. |
| D4 | Where job definitions live | **YAML files on the classpath or in an external folder** (`jobs/*.yml`), with Spring profiles for each environment | Files can be reviewed and diffed in git. The `JOB` table keeps a registry row for each job (id, code, active flag) so tracking rows have something to point to. |
| D5 | Retry and rate limiting | **Our own `RetryPolicy` and `RateLimiter`** (changed in Phase 1; Resilience4j was the original choice) | We want our own executors, and each piece is about 60 lines. Our own code lets tests replace sleeping with a fake, and it honours `Retry-After` directly. Resilience4j can still be added later for a circuit breaker. |
| D6 | Pipeline job inside the existing model | **`PipelineTask extends Task`** | A pipeline job is then just a job with one task, so it reuses the existing lifecycle, tracking and API with no second engine. |
| D7 | Where connections are defined | **Separately, in `connections.json`, never inline in a job** (decided before Phase 8) | A connection is a reusable template for where data comes from or goes: set up once, used by many jobs. Inline connections would copy URLs and credentials into every job that uses them. |
| D8 | Workflows with joins and branches | **Not built here** (decided before Phase 8) | Orchestrators such as Airflow already do dependencies, joins, branching and backfills. This system runs the jobs they call; chains (6.4) stay for simple "B after A". Phase 9 makes the API easy for an orchestrator to call. |

---

## 2. Target architecture

```mermaid
flowchart LR
  subgraph Triggers
    API[POST /api/jobs/{code}/runs]
    SCH[JobScheduler<br/>cron per job]
  end
  API --> RUN[JobRunner<br/>one active run per job]
  SCH --> RUN
  RUN --> EX[JobExecutor<br/>runs tasks in parallel]
  EX --> T1[Code task<br/>subclass of Task]
  EX --> PT[PipelineTask]
  PT --> H[GenericHandler<br/>extract, transform, load per page]
  H --> SRC[SourceConnector<br/>rest_api, jdbc, csv...]
  H --> DST[DestinationConnector<br/>jdbc upsert...]
  EX --> TR[(Tracker<br/>job_instance / job_task_instance / job_write_log)]
  RUN --> NT[Notifier<br/>email on PARTIAL/FAILED]
  SEC[SecretResolver<br/>env var / Key Vault] -.-> SRC
  SEC -.-> DST
```

### Package layout

```
com.nns.job.system
├── api/            REST controllers and DTOs (no business logic)
├── core/           JobRunner, JobExecutor, Task, lifecycle callbacks, JobTaskResult, RunStatus
│   ├── error/      RetryableException, NonRetryableException, RecordRejectedException
│   └── retry/      RetryPolicyFactory (Resilience4j wiring)
├── definition/     JobDefinition model, JobDefinitionLoader (templates + env merge), validation
├── pipeline/       PipelineTask, GenericHandler, RecordTransformer, transforms, WatermarkPolicy
├── connector/      SourceConnector, DestinationConnector, Page, LoadResult, ConnectorRegistry
│   ├── rest/       RestApiSource
│   └── jdbc/       JdbcSource, JdbcUpsertDestination
├── tracking/       Tracker interface + JdbcTracker, InMemoryTracker, ReadOnlyTracker (dry run)
├── scheduling/     JobScheduler, RunLock, StaleRunSweeper, RetentionCleaner
├── notify/         Notifier, EmailNotifier, LogNotifier
├── secret/         SecretResolver
└── db/             entities + repositories
```

**Rule:** `core`, `pipeline`, `connector`, `definition` and `tracking` don't depend on `api` or on HTTP. The engine runs from a test or a `CommandLineRunner` just as well as from a controller.

---

## 3. Phases

Each phase leaves the app building and tested, so we can stop after any phase and still have something that works. Sizes: **S** is under a day, **M** is 1–3 days, **L** is 3–5 days.

### Phase 0: Foundation and bug fixes (done)

Notes on how Phase 0 was built:
- Spring Boot 4.2 and Java 21 instead of 3.x and 17 (see D2).
- `data.sql` was removed rather than kept as test seed data. Jobs defined in code now register their own JOB row at startup (`JobRegistrar`), and the V1 migration creates the `DEFAULT` job group.
- `spring-boot-starter-data-rest` was removed. It exposed the repositories as unauthenticated REST endpoints that could write data.
- The H2 console was removed, because the app now runs on PostgreSQL.
- `GET /job` was replaced by `POST /api/jobs/{code}/runs`, which still runs the job synchronously.
- A retry delay of 0 is allowed (`job-system.task.retry-delay`), so tests never sleep.

Follow-ups from the Phase 0 self-review (known, not yet fixed):
- ~~Times are `LocalDateTime` in the server's time zone.~~ Done in Phase 1.
- If the database is unreachable when a run finishes, its row stays `RUNNING`. The stale-run sweeper (4.6) handles this.
- Two runs of the same job can overlap (4.2), and the API has no authentication (4.8).
- If two nodes start against an empty database at the same time, both try to register the same job, and one fails on the unique constraint. Handle this before running more than one node.
- Connection pool vs. thread pool: Hikari's default is 10 connections and the task pool has 10 threads. Size them together in Phase 2, when pipeline tasks hold connections for longer.
- Defining our own task-pool bean makes Spring Boot drop its default `applicationTaskExecutor`. Revisit this if `@Async` or async MVC is used later.

**Goal:** the app builds on a current stack, runs a job correctly from start to finish, and has tests.

| ID | Task | Size |
|---|---|---|
| 0.1 | Add the Gradle wrapper. Upgrade to Spring Boot 4.2 and Java 21, and change `javax.persistence` imports to `jakarta.persistence`. Remove the duplicate `poi` dependency and the explicitly pinned Jackson versions, since Boot manages them. Fix `group` (it is currently `com.nns.file.loader`). | M |
| 0.2 | Remove the imports of JDK-internal classes (`jdk.nashorn...Setter` in `JobExecutor`, `org.omg.CORBA.Environment` in `JobInstanceLifeCycleCallback`). | S |
| 0.3 | Implement `JobRepository` as a `JpaRepository<JobEntity, Long>` with `findByCode`. Today it returns an empty entity, so `jobId` is always null. Throw `JobNotFoundException` for an unknown code. | S |
| 0.4 | `JobExecutor`: replace the busy loop over futures with `ExecutorService.invokeAll` or `CompletableFuture.allOf`. Work out the final status from **all** task results, so `onEnd()` can no longer overwrite `FAILED` with `SUCCEEDED`. | M |
| 0.5 | `JobInstanceLifeCycleCallback.onError`: set `failureReason` **before** saving. Move the code that truncates errors to 3500 characters into one shared helper. | S |
| 0.6 | Stop looking up services with `BeanUtil.getBean`. Make `JobRunner` a Spring `@Service` that builds executors with services passed in through their constructors. Delete `BeanUtil`. | M |
| 0.7 | Register Task jobs as beans: add a `JobFactory` interface (`String jobCode(); List<Task> createTasks(RunContext ctx)`). `TestJobExecutor` becomes `TestJobFactory`. The controller then runs any job by its code instead of being hard-wired to one job. | M |
| 0.8 | Use one shared, bounded `ThreadPoolTaskExecutor` bean for tasks. Today each request creates a new 10-thread pool and never shuts it down. | S |
| 0.9 | Add Postgres in `docker-compose.yml` and a Flyway baseline migration (the current tables plus `JOB_GROUP`). Keep `data.sql` only as test seed data. | M |
| 0.10 | Write the first tests: `JobExecutor` cases where all tasks succeed, one fails, and a task throws. Add one `@SpringBootTest` that runs `TestJob` from start to finish. | M |

**Done when:**
- `./gradlew test` passes on Java 21.
- Running `TestJob` writes 1 `JOB_INSTANCE` and 10 `JOB_TASK_INSTANCE` rows with correct statuses and a non-null `job_id`.
- A task that throws produces a job with status `FAILED` and a stored failure reason.

---

### Phase 1: Reliability and statuses (done)

Notes on how Phase 1 was built:
- Retry and rate limiting are our own code, not Resilience4j (see D5): `core.retry.RetryPolicy`, `core.retry.Sleeper`, `core.ratelimit.RateLimiter` and `RateLimiterRegistry`.
- Exceptions that are not one of the three new classes are still retried by default (`job-system.task.retry-unclassified=true`), so existing tasks keep working. New code should throw the specific classes.
- The default task backoff is now `10s,30s,60s` with 25 % jitter and a 5-minute cap, instead of a fixed 30 s. A job can set its own policy with `JobFactory.retryPolicy()`.
- Per-job retry settings from YAML came with Phase 2 (`performance.*`).
- `CANCELLED` is left out until cancelling exists (4.3), and `dry_run` until dry runs exist (3.6).
- The trigger column is `trigger_source`, because `trigger` is a reserved word in SQL.
- Times are now `Instant` / `TIMESTAMPTZ`. Existing rows were converted correctly: a run written at 14:51 local time (UTC-6) reads 20:51 UTC.


**Goal:** retries are driven by the type of error and set in config, and run tracking is detailed enough for pipeline jobs.

| ID | Task | Size |
|---|---|---|
| 1.1 | Add exception classes: `RetryableException` (with an optional `retryAfter`), `NonRetryableException` and `RecordRejectedException`. Document which class to throw in each situation. | S |
| 1.2 | Replace the fixed loop in `AbstractJobTaskExecutor` (3 attempts, 30 s apart) with `RetryPolicyFactory`. It builds a Resilience4j `Retry` from the job's `performance.maxAttempts` and `backoffSeconds`, retries **only** `RetryableException`, adds 0–25 % jitter and waits at least as long as `Retry-After`. Record the number of attempts on `JOB_TASK_INSTANCE.attempts`. | M |
| 1.3 | Add a `RateLimiter` for each source connection from `performance.rateLimitPerMinute`. | S |
| 1.4 | Add a `RunStatus` enum: `RUNNING, SUCCEEDED, PARTIAL, FAILED, CANCELLED`. `JobTaskResult` gets `status, recordsRead, recordsLoaded, recordsFailed, pages`. The job's status is worked out from its tasks: any task `FAILED` means the job is `FAILED`; otherwise any record failures mean `PARTIAL`; otherwise `SUCCEEDED`. | M |
| 1.5 | Flyway: add `trigger`, `environment`, `records_read/loaded/failed`, `pages`, `dry_run` and `error_class` to `JOB_INSTANCE` and `JOB_TASK_INSTANCE`, and `attempts` to `JOB_TASK_INSTANCE`. | S |

**Done when:**
- Unit tests show that a `RetryableException` is retried with backoff, a `NonRetryableException` fails on the first attempt, and `Retry-After` is honoured. The tests use a fake clock or sleeper, never a real `Thread.sleep`.
- A job whose task reports failed records ends with status `PARTIAL`.

---

### Phase 2: Config-driven pipeline jobs (done)

Notes on how Phase 2 was built:
- Definitions are read from `job-system.definitions.location` (env `JOB_DEFINITIONS`, default `classpath:job-definitions/`). A missing `jobs/` folder means no pipeline jobs. Every problem in every file is collected and startup fails with one message naming the file, the job and the field.
- The definition model is Java records with checks in their constructors, read by a strict mapper (unknown keys are errors), not Bean Validation. `incremental`, `errorHandling`, `tracking`, `schedule` and `notification` are left out until the phases that use them (3.x, 4.x); writing them today is an error, so nothing is silently ignored.
- `${name}` placeholders in definitions come from the Spring Environment. Secrets are `{secret: name}` and are read from property `secret.<name>` (env `SECRET_<NAME>`) only when a run opens a connection. Key Vault / Vault providers are not written yet.
- Connector interfaces differ from 2.4: a connector parses its options once at load time (`parseOptions`) and opens a reader or writer per run; `read(cursor, pageSize)` has no watermark yet. `{{watermark}}` comes with 3.1.
- The REST source uses the JDK `HttpClient`. Redirects are not followed, and next links must stay on the base URL's scheme, host and port, so credentials are never sent elsewhere. OAuth client credentials is included; tokens are cached until 30 s before expiry and a 401 renews them.
- The Postgres pools send strings untyped (`stringtype=unspecified`), so JSON text goes into `jsonb` and ISO strings into `timestamptz` or `uuid` columns.
- Each page read and each batch write is retried on its own (`performance.maxAttempts`, `backoffSeconds`); the task itself is not retried, so a failure never re-reads earlier pages. Only errors a connector marks retryable are retried.
- A rejected record is counted and the run ends `PARTIAL`. A batch the database refuses still fails the run; isolating the bad row is 3.2.
- Hooks and handlers are bean names. Cursors are kept in memory for one run; they need serializing for checkpoints (3.x).
- Tests: WireMock was not needed; the JDK `HttpServer` serves the mock API. Postgres tests use Testcontainers and are skipped without Docker.

**Goal:** a REST → Postgres job can be added with a YAML file and no Java.

| ID | Task | Size |
|---|---|---|
| 2.1 | Write the `JobDefinition` model as Java records with Bean Validation: `jobCode`, `description`, `enabled`, `source`, `destination`, `transform`, `incremental`, `performance`, `errorHandling`, `tracking`, `schedule`, `notification`, `handler`. | M |
| 2.2 | Write `JobDefinitionLoader`. It reads `connections.yml`, `templates.yml`, `job-types.yml` and `jobs/*.yml`, then deep-merges in the order **templates → job file → `environments/<profile>.yml` overrides** (later wins). It validates the result and caches it. On startup it upserts a registry row into `JOB` for each definition. Each job gets a **job type** worked out from (source type, destination type); the job type's default template applies unless the job lists its own templates. | L |
| 2.3 | Write `ConnectorRegistry`. Connectors are `@Component("rest_api")` beans; Spring injects them as a `Map<String, SourceConnector>` / `Map<String, DestinationConnector>`. An unknown type is a config error. | S |
| 2.4 | Write the connector interfaces: `Page readPage(options, cursor, watermark, pageSize)` and `LoadResult writeBatch(options, rows)`. | S |
| 2.5 | Write `RestApiSource`: page-number paging and next-link paging, `{{watermark}}` placeholders in query params, `recordsPath`, API-key / bearer / OAuth client-credentials auth, mapping 429/5xx to retryable and 4xx to non-retryable. | L |
| 2.6 | Write `JdbcUpsertDestination` for Postgres: `INSERT ... ON CONFLICT (keyColumns) DO UPDATE`. Write `JdbcSource` with keyset paging. | M |
| 2.7 | Write `RecordTransformer`: a `mapping` from target column to source path (dot paths); built-in transforms (`strip, lower, upper, int, bool, json, none_if_empty`) that can be chained; `default`; `required` fields. A missing required field throws `RecordRejectedException`. | M |
| 2.8 | Add the three levels of customisation. (1) Config only. (2) `transform.hook: myHookBean`, a Spring bean implementing `RecordHook`. (3) `handler: myHandlerBean`, a bean extending `GenericHandler` that overrides `extract`, `transform` or `load`. | M |
| 2.9 | Write `PipelineTask extends Task`. It loops: read a page → transform each record → load the batch, until there is no next cursor or `maxPages` is reached. | M |
| 2.10 | Secrets in config are written as references, for example `password: { secret: pg-password }`. `SecretResolver` looks for the environment variable `SECRET_PG_PASSWORD` and then a Key Vault or Vault provider, and only resolves secrets when a connector opens. | M |

**Example job (`jobs/customers_api_to_postgres.yml`):**

```yaml
jobCode: customers_api_to_postgres
description: Incrementally pull changed customers and upsert into public.customers
enabled: true
source:
  connectionRef: customers_api
  path: /customers
  params: { updated_since: "{{watermark}}", sort: updated_at }
  recordsPath: data
  pagination: { type: page_number, pageParam: page, sizeParam: page_size, totalPagesPath: total_pages }
destination:
  connectionRef: warehouse_pg
  table: public.customers
  mode: upsert
  keyColumns: [customer_id]
incremental: { field: updated_at, type: timestamp, initial: "2000-01-01T00:00:00Z" }
transform:
  mapping:
    customer_id:  { path: id, transform: int }
    email:        { path: email, transform: [strip, lower, none_if_empty] }
    country_code: { path: address.country, transform: upper }
    status:       { path: status, default: unknown }
  required: [customer_id, email]
errorHandling: { strategy: continue_on_error, watermarkPolicy: hold_on_failure }
schedule: { cron: "0 */30 * * * *", enabledEnvironments: [dev, prod] }
notification: { on: [PARTIAL, FAILED], to: [data-owners@example.com] }
```

**Done when:**
- The job above runs against a mock REST server (WireMock in tests) and loads its rows into Postgres (Testcontainers).
- A second job of the same type is added **with no Java changes**.
- An invalid definition fails at startup with an error that names the job and the field.

---

### Phase 3: Data correctness (done)

Notes on how Phase 3 was built:
- `incremental: {field, type, initial}` makes a job incremental. A REST source uses `{{watermark}}` in params, headers or body; a Postgres source filters `field > watermark` itself. Comparison is strictly greater-than, so a "second run reads 0 records"; rows that arrive later with a value equal to the watermark are missed, so use a field that only grows (an update timestamp with enough precision, or a version number).
- `hold_on_failure` (default) keeps the watermark where it was if any record failed, as the Python app does, rather than "never past the earliest failed record": that would need every loaded value kept in memory. `advance_past_failures` follows the loaded records.
- Row-by-row fallback happens only for data errors (SQLState classes 22 and 23, and 21000: an upsert batch holding the same key twice, which happens when a source returns a record twice while it changes). A missing table or a permission error still fails the run instead of failing every row.
- The tracker is `PipelineTracker` with `JdbcPipelineTracker` and a read-only wrapper for dry runs; the in-memory one lives in the tests. Run rows themselves are still written by the existing JPA lifecycle callbacks.
- A dry run still gets a `JOB_INSTANCE` row (`dry_run = true`) so it shows in history; it writes nothing to the destination, the write log or checkpoints, and does not move the watermark. Only pipeline jobs support it.
- Run options use the body planned for 4.1 (`{"overrides": {"dryRun", "watermark"}}`) on today's synchronous endpoint.
- Resuming starts a **new** run (`resumed_from_id`, trigger `RESUME`) that carries on from the failed run's checkpoint with the same starting watermark and its totals. Only the job's latest run can be resumed, and only if it is `FAILED` or still `RUNNING` without running in this application (it is then marked `FAILED`). That check is in memory, so it assumes one node, like 4.2/4.6. Two resumes at once are not prevented until 4.2.
- A resumed run reads again the page that was in progress, so resuming is only duplicate-free with `mode: upsert`, and that page's write-log rows may appear twice.
- A failed run now reports the counts its task had recorded, not zeros.
- Postgres pools set `logServerErrorDetail=false`, so row values ("Failing row contains ...") stay out of logs and the write log unless `tracking.logPayloads` is on.

**Goal:** loads can be repeated safely and run incrementally, and failures can be traced down to a single record.

| ID | Task | Size |
|---|---|---|
| 3.1 | Watermarks. At the start of a run, read the `new_watermark` of the job's last run that did not fail (or `incremental.initial`, or an override). Track the highest value of the watermark field seen. At the end of the run, apply the policy: `hold_on_failure` never moves past the earliest failed record; `advance_past_failures` follows the successful records; a `FAILED` run never moves the watermark. | M |
| 3.2 | Row-by-row fallback. If a batch fails because of its data, replay it one row at a time, each in its own **savepoint**. Good rows commit and bad rows are rejected one by one. | M |
| 3.3 | Flyway adds the `JOB_WRITE_LOG` table: `id, job_instance_id, job_task_instance_id, page_no, scope (BATCH/RECORD), stage (EXTRACT/TRANSFORM/LOAD), status, record_key, error_message, payload (nullable, only if logPayloads=true), created_at`. Batch rows are written when `writeLogScope=batch`; every failed record is always written. | M |
| 3.4 | Checkpoints. After each page, save `cursor`, the running totals and the page number on `JOB_TASK_INSTANCE`. `POST /api/runs/{id}/resume` restarts a `FAILED` or stale run from its last cursor. | L |
| 3.5 | `errorHandling.strategy`. `continue_on_error` keeps going; `fail_fast` stops at the first failed record; `maxFailedRecords` stops once that many records have failed. | S |
| 3.6 | Dry run. Extract and transform run as normal; `ReadOnlyTracker` and a destination that doesn't write mean nothing is saved and the watermark doesn't move. | S |
| 3.7 | Split `Tracker` into an interface with `JdbcTracker` (production), `InMemoryTracker` (tests) and `ReadOnlyTracker` (dry run). | M |

**Done when:**
- Running the same job twice with no source changes leaves the destination unchanged: no duplicate rows, and the second run reads 0 records.
- In a batch of 500 rows with 1 bad row, 499 rows load, 1 row is logged in `JOB_WRITE_LOG` with stage `LOAD` and its record key, and the run ends `PARTIAL`.
- A run killed partway through can be resumed and finishes without loading anything twice.
- A dry run writes nothing.

---

### Phase 4: Operations (done)

Notes on how Phase 4 was built:
- A run is recorded and its job claimed on the caller's thread, then it runs on a bounded run pool (`job-system.runs.*`); past the queue a start is refused with 503 and the run is recorded `FAILED`. `JobRunner.run(...)` still waits for the run, for code and tests.
- The claim (`JOB.running_instance_id`) is set in the transaction that inserts the run and cleared in the one that saves its end, so a claim never outlives its run except after a crash; the sweeper then clears it. The run is registered in memory before it commits, so a committed `RUNNING` run that this application does not know about is abandoned. That held on one node only; since 5.4 a run is abandoned when its node stops stamping it.
- Cancel is new status `CANCELLED`: `POST /api/runs/{id}/cancel`, a run over `job-system.runs.max-duration`, or shutdown. It interrupts the run's threads and waits up to 30 s for tasks to record their end. A cancelled run keeps its checkpoint and can be resumed; it never moves the watermark.
- Security uses API keys (`X-API-Key`, `JOB_API_KEYS`), not OAuth2. Without keys the API is open in `local` only; elsewhere startup fails. There was no H2 console to turn off: H2 is a test dependency only.
- `GET /api/jobs/{code}` masks headers, `auth` fields other than type/tokenUrl/scope/clientId/username, keys that look like credentials, and URL passwords. Secret values were never in the definitions; references are shown as written.
- `validate` re-reads the definitions from disk as a restart would; it does not reload them (`POST /api/definitions/reload` does, since 5.1).
- The notification CSV has no payloads, only record keys and errors, because email leaves the system. Dry runs never notify.
- Review fixes: task and run ends are saved with the interrupt flag cleared, so a late cancel cannot break the save; the run pools `@DependsOn` the database beans so they stop first on shutdown; SMTP timeouts are set because emails are sent on the run's thread; credential-like query parameters in URLs are masked; `RunSummary` keeps its Phase 3 fields (only `cancelRequested` and `tasks` are left out when empty).
- Abandoned runs are closed with a conditional update (`WHERE status = 'RUNNING'`), so a run that finishes during a sweep keeps its real status.

**Goal:** the app can be run and monitored without reading logs or querying the database.

| ID | Task | Size |
|---|---|---|
| 4.1 | **Start API.** `POST /api/jobs/{code}/runs` with body `{ "overrides": { "dryRun": true, "watermark": "..." } }`. It returns **202** with a `Location: /api/runs/{id}` header, **409** if the job is already running, **404** for an unknown job and **400** for bad overrides. Only `dryRun` and `watermark` are accepted as overrides. | M |
| 4.2 | **One active run per job.** `JOB` gets a `running_instance_id` column; a run claims it atomically with `UPDATE job SET running_instance_id=? WHERE code=? AND running_instance_id IS NULL`, which works on every database. The run releases it when it finishes, and the stale-run sweeper releases it if the run dies. | S |
| 4.3 | **Read and admin API.** `GET /api/jobs` (code, type, enabled, schedule, last status), `GET /api/jobs/{code}` (definition after merging, **with secrets masked**), `GET /api/jobs/{code}/validate`, `GET /api/jobs/{code}/runs?limit=`, `GET /api/runs/{id}` (status, counters, progress), `GET /api/runs/{id}/failures`, `POST /api/runs/{id}/cancel`. | M |
| 4.4 | **Scheduler.** Each job has a `schedule.cron` (Spring 6-field cron, UTC) and an `enabledEnvironments` list (an empty list means it never runs on a schedule). They are registered with `TaskScheduler`/`CronTrigger` at startup. A schedule slot is skipped with a warning if the job is still running. Add ShedLock when we run more than one node. | M |
| 4.5 | **Notifications.** A `Notifier` interface with `LogNotifier` and `EmailNotifier` (`spring-boot-starter-mail`). Mail is sent when the run's status is in `notification.on`, with failed rows attached as a CSV. A failed notification is logged and never fails the run. | M |
| 4.6 | **Clean-up jobs.** `StaleRunSweeper` marks runs that have been `RUNNING` longer than a configured time as `FAILED` and releases their lock. `RetentionCleaner` implements the two empty `deleteXOlderThanNinetyDays()` stubs (retention period set in config) and runs on a schedule rather than at the start of every job. Since Phase 3, delete `JOB_WRITE_LOG` rows before their runs, clear `resumed_from_id` on runs that point at a deleted run, and keep each job's latest run that set a watermark. | S |
| 4.7 | **Observability.** Expose Actuator `health` and `metrics`, and add Micrometer counters and timers for runs, records and retries per job. Put `jobCode` and `runId` in the logging MDC so every log line can be traced to a run. | M |
| 4.8 | **Security.** Protect `/api/**` with Spring Security (an API key or OAuth2 resource server), and turn off the H2 console outside the `local` profile. | M |

**Done when:**
- A scheduled job runs in `dev` but not in `uat` when its `enabledEnvironments` is `[dev, prod]`.
- Starting a running job a second time returns 409.
- A `PARTIAL` run sends one email with a CSV of the failed rows attached.
- `/api/jobs/{code}` never shows a secret value.

---

### Phase 5: Extensions (done, except the UI and SFTP)

Done, in this order:

- **5.1 Definition snapshots and reload.** Each run records the SHA-256 of its masked, canonical definition (`JOB_INSTANCE.definition_hash`); the definition itself is stored once in `JOB_DEFINITION` and shown by `GET /api/runs/{id}/definition`. Retention deletes definitions no run uses. `POST /api/definitions/reload` loads every catalog first and swaps them in only if all are valid (422 with every problem otherwise); runs in progress keep their definition and the scheduler registers again.
- **5.2 Replay.** `POST /api/runs/{id}/replay` reads the run's failed records from `JOB_WRITE_LOG` (needs `logPayloads: true`) instead of the source, and processes them with the job's current transform and destination. A replay never moves the watermark and cannot be resumed (`JOB_INSTANCE.replay_of_id`).
- **5.3 Connectors.** A `file` source (CSV streamed with commons-csv; Excel with POI, read into memory and limited by `maxFileSizeMb`), one folder per connection, files in name order, progress saved as file and row. A `rest_api` destination, one request per row or per page; 4xx answers fail the row, 401/403/405 fail the run, 408/429/5xx are retried. SFTP was left out.
- **5.4 Several nodes and circuit breakers.** Runs record their node (`node_id`) and are stamped every heartbeat interval (`heartbeat_at`); a run is abandoned when its node stopped stamping it, so nodes no longer close each other's runs. A cancel for another node's run is left in `cancel_requested` and picked up with that node's next heartbeat. ShedLock (`SHEDLOCK`, database time) makes one node fire each schedule slot (lock kept 30s) and run the sweep and clean-up. A Resilience4j circuit breaker per source connection wraps page reads; only transient errors count; an open breaker fails reads with a `RetryableException` whose `retryAfter` is the breaker's wait.
- Error messages about record data name the type and length of a value, never the value (`Values.describe`).

Still open:

- A small UI for listing jobs and runs, viewing failures and starting runs.
- SFTP file sources.
- A queue between the API and the workers, if runs ever need to move between nodes.
- Node tags: run a job only on nodes that can reach what it needs, such as a file share (deferred in Phase 8).


### After Phase 5: job definitions in JSON files only

- Definitions moved from YAML to JSON, in the Python function app's layout and names: `connections.json`, `templates.json`, `job_types.json`, `jobs/*.json` (one job, or `{"jobs": [...]}`), `environments/<env>.json`. Jobs are named by `jobName` and have `description`, `enabled` and `schedule.enabled`. Duplicate keys in a file are an error.
- Jobs are no longer in the database: `JOB` and `JOB_GROUP` are gone, runs record their `job_name`, and the one-run-per-job claim is a `JOB_LOCK` row. Switching a job off is `"enabled": false` in its file (or in an environment's overrides), not `JOB.IS_ACTIVE`.
- Java jobs are defined by a file too: `"factory"` names the `TaskFactory` bean that makes the tasks; the file gives the name, description, enabled flag, schedule and notifications. A bean no file names never runs.

---

### Phases 6 and 7: ideas from Cronicle

Phases 6 and 7 borrow from [Cronicle](https://github.com/jhuckaby/Cronicle), a multi-server job scheduler. We take ideas only: Cronicle v1 reaches end of life on 31 December 2026, and nothing here depends on it.

What we already have, and don't need from Cronicle:
- Cron schedules enabled per environment.
- One run per job across all nodes; an overlapping schedule fire is skipped.
- Retries with backoff, cancel, email notifications, API keys and metrics.
- Failover across nodes: heartbeats and ShedLock.
- Re-running from a chosen point: the watermark override does per job what Cronicle's "Time Machine" does.

Left out on purpose:

| Cronicle feature | Why not |
|---|---|
| Plugins in any language (JSON over stdin and stdout) | Running arbitrary processes brings sandboxing and security work. Revisit only if teams outside Java need to add jobs. |
| Choosing a node per run (least CPU, round robin) and multiplexing (run on every node) | Needs a queue in the database that nodes claim runs from; see "Still open" under Phase 5. |
| CPU and memory limits per job | Jobs are threads in one JVM, so per-job CPU and memory can't be measured reliably. |
| Detached mode (jobs that survive a restart) | A restart cancels runs in progress and records them `CANCELLED`, and pipeline runs can then be resumed from their last page. Java runs can't be resumed, but they can be started again. |
| Web UI | Already listed under Phase 5 as still open. |

Every new field below is checked when definitions are loaded, so a mistake stops startup, or fails `POST /api/definitions/reload` with 422, like any other definition problem.

---

### Phase 6: Scheduling and run control (done)

Built as planned, with these differences:
- Only plain starts queue (6.2). A dry run, a watermark override, a resume or a replay answers 409 while the job runs, since its options would have to be kept until it starts. Stopping the application starts no queued run; the next sweep after a restart starts the one holding the claim.
- Webhook events are named by what happened (6.5): `STARTED`, `SUCCEEDED`, `PARTIAL`, `FAILED`, `CANCELLED` and `LAUNCH_FAILED`. One `on` list per webhook chooses among them, and the default is `PARTIAL`, `FAILED` and `LAUNCH_FAILED`. The link property is `job-system.notification.public-url` (`JOB_PUBLIC_URL`). A disabled or removed job is a launch failure too.
- `includeDryRuns=true` adds dry runs to the statistics (6.6). Replays are always left out: they rework another run's failures and would skew the figures.
- Catch-up (6.3) counts a slot as covered by any run that was going at that time or started since, including `QUEUED` runs but not dry runs or replays. A job that has never run is not caught up, so deploying or adding a job doesn't start it at once.
- A queued run that ends without starting (cancelled, or its job switched off) cannot be resumed and doesn't count as the job's latest run, so the run before it can still be resumed.

**Goal:** jobs can depend on each other, missed or overlapping schedule slots are handled on purpose, and the outcome of runs reaches other systems without anyone reading the API.

| ID | Task | Size |
|---|---|---|
| 6.1 | **Per-job timeout and time zone.** A job's `"timeoutMinutes"` (Java and pipeline jobs) replaces `job-system.runs.max-duration` for that job. It may be longer or shorter than the global limit. It is counted the same way, from the start request, except that a `QUEUED` run (6.2) counts from when it gets the job's claim. `schedule.timeZone` is an IANA zone (`"Europe/London"`, default `UTC`) used by the job's `CronTrigger`, so a 02:00 job stays at 02:00 local time across daylight-saving changes. An unknown zone is a definition problem. | S |
| 6.2 | **Queue instead of skip.** `"onOverlap": "skip"` (the default, today's behaviour) or `"queue"`, with `"queueLimit"` (default 1). In `queue` mode, a start while the job is running is recorded as a run with new status `QUEUED`, and the API answers 202 with that run's id instead of 409. When the running run ends, the transaction that releases its `JOB_LOCK` row hands the claim to the oldest queued run. The node that finished the run then starts it on its run pool. If that node dies between the two steps, the sweeper finds a `QUEUED` run that holds the claim but hasn't started, and starts it. A queued run can be cancelled. Past `queueLimit`, a start is refused with 409, as now. `GET /api/jobs` shows the queue length.<br>`QUEUED` (waiting for the job) is different from a run waiting for a slot in the run pool, which shows as `RUNNING` today. Adding a status touches every check for `RUNNING`, about 30 places: `RunStatus.finished()`, the sweeper, heartbeats, cancel, resume and retention. Each one needs a decision on how it treats `QUEUED`. | M |
| 6.3 | **Catch-up for missed schedule slots.** `schedule.catchUp: true` (default false). Scheduled runs record the slot they were fired for (`JOB_INSTANCE.scheduled_for`). At startup and after a reload, one node (under ShedLock) checks each job that is enabled, scheduled in this environment and not paused (7.5). It finds the job's latest slot within `schedule.catchUpWindow` (ISO duration, default `P1D`). If no run of the job had started or was running at that slot's time, it starts one run with trigger `CATCH_UP` for that slot. A slot skipped because the job was still running therefore isn't caught up: that skip was on purpose. It starts one run, not one per missed slot: pipeline jobs pick up all missed records through their watermark. `RunContext` gets `scheduledFor`, so a Java job can process "yesterday" correctly when it runs late. | M |
| 6.4 | **Chain reactions.** `"onSuccess"`, `"onPartial"` and `"onFailure"` each list job names to start when a run ends with that status, with trigger `CHAIN`. Runs record the run that triggered them (`JOB_INSTANCE.triggered_by_run_id`); `GET /api/runs/{id}` shows both directions. Load-time checks: every named job exists, and the three lists taken together have no cycle, so a job can't chain to itself as a retry. A chained job that is already running follows its `onOverlap` policy. A chained start that is refused (the target is disabled, already running with `skip`, or paused) is logged and sent as a `LAUNCH_FAILED` webhook (6.5). Dry runs, replays and cancelled runs don't chain. A resumed run chains when it ends, so a run that failed and is then resumed successfully fires `onFailure` first and `onSuccess` later. Passing values to the next job comes with run parameters (7.1). | M |
| 6.5 | **Webhook notifier.** `notification.webhooks`: a list of `{url, on, headers}`. Events are `RUN_STARTED`, `RUN_FINISHED` (filtered by status through `on`) and `LAUNCH_FAILED`. `LAUNCH_FAILED` covers an automatic start (schedule, catch-up or chain) that couldn't happen: the run pool is full, or the job or its group is disabled, or the target of a chain refused the start. A schedule fire skipped under `"onOverlap": "skip"` is intended, so it isn't a launch failure. It sends a JSON POST with job name, run id, status, trigger, environment, start and end times, duration, record counts, failure reason and a link to the run (new property `job-system.public-url`). It never sends record data. Header values may be `{"secret": ...}`, and URLs and headers are masked in `GET /api/jobs/{jobName}` and in logs, like other credentials. Requests are sent off the run's thread, with timeouts and up to 3 attempts. A failed webhook is logged and never changes the run. It is a new `Notifier`, next to `EmailNotifier`. | M |
| 6.6 | **Job statistics.** `GET /api/jobs/{jobName}/stats?last=50`. It returns runs by status, success rate, average and 95th-percentile duration, average records read, loaded and failed, and the time of the last successful run. Dry runs and replays are left out unless `includeDryRuns=true`. The figures are computed in Java from the last N rows of `JOB_INSTANCE`, so they work the same on H2 and Postgres and need no new table. | S |

**Done when:**
- A job with `"schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London"}` fires at 02:00 London time in both winter and summer.
- A run longer than its job's `timeoutMinutes` ends `CANCELLED`, while other jobs keep the global limit.
- With `"onOverlap": "queue"`, a second start while the job runs returns 202 and a `QUEUED` run, which runs when the first ends, including when the first run's node crashed.
- A job with `catchUp` whose 02:00 slot fell while the application was stopped runs once after startup, with trigger `CATCH_UP` and `scheduled_for` set to 02:00.
- A → B on success: a `SUCCEEDED` run of A starts B, and B's run points back at A's. A cycle A → B → A is reported when the definitions are loaded.
- A `FAILED` run POSTs to its webhook once; a webhook that answers 500 three times is logged, and the run's status is unchanged.

---

### Phase 7: Parameters, visibility and access (done)

Built as planned, with these differences:
- Named keys are `job-system.security.keys[n].name`, `.role` and `.key` (7.4): `api-keys` stays a plain list, so it cannot take objects. `GET /api/audit` needs an ADMIN key, since it names the other keys. Audit entries are kept for `job-system.retention.audit-keep` (365d), and the time column is `audited_at`.
- `JOB_PAUSE` is keyed by `pause_key`, a jobName or `*` for the whole scheduler (7.5), since a key column cannot be null.
- Runs record their group (`JOB_INSTANCE.group_name`), and a group's `JOB_GROUP_LOCK` row holds its `max_concurrent` (7.3). The row is written by the first claim in the group, not when definitions load. Each sweep brings the rows in line with the loaded definitions (a removed limit drops its row) and gives free group places to queued runs, which covers a changed limit and a node that stopped between ending a run and starting the next.
- Runs with parameters queue like plain runs (6.2), since their parameters are stored on the run.
- A parameter in a REST `path` is encoded as one path segment, and one in a file `path` may not hold a separator, `..` or a glob character (7.1), so a value cannot change where a job reads or writes.
- Pages report progress themselves (`Page.progress`, `progressMessage`) rather than a total (7.2). A run log keeps an exception as its class only, without its message, which can quote data. Each application context keeps only its own runs' lines, and `job-system.run-log.enabled=false` keeps none.

**Goal:** a run can be told what to work on, people can follow a run without server access, and the API knows who did what.

| ID | Task | Size |
|---|---|---|
| 7.1 | **Run parameters.** A job declares `"parameters": {"region": {"type": "string", "allowed": ["EU", "US"], "default": "EU", "description": "..."}, "asOf": {"type": "date", "required": true}}`. Types are `string`, `int`, `decimal`, `bool`, `date` and `timestamp`. A parameter is either required or has a default, not both. `POST /api/jobs/{jobName}/runs` takes `{"parameters": {...}}` and answers 400 naming the parameter that is missing, unknown or of the wrong type. Scheduled and catch-up runs use the defaults, so a job with a required parameter can't have a schedule (checked at load time). Parameters travel in `RunOptions`, and declared parameters must pass `checkOptions`, which today refuses every option a job doesn't support. A chain can pass values: `"onSuccess": [{"job": "load_marts", "parameters": {"region": "{{param.region}}"}}]`. Plain job names, as in 6.4, still work. A chain must supply every required parameter of its target (checked at load time). Parameters are stored on the run (`JOB_INSTANCE.parameters`, JSON), and resume and replay reuse them. Java jobs read them from `RunContext.parameters()`. Pipeline jobs use `{{param.name}}` in REST `path`, `params`, `headers` and `body`, and in file `path`, but never in SQL identifiers such as `table`. Parameters must not carry secrets; the guide says so. | L |
| 7.2 | **Live progress and run logs.** Tasks get a `progress(fraction, message)` handle. Pipeline tasks report files done out of files found (file source), or pages out of a total when the source gives one. That needs an optional total on `Page`, which the REST connector fills from `totalPagesPath`. Progress is stored on `JOB_TASK_INSTANCE`, and the run's progress is the mean of its tasks'. A Logback appender keyed on the `runId` MDC value writes the run's log lines at INFO and above to `JOB_RUN_LOG(run_id, seq, logged_at, level, logger, message)`, at most `job-system.run-log.max-lines` (5,000) per run, with a final line saying how many were dropped. It captures only the application's own loggers by default (`job-system.run-log.loggers=com.nns.job.system`, plus the packages of the job's own beans). Library loggers can include data: a Postgres constraint error, for example, quotes the key value. Writes are batched on a separate thread with no MDC, so the appender's own database writes are never captured. `GET /api/runs/{id}/log?after={seq}` lets a client follow a run. Retention deletes the logs with their runs. Log messages follow the existing rule: never record values. | L |
| 7.3 | **Job groups** (Cronicle's "Categories"). `groups.json` defines groups: `{"finance": {"description", "enabled", "maxConcurrent", "notification"}}`. A job joins one with `"group": "finance"`, and `environments/<env>.json` can override groups under a `"groups"` key. A disabled group disables its jobs, and the 409 says the group is disabled. A group's `notification` applies to its jobs that have none of their own. `maxConcurrent` caps the group's running jobs across all nodes. The claim locks the group's `JOB_GROUP_LOCK` row (created when definitions are loaded) and counts the group's `JOB_LOCK` rows (new `group_name` column) in the same transaction. Over the cap, the start follows the job's `onOverlap` policy. A run queued for its group's cap, not its own job, is handed on when any run of the group ends, which extends the hand-off in 6.2. `GET /api/jobs?group=finance` filters by group. | M |
| 7.4 | **API key roles and an audit log.** Keys get a name and a role: `job-system.security.api-keys[n].name`, `.role`, `.key`, with the key itself from an environment variable or secret. The plain `JOB_API_KEYS` list keeps working, as `ADMIN` keys named `key-1`, `key-2` and so on. Roles: `READ` (GET requests only), `OPERATE` (also start, cancel, resume, replay, pause) and `ADMIN` (also reload definitions). A request outside its key's role gets 403. Runs record who started them (`JOB_INSTANCE.started_by`: the key's name, `scheduler`, or the triggering run). `JOB_AUDIT(id, at, actor, action, job_name, run_id, outcome, details)` records every change made with a valid key, including those refused with 403, and is shown by `GET /api/audit?jobName=&since=`. Requests with an unknown key (401) are counted in a metric, not audited, since they have no actor. In `local`, where the API is open, the actor is `anonymous`. Audit rows are kept for `job-system.audit.keep` (365 days), longer than runs. The key itself is never logged or stored. | M |
| 7.5 | **Pausing at run time.** `POST /api/scheduler/pause` and `/resume` pause or resume all schedules. `POST /api/jobs/{jobName}/pause` and `/resume` do the same for one job, with an optional reason. State lives in `JOB_PAUSE(job_name, paused_by, paused_at, reason)`, where a null `job_name` means the whole scheduler, so every node sees it. A paused job doesn't start by itself: no schedule fire, catch-up or chain starts it, though it can still be started through the API. A `catchUp` job catches up on resume. Each automatic start reads `JOB_PAUSE` (one small query), so all nodes agree at once. Pausing is runtime state, not a definition change: a reload doesn't clear it, and `GET /api/jobs` shows it with who paused it and why. | S |

**Done when:**
- A run started with `{"parameters": {"region": "APAC"}}` against `allowed: ["EU", "US"]` is refused with 400 naming `region`, and a run with `"EU"` calls the API with `?region=EU`.
- `GET /api/runs/{id}/log?after=0` shows a running Java job's lines as they are written, and progress reaches 1.0 when the run ends.
- With `"maxConcurrent": 1` on a group, a second job of that group is refused (or queued) while the first runs, on any node.
- A `READ` key gets 403 on `POST /api/jobs/{jobName}/runs`, and the refusal appears in `GET /api/audit` with the key's name.
- A paused job skips its 02:00 slot, can still be started through the API, and appears as paused in `GET /api/jobs` after a reload.

---

### Phases 8 and 9: open source and small features

The project is to be released as open source, and it should be simple to use. "Simple" is judged by a newcomer in their first 15 minutes: clone it, start it, define a job, see it run. Phases 0–7 added many features (six definition files, 28 settings, chains, slots, catch-up, queueing, groups, pauses, roles, audit, parameters). Phase 8 makes them layered: the basics are obvious, and the advanced parts stay out of sight until someone needs them. Phase 9 then adds only small features that make jobs easier to write or easier to call.

The project's one-line identity, for the README and the repository description:

> A self-hosted service that runs resumable data jobs (REST, files, databases) defined in JSON, with run history, checkpoints and a REST API, so your scheduler or orchestrator (cron, Airflow, anything) just calls it.

Considered and left out on purpose (ideas from [PowerJob](https://github.com/PowerJob/PowerJob) and others):

| Idea | Why not |
|---|---|
| Workflows (DAGs) with joins, decision nodes and nested workflows | Airflow and similar orchestrators do this well (D8). Building it here would mean partial reruns, backfills, per-node timeouts and a graph UI: a second orchestrator to maintain. |
| Map, MapReduce and broadcast execution (a run split across nodes, or one run on every node) | The most complexity for the fewest users: per-task claims and heartbeats, and runs that end only when every part ends. Revisit when one node is too slow for a job. |
| Shell, Python and PowerShell processors | Running scripts from definitions is a large security surface in a public project. |
| Loading job code from external jars at run time | Code would change without a release, review or tests. |
| Connections written inline in a job | Connections are reusable templates (D7). |
| Daily time-window schedules ("every 15 minutes from 08:00 to 18:00") | Rarely needed; cron covers most cases. `fixedDelay` (9.4) covers polling. |
| Node tags (run a job only on nodes that can reach a file share or a VPN) | Matters only with several nodes. Deferred until someone needs it; see "Still open" under Phase 5. |

---

### Phase 8: Ready for open source (done)

Built as planned, with these differences:
- The quickstart's pipeline job copies REST → Postgres, not REST → file: there is no file destination (8.1). The mock API is nginx serving fixed JSON pages, and the job loads into a `shop` database created in the same Postgres container. `docker compose up --build` builds the image locally until the first release publishes it. Ports are bound to `127.0.0.1` only.
- The loader already treated every file but the job files as optional (8.2). What changed is the messages: an unknown connection, template, job type or group now names the file it should be in, or says the file is missing (`there is no connections.json, or it defines none`).
- Kheya already refused to start without API keys outside `local`, which is stronger than the planned warning (8.3). The Docker image defaults to `KHEYA_ENVIRONMENT=production`, so the image never starts with an open API by accident. `application.properties` keeps only the settings deployments change; `docs/reference.md` lists every setting with its default.
- `JOB_ONBOARDING_GUIDE.md` and the README's sections were split into `getting-started.md`, `concepts.md`, `advanced.md` and `reference.md` (8.4), and the guide was removed.
- The OpenAPI document is generated by springdoc (3.3.1, built for Spring Boot 4.2) at `GET /api/v1/openapi`, which needs a READ key like the rest of the API (8.5). A test checks that it lists exactly the controllers' endpoints, all under `/api/v1`.
- The package is `io.github.sarkarn.kheya` (8.6). The sample job is `HelloJob` (`HelloJobFactory`, `HelloTask`) in the `examples` package, which stays in the main jar: the quickstart uses it, and a bean no definition names never runs. The version is `0.1.0-SNAPSHOT`; a release build passes `-PreleaseVersion=0.1.0`. Only the runnable jar is built.
- CI runs the Postgres tests with Testcontainers, so it needs no Postgres service container (8.7). The release workflow runs on a `v*.*.*` tag: it attaches the jar to a GitHub release and pushes `ghcr.io/<owner>/kheya` with the version, `major.minor` and `latest` tags. The code of conduct is the Contributor Covenant 2.1. `SECURITY.md` points to GitHub's private vulnerability reporting.
- `git_key_setup` is removed (8.8). A gitleaks scan of all 22 commits found no secrets. The history still holds the author's email in every commit, and a third party's email in an old `@author` tag (removed in a later commit). The GitHub repository was already public, so that history is already published; whether the renamed repository keeps it is still open.

After the phase, outside the code: the GitHub repository is renamed `kheya`, with private vulnerability reporting on, a description and topics. Code of conduct reports go to GitHub's report abuse form (or a public issue for what isn't sensitive), so the project publishes no email address.

The repository keeps its history (decided): it had been public since 2023, so rewriting it could not recall copies already made. The first release is `v0.1.0`.

**Goal:** a newcomer gets a job running in five minutes from the README alone, the docs grow with what they need, and the repository is safe and clear to publish.

| ID | Task | Size |
|---|---|---|
| 8.1 | **Five-minute quickstart.** A `Dockerfile` and a `docker-compose.yml` that start Postgres and the app, from a published image or by building locally. A sample `definitions/` folder with a `connections.json` (one REST API and one local folder) and two jobs: a REST → file pipeline job and a small Java job. The REST connection must not need a key and must work offline, so the compose file also starts a small mock API with fixed sample data; a public API can change or go away. The README's first screen covers only: what it is (the identity above), `docker compose up`, starting the sample job with one `curl`, and reading its run and log. | M |
| 8.2 | **Smallest set of definition files.** Required: the job files (`jobs/*.json`), plus `connections.json` once a job reads or writes data. Optional: `templates.json`, `job_types.json`, `groups.json` and `environments/<env>.json`. The loader already treats all but the job files as optional; this task makes the docs and the samples say so, and checks that every error about a missing connection, template, type or group names the file it should be in. Connections stay separate (D7). | S |
| 8.3 | **Settings with good defaults.** Go through the 28 `job-system.*` settings: each has a default that suits a single node, and the docs list the few that must be set for production (the database and at least one API key) apart from the rest. The app logs a warning at startup when the API is open and the profile is not `local`. | S |
| 8.4 | **Layered docs.** `README.md` becomes short: identity, quickstart, links. `docs/` gets four parts: **Getting started** (the quickstart in more detail, the first own job), **Concepts** (jobs, runs, tasks, connections, pipeline and Java jobs, schedules, statuses, resume and replay), **Advanced** (parameters, chains, queueing, catch-up, groups, pausing, roles and audit, webhooks, several nodes) and **Reference** (every definition field, every setting, the API, metrics, error messages). `JOB_ONBOARDING_GUIDE.md` and the README's current sections are split into these. This plan moves to `docs/design/`. | M |
| 8.5 | **A stable API.** Every endpoint moves under `/api/v1`, so later changes can be made without breaking users. An OpenAPI document describes it (generated, if a generator supports Spring Boot 4, otherwise written by hand and checked by a test against the controllers). Errors stay RFC 9457 problem answers. | S |
| 8.6 | **Project name and code layout.** The project is named **Kheya** (decided). Kheya (খেয়া) is Bengali for the ferry crossing: a boat that carries cargo from one bank to the other, trip after trip, as the project carries data from source to destination page by page. It is also the title of Rabindranath Tagore's 1906 poetry collection. The README gives the meaning and pronunciation ("KHEH-yah"). Renames: the `com.nns.job.system` package and the Gradle group become `io.github.<github-user>.kheya`; the settings prefix `job-system.*` becomes `kheya.*` (environment variables `JOB_*` become `KHEYA_*`); metrics `job.*` become `kheya.*`; the jar, the Docker image (`ghcr.io/<github-user>/kheya`) and the GitHub repository are named `kheya`. Move the sample classes in `exec/` (`TestTask`, `TestJob…Callback`) into a clearly named `examples` package or module that the quickstart uses. Set version `0.1.0`. Before release, check that the name is free on Maven Central and Docker Hub. | M |
| 8.7 | **Repository hygiene.** A `LICENSE` file that GitHub recognises: **Apache-2.0** (decided; the file and the README's licence section are done). It replaces the README's old text, which said MIT but was a BSD-style licence with a placeholder. `CONTRIBUTING.md` (build, test, code rules such as "errors name types and lengths, never values"), `SECURITY.md` (how to report a vulnerability), a code of conduct, and issue and pull request templates. CI on GitHub Actions: build and all tests on each push and pull request, with Postgres as a service container. A release workflow publishes the jar and the Docker image (GitHub Container Registry) for each version tag. Dependabot for Gradle and Actions. | M |
| 8.8 | **Safe to publish.** Remove `git_key_setup` (it names a personal SSH key file) and add it to `.gitignore`. Scan the whole history for secrets and personal data (for example with gitleaks), including connection URLs, test data and references to private projects. Decide whether the public repository keeps this history or starts fresh from one commit; a fresh start also drops files already deleted. Commits use the author's GitHub noreply address if the personal email should stay private. | S |

**Done when:**
- On a clean machine with Docker, following only the README: `docker compose up`, one `curl`, and the sample job's run shows `SUCCEEDED` with its log lines, within five minutes and without network access beyond pulling images.
- A job folder with just `jobs/my_job.json` and `connections.json` loads; removing a connection the job uses fails startup with a message that names `connections.json`.
- Every endpoint answers under `/api/v1`, and the OpenAPI document matches the controllers (a test checks it).
- CI is green on a pull request; pushing tag `v0.1.0` publishes the jar and the image.
- GitHub shows the licence; a history scan finds no secrets or personal files.

---

### Phase 9: Small features (done)

Built as planned, with these differences:
- Call and SQL jobs (9.1, 9.2) sit beside Java jobs: a job file has exactly one of `factory`, `call` and `sql`, and the API shows their type as `HTTP_CALL` or `SQL`. Their retries and rate limit come from the job's `performance` (connections hold no retry settings). The paging fields are refused, and `maxAttempts` defaults to 4 as for pipelines, so the docs advise `maxAttempts: 1` for a call that must never be sent twice. A call outputs `statusCode` and `durationMs`; a SQL job `rowsAffected` and `durationMs`. A SQL statement also refuses `?` and `{{...}}`. Its error names the SQLState and the error class, and carries no cause, so the driver's message reaches neither the logs nor the run. Neither kind takes a dry run, watermark, resume or replay. A call never reads the response body; cancelling a SQL run cancels its statement on the server.
- An `Idempotency-Key` repeat (9.3) is compared on its parameters (defaults applied) and `dryRun`; a watermark override is not stored, so it is not compared. A key is 1 to 200 printable ASCII characters. Two requests racing with one key both get the same run (the second hits the unique index and returns the first's run).
- `waitFor` is a second handler for `GET /api/v1/runs/{id}`, selected by the parameter, returning a `DeferredResult` polled on its own two threads (so waits never hold up schedules), at most 200 at once per node; the security rules let async dispatches through, as they do error dispatches, because the request was authorized when it came in.
- Outputs are set with `output(key, value)` in a `Task` or `RunContext.output(...)`. A failed run keeps the outputs set before it failed. Pipelines output `recordsRead`, `recordsLoaded`, `recordsFailed`, `pages` and `watermark`, and webhook bodies carry `outputs`. `{{upstream.key}}` of an output the run did not set passes nothing.
- A fixed delay (9.4) is at least `PT1S` and refuses `timeZone` as well as `catchUp`. A start that is skipped (paused job) waits another delay. While a run is going, the schedule looks again every 5 seconds (or the delay, if shorter). Its runs have no `scheduledFor`.
- `JOB_ALERT` (9.5) also has `alert_open`, true from an alert until the next `SUCCEEDED` run. `RECOVERED` goes to channels that list it, and, when the job sets `alertAfter` or `quietFor`, to every channel that gets failure messages, so the defaults send what they sent before. Dry runs, replays and cancelled runs neither count towards `alertAfter` nor break a streak; a replay's failure is sent as without thresholds. A failure status that no channel takes neither sends nor starts the quiet time.
- The webhook notifier no longer listens for run ends itself: the notification service decides once per run (alert, hold back, recover) and sends email and webhooks from that decision.

**Goal:** common jobs need no pipeline and no Java, an orchestrator such as Airflow can start and follow runs safely, and alerts stay useful when a job keeps failing.

| ID | Task | Size |
|---|---|---|
| 9.1 | **HTTP call jobs.** A job that makes one request instead of a pipeline: `"call": {"connection": "billing_api", "method": "POST", "path": "/days/{{param.asOf}}/close", "body": {...}, "expectStatus": [200, 202]}`. It uses the connection's base URL, auth, retries, rate limit and circuit breaker, and `{{param.x}}` as in 7.1 (encoded in the path). The run records the status code and duration. An unexpected status fails the run with the status, method and path as written, never the response body. | S |
| 9.2 | **SQL statement jobs.** `"sql": {"connection": "warehouse", "statement": "CALL refresh_marts(:asOf)", "timeoutSeconds": 600}`. Run parameters are passed only as JDBC bind values (`:name`), never pasted into the SQL text. The statement runs in one transaction; the run records the rows affected. An error names the SQL state and error class, not the driver's message, which can quote values. | S |
| 9.3 | **Orchestrator-friendly API.** Three parts: <br>**Idempotent starts.** `POST /api/v1/jobs/{jobName}/runs` takes an `Idempotency-Key` header. A repeat with the same key returns the run it started (200, not 202) instead of starting another, so an orchestrator's retry after a timeout can't start a job twice. The key is stored on the run (`JOB_INSTANCE.request_key`, unique per job) and kept as long as the run. The same key with different parameters is 422.<br>**Waiting for the end.** `GET /api/v1/runs/{id}?waitFor=PT30S` answers when the run ends or the wait is over, at most 60 seconds, as an async request so it holds no servlet thread; it rechecks the database each second, so it works whichever node runs the job.<br>**Run outputs.** A Java task calls `run.output("rowCount", n)`; a pipeline run outputs its record counts. Outputs are a small JSON object on the run (`JOB_INSTANCE.outputs`: at most 50 keys, 4 KB, scalar values), shown by `GET /api/v1/runs/{id}`. They are for results such as counts and dates, not record data. Chains can pass them on as `{{upstream.rowCount}}`.<br>The docs show an Airflow DAG that starts a job with the HTTP operator and waits for it with the HTTP sensor. | M |
| 9.4 | **Fixed-delay schedules.** `"schedule": {"fixedDelay": "PT10M"}`, instead of `cron`: the next run starts that long after the previous run of the job ended, whatever started it, so runs never overlap. The first run starts that long after startup. Across nodes it goes through the usual job claim. `catchUp` doesn't apply and is refused with `fixedDelay`. | S |
| 9.5 | **Alert thresholds and quiet time.** `notification.alertAfter` (default 1): send a failure alert only after that many runs in a row ended `FAILED` or `PARTIAL`. `notification.quietFor` (ISO duration, default none): after an alert, send no other alert for the job for that long. A `SUCCEEDED` run after an alert sends one `RECOVERED` event. Applies to email and webhooks. The defaults keep today's behaviour. The time of the last alert is kept per job in `JOB_ALERT(job_name, last_sent_at)`, so every node agrees. | S |

**Done when:**
- A job defined only by `"call"` with a POST to the mock API runs and records the status code; a 500 fails it without quoting the response.
- A `"sql"` job calls a procedure with `:asOf` bound from a run parameter, and the run shows the rows affected.
- Two starts with the same `Idempotency-Key` return the same run id; `GET /api/v1/runs/{id}?waitFor=PT30S` returns as soon as the run ends.
- A job with `"fixedDelay": "PT1M"` whose runs take two minutes starts each run one minute after the last one ended.
- With `alertAfter: 3` and `quietFor: PT6H`, the first two failures send nothing, the third sends an alert, the fourth sends nothing, and the next success sends `RECOVERED`.

---

## 4. Testing strategy

| Level | Tools | What it covers |
|---|---|---|
| Unit | JUnit 5, AssertJ, a fake clock or sleeper | Retry and backoff, merging definitions, transforms, watermark policy, working out job status |
| Connector | WireMock | REST paging, auth, mapping errors (429 with Retry-After, 4xx, 5xx) |
| Database | Testcontainers Postgres | Upserts, savepoint fallback, tracker queries, Flyway migrations |
| End to end | `@SpringBootTest` + WireMock + Testcontainers | The example job: full load → incremental load → partial failure → dry run → resume |

Every pipeline test uses `InMemoryTracker` unless it is testing the tracker itself. No test may call `Thread.sleep`.

---

## 5. Summary of schema changes

The schema is one Flyway migration, `V1__schema.sql`, written as for a new project (the phases' migrations V1 to V5 were folded into it). What each phase added:

```
JOB_INSTANCE         + trigger_source, environment, records_read, records_loaded,
                       records_failed, pages, error_class                           (Phase 1)
                     + dry_run, new_watermark, resumed_from_id                      (Phase 3)
                     + definition_hash, replay_of_id, node_id, heartbeat_at,
                       cancel_requested                                             (Phase 5)
                     job_id replaced by job_name                                    (definitions in JSON)
JOB_TASK_INSTANCE    + attempts, records_*, pages, error_class                      (Phase 1)
                     + checkpoint                                                   (Phase 3)
                     job_id dropped                                                 (definitions in JSON)
JOB_WRITE_LOG        new                                                            (Phase 3)
JOB_DEFINITION       new                                                            (Phase 5)
SHEDLOCK             new                                                            (Phase 5)
JOB_LOCK             new: the one-run-per-job claim, by job_name                    (definitions in JSON)
JOB, JOB_GROUP       dropped: jobs are defined in JSON files only                   (definitions in JSON)
```

All times are `TIMESTAMP WITH TIME ZONE` (UTC instants), except in `SHEDLOCK`.

The schema stays greenfield: no migration scripts are added. Every schema change, in Phases 6 and 7 and later, is made in `V1__schema.sql` itself, written as if it had always been there. Flyway refuses to start when an applied migration has changed (its checksum no longer matches), so after each change existing databases are recreated: `docker compose down -v` and then `docker compose up -d` locally.

Planned for Phases 6 and 7:

```
JOB_INSTANCE         + scheduled_for, triggered_by_run_id; status QUEUED           (Phase 6)
                     + parameters (JSON), started_by, group_name                    (Phase 7)
JOB_TASK_INSTANCE    + progress, progress_message                                   (Phase 7)
JOB_LOCK             + group_name                                                   (Phase 7)
JOB_GROUP_LOCK       new: one row per capped group, with its max_concurrent         (Phase 7)
JOB_RUN_LOG          new                                                            (Phase 7)
JOB_AUDIT            new                                                            (Phase 7)
JOB_PAUSE            new                                                            (Phase 7)
```

Phase 9 (Phase 8 changed no tables):

```
JOB_INSTANCE         + request_key (unique per job_name), outputs (JSON)           (Phase 9)
JOB_ALERT            new: each job's last alert time, and whether it is open        (Phase 9)
```

---

## 6. Risks and open questions

| Risk or question | Mitigation or default |
|---|---|
| The jump from Boot 2.2 to 3.x touches every entity (`javax` → `jakarta`) | Do it first in Phase 0, while there is very little code. |
| Resuming runs (3.4) is the hardest part to get right | Idempotent upserts (3.2) come first, so resuming from a cursor slightly too early is harmless. Ship 3.4 in two steps if needed: first restart from the last saved cursor by hand (an admin endpoint), then resume automatically. |
| Which source and destination kinds come first? | Default is REST → Postgres, as in the proof of concept. The README also mentions file processing, so a CSV source can move up from Phase 5. |
| Deploying on one node or several | Several nodes share the database since 5.4: heartbeats, cancel requests and ShedLock. Each node needs its own `job-system.runs.node-id`. |
| Definitions in files or in the database | Files (D4). The loader sits behind an interface, so a database-backed loader can be added later. |
| Editing `V1__schema.sql` breaks a database that already applied it | Flyway's checksum check stops startup instead of running on a wrong schema. Recreate the database after each schema change, which loses its runs, watermarks and write log. Any database whose data must be kept needs its data exported first and loaded back afterwards, or a hand-written `ALTER` script applied followed by `flyway repair`. Neither is a migration script in the project. |
| Chains form a loop, or one failure sets off many jobs (6.4) | Cycles are rejected at load time. A chained start obeys the target's `onOverlap` policy and its group's `maxConcurrent`, so a chain can't run a job twice at once. |
| A queued run is lost when a node crashes (6.2) | The queue is in the database, not in memory. The sweeper hands the claim to the oldest queued run when it closes an abandoned run. |
| Run parameters or run logs hold personal data (7.1, 7.2) | Parameters are for selecting work (a region, a date), not for carrying data, and must not carry secrets. Logs keep the rule that messages name types and lengths, never values. Both are deleted with their runs by retention. |
| The run log grows too fast (7.2) | Only INFO and above, capped per run, and written in batches. Turned off with `job-system.run-log.enabled=false`. |
| Publishing leaks a secret or personal data from the history (8.8) | Scan the full history before the repository goes public, and prefer a fresh single-commit history if anything is found. Secrets in definitions are always references (`{"secret": ...}`), never values. |
| Moving the API to `/api/v1` breaks existing callers (8.5) | Done before the first public release, when the only callers are ours. |
| A SQL statement job is used to run arbitrary SQL (9.2) | The statement is fixed in the definition, which is reviewed like code; parameters are only bind values. Starting a run needs an `OPERATE` key, reloading definitions an `ADMIN` key. |
| Outputs are used to pass record data between jobs (9.3) | Size and type limits (50 scalar keys, 4 KB), and the docs say outputs are for results such as counts and dates. |

---

## 7. Order and rough size

| Phase | Depends on | Rough size |
|---|---|---|
| 0 Foundation | none | ~1.5 weeks |
| 1 Reliability | 0 | ~1 week |
| 2 Config-driven pipelines | 1 | ~2.5 weeks |
| 3 Data correctness | 2 | ~2 weeks |
| 4 Operations | 1 (4.1–4.3, 4.6 can start right after Phase 1); 2 (4.4, 4.5) | ~2 weeks |
| 6 Scheduling and run control | 5 and JSON definitions (done) | ~2 weeks |
| 7 Parameters, visibility and access | 6 (7.1 needs chains from 6.4 for passing values; 7.3 needs `onOverlap` from 6.2) | ~3 weeks |
| 8 Ready for open source | 7 | ~2.5 weeks |
| 9 Small features | 8 (its API lands under `/api/v1`, and its docs in the new layout) | ~2.5 weeks |

Phases 3 and 4 can run in parallel once Phase 2 is finished.
