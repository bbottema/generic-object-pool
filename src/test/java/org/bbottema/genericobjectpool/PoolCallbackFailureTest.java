package org.bbottema.genericobjectpool;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class PoolCallbackFailureTest {
	private final IOException unavailable = new IOException("unavailable");
	private final AtomicInteger disposed = new AtomicInteger();

	// JVM languages can let a checked exception cross an interface without a throws clause.
	@SneakyThrows
	private void fail() {
		throw unavailable;
	}

	@Test
	void aListenerCannotStopTheFinalDrain() throws Exception {
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().build(), new CountingAllocator());
		pool.claim().release();
		final AtomicInteger calls = new AtomicInteger();
		pool.onCapacityChange(this::fail);
		pool.onCapacityChange(calls::incrementAndGet);
		pool.shutdown().get(2, SECONDS);
		pool.shutdown().get(2, SECONDS);
		assertThat(disposed).hasValue(1);
		assertThat(calls).hasValue(1);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void oneBadDisposalMustReportTheCauseAndLeaveTheNextOneRunnable(final boolean brokenMessage) throws Exception {
		final RuntimeException unreadable = new IllegalStateException() {
			@Override public String getMessage() { throw new IllegalStateException("formatter unavailable"); }
		};
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().build(), new CountingAllocator() {
			@Override public void deallocate(final Integer resource) {
				if (disposed.getAndIncrement() == 0) {
					if (brokenMessage) { throw unreadable; }
					fail();
				}
			}
		});
		final PoolableObject<Integer> first = pool.claim();
		final PoolableObject<Integer> second = pool.claim();
		final CompletableFuture<Void> firstDone = first.getDisposalCompletion().toCompletableFuture();
		final CompletableFuture<Void> secondDone = second.getDisposalCompletion().toCompletableFuture();
		first.invalidate();
		second.invalidate();
		final Future<Void> end = pool.shutdown();
		secondDone.get(2, SECONDS);
		end.get(2, SECONDS);
		assertThat(firstDone.isCompletedExceptionally()).isTrue();
		// Future.get() can itself try to format the cause while constructing ExecutionException.
		assertThat(catchThrowable(firstDone::join).getCause()).isSameAs(brokenMessage ? unreadable : unavailable);
		assertThat(disposed).hasValue(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {"prepare", "cancel", "expiry", "same", "wrapped"})
	void cleanupCannotEraseTheClaimOutcome(final String mode) throws Exception {
		final ClaimControl control = new ClaimControl();
		final RuntimeException preparation = new IllegalArgumentException("preparation");
		final RuntimeException cleanup = new IllegalStateException("cleanup");
		final CompletionException wrapper = new CompletionException("disposal failed", null);
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().maxPoolsize(1).build(), new CountingAllocator() {
			@Override public void allocateForReuse(final Integer id, final AllocationContext context) {
				if ("cancel".equals(mode)) {
					control.requestCancellation();
				} else if ("expiry".equals(mode)) {
					while (!context.isTimedOut()) {
						Thread.yield();
					}
				} else {
					throw preparation;
				}
			}

			@Override public void deallocate(final Integer id) {
				if (disposed.getAndIncrement() == 0) {
					if ("same".equals(mode)) { throw new CompletionException(preparation); }
					if ("wrapped".equals(mode)) { throw new CompletionException(cleanup); }
					throw wrapper;
				}
			}
		});
		try {
			pool.claim().release();
			final ClaimOptions options = "expiry".equals(mode)
					? ClaimOptions.withTimeout(150, java.util.concurrent.TimeUnit.MILLISECONDS)
					: ClaimOptions.withoutTimeout().withClaimControl(control);
			final Throwable outcome = catchThrowable(() -> pool.claim(options));
			if ("expiry".equals(mode)) {
				assertThat(outcome).isSameAs(wrapper);
			} else {
				if ("cancel".equals(mode)) {
					assertThat(outcome).isInstanceOf(CancellationException.class);
				} else {
					assertThat(outcome).isSameAs(preparation);
				}
				if ("same".equals(mode)) {
					assertThat(outcome.getSuppressed()).isEmpty();
				} else {
					assertThat(outcome.getSuppressed()).containsExactly("wrapped".equals(mode) ? cleanup : wrapper);
				}
			}
			pool.claimIfAvailable().invalidate();
		} finally {
			pool.shutdown().get(2, SECONDS);
		}
		assertThat(disposed).hasValue(2);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void aBrokenDependentCannotStrandOtherViewsOrTheNextDisposal(final boolean async) throws Exception {
		final RuntimeException broken = new IllegalStateException() {
			@Override public String getMessage() { throw new IllegalStateException("cannot format"); }
		};
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().build(), new CountingAllocator());
		final PoolableObject<Integer> first = pool.claim();
		final PoolableObject<Integer> second = pool.claim();
		final CompletableFuture<Void> earlier = first.getDisposalCompletion().toCompletableFuture();
		final CompletableFuture<Void> cancelled = first.getDisposalCompletion().toCompletableFuture();
		cancelled.cancel(false);
		final CompletionStage<Void> view = first.getDisposalCompletion();
		if (async) {
			view.thenRunAsync(() -> {}, task -> { throw broken; });
		} else {
			view.whenComplete((result, failure) -> { throw broken; });
		}
		final CompletableFuture<Void> later = first.getDisposalCompletion().toCompletableFuture();
		first.invalidate();
		second.invalidate();
		final Future<Void> shutdown = pool.shutdown();
		earlier.get(2, SECONDS);
		later.get(2, SECONDS);
		view.toCompletableFuture().get(2, SECONDS);
		first.getDisposalCompletion().toCompletableFuture().get(2, SECONDS);
		second.getDisposalCompletion().toCompletableFuture().get(2, SECONDS);
		shutdown.get(2, SECONDS);
		assertThat(cancelled.isCancelled()).isTrue();
		assertThat(disposed).hasValue(2);
	}

	@Test
	void expirationFailureLeavesTheWorkerAvailableForShutdown() throws Exception {
		final CountDownLatch checked = new CountDownLatch(1);
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().expirationPolicy(resource -> {
			checked.countDown();
			fail();
			return false;
		}).build(), new CountingAllocator());
		try {
			pool.claim().release();
			assertThat(checked.await(3, SECONDS)).isTrue();
		} finally {
			pool.shutdown().get(2, SECONDS);
		}
		assertThat(disposed).hasValue(1);
	}

	@ParameterizedTest
	@ValueSource(strings = {"create", "prepare", "return"})
	void failedAllocationOrReuseCannotKeepAReservationOrLendABrokenObject(final String point) throws Exception {
		final AtomicInteger allocations = new AtomicInteger();
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().maxPoolsize(1).build(), new CountingAllocator() {
			@Override public Integer allocate() {
				final int id = allocations.incrementAndGet();
				if (id == 1 && point.equals("create")) { fail(); }
				return id;
			}
			@Override public void allocateForReuse(final Integer id) { fail(); }
			@Override public void deallocateForReuse(final Integer id) {
				if (point.equals("return")) { fail(); }
			}
		});
		try {
			final Throwable failure = catchThrowable(() -> {
				if (point.equals("prepare")) { pool.claim().release(); }
				pool.claim().release();
			});
			assertThat(failure).isInstanceOf(IllegalStateException.class).hasCause(unavailable);
			final PoolableObject<Integer> replacement = pool.claimIfAvailable();
			assertThat(replacement.getAllocatedObject()).isEqualTo(2);
			replacement.invalidate();
		} finally {
			pool.shutdown().get(2, SECONDS);
		}
		assertThat(disposed).hasValue(point.equals("create") ? 1 : 2);
	}

	@Test
	void permissionAndTopUpFailuresCanRecoverOnTheSameWorker() throws Exception {
		final AtomicInteger permissions = new AtomicInteger();
		final AtomicInteger allocations = new AtomicInteger();
		final CountDownLatch available = new CountDownLatch(1);
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(settings().corePoolsize(1).build(), new CountingAllocator() {
			@Override public boolean isBackgroundAllocationAllowed() {
				if (permissions.getAndIncrement() == 0) { fail(); }
				return true;
			}
			@Override public Integer allocate() {
				if (allocations.getAndIncrement() == 0) { fail(); }
				available.countDown();
				return 1;
			}
		});
		try {
			assertThat(available.await(3, SECONDS)).isTrue();
		} finally {
			pool.shutdown().get(2, SECONDS);
		}
		assertThat(disposed).hasValue(1);
	}

	@Test
	void observersCannotStopOtherNotifications() {
		final ClaimControl control = new ClaimControl();
		final AtomicInteger calls = new AtomicInteger();
		final AllocationContext claim = ClaimOptions.withoutTimeout().withClaimControl(control).onCapacityWait(this::fail).start();
		claim.onCancellation(this::fail);
		claim.onCancellation(calls::incrementAndGet);
		claim.capacityWaitStarted();
		control.requestCancellation();
		assertThat(calls).hasValue(1);
	}

	private PoolConfig.PoolConfigBuilder<Integer> settings() {
		return PoolConfig.<Integer>builder().maxPoolsize(2).threadFactory(task -> {
			final Thread thread = new Thread(task);
			thread.setDaemon(true);
			return thread;
		});
	}

	private class CountingAllocator extends Allocator<Integer> {
		@Override public boolean isBackgroundAllocationAllowed() { return false; }
		@Override public Integer allocate() { return 1; }
		@Override public void deallocate(final Integer resource) { disposed.incrementAndGet(); }
	}
}
