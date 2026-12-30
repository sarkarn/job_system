# Advanced

Everything beyond the basics: custom code in pipelines, scheduling and run control in depth, access control, and running several copies. Read [Concepts](concepts.md) first. Every field and setting is also in the [Reference](reference.md).

- [Custom logic](#custom-logic): record hooks, job-specific handlers, custom connectors
- [HTTP call and SQL jobs](#http-call-and-sql-jobs): one request or one statement, no code
- [Files and REST destinations](#files-and-rest-destinations)
- [Schedules and notifications](#schedules-and-notifications)
- [Run control](#run-control): time limits, queueing, chains
- [Run parameters](#run-parameters)
- [Run outputs](#run-outputs)
- [Calling Kheya from an orchestrator](#calling-kheya-from-an-orchestrator): idempotent starts, waiting, an Airflow DAG
- [Job groups](#job-groups)
- [Pausing](#pausing)
- [Progress and run logs](#progress-and-run-logs)
- [API keys, roles and audit](#api-keys-roles-and-audit)
- [Several nodes](#several-nodes)
- [Circuit breakers](#circuit-breakers)
- [Housekeeping](#housekeeping)

---

## Custom logic

Use code when configuration isn't enough, in the smallest form that does the job. Hooks, handlers and connectors keep every pipeline feature (paging, retries, rate limiting, the circuit breaker, record-level failures, the write log, incremental loads, resume and dry runs); a Java job gives them all up.

| Need | Option | Scope |
|---|---|---|
| Change how fields map or convert | Config (`transform.mapping`) | One job |
| Per-record rules: a lookup, a calculated field, skipping or rejecting a record | [Record hook](#record-hooks) (`transform.hook`) | One job |
| Change how this job reads a page, transforms a record or writes a batch, on a supported system | [Job-specific handler](#job-specific-handlers) (`handler`) | One job |
| Read from or write to a kind of system that has no connector | [Custom connector](#custom-connectors) (a new connection `type`) | Every job that uses that type |
| Work that isn't a copy from a source to a destination | [Java job](getting-started.md#4-write-your-first-java-job) | One job |

### Record hooks

A record hook runs on each record after the mapping. Write it as a Spring bean:

```java
@Component("customerHook")
public class CustomerHook implements RecordHook {
    @Override
    public Map<String, Object> apply(Map<String, Object> row, Map<String, Object> source) {
        if ("TEST".equals(source.get("type"))) {
            return null;                                   // skip: neither loaded nor failed
        }
        if (row.get("email") == null) {
            throw new RecordRejectedException(String.valueOf(source.get("id")), "no email");  // counted as failed
        }
        row.put("region", Regions.of((String) row.get("city")));
        return row;
    }
}
```

Then name the bean in the job file: `"transform": {"hook": "customerHook", ...}`.

Error messages about a record must name the field and the kind of value, for example "cannot convert text (9 chars) to int". Never put the value itself in a message: messages end up in logs, in the database and in notification emails.

### Job-specific handlers

Every pipeline job runs three steps for each page: **extract** the page, **transform** each record, and **load** the batch. By default the steps come from `GenericHandler`, which uses the job's connectors and mapping. A job-specific handler is a Spring bean that extends `GenericHandler` and overrides only the steps that must work differently for that job.

#### Step 1: Write the handler

This example flattens each order's line items into separate records and drops cancelled orders before they are counted:

```java
@Component("ordersHandler")
public class OrdersHandler extends GenericHandler {

    @Override
    public Page extract(PipelineContext context, Object cursor) throws Exception {
        Page page = super.extract(context, cursor);              // the standard read, through the job's connector
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> order : page.records()) {
            if ("CANCELLED".equals(order.get("status"))) {
                continue;
            }
            for (Object line : (List<?>) order.getOrDefault("lines", List.of())) {
                Map<String, Object> record = new LinkedHashMap<>((Map<String, Object>) line);
                record.put("order_id", order.get("id"));
                lines.add(record);
            }
        }
        return new Page(lines, page.nextCursor());              // keep the cursor: it drives paging and resume
    }

    // transform and load are not overridden, so the job's mapping and destination are used as usual.
}
```

#### Step 2: Name it in the job file

```json
{
  "jobName": "order_lines",
  "source": {"connectionRef": "orders_api", "path": "/orders", "recordsPath": "data"},
  "destination": {"connectionRef": "warehouse_pg", "table": "public.order_lines", "keyColumns": ["order_id", "line_no"]},
  "transform": {"mapping": {"order_id": "order_id", "line_no": "number", "sku": "sku", "qty": {"path": "quantity", "transform": "int"}}},
  "handler": "ordersHandler"
}
```

If no bean has that name, the application doesn't start, and the error names the job and the missing bean.

#### What each step must do

| Method | Called | Returns | Rules |
|---|---|---|---|
| `extract(context, cursor)` | Once per page. `cursor` is `null` for the first page, then the previous page's `nextCursor` | `Page(records, nextCursor)`; a `null` `nextCursor` ends the run | Retried on retryable errors. Runs behind the rate limit and the source connection's circuit breaker. Keep the cursor a `String` or a number, because it is saved so a failed run can resume |
| `transform(context, record)` | Once per record | The row to load, or `null` to skip the record | Throw `RecordRejectedException` to count the record as failed. The run continues |
| `load(context, rows)` | Once per batch of `loadBatchSize` rows | `LoadResult(loaded, failures)`, where `failures` maps a row's index in the batch to the reason | Retried, and a resumed run writes its last page again, so it must be safe to repeat. Not called in a dry run |

`PipelineContext` gives each step what it needs for the current run:

- `context.reader()`: the source connector's reader for this run.
- `context.writer()`: the destination connector's writer for this run. It is `null` in a dry run.
- `context.transformer()`: the job's mapping, transforms, `required` check and hook.
- `context.job()`: the job's resolved definition, after templates and environment overrides.
- `context.pageSize()`: the job's `performance.pageSize`.

#### Rules for handlers

- **Call `super` where you can.** If you override `extract` without calling `super`, you take over reading, so you must handle paging and the cursor yourself.
- **Don't keep per-run state in fields.** One handler bean serves every run of the job, and runs of other jobs that name it. Use local variables, or keep state in the destination.
- **Throw the right exception class.** `RetryableException` is retried, and `NonRetryableException` fails the run at once (see [the exception table](getting-started.md#step-1-write-the-tasks)). A run that fails can be resumed from the last page it saved.
- **Know that replay skips `extract`.** A replay reads the failed records from the write log instead of the source, then runs your `transform` and `load` on them.
- **Keep record values out of error messages.** Name the field and the kind of value only, as for [record hooks](#record-hooks).
A working example is `CrashOnce` in [DataCorrectnessEndToEndTest.java](../src/test/java/io/github/sarkarn/kheya/pipeline/DataCorrectnessEndToEndTest.java), used by `src/test/resources/e2e3-definitions/jobs/resumable.json`.

### Custom connectors

A handler can only change how a job uses the connection types the application already has: `rest_api`, `postgres` and `file`. To read from or write to a different kind of system, add a connector. A connector is a Spring bean that implements `SourceConnector` or `DestinationConnector`. The application finds every connector bean at startup, so the new type can be used in `connections.json` like a built-in one, with no other code changes.

#### Step 1: Write a source connector

This skeleton reads CSV files from an SFTP server. `SftpClient` stands for whatever client library you use.

```java
@Component
public class SftpSourceConnector implements SourceConnector<SftpSourceConnector.Options> {

    /** A job's "source" options, checked when the definitions are loaded. */
    public record Options(String path) {
        public Options {
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("path is required");
            }
        }
    }

    @Override
    public String type() {
        return "sftp";                                    // the "type" in connections.json
    }

    @Override
    public Options parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, Options.class);   // unknown or invalid fields fail at startup
    }

    @Override
    public SourceReader open(String connectionName, Map<String, Object> config, Options options,
                             Watermark watermark) throws Exception {
        // config is the connection's "config", with ${...} and {"secret": ...} already resolved
        SftpClient client = SftpClient.connect((String) config.get("host"),
                (String) config.get("username"), (String) config.get("password"));
        return new SourceReader() {
            @Override
            public Page read(Object cursor, int pageSize) throws Exception {
                try {
                    // cursor: null at first, then whatever the previous page returned as nextCursor
                    long offset = cursor == null ? 0 : ((Number) cursor).longValue();
                    List<Map<String, Object>> rows = client.readRows(options.path(), offset, pageSize);
                    return new Page(rows, rows.size() < pageSize ? null : offset + rows.size());
                } catch (SocketTimeoutException ex) {
                    throw new RetryableException("Connection '" + connectionName + "': read timed out", ex);
                }
            }

            @Override
            public void close() {
                client.close();
            }
        };
    }
}
```

The source connector must follow these rules:

- **`type()`** must be unique across all source connectors. Two beans with the same type stop the application at startup.
- **`parseOptions`** turns the job's `source` block (everything except `connectionRef`) into your options type. It runs when the definitions are loaded, so a mistake stops startup or fails a reload with a clear message. Throw `IllegalArgumentException` that names the wrong field.
- **`open`** is called once per run, and the returned reader is used by one thread only. Release connections and files in `close()`, which is always called at the end of the run.
- **Paging.** Return `nextCursor = null` on the last page. Keep the cursor a `String` or a number, because it is saved after every page so a failed run can resume where it stopped.
- **Incremental loads.** If the job has an `incremental` block, `watermark` is non-null: return only records whose `watermark.field()` is greater than `watermark.value()`. If your source can't filter on some fields, override `checkIncremental(options, field)` and throw `IllegalArgumentException`, so the job is rejected at startup rather than at run time.
- **Errors.** Throw `RetryableException` for failures that may pass (timeouts, lost connections, throttling), and `NonRetryableException` for those that won't (bad credentials, a missing file). Only retryable errors and `IOException`s count towards the connection's circuit breaker. `open` is retried too, so a server that is briefly down doesn't fail the run.

#### Step 2 (optional): Write a destination connector

```java
@Component
public class QueueDestinationConnector implements DestinationConnector<QueueDestinationConnector.Options> {

    public record Options(String topic) {
        public Options {
            if (topic == null || topic.isBlank()) {
                throw new IllegalArgumentException("topic is required");
            }
        }
    }

    @Override
    public String type() {
        return "message_queue";
    }

    @Override
    public Options parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, Options.class);
    }

    @Override
    public DestinationWriter open(String connectionName, Map<String, Object> config, Options options) throws Exception {
        QueueClient client = QueueClient.connect((String) config.get("brokers"));
        return new DestinationWriter() {
            @Override
            public LoadResult write(List<Map<String, Object>> rows) throws Exception {
                Map<Integer, String> failures = new HashMap<>();
                long loaded = 0;
                for (int i = 0; i < rows.size(); i++) {
                    try {
                        client.send(options.topic(), rows.get(i));     // keyed, so a resend replaces the message
                        loaded++;
                    } catch (MessageTooLargeException ex) {
                        failures.put(i, "message too large");       // this row's own data: fail the row only
                    }
                }
                return new LoadResult(loaded, failures);
            }

            @Override
            public void close() {
                client.close();
            }
        };
    }
}
```

The destination connector must follow these rules:

- **Fail rows, not the batch, for bad data.** A row refused because of its own data goes in `LoadResult.failures`, keyed by its index in the batch. It is counted as failed and written to the write log, and the run goes on.
- **Throw for everything else.** Any other problem (the system is down, credentials are wrong) is thrown, using the error classes above. When `write` throws, no row of the batch may be left written, or the retry must be harmless.
- **Make writes safe to repeat.** A batch that failed with a retryable error is written again, and a resumed run writes its last page again. Use upserts, keyed messages or idempotent calls.
- **Keep record values out of `failures` and exception messages.** They end up in the write log, in logs and in notification emails.

#### Step 3: Use the new type

Once the connector bean is deployed, use the new type in `connections.json`, and refer to the connection from jobs as usual:

```json
{
  "partner_sftp": {
    "type": "sftp",
    "description": "Partner drop server",
    "config": {"host": "${PARTNER_SFTP_HOST}", "username": "etl", "password": {"secret": "partner-sftp-password"}},
    "circuitBreaker": {"failureRateThreshold": 80}
  }
}
```

```json
{
  "jobName": "partner_orders",
  "source": {"connectionRef": "partner_sftp", "path": "/outbound/orders.csv"},
  "destination": {"connectionRef": "warehouse_pg", "table": "public.partner_orders", "keyColumns": ["order_id"]},
  "performance": {"pageSize": 1000, "rateLimitPerMinute": 120}
}
```

A connection whose `type` has no connector bean stops the application at startup, and the message lists the available types. Mapping, hooks, handlers, environment overrides, schedules and notifications all work with the new type.

To add `job_types.json` defaults for jobs that use the new type, add an entry such as `{"SFTP_TO_POSTGRES": {"source": "sftp", "destination": "postgres", "defaultTemplate": "..."}}`.

#### Step 4: Test the connector

- **Unit tests.** Test `parseOptions` with good and bad options, and check that each bad field gives a clear message. Test the reader's paging, including an empty source and a last page that is exactly `pageSize` long.
- **An end-to-end test.** Run a pipeline job that uses the connector against a test instance of the system: a Testcontainers container, or a fake server started by the test. Check the record counts, a resume after a failure, and, for an incremental job, that a second run reads only new records.
- **The built-in connectors as models.** Compare your connector with those in [src/main/java/io/github/sarkarn/kheya/connector/](../src/main/java/io/github/sarkarn/kheya/connector/): `file` for a simple source, `jdbc` for keyset paging and upserts, and `rest` for retries and HTTP error classes.

---

## HTTP call and SQL jobs

Some jobs are one request or one statement: close the day in a billing system, refresh a set of marts. They need no pipeline and no Java.

```json
{"jobName": "close_day",
 "parameters": {"asOf": {"type": "date", "required": true}},
 "call": {"connection": "billing_api", "method": "POST", "path": "/days/{{param.asOf}}/close",
          "body": {"asOf": "{{param.asOf}}"}, "expectStatus": [200, 202]},
 "performance": {"maxAttempts": 3, "rateLimitPerMinute": 60}}
```

- `call` makes one request to a `rest_api` connection, with its `baseUrl`, headers and authentication. `method` is `GET` (the default), `POST`, `PUT`, `PATCH` or `DELETE`; `params` adds query parameters, `headers` adds headers, `body` is sent as JSON. `{{param.x}}` works in `path`, `params`, `headers` and `body`; in the path, a value is encoded as one segment.
- `expectStatus` lists the statuses that mean success (default: any 2xx). Any other status fails the run, with the status, the method and the path as written in the file, such as `POST /days/{{param.asOf}}/close returned HTTP 409`. Neither the response body nor parameter values are quoted. Network errors, 408, 429 and 5xx are retried as `performance` says (`maxAttempts` 4 by default, so set `maxAttempts: 1` for a call that must never be sent twice), and they count against the connection's [circuit breaker](#circuit-breakers).
- The run's [outputs](#run-outputs) are `statusCode` and `durationMs`.

```json
{"jobName": "refresh_marts",
 "parameters": {"asOf": {"type": "date", "required": true}},
 "sql": {"connection": "warehouse", "statement": "CALL refresh_marts(:asOf::date)", "timeoutSeconds": 600}}
```

- `sql` runs one statement on a `postgres` connection, in one transaction, cancelled after `timeoutSeconds` (default 300). Cancelling the run cancels the statement in the database too.
- `:name` is a run parameter. It is passed to the driver as a bind value, never written into the SQL, so a value cannot change the statement. `::` casts, quoted text and comments are left alone. `{{param.x}}` and `?` are refused in the statement.
- The run's outputs are `rowsAffected` and `durationMs`.
- An error names its SQLState and error class, such as `SQLState 23505 (PSQLException)`, never the driver's message, which can quote values. Connection problems, deadlocks and serialization failures are retried as `performance` says; the transaction was rolled back, so the statement runs again whole.

Both kinds take `performance` with `maxAttempts`, `backoffSeconds`, `jitter`, `maxDelaySeconds` and `rateLimitPerMinute` (the paging fields are refused), and every other job field: schedule, notification, chains, group, parameters. They take parameters but no dry run, watermark, resume or replay. Their type in the API is `HTTP_CALL` or `SQL`.

---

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

---

## Schedules and notifications

```json
{
  "schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London", "enabled": true,
               "enabledEnvironments": ["dev", "prod"], "catchUp": true, "catchUpWindow": "P1D"},
  "notification": {"on": ["PARTIAL", "FAILED"], "to": ["data-owners@example.com"], "subject": "Customer load",
                   "webhooks": [{"url": "https://hooks.example.com/jobs",
                                 "on": ["FAILED", "LAUNCH_FAILED"],
                                 "headers": {"Authorization": {"secret": "hook-token"}}}],
                   "alertAfter": 3, "quietFor": "PT6H"}
}
```

- Instead of `cron`, `"schedule": {"fixedDelay": "PT10M", "enabledEnvironments": ["prod"]}` starts the next run ten minutes after the job's previous run ended, whatever started it, so runs never overlap. The first run starts that long after startup. With several nodes, one of them starts it, through the usual job claim. `timeZone`, `catchUp` and `catchUpWindow` don't apply and are refused. The delay is at least `PT1S`.

- `cron` is Spring cron (second minute hour day month weekday), read in `timeZone` (an IANA name; default `UTC`), so `0 0 2 * * *` in `Europe/London` follows summer time. The job runs on its schedule only in `enabledEnvironments`, and not at all with `"enabled": false` (it can still be started through the API).
- With `"catchUp": true`, a slot missed while the application was down is run once when it starts (or when the definitions are reloaded), as a `CATCH_UP` run, if the latest slot within `catchUpWindow` (an ISO-8601 duration; default `P1D`) has no run that was going at that time or started since (dry runs and replays don't count). Several missed slots give one run. A job that has never run is not caught up, so a new job starts at its next slot.
- Scheduled and catch-up runs record their slot in `scheduledFor`.
- `notification.on` defaults to `PARTIAL` and `FAILED`; `subject` defaults to the job name. `to` may be left out when there are webhooks.
- A webhook gets a JSON `POST` for each event in its `on`: `STARTED`, `SUCCEEDED`, `PARTIAL`, `FAILED`, `CANCELLED`, `LAUNCH_FAILED` (a scheduled, catch-up or chained start that could not happen) or `RECOVERED` (below). The default is `PARTIAL`, `FAILED` and `LAUNCH_FAILED`. The body holds `event` (as named in `on`), `jobName`, `runId`, `status`, `trigger`, `environment`, start and end time, `durationMs`, record counts, `failureReason`, `outputs`, `triggeredByRunId`, `scheduledFor` and `runUrl`. A header value is text or a secret reference.
- **Alert thresholds.** A job that fails now and then needn't wake anyone each time. `alertAfter` (default 1) sends the `FAILED` or `PARTIAL` message only once that many runs in a row have ended `FAILED` or `PARTIAL` (dry runs, replays and cancelled runs don't count). A status no channel takes sends nothing and doesn't start the quiet time. `quietFor` (an ISO-8601 duration, default none) sends no other failure message for that long after one. Both apply to email and webhooks; other events are sent as listed. After a failure message, the job's next `SUCCEEDED` run sends one `RECOVERED`: to channels that list `RECOVERED`, and, when the job sets `alertAfter` or `quietFor`, to every channel that gets failure messages. The time of the last alert is kept per job in `JOB_ALERT`, so every node agrees. With `alertAfter: 3` and `quietFor: PT6H`, the first two failures send nothing, the third sends `FAILED`, a fourth within six hours sends nothing, and the next success sends `RECOVERED`.

A schedule that fires while the job is still running is skipped with a warning (or queued, if the job queues). `KHEYA_SCHEDULING_ENABLED=false` turns all schedules off.
Notifications are sent by email when `SPRING_MAIL_HOST` is set (with `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`, and `KHEYA_MAIL_FROM` for the sender), and only logged otherwise. Failed records are attached as CSV: page, stage, record key and error, never source data. Dry runs don't notify. A notification that cannot be sent is logged and does not change the run.
Webhooks are sent in the background. A request that fails with a network error, 408, 429 or 5xx is tried again after 1s and 2s, up to `kheya.notification.webhook-attempts` (3) in all, each taking at most `webhook-timeout` (10s). `runUrl` starts with `KHEYA_PUBLIC_URL` (`kheya.notification.public-url`); without it, it is a path such as `/api/v1/runs/7`. Webhook URLs are logged with their query values masked.

---

## Run control

```json
{"jobName": "CustomerLoad", "timeoutMinutes": 90, "onOverlap": "queue", "queueLimit": 2,
 "onSuccess": ["CustomerReport"], "onPartial": ["CustomerReport"], "onFailure": ["CustomerCleanup"]}
```

- `timeoutMinutes` cancels a run that goes on longer, in place of `kheya.runs.max-duration`.
- `onOverlap` is `skip` (the default: a start while the job runs answers 409, a schedule slot is skipped) or `queue`: the start is saved as a `QUEUED` run, up to `queueLimit` (default 1) waiting runs, and they start one by one, oldest first, as each run ends. Only plain starts queue (they may have parameters); dry runs, watermark overrides, resumes and replays answer 409. A full queue answers 409. `GET /api/v1/jobs` and `/api/v1/jobs/{jobName}` show `queuedRuns`.
- `onSuccess`, `onPartial` and `onFailure` start other jobs when a run ends `SUCCEEDED`, `PARTIAL` or `FAILED` (not `CANCELLED`, and not after dry runs or replays). The started runs have trigger `CHAIN` and `triggeredByRunId`. Chains to unknown jobs, and chains that loop back to a job, are refused when the definitions load. A chained job that is disabled or already running is a launch failure: logged, and sent to webhooks as `LAUNCH_FAILED`.

---

## Run parameters

```json
{"jobName": "RegionLoad", "factory": "regionLoad",
 "parameters": {"region": {"type": "string", "allowed": ["EU", "US"], "default": "EU", "description": "Which region"},
                "asOf":   {"type": "date", "required": true}}}
```

- Types are `string`, `int`, `decimal`, `bool`, `date` (`2026-01-31`) and `timestamp` (`2026-01-31T02:00:00Z`). A parameter is either `"required": true` or has a `default`, not both; `allowed` limits the values.
- `POST /api/v1/jobs/{jobName}/runs` takes `{"parameters": {"region": "US", "asOf": "2026-01-31"}}`. A parameter that is missing, unknown, of the wrong type or not allowed answers 400 naming it (never echoing the value). The run stores its parameters, defaults included; resumes and replays reuse them.
- Scheduled and catch-up runs use the defaults, so a job with a required parameter cannot have a schedule.
- A chain can pass values: `"onSuccess": [{"job": "load_marts", "parameters": {"region": "{{param.region}}", "asOf": "2026-01-31"}}]`. A chain must give every parameter its target requires; both are checked when definitions load.
- Pipeline jobs use `{{param.name}}` in a REST source or destination's `path`, `params`, `headers` and `body`, and in a file source's `path`, never in SQL options such as `table`. A value in a REST `path` is encoded as one path segment, so it cannot change the endpoint. A value in a file `path` may not hold `/`, `\`, `..` or a glob character; such a run fails. Java jobs read `RunContext.parameters()`.
- Parameters are stored and shown by the API: never put secrets in them.

---

## Run outputs

A run can leave a few results behind: a row count, a date it processed up to, a status code. They are shown with the run, sent with webhooks, and passed on by chains.

```java
@Override
public JobTaskResult execute() {
    int rows = archiveOldOrders();
    output("rowCount", rows);   // in a Task; RunContext.output(...) does the same
    return new JobTaskResult();
}
```

- Outputs are a small JSON object on the run (`JOB_INSTANCE.outputs`): at most 50 keys and 4 KB, each value a string, number or boolean. Setting a key again replaces its value. A key or value that breaks the limits fails the task. Outputs are for results, never for record data.
- A pipeline run outputs `recordsRead`, `recordsLoaded`, `recordsFailed`, `pages` and, if it moved it, `watermark`. An HTTP call job outputs `statusCode` and `durationMs`, a SQL job `rowsAffected` and `durationMs`.
- `GET /api/v1/runs/{id}` shows them as `outputs` once the run has ended, also for a failed run (what was set before it failed).
- A chain passes them on with `{{upstream.key}}`, as it passes parameters with `{{param.name}}`: `"onSuccess": [{"job": "publish", "parameters": {"rows": "{{upstream.rowCount}}"}}]`. Alone, the value keeps its type; inside other text, it is written as text. An output the run did not set is passed as nothing, so the target's own checks decide (a required parameter fails the start).

---

## Calling Kheya from an orchestrator

An orchestrator such as Airflow decides *when* and *in what order*; Kheya runs the job. Three things make that safe:

- **Idempotent starts.** Send an `Idempotency-Key` header with `POST /api/v1/jobs/{jobName}/runs` (1 to 200 printable characters, such as the orchestrator's task instance id). A repeat with the same key answers **200** with the run the first request started, instead of starting another, so a retry after a timeout never starts the job twice. The same key with other parameters or a different `dryRun` is **422**. The key is stored on the run (unique per job) and kept as long as the run.
- **Waiting for the end.** `GET /api/v1/runs/{id}?waitFor=PT30S` answers as soon as the run ends, or when the wait is over, whichever comes first; at most `PT60S`. The request waits without holding a server thread, and looks at the database each second, so it works whichever node runs the job. Check `status` in the answer: it may still be `RUNNING` or `QUEUED`. At most 200 requests wait at once on each node; past that, a request answers at once.
- **Outputs.** The answer holds the run's [outputs](#run-outputs) for the next step to use.

An Airflow DAG that starts a job and waits for it, with the HTTP provider (a connection `kheya` whose host is Kheya's URL and whose extra holds `{"X-API-Key": "..."}`):

```python
from airflow import DAG
from airflow.exceptions import AirflowException
from airflow.providers.http.operators.http import HttpOperator
from airflow.providers.http.sensors.http import HttpSensor
import json, pendulum


def run_ended_well(response):
    run = response.json()
    if run["status"] in ("FAILED", "CANCELLED"):
        raise AirflowException(f"Run {run['runId']} ended {run['status']}: {run.get('failureReason')}")
    return run["status"] in ("SUCCEEDED", "PARTIAL")


with DAG("close_day", start_date=pendulum.datetime(2026, 1, 1), schedule="0 2 * * *", catchup=False) as dag:
    start = HttpOperator(
        task_id="start",
        http_conn_id="kheya",
        method="POST",
        endpoint="/api/v1/jobs/close_day/runs",
        headers={"Content-Type": "application/json",
                 # Same key on every retry of this task: a retry gets the same run.
                 "Idempotency-Key": "{{ dag.dag_id }}-{{ ds }}"},
        data=json.dumps({"parameters": {"asOf": "{{ ds }}"}}),
        response_check=lambda r: r.status_code in (200, 202),
        response_filter=lambda r: r.json()["runId"],
    )

    finished = HttpSensor(
        task_id="finished",
        http_conn_id="kheya",
        method="GET",
        endpoint="/api/v1/runs/{{ ti.xcom_pull(task_ids='start') }}",
        request_params={"waitFor": "PT30S"},
        response_check=run_ended_well,
        poke_interval=5,
        timeout=6 * 60 * 60,
        mode="reschedule",
    )

    start >> finished
```

Each poke waits up to 30 seconds inside Kheya, so the sensor sees the end within moments without polling hard. A `FAILED` or `CANCELLED` run fails the sensor at once, with the run's `failureReason`.

---

## Job groups

In `groups.json`:

```json
{"finance": {"description": "Finance loads", "enabled": true, "maxConcurrent": 2,
             "notification": {"on": ["FAILED"], "to": ["finance-data@example.com"]}}}
```

A job joins a group with `"group": "finance"`; `environments/<env>.json` can override groups under `"groups"`. A disabled group switches off its jobs (409 says the group is off). A group's `notification` applies to its jobs that have none of their own. `maxConcurrent` caps how many of the group's jobs run at once, across all nodes; a start over the cap follows its job's `onOverlap`: 409, or queued until a run of the group ends. `GET /api/v1/jobs?group=finance` lists a group's jobs. A changed or removed `maxConcurrent` takes effect at the next sweep (`kheya.runs.sweep-interval`), which also starts runs that were waiting for a group place that is now free.

---

## Pausing

`POST /api/v1/jobs/{jobName}/pause` (body `{"reason": "..."}`, optional) stops the job starting by itself: no schedule slot, catch-up or chain starts it, though it can still be started through the API. A chain to a paused job is a launch failure. `POST /api/v1/scheduler/pause` does the same for every job. Pauses are kept in `JOB_PAUSE`, so every node sees them at once, and a reload keeps them. `GET /api/v1/jobs` shows who paused a job, when and why. Resuming a job with `catchUp` runs the slot it missed while paused.

---

## Progress and run logs

- A run's `progress` (0 to 1) is the mean of its tasks': pipeline tasks report files read out of files found (file source), or pages out of the total when a REST source has `totalPagesPath`; Java tasks call `progress(fraction, message)`.
- Each run keeps its log lines at INFO and above in `JOB_RUN_LOG`, at most `kheya.run-log.max-lines` (5000) a run, with a last line saying how many were dropped. Only the application's own loggers are kept (`kheya.run-log.loggers`, default `io.github.sarkarn.kheya`, plus the packages of your `TaskFactory`, `GenericHandler` and `RecordHook` beans): library messages can quote record values. An exception is kept as its class only. Lines are written in the background, so the last ones can arrive a moment after the run ends. `kheya.run-log.enabled=false` keeps none.

---

## API keys, roles and audit

```properties
KHEYA_API_KEYS=...                          # each an ADMIN key, named key-1, key-2, ...
kheya.security.keys[0].name=reporting
kheya.security.keys[0].role=READ
kheya.security.keys[0].key=${REPORTING_API_KEY}
```

- Roles: `READ` (GET requests only), `OPERATE` (also start, cancel, resume, replay, pause and resume) and `ADMIN` (also reload definitions and read the audit log). A request the key's role does not allow answers 403.
- Runs record who started them (`startedBy`): the key's name, `anonymous` where the API is open, `scheduler`, or `run <id>` for a chained run.
- Every request that changes something (any method but GET and HEAD), refusals included, is recorded in `JOB_AUDIT`: when, the key's name, the action (`POST /api/v1/jobs/{jobName}/runs`), the job, the run, the HTTP status, and what changed or why it was refused. `GET /api/v1/audit` shows it. Requests without a valid key are counted in the `kheya.api.unauthorized` metric instead. Keys themselves are never logged or stored.

---

## Several nodes

Several copies of the application can share one database.
- Give each node its own `kheya.runs.node-id` (env `KHEYA_NODE_ID`); by default it is the host name and server port. Each run records the node that runs it.
- Every `kheya.runs.heartbeat-interval` (10s) a node stamps its runs. A `RUNNING` run whose node has not stamped it for `kheya.runs.heartbeat-timeout` (2m, at least three intervals) is taken as abandoned and marked `FAILED`. Times are the database's, so the nodes' clocks need not agree.
- Any node can cancel any run: a run on another node gets the request with that node's next heartbeat.
- Each schedule slot is fired by one node, and the sweep and the clean-up run on one node at a time (ShedLock, table `SHEDLOCK`). A job still runs once at a time across all nodes.

---

## Circuit breakers

Each source connection has a circuit breaker, shared by every job that reads from it. When at least half (`failureRateThreshold`, 50) of its recent page reads (`slidingWindowSize`, 20; once `minimumCalls`, 10, have been made) failed with a transient error (network, timeout, 429, 5xx), the breaker opens: reads from that connection fail at once, without calling it, for `waitInOpenState` (60s), then one trial read decides whether it closes again. A failing read is retried as usual, so a run waits for the breaker or fails once its attempts are used up. Errors in the data do not count, and replays do not use the breaker.

Defaults are `kheya.circuit-breaker.*` (`enabled`, `failure-rate-threshold`, `minimum-calls`, `sliding-window-size`, `wait-in-open-state`); a connection can set its own in connections.json:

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

---

## Housekeeping

- Every sweep also gives free places in capped groups to the oldest runs queued for them.
- Runs share a bounded pool: `kheya.runs.max-concurrent` (4) run at once and `kheya.runs.queue-capacity` (100) can wait. A waiting run already shows as `RUNNING` (its job is claimed in `JOB_LOCK`) and can be cancelled.
- Every `kheya.runs.sweep-interval` (1m), and at startup, runs left `RUNNING` by a stopped or crashed application are marked `FAILED` (they can then be resumed), and runs going longer than their job's `timeoutMinutes`, or `kheya.runs.max-duration` (6h), are cancelled; the time counts from the start request, so time spent waiting in the pool counts. Queued runs whose turn has come but that no node started are started. Stopping the application cancels the runs in progress; they record `CANCELLED` and can be resumed.
- At 03:30 UTC (`kheya.retention.cron`; `-` turns it off), finished runs older than `kheya.retention.keep` (90d) are deleted with their tasks, write log and run log, and audit entries older than `kheya.retention.audit-keep` (365d). Each job's latest run, latest non-dry run and latest run that set a watermark are always kept.
