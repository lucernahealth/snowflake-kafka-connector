#!/usr/bin/env bash
# Builds the Lucerna connector jar, checks it, and uploads it to S3. See "Build and publish" in README.md.
set -euo pipefail
cd "$(dirname "$0")"

IMAGE=maven:3.9.16-eclipse-temurin-8
M2_VOLUME=snowflake-kafka-connector-m2
BUCKET=leap-build-artifacts-persistent
PROFILE=${AWS_PROFILE:-leap-shared-dev-admin}
PATCH_TESTS=SnowflakeTableSchemaResolverTest,SnowflakeColumnTypeMapperTest,FetchSchemaClientTest
UTILS=src/main/java/com/snowflake/kafka/connector/Utils.java

die() { echo "push-build: $*" >&2; exit 1; }

in_container() {
  docker run --rm -v "$PWD":/src -v "$M2_VOLUME":/root/.m2 -w /src "$IMAGE" "$@"
}

sha() {
  if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}

# Version from the jar's bundled Maven metadata, for example com.google.guava/guava.
bundled_version() {
  { unzip -p "$jar" "META-INF/maven/$1/pom.properties" 2>/dev/null || true; } | sed -n 's/^version=//p' | tr -d '\r'
}

# The version decides the S3 key, so all three places must agree.
pom=$(in_container mvn -q -B -f pom.xml help:evaluate -Dexpression=project.version -DforceStdout)
pom_confluent=$(in_container mvn -q -B -f pom_confluent.xml help:evaluate -Dexpression=project.version -DforceStdout)
utils=$(sed -n 's/.*String VERSION = "\([^"]*\)".*/\1/p' "$UTILS")
[ -n "$pom" ] && [ "$pom" = "$pom_confluent" ] && [ "$pom" = "$utils" ] ||
  die "versions differ: pom.xml '$pom', pom_confluent.xml '$pom_confluent', Utils.VERSION '$utils'"
version=$pom
jar=target/snowflake-kafka-connector-$version.jar

# The build runs scripts/process_licenses.py, and the image has no python3.
in_container sh -c "command -v python3 >/dev/null || (apt-get update -qq && apt-get install -y -qq python3 >/dev/null) &&
  mvn -B -f pom_confluent.xml clean package -Dgpg.skip=true -Dtest=$PATCH_TESTS"
for t in ${PATCH_TESTS//,/ }; do
  ls target/surefire-reports/TEST-*"$t".xml >/dev/null 2>&1 || die "$t did not run"
done
[ -f "$jar" ] || die "$jar was not built"

entries=$(unzip -Z1 "$jar")
# The Connect plugin folder supplies Bouncy Castle; a second copy in this jar can clash with it.
if grep -qE '^org/bouncycastle/' <<<"$entries"; then
  die "$jar bundles Bouncy Castle classes: $(grep -m1 -E '^org/bouncycastle/' <<<"$entries")"
fi
# The ingest SDK carries versioned Bouncy Castle classes; Java loads them only when Multi-Release is on.
manifest=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null || true)
if grep -qE '^META-INF/versions/[0-9]+/org/bouncycastle/' <<<"$entries" &&
  grep -qiE '^Multi-Release:[[:space:]]*true' <<<"$manifest"; then
  die "$jar has versioned Bouncy Castle classes and its manifest sets Multi-Release: true"
fi
for want in com.fasterxml.jackson.core/jackson-core=2.18.12 \
            com.fasterxml.jackson.core/jackson-databind=2.18.12 \
            com.google.guava/guava=33.7.2-jre; do
  got=$(bundled_version "${want%=*}")
  [ "$got" = "${want#*=}" ] || die "${want%=*} in $jar is '${got:-missing}', want ${want#*=}"
done

hash=$(sha "$jar")
echo "built $jar"
echo "sha256 $hash"

key=snowflake-kafka-connector/$version/snowflake-kafka-connector-$version.jar
if ! err=$(aws s3api put-object --bucket "$BUCKET" --key "$key" --body "$jar" --if-none-match '*' \
    --profile "$PROFILE" 2>&1 >/dev/null); then
  case "$err" in
    *PreconditionFailed*) die "version $version is already published at s3://$BUCKET/$key; raise the version to publish a new jar" ;;
    *) echo "$err" >&2; die "upload of s3://$BUCKET/$key failed" ;;
  esac
fi
echo "published s3://$BUCKET/$key"
