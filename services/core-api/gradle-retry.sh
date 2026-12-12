#!/bin/sh
# Runs ./gradlew --no-daemon with the given arguments, retrying up to 5 times with growing
# backoff (GRADLE_RETRY_DELAY seconds, default 15, times the attempt number), so a burst of
# HTTP 429s from Maven Central doesn't fail the image build.
set -u
attempt=1
delay=${GRADLE_RETRY_DELAY:-15}
while ! ./gradlew --no-daemon "$@"; do
  if [ "$attempt" -ge 5 ]; then
    echo "gradle $*: failed after $attempt attempts" >&2
    exit 1
  fi
  echo "gradle $*: attempt $attempt failed, retrying in $((attempt * delay))s" >&2
  sleep $((attempt * delay))
  attempt=$((attempt + 1))
done
