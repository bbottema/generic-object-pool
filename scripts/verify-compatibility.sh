#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

mode=${1:?Usage: verify-compatibility.sh java8|modern}
case "$mode" in java8|modern) ;; *) echo "Unknown compatibility mode: $mode" >&2; exit 2 ;; esac

# CI's Java 8 job compiles the fixtures; the modern job reuses those exact class files via the workspace.
mapfile -t candidates < <(find target -maxdepth 1 -name 'generic-object-pool-*.jar' \
    ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort)
if [[ ${#candidates[@]} != 1 ]]; then
    echo 'Expected one candidate library JAR; run a clean package/verify first.' >&2
    exit 1
fi
candidate=${candidates[0]}
mvn -B dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/compatibility-classpath.txt
dependencies=$(cat target/compatibility-classpath.txt)
mkdir -p target/compatibility-legacy target/compatibility-api target/compatibility-module

if [[ "$mode" == java8 ]]; then
    if [[ "$(javac -version 2>&1)" != javac\ 1.8.* ]]; then
        echo 'The java8 mode must compile the compatibility fixtures with JDK 8.' >&2
        exit 1
    fi
    mvn -B dependency:copy -Dartifact=com.github.bbottema:generic-object-pool:2.4.3 -DoutputDirectory=target/compatibility-baseline
    javac -cp "target/compatibility-baseline/generic-object-pool-2.4.3.jar:$dependencies" \
        -d target/compatibility-legacy src/test/compatibility/LegacyAllocatorClient.java
    javac -cp "$candidate:$dependencies" -d target/compatibility-api src/test/compatibility/consumer/PoolApiConsumer.java
else
    test -f target/compatibility-legacy/LegacyAllocatorClient.class
    test -f target/compatibility-api/consumer/PoolApiConsumer.class
fi

java -cp "target/compatibility-legacy:$candidate:$dependencies" LegacyAllocatorClient
java -cp "target/compatibility-api:$candidate:$dependencies" consumer.PoolApiConsumer
if [[ "$mode" == modern ]]; then
    javac --module-path "$candidate:$dependencies" -d target/compatibility-module \
        src/test/compatibility/module-info.java src/test/compatibility/consumer/PoolApiConsumer.java
    java --module-path "target/compatibility-module:$candidate:$dependencies" --add-modules ALL-MODULE-PATH \
        --module pool.compatibility.consumer/consumer.PoolApiConsumer
fi
