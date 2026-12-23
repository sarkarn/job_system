# Introduction
This is a Job System application which can be used for executing different kind of Jobs such as File Processing, ETL operation. 
Each Job can have one or more Task defined programaticcaly. The tasks are always executed concurrently. This is a generic job system solution. System allows to define one ore more job group. Each Job Group can have one or more jobs. Each job can have ore or more task.
The job can be triggerred from Rest API end point which in tern can be integrated with any job scheduling system. The application can be extended to implement its own schedule.

See [docs/ENHANCEMENT_PLAN.md](docs/ENHANCEMENT_PLAN.md) for the roadmap.

# Running locally
Requires Java 21 and Docker.

```bash
docker compose up -d                         # PostgreSQL on localhost:5434
./gradlew bootRun                            # Flyway creates the schema on first start
curl -X POST http://localhost:8080/api/jobs/TestJob/runs   # 202, Location: /api/runs/{id}
curl http://localhost:8080/api/runs/1                       # poll until status is no longer RUNNING
./gradlew test                               # uses in-memory H2; no database needed
```

Locally (`JOB_ENVIRONMENT` unset, so `local`) the API is open. Anywhere else set `JOB_API_KEYS` (comma separated) and send one in the `X-API-Key` header; the application does not start without keys outside `local`. `/actuator/health` is always open.

The database connection can be overridden with `JOB_DB_URL`, `JOB_DB_USERNAME` and `JOB_DB_PASSWORD`.
Task retries, the task thread pool and the environment name recorded on each run are set with the `job-system.*` properties in `application.properties`.

# Defining a job
Implement `JobFactory` as a Spring bean. Its `createTasks()` returns new `Task` objects for each run; the tasks run in parallel on a shared thread pool.
A JOB row is created for the job at startup if there isn't one; set `JOB.IS_ACTIVE` to `N` to switch it off.
See `exec/TestJobFactory` for an example.

A task returns a `JobTaskResult`. Tasks that process records report how many they read, loaded and failed (`JobTaskResult.records(read, loaded, failed)`); failed records make the task and its job `PARTIAL`.

When a task throws, the class of the exception decides what happens:
- `RetryableException` (timeouts, HTTP 429/5xx): retried with backoff. Pass `retryAfter` to wait at least that long.
- `NonRetryableException` (bad config, HTTP 4xx): fails at once.
- `RecordRejectedException`: meant to be caught by the task, which counts the record as failed and carries on.
- Anything else is retried unless `job-system.task.retry-unclassified=false`.

The default retry policy comes from `job-system.task.*`; a job can override it with `JobFactory.retryPolicy()`.
To keep calls to a shared system under a limit, take a limiter from `RateLimiterRegistry.forKey(name, perMinute)` and call `acquire()` before each call.

`POST /api/jobs/{jobCode}/runs` starts the job and answers **202** at once, with `Location: /api/runs/{id}`. `GET /api/runs/{id}` shows the run: status (`RUNNING`, then `SUCCEEDED`, `PARTIAL`, `FAILED` or `CANCELLED`), record counts (updated while it runs) and its tasks. Times are UTC.
Starting returns 404 for an unknown job, 409 for an inactive job or one that is already running (with the running run's id), and 503 if too many runs are waiting to start.

# Pipeline jobs in YAML
A job that copies records from a REST API (or a Postgres table) into Postgres needs no Java: add a YAML file.
Definitions are read from `job-system.definitions.location` (env `JOB_DEFINITIONS`, default `classpath:job-definitions/`):

```
connections.yml            # named connections: type and config
templates.yml              # reusable settings, merged under a job
job-types.yml              # source type + destination type -> default template
jobs/*.yml                 # one job per file
environments/<env>.yml     # overrides of `connections` and `jobs` for one environment
```

```yaml
# connections.yml
customers_api:
  type: rest_api
  config:
    baseUrl: ${CUSTOMERS_API_URL}
    auth: {type: api_key, header: x-api-key, value: {secret: customers-api-key}}
warehouse_pg:
  type: postgres
  config: {jdbcUrl: "jdbc:postgresql://localhost:5434/warehouse", username: etl, password: {secret: warehouse-pg-password}}
```

```yaml
# jobs/customers.yml
jobCode: customers
source:
  connectionRef: customers_api
  path: /customers
  recordsPath: data
  pagination: {type: page_number, sizeParam: page_size, totalPagesPath: total_pages}
destination:
  connectionRef: warehouse_pg
  table: public.customers
  keyColumns: [customer_id]          # mode: upsert (default) or insert
transform:
  mapping:
    customer_id: {path: id, transform: int}
    email: {path: email, transform: [strip, lower, none_if_empty]}
    city: {path: address.city, default: unknown}
  required: [customer_id, email]
performance: {pageSize: 500, maxAttempts: 4, backoffSeconds: [1, 2, 4], rateLimitPerMinute: 600}
```

- Settings are merged in this order, later wins: job type's default template (or the job's `templates`), the job file, then `environments/<job-system.environment>.yml`.
- `${name}` is filled from Spring properties or environment variables. `{secret: name}` is read from property `secret.<name>` or env `SECRET_<NAME>` (`customers-api-key` -> `SECRET_CUSTOMERS_API_KEY`) when a run starts.
- Connectors: `rest_api` source (pagination `none`, `page_number`, `next_link`; auth `none`, `api_key`, `bearer`, `basic`, `oauth2_client_credentials`), `postgres` source (keyset paging on `keyColumn`) and `postgres` destination.
- Transforms: `strip, lower, upper, none_if_empty, string, int, decimal, bool, json, timestamp`.
- A record missing a `required` column is counted as failed and the run ends `PARTIAL`.
- For logic that config can't express, set `transform.hook` to the name of a `RecordHook` bean (per record; return `null` to skip it), or `handler` to the name of a bean extending `GenericHandler` (override `extract`, `transform` or `load`).
- Mistakes in any definition stop the application at startup, with a message per problem naming the file, job and field.
- `./gradlew test` runs the Postgres tests with Testcontainers when Docker is available and skips them otherwise.

