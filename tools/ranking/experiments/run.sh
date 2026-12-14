#!/usr/bin/env bash
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
if [[ -n "${CEDAR_SERVER_JAR:-}" ]]; then
  jar=$CEDAR_SERVER_JAR
else
  jars=("$root"/cedar-terminology-server-application/target/cedar-terminology-server-application-*.jar)
  [[ ${#jars[@]} -eq 1 ]] || { echo "Set CEDAR_SERVER_JAR to one shaded application JAR" >&2; exit 2; }
  jar=${jars[0]}
fi
[[ "$jar" == /* && -f "$jar" ]] || { echo "Build the server first or set an absolute CEDAR_SERVER_JAR" >&2; exit 2; }
case "${1:-}" in
  test) exec "$root/mvnw" -B -ntp -o -f "$here/pom.xml" -Dcedar.server.jar="$jar" clean test ;;
  pinned) main=org.metadatacenter.terms.pinnedlab.PinnedReplay ;;
  preferences) main=org.metadatacenter.terms.concepts.PreferenceReplay ;;
  confidence) main=org.metadatacenter.terms.concepts.ConfidenceReplay ;;
  sources) main=org.metadatacenter.terms.concepts.SourceReplay ;;
  context) main=org.metadatacenter.terms.concepts.ContextReplay ;;
  semantic) main=org.metadatacenter.terms.concepts.SemanticReplay ;;
  concepts) main=org.metadatacenter.terms.concepts.ConceptReplay ;;
  prefixes) main=org.metadatacenter.terms.completion.PrefixReplay ;;
  *) echo "Usage: run.sh test | concepts STORE ALLOWLIST CORPUS NEW_DIRECTORY [--evidence|--members] | confidence PLAN SIGNALS NEW_RESULTS [--folds] | preferences PLAN NEW_RESULTS | sources CAPTURE CASES NEW_REPLAY CONTROL_MODE | context CAPTURE CASES NEW_OUTPUT [MODE] | semantic CAPTURE CORPUS NEW_DIRECTORY [EXTRA_SHUFFLES] | pinned SNAPSHOT NEW_DIRECTORY AUTHORITY ACRONYM VERSION [REPEATS] | prefixes STORE NEW_DIRECTORY REPEATS" >&2; exit 2 ;;
esac
shift
"$root/mvnw" -B -ntp -o -q -f "$here/pom.xml" -Dcedar.server.jar="$jar" compile
exec java -Xmx1g -cp "$here/target/classes:$jar" "$main" "$@"
