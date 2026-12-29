# Introduction
This is a Job System application which can be used for executing different kind of Jobs such as File Processing, ETL operation. 
Each Job can have one or more Task defined programaticcaly. The tasks are always executed concurrently. This is a generic job system solution. System allows to define one ore more job group. Each Job Group can have one or more jobs. Each job can have ore or more task.
The job can be triggerred from Rest API end point which in tern can be integrated with any job scheduling system. The application can be extended to implement its own schedule.

To add a job, follow [docs/JOB_ONBOARDING_GUIDE.md](docs/JOB_ONBOARDING_GUIDE.md). See [docs/ENHANCEMENT_PLAN.md](docs/ENHANCEMENT_PLAN.md) for the roadmap.

# Running locally
Requires Java 21 and Docker.

```bash
docker compose up -d                         # PostgreSQL on localhost:5434
./gradlew bootRun                            # Flyway creates the schema on first start
curl -X POST http://localhost:8080/api/jobs/TestJob/runs   # 202, Location: /api/runs/{id}
curl http://localhost:8080/api/runs/1                       # poll until status is no longer RUNNING
./gradlew test                               # uses in-memory H2; no database needed
```

Locally (`JOB_ENVIRONMENT` unset, so `local`) the API is open. Anywhere else set API keys and send one in the `X-API-Key` header; the application does not start without keys outside `local`. `/actuator/health` is always open. See [API keys and audit](#api-keys-and-audit).

The database connection can be overridden with `JOB_DB_URL`, `JOB_DB_USERNAME` and `JOB_DB_PASSWORD`.
Task retries, the task thread pool and the environment name recorded on each run are set with the `job-system.*` properties in `application.properties`.

# Defining a job
Every job is defined in a JSON file; the database holds runs, not jobs. Definitions are read from `job-system.definitions.location` (env `JOB_DEFINITIONS`, default `classpath:job-definitions/`), in the same layout as the Python function app:

```
connections.json            named connections: type, config, circuitBreaker
templates.json              reusable settings, merged under a job
job_types.json              source type + destination type -> default template
jobs/*.json                 one job per file, or {"jobs": [...]}
environments/<env>.json     overrides of "connections" and "jobs" for one environment
```

Every job has a `jobName` (letters, digits, `_` and `-`; used in the API path and stored on its runs), and may have a `description`, `enabled` (default `true`; a disabled job answers 409), a `group`, `parameters`, a `schedule` and a `notification`. A job is either a pipeline job (a `source` and a `destination`, see below) or a Java job (a `factory`).

## Java jobs
For work that is not a pipeline, implement `TaskFactory` as a Spring bean and name the bean in the job's file. Its `createTasks()` returns new `Task` objects for each run; the tasks run in parallel on a shared thread pool. A bean that no file names never runs. See `exec/TestJobFactory` and `job-definitions/jobs/test_job.json`:

```json
{
  "jobName": "TestJob",
  "description": "Sample Java job: ten tasks that each log a line",
  "enabled": true,
  "factory": "testJobFactory"
}
```

A task returns a `JobTaskResult`. Tasks that process records report how many they read, loaded and failed (`JobTaskResult.records(read, loaded, failed)`); failed records make the task and its job `PARTIAL`.

When a task throws, the class of the exception decides what happens:
- `RetryableException` (timeouts, HTTP 429/5xx): retried with backoff. Pass `retryAfter` to wait at least that long.
- `NonRetryableException` (bad config, HTTP 4xx): fails at once.
- `RecordRejectedException`: meant to be caught by the task, which counts the record as failed and carries on.
- Anything else is retried unless `job-system.task.retry-unclassified=false`.

The default retry policy comes from `job-system.task.*`; a Java job can override it with `TaskFactory.retryPolicy()`.
A task can say how far it is with `progress(fraction, message)` (saved at most once a second); `GET /api/runs/{id}` shows it. A task that needs its run's parameters overrides `createTasks(RunContext run)` and reads `run.parameters()` or `run.parameter("region")`.
To keep calls to a shared system under a limit, take a limiter from `RateLimiterRegistry.forKey(name, perMinute)` and call `acquire()` before each call.

`POST /api/jobs/{jobName}/runs` starts the job and answers **202** at once, with `Location: /api/runs/{id}`. `GET /api/runs/{id}` shows the run: status (`RUNNING`, then `SUCCEEDED`, `PARTIAL`, `FAILED` or `CANCELLED`), record counts (updated while it runs) and its tasks. Times are UTC.
Starting returns 404 for an unknown job, 409 for a disabled job or one that is already running (with the running run's id), and 503 if too many runs are waiting to start.

# Pipeline jobs
A job that copies records from a REST API, a Postgres table or files into Postgres or a REST API needs no Java: add a JSON file.

```json
{
  "customers_api": {
    "type": "rest_api",
    "description": "Customer master API",
    "config": {
      "baseUrl": "${CUSTOMERS_API_URL}",
      "auth": {"type": "api_key", "header": "x-api-key", "value": {"secret": "customers-api-key"}}
    }
  },
  "warehouse_pg": {
    "type": "postgres",
    "config": {
      "jdbcUrl": "jdbc:postgresql://localhost:5434/warehouse",
      "username": "etl",
      "password": {"secret": "warehouse-pg-password"}
    }
  }
}
```
*connections.json*

```json
{
  "jobName": "customers",
  "description": "Customers from the Customer API into public.customers",
  "enabled": true,
  "source": {
    "connectionRef": "customers_api",
    "path": "/customers",
    "recordsPath": "data",
    "pagination": {"type": "page_number", "sizeParam": "page_size", "totalPagesPath": "total_pages"}
  },
  "destination": {
    "connectionRef": "warehouse_pg",
    "table": "public.customers",
    "keyColumns": ["customer_id"]
  },
  "transform": {
    "mapping": {
      "customer_id": {"path": "id", "transform": "int"},
      "email": {"path": "email", "transform": ["strip", "lower", "none_if_empty"]},
      "city": {"path": "address.city", "default": "unknown"}
    },
    "required": ["customer_id", "email"]
  },
  "performance": {"pageSize": 500, "maxAttempts": 4, "backoffSeconds": [1, 2, 4], "rateLimitPerMinute": 600}
}
```
*jobs/customers.json*

```json
{
  "connections": {"customers_api": {"config": {"baseUrl": "https://customers-dev.example.com"}}},
  "jobs": {"customers": {"performance": {"pageSize": 100}, "enabled": false}}
}
```
*environments/dev.json*

- `destination.mode` is `upsert` (the default, on `keyColumns`) or `insert`.
- Settings are merged in this order, later wins: job type's default template (or the job's `templates`), the job file, then `environments/<job-system.environment>.json`. Environment overrides apply to Java jobs too (for example `"enabled": false`).
- `${name}` is filled from Spring properties or environment variables. `{"secret": "name"}` is read from property `secret.<name>` or env `SECRET_<NAME>` (`customers-api-key` -> `SECRET_CUSTOMERS_API_KEY`) when a run starts.
- Connectors: `rest_api` source (pagination `none`, `page_number`, `next_link`; auth `none`, `api_key`, `bearer`, `basic`, `oauth2_client_credentials`), `postgres` source (keyset paging on `keyColumn`), `file` source, `postgres` destination and `rest_api` destination (below).
- Error messages about a record name the field and the kind of value (`cannot convert text (9 chars) to int`), never the value itself.
- Transforms: `strip, lower, upper, none_if_empty, string, int, decimal, bool, json, timestamp`.
- A record missing a `required` column is counted as failed and the run ends `PARTIAL`.
- For logic that config can't express, set `transform.hook` to the name of a `RecordHook` bean (per record; return `null` to skip it), or `handler` to the name of a bean extending `GenericHandler` (override `extract`, `transform` or `load`).
- Mistakes in any definition (bad JSON, a repeated key, an unknown field, connection or `factory` bean) stop the application at startup, with a message per problem naming the file, job and field.
- `./gradlew test` runs the Postgres tests with Testcontainers when Docker is available and skips them otherwise.
- `POST /api/definitions/reload` reads every definition again and starts using them without a restart, all or nothing: if any definition is wrong it answers 422 with every problem and nothing changes. Runs in progress finish with the definition they started with; schedules are registered again. The answer lists the jobs added, removed and changed.
- Each run records the definition it used (`definition_hash`); `GET /api/runs/{id}/definition` shows it, masked as in `/api/jobs/{jobName}`. A definition is stored once however many runs use it.

## Files and REST destinations

```json
{
  "drop_folder": {"type": "file", "config": {"directory": "/data/incoming"}},
  "orders_api": {
    "type": "rest_api",
    "config": {"baseUrl": "https://orders.example.com", "auth": {"type": "bearer", "token": {"secret": "orders-token"}}}
  }
}
```
*connections.json*

```json
{
  "source": {
    "connectionRef": "drop_folder",
    "path": "customers_*.csv",
    "format": "csv",
    "delimiter": ",",
    "fileInfo": true
  },
  "destination": {
    "connectionRef": "orders_api",
    "path": "/customers/{{customer_id}}",
    "method": "PUT",
    "mode": "record"
  }
}
```

- File source: `directory` is one folder; files in sub-folders are not read. `path` is a file name or glob; matching files are read in name order. `format` is `csv` or `excel` (by default from the extension). CSV also takes `delimiter` (`,`), `header` (`true`) and `encoding` (`UTF-8`). Excel takes `sheet` (default the first; its first non-empty row names the columns), and files are read into memory, up to `maxFileSizeMb` (50). `fileInfo: true` adds `_file` and `_row` to each record.
- REST destination: `method` is `POST` (default), `PUT` or `PATCH`. `mode` is `record` (one request per row; `{{field}}` in `path` is filled from the row) or `batch` (one request per page; `wrapIn: "items"` sends `{"items": [...]}` instead of a bare array).
- A file run's progress is the file and row it reached, so a resumed run carries on there. With `incremental`, rows at or below the watermark are skipped.
- REST destination: a 4xx answer to a row (400, 404, 409, 422, ...) fails that row and the run goes on; 401, 403 and 405 fail the run; 408, 429, 5xx and network errors are retried. In batch mode a refused request fails every row of the batch. A retried request carries on at the row that failed, but a resumed run sends its last page again, so prefer an idempotent `PUT` (or an API that ignores duplicates) to `POST`. The error names the status, method and path as written (`HTTP 422 from PUT /customers/{{customer_id}}`), never the response body.

## Replaying failed records

`POST /api/runs/{id}/replay` (202) starts a run that processes again only the records the run failed, read from `JOB_WRITE_LOG`, with the job's current transform and destination. Fix the cause first (the data upstream, a mapping, the destination), then replay. The job needs `"tracking": {"logPayloads": true}`, since only then is the data of a failed record kept. A replay never moves the watermark and cannot be resumed; replay the original run again instead. It answers 409 if the run has not finished, was a dry run, or logged no failed records with their data.

## Incremental loads, failures and re-runs

```json
{
  "incremental": {"field": "updated_at", "type": "timestamp", "initial": "2000-01-01T00:00:00Z"},
  "source": {"params": {"updated_since": "{{watermark}}"}},
  "errorHandling": {"strategy": "continue_on_error", "maxFailedRecords": 100, "watermarkPolicy": "hold_on_failure"},
  "tracking": {"writeLogScope": "batch", "logPayloads": false}
}
```

- `incremental.type` is `timestamp`, `number` or `string`. A REST source puts `{{watermark}}` where its API wants it.
- `errorHandling.strategy` is `continue_on_error` or `fail_fast`; `maxFailedRecords` is optional; `watermarkPolicy` is `hold_on_failure` or `advance_past_failures`. `tracking.writeLogScope` is `none`, `batch` or `record`.
- Each run reads records whose `field` is greater than the last successful run's watermark (the highest value it loaded), or `initial` the first time. A Postgres source filters on the column itself.
- With `hold_on_failure`, a run with failed records leaves the watermark where it was, so the next run reads them again. A `FAILED` run or a dry run never moves it.
- If the database refuses a batch because of bad data, the batch is written again row by row: good rows are kept, bad rows are counted as failed.
- Every failed record is written to `JOB_WRITE_LOG` with its stage (`TRANSFORM` or `LOAD`), record key (`transform.recordKeyPath`, default `id`) and error. Source data is stored only with `logPayloads: true`.
- `POST /api/jobs/{jobName}/runs` takes an optional body: `{"overrides": {"dryRun": true}}` reads and transforms without writing anything; `{"overrides": {"watermark": "2026-01-01T00:00:00Z"}}` starts from another watermark.
- After each page the run's progress is saved. `POST /api/runs/{runId}/resume` starts a new run that carries on from where a failed run stopped. Only the job's latest run can be resumed; use `"mode": "upsert"` so the page that was in progress is not written twice.



# Operations

## API

| Request | What it does |
|---|---|
| `GET /api/jobs?group=` | Every job (or a group's): type, group, enabled, schedule, pause, the run in progress, the last run |
| `GET /api/jobs/{jobName}` | One job, with its definition after templates and environment overrides. Credentials are masked; secret references (`{secret: name}`) are shown as written |
| `GET /api/jobs/{jobName}/validate` | Reads the definitions from disk again and lists what would stop this job loading at the next restart |
| `GET /api/jobs/{jobName}/runs?limit=20` | The job's latest runs, newest first |
| `GET /api/jobs/{jobName}/stats?last=50` | Figures over the job's last finished runs: runs by status, success rate, average and 95th percentile duration, average records, when it last succeeded. Replays are left out, and dry runs too unless `includeDryRuns=true` |
| `POST /api/jobs/{jobName}/runs` | Starts a run (202); the body may hold `overrides` and `parameters` |
| `POST /api/jobs/{jobName}/pause`, `/resume` | Pauses or resumes the job's schedule; the body may hold a `reason` |
| `GET /api/scheduler`, `POST /api/scheduler/pause`, `/resume` | The same for every job |
| `GET /api/runs/{id}` | A run and its tasks, its `parameters`, who started it (`startedBy`), its `progress`, the run that started it (`triggeredByRunId`), the runs it started (`triggeredRuns`) and its schedule slot (`scheduledFor`) |
| `GET /api/runs/{id}/log?after=0&limit=500` | The run's log lines after `after`, and `next` to ask after; follow a run by asking again until `finished` |
| `GET /api/runs/{id}/failures?limit=100` | The run's failed records from `JOB_WRITE_LOG` |
| `POST /api/runs/{id}/resume` | Starts a run that carries on from a `FAILED` or `CANCELLED` run (202) |
| `POST /api/runs/{id}/replay` | Starts a run that processes the run's failed records again (202) |
| `POST /api/runs/{id}/cancel` | Asks a run to stop (202); it ends `CANCELLED`. A `QUEUED` run is cancelled at once |
| `GET /api/runs/{id}/definition` | The definition the run used |
| `POST /api/definitions/reload` | Reads the definitions again and starts using them |
| `GET /api/audit?jobName=&since=&limit=100` | Who changed what through the API, newest first |

A job runs once at a time: a second start answers 409, unless the job queues its runs (see [Run control](#run-control)). Cancelling interrupts the run's tasks: they stop at their next wait (an HTTP call, a retry delay, a rate limit) or between pages, so a pipeline run can be resumed from its last page. A database statement in progress is not interrupted.

## Schedules and notifications

```json
{
  "schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London", "enabled": true,
               "enabledEnvironments": ["dev", "prod"], "catchUp": true, "catchUpWindow": "P1D"},
  "notification": {"on": ["PARTIAL", "FAILED"], "to": ["data-owners@example.com"], "subject": "Customer load",
                   "webhooks": [{"url": "https://hooks.example.com/jobs",
                                 "on": ["FAILED", "LAUNCH_FAILED"],
                                 "headers": {"Authorization": {"secret": "hook-token"}}}]}
}
```

- `cron` is Spring cron (second minute hour day month weekday), read in `timeZone` (an IANA name; default `UTC`), so `0 0 2 * * *` in `Europe/London` follows summer time. The job runs on its schedule only in `enabledEnvironments`, and not at all with `"enabled": false` (it can still be started through the API).
- With `"catchUp": true`, a slot missed while the application was down is run once when it starts (or when the definitions are reloaded), as a `CATCH_UP` run, if the latest slot within `catchUpWindow` (an ISO-8601 duration; default `P1D`) has no run that was going at that time or started since (dry runs and replays don't count). Several missed slots give one run. A job that has never run is not caught up, so a new job starts at its next slot.
- Scheduled and catch-up runs record their slot in `scheduledFor`.
- `notification.on` defaults to `PARTIAL` and `FAILED`; `subject` defaults to the job name. `to` may be left out when there are webhooks.
- A webhook gets a JSON `POST` for each event in its `on`: `STARTED`, `SUCCEEDED`, `PARTIAL`, `FAILED`, `CANCELLED`, or `LAUNCH_FAILED` (a scheduled, catch-up or chained start that could not happen). The default is `PARTIAL`, `FAILED` and `LAUNCH_FAILED`. The body holds `event` (as named in `on`), `jobName`, `runId`, `status`, `trigger`, `environment`, start and end time, `durationMs`, record counts, `failureReason`, `triggeredByRunId`, `scheduledFor` and `runUrl`. A header value is text or a secret reference.

A schedule that fires while the job is still running is skipped with a warning (or queued, if the job queues). `JOB_SCHEDULING_ENABLED=false` turns all schedules off.
Notifications are sent by email when `SPRING_MAIL_HOST` is set (with `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`, and `JOB_MAIL_FROM` for the sender), and only logged otherwise. Failed records are attached as CSV: page, stage, record key and error, never source data. Dry runs don't notify. A notification that cannot be sent is logged and does not change the run.
Webhooks are sent in the background. A request that fails with a network error, 408, 429 or 5xx is tried again after 1s and 2s, up to `job-system.notification.webhook-attempts` (3) in all, each taking at most `webhook-timeout` (10s). `runUrl` starts with `JOB_PUBLIC_URL` (`job-system.notification.public-url`); without it, it is a path such as `/api/runs/7`. Webhook URLs are logged with their query values masked.

## Run control

```json
{"jobName": "CustomerLoad", "timeoutMinutes": 90, "onOverlap": "queue", "queueLimit": 2,
 "onSuccess": ["CustomerReport"], "onPartial": ["CustomerReport"], "onFailure": ["CustomerCleanup"]}
```

- `timeoutMinutes` cancels a run that goes on longer, in place of `job-system.runs.max-duration`.
- `onOverlap` is `skip` (the default: a start while the job runs answers 409, a schedule slot is skipped) or `queue`: the start is saved as a `QUEUED` run, up to `queueLimit` (default 1) waiting runs, and they start one by one, oldest first, as each run ends. Only plain starts queue (they may have parameters); dry runs, watermark overrides, resumes and replays answer 409. A full queue answers 409. `GET /api/jobs` and `/api/jobs/{jobName}` show `queuedRuns`.
- `onSuccess`, `onPartial` and `onFailure` start other jobs when a run ends `SUCCEEDED`, `PARTIAL` or `FAILED` (not `CANCELLED`, and not after dry runs or replays). The started runs have trigger `CHAIN` and `triggeredByRunId`. Chains to unknown jobs, and chains that loop back to a job, are refused when the definitions load. A chained job that is disabled or already running is a launch failure: logged, and sent to webhooks as `LAUNCH_FAILED`.

## Run parameters

```json
{"jobName": "RegionLoad", "factory": "regionLoad",
 "parameters": {"region": {"type": "string", "allowed": ["EU", "US"], "default": "EU", "description": "Which region"},
                "asOf":   {"type": "date", "required": true}}}
```

- Types are `string`, `int`, `decimal`, `bool`, `date` (`2026-01-31`) and `timestamp` (`2026-01-31T02:00:00Z`). A parameter is either `"required": true` or has a `default`, not both; `allowed` limits the values.
- `POST /api/jobs/{jobName}/runs` takes `{"parameters": {"region": "US", "asOf": "2026-01-31"}}`. A parameter that is missing, unknown, of the wrong type or not allowed answers 400 naming it (never echoing the value). The run stores its parameters, defaults included; resumes and replays reuse them.
- Scheduled and catch-up runs use the defaults, so a job with a required parameter cannot have a schedule.
- A chain can pass values: `"onSuccess": [{"job": "load_marts", "parameters": {"region": "{{param.region}}", "asOf": "2026-01-31"}}]`. A chain must give every parameter its target requires; both are checked when definitions load.
- Pipeline jobs use `{{param.name}}` in a REST source or destination's `path`, `params`, `headers` and `body`, and in a file source's `path`, never in SQL options such as `table`. A value in a REST `path` is encoded as one path segment, so it cannot change the endpoint. A value in a file `path` may not hold `/`, `\`, `..` or a glob character; such a run fails. Java jobs read `RunContext.parameters()`.
- Parameters are stored and shown by the API: never put secrets in them.

## Job groups

In `groups.json`:

```json
{"finance": {"description": "Finance loads", "enabled": true, "maxConcurrent": 2,
             "notification": {"on": ["FAILED"], "to": ["finance-data@example.com"]}}}
```

A job joins a group with `"group": "finance"`; `environments/<env>.json` can override groups under `"groups"`. A disabled group switches off its jobs (409 says the group is off). A group's `notification` applies to its jobs that have none of their own. `maxConcurrent` caps how many of the group's jobs run at once, across all nodes; a start over the cap follows its job's `onOverlap`: 409, or queued until a run of the group ends. `GET /api/jobs?group=finance` lists a group's jobs. A changed or removed `maxConcurrent` takes effect at the next sweep (`job-system.runs.sweep-interval`), which also starts runs that were waiting for a group place that is now free.

## Pausing

`POST /api/jobs/{jobName}/pause` (body `{"reason": "..."}`, optional) stops the job starting by itself: no schedule slot, catch-up or chain starts it, though it can still be started through the API. A chain to a paused job is a launch failure. `POST /api/scheduler/pause` does the same for every job. Pauses are kept in `JOB_PAUSE`, so every node sees them at once, and a reload keeps them. `GET /api/jobs` shows who paused a job, when and why. Resuming a job with `catchUp` runs the slot it missed while paused.

## Progress and run logs

- A run's `progress` (0 to 1) is the mean of its tasks': pipeline tasks report files read out of files found (file source), or pages out of the total when a REST source has `totalPagesPath`; Java tasks call `progress(fraction, message)`.
- Each run keeps its log lines at INFO and above in `JOB_RUN_LOG`, at most `job-system.run-log.max-lines` (5000) a run, with a last line saying how many were dropped. Only the application's own loggers are kept (`job-system.run-log.loggers`, default `com.nns.job.system`, plus the packages of your `TaskFactory`, `GenericHandler` and `RecordHook` beans): library messages can quote record values. An exception is kept as its class only. Lines are written in the background, so the last ones can arrive a moment after the run ends. `job-system.run-log.enabled=false` keeps none.

## API keys and audit

```properties
JOB_API_KEYS=...                          # each an ADMIN key, named key-1, key-2, ...
job-system.security.keys[0].name=reporting
job-system.security.keys[0].role=READ
job-system.security.keys[0].key=${REPORTING_API_KEY}
```

- Roles: `READ` (GET requests only), `OPERATE` (also start, cancel, resume, replay, pause and resume) and `ADMIN` (also reload definitions and read the audit log). A request the key's role does not allow answers 403.
- Runs record who started them (`startedBy`): the key's name, `anonymous` where the API is open, `scheduler`, or `run <id>` for a chained run.
- Every request that changes something (any method but GET and HEAD), refusals included, is recorded in `JOB_AUDIT`: when, the key's name, the action (`POST /api/jobs/{jobName}/runs`), the job, the run, the HTTP status, and what changed or why it was refused. `GET /api/audit` shows it. Requests without a valid key are counted in the `job.api.unauthorized` metric instead. Keys themselves are never logged or stored.

## Housekeeping

- Every sweep also gives free places in capped groups to the oldest runs queued for them.
- Runs share a bounded pool: `job-system.runs.max-concurrent` (4) run at once and `job-system.runs.queue-capacity` (100) can wait. A waiting run already shows as `RUNNING` (its job is claimed in `JOB_LOCK`) and can be cancelled.
- Every `job-system.runs.sweep-interval` (1m), and at startup, runs left `RUNNING` by a stopped or crashed application are marked `FAILED` (they can then be resumed), and runs going longer than their job's `timeoutMinutes`, or `job-system.runs.max-duration` (6h), are cancelled; the time counts from the start request, so time spent waiting in the pool counts. Queued runs whose turn has come but that no node started are started. Stopping the application cancels the runs in progress; they record `CANCELLED` and can be resumed.
- At 03:30 UTC (`job-system.retention.cron`; `-` turns it off), finished runs older than `job-system.retention.keep` (90d) are deleted with their tasks, write log and run log, and audit entries older than `job-system.retention.audit-keep` (365d). Each job's latest run, latest non-dry run and latest run that set a watermark are always kept.

## Several nodes

Several copies of the application can share one database.
- Give each node its own `job-system.runs.node-id` (env `JOB_NODE_ID`); by default it is the host name and server port. Each run records the node that runs it.
- Every `job-system.runs.heartbeat-interval` (10s) a node stamps its runs. A `RUNNING` run whose node has not stamped it for `job-system.runs.heartbeat-timeout` (2m, at least three intervals) is taken as abandoned and marked `FAILED`. Times are the database's, so the nodes' clocks need not agree.
- Any node can cancel any run: a run on another node gets the request with that node's next heartbeat.
- Each schedule slot is fired by one node, and the sweep and the clean-up run on one node at a time (ShedLock, table `SHEDLOCK`). A job still runs once at a time across all nodes.

## Circuit breakers

Each source connection has a circuit breaker, shared by every job that reads from it. When at least half (`failureRateThreshold`, 50) of its recent page reads (`slidingWindowSize`, 20; once `minimumCalls`, 10, have been made) failed with a transient error (network, timeout, 429, 5xx), the breaker opens: reads from that connection fail at once, without calling it, for `waitInOpenState` (60s), then one trial read decides whether it closes again. A failing read is retried as usual, so a run waits for the breaker or fails once its attempts are used up. Errors in the data do not count, and replays do not use the breaker.

Defaults are `job-system.circuit-breaker.*` (`enabled`, `failure-rate-threshold`, `minimum-calls`, `sliding-window-size`, `wait-in-open-state`); a connection can set its own in connections.json:

```json
{
  "customers_api": {
    "type": "rest_api",
    "circuitBreaker": {"failureRateThreshold": 80, "minimumCalls": 5, "slidingWindowSize": 10, "waitSeconds": 120},
    "config": {"baseUrl": "https://customers.example.com"}
  }
}
```

`"circuitBreaker": {"enabled": false}` turns it off for that connection.

## Monitoring

- `/actuator/health`, `/actuator/info`, `/actuator/metrics`. Metrics: `job.runs` (job, status, trigger), `job.run.duration`, `job.records` (job, outcome), `job.retries`, `job.runs.active`, `job.api.unauthorized`.
- Every log line written for a run shows `[jobName:runId]`.

# License
This project is open source under the Licence MIT.

Copyright (c) 2022
This software is developbed by Narendra Sarkar

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.
THIS SOFTWARE IS PROVIDED BY Narendra Sarkar “AS IS” AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL [Name of Organisation] BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
