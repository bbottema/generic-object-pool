package org.bbottema.genericobjectpool;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.bbottema.genericobjectpool.util.SleepUtil;
import org.bbottema.genericobjectpool.util.Timeout;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.LinkedList;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;
import static org.bbottema.genericobjectpool.util.ForeverTimeout.WAIT_FOREVER;

@Slf4j
public class GenericObjectPool<T> {

	private static final int DEALLOCATION_WAIT_MS = 100;

	@NotNull private final Lock claimLock = new ReentrantLock();
	// Keep existing allocators serialized, without holding up cancellation, metrics or pool bookkeeping.
	@NotNull private final Lock allocatorLock = new ReentrantLock();
	@NotNull private final Lock deallocateLock = new ReentrantLock();
	@NotNull private final LinkedList<PoolableObject<T>> available = new LinkedList<>();
	@NotNull private final LinkedList<PoolableObject<T>> waitingForDeallocation = new LinkedList<>();
	@NotNull private final LinkedList<ClaimAttempt> waitingClaims = new LinkedList<>();
	@NotNull private final Condition objectWaitingForDeallocation = deallocateLock.newCondition();

	@NotNull @Getter private final PoolConfig<T> poolConfig;
	@NotNull @Getter private final Allocator<T> allocator;
	private volatile boolean shutdownRequested;
	private volatile boolean allocatorStopped;
	private final CompletableFuture<Void> drained = new CompletableFuture<>();

	@NotNull private final AtomicLong totalAllocated = new AtomicLong();
	@NotNull private final AtomicLong totalClaimed = new AtomicLong();
	// All four counts below are protected by claimLock. Reservations consume capacity before allocation starts.
	private int currentlyAllocated;
	private int currentlyClaimed;
	private int pendingAllocations;
	private int pendingClaims;
	private final CopyOnWriteArrayList<Runnable> capacityListeners = new CopyOnWriteArrayList<>();
	private final CopyOnWriteArrayList<Runnable> openingListeners = new CopyOnWriteArrayList<>();
	// Written under claimLock when a transition commits. Selectors can read the last published
	// count without waiting for another caller's matching predicate to return.
	private volatile int lastCapacity;

	public GenericObjectPool(final PoolConfig<T> poolConfig, @NotNull final Allocator<T> allocator) {
		this.poolConfig = requireNonNull(poolConfig, "poolConfig");
		this.allocator = requireNonNull(allocator, "allocator");
		lastCapacity = poolConfig.getMaxPoolsize();
		startMaintenance();
	}

	// Either start both workers or release every started thread without touching the allocator.
	private void startMaintenance() {
		final CompletableFuture<Boolean> ready = new CompletableFuture<>();
		boolean started = false;
		try {
			final Thread allocatorThread = maintenanceWorker(ready, new AutoAllocator());
			final Thread disposalThread = maintenanceWorker(ready, new AutoDeallocator());
			allocatorThread.start();
			disposalThread.start();
			started = true;
		} finally {
			ready.complete(started);
		}
	}

	private Thread maintenanceWorker(final CompletableFuture<Boolean> ready, final Runnable work) {
		final Thread thread = poolConfig.getThreadFactory().newThread(() -> {
			if (ready.join()) {
				work.run();
			}
		});
		if (thread == null) {
			throw new IllegalStateException("The pool's ThreadFactory declined to create a maintenance worker");
		}
		return thread;
	}

	/**
	 * Can another caller take an idle object or start allocating one? This reads the last published capacity without waiting for a matching predicate.
	 * An allocation or a health check during the actual claim can still take time or fail.
	 */
	public boolean hasCapacity() {
		return !isShuttingDown() && lastCapacity > 0;
	}

	/**
	 * Wake a producer when the number of available places changes. Subscribe before checking initial capacity
	 * so a return between those steps cannot go unnoticed. Notifications can overlap or become stale.
	 * Keep the callback brief. It runs on the thread changing the pool, after releasing the claim lock.
	 *
	 * @return the subscription to close when the producer stops
	 */
	@NotNull
	public CapacitySubscription onCapacityChange(@NotNull final Runnable listener) {
		requireNonNull(listener, "listener");
		final Runnable registration = listener::run;
		capacityListeners.add(registration);
		return () -> capacityListeners.remove(registration);
	}

