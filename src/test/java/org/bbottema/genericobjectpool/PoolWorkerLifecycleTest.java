package org.bbottema.genericobjectpool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.bbottema.genericobjectpool.PoolTestResources.await;
import static org.bbottema.genericobjectpool.PoolTestResources.result;

class PoolWorkerLifecycleTest {
	@ParameterizedTest
	@CsvSource({"1,throw", "1,null", "1,start", "2,throw", "2,null", "2,start", "2,afterStart"})
	void failedStartupReleasesEarlierWorkersWithoutOpeningResources(final int worker, final String failure) throws Exception {
		final List<Thread> created = new ArrayList<>();
		final AtomicInteger allocations = new AtomicInteger();
		final IllegalStateException refused = new IllegalStateException("worker refused");
		final ThreadFactory factory = task -> {
			final boolean reject = created.size() + 1 == worker;
			if (reject && "throw".equals(failure)) {
				throw refused;
			}
			if (reject && "null".equals(failure)) {
				return null;
			}
			final Thread thread = new Thread(task) {
				@Override public synchronized void start() {
					if (reject && "start".equals(failure)) {
						throw refused;
					}
					super.start();
					if (reject && "afterStart".equals(failure)) {
						throw refused;
					}
				}
			};
			thread.setDaemon(true);
			created.add(thread);
			return thread;
		};
		final Throwable thrown = catchThrowable(() -> pool(factory, new Allocator<Integer>() {
			@Override public Integer allocate() { return allocations.incrementAndGet(); }
		}));
		if ("null".equals(failure)) {
			assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessageContaining("ThreadFactory");
		} else {
			assertThat(thrown).isSameAs(refused);
		}
		await("all workers left after failed startup", () -> created.stream().noneMatch(Thread::isAlive));
		assertThat(allocations).hasValue(0);
	}

	@Test
	void drainingAnOutstandingLeaseNeedsOnlyTheTwoOriginalWorkers() throws Exception {
		final AtomicInteger created = new AtomicInteger();
		final AtomicInteger disposed = new AtomicInteger();
		final CountDownLatch disposing = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		final GenericObjectPool<Integer> pool = pool(task -> {
			if (created.incrementAndGet() > 2) {
				throw new IllegalStateException("no additional workers available");
			}
			return daemon(task);
		}, new Allocator<Integer>() {
			@Override public Integer allocate() { return 1; }
			@Override public void deallocate(final Integer resource) {
				disposed.incrementAndGet();
				disposing.countDown();
				awaitSignal(finish);
			}
		});
		final PoolableObject<Integer> lease = pool.claim();
		final Future<Void> first;
		try {
			first = pool.shutdown();
			assertThat(first.isDone()).isFalse();
			assertThat(pool.hasCapacity()).isFalse();
			lease.release();
			assertThat(disposing.await(5, SECONDS)).isTrue();
			assertThat(pool.shutdown().isDone()).isFalse();
		} finally {
			finish.countDown();
			lease.invalidate();
		}
		result(first);
		result(pool.shutdown());
		assertThat(created).hasValue(2);
		assertThat(disposed).hasValue(1);
	}

