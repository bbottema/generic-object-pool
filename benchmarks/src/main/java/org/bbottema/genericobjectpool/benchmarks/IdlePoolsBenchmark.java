package org.bbottema.genericobjectpool.benchmarks;

import org.bbottema.genericobjectpool.*;
import org.openjdk.jmh.annotations.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class IdlePoolsBenchmark {
    @Param({"1", "32"}) public int poolCount;
    @Param({"0", "1"}) public int coreSize;
    private final List<GenericObjectPool<Object>> pools = new ArrayList<>();

    @Setup public void setup() {
        for (int i = 0; i < poolCount; i++) {
            pools.add(new GenericObjectPool<>(PoolConfig.<Object>builder().maxPoolsize(1).corePoolsize(coreSize).build(),
                    new Allocator<Object>() { @Override public Object allocate() { return new Object(); } }));
        }
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (GenericObjectPool<Object> pool : pools) {
            while (pool.getCurrentlyAllocated() != coreSize) {
                if (System.nanoTime() >= deadline) { throw new AssertionError("Core pools did not fill"); }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
    }

    /** Monitoring cost while maintenance threads run. Use a process profiler to assess idle CPU separately. */
    @Benchmark public int metricsAcrossIdlePools() {
        int allocated = 0;
        for (GenericObjectPool<Object> pool : pools) { allocated += pool.getPoolMetrics().getCurrentlyAllocated(); }
        return allocated;
    }

    @TearDown public void close() throws Exception {
        final List<Future<Void>> shutdowns = new ArrayList<>();
        for (GenericObjectPool<Object> pool : pools) { shutdowns.add(pool.shutdown()); }
        for (Future<Void> shutdown : shutdowns) { shutdown.get(10, TimeUnit.SECONDS); }
    }
}
