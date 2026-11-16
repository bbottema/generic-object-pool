package org.bbottema.genericobjectpool.benchmarks;

import org.bbottema.genericobjectpool.*;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;

@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class ReuseBenchmark {
    @Param({"1", "8"}) public int poolSize;
    @Param({"legacy", "budget", "matching"}) public String acquisition;
    private GenericObjectPool<long[]> pool;
    private final ClaimOptions options = ClaimOptions.withTimeout(5, TimeUnit.SECONDS);

    @Setup public void setup() throws Exception {
        pool = new GenericObjectPool<>(PoolConfig.<long[]>builder().maxPoolsize(poolSize).build(), new Allocator<long[]>() {
            @Override public long[] allocate() { return new long[1]; }
        });
        final List<PoolableObject<long[]>> initial = new ArrayList<>();
        for (int i = 0; i < poolSize; i++) { initial.add(pool.claim()); }
        for (PoolableObject<long[]> entry : initial) { entry.release(); }
    }

    @Benchmark public long claimRelease() throws Exception {
        final PoolableObject<long[]> lease = "legacy".equals(acquisition) ? pool.claim()
                : "budget".equals(acquisition) ? pool.claim(options) : pool.claimMatching(entry -> true, options);
        if (lease == null) { throw new IllegalStateException("Benchmark acquisition timed out"); }
        try {
            return ++lease.getAllocatedObject()[0];
        } finally {
            lease.release();
        }
    }

    @TearDown public void close() throws Exception { pool.shutdown().get(10, TimeUnit.SECONDS); }
}