## Incremental loads, failures and re-runs

```yaml
incremental: {field: updated_at, type: timestamp, initial: "2000-01-01T00:00:00Z"}   # type: timestamp | number | string
source:
  params: {updated_since: "{{watermark}}"}     # REST: the watermark goes where the API wants it
errorHandling:
  strategy: continue_on_error                  # or fail_fast
  maxFailedRecords: 100                        # optional
  watermarkPolicy: hold_on_failure             # or advance_past_failures
tracking: {writeLogScope: batch, logPayloads: false}   # writeLogScope: none | batch | record
```

- Each run reads records whose `field` is greater than the last successful run's watermark (the highest value it loaded), or `initial` the first time. A Postgres source filters on the column itself.
- With `hold_on_failure`, a run with failed records leaves the watermark where it was, so the next run reads them again. A `FAILED` run or a dry run never moves it.
- If the database refuses a batch because of bad data, the batch is written again row by row: good rows are kept, bad rows are counted as failed.
- Every failed record is written to `JOB_WRITE_LOG` with its stage (`TRANSFORM` or `LOAD`), record key (`transform.recordKeyPath`, default `id`) and error. Source data is stored only with `logPayloads: true`.
- `POST /api/jobs/{code}/runs` takes an optional body: `{"overrides": {"dryRun": true}}` reads and transforms without writing anything; `{"overrides": {"watermark": "2026-01-01T00:00:00Z"}}` starts from another watermark.
- After each page the run's progress is saved. `POST /api/runs/{runId}/resume` starts a new run that carries on from where a failed run stopped. Only the job's latest run can be resumed; use `mode: upsert` so the page that was in progress is not written twice.



# Operations

## API

| Request | What it does |
|---|---|
| `GET /api/jobs` | Every job: type, enabled, schedule, the run in progress, the last run |
| `GET /api/jobs/{code}` | One job, with its definition after templates and environment overrides. Credentials are masked; secret references (`{secret: name}`) are shown as written |
| `GET /api/jobs/{code}/validate` | Reads the definitions from disk again and lists what would stop this job loading at the next restart |
| `GET /api/jobs/{code}/runs?limit=20` | The job's latest runs, newest first |
| `POST /api/jobs/{code}/runs` | Starts a run (202) |
| `GET /api/runs/{id}` | A run and its tasks |
| `GET /api/runs/{id}/failures?limit=100` | The run's failed records from `JOB_WRITE_LOG` |
| `POST /api/runs/{id}/resume` | Starts a run that carries on from a `FAILED` or `CANCELLED` run (202) |
| `POST /api/runs/{id}/cancel` | Asks a run to stop (202); it ends `CANCELLED` |

A job runs once at a time. Cancelling interrupts the run's tasks: they stop at their next wait (an HTTP call, a retry delay, a rate limit) or between pages, so a pipeline run can be resumed from its last page. A database statement in progress is not interrupted.

## Schedules and notifications

```yaml
schedule:
  cron: "0 0 2 * * *"              # Spring cron (second minute hour day month weekday), UTC
  enabledEnvironments: [dev, prod] # runs on its schedule only in these environments
notification:
  on: [PARTIAL, FAILED]            # the default
  to: [data-owners@example.com]
  subject: Customer load           # optional; the job code otherwise
```

A schedule that fires while the job is still running is skipped with a warning. `JOB_SCHEDULING_ENABLED=false` turns all schedules off.
Notifications are sent by email when `SPRING_MAIL_HOST` is set (with `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`, and `JOB_MAIL_FROM` for the sender), and only logged otherwise. Failed records are attached as CSV: page, stage, record key and error, never source data. Dry runs don't notify. A notification that cannot be sent is logged and does not change the run.

## Housekeeping

- Runs share a bounded pool: `job-system.runs.max-concurrent` (4) run at once and `job-system.runs.queue-capacity` (100) can wait. A waiting run already shows as `RUNNING` (its job is claimed) and can be cancelled.
- Every `job-system.runs.sweep-interval` (1m), and at startup, runs left `RUNNING` by a stopped or crashed application are marked `FAILED` (they can then be resumed), and runs going longer than `job-system.runs.max-duration` (6h, counted from the start request, so time spent waiting counts) are cancelled. Stopping the application cancels the runs in progress; they record `CANCELLED` and can be resumed. This assumes one application node.
- At 03:30 UTC (`job-system.retention.cron`; `-` turns it off), finished runs older than `job-system.retention.keep` (90d) are deleted with their tasks and write log. Each job's latest run, latest non-dry run and latest run that set a watermark are always kept.

## Monitoring

- `/actuator/health`, `/actuator/info`, `/actuator/metrics`. Metrics: `job.runs` (job, status, trigger), `job.run.duration`, `job.records` (job, outcome), `job.retries`, `job.runs.active`.
- Every log line written for a run shows `[jobCode:runId]`.

# License
This project is open source under the Licence MIT.

Copyright (c) 2022
This software is developbed by Narendra Sarkar

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.
THIS SOFTWARE IS PROVIDED BY Narendra Sarkar “AS IS” AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL [Name of Organisation] BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
