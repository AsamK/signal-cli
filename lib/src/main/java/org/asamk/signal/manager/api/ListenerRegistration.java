package org.asamk.signal.manager.api;

/**
 * Returned when registering a listener, can be closed to remove the listener again.
 */
public interface ListenerRegistration extends AutoCloseable {

    @Override
    void close();
}
