# Contributing to Kheya

Thanks for helping. Bug reports, documentation fixes and pull requests are all welcome.

## Build and test

You need Java 21. Docker is needed to run the app's database and the Postgres tests.

```bash
./gradlew build              # compile and run every test
docker compose up -d postgres
./gradlew bootRun            # the app on http://localhost:8080, against the local database
```

Most tests use an in-memory H2 database. A few start Postgres with Testcontainers; they are skipped when Docker isn't running, and always run in CI.

## Before you open a pull request

- Open an issue first for anything larger than a small fix, so we can agree on the approach.
- Add or change tests for what you change. `./gradlew build` must pass.
- Update the docs in `docs/` when behaviour, settings or the API change.
- Keep commits focused, with a message that says why.

## Code rules

- **Never put record values in errors or logs.** Name the field, its type and its length instead (`email: expected text, was a number`). Data may be personal.
- **No sleeping in tests.** Wait on a condition, a latch or a fake clock.
- **The schema is one Flyway file.** Change `src/main/resources/db/migration/V1__schema.sql` itself; don't add V2 scripts before 1.0. Recreate your local database afterwards (`docker compose down -v`).
- Endpoints live under `/api/v1`, and errors are RFC 9457 problem answers.
- Every new definition field is checked when definitions load, so a mistake stops startup with a message naming the file, the job and the field.

## Licence

By contributing you agree that your work is licensed under the [Apache License 2.0](LICENSE).
