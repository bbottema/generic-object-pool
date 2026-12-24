package org.bbottema.genericobjectpool;

import lombok.AccessLevel;
import lombok.Builder;
import org.bbottema.genericobjectpool.util.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static java.util.Objects.requireNonNull;

/**
 * Read-only cancellation state and remaining budget of one acquisition, shared through pool integration layers.
 * Allocators may observe a request and register a cooperative abort, but cannot request cancellation themselves.
 * They must apply the remaining budget to their own blocking work; this context cannot forcibly stop arbitrary code.
 * Do not reuse a started context for an independent claim; start reusable {@link ClaimOptions} again instead.
 *
 * @since 2.5.0
 */
public final class AllocationContext {
	private final long startedAtNanos;
	private final long timeoutNanos;
	private final ClaimControl claimControl;
	private final Object claimIdentity;
	private final Runnable capacityWait;
	private final boolean skipCapacityWait;
	private final List<CancellationRegistration> registrations = new ArrayList<>();
	private boolean handlersDetached;

	@Builder(access = AccessLevel.PACKAGE, toBuilder = true)
	private AllocationContext(final long startedAtNanos, final long timeoutNanos, final ClaimControl claimControl,
			final Object claimIdentity, final Runnable capacityWait, final boolean skipCapacityWait) {
		this.startedAtNanos = startedAtNanos;
		this.timeoutNanos = timeoutNanos;
		this.claimControl = claimControl;
		this.claimIdentity = claimIdentity != null
				? claimIdentity
				: new Object();
		this.capacityWait = capacityWait;
		this.skipCapacityWait = skipCapacityWait;
	}

	/**
	 * Identifies this one claim as it passes through pool integration layers. Use reference identity to associate
	 * callbacks with their caller; the object contains no resource, caller or cancellation state. Each
	 * {@link ClaimOptions#start()} creates a new identity, and {@link #limitedTo(Timeout)} preserves it.
	 *
	 * @return a non-null opaque identity, valid for the lifetime of this claim
	 * @since 2.6.0
	 */
	public Object getClaimIdentity() {
		return claimIdentity;
	}

	/** Integration hook for a cluster about to wait for any member. No allocator or pool lock may be held. */
	public void capacityWaitStarted() {
		if (capacityWait != null) {
			try {
				capacityWait.run();
			} catch (Throwable failure) {
				CallbackFailure.report(org.slf4j.LoggerFactory.getLogger(AllocationContext.class)::warn, "Capacity wait observation failed", failure);
			}
		}
	}

	/** Returns whether the caller requested cancellation, not whether cleanup is finished. */
	public boolean isCancellationRequested() {
		return claimControl != null && claimControl.isCancellationRequested();
	}

	/** Lets a cooperative allocator stop before another side effect when the caller no longer wants the resource. */
	public void throwIfCancellationRequested() {
		if (isCancellationRequested()) {
			throw new CancellationException("Resource claim cancellation requested");
		}
	}

	/** Returns the remaining monotonic budget, rounded down in the supplied unit; unlimited returns Long.MAX_VALUE. */
	public long getRemainingTime(final TimeUnit unit) {
		requireNonNull(unit, "unit");
		if (timeoutNanos == Long.MAX_VALUE) {
			return Long.MAX_VALUE;
		}
		final long elapsed = System.nanoTime() - startedAtNanos;
		return unit.convert(Math.max(0, timeoutNanos - elapsed), TimeUnit.NANOSECONDS);
	}

	/** Returns whether the acquisition budget has expired, independently of an explicit cancellation request. */
	public boolean isTimedOut() {
		return getRemainingTime(TimeUnit.NANOSECONDS) == 0;
	}

	/**
	 * Try once for a place while keeping time to prepare a resource. For example, a caller may prefer to
	 * try a different pool immediately if this one is full, yet allow two seconds to open a new connection.
	 * Use this before registering cancellation actions for the next layer of the claim.
	 *
	 * @return a context with the same claim identity, deadline and cancellation control
	 * @since 2.8.0
	 */
	public AllocationContext withoutCapacityWait() {
		return toBuilder().skipCapacityWait(true).build();
	}

	/**
	 * May this claim wait for another caller to return a resource? Pool integrations can check this before
	 * waiting for capacity. Lock acquisition, allocation and validation still use the remaining time budget.
	 *
	 * @see #withoutCapacityWait()
	 * @since 2.8.0
	 */
	public boolean isCapacityWaitAllowed() {
		return !skipCapacityWait;
	}

	/**
	 * Narrows this running budget using a configured pool limit, without resetting its original starting time.
	 * Integrations apply this before delegating to another pool, not after registering allocator callbacks.
	 */
	public AllocationContext limitedTo(final Timeout timeout) {
		requireNonNull(timeout, "timeout");
		final long limit = Math.max(0, timeout.getTimeUnit().toNanos(timeout.getDuration()));
		return toBuilder()
				.timeoutNanos(Math.min(timeoutNanos, limit))
				.build();
	}

	/**
	 * Registers a quick, non-blocking action for an explicit cancellation request. An earlier request invokes it
	 * immediately. Runtime exceptions are logged and ignored. Close the registration when its resource is no longer
	 * owned; the pool also detaches remaining handlers before handoff or failed-claim settlement.
	 * Deadline expiry is observed through the remaining budget, not by requesting cancellation of the caller's job.
	 */
	public CancellationRegistration onCancellation(final Runnable action) {
		requireNonNull(action, "action");
		synchronized (registrations) {
			if (handlersDetached) {
				throw new IllegalStateException("This acquisition has already finished preparing its resource");
			}
			final CancellationRegistration registration = claimControl == null ? () -> { } : claimControl.register(action);
			registrations.add(registration);
			return registration;
		}
	}

	void detachCancellationHandlers() {
		final List<CancellationRegistration> current;
		synchronized (registrations) {
			handlersDetached = true;
			current = new ArrayList<>(registrations);
			registrations.clear();
		}
		for (CancellationRegistration registration : current) {
			registration.close();
		}
	}

	boolean handOffIfActive(final Runnable handoff) {
		final BooleanSupplier complete = () -> {
			if (isTimedOut()) {
				return false;
			}
			handoff.run();
			return true;
		};
		return claimControl == null ? complete.getAsBoolean() : claimControl.handOffUnlessCancelled(complete);
	}
}