	@Test
	void aCapacityCallbackFailureCannotEndTheOnlyDrainWorker() throws Exception {
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
				.corePoolsize(0).maxPoolsize(1).threadFactory(PoolWorkerLifecycleTest::daemon).build(),
				new Allocator<Integer>() {
					@Override public boolean isBackgroundAllocationAllowed() { return false; }
					@Override public Integer allocate() { return 1; }
				});
		final AtomicInteger calls = new AtomicInteger();
		pool.onCapacityChange(() -> {
			calls.incrementAndGet();
			throw new AssertionError("application callback failed during shutdown");
		});
		pool.shutdown().get(2, SECONDS);
		assertThat(calls).hasValue(1);
	}

	@ParameterizedTest
	@CsvSource({"1", "2"})
	void shutdownDuringPermissionDrainsTheCallbackWithoutAllocating(final int blockedCheck) throws Exception {
		final CountDownLatch checking = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		final AtomicInteger checks = new AtomicInteger();
		final AtomicInteger allocations = new AtomicInteger();
		final GenericObjectPool<Integer> pool = pool(PoolWorkerLifecycleTest::daemon, new Allocator<Integer>() {
			@Override public boolean isBackgroundAllocationAllowed() {
				if (checks.incrementAndGet() == blockedCheck) {
					checking.countDown();
					awaitSignal(finish);
				}
				return true;
			}
			@Override public Integer allocate() { return allocations.incrementAndGet(); }
		});
		try {
			assertThat(checking.await(5, SECONDS)).isTrue();
			assertThat(pool.shutdown().isDone()).isFalse();
		} finally {
			finish.countDown();
			result(pool.shutdown());
		}
		assertThat(allocations).hasValue(0);
		assertThat(checks).hasValue(blockedCheck);
	}

	@Test
	void shutdownAfterReservationSkipsTheFinalPermissionCall() throws Exception {
		final CountDownLatch checking = new CountDownLatch(1);
		final CountDownLatch proceed = new CountDownLatch(1);
		final CountDownLatch reserved = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final AtomicInteger checks = new AtomicInteger();
		final AtomicInteger allocations = new AtomicInteger();
		final GenericObjectPool<Integer> pool = pool(PoolWorkerLifecycleTest::daemon, new Allocator<Integer>() {
			@Override public boolean isBackgroundAllocationAllowed() {
				checks.incrementAndGet();
				checking.countDown();
				awaitSignal(proceed);
				return true;
			}
			@Override public Integer allocate() { return allocations.incrementAndGet(); }
		});
		try {
			awaitSignal(checking);
			// The one available place has been reserved, but the worker has not entered the second check yet.
			pool.onCapacityChange(() -> {
				reserved.countDown();
				awaitSignal(release);
			});
			proceed.countDown();
			awaitSignal(reserved);
			assertThat(pool.hasCapacity()).isFalse();
			assertThat(pool.shutdown().isDone()).isFalse();
		} finally {
			proceed.countDown();
			release.countDown();
			result(pool.shutdown());
		}
		assertThat(checks).hasValue(1);
		assertThat(allocations).hasValue(0);
	}

	@Test
	void aPoolPermissionCallbackMustReturnBeforeShutdownCompletes() throws Exception {
		final CountDownLatch checking = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		final GenericObjectPool<Integer> pool = pool(PoolWorkerLifecycleTest::daemon, new Allocator<Integer>() {
			@Override public boolean isBackgroundAllocationAllowed() {
				checking.countDown();
				awaitSignal(finish);
				return false;
			}
			@Override public Integer allocate() { throw new AssertionError("deferred"); }
		});
		try {
			assertThat(checking.await(5, SECONDS)).isTrue();
			assertThat(catchThrowable(() -> pool.shutdown().get(250, MILLISECONDS))).isInstanceOf(TimeoutException.class);
		} finally {
			finish.countDown();
		}
		result(pool.shutdown());
	}

	@Test
	void aFailedExpiryCheckStillLeavesADisposalWorkerToDrainThePool() throws Exception {
		final CountDownLatch checked = new CountDownLatch(1);
		final AtomicInteger disposed = new AtomicInteger();
		final GenericObjectPool<Integer> pool = new GenericObjectPool<>(PoolConfig.<Integer>builder()
				.maxPoolsize(1).threadFactory(PoolWorkerLifecycleTest::daemon).expirationPolicy(resource -> {
					checked.countDown();
					throw new IllegalStateException("application policy failed");
				}).build(), new Allocator<Integer>() {
			@Override public Integer allocate() { return 1; }
			@Override public void deallocate(final Integer resource) { disposed.incrementAndGet(); }
		});
		try {
			pool.claim().release();
			assertThat(checked.await(5, SECONDS)).isTrue();
		} finally {
			result(pool.shutdown());
		}
		assertThat(disposed).hasValue(1);
	}

	@Test
	void aBlockedDisposalCannotDelayTheShutdownSignalToWaitingBorrowers() throws Exception {
		final CountDownLatch disposing = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		try (PoolTestResources resources = new PoolTestResources()) {
			final GenericObjectPool<Integer> pool = resources.pool(PoolConfig.<Integer>builder()
					.maxPoolsize(1).threadFactory(PoolWorkerLifecycleTest::daemon).build(), new Allocator<Integer>() {
				@Override public Integer allocate() { return 1; }
				@Override public void deallocate(final Integer resource) {
					disposing.countDown();
					awaitSignal(finish);
				}
			});
			try {
				pool.claim().invalidate();
				assertThat(disposing.await(5, SECONDS)).isTrue();
				final PoolableObject<Integer> held = resources.remember(pool.claim());
				final Future<?> waiting = resources.workers.submit(() -> pool.claim());
				await("borrower registered", () -> pool.getPoolMetrics().getCurrentlyWaitingCount() == 1);
				final Future<Void> completion = pool.shutdown();
				assertThat(catchThrowable(() -> result(waiting))).hasCauseInstanceOf(InterruptedException.class);
				held.release();
				assertThat(completion.isDone()).isFalse();
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	void cancellationOfTheReturnedFutureCannotRetireTheCleanupWorker() throws Exception {
		final CountDownLatch allocating = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		final AtomicInteger disposed = new AtomicInteger();
		final GenericObjectPool<Integer> pool = pool(PoolWorkerLifecycleTest::daemon, new Allocator<Integer>() {
			@Override public Integer allocate() {
				allocating.countDown();
				awaitSignal(finish);
				return 1;
			}
			@Override public void deallocate(final Integer resource) { disposed.incrementAndGet(); }
		});
		try {
			assertThat(allocating.await(5, SECONDS)).isTrue();
			final Future<Void> first = pool.shutdown();
			first.cancel(true);
			assertThat(pool.shutdown().isDone()).isFalse();
		} finally {
			finish.countDown();
		}
		result(pool.shutdown());
		assertThat(disposed).hasValue(1);
	}

	private static GenericObjectPool<Integer> pool(final ThreadFactory factory, final Allocator<Integer> allocator) {
		return new GenericObjectPool<>(PoolConfig.<Integer>builder()
				.corePoolsize(1).maxPoolsize(1).threadFactory(factory).build(), allocator);
	}

	private static Thread daemon(final Runnable task) {
		final Thread thread = new Thread(task);
		thread.setDaemon(true);
		return thread;
	}

	private static void awaitSignal(final CountDownLatch latch) {
		try {
			assertThat(latch.await(5, SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			throw new AssertionError(interrupted);
		}
	}
}