	/** Like {@link #onCapacityChange(Runnable)}, but only signals when more places become available. */
	@NotNull
	public CapacitySubscription onCapacityAvailable(@NotNull final Runnable listener) {
		requireNonNull(listener, "listener");
		final Runnable registration = listener::run;
		openingListeners.add(registration);
		return () -> openingListeners.remove(registration);
	}

	private int freePlaces() {
		return isShuttingDown() ? 0 : available.size() + (poolConfig.getMaxPoolsize() - currentlyAllocated - pendingAllocations);
	}

	private void unlockAndSignalCapacity() {
		final int capacity = freePlaces();
		final int previous = lastCapacity;
		lastCapacity = capacity;
		claimLock.unlock();
		if (capacity > previous) {
			notifyListeners(openingListeners);
		}
		if (capacity != previous) {
			notifyListeners(capacityListeners);
		}
	}

	private void notifyListeners(final CopyOnWriteArrayList<Runnable> listeners) {
		for (final Runnable listener : listeners) {
			try {
				listener.run();
			} catch (Throwable failure) {
				// Even an assertion in an observer must leave the current claim or final drain with its owner.
				CallbackFailure.report(log::warn, "A pool capacity listener failed", failure);
			}
		}
	}

	/**
	 * Try to borrow an object without waiting for another caller to return one. Use this when you can do
	 * other work if the pool is full, but need to know if opening or checking an object took too long.
	 * A free place can still require allocation or validation. Release or invalidate every object you receive.
	 * If cancellation wins while another caller is choosing an object, this claim leaves the idle objects alone.
	 *
	 * @return the borrowed object, or an empty result only when no place was available
	 * @throws TimeoutException if the acquisition budget expires before the object can be handed over
	 * @throws InterruptedException if interrupted
	 * @throws java.util.concurrent.CancellationException if cancelled
	 * @see #claimIfAvailable(AllocationContext)
	 */
	@NotNull
	public Optional<PoolableObject<T>> tryClaim(@NotNull final ClaimOptions options) throws InterruptedException, TimeoutException {
		return tryClaimWithContext(requireNonNull(options, "options").start());
	}

	/**
	 * Use an acquisition budget that started in another layer. The same cancellation and timeout rules as
	 * {@link #tryClaim(ClaimOptions)} apply, including time already spent before reaching this pool.
	 *
	 * @return the borrowed object, or an empty result only when the pool is full
	 * @throws TimeoutException if the shared budget expires
	 * @throws InterruptedException if interrupted
	 */
	@NotNull
	public Optional<PoolableObject<T>> tryClaimWithContext(@NotNull final AllocationContext context)
			throws InterruptedException, TimeoutException {
		final ClaimAttempt attempt = new ClaimAttempt(null, requireNonNull(context, "context"), false);
		final PoolableObject<T> resource = claimResource(attempt, null, false);
		if (resource == null && !attempt.foundFullPool()) {
			throw new TimeoutException("The budget for borrowing a resource expired.");
		}
		return Optional.ofNullable(resource);
	}

	/**
	 * Try to take a place now under an existing acquisition budget. A cluster can reconsider other members if
	 * this returns null. Preparation of a reserved object still follows the normal timeout and cancellation rules.
	 */
	@Nullable
	public PoolableObject<T> claimIfAvailable(@NotNull final AllocationContext context) throws InterruptedException {
		return claimResource(new ClaimAttempt(null, requireNonNull(context, "context"), false), null, false);
	}

	/** Tries to take a place without waiting for availability, using the allocator's ordinary untimed callbacks. */
	@Nullable
	public PoolableObject<T> claimIfAvailable() throws InterruptedException {
		return claimResource(new ClaimAttempt(WAIT_FOREVER, null, false), null, false);
	}

	/** Delegates to {@link #claim(Timeout)} with unlimited timeout. */
	@NotNull
	@SuppressFBWarnings(value = "NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE", justification = "Unlimited legacy claims do not time out")
	public PoolableObject<T> claim() throws InterruptedException {
		return requireNonNull(claim(WAIT_FOREVER));
	}

	/** Delegates to {@link #claim(Timeout)}. */
	@Nullable
	public PoolableObject<T> claim(final long timeout, final TimeUnit timeUnit) throws InterruptedException {
		return claim(new Timeout(timeout, timeUnit));
	}

