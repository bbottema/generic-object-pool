package org.bbottema.genericobjectpool;

import lombok.AccessLevel;
import lombok.Builder;

import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;

/**
 * Immutable, reusable settings for opt-in acquisition. The timeout covers this claim, including lock waiting and
 * preparation; non-cooperative callbacks and required cleanup may delay its return beyond that budget.
 * A retained {@link ClaimControl} remains live rather than being copied as a snapshot.
 *
 * @since 2.5.0
 */
public final class ClaimOptions {
	private final long timeoutNanos;
	private final ClaimControl claimControl;
	private final Runnable capacityWait;

	@Builder(access = AccessLevel.PRIVATE, toBuilder = true)
	private ClaimOptions(final long timeoutNanos, final ClaimControl claimControl, final Runnable capacityWait) {
		this.timeoutNanos = timeoutNanos;
		this.claimControl = claimControl;
		this.capacityWait = capacityWait;
	}

	/** Creates settings with a non-negative total acquisition budget; zero never starts preparation. */
	public static ClaimOptions withTimeout(final long duration, final TimeUnit unit) {
		if (duration < 0) {
			throw new IllegalArgumentException("Claim timeout must not be negative");
		}
		return builder()
				.timeoutNanos(requireNonNull(unit, "unit").toNanos(duration))
				.build();
	}

	/** Creates settings with no time limit; a claim control can still cancel the acquisition. */
	public static ClaimOptions withoutTimeout() {
		return builder()
				.timeoutNanos(Long.MAX_VALUE)
				.build();
	}

	/** Returns new settings using this control; neither object requests cancellation merely by being configured. */
	public ClaimOptions withClaimControl(final ClaimControl control) {
		return toBuilder()
				.claimControl(requireNonNull(control, "control"))
				.build();
	}

	/**
	 * Find out when a claim actually has to wait for capacity. The action runs on the claiming thread
	 * outside pool locks. It can run again after a wake-up if another borrower won the race.
	 * Keep it quick, as the timeout continues during the notification.
	 */
	public ClaimOptions onCapacityWait(final Runnable action) {
		return toBuilder()
				.capacityWait(requireNonNull(action, "action"))
				.build();
	}

	/**
	 * Starts one monotonic acquisition budget. Pool integrations call this before selection and pass the resulting
	 * context down without restarting it. Ordinary callers can pass these options directly to a pool's claim method.
	 */
	public AllocationContext start() {
		return AllocationContext.builder()
				.startedAtNanos(System.nanoTime())
				.timeoutNanos(timeoutNanos)
				.claimControl(claimControl)
				.capacityWait(capacityWait)
				.build();
	}
}
