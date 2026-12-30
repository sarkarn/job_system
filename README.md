# Kheya

**A self-hosted service that runs resumable data jobs (REST, files, databases) defined in JSON, with run history, checkpoints and a REST API, so your scheduler or orchestrator (cron, Airflow, anything) just calls it.**

*Kheya* (খেয়া, "KHEH-yah") is Bengali for the ferry crossing: the boat that carries cargo from one bank of the river to the other, trip after trip. Kheya carries your data from source to destination the same way, page by page, and when the river turns rough it waits, then resumes the crossing where it stopped. *Kheya* is also the title of Rabindranath Tagore's 1906 collection of poems.

- **Pipeline jobs in JSON.** Copy records from REST APIs, Postgres tables or CSV and Excel files into Postgres or a REST API, with mapping, paging, retries, rate limits and incremental loads. No code.
- **HTTP call and SQL jobs in JSON.** One request or one SQL statement (a procedure, a refresh), with retries and parameters passed safely. No code.
- **Java jobs** for everything else: tasks that run in parallel, with the same run history and control.
- **Runs you can trust.** Every run is recorded with its status, counts, progress and log. Failed records are kept apart; a failed run resumes from its last page; failed records can be replayed after a fix.
- **Run control.** Cron schedules with time zones and catch-up, fixed-delay schedules, queueing, chains of jobs that pass on parameters and outputs, job groups with concurrency limits, pausing, and alerts that wait for repeated failures.
- **Made to be called.** Idempotent starts and a long-poll wait, so an orchestrator such as Airflow can start a job and follow it safely.
- **Safe to operate.** API keys with roles, an audit log, secrets kept out of files, and errors that never quote your data. Several copies can share one database.

## Quickstart

You need Docker. From a copy of this repository:

```bash
docker compose up --build
```

When the log shows `Started KheyaApplication`, start the sample job, which loads ten customers from a mock API into Postgres:

```bash
curl -X POST http://localhost:8080/api/v1/jobs/customers/runs
curl http://localhost:8080/api/v1/runs/1          # "status": "SUCCEEDED", 10 records loaded
curl http://localhost:8080/api/v1/runs/1/log      # what the run did
```

The job is two small files in [examples/quickstart/definitions](examples/quickstart/definitions): a connection to each system, and the job that copies from one to the other. [Getting started](docs/getting-started.md) walks through it and on to your own first job.

## Documentation

| | |
|---|---|
| [Getting started](docs/getting-started.md) | The quickstart, your first pipeline and Java jobs, testing, scheduling, deploying |
| [Concepts](docs/concepts.md) | Jobs, runs and tasks; definitions and connections; pipelines, watermarks, failed records, resume and replay |
| [Advanced](docs/advanced.md) | Hooks, handlers and custom connectors; notifications, queueing, chains, parameters, groups, pausing; keys and audit; several nodes |
| [Reference](docs/reference.md) | Every definition field, connector option, setting, endpoint and metric; troubleshooting |
| [Design and roadmap](docs/design/ENHANCEMENT_PLAN.md) | How Kheya got here, and what comes next |

The API is described by an OpenAPI document at `GET /api/v1/openapi`.

## Building from source

Java 21 and Docker:

```bash
./gradlew build                     # compile and test
docker compose up -d postgres       # Kheya's database on localhost:5434
./gradlew bootRun                   # Kheya on http://localhost:8080, with the sample HelloJob
```

See [CONTRIBUTING.md](CONTRIBUTING.md) to contribute, and [SECURITY.md](SECURITY.md) to report a vulnerability.

## License

Copyright 2022–2026 Narendra Sarkar

Licensed under the Apache License, Version 2.0 (the "License"); you may not use this project except in compliance with the License. You may obtain a copy of the License in [LICENSE](LICENSE) or at http://www.apache.org/licenses/LICENSE-2.0.

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.