	/**
	 * Claims an available object, creates one if there is room, or waits for either to become possible.
	 * The legacy timeout limits each availability wait, not lock acquisition or allocator callbacks.
	 *
	 * @throws IllegalStateException if a new claim is made after shutdown starts
	 * @throws InterruptedException if a waiting claim is interrupted or the pool shuts down while it waits
	 */
	@Nullable
	public PoolableObject<T> claim(final Timeout timeout) throws InterruptedException {
		return claimResource(new ClaimAttempt(requireNonNull(timeout, "timeout"), null, false), null);
	}

	/**
	 * Claims using one total acquisition budget and optional cancellation control. Preparation stays on the caller's
	 * thread. Returns null on timeout and throws {@link java.util.concurrent.CancellationException} on cancellation.
	 * A non-cooperative allocator or required disposal may delay settlement, but cannot cause a cancelled resource
	 * to be handed off. After successful return, acquisition cancellation no longer affects the borrowed object.
	 *
	 * @since 2.5.0
	 */
	@Nullable
	public PoolableObject<T> claim(final ClaimOptions options) throws InterruptedException {
		return claimWithContext(requireNonNull(options, "options").start());
	}

	/**
	 * Integration entry point for a budget already started by an outer pool. Do not restart the context between layers
	 * or reuse it for independent claims; ordinary callers should use {@link #claim(ClaimOptions)}.
	 *
	 * @since 2.5.0
	 */
	@Nullable
	public PoolableObject<T> claimWithContext(final AllocationContext context) throws InterruptedException {
		return claimResource(new ClaimAttempt(null, requireNonNull(context, "context"), false), null);
	}

	/** Delegates to {@link #claimMatching(Predicate, Timeout)}. */
	@Nullable
	public PoolableObject<T> claimMatching(@NotNull final Predicate<PoolableObject<T>> predicate,
			final long timeout, final TimeUnit timeUnit) throws InterruptedException {
		return claimMatching(predicate, new Timeout(timeout, timeUnit));
	}

	/**
	 * Claims an already available matching object, without allocating a new one. The predicate is rechecked as time
	 * passes; keep it fast and side-effect free because it runs under the bookkeeping lock.
	 */
	@Nullable
	public PoolableObject<T> claimMatching(@NotNull final Predicate<PoolableObject<T>> predicate, final Timeout timeout)
			throws InterruptedException {
		requireNonNull(predicate, "predicate");
		return claimResource(new ClaimAttempt(requireNonNull(timeout, "timeout"), null, true), predicate);
	}

	/**
	 * Matching-only counterpart of {@link #claim(ClaimOptions)}, with the same cancellation and cleanup contract.
	 * Never creates a new resource.
	 *
	 * @since 2.5.0
	 */
	@Nullable
	public PoolableObject<T> claimMatching(@NotNull final Predicate<PoolableObject<T>> predicate, final ClaimOptions options)
			throws InterruptedException {
		return claimMatchingWithContext(predicate, requireNonNull(options, "options").start());
	}

	/** Integration counterpart of {@link #claimMatching(Predicate, ClaimOptions)} that preserves an outer budget. */
	@Nullable
	public PoolableObject<T> claimMatchingWithContext(@NotNull final Predicate<PoolableObject<T>> predicate,
			final AllocationContext context) throws InterruptedException {
		requireNonNull(predicate, "predicate");
		return claimResource(new ClaimAttempt(null, requireNonNull(context, "context"), true), predicate);
	}

	@Nullable
	private PoolableObject<T> claimResource(final ClaimAttempt attempt, final Predicate<PoolableObject<T>> predicate)
			throws InterruptedException {
		final AllocationContext context = attempt.getContext();
		return claimResource(attempt, predicate, context == null || context.isCapacityWaitAllowed());
	}

	@Nullable
	private PoolableObject<T> claimResource(final ClaimAttempt attempt, final Predicate<PoolableObject<T>> predicate,
			final boolean waitForPlace) throws InterruptedException {
		try (ClaimAttempt ignored = attempt) {
			while (attempt.acquire(claimLock)) {
				final Reservation reservation;
				try {
					// Cancellation or expiry can win while tryLock is returning the claim lock.
					if (!attempt.canContinue()) {
						return null;
					}
					ensureOpenFor(attempt);
					reservation = reserveResource(attempt, predicate);
					if (reservation == null) {
						if (!attempt.canContinue()) {
							return null;
						}
						if (!waitForPlace) {
							attempt.recordFullPool();
							return null;
						}
						attempt.prepareToWait();
						registerWaiter(attempt);
					}
				} finally {
					unlockAndSignalCapacity();
				}
				if (reservation != null) {
					return prepareAndHandOff(reservation, attempt);
				}
				if (!waitForAvailability(attempt)) {
					return null;
				}
			}
			return null;
		}
	}

