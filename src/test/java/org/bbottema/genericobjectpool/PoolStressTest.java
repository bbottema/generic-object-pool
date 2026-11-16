package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.bbottema.genericobjectpool.PoolTestResources.await;

/** Finite, reproducible workloads; use -Pstress and retain the seed printed in the test name when a run fails. */
@Tag("stress")
class PoolStressTest {
    static Stream<Arguments> workloads() {
        final long firstSeed = Long.getLong("pool.stress.seed", 0x5eedL);
        final int seeds = Integer.getInteger("pool.stress.seeds", 2);
        if (seeds < 1) { throw new IllegalArgumentException("pool.stress.seeds must be positive"); }
        return IntStream.range(0, seeds).boxed().flatMap(index -> Stream.of(
                Arguments.of(firstSeed + index, 0, false), Arguments.of(firstSeed + index, 3, false),
                Arguments.of(firstSeed + index, 0, true), Arguments.of(firstSeed + index, 3, true)));
    }

    @ParameterizedTest(name = "seed={0}, core={1}, shutdownDuringLoad={2}")
    @MethodSource("workloads")
    @Timeout(120)
    void mixedOperationsPreserveOwnershipCapacityAndDisposal(final long seed, final int core,
            final boolean shutdownDuringLoad) throws Exception {
        final int workers = Integer.getInteger("pool.stress.workers", 12);
        final int iterations = Integer.getInteger("pool.stress.iterations", 400);
        if (workers < 2 || workers > 64 || iterations < 3) {
            throw new IllegalArgumentException("Stress requires 2..64 workers and at least 3 iterations");
        }
        final Queue<Throwable> asynchronousFailures = new ConcurrentLinkedQueue<>();
        final Set<Thread> poolThreads = ConcurrentHashMap.newKeySet();
        final ThreadFactory threads = task -> {
            final Thread thread = new Thread(task);
            thread.setDaemon(true); // A deliberately broken implementation must fail boundedly, not hang Surefire.
            thread.setUncaughtExceptionHandler((ignored, failure) -> asynchronousFailures.add(failure));
            return thread;
        };
        final TrackingAllocator allocator = new TrackingAllocator(asynchronousFailures);
        final GenericObjectPool<Resource> pool = new GenericObjectPool<>(PoolConfig.<Resource>builder()
                .corePoolsize(core).maxPoolsize(4).expirationPolicy(entry -> entry.getAllocatedObject().retire)
                .threadFactory(task -> {
                    final Thread thread = threads.newThread(task);
                    poolThreads.add(thread);
                    return thread;
                }).build(), allocator);
        final ExecutorService executor = Executors.newFixedThreadPool(workers, threads);
        final ScheduledThreadPoolExecutor canceller = new ScheduledThreadPoolExecutor(1, threads);
        canceller.setRemoveOnCancelPolicy(true);
        final AtomicBoolean stopping = new AtomicBoolean();
        final AtomicInteger completed = new AtomicInteger();
        final AtomicInteger successful = new AtomicInteger();
        final AtomicInteger cancelled = new AtomicInteger();
        final AtomicInteger timedOut = new AtomicInteger();
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<?>> jobs = new ArrayList<>();
        System.out.printf("stress seed=%d core=%d shutdown=%s workers=%d iterations=%d%n",
                seed, core, shutdownDuringLoad, workers, iterations);
        try {
            for (int worker = 0; worker < workers; worker++) {
                final int workerId = worker;
                jobs.add(executor.submit(() -> {
                    final Random random = new Random(seed + workerId * 104729L);
                    if (!start.await(5, SECONDS)) { throw new AssertionError("start latch timed out"); }
                    for (int iteration = 0; iteration < iterations && !stopping.get(); iteration++) {
                        final int operation = iteration < 3 ? iteration : random.nextInt(8);
                        // Consume the plan before claiming: scheduling/cancellation outcomes must not shift the PRNG stream.
                        final int retirement = random.nextInt(64);
                        final ClaimControl control = new ClaimControl();
                        ScheduledFuture<?> cancellation = null;
                        try {
                            final PoolableObject<Resource> lease;
                            if (operation == 1) {
                                lease = pool.claimMatching(entry -> false, ClaimOptions.withTimeout(1, MILLISECONDS));
                            } else if (operation == 2) {
                                control.requestCancellation();
                                lease = pool.claim(ClaimOptions.withTimeout(1, SECONDS).withClaimControl(control));
                            } else if (operation == 3) {
                                cancellation = canceller.schedule(control::requestCancellation, 1, MILLISECONDS);
                                lease = pool.claim(ClaimOptions.withTimeout(1, SECONDS).withClaimControl(control));
                            } else if (operation == 4) {
                                lease = pool.claimMatching(entry -> entry.getAllocatedObject().id % 2 == workerId % 2,
                                        ClaimOptions.withTimeout(5, MILLISECONDS));
                            } else if (operation == 5) {
                                lease = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
                            } else {
                                lease = pool.claim(20, MILLISECONDS);
                            }
                            if (lease == null) {
                                timedOut.incrementAndGet();
                            } else {
                                useAndReturn(pool, lease, retirement, successful);
                            }
                            assertMetrics(pool.getPoolMetrics());
                        } catch (CancellationException expected) {
                            assertThat(control.isCancellationRequested()).isTrue();
                            cancelled.incrementAndGet();
                        } catch (IllegalStateException | InterruptedException failure) {
                            if (!stopping.get()) { throw failure; }
                            break;
                        } finally {
                            if (cancellation != null) { cancellation.cancel(false); }
                            completed.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            if (shutdownDuringLoad) {
                await("workers made progress before shutdown", () -> completed.get() >= workers * 3);
                stopping.set(true);
                pool.shutdown();
            }
            for (Future<?> job : jobs) { job.get(90, SECONDS); }
        } finally {
            stopping.set(true);
            start.countDown();
            executor.shutdownNow();
            canceller.shutdownNow();
            try {
                assertThat(executor.awaitTermination(10, SECONDS)).as("claim workers terminated").isTrue();
                assertThat(canceller.awaitTermination(5, SECONDS)).as("canceller terminated").isTrue();
            } finally {
                pool.shutdown().get(10, SECONDS);
            }
        }
        await("pool threads terminated", () -> poolThreads.stream().noneMatch(Thread::isAlive));
        assertThat(asynchronousFailures).as("background and lifecycle failures, seed %s", seed).isEmpty();
        assertThat(successful.get()).isPositive();
        if (!shutdownDuringLoad) {
            assertThat(cancelled.get()).isPositive();
            assertThat(timedOut.get()).isPositive();
        }
        assertThat(allocator.created).isNotEmpty();
        for (Resource resource : allocator.created.values()) {
            assertThat(resource.inUse.get()).as("resource %s still owned", resource.id).isFalse();
            assertThat(resource.disposals.get()).as("resource %s disposed exactly once", resource.id).isEqualTo(1);
        }
        final PoolMetrics finalMetrics = pool.getPoolMetrics();
        assertThat(finalMetrics.getCurrentlyAllocated()).isZero();
        assertThat(finalMetrics.getCurrentlyClaimed()).isZero();
        assertThat(finalMetrics.getCurrentlyWaitingCount()).isZero();
        assertThat(finalMetrics.getTotalAllocated()).isEqualTo(allocator.created.size());
        assertThat(finalMetrics.getTotalClaimed()).isEqualTo(successful.get());
        System.out.printf("stress completed=%d claimed=%d cancelled=%d timedOut=%d resourcesDisposed=%d%n",
                completed.get(), successful.get(), cancelled.get(), timedOut.get(), allocator.created.size());
    }

    private static void useAndReturn(final GenericObjectPool<Resource> pool, final PoolableObject<Resource> lease,
            final int retirement, final AtomicInteger successful) {
        final Resource resource = lease.getAllocatedObject();
        assertThat(resource.inUse.compareAndSet(false, true)).as("exclusive owner of %s", resource.id).isTrue();
        try {
            assertThat(resource.disposals.get()).isZero();
            final long expected = ++resource.value;
            Thread.yield();
            assertThat(resource.value).as("borrower state survived, resource %s", resource.id).isEqualTo(expected);
            assertThat(resource.disposals.get()).isZero();
            assertMetrics(pool.getPoolMetrics());
            if (retirement == 1) { resource.retire = true; }
            successful.incrementAndGet();
        } finally {
            resource.inUse.set(false);
            if (retirement == 0) { lease.invalidate(); } else { lease.release(); }
        }
    }

    private static void assertMetrics(final PoolMetrics metrics) {
        assertThat(metrics.getCurrentlyAllocated()).isBetween(0, 4);
        assertThat(metrics.getCurrentlyClaimed()).isBetween(0, metrics.getCurrentlyAllocated());
        assertThat(metrics.getCurrentlyWaitingCount()).isNotNegative();
    }

    private static final class Resource {
        private final int id;
        private final AtomicBoolean inUse = new AtomicBoolean();
        private final AtomicInteger disposals = new AtomicInteger();
        private volatile boolean retire;
        private long value;

        private Resource(final int id) { this.id = id; }
    }

    private static final class TrackingAllocator extends Allocator<Resource> {
        private final Map<Integer, Resource> created = new ConcurrentHashMap<>();
        private final AtomicInteger next = new AtomicInteger();
        private final AtomicInteger preparationCallbacks = new AtomicInteger();
        private final Queue<Throwable> failures;

        private TrackingAllocator(final Queue<Throwable> failures) { this.failures = failures; }

        @Override public Resource allocate() {
            enter();
            try {
                final Resource resource = new Resource(next.incrementAndGet());
                created.put(resource.id, resource);
                Thread.yield();
                return resource;
            } finally { preparationCallbacks.decrementAndGet(); }
        }

        @Override public void allocateForReuse(final Resource resource) { prepare(resource); }
        @Override public void deallocateForReuse(final Resource resource) { prepare(resource); }

        private void prepare(final Resource resource) {
            enter();
            try {
                check(!resource.inUse.get() && resource.disposals.get() == 0, "preparation overlaps ownership or disposal");
                Thread.yield();
            } finally { preparationCallbacks.decrementAndGet(); }
        }

        private void enter() {
            check(preparationCallbacks.incrementAndGet() == 1, "allocator preparation callbacks overlap");
        }

        @Override public void deallocate(final Resource resource) {
            check(!resource.inUse.get(), "disposed a resource with an active owner");
            check(resource.disposals.incrementAndGet() == 1, "duplicate disposal");
        }

        private void check(final boolean valid, final String message) {
            if (!valid) {
                final AssertionError failure = new AssertionError(message);
                failures.add(failure); // Pool-owned cleanup catches errors; they must still fail this test.
                throw failure;
            }
        }
    }
}
