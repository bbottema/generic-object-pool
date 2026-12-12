package org.bbottema.genericobjectpool;

/** Stop receiving capacity changes when your producer or pool is retired. Closing twice is harmless. */
@FunctionalInterface
public interface CapacitySubscription extends AutoCloseable {
    /** Detaches the listener. A notification already in progress may still finish. */
    @Override void close();
}
