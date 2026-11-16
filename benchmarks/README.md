# Pool benchmarks

This standalone JMH project measures the packaged library candidate. Its dependencies and generated benchmark code do
not enter the library artifact. Build the library with JDK 8 first, then build the harness with JDK 8 or 21:

```powershell
mvn clean install -Pcoverage '-Dmaven.javadoc.skip=true' '-Dlicense.skip=true'
mvn -f benchmarks/pom.xml clean package '-Dpool.version=2.6.0'
```

Set `pool.version` to the version in the root POM when that changes. The CI script installs the JAR produced by its own
workflow and passes that exact version, so it cannot silently benchmark the published release instead of the changes.

List or exercise the benchmarks:

```powershell
java -jar benchmarks/target/benchmarks.jar -l
java -jar benchmarks/target/benchmarks.jar -f 1 -wi 0 -i 1 -r 100ms -bm thrpt -t 1 -p poolSize=1 -p poolCount=1 -p coreSize=0 -foe true
```

The short run checks that the harness works; use warmup and repeated forks for measurements:

```powershell
java -jar benchmarks/target/benchmarks.jar ReuseBenchmark -t 1 -prof gc -foe true -rf json -rff benchmarks/target/reuse-single.json
java -jar benchmarks/target/benchmarks.jar ReuseBenchmark -t 8 -prof gc -foe true -rf json -rff benchmarks/target/reuse-eight.json
java -jar benchmarks/target/benchmarks.jar ReuseBenchmark -t 32 -prof gc -foe true -rf json -rff benchmarks/target/reuse-contention.json
```

Defaults are two forks, three one-second warmups and five one-second measurements, in throughput and sampled-latency
modes. JMH consumes returned values, and setup, pool warmup and teardown happen outside measurement. Inspect sample
percentiles and `gc.alloc.rate.norm` as well as throughput. Retain the JSON containing JVM/version/flags and parameters;
compare the same workload on the same machine with the same JDK and flags. Avoid treating a single run as a speed claim.

| Benchmark | Measurement |
| --- | --- |
| `ReuseBenchmark.claimRelease` | Legacy, total-budget and matching acquisitions with pool capacities 1/8; override `-t` for contention. |
| `RetirementBenchmark.allocateAndDispose` | Allocation through physical cleanup for invalidation or expiry; includes maintenance polling and disposal throttling. |
| `CancellationBenchmark.timeoutOnExhaustedPool` | A one-millisecond budget while all capacity is borrowed. |
| `CancellationBenchmark.alreadyCancelledClaim` | The pre-cancelled acquisition exception path. |
| `CancellationBenchmark.cancelWaitingClaim` | A real queued waiter's cancellation, including executor dispatch and synchronization. |
| `IdlePoolsBenchmark.metricsAcrossIdlePools` | Monitoring 1/32 idle pools with zero/one core resource while their maintenance threads run. |

The idle-pool benchmark measures monitoring cost; assess idle CPU and thread/memory overhead separately with a process
profiler. Retirement results include asynchronous lifecycle costs, and cancellation results include coordination costs;
neither should be compared directly with a pure reuse operation. No network or disk I/O is simulated by these allocators.

CI runs `bash scripts/benchmark-ci.sh` on Java 21. It executes every method with a small smoke workload, then measures
the reuse matrix with one/eight callers, two forks, two warmups, three measurements, and GC profiling. The job fails on
benchmark exceptions and preserves JSON, the candidate JAR checksum and revision under `benchmarks/target/results`.
Shared CI runners produce useful history for
inspection, but do not provide stable hardware for a numeric performance-regression gate.
