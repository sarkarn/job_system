# Reference

Every definition field, connector option, setting, endpoint and metric, and the common error messages. For explanations, see [Concepts](concepts.md) and [Advanced](advanced.md).

- [Definition files](#definition-files)
- [Job fields](#job-fields)
- [Connections](#connections)
- [Sources](#sources)
- [Destinations](#destinations)
- [Transforms](#transforms)
- [Groups](#groups)
- [Settings](#settings)
- [API](#api)
- [Metrics](#metrics)
- [Troubleshooting](#troubleshooting)

## Definition files

| File | Holds | Required |
|---|---|---|
| `jobs/*.json` | One job per file, or several as `{"jobs": [...]}` | yes |
| `connections.json` | name → connection (`type`, `description`, `config`, `circuitBreaker`) | when a job reads or writes data |
| `templates.json` | name → a partial job, merged under the jobs that use it | no |
| `job_types.json` | name → `source` type, `destination` type, `defaultTemplate`, `description` | no |
| `groups.json` | name → group (`description`, `enabled`, `maxConcurrent`, `notification`) | no |
| `environments/<env>.json` | `{"connections": {...}, "groups": {...}, "jobs": {...}}`: overrides for one environment | no |

In any string, `${NAME}` is filled from an environment variable or Spring property when the definitions load (`${NAME:default}` gives a default). `{"secret": "name"}` is read when a run starts, from `SECRET_<NAME>` (upper case, non-alphanumerics as `_`) or the property `secret.<name>`. Duplicate keys in a file are an error.

## Job fields

| Field | Required | Default | Notes |
|---|---|---|---|
| `jobName` | yes | | `[A-Za-z0-9_-]{1,100}`, unique |
| `description` | | | |
| `enabled` | | `true` | |
| `jobType` | | from connection types | A key in `job_types.json` |
| `templates` | | job type's default template | A list of keys in `templates.json` |
| `source.connectionRef` + options | yes | | See [Sources](#sources) / [Destinations](#destinations) |
| `destination.connectionRef` + options | yes | | See [Sources](#sources) / [Destinations](#destinations) |
| `transform.mapping` | | pass-through | |
| `transform.required` | | `[]` | |
| `transform.hook` | | | `RecordHook` bean name |
| `transform.recordKeyPath` | | `id` | |
| `handler` | | | `GenericHandler` bean name |
| `incremental.field` / `type` / `initial` | | | `type`: `timestamp` (default), `number` or `string` |
| `performance.pageSize` | | 500 | |
| `performance.loadBatchSize` | | `pageSize` | |
| `performance.maxPages` | | 1000 | Safety net |
| `performance.maxAttempts` | | 4 | Per page read or batch write |
| `performance.backoffSeconds` | | `[1, 2, 4, 8, 16]` | The last value repeats |
| `performance.jitter` | | 0.25 | 0 to 1 |
| `performance.maxDelaySeconds` | | 300 | |
| `performance.rateLimitPerMinute` | | none | |
| `errorHandling.strategy` | | `continue_on_error` | or `fail_fast` |
| `errorHandling.maxFailedRecords` | | none | |
| `errorHandling.watermarkPolicy` | | `hold_on_failure` | or `advance_past_failures` |
| `tracking.writeLogScope` | | `batch` | `none`, `batch` or `record` |
| `tracking.logPayloads` | | `false` | Needed for replay |
| `schedule` | | | `cron`, `timeZone` (`UTC`), `enabled`, `enabledEnvironments`, `catchUp` (`false`), `catchUpWindow` (`P1D`); or `fixedDelay` (ISO-8601, at least `PT1S`) instead of `cron`, without `timeZone` and `catchUp` |
| `notification` | | group's | `on`, `to`, `subject`, `webhooks` (`url`, `on`, `headers`), `alertAfter` (1), `quietFor` (none). Events: run statuses, `STARTED` and `LAUNCH_FAILED` (webhooks only), `RECOVERED` |
| `group` | | | A key in `groups.json` |
| `parameters` | | | name → `type`, `required` or `default`, `allowed`, `description` |
| `timeoutMinutes` | | `kheya.runs.max-duration` | At least 1 |
| `onOverlap` | | `skip` | or `queue` |
| `queueLimit` | | 1 | Only with `"onOverlap": "queue"` |
| `onSuccess` / `onPartial` / `onFailure` | | `[]` | Job names to start after the run |

A Java job's file takes `jobName`, `description`, `enabled`, `factory` (required), `schedule`, `notification`, `timeoutMinutes`, `onOverlap`, `queueLimit`, `onSuccess`, `onPartial`, `onFailure`, `group` and `parameters`. HTTP call and SQL jobs take the same fields, with `call` or `sql` in place of `factory`, and `performance`:

| Field | Required | Default | Notes |
|---|---|---|---|
| `call.connection` | yes | | A `rest_api` connection |
| `call.method` | | `GET` | `GET`, `POST`, `PUT`, `PATCH` or `DELETE` |
| `call.path` | | `/` | Under the connection's `baseUrl`; `{{param.x}}` is encoded as one segment |
| `call.params`, `call.headers`, `call.body` | | | Query parameters, headers (text), JSON body; may use `{{param.x}}` |
| `call.expectStatus` | | any 2xx | A list of statuses |
| `sql.connection` | yes | | A `postgres` connection |
| `sql.statement` | yes | | One statement; `:name` binds a run parameter. No `{{...}}` and no `?` |
| `sql.timeoutSeconds` | | 300 | |
| `performance.maxAttempts`, `backoffSeconds`, `jitter`, `maxDelaySeconds`, `rateLimitPerMinute` | | as for pipelines | Retries of the request or statement; the paging fields are refused |

## Connections

| `type` | Source | Destination | `config` |
|---|---|---|---|
| `rest_api` | yes | yes | `baseUrl` (required), `timeoutSeconds` (30), `headers`, `auth` |
| `postgres` | yes | yes | `jdbcUrl` (required, `jdbc:postgresql:...`), `username`, `password`, `maxPoolSize` |
| `file` | yes | no | `directory` (required): one folder; sub-folders are not read |

REST `auth.type`: `none`, `api_key` (`header`, default `X-API-Key`, and `value`), `bearer` (`token`), `basic` (`username`, `password`) or `oauth2_client_credentials` (`tokenUrl`, `clientId`, `clientSecret`, `scope`). Put every credential in as `{"secret": ...}`.

A connection may set `circuitBreaker`: `enabled`, `failureRateThreshold`, `minimumCalls`, `slidingWindowSize`, `waitSeconds`; see [Circuit breakers](advanced.md#circuit-breakers).

## Sources

**`rest_api`**

| Option | Default | Notes |
|---|---|---|
| `path` | required | May hold `{{param.x}}` |
| `method` | `GET` | or `POST` |
| `params`, `headers` | | Query parameters and extra headers; may hold `{{watermark}}` and `{{param.x}}` |
| `body` | | `POST` only, sent as JSON |
| `recordsPath` | the whole body | Where the list of records is in the answer, such as `data` |
| `pagination.type` | `none` | `page_number` or `next_link` |
| `pagination.pageParam` | `page` | `page_number` |
| `pagination.sizeParam` | | `page_number`: query parameter for the page size |
| `pagination.startPage` | 1 | `page_number` |
| `pagination.totalPagesPath` | | `page_number`: where the page count is; otherwise stops at an empty or short page. Also gives the run's progress |
| `pagination.nextLinkPath` | | `next_link`: where the next page's URL is. It must be on the connection's host |

**`postgres`**: `table` (required), `keyColumn` (required: unique and sortable; pages carry on after the last key read), `columns` (default all). An incremental job's `field` must be a column.

**`file`**: `path` (required: a file name or glob in the connection's folder, read in name order), `format` (`csv` or `excel`, by default from the extension), `delimiter` (`,`), `header` (`true`), `encoding` (`UTF-8`), `sheet` (Excel; default the first), `maxFileSizeMb` (Excel; 50), `fileInfo` (`true` adds `_file` and `_row`).

## Destinations

**`postgres`**: `table` (required), `mode` (`upsert`, the default, or `insert`), `keyColumns` (required for upsert; needs a unique constraint).

**`rest_api`**: `path` (required; `{{field}}` takes the row's value in record mode), `method` (`POST`, the default, `PUT` or `PATCH`), `mode` (`record`, the default, one request per row, or `batch`, one JSON array per batch), `wrapIn` (batch: send `{"items": [...]}`), `headers`. How answers are handled is in [Files and REST destinations](advanced.md#files-and-rest-destinations).

## Transforms

In `transform.mapping`, each key is a destination column; each value is a source path (`"address.city"`) or `{"path": ..., "transform": ..., "default": ...}`. `transform` is one name or a list, applied in order:

`strip`, `lower`, `upper`, `none_if_empty`, `string`, `int`, `decimal`, `bool`, `json`, `timestamp`.

`transform.required` lists columns that may not end up empty; `transform.recordKeyPath` (default `id`) names the source field that identifies a record in errors; `transform.hook` names a `RecordHook` bean.

## Groups

`groups.json`: name → `description`, `enabled` (`true`), `maxConcurrent` (none; at least 1), `notification` (used by the group's jobs that have none). A job joins with `"group": "name"`. See [Job groups](advanced.md#job-groups).

## Settings

Set as environment variables (where listed) or as `kheya.*` properties: in an `application.properties` next to the jar, as `-Dkheya....` options, or as environment variables in Spring's form (dots become `_` and dashes are dropped: `kheya.runs.max-concurrent` is `KHEYA_RUNS_MAXCONCURRENT`). Durations are written like `90s`, `10m`, `6h`, `90d`.

| Setting | Environment variable | Default | What it does |
|---|---|---|---|
| `spring.datasource.url` / `.username` / `.password` | `KHEYA_DB_URL`, `KHEYA_DB_USERNAME`, `KHEYA_DB_PASSWORD` | `jdbc:postgresql://localhost:5434/kheya`, `kheya`, `kheya` | Kheya's own database |
| `kheya.environment` | `KHEYA_ENVIRONMENT` | `local` (the Docker image: `production`) | Recorded on runs; picks `environments/<name>.json`. Outside `local` the API needs keys |
| `kheya.definitions.location` | `KHEYA_DEFINITIONS` | `classpath:job-definitions/` (the Docker image: `file:/definitions/`) | Where the definitions are |
| `kheya.security.api-keys` | `KHEYA_API_KEYS` | none | Comma separated; each an `ADMIN` key named `key-1`, `key-2`, ... |
| `kheya.security.keys[n].name` / `.role` / `.key` | | none | Named keys with a role: `READ`, `OPERATE` or `ADMIN` |
| `kheya.scheduling.enabled` | `KHEYA_SCHEDULING_ENABLED` | `true` | `false` turns every schedule off |
| `kheya.notification.from` | `KHEYA_MAIL_FROM` | `kheya@localhost` | Sender of notification emails (mail is sent when `SPRING_MAIL_HOST` is set) |
| `kheya.notification.public-url` | `KHEYA_PUBLIC_URL` | none | Where Kheya is reached, for `runUrl` in webhooks |
| `kheya.notification.webhook-timeout` | | `10s` | Per webhook request |
| `kheya.notification.webhook-attempts` | | 3 | Per webhook request, the first included |
| `kheya.runs.max-concurrent` | | 4 | Runs in progress at once |
| `kheya.runs.queue-capacity` | | 100 | Runs that may wait for a place; past this a start answers 503 |
| `kheya.runs.max-duration` | | `6h` | A longer run is cancelled (a job's `timeoutMinutes` replaces it) |
| `kheya.runs.sweep-interval` | | `1m` | How often abandoned and overdue runs are handled, and queued runs started |
| `kheya.runs.node-id` | `KHEYA_NODE_ID` | host name and port | Must differ between nodes |
| `kheya.runs.heartbeat-interval` | | `10s` | How often a node stamps its runs |
| `kheya.runs.heartbeat-timeout` | | `2m` | A run not stamped for this long is taken as abandoned |
| `kheya.task.max-attempts` | | 3 | Java task attempts, the first included |
| `kheya.task.backoff` | | `10s,30s,60s` | Waits between attempts; the last repeats |
| `kheya.task.jitter` | | 0.25 | Random share added to each wait |
| `kheya.task.max-delay` | | `5m` | Longest wait, `Retry-After` included |
| `kheya.task.retry-unclassified` | | `true` | Whether exceptions of other classes are retried |
| `kheya.pool.core-size` / `max-size` / `queue-capacity` | | 10 / 10 / 500 | The shared task thread pool |
| `kheya.circuit-breaker.enabled` | | `true` | Circuit breakers on source connections |
| `kheya.circuit-breaker.failure-rate-threshold` | | 50 | Percentage of failed reads that opens a breaker |
| `kheya.circuit-breaker.minimum-calls` | | 10 | Reads before the rate counts |
| `kheya.circuit-breaker.sliding-window-size` | | 20 | Reads the rate is taken over |
| `kheya.circuit-breaker.wait-in-open-state` | | `60s` | How long an open breaker refuses reads |
| `kheya.retention.keep` | | `90d` | Finished runs older than this are deleted |
| `kheya.retention.audit-keep` | | `365d` | Audit entries older than this are deleted |
| `kheya.retention.cron` | | `0 30 3 * * *` | When the clean-up runs (UTC); `-` turns it off |
| `kheya.run-log.enabled` | | `true` | `false` keeps no run logs |
| `kheya.run-log.max-lines` | | 5000 | Lines kept per run |
| `kheya.run-log.loggers` | | `io.github.sarkarn.kheya` | Logger prefixes kept, besides the packages of your job beans |

## API

Every endpoint is under `/api/v1` and needs an `X-API-Key` header outside `local`. Errors are RFC 9457 problem answers (`application/problem+json`) with a `detail` that says what is wrong. `GET /api/v1/openapi` serves the OpenAPI document.

| Request | What it does |
|---|---|
| `GET /api/v1/jobs?group=` | Every job (or a group's): type, group, enabled, schedule, pause, the run in progress, the last run |
| `GET /api/v1/jobs/{jobName}` | One job, with its definition after templates and environment overrides. Credentials are masked; secret references (`{secret: name}`) are shown as written |
| `GET /api/v1/jobs/{jobName}/validate` | Reads the definitions from disk again and lists what would stop this job loading at the next restart |
| `GET /api/v1/jobs/{jobName}/runs?limit=20` | The job's latest runs, newest first |
| `GET /api/v1/jobs/{jobName}/stats?last=50` | Figures over the job's last finished runs: runs by status, success rate, average and 95th percentile duration, average records, when it last succeeded. Replays are left out, and dry runs too unless `includeDryRuns=true` |
| `POST /api/v1/jobs/{jobName}/runs` | Starts a run (202); the body may hold `overrides` and `parameters`. With an `Idempotency-Key` header, a repeat answers 200 with the run the key started |
| `POST /api/v1/jobs/{jobName}/pause`, `/resume` | Pauses or resumes the job's schedule; the body may hold a `reason` |
| `GET /api/v1/scheduler`, `POST /api/v1/scheduler/pause`, `/resume` | The same for every job |
| `GET /api/v1/runs/{id}` | A run and its tasks, its `parameters`, its `outputs`, who started it (`startedBy`), its `progress`, the run that started it (`triggeredByRunId`), the runs it started (`triggeredRuns`) and its schedule slot (`scheduledFor`) |
| `GET /api/v1/runs/{id}?waitFor=PT30S` | The same, once the run has ended or the wait (at most `PT60S`) is over |
| `GET /api/v1/runs/{id}/log?after=0&limit=500` | The run's log lines after `after`, and `next` to ask after; follow a run by asking again until `finished` |
| `GET /api/v1/runs/{id}/failures?limit=100` | The run's failed records from `JOB_WRITE_LOG` |
| `POST /api/v1/runs/{id}/resume` | Starts a run that carries on from a `FAILED` or `CANCELLED` run (202) |
| `POST /api/v1/runs/{id}/replay` | Starts a run that processes the run's failed records again (202) |
| `POST /api/v1/runs/{id}/cancel` | Asks a run to stop (202); it ends `CANCELLED`. A `QUEUED` run is cancelled at once |
| `GET /api/v1/runs/{id}/definition` | The definition the run used |
| `POST /api/v1/definitions/reload` | Reads the definitions again and starts using them |
| `GET /api/v1/audit?jobName=&since=&limit=100` | Who changed what through the API, newest first |
| `GET /api/v1/openapi` | The OpenAPI document |
| `GET /actuator/health` | Health (open to all); also `/actuator/info` and `/actuator/metrics` |

Starting a run answers **202** with `Location: /api/v1/runs/{id}` (**200** for a repeated `Idempotency-Key`, **422** for that key with other parameters); **400** for wrong parameters, options or key; **404** for an unknown job; **409** for a disabled job, a job (or group) that is busy, or a full queue; **503** when too many runs wait for a place. **401** means no valid key, **403** a key whose role doesn't allow the request.

## Metrics

At `/actuator/metrics`:

| Metric | Kind | Tags |
|---|---|---|
| `kheya.runs` | counter | `job`, `status`, `trigger` (dry runs as `<trigger>_DRY_RUN`) |
| `kheya.run.duration` | timer | `job`, `status` |
| `kheya.records` | counter | `job`, `outcome` (`read`, `loaded`, `failed`) |
| `kheya.retries` | counter | `job` |
| `kheya.runs.active` | gauge | |
| `kheya.api.unauthorized` | counter | |

Every log line written for a run shows `[jobName:runId]`.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| The application doesn't start, and the log lists definition problems | The log names the file, job and field for each problem. Common causes: bad JSON, a key that appears twice, an unknown field, an unknown `connectionRef`, or a `factory` name with no matching bean. |
| `factory: no TaskFactory bean named 'x'` | The bean's name differs from `factory`, or the class isn't a Spring bean. Check the `@Component("...")` name and that the package is scanned. |
| `no source connector for connection type 'x'` (or `destination`) | The connector bean for that type isn't deployed, or its `type()` differs from the `type` in `connections.json`. The message lists the available types. |
| `Two source connectors have type 'x'` | Two connector beans return the same `type()`. Rename one of them. |
| `handler: no GenericHandler bean named 'x'` | The bean's name differs from `handler`, or the class doesn't extend `GenericHandler`. |
| `404` when starting a job | The job isn't loaded. Check `jobName` (case matters), that the file is under `jobs/`, and which definitions location is in use. |
| `409 ... is disabled` | `"enabled": false` in the job file or in the environment's override file. |
| `409 ... its group 'x' is switched off` | The group has `"enabled": false` in `groups.json` or the environment's file. |
| `409 ... its group 'x' already runs N job(s)` | The group is at its `maxConcurrent`. Wait, raise it, or set `"onOverlap": "queue"` on the job. |
| `400 Parameter ...` | The start request's `parameters` are missing one, name an unknown one, or hold a wrong value. The message names the parameter. |
| `403 ... its role does not allow it` | The API key's role is too low: `READ` can only read, `OPERATE` can't reload definitions or read the audit log. |
| The schedule didn't run the job | The job or the whole scheduler is paused: see `paused` in `GET /api/v1/jobs/{jobName}`. |
| `{{param.x}} is not allowed here` | Parameters can't go into SQL options such as `table`, or into REST options other than `path`, `params`, `headers` and `body`. |
| `409 ... already running (run N)` | Wait for run N, or cancel it with `POST /api/v1/runs/N/cancel`. To wait in line instead, set `"onOverlap": "queue"`. |
| `409 ... its queue is full (queueLimit N)` | N runs are already waiting. Cancel one, or raise `queueLimit`. |
| A run stays `QUEUED` | It waits for the run holding the job; see `GET /api/v1/jobs/{jobName}`. If that run ended and nothing started, the sweep starts it within `kheya.runs.sweep-interval`. |
| `chains form a loop: A -> B -> A` | Chained jobs may not start themselves, directly or through other jobs. Remove one link. |
| `onSuccess: unknown job 'X'` | The chained job isn't loaded. Check its name and that its file is under `jobs/`. |
| A chained job didn't run | It was disabled or already running. The log, and webhooks with `LAUNCH_FAILED`, say which. Chains don't follow `CANCELLED` runs, dry runs or replays. |
| A run ended `CANCELLED` with "ran longer than its job's timeoutMinutes" | Raise `timeoutMinutes`, or find out why the run was slow. |
| A webhook isn't received | Look in the log for warnings about "the ... webhook of job 'X'" (the URL is shown with query values masked). Network errors, 408, 429 and 5xx are tried 3 times. |
| `503` when starting | Too many runs are waiting. Raise `kheya.runs.queue-capacity`, or try again later. |
| The run ends `PARTIAL` | Some records failed. See `GET /api/v1/runs/{id}/failures`. Fix the cause, then replay (if `logPayloads` is on) or run again. |
| The run ends `FAILED` | See `failureReason` in `GET /api/v1/runs/{id}`. After fixing the cause, `POST /api/v1/runs/{id}/resume` carries on from the last page saved. |
| Reads from a source fail at once, without calling it | The source connection has been failing. The breaker tries again after its wait time; see [Circuit breakers](advanced.md#circuit-breakers). |
| The schedule never fires | The current environment isn't in `enabledEnvironments`, the schedule has `"enabled": false`, or `KHEYA_SCHEDULING_ENABLED=false`. Remember that cron times are in UTC unless `timeZone` is set. |
| `schedule.timeZone: unknown time zone` | Use an IANA name such as `Europe/London`, not an abbreviation such as `EST`. |
| A secret isn't found when the run starts | Set `SECRET_<NAME>`: upper case, with `-` replaced by `_`. For example, `warehouse-pg-password` becomes `SECRET_WAREHOUSE_PG_PASSWORD`. |
