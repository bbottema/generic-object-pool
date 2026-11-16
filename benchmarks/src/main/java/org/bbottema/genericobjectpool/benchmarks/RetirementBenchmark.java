package org.bbottema.genericobjectpool.benchmarks;

import org.bbottema.genericobjectpool.*;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/** Measures allocation through physical disposal, including the maintenance worker's current polling/throttling. */
@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class RetirementBenchmark {
    @Param({"invalidate", "expiry"}) public String retirement;
    private GenericObjectPool<Object> pool;

    @Setup public void setup() {
        final PoolConfig.PoolConfigBuilder<Object> config = PoolConfig.<Object>builder().maxPoolsize(1);
        if ("expiry".equals(retirement)) { config.expirationPolicy(entry -> true); }
        pool = new GenericObjectPool<>(config.build(), new Allocator<Object>() {
                    @Override public Object allocate() { return new Object(); }
                });
    }

    @Benchmark public void allocateAndDispose() throws Exception {
        final PoolableObject<Object> lease = pool.claim();
        if ("expiry".equals(retirement)) { lease.release(); } else { lease.invalidate(); }
        lease.getDisposalCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @TearDown public void close() throws Exception { pool.shutdown().get(10, TimeUnit.SECONDS); }
}
