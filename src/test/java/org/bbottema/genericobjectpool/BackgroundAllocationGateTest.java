package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.bbottema.genericobjectpool.PoolTestResources.await;

class BackgroundAllocationGateTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void maintenanceSkipsPermissionWhenCoreDemandIsSatisfied(final int core) throws Exception {
        final CountDownLatch unexpected = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final GateAllocator allocator = new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                if (calls.incrementAndGet() > 2 * core) {
                    unexpected.countDown();
                }
                return true;
            }
        };
        final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
                .corePoolsize(core).maxPoolsize(1).build(), allocator);
        try {
            await("core filled", () -> pool.getPoolMetrics().getCurrentlyAllocated() == core);
            assertThat(unexpected.await(200, MILLISECONDS)).isFalse();
            assertThat(calls).hasValue(2 * core);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void pendingForegroundAllocationCoversCoreDemandUntilPublication() throws Exception {
        final CountDownLatch firstCheck = new CountDownLatch(1);
        final CountDownLatch allocationStarted = new CountDownLatch(1);
        final CountDownLatch allowPublication = new CountDownLatch(1);
        final CountDownLatch checkedAgain = new CountDownLatch(1);
        final AtomicInteger checks = new AtomicInteger();
        final GateAllocator allocator = new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                if (checks.incrementAndGet() == 1) {
                    firstCheck.countDown();
                    awaitSignal(allocationStarted);
                } else {
                    checkedAgain.countDown();
                }
                return false;
            }

            @Override public Integer allocate() {
                allocationStarted.countDown();
                awaitSignal(allowPublication);
                return super.allocate();
            }
        };
        try (PoolTestResources resources = new PoolTestResources()) {
            final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
                    .corePoolsize(1).maxPoolsize(1).build(), allocator);
            try {
                assertThat(firstCheck.await(5, SECONDS)).isTrue();
                final Future<PoolableObject<Integer>> claim =
                        resources.workers.submit(() -> resources.remember(pool.claim()));
                assertThat(allocationStarted.await(5, SECONDS)).isTrue();
                assertThat(pool.hasCapacity()).isFalse();
                assertThat(pool.getPoolMetrics().getCurrentlyAllocated()).isZero();
                assertThat(checkedAgain.await(200, MILLISECONDS)).isFalse();
                allowPublication.countDown();
                assertThat(PoolTestResources.result(claim)).isNotNull();
                assertThat(allocator.allocations).hasValue(1);
                assertThat(checks).hasValue(1);
            } finally {
                allowPublication.countDown();
                allocationStarted.countDown();
            }
        }
    }

    private static void awaitSignal(final CountDownLatch signal) {
        try {
            assertThat(signal.await(5, SECONDS)).isTrue();
        } catch (InterruptedException stopped) {
            throw new AssertionError(stopped);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aForegroundClaimCanFillTheGapWhilePermissionIsPending(final boolean allowed) throws Exception {
        final CountDownLatch checking = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger checks = new AtomicInteger();
        final GateAllocator allocator = new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                checks.incrementAndGet();
                checking.countDown();
                awaitSignal(finish);
                return allowed;
            }
        };
        final GenericObjectPool<Integer> pool = pool(allocator);
        try {
            assertThat(checking.await(5, SECONDS)).isTrue();
            final PoolableObject<Integer> claim = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
            assertThat(claim).isNotNull();
            claim.release();
            finish.countDown();
            claimAgain(pool, claim);
            assertThat(allocator.allocations).hasValue(1);
        } finally {
            finish.countDown();
            pool.shutdown().get(5, SECONDS);
        }
        assertThat(checks).hasValue(1);
    }

    private static void claimAgain(final GenericObjectPool<Integer> pool, final PoolableObject<Integer> original) throws Exception {
        final PoolableObject<Integer> claim = pool.claim(ClaimOptions.withTimeout(1, SECONDS));
        assertThat(claim).isSameAs(original);
        claim.release();
    }

    @Test
    void aFailedFinalCheckReturnsCapacityAndTheNextReplenishmentCanSucceed() throws Exception {
        final AtomicInteger checks = new AtomicInteger();
        final GateAllocator allocator = new GateAllocator() {
            @Override public boolean isBackgroundAllocationAllowed() {
                if (checks.incrementAndGet() == 2) {
                    throw new IllegalStateException("Application is starting");
                }
                return true;
            }
        };
        final GenericObjectPool<Integer> pool = pool(allocator);
        try {
            await("replenished after failed check", () -> pool.getPoolMetrics().getCurrentlyAllocated() == 1);
            assertThat(allocator.allocations).hasValue(1);
            assertThat(checks.get()).isGreaterThanOrEqualTo(4);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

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
