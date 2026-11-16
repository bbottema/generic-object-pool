package org.bbottema.genericobjectpool.benchmarks;

import org.bbottema.genericobjectpool.*;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.*;

@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class CancellationBenchmark {
    private GenericObjectPool<Object> pool;
    private PoolableObject<Object> held;
    private ExecutorService worker;
    private ClaimOptions preCancelled;
    private final ClaimOptions timeout = ClaimOptions.withTimeout(1, TimeUnit.MILLISECONDS);

    @Setup public void setup() throws Exception {
        pool = new GenericObjectPool<>(PoolConfig.<Object>builder().maxPoolsize(1).build(), new Allocator<Object>() {
            @Override public Object allocate() { return new Object(); }
        });
        held = pool.claim();
        worker = Executors.newSingleThreadExecutor();
        final ClaimControl control = new ClaimControl();
        control.requestCancellation();
        preCancelled = ClaimOptions.withoutTimeout().withClaimControl(control);
    }

    @Benchmark public void timeoutOnExhaustedPool() throws Exception {
        if (pool.claim(timeout) != null) { throw new AssertionError("Exhausted pool handed out an object"); }
    }

    @Benchmark public void alreadyCancelledClaim() throws Exception {
        try {
            pool.claim(preCancelled);
            throw new AssertionError("Cancelled claim returned normally");
        } catch (CancellationException expected) { /* Measured exception path. */ }
    }

    /** Includes executor dispatch and synchronization; cancellation is issued only after the waiter is registered. */
    @Benchmark public void cancelWaitingClaim() throws Exception {
        final ClaimControl control = new ClaimControl();
        final Future<PoolableObject<Object>> pending = worker.submit(() ->
                pool.claim(ClaimOptions.withTimeout(5, TimeUnit.SECONDS).withClaimControl(control)));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pool.getPoolMetrics().getCurrentlyWaitingCount() == 0) {
            if (pending.isDone() || System.nanoTime() >= deadline) { throw new AssertionError("Claim never waited"); }
            Thread.yield();
        }
        control.requestCancellation();
        try {
            final PoolableObject<Object> unexpected = pending.get(5, TimeUnit.SECONDS);
            if (unexpected != null) { unexpected.release(); }
            throw new AssertionError("Cancelled waiter returned normally");
        } catch (ExecutionException expected) {
            if (!(expected.getCause() instanceof CancellationException)) { throw expected; }
        }
    }

    @TearDown public void close() throws Exception {
        worker.shutdownNow();
        held.invalidate();
        pool.shutdown().get(10, TimeUnit.SECONDS);
        if (!worker.awaitTermination(5, TimeUnit.SECONDS)) { throw new AssertionError("Benchmark worker leaked"); }
    }
}
