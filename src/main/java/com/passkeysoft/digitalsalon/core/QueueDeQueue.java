package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.Submission;

import com.passkeysoft.digitalsalon.ui.Tron;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Mediates messages between the user layer (e.g. {@link Tron}) and
 * the service layer ({@link MasterControlProgram}).
 *
 * <p>Construction order in {@link DigitalSalon}:
 * <ol>
 *   <li>Construct {@link MasterControlProgram}</li>
 *   <li>Construct a {@link UserFacade}</li>
 *   <li>Construct {@link QueueDeQueue}{@code (capacity, facade, mcp)}, which calls
 *   <ol>
 *   <li>{@link UserFacade#setQueue(QueueDeQueue)}</li>
 *   <li>{@link MasterControlProgram#setQueue(QueueDeQueue)}</li>
 *   </ol></li>
 *   <li>Start the MCP service thread ({@code new Thread(mcp, "mcp-service").start()})</li>
 *   <li>Start the UserFacade</li>
 * </ol>
 * </p>
 */
public class QueueDeQueue implements Broadcaster
{
    /** The user layer broadcaster — broadcasts messages to connected
     *  user interfaces. Holds a reference to this instance.
     */
    private final UserFacade facade;

    /** The service layer — owns contribution persistence and LLM dispatch.
     *  Holds a reference to this instance.
     */
    private final MasterControlProgram mcp;

    /**
     * Bounded submission queue. Submissions are placed here by the UserFacade
     * thread via {@link #submit} and drained by the MCP service thread via
     * {@link #getSubmission}.
     */
    private final BlockingQueue<Submission> queue;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a QueueDeQueue object, wiring a Facade and MCP together
     * by calling {@code setQueue()} on each object
     *
     * @param capacity the maximum number of pending submissions the queue will
     *                 hold; submissions offered when the queue is full are
     *                 rejected immediately
     * @param facade the UserFacade instance that implements the broadcast function
     * @param mcp  the MasterControlProgram that processes submissions
     */
    public QueueDeQueue( int capacity, UserFacade facade, MasterControlProgram mcp )
    {
        this.facade = facade;
        this.mcp  = mcp;
        this.queue = new LinkedBlockingQueue<>( capacity );
        facade.setQueue( this );
        mcp.setQueue( this );
    }

    // -------------------------------------------------------------------------
    // Broadcaster implementation
    // -------------------------------------------------------------------------

    /**
     * Delivers acknowledgements to all logged-in participants by delegating
     * to {@link UserFacade#broadcast(List)}.
     *
     * @param acks the acknowledgements to broadcast
     */
    @Override
    public void broadcast( List<Acknowledgement> acks )
    {
        facade.broadcast( acks );
    }

    @Override
    public void sendError( String connectionId, String message )
    {
        facade.sendError( connectionId, message );
    }

    @Override
    public void setDone( String connectionId )
    {
        facade.setDone( connectionId );
    }

    @Override
    public void setRedirect( String connectionId, String salonId, int waiter )
    {
        facade.setRedirect( connectionId, salonId, waiter );
    }
    
    @Override
    public void reload( String salonId )
    {
        facade.reload( salonId );
    }
    
    // -------------------------------------------------------------------------
    // Submit
    // -------------------------------------------------------------------------

    /**
     * Accepts a submission from the user layer and arranges for it to be
     * processed by the MCP, by placing the submission in the incoming
     * submission queue.
     *
     * @param submission the submission to process
     * @return the current queue depth, or -1 if the server is busy or the queue is full
     */
    public int submit( Submission submission )
    {
        if ( !queue.offer( submission ) )
        {
            facade.sendError( submission.connectionId,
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
