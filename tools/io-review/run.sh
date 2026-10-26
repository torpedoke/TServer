#!/usr/bin/env bash
set -euo pipefail

review_root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$review_root"
review_build="$review_root/server-runtime/build/io-review"
mkdir -p "$review_build"

# Resolve the same runtime classpath as Gradle, rather than guessing a cached Kotlin version.
cat > "$review_build/classpath.init.gradle" <<'GRADLE'
gradle.projectsEvaluated {
    def runtimeProject = gradle.rootProject.findProject(':server-runtime')
    if (runtimeProject == null) return // The init script also runs for included builds.
    runtimeProject.tasks.register('printIoReviewClasspath') {
        doLast {
            println('IO_REVIEW_CLASSPATH=' + runtimeProject.sourceSets.main.runtimeClasspath.asPath)
        }
    }
}
GRADLE

review_init="$review_build/classpath.init.gradle"
review_source="$review_root/tools/io-review/IoContractReviewProbe.java"
review_output="$review_build"
review_separator=':'
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        review_init=$(cygpath -w "$review_init")
        review_source=$(cygpath -w "$review_source")
        review_output=$(cygpath -w "$review_output")
        review_separator=';'
        ;;
esac

review_gradle_output=$(./gradlew --offline --console=plain -I "$review_init" \
    :server-runtime:classes :server-runtime:printIoReviewClasspath)
review_classpath=$(printf '%s\n' "$review_gradle_output" | tr -d '\r' | sed -n 's/^IO_REVIEW_CLASSPATH=//p')
if [[ -z "$review_classpath" ]]; then
    printf '%s\n' "$review_gradle_output" >&2
    printf '%s\n' 'Could not resolve the review runtime classpath.' >&2
    exit 1
fi

MSYS2_ARG_CONV_EXCL='*' javac -encoding UTF-8 -cp "$review_classpath" \
    -d "$review_output" "$review_source"
MSYS2_ARG_CONV_EXCL='*' java -Xmx128m \
    -cp "$review_classpath$review_separator$review_output" IoContractReviewProbe
