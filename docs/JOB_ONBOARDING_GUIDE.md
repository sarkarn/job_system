# Onboarding a new job

This guide covers adding a job to the Job System, from choosing the kind of job to running it on a schedule. It is for developers and operators who add or own jobs. For every connector option and API endpoint, see the [README](../README.md).

## Contents

1. [How jobs are defined](#1-how-jobs-are-defined)
2. [Choose the kind of job](#2-choose-the-kind-of-job)
3. [Onboard a pipeline job](#3-onboard-a-pipeline-job)
4. [Onboard a Java job](#4-onboard-a-java-job)
5. [Job-specific handlers and custom connectors](#5-job-specific-handlers-and-custom-connectors)
6. [Test the job](#6-test-the-job)
7. [Schedule it and set up notifications](#7-schedule-it-and-set-up-notifications)
8. [Deploy the job](#8-deploy-the-job)
9. [Go-live checklist](#9-go-live-checklist)
10. [Troubleshooting](#10-troubleshooting)
11. [Reference: pipeline job fields](#11-reference-pipeline-job-fields)

---

## 1. How jobs are defined

Every job is defined in a JSON file, and nothing about a job is stored in the database. The database holds only the job's runs, so adding a job needs no SQL and no migration.

The application reads its definitions from the folder named by `job-system.definitions.location`. You set it with the `JOB_DEFINITIONS` environment variable, and it defaults to `classpath:job-definitions/`, which is [src/main/resources/job-definitions/](../src/main/resources/job-definitions/).

```
job-definitions/
├── connections.json          named connections (databases, APIs, folders) shared by jobs
├── templates.json            reusable settings, merged under a job          (optional)
├── job_types.json            source type + destination type -> default template (optional)
├── jobs/
│   ├── customers.json        one job per file ...
│   └── finance_jobs.json     ... or several jobs: {"jobs": [ {...}, {...} ]}
└── environments/
    ├── dev.json              overrides for the "dev" environment
    └── prod.json             overrides for the "prod" environment
```

Every job needs a `jobName`, which must be unique across all files. A name may use letters, digits, `_` and `-`, up to 100 characters. The name appears in the API path (`/api/jobs/{jobName}`), on every run, and in every log line the run writes (`[jobName:runId]`). Choose it carefully, because renaming a job later starts it with a new, empty run history.

The application checks every definition when it starts. If any definition is wrong, the application does not start and lists every problem with its file, job and field. Section 10 lists the common problems.

## 2. Choose the kind of job

| Your job... | Kind | What you write |
|---|---|---|
| Copies records from a REST API, a Postgres table or CSV/Excel files into a Postgres table or a REST API | **Pipeline job** | A JSON file, plus a connection in `connections.json` if one doesn't exist yet |
| Does the above but needs a rule the mapping can't express (a lookup, a calculated field, skipping certain records) | **Pipeline job with a hook** | The JSON file plus a small `RecordHook` bean |
| Uses a supported system, but must read, transform or write differently from the standard steps | **Pipeline job with a handler** | The JSON file plus a `GenericHandler` bean (section 5) |
| Reads from or writes to a kind of system with no connector yet (SFTP, SOAP, a message queue, another database) | **Pipeline job with a custom connector** | A `SourceConnector` or `DestinationConnector` bean, then JSON files as usual (section 5) |
| Does something that isn't a copy at all (housekeeping, calling a stored procedure, generating a report) | **Java job** | A `TaskFactory` bean plus a short JSON file that names it |

Choose a pipeline job wherever you can. You get paging, retries, rate limiting, incremental loads, record-level failures, resume, replay and dry runs without writing code.

---

## 3. Onboard a pipeline job

This section uses an example: load customers from a REST API into the `public.customers` table.

### Step 1: Add or reuse the connections

Open `connections.json`. If the source and destination systems are already there, reuse those connections, and skip to step 2. Otherwise, add an entry for each system. The key is the connection's name, which jobs refer to as `connectionRef`.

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
      "jdbcUrl": "jdbc:postgresql://warehouse-host:5432/warehouse",
      "username": "etl",
      "password": {"secret": "warehouse-pg-password"}
    }
  }
}
```

| `type` | Can be a source | Can be a destination | Main `config` keys |
|---|---|---|---|
| `rest_api` | yes | yes | `baseUrl`, `auth` (`none`, `api_key`, `bearer`, `basic`, `oauth2_client_credentials`) |
| `postgres` | yes | yes | `jdbcUrl`, `username`, `password`, `maxPoolSize` |
| `file` | yes | no | `directory` |

**Keep credentials out of the files.** Use either of these:

- `${NAME}` is filled in from a Spring property or an environment variable when the definitions are loaded. Use it for values that differ by deployment, such as URLs.
- `{"secret": "name"}` is read when a run starts, from property `secret.<name>` or environment variable `SECRET_<NAME>`. For example, `customers-api-key` is read from `SECRET_CUSTOMERS_API_KEY`. Use it for passwords, tokens and keys. The API shows a secret reference as written and never shows its value.

Every source connection has a circuit breaker, which is on by default. To tune it or turn it off for a connection, see "Circuit breakers" in the README.

### Step 2: Write the job file

Create `jobs/customers.json`:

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
  "performance": {"pageSize": 500, "rateLimitPerMinute": 600}
}
```

Work through the file in this order:

1. **`source`.** Name the connection, then add the options that connection type understands:
   - REST: `path`, `recordsPath`, `params`, `headers` and `pagination` (`none`, `page_number` or `next_link`).
   - Postgres: `table`, `keyColumn` (used for paging; required) and optionally `columns`.
   - File: `path` (a file name or glob), `format` (`csv` or `excel`), `delimiter`, `header`, `sheet` and `fileInfo`.
2. **`destination`.** Choose the options for the destination type:
   - Postgres: `table`, `mode` (`upsert`, the default, or `insert`) and `keyColumns` (required for upsert).
   - REST: `path`, `method` (`POST`, `PUT` or `PATCH`), `mode` (`record` or `batch`) and `wrapIn`.
3. **`transform.mapping`.** Each key is a destination column. Each value is either a source path (`"address.city"`) or an object with `path`, `transform` (one name or a list) and `default`. If you leave out the mapping, records pass through unchanged.
   - Transforms: `strip`, `lower`, `upper`, `none_if_empty`, `string`, `int`, `decimal`, `bool`, `json`, `timestamp`.
   - A column in `required` that ends up null fails that record. The run continues and ends `PARTIAL`.
   - `recordKeyPath` (default `id`) is the source field that identifies a record in errors and in the write log.
4. **`performance`.** Set `pageSize`, `loadBatchSize`, `maxAttempts`, `backoffSeconds` and `rateLimitPerMinute`. Section 11 lists the defaults.

If the destination is a Postgres table, create the table before the first run. The application doesn't create destination tables. For upserts, `keyColumns` must have a unique constraint or primary key.

### Step 3 (optional): Make it incremental

To read only records changed since the last successful run, add:

```json
{
  "incremental": {"field": "updated_at", "type": "timestamp", "initial": "2000-01-01T00:00:00Z"},
  "source": {"params": {"updated_since": "{{watermark}}"}}
}
```

- `type` is `timestamp`, `number` or `string`. `initial` is where the first run starts.
- A REST source puts `{{watermark}}` where its API expects it, in `params`, `headers` or the body. A Postgres source filters on the `field` column itself and needs no placeholder.
- The watermark moves only after a run that didn't fail and wasn't a dry run.

### Step 4 (optional): Decide how failures are handled

```json
{
  "errorHandling": {"strategy": "continue_on_error", "maxFailedRecords": 100, "watermarkPolicy": "hold_on_failure"},
  "tracking": {"writeLogScope": "batch", "logPayloads": false}
}
```

- `strategy`:
  - `continue_on_error` (the default) counts bad records and carries on.
  - `fail_fast` stops at the first bad record.
  - `maxFailedRecords` fails the run once more records than this have failed.
- `watermarkPolicy`:
  - `hold_on_failure` leaves the watermark where it was if any record failed, so the next run reads those records again.
  - `advance_past_failures` moves the watermark anyway.
- `tracking.logPayloads: true` keeps each failed record's source data in `JOB_WRITE_LOG`.
  - This is what lets you replay failed records later with `POST /api/runs/{id}/replay`.
  - Turn it on only if storing that data is acceptable for this source, for example if it holds no personal data or the data is allowed to stay in the job database.

### Step 5 (optional): Add custom logic

If configuration can't express a rule, add code in the smallest form that does the job.

**A record hook** runs on each record after the mapping. Write it as a Spring bean:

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

**A handler** replaces how this job reads pages, transforms records or writes batches. **A custom connector** adds a new kind of system that any job can use. Section 5 covers both.

Error messages about a record must name the field and the kind of value, for example "cannot convert text (9 chars) to int". Never put the value itself in a message, because messages end up in logs, in the database and in notification emails.

### Step 6 (optional): Set environment overrides

To make a setting differ between environments, put the override in `environments/<env>.json`. The application uses the file whose name matches `job-system.environment`, which is set with `JOB_ENVIRONMENT` and defaults to `local`.

```json
{
  "connections": {"customers_api": {"config": {"baseUrl": "https://customers-dev.example.com"}}},
  "jobs": {"customers": {"performance": {"pageSize": 100}, "enabled": false}}
}
```

Settings are merged in this order, with later sources winning:

1. The templates: the job's own `templates` list if it has one, otherwise its job type's `defaultTemplate`.
2. The job file.
3. The environment file.

To check what a job ends up with after merging, call `GET /api/jobs/{jobName}`.

### Shared defaults: templates and job types

If several jobs share settings, put the settings in `templates.json` once, instead of repeating them in every job file:

```json
{
  "api_to_db_defaults": {"performance": {"pageSize": 500, "maxAttempts": 4, "rateLimitPerMinute": 600}}
}
```

To give every job of one kind a template, add an entry to `job_types.json`. A job gets the type whose source and destination connection types match its own.

```json
{
  "REST_API_TO_POSTGRES": {
    "source": "rest_api", "destination": "postgres",
    "defaultTemplate": "api_to_db_defaults",
    "description": "Pull records from a paginated REST API into a Postgres table"
  }
}
```

A job can choose its templates itself with `"templates": ["api_to_db_defaults", "strict"]`, or name its type with `"jobType"`.

---

## 4. Onboard a Java job

Use a Java job for work that isn't a copy from a source to a destination.

### Step 1: Write the tasks

A task is one unit of work. A run's tasks run in parallel on a shared thread pool.

```java
public class ArchiveTask extends Task {

    private final String region;
    private final ArchiveService archive;

    public ArchiveTask(String region, ArchiveService archive) {
        super(null);                       // or a JobTaskInstancePostExecuteCallback
        this.region = region;
        this.archive = archive;
    }

    @Override
    public JobTaskResult execute() throws Exception {
        ArchiveService.Result result = archive.archiveRegion(region);   // must be safe to repeat
        return JobTaskResult.records(result.read(), result.archived(), result.failed());
    }
}
```

Write `execute()` to these rules:

- **Return a result.** `new JobTaskResult()` means "done, nothing to count". `JobTaskResult.records(read, loaded, failed)` reports record counts. Any failed records make the task and the run `PARTIAL`.
- **Make it safe to repeat.** A failed attempt is retried on the same object. Reset any state at the start of `execute()`, and prefer upserts to inserts.
- **Throw the right exception.** The exception's class decides whether the task is retried:

  | Throw | When | What happens |
  |---|---|---|
  | `RetryableException` | Timeouts, HTTP 429/5xx, a lock that can't be taken yet | Retried with backoff. Pass a `retryAfter` duration to wait at least that long |
  | `NonRetryableException` | Bad configuration, HTTP 4xx, missing input | Fails the task at once |
  | `RecordRejectedException` | One bad record | Catch it in the task, count the record as failed, and carry on |
  | Anything else | | Retried, unless `job-system.task.retry-unclassified=false` |

- **Respect cancellation.** If the thread is interrupted, the run is being cancelled. Let the `InterruptedException` propagate, or restore the interrupt flag. A cancelled task isn't retried.
- **Respect shared limits.** For calls to a shared system, inject `RateLimiterRegistry`, take a limiter with `forKey("system-name", perMinute)`, and call `acquire()` before each call.

### Step 2: Write the TaskFactory bean

```java
@Component("archiveJobFactory")
public class ArchiveJobFactory implements TaskFactory {

    private final ArchiveService archive;

    public ArchiveJobFactory(ArchiveService archive) {
        this.archive = archive;
    }

    @Override
    public List<Task> createTasks() {
        // New task objects for every run; never reuse them.
        return Stream.of("EU", "US", "APAC")
                .<Task>map(region -> new ArchiveTask(region, archive))
                .toList();
    }

    // Optional overrides:
    // preExecuteCallback()  runs once per run, before any task starts
    // retryPolicy()         replaces the job-system.task.* retry settings for this job
    // createTasks(RunContext) and checkOptions(...)  if the job supports run options such as dryRun
}
```

The bean's name is what the JSON file refers to. A Java job accepts no run options (`dryRun`, `watermark`, resume, replay) unless you override `createTasks(RunContext)` and `checkOptions`. Without those overrides, a request that sets an option gets an error.

### Step 3: Write the JSON file that names the bean

Create `jobs/archive.json`:

```json
{
  "jobName": "Archive",
  "description": "Archives closed orders older than 2 years, one task per region",
  "enabled": true,
  "factory": "archiveJobFactory"
}
```

The JSON file, not the Java code, decides the job's name, whether it is enabled, its schedule and its notifications. A `TaskFactory` bean that no file names never runs. Environment overrides apply to Java jobs too, for example `{"jobs": {"Archive": {"enabled": false}}}` in `environments/dev.json`.

For a complete small example, see [TestJobFactory.java](../src/main/java/com/nns/job/system/exec/TestJobFactory.java) and [test_job.json](../src/main/resources/job-definitions/jobs/test_job.json).

---

## 5. Job-specific handlers and custom connectors

Use this section when configuration and a record hook aren't enough, but the job still moves records from a source to a destination. Both options below keep the pipeline features (paging, retries, rate limiting, the circuit breaker, record-level failures, the write log, incremental loads, resume and dry runs). A Java job gives up all of these.

### Choose the smallest option that works

| Need | Option | Scope |
|---|---|---|
| Change how fields map or convert | Config (`transform.mapping`) | One job |
| Per-record rules: a lookup, a calculated field, skipping or rejecting a record | Record hook (`transform.hook`), section 3 step 5 | One job |
| Change how this job reads a page, transforms a record or writes a batch, on a supported system | **Job-specific handler** (`handler`) | One job |
| Read from or write to a kind of system that has no connector | **Custom connector** (a new connection `type`) | Every job that uses that type |
| Work that isn't a copy from a source to a destination | Java job, section 4 | One job |

### 5.1 Job-specific handlers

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
- **Throw the right exception class.** `RetryableException` is retried, and `NonRetryableException` fails the run at once (see section 4, step 1). A run that fails can be resumed from the last page it saved.
- **Know that replay skips `extract`.** A replay reads the failed records from the write log instead of the source, then runs your `transform` and `load` on them.
- **Keep record values out of error messages.** Name the field and the kind of value only, as in section 3, step 5.

A working example is `CrashOnce` in [DataCorrectnessEndToEndTest.java](../src/test/java/com/nns/job/system/pipeline/DataCorrectnessEndToEndTest.java), used by `src/test/resources/e2e3-definitions/jobs/resumable.json`.

### 5.2 Custom connectors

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
- **The built-in connectors as models.** Compare your connector with those in [src/main/java/com/nns/job/system/connector/](../src/main/java/com/nns/job/system/connector/): `file` for a simple source, `jdbc` for keyset paging and upserts, and `rest` for retries and HTTP error classes.

---

## 6. Test the job

### Locally

```bash
docker compose up -d          # PostgreSQL on localhost:5434
./gradlew bootRun             # loads the definitions; fails fast with every problem if one is wrong
```

The local API needs no API key. In other environments, add `-H "X-API-Key: <key>"` to every request.

1. **Check the job loaded and merged as you expect.**
   ```bash
   curl http://localhost:8080/api/jobs/customers
   ```
   The response shows the job after templates and environment overrides, with credentials masked.

2. **Do a dry run (pipeline jobs only).** A dry run reads and transforms records but writes nothing and leaves the watermark alone.
   ```bash
   curl -X POST http://localhost:8080/api/jobs/customers/runs \
        -H "Content-Type: application/json" -d '{"overrides": {"dryRun": true}}'
   ```

3. **Run it for real, and follow the run.**
   ```bash
   curl -i -X POST http://localhost:8080/api/jobs/customers/runs     # 202, Location: /api/runs/{id}
   curl http://localhost:8080/api/runs/{id}                           # repeat until no longer RUNNING
   curl http://localhost:8080/api/runs/{id}/failures                  # if the run ended PARTIAL
   ```
   A run ends `SUCCEEDED`, `PARTIAL` (some records failed), `FAILED` or `CANCELLED`. The run's log lines are tagged `[customers:{id}]`.

4. **For an incremental job, test a re-run from a chosen point.**
   ```bash
   -d '{"overrides": {"watermark": "2026-01-01T00:00:00Z"}}'
   ```

### Automated tests

Tests use H2 and need no database. Point a test at its own definitions folder:

```java
@SpringBootTest
@TestPropertySource(properties = "job-system.definitions.location=classpath:my-test-definitions/")
class ArchiveJobTest { ... }
```

Put `my-test-definitions/jobs/*.json` (and `connections.json` if needed) under `src/test/resources`. For an example, see [JobSystemApplicationTests.java](../src/test/java/com/nns/job/system/JobSystemApplicationTests.java). Tests against real Postgres use Testcontainers and run only when Docker is available.

---

## 7. Schedule it, set up notifications and control its runs

Add a `schedule` and a `notification` block to the job file:

```json
{
  "schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London", "enabled": true,
               "enabledEnvironments": ["dev", "prod"], "catchUp": true},
  "notification": {"on": ["PARTIAL", "FAILED"], "to": ["data-owners@example.com"], "subject": "Customer load",
                   "webhooks": [{"url": "https://hooks.example.com/jobs",
                                 "headers": {"Authorization": {"secret": "hook-token"}}}]}
}
```

- **`cron`.** Uses Spring cron syntax (second, minute, hour, day, month, weekday). The example runs at 02:00 every day.
- **`timeZone`.** The time zone the cron is read in: an IANA name such as `Europe/London` or `America/Chicago`. The default is `UTC`. In a zone with summer time, `02:00` stays `02:00` local time all year.
- **Where the schedule runs.** It runs only in the environments listed in `enabledEnvironments`, so you can turn it on in `dev` first. With `"enabled": false` it doesn't run on a schedule anywhere, but the job can still be started through the API.
- **`catchUp`.** With `true`, if the application was down at the job's slot, the job runs once when the application starts, as a `CATCH_UP` run. It looks back `catchUpWindow` (an ISO-8601 duration, default `P1D`). Several missed slots give one run. A job that has never run isn't caught up: a new job first runs at its next slot. Use it for jobs that must run every day even after an outage.
- **Overlapping runs.** A job runs once at a time across all nodes. If the schedule fires while a run is still going, that firing is skipped with a warning, unless the job queues (see below).
- **`notification.on`.** Defaults to `PARTIAL` and `FAILED`. `subject` defaults to the job name.
- **How notifications are sent.** Emails are sent when `SPRING_MAIL_HOST` is configured; otherwise notifications are only logged. Failed records are attached as a CSV file with page, stage, record key and error, never source data.
- **`webhooks`.** Each webhook gets a JSON `POST` for the events in its `on`: `STARTED`, `SUCCEEDED`, `PARTIAL`, `FAILED`, `CANCELLED` and `LAUNCH_FAILED`. The default is `PARTIAL`, `FAILED` and `LAUNCH_FAILED`. Put tokens in headers as secret references, never in the file. With webhooks, `to` may be left out. Set `JOB_PUBLIC_URL` so the `runUrl` in each message is a full link.

The job file can also control how its runs behave:

```json
{"timeoutMinutes": 90, "onOverlap": "queue", "queueLimit": 2,
 "onSuccess": ["CustomerReport"], "onFailure": ["CustomerCleanup"]}
```

- **`timeoutMinutes`.** A run that takes longer is cancelled. Without it, the global limit `job-system.runs.max-duration` (6h) applies.
- **`onOverlap`.** `skip` (the default) refuses a start while the job runs. `queue` saves it as a `QUEUED` run that starts when the current run ends; `queueLimit` (default 1) caps how many wait. Dry runs, resumes and replays are never queued.
- **`onSuccess`, `onPartial`, `onFailure`.** Jobs to start when a run ends `SUCCEEDED`, `PARTIAL` or `FAILED`. Use them instead of guessing a later cron time for a job that depends on this one. Names must be loaded jobs, and chains may not loop. An entry can pass parameters: `{"job": "CustomerReport", "parameters": {"region": "{{param.region}}"}}`.

### Parameters

If the job should be told what to work on at each run, declare its parameters:

```json
"parameters": {"region": {"type": "string", "allowed": ["EU", "US"], "default": "EU"},
               "asOf":   {"type": "date", "required": true}}
```

- Each parameter is `"required": true` or has a `default`. Types: `string`, `int`, `decimal`, `bool`, `date`, `timestamp`.
- Callers pass them in the start request: `{"parameters": {"asOf": "2026-01-31"}}`. Wrong or missing values answer 400.
- A pipeline job uses `{{param.region}}` in a REST `path`, `params`, `headers` or `body`, or a file `path`. In a REST `path` the value is encoded, so `a/b` stays one segment. In a file `path` a value with `/`, `\`, `..` or `* ? [ ] { }` fails the run: use `allowed` to list the values you expect. A Java job reads `run.parameters()` in `createTasks(RunContext run)`.
- A job with a required parameter can't have a schedule: scheduled runs use the defaults.
- Parameters are stored on the run and shown by the API. Never use them for secrets.

### Groups and pausing

- **`group`.** Put related jobs in a group from `groups.json`, such as `"group": "finance"`. A group can switch all its jobs off, give them a shared notification, and cap how many run at once with `maxConcurrent`.
- **Pausing.** During maintenance, `POST /api/jobs/{jobName}/pause` with `{"reason": "..."}` stops the schedule, catch-up and chains from starting the job; `POST /api/jobs/{jobName}/resume` turns it back on. You don't need to change the file or reload.
- **Following a run.** `GET /api/runs/{id}` shows `progress`; `GET /api/runs/{id}/log?after=0` shows the run's log lines. In a Java task, call `progress(fraction, "message")` and log with SLF4J. Never log record values.

---

## 8. Deploy the job

The way you deploy depends on where the definitions live.

| Definitions location | To add or change a job |
|---|---|
| `classpath:job-definitions/` (the default) | The files are packed into the application. Commit them, then build and deploy the application. |
| A folder, for example `JOB_DEFINITIONS=file:/opt/job-system/definitions/` | Copy the files into the folder, then call `POST /api/definitions/reload`. No restart is needed. |

A Java job's code always needs a build and deployment, so deploy the `TaskFactory` bean before, or together with, the JSON file that names it.

**Reload** (`POST /api/definitions/reload`) works all or nothing:

- If any definition is wrong, it answers **422** with every problem and changes nothing.
- If all definitions are valid, it answers with the jobs added, removed and changed, and registers the schedules again.
- Runs already in progress finish with the definition they started with.

Every run records the exact definition it used. To see it, call `GET /api/runs/{id}/definition`.

To check an existing job's definition files before a restart, call `GET /api/jobs/{jobName}/validate`. It reads the files from disk again and lists the problems that would stop the job loading. It works only for jobs already loaded. For a new job, use reload, or start the application locally.

---

## 9. Go-live checklist

- [ ] `jobName` is unique, meaningful and final.
- [ ] `description` says what the job does and who owns it.
- [ ] No credentials in any file: secrets use `{"secret": ...}`, and per-environment values use `${...}` or `environments/<env>.json`.
- [ ] `SECRET_*` variables and any `${...}` variables are set in each target environment.
- [ ] The destination table exists. Upsert key columns have a unique constraint.
- [ ] A dry run and a real run succeed in a lower environment, with the expected record counts.
- [ ] Re-running the job is safe: the destination uses upsert, or REST writes use an idempotent `PUT`.
- [ ] For incremental jobs, `initial` is right and `watermarkPolicy` is chosen on purpose.
- [ ] `logPayloads` is on only if storing failed source records is acceptable.
- [ ] `rateLimitPerMinute` respects the source system's limits.
- [ ] The schedule's `enabledEnvironments` lists the environments where it should run, and the cron time is right for its `timeZone` (UTC if not set).
- [ ] `timeoutMinutes` is set if a normal run is much shorter than 6 hours.
- [ ] Notifications go to a team mailbox or channel, not to one person. Webhook tokens are secret references.
- [ ] Parameters carry no secrets, and their `allowed` lists are set where only some values make sense.
- [ ] The job is in the right `group`, if the team uses groups.
- [ ] The callers' API keys have the role they need: `OPERATE` to start runs, `READ` to watch them.
- [ ] Java jobs: tasks are safe to repeat, respect interruption and throw the right exception classes.

---

## 10. Troubleshooting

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
| The schedule didn't run the job | The job or the whole scheduler is paused: see `paused` in `GET /api/jobs/{jobName}`. |
| `{{param.x}} is not allowed here` | Parameters can't go into SQL options such as `table`, or into REST options other than `path`, `params`, `headers` and `body`. |
| `409 ... already running (run N)` | Wait for run N, or cancel it with `POST /api/runs/N/cancel`. To wait in line instead, set `"onOverlap": "queue"`. |
| `409 ... its queue is full (queueLimit N)` | N runs are already waiting. Cancel one, or raise `queueLimit`. |
| A run stays `QUEUED` | It waits for the run holding the job; see `GET /api/jobs/{jobName}`. If that run ended and nothing started, the sweep starts it within `job-system.runs.sweep-interval`. |
| `chains form a loop: A -> B -> A` | Chained jobs may not start themselves, directly or through other jobs. Remove one link. |
| `onSuccess: unknown job 'X'` | The chained job isn't loaded. Check its name and that its file is under `jobs/`. |
| A chained job didn't run | It was disabled or already running. The log, and webhooks with `LAUNCH_FAILED`, say which. Chains don't follow `CANCELLED` runs, dry runs or replays. |
| A run ended `CANCELLED` with "ran longer than its job's timeoutMinutes" | Raise `timeoutMinutes`, or find out why the run was slow. |
| A webhook isn't received | Look in the log for warnings about "the ... webhook of job 'X'" (the URL is shown with query values masked). Network errors, 408, 429 and 5xx are tried 3 times. |
| `503` when starting | Too many runs are waiting. Raise `job-system.runs.queue-capacity`, or try again later. |
| The run ends `PARTIAL` | Some records failed. See `GET /api/runs/{id}/failures`. Fix the cause, then replay (if `logPayloads` is on) or run again. |
| The run ends `FAILED` | See `failureReason` in `GET /api/runs/{id}`. After fixing the cause, `POST /api/runs/{id}/resume` carries on from the last page saved. |
| Reads from a source fail at once, without calling it | The source connection has been failing. The breaker tries again after its wait time; see "Circuit breakers" in the README. |
| The schedule never fires | The current environment isn't in `enabledEnvironments`, the schedule has `"enabled": false`, or `JOB_SCHEDULING_ENABLED=false`. Remember that cron times are in UTC unless `timeZone` is set. |
| `schedule.timeZone: unknown time zone` | Use an IANA name such as `Europe/London`, not an abbreviation such as `EST`. |
| A secret isn't found when the run starts | Set `SECRET_<NAME>`: upper case, with `-` replaced by `_`. For example, `warehouse-pg-password` becomes `SECRET_WAREHOUSE_PG_PASSWORD`. |

---

## 11. Reference: pipeline job fields

| Field | Required | Default | Notes |
|---|---|---|---|
| `jobName` | yes | | `[A-Za-z0-9_-]{1,100}`, unique |
| `description` | | | |
| `enabled` | | `true` | |
| `jobType` | | from connection types | A key in `job_types.json` |
| `templates` | | job type's default template | A list of keys in `templates.json` |
| `source.connectionRef` + options | yes | | See step 2 of section 3 |
| `destination.connectionRef` + options | yes | | See step 2 of section 3 |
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
| `schedule` | | | `cron`, `timeZone` (`UTC`), `enabled`, `enabledEnvironments`, `catchUp` (`false`), `catchUpWindow` (`P1D`) |
| `notification` | | group's | `on`, `to`, `subject`, `webhooks` (`url`, `on`, `headers`) |
| `group` | | | A key in `groups.json` |
| `parameters` | | | name → `type`, `required` or `default`, `allowed`, `description` |
| `timeoutMinutes` | | `job-system.runs.max-duration` | At least 1 |
| `onOverlap` | | `skip` | or `queue` |
| `queueLimit` | | 1 | Only with `"onOverlap": "queue"` |
| `onSuccess` / `onPartial` / `onFailure` | | `[]` | Job names to start after the run |

A Java job's file takes `jobName`, `description`, `enabled`, `factory` (required), `schedule`, `notification`, `timeoutMinutes`, `onOverlap`, `queueLimit`, `onSuccess`, `onPartial`, `onFailure`, `group` and `parameters`.