	private void ensureOpenFor(final ClaimAttempt attempt) throws InterruptedException {
		if (isShuttingDown()) {
			if (attempt.hasWaited()) {
				throw new InterruptedException("Pool is shutting down");
			}
			throw new IllegalStateException("Pool has been shutdown");
		}
	}

	private Reservation reserveResource(final ClaimAttempt attempt, final Predicate<PoolableObject<T>> predicate)
			throws InterruptedException {
		for (Iterator<PoolableObject<T>> iterator = available.iterator(); iterator.hasNext(); ) {
			final PoolableObject<T> entry = iterator.next();
			if (predicate != null) {
				final boolean matches = predicate.test(entry);
				// Leave an untouched object in the pool if the claim stopped during matching.
				if (!attempt.canContinue()) {
					return null;
				}
				if (!matches) {
					continue;
				}
			}
			iterator.remove();
			entry.setCurrentPoolStatus(PoolableObject.PoolStatus.PREPARING);
			pendingClaims++;
			return new Reservation(entry);
		}
		return predicate == null && currentlyAllocated + pendingAllocations < poolConfig.getMaxPoolsize()
				? reserveAllocation() : null;
	}

	private Reservation reserveAllocation() {
		pendingAllocations++;
		pendingClaims++;
		return new Reservation(null);
	}

	// Shutdown can wake waiters even while another caller is inside a matching predicate.
	// The claim lock always comes first when both locks are needed.
	private void registerWaiter(final ClaimAttempt attempt) throws InterruptedException {
		synchronized (waitingClaims) {
			ensureOpenFor(attempt);
			waitingClaims.add(attempt);
		}
	}

	private boolean waitForAvailability(final ClaimAttempt attempt) throws InterruptedException {
		try {
			final boolean signalled = attempt.awaitAvailability();
			ensureOpenFor(attempt);
			return signalled;
		} finally {
			claimLock.lock();
			try {
				synchronized (waitingClaims) {
					waitingClaims.remove(attempt);
				}
			} finally {
				claimLock.unlock();
			}
		}
	}

	private PoolableObject<T> prepareAndHandOff(final Reservation reservation, final ClaimAttempt attempt)
			throws InterruptedException {
		PoolableObject<T> prepared = reservation.existing;
		Throwable failure = null;
		try {
			prepared = prepareResource(reservation, attempt);
			// Detach outside bookkeeping: a cooperative handler might still be finishing its short abort action.
			attempt.close();
			if (prepared != null && handOff(reservation, prepared, attempt)) {
				return prepared;
			}
			attempt.canContinue();
		} catch (Throwable preparationFailure) {
			// A JVM callback can throw a checked exception even when the Java interface declares none.
			// Retire the reservation before propagating it, just as for an unchecked allocation failure.
			failure = attempt.preparationFailure(preparationFailure);
		} finally {
			attempt.close();
		}
		failure = disposeFailedReservation(reservation, prepared, attempt, failure);
		rethrowFailure(failure);
		attempt.canContinue();
		return null;
	}

	private PoolableObject<T> prepareResource(final Reservation reservation, final ClaimAttempt attempt) throws InterruptedException {
		if (!attempt.acquire(allocatorLock)) {
			return reservation.existing;
		}
		try {
			if (!attempt.canContinue()) {
				return reservation.existing;
			}
			if (reservation.existing == null) {
				final T resource = attempt.isControlled() ? allocator.allocate(attempt.getContext()) : allocator.allocate();
				return new PoolableObject<>(this, requireNonNull(resource, "Allocated resource"));
			}
			if (attempt.isControlled()) {
				allocator.allocateForReuse(reservation.existing.getAllocatedObject(), attempt.getContext());
			} else {
				allocator.allocateForReuse(reservation.existing.getAllocatedObject());
			}
			return reservation.existing;
		} finally {
			allocatorLock.unlock();
		}
	}

