package com.passkeysoft.digitalsalon.core;

/**
 * Implemented by any class that can accept a {@link QueueDeQueue} reference
 * after construction. Extracted to allow test doubles without a real
 * {@link Tron} instance.
 */
public interface QueueAcceptor
{
    void setQueue( QueueDeQueue queue );
}
