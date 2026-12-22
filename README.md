# Lucerna build

This fork tracks upstream's 3.5.x release line plus our column-type patch. The branch is an upstream 3.5.x tag with our changes on top. Our version is the upstream version with a `-lucerna.<n>` suffix, for example `3.5.7-lucerna.1`. Raise `<n>` when only our changes move.

What we change from upstream:

- The column-type patch (below).
- `push-build.sh`, which builds and publishes the jar.
- `pom_confluent.xml` uses bcpkix-fips 1.0.3 with scope `provided`. The Connect plugin folder in streaming-apps ships the bc-fips and bcpkix-fips jars, so this jar must not bundle Bouncy Castle. The ingest SDK does carry Bouncy Castle classes under `META-INF/versions/`, but Java only loads those when the jar manifest sets `Multi-Release: true`, and ours does not. `push-build.sh build` checks both.
- The upstream GitHub workflows are removed.

## The column-type patch

When schema evolution adds a column, the connector reads the topic's latest value schema (subject `<topic>-value`) from Schema Registry. The patch maps the Debezium type names listed below. If a field carries one of them as its `connect.name`, the column gets the type below. Every other field, and every field when no schema is found, gets upstream's type.

| connect.name | Snowflake type |
|---|---|
| `io.debezium.time.ZonedTimestamp` | `TIMESTAMP_TZ` |
| `io.debezium.time.ZonedTime` | `TIME` |
| `io.debezium.time.Date` | `DATE` |
| `io.debezium.time.Time` | `TIME(3)` |
| `io.debezium.time.MicroTime` | `TIME(6)` |
| `io.debezium.time.Timestamp` | `TIMESTAMP_NTZ(3)` |
| `io.debezium.time.MicroTimestamp` | `TIMESTAMP_NTZ(6)` |

Only the zoned types reach our sinks. The sanitizer in streaming-apps turns the other listed types into plain text before the sink sees them, so those columns are `VARCHAR`.

Zoned time maps to `TIME`, which has no time zone, so the column keeps the time of day and drops the value's offset. Zoned timestamps keep their offset in `TIMESTAMP_TZ`.

The registry URL comes from the worker's `CONNECT_VALUE_CONVERTER_SCHEMA_REGISTRY_URL` environment variable. If it is not set, the patch uses `http://localhost:8081`, and when no schema is found every column gets upstream's type.

The patch reads the latest value schema through a client that caches it for up to 60 seconds. If the registry cannot be reached, the new column gets upstream's type and keeps it.

## Build and publish

You need Docker Desktop, git, `unzip`, and AWS CLI v2.17.34 or later (the first release with `aws s3api put-object --if-none-match`). Build and publish from the merged commit, so the commit stored with the jar is the reviewed one. Docker Desktop is needed because the build container runs as root; on a Linux host `target/` would end up owned by root.

1. Check out the merged commit with a clean working tree.
2. Run `./push-build.sh build`. It checks that `pom.xml`, `pom_confluent.xml` and `Utils.VERSION` hold the same version, builds with `pom_confluent.xml` in `maven:3.9.16-eclipse-temurin-8`, and runs the patch tests (`SnowflakeTableSchemaResolverTest`, `SnowflakeColumnTypeMapperTest` and `FetchSchemaClientTest`), which must pass. It then checks the jar has no top-level Bouncy Castle classes and that the Maven metadata bundled in the jar (`pom.properties`) shows jackson 2.18.12 and guava 33.7.2-jre, writes `target/<jar>.sha256` and `target/<jar>.commit` (the commit it built), and prints the sha256.
3. Log in: `aws sso login --profile leap-shared-dev-admin`.
4. Run `./push-build.sh publish`. It stops before any S3 call on a dirty tree, if the jar no longer matches `target/<jar>.sha256`, if HEAD is not the commit in `target/<jar>.commit`, or if that commit is not on origin's default branch. It uploads the jar to `s3://leap-build-artifacts-persistent/snowflake-kafka-connector/<version>/snowflake-kafka-connector-<version>.jar` with the sha256 and the built commit as object metadata, then downloads it and compares the sha256. It never replaces an existing object. If the object is already there with the same sha256 (a rerun), it exits 0. If it is there with a different sha256, it fails.
5. Put the printed sha256 next to the connector version in streaming-apps.

## Full unit suite compare

The build runs only the patch tests, because most of upstream's unit suite needs a live Snowflake account. Before you merge, run the full suite offline on the untouched upstream tag and on the branch, and check that every test that passes on the tag also passes on the branch.

