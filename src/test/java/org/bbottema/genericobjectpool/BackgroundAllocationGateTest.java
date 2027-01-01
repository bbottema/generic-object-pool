package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.bbottema.genericobjectpool.PoolTestResources.await;

class BackgroundAllocationGateTest {
    @Test
    void deferredBackgroundWorkDoesNotReserveCapacityOrPreventExplicitClaims() throws Exception {
        final GateAllocator allocator = new GateAllocator();
        final GenericObjectPool<Integer> pool = pool(allocator);
        try {
            assertThat(allocator.checked.await(5, SECONDS)).isTrue();
            assertThat(pool.getPoolMetrics().getCurrentlyAllocated()).isZero();
            final PoolableObject<Integer> claimed = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
            assertThat(claimed).isNotNull();
            assertThat(allocator.allocations.get()).isEqualTo(1);
            claimed.release();
            final PoolableObject<Integer> reused = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
            assertThat(reused).isSameAs(claimed);
            reused.release();
            assertThat(allocator.allocations.get()).isEqualTo(1);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void allowingBackgroundWorkResumesExistingMaintenanceWorker() throws Exception {
        final GateAllocator allocator = new GateAllocator();
        final GenericObjectPool<Integer> pool = pool(allocator);
        try {
            assertThat(allocator.checked.await(5, SECONDS)).isTrue();
            allocator.allowed.set(true);
            await("core replenished", () -> pool.getPoolMetrics().getCurrentlyAllocated() == 1);
            allocator.allowed.set(false);
            final PoolableObject<Integer> resource = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
            assertThat(resource).isNotNull();
            resource.release();
            assertThat(allocator.allocations.get()).isEqualTo(1);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void permissionIsRecheckedAfterReservingAndDecliningReleasesTheReservation() throws Exception {
        final AtomicInteger checks = new AtomicInteger();
        final GateAllocator allocator = new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                return checks.incrementAndGet() == 1;
            }
        };
        final GenericObjectPool<Integer> pool = pool(allocator);
        try {
            await("second gate check", () -> checks.get() >= 2);
            final PoolableObject<Integer> claimed = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
            assertThat(claimed).isNotNull();
            assertThat(allocator.allocations.get()).isEqualTo(1);
            claimed.release();
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void zeroCoreSizeDoesNotAskPermission() throws Exception {
        final GateAllocator allocator = new GateAllocator();
        final AtomicReference<Thread> worker = new AtomicReference<>();
        final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
                .corePoolsize(0).maxPoolsize(1).threadFactory(task -> {
                    final Thread thread = new Thread(task);
                    worker.compareAndSet(null, thread);
                    return thread;
                }).build(), allocator);
        try {
            // Wait for the maintenance worker to reach its post-pass sleep.
            await("maintenance pass", () -> worker.get().getState() == Thread.State.TIMED_WAITING);
            assertThat(allocator.checked.getCount()).isEqualTo(1);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void fullCoreSizeDoesNotAskPermissionAgain() throws Exception {
        final AtomicInteger checks = new AtomicInteger();
        final CountDownLatch unexpectedCheck = new CountDownLatch(1);
        final GenericObjectPool<Integer> pool = pool(new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                if (checks.incrementAndGet() > 2) {
                    unexpectedCheck.countDown();
                }
                return true;
            }
        });
        try {
            await("core replenished", () -> pool.getPoolMetrics().getCurrentlyAllocated() == 1);
            assertThat(unexpectedCheck.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isFalse();
            assertThat(checks).hasValue(2);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void foregroundPendingAllocationFillsCoreDemandWhileGateIsBeingChecked() throws Exception {
        final CountDownLatch checking = new CountDownLatch(1);
        final CountDownLatch finishCheck = new CountDownLatch(1);
        final CountDownLatch allocating = new CountDownLatch(1);
        final CountDownLatch finishAllocation = new CountDownLatch(1);
        final AtomicInteger checks = new AtomicInteger();
        final CountDownLatch unexpectedCheck = new CountDownLatch(1);
        try (PoolTestResources resources = new PoolTestResources()) {
            final GenericObjectPool<Integer> pool = resources.pool(
                    PoolConfig.<Integer>builder().corePoolsize(1).maxPoolsize(2).build(), new Allocator<Integer>() {
                        @Override public boolean isBackgroundAllocationAllowed() {
                            if (checks.incrementAndGet() == 1) {
                                checking.countDown();
                                waitFor(finishCheck);
                            } else {
                                unexpectedCheck.countDown();
                            }
                            return true;
                        }

                        @Override public Integer allocate() {
                            allocating.countDown();
                            waitFor(finishAllocation);
                            return 1;
                        }
                    });
            try {
                assertThat(checking.await(5, SECONDS)).isTrue();
                final Future<PoolableObject<Integer>> claim = resources.workers.submit(() -> resources.remember(pool.claim()));
                assertThat(allocating.await(5, SECONDS)).isTrue();
                finishCheck.countDown();
                assertThat(unexpectedCheck.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isFalse();
                finishAllocation.countDown();
                assertThat(claim.get(5, SECONDS)).isNotNull();
                assertThat(pool.getPoolMetrics().getCurrentlyAllocated()).isEqualTo(1);
            } finally {
                finishCheck.countDown();
                finishAllocation.countDown();
            }
        }
    }

    private static void waitFor(final CountDownLatch latch) {
        try {
            if (!latch.await(5, SECONDS)) {
                throw new AssertionError("timed out waiting for test");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static GenericObjectPool<Integer> pool(final Allocator<Integer> allocator) {
        return new GenericObjectPool<>(PoolConfig.<Integer>builder().corePoolsize(1).maxPoolsize(1).build(), allocator);
    }

    private static class GateAllocator extends Allocator<Integer> {
        private final AtomicBoolean allowed = new AtomicBoolean();
        private final AtomicInteger allocations = new AtomicInteger();
        private final CountDownLatch checked = new CountDownLatch(1);

        @Override public boolean isBackgroundAllocationAllowed() {
            checked.countDown();
            return allowed.get();
        }

        @Override public Integer allocate() {
            return allocations.incrementAndGet();
        }
    }
}
