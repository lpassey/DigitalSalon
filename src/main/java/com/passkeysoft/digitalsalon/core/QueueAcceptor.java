package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.ui.Tron;

/**
 * Implemented by any class that can accept a {@link QueueDeQueue} reference
 * after construction. Extracted to allow test doubles without a real
 * {@link Tron} instance.
 */
public interface QueueAcceptor
{
    void setQueue( QueueDeQueue queue );
}
