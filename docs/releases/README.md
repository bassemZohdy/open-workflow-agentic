# Releases

A release has the application as an archive, the list of its components (CycloneDX) and the checksums. There is no container image yet:
the target platform is an open decision (D-3).

## Before a release

1. On `main`, the version in all `pom.xml` is the one of the release, without `-SNAPSHOT`, `docs/releases/<version>.md` has the notes,
   and `CHANGELOG.md` has a heading for it.
2. The repository has a `LICENSE` file.
3. From the second release on, try the upgrade with running workflows, with an empty database:
   `python3 tools/try_rolling_release.py v<last version>` and the same with `--kill` ([lifecycle, 9.22](../lifecycle.md)).
4. The build of the commit on `main` is green.

## Make it

1. Start the workflow `release` on `main` (GitHub, "Actions"). It checks the points 1, 2 and 4, builds the files, sets up an empty
   database with them, and creates a **draft**. Only people who can write to the repository see it, and there is no tag.
2. Read the draft, and publish it. That creates the tag `v<version>`.
3. Set the next version with `-SNAPSHOT`: `mvn versions:set -DnewVersion=<next>-SNAPSHOT -DgenerateBackupPoms=false`.

`python3 tools/package_release.py --trial` tries the packaging on a computer, without these checks.

## Use it

```bash
sha256sum --check SHA256SUMS
tar -xzf open-workflow-agentic-<version>.tar.gz
DB_URL=jdbc:postgresql://localhost:5432/agentic DB_USER=… DB_PASSWORD=… \
  java -jar open-workflow-agentic-<version>/app/quarkus-run.jar
```

Java 21 and PostgreSQL 16 are needed. For more than a trial, [use a database role with few rights](../../deploy/runtime-role.md).
