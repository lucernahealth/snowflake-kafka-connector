#!/usr/bin/env bash
# Builds and publishes the Lucerna connector jar. See "Build and publish" in README.md.
#   ./push-build.sh build    build in a JDK 8 container, run the patch tests, check the jar, write its sha256
#   ./push-build.sh publish  upload that same jar to S3; never replaces an existing object
set -euo pipefail
cd "$(dirname "$0")"

IMAGE=maven:3.9.16-eclipse-temurin-8
M2_VOLUME=snowflake-kafka-connector-m2
BUCKET=leap-build-artifacts-persistent
PROFILE=leap-shared-dev-admin
PATCH_TESTS=SnowflakeTableSchemaResolverTest,SnowflakeColumnTypeMapperTest,FetchSchemaClientTest
UTILS=src/main/java/com/snowflake/kafka/connector/Utils.java

die() { echo "push-build: $*" >&2; exit 1; }

in_container() {
  docker run --rm -v "$PWD":/src -v "$M2_VOLUME":/root/.m2 -w /src "$IMAGE" "$@"
}

sha() {
  if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}

# Sets $version, or fails unless pom.xml, pom_confluent.xml and Utils.VERSION agree.
read_version() {
  local pom pom_confluent utils
  pom=$(in_container mvn -q -B -f pom.xml help:evaluate -Dexpression=project.version -DforceStdout)
  pom_confluent=$(in_container mvn -q -B -f pom_confluent.xml help:evaluate -Dexpression=project.version -DforceStdout)
  utils=$(sed -n 's/.*String VERSION = "\([^"]*\)".*/\1/p' "$UTILS")
  [ -n "$pom" ] && [ "$pom" = "$pom_confluent" ] && [ "$pom" = "$utils" ] ||
    die "versions differ: pom.xml '$pom', pom_confluent.xml '$pom_confluent', Utils.VERSION '$utils'"
  version=$pom
  jar=target/snowflake-kafka-connector-$version.jar
}

# Version from the jar's bundled Maven metadata, for example com.google.guava/guava.
bundled_version() {
  { unzip -p "$jar" "META-INF/maven/$1/pom.properties" 2>/dev/null || true; } | sed -n 's/^version=//p' | tr -d '\r'
}

build() {
  [ -z "$(git status --porcelain)" ] || die "working tree has uncommitted changes"
  read_version
  rm -f target/*.sha256 target/*.commit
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
  echo "$hash  $(basename "$jar")" > "$jar.sha256"
  git rev-parse HEAD > "$jar.commit"
  echo "built $jar"
  echo "sha256 $hash"
}

publish() {
  [ -z "$(git status --porcelain)" ] || die "working tree has uncommitted changes"
  read_version
  [ -f "$jar" ] && [ -f "$jar.sha256" ] && [ -f "$jar.commit" ] ||
    die "no $jar, $jar.sha256 or $jar.commit; run ./push-build.sh build first"
  want=$(cut -d' ' -f1 "$jar.sha256")
  [ "$(sha "$jar")" = "$want" ] || die "$jar does not match $jar.sha256; run ./push-build.sh build again"
  commit=$(cat "$jar.commit")
  [ "$commit" = "$(git rev-parse HEAD)" ] ||
    die "$jar was built from $commit but HEAD is $(git rev-parse HEAD); build again from HEAD"
  # Publish only merged code: the built commit must be on origin's default branch.
  default=$(git ls-remote --symref origin HEAD | awk '$1 == "ref:" && $3 == "HEAD" { sub("refs/heads/", "", $2); print $2 }')
  [ -n "$default" ] || die "cannot find the default branch of origin"
  git fetch -q origin "$default"
  git merge-base --is-ancestor "$commit" FETCH_HEAD || die "$commit is not on origin/$default; merge it first"

  key=snowflake-kafka-connector/$version/snowflake-kafka-connector-$version.jar
  uploaded=yes
  if ! err=$(aws s3api put-object --bucket "$BUCKET" --key "$key" --body "$jar" --if-none-match '*' \
      --metadata "sha256=$want,git-commit=$commit" --profile "$PROFILE" 2>&1 >/dev/null); then
    case "$err" in
      *PreconditionFailed*) uploaded=no; echo "s3://$BUCKET/$key already exists, comparing it with $jar" ;;
      *) echo "$err" >&2; die "upload of s3://$BUCKET/$key failed" ;;
    esac
  fi

  copy=$(mktemp)
  trap 'rm -f "$copy"' EXIT
  aws s3 cp "s3://$BUCKET/$key" "$copy" --profile "$PROFILE" >/dev/null
  got=$(sha "$copy")
  if [ "$got" != "$want" ]; then
    [ "$uploaded" = yes ] && die "downloaded s3://$BUCKET/$key has sha256 $got, want $want"
    die "s3://$BUCKET/$key already exists with sha256 $got, not $want; left it as is"
  fi
  echo "published s3://$BUCKET/$key"
  echo "sha256 $want"
}

case "${1:-}" in
  build) build ;;
  publish) publish ;;
  *) die "usage: ./push-build.sh build|publish" ;;
esac
