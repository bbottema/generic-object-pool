#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

mapfile -t candidates < <(find target -maxdepth 1 -name 'generic-object-pool-*.jar' \
    ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort)
if [[ ${#candidates[@]} != 1 ]]; then
    echo 'Expected one candidate library JAR from the Java 8 build.' >&2
    exit 1
fi
candidate=${candidates[0]}
version=${candidate#target/generic-object-pool-}
version=${version%.jar}
# Install exactly this workflow's packaged candidate, never a previously released copy of the same version.
mvn -B org.apache.maven.plugins:maven-install-plugin:3.1.4:install-file \
    "-Dfile=$candidate" -DpomFile=pom.xml -DgeneratePom=false
mvn -B -f benchmarks/pom.xml clean package "-Dpool.version=$version"
mkdir -p benchmarks/target/results
sha256sum "$candidate" > benchmarks/target/results/candidate.sha256
printf 'pool.version=%s\nrevision=%s\n' "$version" "${CIRCLE_SHA1:-local}" > benchmarks/target/results/candidate.txt

# Exercise every benchmark method, including physical retirement and real waiter cancellation.
java -jar benchmarks/target/benchmarks.jar -f 1 -wi 0 -i 1 -r 100ms -bm thrpt -t 1 \
    -p poolSize=1 -p acquisition=legacy -p poolCount=1 -p coreSize=0 -foe true \
    -rf json -rff benchmarks/target/results/smoke.json

# Keep repeated measurements as reviewable data. Shared runners are unsuitable for hard timing thresholds.
for threads in 1 8; do
    java -jar benchmarks/target/benchmarks.jar ReuseBenchmark -t "$threads" \
        -p poolSize=1,8 -p acquisition=legacy,budget,matching -f 2 -wi 2 -i 3 -w 500ms -r 500ms \
        -bm thrpt,sample -prof gc -foe true -rf json -rff "benchmarks/target/results/reuse-$threads-threads.json"
done
