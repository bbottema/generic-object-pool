package org.bbottema.genericobjectpool;

import lombok.experimental.UtilityClass;

import java.util.function.BiConsumer;

/** Keep foreground failures visible and keep background workers available for the next resource. */
@UtilityClass
class CallbackFailure {
	static RuntimeException propagate(final Throwable failure) {
		if (failure instanceof Error) {
			throw (Error) failure;
		}
		if (failure instanceof RuntimeException) {
			return (RuntimeException) failure;
		}
		return new IllegalStateException("A pool callback threw an undeclared checked exception", failure);
	}

	static void report(final BiConsumer<String, Throwable> logger, final String message, final Throwable failure) {
		rethrowIfFatal(failure);
		try {
			logger.accept(message, failure);
		} catch (Throwable loggingFailure) {
			// Formatting application exceptions can itself fail. Never log recursively from this path.
			rethrowIfFatal(loggingFailure);
		}
	}

	private static void rethrowIfFatal(final Throwable failure) {
		if (failure instanceof VirtualMachineError || failure instanceof ThreadDeath) {
			throw (Error) failure;
		}
	}
}