The offline run cannot install python3, so build an image with it once. It is the same image and install `push-build.sh` uses. Then, in each checkout, add a dummy `profile.json`, fill the Maven cache `push-build.sh` uses with one online run of a test class that makes no network calls, and run the full suite offline:

```shell
printf 'FROM maven:3.9.16-eclipse-temurin-8\nRUN apt-get update -qq && apt-get install -y -qq python3\n' | docker build -q -t snowflake-kafka-connector-build -
[ -f profile.json ] || cp profile.json.example profile.json
docker run --rm -v "$PWD":/src -v snowflake-kafka-connector-m2:/root/.m2 -w /src snowflake-kafka-connector-build mvn -B -f pom_confluent.xml clean package -Dgpg.skip=true -Dtest=SnowflakeColumnTypeMapperTest
docker run --rm --network none -v "$PWD":/src -v snowflake-kafka-connector-m2:/root/.m2 -w /src snowflake-kafka-connector-build mvn -o -B -f pom_confluent.xml clean package -Dgpg.skip=true -Dmaven.test.failure.ignore=true '-Dtest=!DirectStreamingClientConcurrencyTest'
```

`DirectStreamingClientConcurrencyTest` is skipped because it waits forever offline when client creation fails. Test results are in `target/surefire-reports/`.

## Moving to the next 3.5.x

1. Fetch the new upstream tag: `git fetch https://github.com/snowflakedb/snowflake-kafka-connector.git tag v3.5.<n>`.
2. Start from the branch the previous upgrade PR came from (kept on origin after merge), not the default branch. Upgrade PRs are squash-merged, so the default branch does not contain upstream's later tags, and a rebase from it would replay upstream's own changes. Name the new branch `lucerna-3.5.<n>`. Run `git checkout -b lucerna-3.5.<n> origin/<previous upgrade branch>`, then `git rebase --onto v3.5.<n> <previous upstream tag>`.
3. Fix any conflicts in `TableSchemaResolver.java` and `SnowflakeTableSchemaResolverTest.java`. Delete any workflow upstream added under `.github/workflows/`.
4. Set the version to `3.5.<n>-lucerna.1` in `pom.xml`, `pom_confluent.xml` and `Utils.VERSION`. Keep bcpkix-fips 1.0.3 `provided` in `pom_confluent.xml`.
5. If upstream changed its jackson or guava versions, update the versions `push-build.sh build` checks.
6. Run the patch tests, and compare the full unit suite with the untouched upstream tag as in "Full unit suite compare".
7. Push `lucerna-3.5.<n>` and open the PR against the default branch. Keep the branch on origin after merge, because the next move starts from it. After review and merge, build and publish as above, then point streaming-apps at the new version and sha256.

## Dependabot alerts

1. Dependabot reads `pom.xml`, but the jar is built from `pom_confluent.xml`. Check the package and version in `pom_confluent.xml`.
2. Packages with `<scope>test</scope>` are not in the jar. Dismiss those alerts with a reason.
3. For the rest, check whether the advisory can be reached by how the connector runs in Kafka Connect.
4. If it cannot be reached, dismiss the alert with a reason.
5. If it can be reached, fix it in the next 3.5.x move, or bump the version in both poms if upstream has no fix yet, and say why in the PR.

# Snowflake-kafka-connector
[![License](http://img.shields.io/:license-Apache%202-brightgreen.svg)](http://www.apache.org/licenses/LICENSE-2.0.txt)

Snowflake-kafka-connector is a plugin of Apache Kafka Connect - ingests data from a Kafka Topic to a Snowflake Table. 

[Official documentation](https://docs.snowflake.com/en/user-guide/kafka-connector) for the Snowflake sink Kafka Connector

### Contributing to the Snowflake Kafka Connector
The following requirements must be met before you can merge your PR:
- Tests: all test suites must pass, see the [test README](https://github.com/snowflakedb/snowflake-kafka-connector/blob/master/README-TEST.md)
- Formatter: run this script [`./format.sh`](https://github.com/snowflakedb/snowflake-kafka-connector/blob/master/format.sh) from root
- CLA: all contributers must sign the Snowflake CLA. This is a one time signature, please provide your email so we can work with you to get this signed after you open a PR.

Thank you for contributing! We will review and approve PRs as soon as we can.

### Third party licenses
Custom license handling process is run during build to meet legal standards.
- License files are copied directly from JAR if present in one of the following locations: META-INF/LICENSE.txt, META-INF/LICENSE, META-INF/LICENSE.md
- If no license file is found then license must be manually added to [`process_licenses.py`](https://github.com/snowflakedb/snowflake-kafka-connector/blob/master/scripts/process_licenses.py) script in order to pass build
