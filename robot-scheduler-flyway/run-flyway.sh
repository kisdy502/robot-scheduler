#!/usr/bin/env sh
set -eu

require() {
  name="$1"
  eval "val=\${$name:-}"
  if [ -z "$val" ]; then
    echo "Missing required env: $name" >&2
    exit 2
  fi
}

require FLYWAY_URL
require FLYWAY_USER
require FLYWAY_PASSWORD

args=""

if [ -n "${FLYWAY_SCHEMAS:-}" ]; then
  args="$args -schemas=$FLYWAY_SCHEMAS"
fi

if [ -n "${FLYWAY_TABLE:-}" ]; then
  args="$args -table=$FLYWAY_TABLE"
fi

if [ -n "${FLYWAY_CONNECT_RETRIES:-}" ]; then
  args="$args -connectRetries=$FLYWAY_CONNECT_RETRIES"
fi

if [ -n "${FLYWAY_BASELINE_ON_MIGRATE:-}" ]; then
  args="$args -baselineOnMigrate=$FLYWAY_BASELINE_ON_MIGRATE"
fi

if [ -n "${FLYWAY_PLACEHOLDERS_REPLACEMENT:-}" ]; then
  args="$args -placeholdersReplacement=$FLYWAY_PLACEHOLDERS_REPLACEMENT"
fi

args="$args -outOfOrder=${FLYWAY_OUT_OF_ORDER:-true}"

if [ -n "${FLYWAY_IGNORE_MIGRATION_PATTERNS:-}" ]; then
  args="$args -ignoreMigrationPatterns=$FLYWAY_IGNORE_MIGRATION_PATTERNS"
else
  args="$args -ignoreMigrationPatterns=*:future,*:missing"
fi

command="${FLYWAY_COMMAND:-migrate}"
case "$command" in
  info|validate|repair|migrate)
    ;;
  *)
    echo "Unsupported FLYWAY_COMMAND: $command" >&2
    exit 2
    ;;
esac

echo "Running flyway $command (locations=/flyway/sql)"
exec flyway \
  -url="$FLYWAY_URL" \
  -user="$FLYWAY_USER" \
  -password="$FLYWAY_PASSWORD" \
  -locations="filesystem:/flyway/sql" \
  $args \
  "$command"
