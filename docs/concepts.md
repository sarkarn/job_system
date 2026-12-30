# Concepts

The ideas you need to use Kheya well. For a hands-on start, see [Getting started](getting-started.md); for every field and setting, see the [Reference](reference.md).

- [Jobs, runs and tasks](#jobs-runs-and-tasks)
- [Kinds of job](#kinds-of-job)
- [Definitions](#definitions)
- [Pipeline jobs](#pipeline-jobs)
- [Incremental loads and watermarks](#incremental-loads-and-watermarks)
- [Failed records](#failed-records)
- [Dry runs, resume and replay](#dry-runs-resume-and-replay)
- [Schedules](#schedules)

## Jobs, runs and tasks

- A **job** is a piece of work with a name, defined in a JSON file: "load customers", "archive old orders".
- A **run** is one execution of a job. Kheya records every run in its database: when and how it started, who started it, its status, record counts, progress, log lines and any failed records.
- A **task** is one unit of work inside a run. A pipeline job's run has one task; a Java job's run has the tasks its code creates, and they run in parallel.

A run is started through the API (`POST /api/v1/jobs/{jobName}/runs`), by the job's schedule, or by another job when it ends (a [chain](advanced.md#run-control)). Starting answers `202 Accepted` at once, with the run's id; the run goes on in the background.

A run ends in one of four statuses:

| Status | Meaning |
|---|---|
| `SUCCEEDED` | Every task finished, and no record failed |
| `PARTIAL` | Every task finished, but some records failed. They are listed by `GET /api/v1/runs/{id}/failures` |
| `FAILED` | A task failed after its retries. A pipeline run can be [resumed](#dry-runs-resume-and-replay) |
| `CANCELLED` | Someone cancelled it, it ran longer than its time limit, or the application stopped |

While it goes on, a run is `RUNNING`, or `QUEUED` if it is [waiting for its turn](advanced.md#run-control).

**A job runs once at a time**, across every copy of Kheya that shares the database. A second start while it runs answers 409 (or waits in line, if the job queues). This keeps two runs from writing the same data at once.

## Kinds of job

| Your job... | Kind | What you write |
|---|---|---|
| Copies records from a REST API, a Postgres table or CSV and Excel files into a Postgres table or a REST API | **Pipeline job** | A JSON file, plus connections in `connections.json` |
| Does the above but needs a rule the mapping can't express (a lookup, a calculated field, skipping records) | **Pipeline job with a hook** | The JSON file plus a small `RecordHook` bean |
| Uses a supported system, but must read, transform or write differently | **Pipeline job with a handler** | The JSON file plus a `GenericHandler` bean |
| Reads from or writes to a kind of system with no connector yet | **Pipeline job with a custom connector** | A connector bean, then JSON files as usual |
| Makes one HTTP request (close a day, trigger an export) | **HTTP call job** | A JSON file with `call`: no code |
| Runs one SQL statement (call a procedure, refresh marts) | **SQL job** | A JSON file with `sql`: no code |
| Does something else that isn't a copy (housekeeping, a report, several steps) | **Java job** | A `TaskFactory` bean plus a short JSON file that names it |

Choose a pipeline job wherever you can: you get paging, retries, rate limiting, incremental loads, record-level failures, resume, replay and dry runs without writing code. Hooks, handlers and connectors are in [Advanced](advanced.md#custom-logic); HTTP call and SQL jobs in [Advanced](advanced.md#http-call-and-sql-jobs).

## Definitions

Kheya reads its definitions from the folder in `KHEYA_DEFINITIONS` (`kheya.definitions.location`), either `file:/some/folder/` or `classpath:...` inside the jar.

```
definitions/
├── connections.json          named connections: databases, APIs, folders            (when jobs move data)
├── jobs/
│   ├── customers.json        one job per file ...
│   └── finance_jobs.json     ... or several: {"jobs": [ {...}, {...} ]}
├── templates.json            shared settings, merged under jobs                      (optional)
├── job_types.json            a default template per kind of source and destination   (optional)
├── groups.json               job groups                                              (optional)
└── environments/
    └── prod.json             overrides for the "prod" environment                    (optional)
```

### Connections

A connection says where data lives and how to reach it: a type (`rest_api`, `postgres`, `file`), its address and its credentials. It is defined once, in `connections.json`, and used by name (`connectionRef`) in any number of jobs. A connection is a reusable template for a source or destination: change its URL once, and every job that uses it follows.

Connections never hold credentials themselves:
- `${NAME}` is filled in from an environment variable or Spring property when the definitions load. Use it for values that differ by deployment, such as URLs.
- `{"secret": "name"}` is read when a run starts, from the environment variable `SECRET_<NAME>` (or the property `secret.<name>`). The API shows the reference, never the value.

### Shared settings and environments

When several jobs share settings, put them in `templates.json` once:

```json
{"api_to_db_defaults": {"performance": {"pageSize": 500, "maxAttempts": 4, "rateLimitPerMinute": 600}}}
```

A job uses templates with `"templates": ["api_to_db_defaults"]`. To give every job of one kind a template, add a job type to `job_types.json`; a job gets the type whose source and destination connection types match its own:

```json
{"REST_API_TO_POSTGRES": {"source": "rest_api", "destination": "postgres", "defaultTemplate": "api_to_db_defaults"}}
```

To make a setting differ between environments, put an override in `environments/<env>.json`, where `<env>` is `KHEYA_ENVIRONMENT`:

```json
{
  "connections": {"customers_api": {"config": {"baseUrl": "https://customers-dev.example.com"}}},
  "jobs": {"customers": {"performance": {"pageSize": 100}, "enabled": false}}
}
```

A job's settings are merged in this order, later wins:
1. Its templates: its own `templates` list, or else its job type's `defaultTemplate`.
2. Its job file.
3. The environment's overrides.

`GET /api/v1/jobs/{jobName}` shows the result, with credentials masked.

### Checked when loaded

Every definition is checked when Kheya starts: bad JSON, a key that appears twice, an unknown field, an unknown connection, template, group or bean. If anything is wrong, Kheya doesn't start, and lists every problem with its file, job and field. `POST /api/v1/definitions/reload` reads them again without a restart, all or nothing: with any problem it answers 422 and nothing changes.

Each run records the exact definition it used; `GET /api/v1/runs/{id}/definition` shows it.

## Pipeline jobs

A pipeline job works one page at a time:

1. **Extract** a page of records from the source (a REST call, a SQL query, rows of a file).
2. **Transform** each record: the `mapping` picks and converts fields, `required` rejects records with missing values, and an optional hook applies your own rules.
3. **Load** the transformed rows into the destination, in batches.
4. **Save the run's progress** (the page it reached), so a failed run can resume there.

Each page read and each batch write is retried with backoff when it fails for a reason that may pass (a timeout, HTTP 429 or 5xx). A rate limit (`performance.rateLimitPerMinute`) keeps the job under a source's limits, and a [circuit breaker](advanced.md#circuit-breakers) stops hammering a source that keeps failing.

Errors about a record name the field and the kind of value, never the value itself (`cannot convert text (9 chars) to int`). Messages end up in logs, the database and emails, and the data may be personal.

## Incremental loads and watermarks

An incremental job reads only the records that changed since its last successful run:

```json
{
  "incremental": {"field": "updated_at", "type": "timestamp", "initial": "2000-01-01T00:00:00Z"},
  "source": {"params": {"updated_since": "{{watermark}}"}}
}
```

The **watermark** is the highest value of `field` the job has loaded. Each run reads records above it, starting from `initial` the first time. A REST source puts `{{watermark}}` where its API wants it; a Postgres source filters on the column itself. `type` is `timestamp`, `number` or `string`.

The watermark moves only after a run that didn't fail and wasn't a dry run. With `"watermarkPolicy": "hold_on_failure"` (the default), a run with failed records leaves it where it was, so the next run reads those records again.

## Failed records

A record fails when it can't be transformed (a missing required field, a value that doesn't convert) or the destination refuses it. A failed record doesn't stop the run, unless you ask it to:

```json
{
  "errorHandling": {"strategy": "continue_on_error", "maxFailedRecords": 100, "watermarkPolicy": "hold_on_failure"},
  "tracking": {"writeLogScope": "batch", "logPayloads": false}
}
```

- `continue_on_error` (the default) counts bad records and carries on; the run ends `PARTIAL`. `fail_fast` stops at the first one. `maxFailedRecords` fails the run once more than that have failed.
- If the database refuses a batch because of bad data, the batch is written again row by row: good rows are kept, bad rows are counted as failed.
- Every failed record is written to the write log with its stage (`TRANSFORM` or `LOAD`), its key and the error. `GET /api/v1/runs/{id}/failures` lists them.
- `logPayloads: true` also keeps each failed record's source data, which [replay](#dry-runs-resume-and-replay) needs. Turn it on only if storing that data is acceptable.

## Dry runs, resume and replay

- **Dry run.** `{"overrides": {"dryRun": true}}` in the start request reads and transforms records but writes nothing and leaves the watermark alone. Use it to test a new or changed job.
- **Start from another watermark.** `{"overrides": {"watermark": "2026-01-01T00:00:00Z"}}` reloads from a chosen point.
- **Resume.** `POST /api/v1/runs/{id}/resume` starts a run that carries on from the last page a `FAILED` or `CANCELLED` run saved. Only a job's latest run can be resumed. Use `"mode": "upsert"`, so the page that was in progress isn't written twice.
- **Replay.** `POST /api/v1/runs/{id}/replay` processes again only the records a run failed, with the job's current mapping and destination. Fix the cause first, then replay. It needs `logPayloads: true`, and it never moves the watermark.

## Schedules

```json
{"schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London", "enabledEnvironments": ["dev", "prod"]}}
```

A job with a schedule is started by cron, in the given time zone (`UTC` by default), in the environments listed. A slot that fires while the job is still running is skipped. Instead of `cron`, `"fixedDelay": "PT10M"` starts each run ten minutes after the previous one ended. Catch-up after downtime, chains, queueing and pausing are in [Advanced](advanced.md).
