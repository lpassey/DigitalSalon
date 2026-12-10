package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import java.util.List;

/**
 * Delivers messages to logged-in human participants in a Salon.
 *
 * <p>The broadcast contract is fire-and-forget from the MCP's perspective.
 * The MCP calls {@code broadcast()} and considers its responsibility
 * complete regardless of delivery outcome.</p>
 */
public interface Broadcaster
{
    /**
     * Delivers a list of Acknowledgements to all logged-in human
     * participants in the relevant Salon.
     *
     * @param acknowledgements the Acknowledgements to deliver; never null,
     *                         may be empty
     */
    void broadcast( List<Acknowledgement> acknowledgements );

    void sendError( String connectionId, String message );

    void setDone( String connectionId );

    void setRedirect( String connectionId, String salonId, int waiter );
    
    /**
     * Tells every open page of the Salon to rebuild its conversation view.
     *
     * @param salonId the Salon whose pages must reload
     */
     void reload( String salonId );
}
