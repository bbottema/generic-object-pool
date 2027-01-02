[![APACHE v2 License](https://img.shields.io/badge/license-apachev2-blue.svg?style=flat)](LICENSE-2.0.txt) 
[![Latest Release](https://img.shields.io/maven-central/v/com.github.bbottema/generic-object-pool.svg?style=flat)](http://search.maven.org/#search%7Cgav%7C1%7Cg%3A%22com.github.bbottema%22%20AND%20a%3A%22generic-object-pool%22)
[![Javadocs](https://img.shields.io/badge/javadoc-2.9.1-brightgreen.svg?color=brightgreen)](https://www.javadoc.io/doc/com.github.bbottema/generic-object-pool)
[![Codacy](https://img.shields.io/codacy/grade/b1183f7def224cd7b505b42a9a1e2b65.svg?style=flat)](https://www.codacy.com/app/b-bottema/generic-object-pool)

# generic-object-pool

generic-object-pool is a lightweight generic object pool, providing object lifecycle management, 
metrics, claim / release mechanism and object invalidation, as well as auto initialize a core pool and 
auto expiry policies.

## Origins

The work that became generic-object-pool began in June 2019 with a fork of
[KBOP](https://github.com/gondor/kbop), created by Jeremy Unruh. It was subsequently modernized and
extensively redesigned for Simple Java Mail's SMTP connection pooling, and has continued as an
independent library. KBOP's original work is used under the MIT License; its complete copyright and
license notice is included in [NOTICE.txt](NOTICE.txt).

## Setup

Maven Dependency Setup

```xml
<dependency>
	<groupId>com.github.bbottema</groupId>
	<artifactId>generic-object-pool</artifactId>
	<version>2.9.1</version>
</dependency>
```

For JPMS applications, the published JAR declares the stable automatic module name
`org.bbottema.genericobjectpool`.

## Release Notes

2.9.1 (2 January 2027)

- If your pool keeps two connections warm and both are ready, the worker now stops asking your application every few milliseconds whether it may open another one. [#31](https://github.com/bbottema/generic-object-pool/issues/31) also covers connections being opened and pools with a zero core size.
- A borrower can fill a gap while the first permission check runs. If shutdown starts during either check, the worker lets the check finish and skips the allocation.

2.9.0 (24 December 2026)

- [#30](https://github.com/bbottema/generic-object-pool/issues/30) adds the immediate claim methods. Use `tryClaim` to distinguish a busy pool from a timeout while opening or checking a resource.

- Start both maintenance workers before the pool opens resources. A failed startup releases any worker already started.
- Shutdown uses the existing disposal worker. Each caller gets a separate future, so cancelling a wait leaves cleanup running.

2.8.0 (14 December 2026)

- [#29](https://github.com/bbottema/generic-object-pool/issues/29) lets pool integrations carry an immediate claim through each layer using `AllocationContext.withoutCapacityWait()`. A claim can still allocate or validate an available resource within the caller's original deadline and cancellation control.
- Java 8 and the automatic module name `org.bbottema.genericobjectpool` continue to be supported.

2.7.0 (12 December 2026)

- [#27](https://github.com/bbottema/generic-object-pool/issues/27) adds capacity checks and subscriptions. Call `hasCapacity()` to see whether an idle object or an allocation slot is available. Register for all changes or just increases.
- Use `claimIfAvailable()` to skip waiting for a place in the pool. Object allocation and validation still follow the existing claim rules. `ClaimOptions.onCapacityWait(...)` lets callers observe a capacity wait when it occurs.
- Supports Java 8 and the automatic module name `org.bbottema.genericobjectpool`.

2.6.0 (12 October 2026)

- [#26](https://github.com/bbottema/generic-object-pool/issues/26): Pause automatic pool top-up with `Allocator.isBackgroundAllocationAllowed()`, for example while your application handles a service outage. Existing allocators keep automatic top-up enabled; ordinary claims, existing resources and expiration are unchanged.
- Returning `false` postpones spare-resource creation without an allocation error or reserved capacity. Your application decides when to allow it again; the pool does not add retries or health checks. See [Pausing automatic top-up](#pausing-automatic-top-up) for an example.
- `AllocationContext.getClaimIdentity()` correlates one acquisition across pool integration layers. Narrowing its budget preserves the identity; starting another claim creates a new one. Java 8 and existing APIs remain supported.

2.5.1 (17 September 2026)

- [#24](https://github.com/bbottema/generic-object-pool/issues/24), [#25](https://github.com/bbottema/generic-object-pool/pull/25): Keep creation-age and last-allocation timeout policies distinct when their thresholds or randomized bounds match, so combined policies retain both rules and each rule keeps its own expiry state.
- Matching configurations of the same policy type remain equal. Java 8, existing APIs, and the JPMS module name are unchanged.

## Usage

#### Creating pools

```java
// basic pool with no eager loading and no expiry policy
PoolConfig<Foo> poolConfig = PoolConfig.<Foo>builder()
   .maxPoolsize(10)
   .build();

GenericObjectPool<Foo> pool = new GenericObjectPool<>(poolConfig, new MyFooAllocator());
```

```java
// more advanced pool with eager loading and auto expiry
PoolConfig<Foo> poolConfig = PoolConfig.<AtomicReference<Integer>>builder()
   .corePoolsize(20) // keeps 20 objects eagerly allocated at all times
   .maxPoolsize(20)
   // deallocate after 30 seconds, but every time an object is claimed the expiry timeout is reset
   .expirationPolicy(new TimeoutSinceLastAllocationExpirationPolicy<Foo>(30, TimeUnit.SECONDS))
   .build();

GenericObjectPool<Foo> pool = new GenericObjectPool<>(poolConfig, new MyFooAllocator());
````

#### Pausing automatic top-up

The pool normally creates spare resources in the background to maintain `corePoolsize`. You can pause that work without
stopping callers from borrowing resources. For example, your application might avoid opening spare service connections
while it handles an outage, then permit them again after recovery.

Override `Allocator.isBackgroundAllocationAllowed()` and return your application's current decision. Here, `MyFooAllocator`
is the application's allocator from the pool examples above, and `AtomicBoolean` makes the flag safe across threads:

```java
AtomicBoolean automaticTopUp = new AtomicBoolean(true);
Allocator<Foo> allocator = new MyFooAllocator() {
    @Override
    public boolean isBackgroundAllocationAllowed() {
        return automaticTopUp.get();
    }
};

PoolConfig<Foo> config = PoolConfig.<Foo>builder()
    .corePoolsize(2)
    .maxPoolsize(10)
    .build();
GenericObjectPool<Foo> pool = new GenericObjectPool<>(config, allocator);

automaticTopUp.set(false); // Application decides not to create spare resources right now.
// Normal claim/release calls still work, including allocation needed by an explicit claim.
automaticTopUp.set(true);  // The maintenance worker can top up again on a later pass.
```

The numbers are example pool sizes, not limits supplied by the library. With no core pool size configured, there is no
automatic top-up to pause. Returning `false` is not an allocation error and keeps no pool capacity reserved. Existing
resources, expiration and disposal continue normally; an allocation already underway may still finish.

With the settings above, two existing connections or one connection and one pending allocation already cover the
target. The worker leaves your callback alone until a gap appears. While you decide, a borrower can still fill
that gap. If space is still needed, the worker reserves it and asks again just before creating the resource.

Keep the check quick and thread-safe. A runtime exception in the check is logged and postpones top-up. This is not a
circuit breaker for explicit claims, and it does not schedule retries or detect service recovery for you. Existing allocators
need no changes: the default returns `true`. This API is available from 2.6.0.

#### Can I take work now?

Suppose your next job loads a large file. You can leave it on disk until the pool has an idle object or room to create one.
Subscribe first and then check, so a return between those two steps cannot be missed.

```java
try (CapacitySubscription changes = pool.onCapacityChange(dispatcher::wakeUp)) {
    if (pool.hasCapacity()) {
        dispatcher.wakeUp();
    }
    dispatcher.runUntilStopped();
}
```

The check reads the latest published number of places. A matching predicate running on another thread
can still take the last place before you claim it. The check itself never waits for that predicate.

The example's dispatcher belongs to your application. Its wake-up should be quick. A change can mean that capacity fell,
and another producer may have taken the last place. Recheck before fetching work. Closing the subscription detaches it.

Use `onCapacityAvailable` to hear only about openings. If you also need to measure waiting, supply
`ClaimOptions.withTimeout(5, SECONDS).onCapacityWait(timer::startIfNeeded)`. The action runs on the claiming thread
outside pool locks and may repeat if another caller wins after a wake-up.

An allocation in progress takes a place. A failed allocation, return or invalidation can make room again.
#### Keep working when every client is busy

Suppose a thumbnail worker can prepare the next image while all rendering clients are occupied.
If a client takes too long to open, the worker should report a timeout. Use `tryClaim` when that difference matters.

```java
Optional<PoolableObject<RenderClient>> client = clients.tryClaim(ClaimOptions.withTimeout(2, SECONDS));
if (client.isPresent()) {
    PoolableObject<RenderClient> lease = client.get();
    try {
        lease.getAllocatedObject().render(image);
    } finally {
        lease.release();
    }
} else {
    prepareNextImage();
}
```

An empty result tells you the pool was full at the instant of the claim. The two seconds are available for work
such as opening and validating a client. Expiry throws `java.util.concurrent.TimeoutException`. Cancellation and
allocator failures still reach the caller. If your job stops while another caller is choosing an object,
the pool leaves any unused object available for the next job. If another layer already started the clock, use `tryClaimWithContext(context)`.

#### Skip a capacity wait

Use `claimIfAvailable()` to skip the wait for a place. The normal allocation and validation steps can still take time.
If you are coordinating a larger operation, pass its running `AllocationContext` to `claimIfAvailable(context)`.
A successful claim still needs release or invalidation. See [#27](https://github.com/bbottema/generic-object-pool/issues/27).

When several layers share a claim, use `withoutCapacityWait()` to carry this choice through each layer.
For example, try once for a matching resource while keeping a two-second budget for work such as validation.

```java
AllocationContext attempt = ClaimOptions.withTimeout(2, SECONDS).start().withoutCapacityWait();
PoolableObject<Foo> matching = pool.claimMatchingWithContext(eligible, attempt);
if (matching != null) {
    try {
        process(matching.getAllocatedObject());
    } finally {
        matching.release();
    }
}
```

An empty pool returns `null` immediately for a matching claim. The claim still respects cancellation and the
original deadline. A zero total budget expires even before the pool can check for a match.

#### Claim / release API

Claiming objects from the pool (blocking):
```java
// borrow an object and block until available
PoolableObject<Foo> obj = pool.claim();
````

Claiming objects from the pool (blocking until timeout):
```java
PoolableObject<Foo> obj = pool.claim(1, TimeUnit.SECONDS); // null if timed out
````

Claiming an already available object matching a predicate:
```java
PoolableObject<Foo> obj = pool.claimMatching(
	poolable -> poolable.idleAgeMs() >= TimeUnit.MINUTES.toMillis(5),
	1,
	TimeUnit.SECONDS);

if (obj != null) {
	try {
		obj.getAllocatedObject().ping();
		obj.release();
	} catch (IOException e) {
		obj.invalidate();
	}
}
````

The predicate is evaluated while the pool claim lock is held, so keep it fast and side-effect free. Run slow work such as ping/keep-alive checks after the object has been claimed.

Releasing Objects back to the Pool:
```java
PoolableObject<Foo> obj = pool.claim();
obj.release(); // make available for reuse
// or
obj.invalidate(); // remove from pool, deallocating
````

Invalidation wakes ordinary callers that are already waiting for capacity. With a core size of zero, a waiting
caller can create a replacement; a configured core pool also replenishes itself. Final cleanup remains asynchronous
and need not finish before a replacement can be used. Matching claims still only take available objects: they do not
allocate replacements themselves.

#### Optional cancellation and a total acquisition budget

For example, a cancelled export job should stop waiting for another database connection. Create the control before
starting its worker, then retain it in the job's stop handler:

```java
ClaimControl claimControl = new ClaimControl();
ClaimOptions options = ClaimOptions.withTimeout(30, TimeUnit.SECONDS)
    .withClaimControl(claimControl);

// On the job's worker; still an ordinary blocking call.
PoolableObject<Foo> resource = pool.claim(options);
// null: budget expired. CancellationException: stop requested. InterruptedException: worker interrupted.
if (resource != null) {
    try {
        resource.getAllocatedObject().doWork();
    } finally {
        resource.release();
    }
}

// In the stop handler, potentially on another thread:
claimControl.requestCancellation();
```

Creating a control does not cancel anything. A control is thread-safe and one-shot; options are immutable and reusable.
Each call starts a new monotonic budget covering selection by an outer pool, lock waiting, availability and preparation.
`claimMatching(predicate, options)` has the same contract but never allocates resources. Zero budget starts no preparation.
The legacy timeout methods retain their existing wait semantics; they do not gain a total deadline implicitly.

Pool integrations can correlate one running claim across layers using `context.getClaimIdentity()`. The opaque object
is unique to each `ClaimOptions.start()` call; `limitedTo(...)` keeps the same identity while narrowing its budget.
For example, register a caller's observation by that identity before `claimWithContext(context)`, then remove it in
`finally` after the claim settles. It is not a resource ID or a reusable job ID. Ordinary callers need no extra wiring.

Cancellation ends at handoff: requesting it after `claim` returns does not revoke the borrowed resource. It does not
interrupt an executor thread. Allocator callbacks run on the claiming thread (core replenishment remains pool-owned),
and allocation/reuse/release preparation remains serialized per pool. Final deallocation runs on the cleanup worker.

Override `allocate(AllocationContext)` or `allocateForReuse(resource, AllocationContext)` to cooperate: check
`context.throwIfCancellationRequested()`, use `context.getRemainingTime(unit)` for your own I/O timeout, and optionally
register a quick, non-blocking abort action with `context.onCancellation(...)`. An earlier request invokes that handler
immediately. Handler runtime exceptions are logged and ignored. Close registrations when their resource is no longer
owned; the pool also detaches them before handoff. An allocator must clean up anything it creates but never returns.

An old allocator that blocks in `allocate()` remains supported, but cannot be forcibly stopped: cancellation is recorded
promptly, then the claim waits for allocation to exit and disposes any late resource instead of handing it off. Required
cleanup can also outlast the acquisition budget. New context-aware claims settle only after that cleanup finishes;
cleanup failures are reported (or suppressed on the original failure), not treated as successful disposal. A preparation
exception after cancellation was requested is retained as the cause of `CancellationException`.

`invalidate()` still only schedules cleanup. If physical disposal matters, use
`resource.getDisposalCompletion().toCompletableFuture().get()`. A healthy `release()` does not complete this stage;
the resource is still reusable. Each returned stage is detached from the pool's internal signal. Keep non-async stage
callbacks short because they can run on the cleanup worker. Ask for a separate view for each independent
observer. If one observer throws, other views still receive the outcome and the worker can dispose of the
next resource. Your application remains responsible for the stages it attaches to its own view.

If a deallocator throws, its resource's completion carries the cause. The worker continues with
the other resources. A failed capacity notification cannot prevent the next listener from running.
If an allocator written in another JVM language throws a checked exception outside the claim or
return contract, the pool retires its reservation and reports the cause through an `IllegalStateException`.

#### Shutting down a pool

Call `shutdown()` when you finish using the pool. Return any objects you still hold before waiting.
The pool wakes waiting borrowers immediately and uses its disposal worker to finish cleanup. It can
drain even if the thread factory can no longer supply another thread. Cancelling one caller's future
only stops that wait. Another call observes the same cleanup through a fresh future.

```java
Future<?> shutdownSequence = pool.shutdown();

// Wait on the application thread after returning the last borrowed object.
shutdownSequence.get(10, TimeUnit.SECONDS);
```

#### Creating your objects

Implementing a simple Allocator to create your objects when populating the pool either eagerly or lazily.
Every method except `allocate` is optional:
```java
static class FooAllocator extends Allocator<Foo> {
	/**
	 * Initial creation and initialization.
	 * Called when claim comes or when pool is eagerly loading for core size.
	 */
	@Override
	public AtomicReference<Integer> allocate() {
		return new Foo();
	}
}
```

More comprehensive life cycle management:
```java
static class FooAllocator extends Allocator<Foo> {
	/**
	 * Initial creation and initialization.
	 * Called when claim comes or when pool is eagerly loading for core size.
	 */
	@Override
	public AtomicReference<Integer> allocate() {
		return new Foo();
	}
	
	/**
	 * Uninitialize an instance which has been released back to the pool, until it is claimed again.
	 */
	@Override
	protected void deallocateForReuse(Foo object) {
		object.putAtRest();
	}
	
	/**
	 * Reinitialize an object so it is ready to be claimed.
	 */
	@Override
	protected void allocateForReuse(Foo object) {
		object.reinitialize();
	}
	
	/**
	 * Clean up an object no longer needed by the pool.
	 */
	@Override
	protected void deallocate(Foo object) {
		object.clear();
	}
}
```

#### Metrics

```java
PoolMetrics metrics = pool.getPoolMetrics();
metrics.getCurrentlyClaimed(); // currently claimed by threads and not released yet
metrics.getCurrentlyWaitingCount(); // currently waiting threads that want to claim
metrics.getCorePoolsize(); // number of instances to auto allocated (eager loading)
metrics.getMaxPoolsize(); // max number of objects allowed at all times
metrics.getCurrentlyAllocated(); // available + claimed objects
metrics.getTotalAllocated(); // total number of allocations during pool's existence
metrics.getTotalClaimed(); // total number of claims during pool's existence
```

For idle maintenance, `PoolableObject#idleAgeMs()` reports how long an object has been available for claiming. It returns 0 while the object is claimed.

To name or configure the pool's two maintenance threads, supply a `ThreadFactory`.
Return a fresh, unstarted thread for each task. The pool starts both before allowing automatic
allocation. If either worker cannot start, construction fails and any started worker exits.

```java
PoolConfig<Foo> poolConfig = PoolConfig.<Foo>builder()
   .maxPoolsize(4)
   .threadFactory(new MyCustomThreadFactory())
   .build();
```

#### Other Expiry strategies

You can expire objects based on age since creation or age since last allocation. For these use:
* `TimeoutSinceCreationExpirationPolicy`
* `TimeoutSinceLastAllocationExpirationPolicy`

You can also spread the expiry around in a bandwidth to avoid having everything expire at the same time, hogging system resources. for these use:
* `SpreadedTimeoutSinceCreationExpirationPolicy`
* `SpreadedTimeoutSinceLastAllocationExpirationPolicy`

You can also combine multiple expirations, by passing instances of them as a set to:
* `CombinedExpirationPolicies`

Since 2.5.1, creation-age and last-allocation policies remain distinct even when their timeout values or randomized bounds match. Matching configurations of the same policy type still represent one rule.

Finally, you can extend any of these or create your own from scratch by implementing:
* `ExpirationPolicy`

To aid you in creating your own expiry policy, you can calculate and store an expiry age on the poolable object:
```java
poolableObject.getExpiries().put(this, calculatedAge);
Long previouslyCalculateAge = poolableObject.getExpiries().get(this);
```
You can always extend one the abstract classes `SpreadedTimeoutExpirationPolicy` and `TimeoutExpirationPolicy`, which do this for you.