	private boolean handOff(final Reservation reservation, final PoolableObject<T> prepared, final ClaimAttempt attempt)
			throws InterruptedException {
		claimLock.lock();
		try {
			ensureOpenFor(attempt);
			if (prepared.isInvalidationRequested()) {
				throw new IllegalStateException("Resource invalidated during preparation");
			}
			return attempt.handOff(() -> {
				finishReservation(reservation, prepared);
				prepared.resetAllocationTimestamp();
				prepared.setCurrentPoolStatus(PoolableObject.PoolStatus.CLAIMED);
				currentlyClaimed++;
				totalClaimed.incrementAndGet();
			});
		} finally {
			claimLock.unlock();
		}
	}

	private Throwable disposeFailedReservation(final Reservation reservation, final PoolableObject<T> prepared,
			final ClaimAttempt attempt, final Throwable failure) {
		claimLock.lock();
		try {
			finishReservation(reservation, prepared);
			if (prepared != null) {
				queueInvalidated(prepared);
			}
			signalAllWaitingClaimers();
		} finally {
			unlockAndSignalCapacity();
		}
		if (prepared != null && attempt.isControlled()) {
			try {
				// Cleanup must settle even when interrupted. join preserves the interrupt flag.
				prepared.awaitDisposal();
			} catch (CompletionException cleanupFailure) {
				final Throwable cause = cleanupFailure.getCause();
				final Throwable disposal = cause != null ? cause : cleanupFailure;
				if (failure == null) {
					return disposal;
				}
				if (failure != disposal) {
					failure.addSuppressed(disposal);
				}
			}
		}
		return failure;
	}

	private void finishReservation(final Reservation reservation, final PoolableObject<T> prepared) {
		pendingClaims--;
		if (reservation.existing == null) {
			pendingAllocations--;
			if (prepared != null) {
				currentlyAllocated++;
				totalAllocated.incrementAndGet();
			}
		}
	}

	private static void rethrowFailure(final Throwable failure) throws InterruptedException {
		if (failure instanceof InterruptedException) {
			throw (InterruptedException) failure;
		}
		if (failure != null) {
			throw CallbackFailure.propagate(failure);
		}
	}

	void releasePoolableObject(final PoolableObject<T> claimedObject) {
		if (!beginRelease(claimedObject)) {
			return;
		}
		Throwable failure = null;
		allocatorLock.lock();
		try {
			allocator.deallocateForReuse(claimedObject.getAllocatedObject());
		} catch (Throwable releaseFailure) {
			failure = releaseFailure;
		} finally {
			allocatorLock.unlock();
			finishRelease(claimedObject, failure);
		}
		if (failure != null) {
			throw CallbackFailure.propagate(failure);
		}
	}

	private boolean beginRelease(final PoolableObject<T> entry) {
		claimLock.lock();
		try {
			if (entry.getCurrentPoolStatus() != PoolableObject.PoolStatus.CLAIMED) {
				return false;
			}
			currentlyClaimed--;
			if (isShuttingDown()) {
				queueInvalidated(entry);
				return false;
			}
			entry.setCurrentPoolStatus(PoolableObject.PoolStatus.RELEASING);
			return true;
		} finally {
			unlockAndSignalCapacity();
		}
	}

	private void finishRelease(final PoolableObject<T> entry, final Throwable failure) {
		claimLock.lock();
		try {
			if (failure != null || isShuttingDown() || entry.isInvalidationRequested()) {
				queueInvalidated(entry);
			} else {
				entry.resetAvailableTimestamp();
				entry.setCurrentPoolStatus(PoolableObject.PoolStatus.AVAILABLE);
				available.addLast(entry);
			}
			signalAllWaitingClaimers();
		} finally {
			unlockAndSignalCapacity();
		}
	}

	void invalidatePoolableObject(final PoolableObject<T> entry) {
		claimLock.lock();
		try {
			switch (entry.getCurrentPoolStatus()) {
				case PREPARING:
				case RELEASING:
					entry.setInvalidationRequested(true);
					return;
				case CLAIMED:
					currentlyClaimed--;
					break;
				case AVAILABLE:
					available.remove(entry);
					break;
				default:
					return;
			}
			queueInvalidated(entry);
		} finally {
			unlockAndSignalCapacity();
		}
	}

	/** Caller holds claimLock; publishing capacity and the disposal queue is one atomic transition. */
	private void queueInvalidated(final PoolableObject<T> entry) {
		deallocateLock.lock();
		try {
			currentlyAllocated--;
			entry.setCurrentPoolStatus(PoolableObject.PoolStatus.WAITING_FOR_DEALLOCATION);
			waitingForDeallocation.addLast(entry);
			objectWaitingForDeallocation.signal();
		} finally {
			deallocateLock.unlock();
		}
		signalAllWaitingClaimers();
	}

