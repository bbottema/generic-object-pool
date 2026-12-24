package org.bbottema.genericobjectpool;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.Builder;
import lombok.Value;
import lombok.experimental.NonFinal;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

@Builder
@NonFinal@Value
@SuppressFBWarnings(value = "RCN_REDUNDANT_NULLCHECK_OF_NONNULL_VALUE", justification = "Generated code")
public class PoolConfig<T> {
	/**
	 * Determines how large the pool is allowed to grow. Can be unbounded by using {@link Integer#MAX_VALUE}.
	 */
	private final int maxPoolsize;
	/**
	 * Determines how many objects should be kept allocated even without claims. For unbounded pools, be careful not to provide a large
	 * number, or else the pool will run out of memory.
	 */
	private final int corePoolsize;
	/**
	 * Use this to control how the pool creates its maintenance threads. The factory should return a new,
	 * unstarted thread for each task. The default is {@link Executors#defaultThreadFactory()}.
	 * <p>
	 * The pool starts one worker for automatic top-up and one for expiration and disposal.
	 * Both must start successfully before top-up can open a resource. The disposal worker also drains the pool.
	 */
	@NotNull private final ThreadFactory threadFactory;
	@NotNull private final ExpirationPolicy<T> expirationPolicy;
	
	@SuppressWarnings("unused")
	private PoolConfig(int maxPoolsize, int corePoolsize, @Nullable ThreadFactory threadFactory, @Nullable ExpirationPolicy<T> expirationPolicy) {
		this.maxPoolsize = maxPoolsize;
		this.corePoolsize = corePoolsize;
		this.threadFactory = (threadFactory != null) ? threadFactory : Executors.defaultThreadFactory();
		this.expirationPolicy = (expirationPolicy != null) ? expirationPolicy : ExpirationPolicy.NeverExpirePolicy.<T>getInstance();
		
		if (maxPoolsize <= 0) {
			throw new IllegalArgumentException("Pool size should have a max size of at least one");
		}
		if (corePoolsize > maxPoolsize) {
			throw new IllegalArgumentException("Core pool size cannot be bigger than the pool's max size");
		}
	}
}
