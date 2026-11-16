package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.bbottema.genericobjectpool.PoolTestResources.await;
import static org.bbottema.genericobjectpool.PoolTestResources.result;

class LifecycleRaceTest {
    private final PoolTestResources resources = new PoolTestResources();

    @AfterEach void close() throws Exception {
        resources.close();
    }

    @Test
    void invalidationDuringReleaseRetiresTheResourceWithoutShuttingDown() throws Exception {
        final CountDownLatch releasing = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger disposed = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();
        final GenericObjectPool<Integer> pool = pool(new Allocator<Integer>() {
            @Override public Integer allocate() { return 1; }
            @Override public void deallocateForReuse(final Integer value) {
                releases.incrementAndGet();
                releasing.countDown();
                awaitLatch(finish);
            }
            @Override public void deallocate(final Integer value) { disposed.incrementAndGet(); }
        });
        final PoolableObject<Integer> lease = resources.remember(pool.claim());
        try {
            final Future<?> release = resources.workers.submit(lease::release);
            awaitLatch(releasing);
            // A duplicate release must not run a second callback, even while the first is blocked.
            result(resources.workers.submit(lease::release));
            lease.invalidate();
            lease.invalidate();
            assertThat(lease.getDisposalCompletion().toCompletableFuture()).isNotDone();
            finish.countDown();
            result(release);
            result(lease.getDisposalCompletion().toCompletableFuture());
            assertThat(disposed.get()).isEqualTo(1);
            assertThat(releases.get()).isEqualTo(1);
            assertThat(pool.getPoolMetrics().getCurrentlyClaimed()).isZero();
            assertThat(pool.getCurrentlyAllocated()).isZero();
            assertThat(resources.remember(pool.claim())).isNotSameAs(lease);
        } finally {
            finish.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidationDuringReuseCannotHandOffTheInvalidatedObject(final boolean controlled) throws Exception {
        final CountDownLatch preparing = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger disposed = new AtomicInteger();
        final GenericObjectPool<Integer> pool = pool(new Allocator<Integer>() {
            @Override public Integer allocate() { return 1; }
            @Override public void allocateForReuse(final Integer value) {
                preparing.countDown();
                awaitLatch(finish);
            }
            @Override public void deallocate(final Integer value) { disposed.incrementAndGet(); }
        });
        final PoolableObject<Integer> lease = resources.remember(pool.claim());
        lease.release();
        try {
            final Future<?> claim = resources.workers.submit(() -> controlled
                    ? pool.claim(ClaimOptions.withTimeout(5, SECONDS)) : pool.claim(5, SECONDS));
            awaitLatch(preparing);
            lease.invalidate();
            finish.countDown();
            assertThatThrownBy(() -> result(claim)).hasCauseInstanceOf(IllegalStateException.class);
            result(lease.getDisposalCompletion().toCompletableFuture());
            assertThat(disposed.get()).isEqualTo(1);
            assertThat(pool.getCurrentlyAllocated()).isZero();
            assertThat(resources.remember(pool.claim())).isNotSameAs(lease);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void shutdownIncludesALateBackgroundAllocationAndStopsEveryPoolThread() throws Exception {
        final CountDownLatch allocating = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger disposed = new AtomicInteger();
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
                .corePoolsize(1).maxPoolsize(1).threadFactory(task -> {
                    final Thread thread = new Thread(task);
                    threads.add(thread);
                    return thread;
                }).build(), new Allocator<Integer>() {
                    @Override public Integer allocate() {
                        allocating.countDown();
                        awaitLatch(finish);
                        return 1;
                    }
                    @Override public void deallocate(final Integer value) { disposed.incrementAndGet(); }
                });
        try {
            awaitLatch(allocating);
            final Future<Void> shutdown = pool.shutdown();
            assertThatThrownBy(() -> shutdown.get(100, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            finish.countDown();
            result(shutdown);
            assertThat(disposed.get()).isEqualTo(1);
            assertThat(pool.getCurrentlyAllocated()).isZero();
            await("all pool-owned threads exited", () -> threads.stream().noneMatch(Thread::isAlive));
        } finally {
            finish.countDown();
        }
    }

    @Test
    void aClaimRacingAnExpiryPassReceivesAReplacement() throws Exception {
        final CountDownLatch inspecting = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicBoolean expire = new AtomicBoolean();
        final AtomicInteger created = new AtomicInteger();
        final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder().maxPoolsize(1)
                .expirationPolicy(entry -> {
                    if (!expire.get() || entry.getAllocatedObject() != 1) { return false; }
                    inspecting.countDown();
                    awaitLatch(finish);
                    return true;
                }).build(), new Allocator<Integer>() {
                    @Override public Integer allocate() { return created.incrementAndGet(); }
                });
        final PoolableObject<Integer> original = resources.remember(pool.claim());
        original.release();
        try {
            expire.set(true);
            awaitLatch(inspecting);
            final Future<PoolableObject<Integer>> claim = resources.workers.submit(() -> resources.remember(pool.claim()));
            assertThatThrownBy(() -> claim.get(100, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            finish.countDown();
            final PoolableObject<Integer> replacement = result(claim);
            assertThat(replacement).isNotSameAs(original);
            assertThat(replacement.getAllocatedObject()).isEqualTo(2);
            result(original.getDisposalCompletion().toCompletableFuture());
            assertThat(pool.getCurrentlyAllocated()).isEqualTo(1);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void closingACancellationRegistrationWaitsForItsRunningHandler() throws Exception {
        final ClaimControl control = new ClaimControl();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final CancellationRegistration registration = control.register(() -> {
            entered.countDown();
            awaitLatch(finish);
            calls.incrementAndGet();
        });
        try {
            final Future<?> cancellation = resources.workers.submit(control::requestCancellation);
            awaitLatch(entered);
            final CountDownLatch closingStarted = new CountDownLatch(1);
            final Future<?> closing = resources.workers.submit(() -> {
                closingStarted.countDown();
                registration.close();
            });
            awaitLatch(closingStarted);
            assertThatThrownBy(() -> closing.get(100, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            finish.countDown();
            result(cancellation);
            result(closing);
            control.requestCancellation();
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            finish.countDown();
            registration.close();
        }
    }

    @Test
    void registeringWhileCancellationIsRequestedNeverLosesOrDuplicatesAHandler() throws Exception {
        for (int round = 0; round < 100; round++) {
            final ClaimControl control = new ClaimControl();
            final AtomicInteger calls = new AtomicInteger();
            final CyclicBarrier start = new CyclicBarrier(2);
            final Future<CancellationRegistration> registration = resources.workers.submit(() -> {
                start.await(5, SECONDS);
                return control.register(calls::incrementAndGet);
            });
            start.await(5, SECONDS);
            control.requestCancellation();
            result(registration).close();
            assertThat(calls.get()).as("handler calls in round %s", round).isEqualTo(1);
        }
    }

    private GenericObjectPool<Integer> pool(final Allocator<Integer> allocator) {
        return resources.pool(PoolConfig.<Integer>builder().maxPoolsize(1).build(), allocator);
    }

    private static void awaitLatch(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, SECONDS)).as("test latch released").isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