	/**
	 * Stops new claims and asks the existing disposal worker to drain the pool. You can wait for the returned
	 * future on an independent thread. It completes after borrowers return their objects, outstanding preparation
	 * exits and final cleanup finishes. Cancelling one caller's view leaves the pool and other callers draining.
	 */
	public Future<Void> shutdown() {
		synchronized (waitingClaims) {
			if (!shutdownRequested) {
				shutdownRequested = true;
				signalAllWaitingClaimers();
				wakeDisposalWorker();
			}
		}
		return drained.thenApply(ignored -> null);
	}

	private void wakeDisposalWorker() {
		// If a queue transition already holds this lock, the worker will see
		// shutdown on its next pass or at the end of its bounded condition wait.
		if (deallocateLock.tryLock()) {
			try {
				objectWaitingForDeallocation.signal();
			} finally {
				deallocateLock.unlock();
			}
		}
	}

	private boolean isShuttingDown() {
		return shutdownRequested;
	}

	/** Gets the live allocation size, including preparation but excluding reservations and queued disposal. */
	public int getCurrentlyAllocated() {
		claimLock.lock();
		try {
			return currentlyAllocated;
		} finally {
			claimLock.unlock();
		}
	}

	/** @see PoolMetrics */
	@NotNull
	public PoolMetrics getPoolMetrics() {
		claimLock.lock();
		try {
			return new PoolMetrics(currentlyClaimed, waitingClaims.size(), currentlyAllocated, poolConfig.getCorePoolsize(),
					poolConfig.getMaxPoolsize(), totalAllocated.get(), totalClaimed.get());
		} finally {
			claimLock.unlock();
		}
	}

	private PoolableObject<T> takeForDisposal(final boolean wait) {
		deallocateLock.lock();
		try {
			if (wait && waitingForDeallocation.isEmpty() && !isShuttingDown()) {
				final boolean signalled = objectWaitingForDeallocation.await(DEALLOCATION_WAIT_MS, TimeUnit.MILLISECONDS);
				if (!signalled && waitingForDeallocation.isEmpty()) {
					return null;
				}
			}
			if (waitingForDeallocation.isEmpty()) {
				return null;
			}
			return waitingForDeallocation.removeFirst();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			return null;
		} finally {
			deallocateLock.unlock();
		}
	}

	private void disposeResource(final PoolableObject<T> entry) {
		Throwable failure = null;
		try {
			allocator.deallocate(entry.getAllocatedObject());
		} catch (Throwable cleanupFailure) {
			failure = cleanupFailure;
			CallbackFailure.report(log::error, "Error deallocating an object already removed from the pool", cleanupFailure);
		} finally {
			entry.dereferenceObject();
			entry.setCurrentPoolStatus(PoolableObject.PoolStatus.DEALLOCATED);
			entry.completeDisposal(failure);
		}
	}

	private void expireIdleObjects() {
		try {
			scheduleDeallocations();
		} catch (Throwable failure) {
			// A broken expiration policy must leave the disposal worker available for shutdown.
			CallbackFailure.report(log::warn, "Expiration check failed. The pool will check again on its next maintenance pass.", failure);
		}
	}

	private void scheduleDeallocations() {
		claimLock.lock();
		try {
			for (Iterator<PoolableObject<T>> iterator = available.iterator(); iterator.hasNext(); ) {
				final PoolableObject<T> entry = iterator.next();
				if (poolConfig.getExpirationPolicy().hasExpired(entry)) {
					iterator.remove();
					queueInvalidated(entry);
				}
			}
		} finally {
			unlockAndSignalCapacity();
		}
	}

	private boolean needsCoreAllocation() {
		// Both counts belong to claimLock. A foreground allocation in progress can already fill the gap.
		return !isShuttingDown() && currentlyAllocated + pendingAllocations < poolConfig.getCorePoolsize();
	}

	private boolean hasCoreDemand() {
		if (poolConfig.getCorePoolsize() == 0) {
			return false;
		}
		claimLock.lock();
		try {
			return needsCoreAllocation();
		} finally {
			claimLock.unlock();
		}
	}

