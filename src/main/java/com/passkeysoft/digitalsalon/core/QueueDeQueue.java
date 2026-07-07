package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.Submission;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;

/**
 * Mediates between the HTTP layer ({@link Tron}) and the service layer
 * ({@link MasterControlProgram}), decoupling the two entirely.
 *
 * <p>Neither Tron nor MCP holds a reference to the other. Any caller
 * that can reach {@link #submit(Submission)} and provide a
 * {@link Broadcaster} implementation can participate in the Digital
 * Salon — HTTP, CLI, or any other transport.</p>
 *
 * <p>For MVP, {@link #submit(Submission)} calls
 * {@link MasterControlProgram#processSubmission(Submission)} directly
 * on the calling thread. The {@link java.util.concurrent.BlockingQueue}
 * and service thread that replace this synchronous call are added in a
 * later iteration without touching Tron or MCP.</p>
 *
 * <p>Construction order in {@link DigitalSalon}:
 * <ol>
 *   <li>Construct {@link Tron}</li>
 *   <li>Construct {@link MasterControlProgram}</li>
 *   <li>Construct {@link QueueDeQueue}{@code (tron, mcp)}</li>
 *   <li>Call {@link Tron#setQueue(QueueDeQueue)}</li>
 *   <li>Call {@link MasterControlProgram#setQueue(QueueDeQueue)}</l->
 *   <li>Call {@link Tron#start()}</li>
 * </ol>
 * </p>
 */
public class QueueDeQueue implements Broadcaster
{
    /** The HTTP layer broadcaster — the actual SSE push implementation. */
    private final TronFacade tron;

    /** The service layer — owns contribution persistence and LLM dispatch. */
    private final MasterControlProgram mcp;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a QueueDeQueue wiring Tron and MCP together.
     *
     * @param tron the Tron instance that implements the SSE broadcast
     * @param mcp  the MasterControlProgram that processes submissions
     */
    public QueueDeQueue( TronFacade tron, MasterControlProgram mcp )
    {
        this.tron = tron;
        this.mcp  = mcp;
        tron.setQueue( this );
        mcp.setQueue( this );
    }

    // -------------------------------------------------------------------------
    // Broadcaster implementation
    // -------------------------------------------------------------------------

    /**
     * Delivers acknowledgements to all logged-in participants by delegating
     * to {@link Tron#broadcast(List)}.
     *
     * @param acks the acknowledgements to broadcast
     */
    @Override
    public void broadcast( List<Acknowledgement> acks )
    {
        tron.broadcast( acks );
    }

    @Override
    public void sendError( String salonId, int participantId, String message ) { tron.sendError( salonId, participantId, message );}

    // -------------------------------------------------------------------------
    // Submit
    // -------------------------------------------------------------------------

    /**
     * Accepts a submission from the HTTP layer and arranges for it to be
     * processed by the MCP.
     *
     * <p>For MVP, calls {@link MasterControlProgram#processSubmission(Submission)}
     * directly on the calling thread. The queue depth returned is always 0
     * until the {@link java.util.concurrent.BlockingQueue} is implemented.</p>
     *
     * <p>TODO: replace direct call with {@code BlockingQueue.put(submission)}
     * and implement a service thread that calls
     * {@link #getSubmission()} in a loop.</p>
     *
     * @param submission the submission to process
     * @return the current queue depth; always 0 for MVP
     */
    public int submit( Submission submission )
    {
        try
        {
            mcp.processSubmission( submission );
        }
        catch ( SQLException | IOException e )
        {
            System.err.println( "QueueDeQueue.submit: failed to process submission: "
                    + e.getMessage() );
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // GetSubmission (future use)
    // -------------------------------------------------------------------------

    /**
     * Blocks until a submission is available in the queue and returns it.
     *
     * <p>Not yet implemented. Reserved for the service thread that will
     * replace the synchronous {@link #submit(Submission)} call in a later
     * iteration.</p>
     *
     * <p>TODO: implement using {@link java.util.concurrent.BlockingQueue#take()}.</p>
     *
     * @return the next submission to process
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    public Submission getSubmission() throws InterruptedException
    {
        throw new UnsupportedOperationException(
                "QueueDeQueue.getSubmission() not yet implemented. "
                + "Service thread is deferred to a later iteration." );
    }
}
