package org.bbottema.genericobjectpool;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

import static lombok.AccessLevel.PACKAGE;
import static org.bbottema.genericobjectpool.PoolableObject.PoolStatus.AVAILABLE;
import static org.bbottema.genericobjectpool.PoolableObject.PoolStatus.DEALLOCATED;

/**
 * A Object Pool Entry which wraps the underlying claimed Object as V.
 *
 * @param <T> the value type
 */
@Slf4j
@ToString
public class PoolableObject<T> {
	
	enum PoolStatus {
		AVAILABLE, PREPARING, CLAIMED, RELEASING, WAITING_FOR_DEALLOCATION, DEALLOCATED
	}

	@ToString.Exclude
	private final GenericObjectPool<T> pool;
	/**
	 * Contains:
	 * <ul>
	 *     <li>fully allocated object when claimed</li>
	 *     <li>re-allocated object for reuse when claiming again</li>
	 *     <li>de-allocated object for reuse when waiting to be claimed again</li>
	 *     <li>null, in case the object was invalidated and consequently fully deallocated or when the pool shutting down</li>
	 * </ul>
	 */
	@NotNull private T allocatedObject;
	private final Date createdOn = new Date();
	/**
	 * Millisecond stamp from {@link System#currentTimeMillis()}, similar to {@link #getCreatedOn()}.
	 */
	private final long creationStampMs;
	private long allocationStampMs;
	private long availableStampMs;
	@NotNull @Getter private Map<ExpirationPolicy, Long> expiriesMs = new HashMap<>();
	/**
	 * Performance optimisation: this field keeps track of the list this poolable object is in, so we don't have to do {@code .contains(object)}
	 * all the time.
	 */
	@NotNull @Getter(PACKAGE) @Setter(PACKAGE) private volatile PoolStatus currentPoolStatus;
	@ToString.Exclude private final CompletableFuture<Void> disposalCompletion = new CompletableFuture<>();
	@Getter(PACKAGE) @Setter(PACKAGE) private boolean invalidationRequested;
	
	PoolableObject(GenericObjectPool<T> pool, @NotNull T allocatedObject) {
		this.pool = pool;
		this.allocatedObject = allocatedObject;
		this.creationStampMs = System.currentTimeMillis();
		this.allocationStampMs = creationStampMs;
		this.availableStampMs = creationStampMs;
		this.currentPoolStatus = AVAILABLE;
	}

	/**
	 * Releases this Object back into the Pool allowing others to access it
	 */
	public void release() {
		pool.releasePoolableObject(this);
	}

	/**
	 * Removes this object from the pool and schedules its final cleanup. Waiting ordinary claimers are notified that
	 * capacity is available, so they can allocate a replacement; a configured core pool also replenishes itself.
	 * Cleanup runs asynchronously and does not have to finish before a replacement can be claimed.
	 */
	public void invalidate() {
		pool.invalidatePoolableObject(this);
	}

	/**
	 * Use this to find out when the pool has finished disposing of this resource. A healthy {@link #release()}
	 * keeps the resource available for reuse, so the result remains pending until final deallocation.
	 * Each call gives you an independent view of the same success or failure. Cancelling your view or throwing
	 * from a handler leaves other views alone. Keep handlers short and nonblocking because they can run on
	 * the cleanup worker. Use an asynchronous handler for work that might wait.
	 *
	 * @since 2.5.0
	 */
	public CompletionStage<Void> getDisposalCompletion() {
		final CompletableFuture<Void> view = new CompletableFuture<>();
		disposalCompletion.whenComplete((ignored, failure) -> notifyView(view, failure));
		return view;
	}

	private static void notifyView(final CompletableFuture<Void> view, final Throwable failure) {
		try {
			if (failure == null) {
				view.complete(null);
			} else {
				view.completeExceptionally(failure);
			}
		} catch (Throwable observerFailure) {
			// Even formatting an exception from a dependent stage can throw. Fence each view separately
			// so CompletableFuture can continue waking the remaining observers of the private signal.
			CallbackFailure.report(log::warn, "Could not notify a disposal observer", observerFailure);
		}
	}

	void awaitDisposal() {
		disposalCompletion.join();
	}

	void completeDisposal(final Throwable failure) {
		if (failure == null) {
			disposalCompletion.complete(null);
		} else {
			// A dependent stage normally builds CompletionException by calling failure.toString().
			// Do not let a broken provider formatter interrupt delivery or kill the only disposal worker.
			disposalCompletion.completeExceptionally(failure instanceof CompletionException ? failure
					: new CompletionException("Resource disposal failed", failure));
		}
	}
	
	void resetAllocationTimestamp() {
		allocationStampMs = System.currentTimeMillis();
	}

	void resetAvailableTimestamp() {
		availableStampMs = System.currentTimeMillis();
	}
	
	/**
	 * @return The numbers of milliseconds since this object was created.
	 */
	@SuppressWarnings("unused")
	public long ageMs() {
		return System.currentTimeMillis() - creationStampMs;
	}
	
	/**
	 * @return The numbers of milliseconds since this object was allocated last.
	 */
	public long allocationAgeMs() {
		return System.currentTimeMillis() -  allocationStampMs;
	}

	/**
	 * @return The number of milliseconds this object has been available for claiming, or 0 if it is not currently available.
	 */
	public long idleAgeMs() {
		return currentPoolStatus == AVAILABLE ? System.currentTimeMillis() - availableStampMs : 0;
	}
	
	@SuppressWarnings("unchecked")
	void dereferenceObject() {
		allocatedObject = (T) ObjectDeallocated.INSTANCE;
	}
	
	static class ObjectDeallocated {
		static final ObjectDeallocated INSTANCE = new ObjectDeallocated();
	}
	
	@NotNull
	public T getAllocatedObject() {
		if (currentPoolStatus == DEALLOCATED) {
			throw new IllegalStateException("This object has already been deallocated, you can't use it anymore!");
		}
		return allocatedObject;
	}

	public Date getCreatedOn() {
		return new Date(createdOn.getTime()); // Return a defensive copy
	}
}
