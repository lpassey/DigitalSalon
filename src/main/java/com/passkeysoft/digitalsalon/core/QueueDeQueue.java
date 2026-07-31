package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.Submission;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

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
 *   <li>Construct {@link QueueDeQueue}{@code (capacity, tron, mcp)}</li>
 *   <li>Start the MCP service thread ({@code new Thread(mcp, "mcp-service").start()})</li>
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

    /**
     * Bounded submission queue. Submissions are placed here by HTTP handler
     * threads via {@link #submit} and drained by the MCP service thread via
     * {@link #getSubmission}.
     */
    private final BlockingQueue<Submission> queue;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a QueueDeQueue wiring Tron and MCP together.
     *
     * @param capacity the maximum number of pending submissions the queue will
     *                 hold; submissions offered when the queue is full are
     *                 rejected immediately
     * @param tron the Tron instance that implements the SSE broadcast
     * @param mcp  the MasterControlProgram that processes submissions
     */
    public QueueDeQueue( int capacity, TronFacade tron, MasterControlProgram mcp )
    {
        this.tron = tron;
        this.mcp  = mcp;
        this.queue = new LinkedBlockingQueue<>( capacity );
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
    public void sendError( String salonId, int participantId, String connectionId, String message )
    {
        tron.sendError( salonId, participantId, connectionId, message );
    }

    @Override
    public void setDone( String connectionId )
    {
        tron.setDone( connectionId );
    }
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
        if ( !queue.offer( submission ) )
        {
            tron.sendError( submission.salonId, submission.participantId,
                    submission.connectionId,
                    "Server is busy — please try again in a moment." );
            return -1;
        }
        return queue.size();
    }

    // -------------------------------------------------------------------------
    // GetSubmission
    // -------------------------------------------------------------------------

    /**
     * Blocks until a submission is available in the queue and returns it.
     * Called by the MCP service thread in its processing loop.
     *
     * @return the next submission to process
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    public Submission getSubmission() throws InterruptedException
    {
        return queue.take();
    }
}
