package org.bbottema.genericobjectpool.expirypolicies;

import org.bbottema.genericobjectpool.ExpirationPolicy;
import org.bbottema.genericobjectpool.PoolableObject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpreadedTimeoutExpirationPolicyTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void samplesWithinConvertedBoundsAndKeepsOneThresholdPerObject(final boolean creation) {
        final SpreadedTimeoutExpirationPolicy<Integer> policy = policy(creation, 1, 2, SECONDS);
        for (int sample = 0; sample < 100; sample++) {
            final Map<ExpirationPolicy, Long> expiries = new HashMap<>();
            final PoolableObject<Integer> object = object(expiries);
            assertThat(policy.hasExpired(object)).isFalse();
            final long threshold = expiries.get(policy);
            assertThat(threshold).isGreaterThanOrEqualTo(1000).isLessThan(2000);
            for (int check = 0; check < 10; check++) {
                assertThat(policy.hasExpired(object)).isFalse();
                assertThat(expiries).containsOnlyKeys(policy).containsEntry(policy, threshold);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiresAtTheCachedThresholdUsingOnlyItsOwnAge(final boolean creation) {
        final SpreadedTimeoutExpirationPolicy<Integer> policy = policy(creation, 50, 100, MILLISECONDS);
        final Map<ExpirationPolicy, Long> expiries = new HashMap<>();
        expiries.put(policy, 75L);
        final PoolableObject<Integer> object = object(expiries);
        if (creation) {
            when(object.allocationAgeMs()).thenReturn(Long.MAX_VALUE);
            when(object.ageMs()).thenReturn(74L, 75L, 76L);
        } else {
            when(object.ageMs()).thenReturn(Long.MAX_VALUE);
            when(object.allocationAgeMs()).thenReturn(74L, 75L, 76L);
        }
        assertThat(policy.hasExpired(object)).isFalse();
        assertThat(policy.hasExpired(object)).isTrue();
        assertThat(policy.hasExpired(object)).isTrue();
        assertThat(expiries).containsEntry(policy, 75L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsInvalidBounds(final boolean creation) {
        assertThatThrownBy(() -> policy(creation, 0, 2, MILLISECONDS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy(creation, 2, 2, MILLISECONDS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy(creation, 3, 2, MILLISECONDS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy(creation, 1, 2, null)).isInstanceOf(NullPointerException.class);
    }

    private static SpreadedTimeoutExpirationPolicy<Integer> policy(final boolean creation, final long lower,
            final long upper, final java.util.concurrent.TimeUnit unit) {
        return creation ? new SpreadedTimeoutSinceCreationExpirationPolicy<>(lower, upper, unit)
                : new SpreadedTimeoutSinceLastAllocationExpirationPolicy<>(lower, upper, unit);
    }

    @SuppressWarnings("unchecked")
    private static PoolableObject<Integer> object(final Map<ExpirationPolicy, Long> expiries) {
        final PoolableObject<Integer> object = mock(PoolableObject.class);
        when(object.getExpiriesMs()).thenReturn(expiries);
        return object;
    }
}