	private Reservation reserveCoreAllocation() {
		// A slow permission check must leave the gap available to an explicit claim.
		if (!hasCoreDemand() || !backgroundAllocationAllowed()) {
			return null;
		}
		claimLock.lock();
		try {
			return needsCoreAllocation() ? reserveAllocation() : null;
		} finally {
			unlockAndSignalCapacity();
		}
	}

	private void replenishCore(final Reservation reservation) {
		PoolableObject<T> entry = null;
		allocatorLock.lock();
		try {
			// Core replenishment belongs to the pool, not to whichever caller happened to arrive first.
			// Shutdown can start while the allocator decides whether to proceed.
			if (backgroundAllocationAllowed() && !isShuttingDown()) {
				entry = new PoolableObject<>(this, requireNonNull(allocator.allocate(), "Allocated resource"));
			}
		} catch (Throwable failure) {
			CallbackFailure.report(log::error, "Unable to replenish the core pool. Will retry.", failure);
		} finally {
			allocatorLock.unlock();
			publishCoreAllocation(reservation, entry);
		}
	}

	private boolean backgroundAllocationAllowed() {
		if (isShuttingDown()) {
			return false;
		}
		try {
			return allocator.isBackgroundAllocationAllowed();
		} catch (Throwable failure) {
			// A broken integration hook must not terminate the maintenance worker or leak a reservation.
			CallbackFailure.report(log::error, "Unable to check permission for background allocation. Deferring replenishment.", failure);
			return false;
		}
	}

	private void publishCoreAllocation(final Reservation reservation, final PoolableObject<T> entry) {
		claimLock.lock();
		try {
			finishReservation(reservation, entry);
			if (entry != null) {
				if (isShuttingDown()) {
					queueInvalidated(entry);
				} else {
					available.addLast(entry);
				}
			}
			signalAllWaitingClaimers();
		} finally {
			unlockAndSignalCapacity();
		}
	}

	private void signalAllWaitingClaimers() {
		for (ClaimAttempt attempt : waitingClaims) {
			attempt.signal();
		}
	}

	private final class Reservation {
		private final PoolableObject<T> existing;

		private Reservation(final PoolableObject<T> existing) {
			this.existing = existing;
		}
	}

	/** Existing maintenance worker: expiration and final disposal, independent of allocator preparation. */
	private final class AutoDeallocator implements Runnable {
		@Override
		public void run() {
			while (!isShuttingDown()) {
				final boolean expires = poolConfig.getExpirationPolicy() != ExpirationPolicy.NeverExpirePolicy.getInstance();
				final PoolableObject<T> entry = takeForDisposal(!expires);
				if (entry != null) {
					disposeResource(entry);
				} else if (expires) {
					expireIdleObjects();
				}
				SleepUtil.sleep(isShuttingDown() ? 0 : entry != null ? 50 : expires ? 10 : 0);
			}
			drainPool();
		}
	}

	/** Existing maintenance worker: reserves capacity before running pool-owned core allocation outside bookkeeping. */
	private final class AutoAllocator implements Runnable {
		@Override
		public void run() {
			try {
				while (!isShuttingDown()) {
					final Reservation reservation = reserveCoreAllocation();
					if (reservation != null) {
						replenishCore(reservation);
					}
					if (!isShuttingDown()) {
						SleepUtil.sleep(5);
					}
				}
			} finally {
				// Even the permission check before reservation can still be in application code.
				allocatorStopped = true;
			}
		}
	}

	private void drainPool() {
		claimLock.lock();
		try {
			while (!available.isEmpty()) {
				queueInvalidated(available.removeFirst());
			}
		} finally {
			unlockAndSignalCapacity();
		}
		waitUntilShutDown();
		drained.complete(null);
		log.info("Generic Object Pool shutdown complete");
	}

	// Only the disposal worker can reach this loop. Each provider call and its
	// completion callbacks have returned before the next check for an empty pool.
	private void waitUntilShutDown() {
		while (hasOutstandingWork()) {
			final PoolableObject<T> entry = takeForDisposal(false);
			if (entry == null) {
				SleepUtil.sleep(10);
			} else {
				disposeResource(entry);
			}
		}
	}

	private boolean hasOutstandingWork() {
		claimLock.lock();
		try {
			deallocateLock.lock();
			try {
				return !allocatorStopped || currentlyAllocated > 0 || pendingClaims > 0
						|| !waitingClaims.isEmpty() || !waitingForDeallocation.isEmpty();
			} finally {
				deallocateLock.unlock();
			}
		} finally {
			claimLock.unlock();
		}
	}
}
