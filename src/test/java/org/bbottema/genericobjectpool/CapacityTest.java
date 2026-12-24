package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

class CapacityTest {
    @Test
    void checkingCapacityDoesNotWaitForAnotherCallersMatchingPredicate() throws Exception {
        final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
                .maxPoolsize(1).corePoolsize(0).build(), new Allocator<Integer>() {
            @Override public Integer allocate() { return 1; }
        });
        final CountDownLatch matching = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            pool.claim().release();
            final Future<PoolableObject<Integer>> claim = callers.submit(() -> pool.claimMatching(candidate -> {
                matching.countDown();
                try {
                    assertThat(resume.await(5, SECONDS)).isTrue();
                    return true;
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }, 10, SECONDS));
            try {
                assertThat(matching.await(2, SECONDS)).isTrue();
                assertThat(callers.submit(pool::hasCapacity).get(2, SECONDS)).isTrue();
            } finally {
                resume.countDown();
                final PoolableObject<Integer> held = claim.get(2, SECONDS);
                assertThat(pool.hasCapacity()).isFalse();
                held.release();
            }
            assertThat(pool.hasCapacity()).isTrue();
        } finally {
            callers.shutdownNow();
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void failedAllocationAndOrdinaryReleaseBothRestoreCapacity() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
                .maxPoolsize(1).corePoolsize(0).build(), new Allocator<Integer>() {
            @Override public Integer allocate() {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("offline");
                }
                return 1;
            }
        });
        final AtomicInteger returns = new AtomicInteger();
        try (CapacitySubscription ignored = pool.onCapacityChange(() -> {
            if (pool.hasCapacity()) { returns.incrementAndGet(); }
        })) {
            org.assertj.core.api.Assertions.assertThatThrownBy(pool::claim).isInstanceOf(IllegalStateException.class);
            assertThat(returns.get()).isOne();
            final PoolableObject<Integer> resource = pool.claimIfAvailable();
            assertThat(resource).isNotNull();
            resource.release();
            assertThat(returns.get()).isEqualTo(2);
        } finally {
            pool.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void pendingAllocationOccupiesTheLastPlaceAndInvalidationReturnsIt() throws Exception {
        final CountDownLatch allocating = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
                .maxPoolsize(1).corePoolsize(0).build(), new Allocator<Integer>() {
            @Override public Integer allocate() {
                allocating.countDown();
                try {
                    assertThat(finish.await(5, SECONDS)).isTrue();
                    return 1;
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
        });
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicInteger signals = new AtomicInteger();
        try {
            final AtomicInteger openings = new AtomicInteger();
            try (AutoCloseable ignored = pool.onCapacityChange(signals::incrementAndGet);
                 AutoCloseable opening = pool.onCapacityAvailable(openings::incrementAndGet)) {
                assertThat(pool.hasCapacity()).isTrue();
                assertThat(allocating.getCount()).isOne();
                final Future<PoolableObject<Integer>> claim = worker.submit(() -> pool.claim());
                assertThat(allocating.await(3, SECONDS)).isTrue();
                assertThat(pool.hasCapacity()).isFalse();
                assertThat(openings.get()).isZero();
                assertThat(pool.claimIfAvailable(ClaimOptions.withoutTimeout().start())).isNull();
                finish.countDown();
                claim.get(3, SECONDS).invalidate();
                assertThat(pool.hasCapacity()).isTrue();
                assertThat(signals.get()).isEqualTo(2);
                assertThat(openings.get()).isOne();
            }
            pool.claim().release();
            assertThat(signals.get()).isEqualTo(2);
        } finally {
            finish.countDown();
            worker.shutdownNow();
            pool.shutdown().get(5, SECONDS);
        }
        assertThat(pool.hasCapacity()).isFalse();
    }
}
