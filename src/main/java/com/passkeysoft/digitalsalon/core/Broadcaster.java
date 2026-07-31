package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import java.util.List;

/**
 * Delivers Acknowledgements to logged-in human participants in a Salon.
 *
 * <p>The MCP holds a reference to a {@code Broadcaster} implementation
 * and calls {@link #broadcast} after each conversation-visible contribution
 * is persisted. The MCP never implements this interface itself.</p>
 *
 * <p>Proposed implementations:</p>
 * <ul>
 *   <li><strong>Tron</strong> — delivers Acknowledgements to logged-in
 *       participants via WebSocket (transport TBD).</li>
 *   <li><strong>CLI</strong> — prints the Acknowledgement to stdout.</li>
 * </ul>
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

    void sendError( String salonId, int participantId, String connectionId, String message );

    void setDone( String connectionId );
}
