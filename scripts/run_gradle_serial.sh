#!/usr/bin/env bash
# Resolve compile-only jars from sibling public checkouts and build Minds.
# Explicit jar paths override discovery. Reject missing or ambiguous inputs
# rather than picking a stale API. Core supplies the Paper pin.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
core="${EPICAI_CORE_ROOT:-../epicai_core}"
paper="$(awk -F= '$1 == "paperApiVersion" {print $2; exit}' "$core/gradle.properties")"
[[ -n "$paper" ]] || { echo "Missing Core paperApiVersion" >&2; exit 1; }
shopt -s nullglob
resolve() {
    local key="$1" path
    shift
    path="${!key:-}"
    if [[ -z "$path" ]]; then
        if (( $# != 1 )); then
            echo "Expected one API jar; build dependencies or set $key. See README.md." >&2
            exit 1
        fi
        path="$1"
    fi
    [[ -f "$path" ]] || { echo "Missing $key: $path" >&2; exit 1; }
    export "$key=$(cd "$(dirname "$path")" && pwd)/$(basename "$path")"
}
resolve EPIC_AI_CORE_API_JAR "$core"/build/libs/epicai-core-api-*.jar
resolve EPIC_AI_VILLAGERS_API_JAR ../epicai-villagers/build/libs/epicai-villagers-api-*.jar
resolve NAVIDROMECRAFT_API_JAR ../navidromecraft/plugin/build/libs/NavidromeCraft-api-*.jar
if (( $# == 0 )); then set -- build; fi
exec ./gradlew --no-parallel "-PpaperApiVersion=$paper" "$@"
