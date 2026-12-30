# Getting started

This guide takes you from nothing to your own job running on a schedule. It assumes you know some Java and JSON, and have Docker installed. For the ideas behind Kheya, read [Concepts](concepts.md); for every field, setting and endpoint, see the [Reference](reference.md).

1. [Run the quickstart](#1-run-the-quickstart)
2. [How the quickstart is put together](#2-how-the-quickstart-is-put-together)
3. [Write your first pipeline job](#3-write-your-first-pipeline-job)
4. [Write your first Java job](#4-write-your-first-java-job)
5. [Test a job](#5-test-a-job)
6. [Schedule it](#6-schedule-it)
7. [Deploy](#7-deploy)
8. [Go-live checklist](#8-go-live-checklist)

---

## 1. Run the quickstart

From the repository's root folder:

```bash
docker compose up --build
```

This starts three containers:

| Container | What it is |
|---|---|
| `postgres` | Kheya's own database (runs, logs, audit), plus a `shop` database that the sample job loads into |
| `shop-api` | A small mock REST API with ten sample customers, so the quickstart works offline |
| `kheya` | Kheya itself on <http://localhost:8080>, with the sample definitions in [examples/quickstart/definitions](../examples/quickstart/definitions) |

When the log shows `Started KheyaApplication`, start the sample job from another terminal:

```bash
curl -i -X POST http://localhost:8080/api/v1/jobs/customers/runs
```

The answer is `202 Accepted`, with `Location: /api/v1/runs/1`: the run has started and goes on in the background. Follow it:

```bash
curl http://localhost:8080/api/v1/runs/1          # status, record counts, progress
curl http://localhost:8080/api/v1/runs/1/log      # the run's log lines
```

After a second or two the run shows `"status": "SUCCEEDED"`, with 10 records read and loaded from 2 pages. The customers are now in the `shop` database:

```bash
docker compose exec postgres psql -U shop -d shop -c "select * from shop.customers"
```

There is also a Java job, `HelloJob`, which runs ten tasks in parallel that each log a line:

```bash
curl -X POST http://localhost:8080/api/v1/jobs/HelloJob/runs
curl http://localhost:8080/api/v1/jobs              # every job, with its last run
```

The quickstart runs in the `local` environment, where the API is open. Everywhere else Kheya needs API keys and refuses to start without them; see [Deploy](#7-deploy).

To stop, press Ctrl+C, then `docker compose down`. Add `-v` to delete the databases too.

## 2. How the quickstart is put together

Every job is defined in a JSON file. The database holds the job's runs, not the job, so adding a job needs no SQL. The quickstart's definitions are two kinds of file:

```
examples/quickstart/definitions/
├── connections.json      where data comes from and goes to: the shop API and the shop database
└── jobs/
    ├── customers.json    a pipeline job: reads customers from the API, writes them to the database
    └── hello_job.json    a Java job: names the Java code that does the work
```

That is all a job needs: its own file, and `connections.json` when it reads or writes data. A connection is defined once and used by any number of jobs. Later, if you want them, you can add shared settings (`templates.json`, `job_types.json`), job groups (`groups.json`) and per-environment overrides (`environments/<env>.json`); [Concepts](concepts.md#definitions) explains them.

Kheya reads definitions from the folder in `KHEYA_DEFINITIONS`. The quickstart mounts its folder into the container as `/definitions`. Kheya checks every file when it starts: if anything is wrong, it doesn't start, and it lists every problem with its file, job and field.

## 3. Write your first pipeline job

A pipeline job copies records from a source (a REST API, a Postgres table or CSV and Excel files) to a destination (a Postgres table or a REST API), one page at a time. It needs no Java. This example loads customers from a REST API into the `public.customers` table.

### Step 1: Add or reuse the connections

If `connections.json` already has the systems you need, reuse those connections and go to step 2. Otherwise add one entry per system. The key is the connection's name, which jobs refer to as `connectionRef`.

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

**Keep credentials out of the files:**

- `${NAME}` is filled in from an environment variable (or a Spring property) when the definitions are loaded. Use it for values that differ by deployment, such as URLs.
- `{"secret": "name"}` is read when a run starts, from the environment variable `SECRET_<NAME>`: upper case, with `-` as `_`. `customers-api-key` is read from `SECRET_CUSTOMERS_API_KEY`. Use it for passwords, tokens and keys. The API shows the reference, never the value.

### Step 2: Write the job file

Create `jobs/customers.json`:

```json
{
  "jobName": "customers",
  "description": "Customers from the Customer API into public.customers",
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

Work through it in this order:

1. **`jobName`.** Letters, digits, `_` and `-`, unique across all files. It is used in the API path and on every run, so choose it with care: renaming a job later starts it with an empty run history.
2. **`source`.** Name the connection, then add the options that connection type understands. For a REST API: `path`, `recordsPath` (where the list of records is in the answer), `params`, `headers` and `pagination`.
3. **`destination`.** For a Postgres table: `table`, `mode` (`upsert`, the default, or `insert`) and `keyColumns` (needed for upsert).
4. **`transform.mapping`.** Each key is a destination column. Each value is a source path (`"address.city"`) or an object with `path`, `transform` and `default`. Without a mapping, records pass through unchanged. A column in `required` that ends up empty fails that record; the run carries on and ends `PARTIAL`.
5. **`performance`.** Page size, retries and rate limit. The defaults are fine to start with.

Create the destination table before the first run: Kheya doesn't create tables. For upserts, `keyColumns` must have a unique constraint or be the primary key.

Every option of every connection type is in the [Reference](reference.md#sources). To read only what changed since the last run, see [incremental loads](concepts.md#incremental-loads-and-watermarks).

## 4. Write your first Java job

Use a Java job for work that isn't a copy from a source to a destination: housekeeping, calling a stored procedure, building a report. A Java job is a Spring bean that creates the run's tasks, plus a short JSON file that names it. The sample [HelloJobFactory.java](../src/main/java/io/github/sarkarn/kheya/examples/HelloJobFactory.java) is a complete small example.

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

- **Return a result.** `new JobTaskResult()` means "done, nothing to count". `JobTaskResult.records(read, loaded, failed)` reports record counts; any failed records make the run `PARTIAL`.
- **Make it safe to repeat.** A failed attempt is retried on the same object. Reset any state at the start of `execute()`.
- **Throw the right exception.** Its class decides whether the task is retried:

  | Throw | When | What happens |
  |---|---|---|
  | `RetryableException` | Timeouts, HTTP 429 or 5xx, a lock that can't be taken yet | Retried with backoff. Pass `retryAfter` to wait at least that long |
  | `NonRetryableException` | Bad configuration, HTTP 4xx, missing input | Fails the task at once |
  | `RecordRejectedException` | One bad record | Catch it in the task, count the record as failed, and carry on |
  | Anything else | | Retried, unless `kheya.task.retry-unclassified=false` |

- **Respect cancellation.** If the thread is interrupted, the run is being cancelled: let the `InterruptedException` propagate.
- **Log with SLF4J, never record values.** Lines logged during a run appear in its run log. Name a field and the kind of value, never the value itself: data may be personal.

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
}
```

The bean's name is what the JSON file refers to. Optional overrides: `preExecuteCallback()` runs once per run before any task starts, `retryPolicy()` replaces the default retry settings, and `createTasks(RunContext run)` gives the tasks the run's [parameters](advanced.md#run-parameters).

### Step 3: Write the JSON file that names the bean

Create `jobs/archive.json`:

```json
{
  "jobName": "Archive",
  "description": "Archives closed orders older than 2 years, one task per region",
  "factory": "archiveJobFactory"
}
```

The file, not the Java code, decides the job's name, whether it is enabled, its schedule and its notifications. A `TaskFactory` bean that no file names never runs.

## 5. Test a job

### Locally

Run Kheya from source against your own definitions folder:

```bash
docker compose up -d postgres                                  # just the database, on localhost:5434
KHEYA_DEFINITIONS=file:./my-definitions/ ./gradlew bootRun
```

1. **Check that the job loaded as you expect.** The answer shows the job after shared settings and environment overrides, with credentials masked.
   ```bash
   curl http://localhost:8080/api/v1/jobs/customers
   ```
2. **Do a dry run** (pipeline jobs). It reads and transforms records but writes nothing.
   ```bash
   curl -X POST http://localhost:8080/api/v1/jobs/customers/runs \
        -H "Content-Type: application/json" -d '{"overrides": {"dryRun": true}}'
   ```
3. **Run it for real, and follow the run.**
   ```bash
   curl -i -X POST http://localhost:8080/api/v1/jobs/customers/runs     # 202, Location: /api/v1/runs/{id}
   curl http://localhost:8080/api/v1/runs/{id}                           # until it is no longer RUNNING
   curl http://localhost:8080/api/v1/runs/{id}/failures                  # if it ended PARTIAL
   ```

### Automated tests

Tests use an in-memory H2 database. Point a test at its own definitions folder under `src/test/resources`:

```java
@SpringBootTest
@TestPropertySource(properties = "kheya.definitions.location=classpath:my-test-definitions/")
class ArchiveJobTest { ... }
```

[KheyaApplicationTests.java](../src/test/java/io/github/sarkarn/kheya/KheyaApplicationTests.java) is an example.

## 6. Schedule it

Add a `schedule` and, to hear about failures, a `notification` to the job file:

```json
{
  "schedule": {"cron": "0 0 2 * * *", "timeZone": "Europe/London", "enabledEnvironments": ["prod"]},
  "notification": {"on": ["PARTIAL", "FAILED"], "to": ["data-owners@example.com"]}
}
```

- **`cron`** is Spring cron: second, minute, hour, day, month, weekday. This one runs at 02:00 every day.
- **`timeZone`** is an IANA name such as `Europe/London`; the default is `UTC`. In a zone with summer time, 02:00 stays 02:00 local time all year.
- **`enabledEnvironments`** lists where the schedule runs, so you can turn it on in `dev` first. The job can always be started through the API.
- A job runs once at a time. If the schedule fires while a run is still going, that slot is skipped.

Emails are sent when a mail server is set (`SPRING_MAIL_HOST`); otherwise notifications are only logged. Webhooks, catch-up after downtime, chains of jobs and more are in [Advanced](advanced.md).

## 7. Deploy

Kheya is one container (or one jar) plus a PostgreSQL database. Several copies can share the database; see [Several nodes](advanced.md#several-nodes). Each release publishes the image as `ghcr.io/sarkarn/kheya` and the jar on the GitHub release page; to build the image yourself, run `docker build -t kheya .` in the repository.

```bash
docker run -p 8080:8080 \
  -e KHEYA_DB_URL=jdbc:postgresql://db-host:5432/kheya \
  -e KHEYA_DB_USERNAME=kheya -e KHEYA_DB_PASSWORD=... \
  -e KHEYA_API_KEYS=... \
  -e SECRET_WAREHOUSE_PG_PASSWORD=... \
  -v /opt/kheya/definitions:/definitions:ro \
  ghcr.io/sarkarn/kheya:latest
```

What production needs:

| Setting | Why |
|---|---|
| `KHEYA_DB_URL`, `KHEYA_DB_USERNAME`, `KHEYA_DB_PASSWORD` | Kheya's database. Flyway creates the tables on the first start |
| `KHEYA_API_KEYS`, or named keys with roles | The API needs keys outside `local`. Send one in the `X-API-Key` header. See [API keys and audit](advanced.md#api-keys-roles-and-audit) |
| `KHEYA_ENVIRONMENT` | The environment's name (the image's default is `production`): picks `environments/<name>.json` and is recorded on runs |
| `SECRET_*` and any `${...}` variables your definitions use | Connection credentials and URLs |

Everything else has a default; the [Reference](reference.md#settings) lists every setting.

**Changing jobs.** With the definitions in a mounted folder, copy the changed files in and call `POST /api/v1/definitions/reload`; no restart is needed. A reload is all or nothing: if any definition is wrong it answers 422 with every problem and changes nothing. Runs in progress finish with the definition they started with. A Java job's code needs a new build, so deploy the bean before, or with, the file that names it.

## 8. Go-live checklist

- [ ] `jobName` is unique, meaningful and final; `description` says what the job does and who owns it.
- [ ] No credentials in any file: secrets use `{"secret": ...}`, and per-environment values use `${...}` or `environments/<env>.json`.
- [ ] The `SECRET_*` and `${...}` variables are set in each environment.
- [ ] The destination table exists, and upsert key columns have a unique constraint.
- [ ] A dry run and a real run succeed in a lower environment, with the expected record counts.
- [ ] Running the job again is safe: the destination uses upsert, or REST writes use an idempotent `PUT`.
- [ ] For incremental jobs, `initial` is right and `watermarkPolicy` is chosen on purpose.
- [ ] `logPayloads` is on only if storing failed source records is acceptable.
- [ ] `rateLimitPerMinute` respects the source system's limits.
- [ ] The schedule's `enabledEnvironments` and `timeZone` are right.
- [ ] `timeoutMinutes` is set if a normal run is much shorter than 6 hours.
- [ ] Notifications go to a team mailbox or channel, not to one person; webhook tokens are secret references.
- [ ] Parameters carry no secrets.
- [ ] Callers' API keys have the role they need: `OPERATE` to start runs, `READ` to watch them.
- [ ] Java jobs: tasks are safe to repeat, respect interruption and throw the right exception classes.
