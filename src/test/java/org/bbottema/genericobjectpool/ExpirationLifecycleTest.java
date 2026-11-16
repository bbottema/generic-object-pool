package org.bbottema.genericobjectpool;

import org.bbottema.genericobjectpool.expirypolicies.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.bbottema.genericobjectpool.PoolTestResources.result;

class ExpirationLifecycleTest {
    private final PoolTestResources resources = new PoolTestResources();

    @AfterEach void close() throws Exception {
        resources.close();
    }

    static Stream<ExpirationPolicy<Integer>> timeoutPolicies() {
        return Stream.of(new TimeoutSinceCreationExpirationPolicy<>(30, MILLISECONDS),
                new TimeoutSinceLastAllocationExpirationPolicy<>(30, MILLISECONDS),
                new SpreadedTimeoutSinceCreationExpirationPolicy<>(20, 40, MILLISECONDS),
                new SpreadedTimeoutSinceLastAllocationExpirationPolicy<>(20, 40, MILLISECONDS));
    }

    @ParameterizedTest
    @MethodSource("timeoutPolicies")
    void availableObjectsAreActuallyDisposedByEachTimeoutPolicy(final ExpirationPolicy<Integer> policy) throws Exception {
        final RecordingAllocator allocator = new RecordingAllocator();
        final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
                .maxPoolsize(1).expirationPolicy(policy).build(), allocator);
        final PoolableObject<Integer> lease = resources.remember(pool.claim());
        final int value = lease.getAllocatedObject();
        lease.release();

        result(lease.getDisposalCompletion().toCompletableFuture());
        assertThat(allocator.disposals.get(value).get()).isEqualTo(1);
        assertThat(pool.getCurrentlyAllocated()).isZero();
        assertThatThrownBy(lease::getAllocatedObject).isInstanceOf(IllegalStateException.class);
        assertThat(resources.remember(pool.claim()).getAllocatedObject()).isNotEqualTo(value);
    }

    @Test
    void expiryReplenishesTheCoreAndDoesNotResurrectTheRetiredObject() throws Exception {
        final AtomicBoolean expire = new AtomicBoolean();
        final RecordingAllocator allocator = new RecordingAllocator();
        final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
                .corePoolsize(1).maxPoolsize(1)
                .expirationPolicy(entry -> expire.get() && entry.getAllocatedObject() == 1).build(), allocator);
        final PoolableObject<Integer> original = resources.remember(pool.claim());
        original.release();
        expire.set(true);
        result(original.getDisposalCompletion().toCompletableFuture());

        // A matching claim cannot allocate: success proves background replenishment, not caller allocation.
        final PoolableObject<Integer> replacement = resources.remember(pool.claimMatching(entry -> true, 5, SECONDS));
        assertThat(replacement).isNotNull().isNotSameAs(original);
        assertThat(replacement.getAllocatedObject()).isEqualTo(2);
        original.release();
        original.invalidate();
        assertThat(allocator.disposals.get(1).get()).isEqualTo(1);
        assertThat(pool.getPoolMetrics().getCurrentlyClaimed()).isEqualTo(1);
    }

    @Test
    void anExpiryPassDisposesAvailableObjectsButLeavesBorrowersAloneUntilRelease() throws Exception {
        final AtomicBoolean expire = new AtomicBoolean();
        final RecordingAllocator allocator = new RecordingAllocator();
        final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
                .maxPoolsize(2).expirationPolicy(entry -> expire.get()).build(), allocator);
        final PoolableObject<Integer> held = resources.remember(pool.claim());
        final PoolableObject<Integer> available = resources.remember(pool.claim());
        available.release();
        expire.set(true);
        result(available.getDisposalCompletion().toCompletableFuture());

        // The other object's disposal proves a real expiry pass occurred while this one was claimed.
        assertThat(held.getDisposalCompletion().toCompletableFuture()).isNotDone();
        assertThat(held.getAllocatedObject()).isEqualTo(1);
        assertThat(pool.getPoolMetrics().getCurrentlyClaimed()).isEqualTo(1);
        held.release();
        result(held.getDisposalCompletion().toCompletableFuture());
        assertThat(allocator.disposals.get(1).get()).isEqualTo(1);
        assertThat(pool.getCurrentlyAllocated()).isZero();
    }

    private static class RecordingAllocator extends Allocator<Integer> {
        private final AtomicInteger next = new AtomicInteger();
        private final Map<Integer, AtomicInteger> disposals = new ConcurrentHashMap<>();

        @Override public Integer allocate() {
            final int value = next.incrementAndGet();
            disposals.put(value, new AtomicInteger());
            return value;
        }

        @Override public void deallocate(final Integer value) {
            disposals.get(value).incrementAndGet();
        }
    }
}
