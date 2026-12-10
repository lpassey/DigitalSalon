package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.passkeysoft.digitalsalon.api.AIClient;
import com.passkeysoft.digitalsalon.api.ClientInstantiationException;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.ParticipantModelRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.ParticipantInstructionsRecord;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.InvocationContext;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import com.passkeysoft.digitalsalon.tool.McpToolInstance;

import com.passkeysoft.digitalsalon.vcs.SvnFileStore;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.NotNull;

import static com.passkeysoft.digitalsalon.api.AIClient.MAPPER;
import static com.passkeysoft.digitalsalon.core.Helpers.deleteDirectoryTree;

/**
 * The Master Control Program — the service layer of the Digital Salon.
 *
 * <p>The MCP accepts contributions from any caller (Tron, CLI, or other
 * UI), persists them, dispatches LLM calls, and delivers results to
 * logged-in participants via a {@link Broadcaster}. It has no knowledge
 * of HTTP, WebSocket, or any other transport — those concerns belong to
 * the caller.</p>
 *
 * <p>The MCP is application-global. A single instance manages all Salons.
 * Salon directories are created lazily on first contribution to a given
 * Salon.</p>
 *
 * <p>For the full processing sequence, broadcast rules, and tool call
 * loop specification, see <strong>Part 8 — MCP Process</strong>.</p>
 */
public class MasterControlProgram implements Runnable
{
    // -------------------------------------------------------------------------
    // Instance fields
    // -------------------------------------------------------------------------

    /**
     * Manages participant and model registry operations. Shared across
     * all Salons. Owns {@code participant.db} in the program data directory.
     */
    private final ParticipantManager participantManager;

    /**
     * Manages contribution persistence and AIRequest compilation for all
     * Salons. Routes each operation to the correct Salon subdirectory by
     * Salon ID.
     */
    private final ContributionManager contributionManager;

    /**
     * Manages tool definitions available for LLM invocations. Reads from
     * {@code tool.db} in the program data directory. The MCP queries this
     * manager at invocation time to populate the {@link GenerationConfig}
     * tools list for each {@link #prompt} call.
     */
    private final ToolDefinitionManager toolDefinitionManager;

    /**
     * Delivers Acknowledgements to logged-in human participants. Provided
     * by the caller at construction time. Never null.
     */
    private QueueDeQueue queuer;

    private final HttpClient httpClient;
    private final Path programDataDirectory;
    private final String salonDirectory;
    private final String systemUser;
    private final String systemPass;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs the MCP, initializes the ParticipantManager and
     * ContributionManager, and stores the Broadcaster for later use.
     *
     * <p>Safe to call once at application startup. Both managers
     * initialize their databases lazily — no explicit setup calls are
     * needed after construction.</p>
     *
     * @param programDataDirectory absolute path to the program data
     *                             directory; {@code participant.db} is
     *                             located here
     * @param salonDirectory       name of the salon directory as an immediate child
     *                             of the programDataDirectory
     * @throws SQLException if ParticipantManager table initialization fails
     */
    public MasterControlProgram( Path   programDataDirectory,
                                 String salonDirectory,
                                 String systemUser,
                                 String systemPass )
            throws SQLException
    {
        this.programDataDirectory = programDataDirectory;
        this.salonDirectory = salonDirectory;
        this.systemUser = systemUser;
        this.systemPass = systemPass;
        Path pd = programDataDirectory.toAbsolutePath();
        this.participantManager  = new ParticipantManager( programDataDirectory );
        this.contributionManager = new ContributionManager( participantManager, programDataDirectory.resolve( salonDirectory ));
        this.toolDefinitionManager = new ToolDefinitionManager( programDataDirectory );
        this.httpClient = HttpClient.newBuilder()
                .version( HttpClient.Version.HTTP_2 )
                .connectTimeout( Duration.ofSeconds( 30 ))
                .build();
    }

    public void setQueue( QueueDeQueue qdq )
    {
        queuer = qdq;
    }


    private void setDone( Submission submission )
    {
        queuer.setDone( submission.connectionId );
        try
        {
            participantManager.updateLastAlerted( submission.salonId, submission.participantId,
                    Instant.now().toEpochMilli() + 5000, false );
        }
        catch (SQLException ignore) { }
    }

    private void setRedirect( Submission submission, int waiter )
    {
        queuer.setRedirect( submission.connectionId, submission.salonId, waiter );
        try
        {
            participantManager.updateLastAlerted( submission.salonId, submission.participantId,
                    Instant.now().toEpochMilli() + 5000, false );
        }
        catch (SQLException ignore) { }
    }
    // -------------------------------------------------------------------------
    // Service thread
    // -------------------------------------------------------------------------

    /**
     * Entry point for the MCP service thread.
     *
     * <p>Loops indefinitely, blocking on {@link QueueDeQueue#getSubmission()}
     * until a {@link Submission} is available, then calling
     * {@link #processSubmission(Submission)} on the current thread. Exits
     * cleanly when the thread is interrupted (e.g. on application shutdown).</p>
     *
     * <p>Exceptions from {@link #processSubmission} that escape its own
     * internal catch blocks — currently only {@link SQLException} and
     * {@link IOException} propagated from {@link #prompt} — are logged and
     * discarded so that a single failed submission does not kill the thread.</p>
     */
    @Override
    public void run()
    {
        while ( !Thread.currentThread().isInterrupted() )
        {
            Submission submission = null;
            try
            {
                submission = queuer.getSubmission();
                processSubmission( submission );
                Thread.sleep(100 );     // Let other threads run
            }
            catch(InterruptedException e )
            {
                Thread.currentThread().interrupt();
                break;
            }
            catch(SQLException | IOException e )
            {
                log.warning( "MasterControlProgram.run: unhandled exception: "
                        + e.getMessage() );
                setDone( submission );
            }
            catch (Throwable odd)
            {
                log.log( Level.SEVERE,
                        "MasterControlProgram.run: unhandled exception", odd );
                if (null != submission)
                {
                    queuer.sendError( submission.connectionId, String.valueOf( odd.getMessage() ));
                    setDone( submission );
                }
            }
        }
        log.info( "MasterControlProgram service thread exiting." );
    }

    // -------------------------------------------------------------------------
    // contribute() — persist a human submission
    // -------------------------------------------------------------------------

    /**
     * Persists a human contribution from the given submission and returns
     * the assigned {@code record_id}.
     *
     * <p>Constructs a {@link ContributionRecord} via
     * {@link ContributionManager#forHumanStatement}, persists it via
     * {@link ContributionManager#add}, and returns the assigned
     * {@code record_id}. Returns {@code -1} if persistence fails.</p>
     *
     * <p>This method is the straight-line precursor to the full
     * submission queue processing sequence. Threading and broadcast
     * are added in a subsequent iteration.</p>
     *
     * @param submission the pending submission to persist
     * @return the assigned {@code record_id
     */
    public int contribute( Submission submission )
            throws SQLException, IOException
    {
        // TODO: refactor the forHumanStatement() method to accept a list of
        //  files rather than just the first.
        Path filePath = (submission.fileNames != null)
                ? Path.of( submission.fileNames.getFirst() )
                : null;

        ModelRecord model = participantManager.findModelByNickname( submission.participantId, submission.modelId );
        ContributionRecord record = contributionManager.forHumanStatement(
                submission.salonId,
                submission.participantId,
                submission.utterance,
                null == model ? 0 : model.modelId,
                filePath );

        if (null != submission.customInstruction)
            record.customInstruction = submission.customInstruction;

        contributionManager.add( record );
        return record.contributionId;
    }

    /**
     * Creates a branch of the Salon named in {@code submission.salonId} and
     * returns a Submission that continues in the branch.
     *
     * <ol>
     *   <li>Copies the parent Salon in full into a new Salon named
     *       {@code <parent>-branch}, auto-numbered if that name is taken.</li>
     *   <li>Adds every active participant of the parent (admin or participant
     *       role, from {@link ParticipantManager#getActiveSalonParticipants})
     *       to the branch. Admins of the parent remain admins; the branching
     *       participant becomes an admin.</li>
     *   <li>Replaces each superseded contribution in the branch's copy with
     *       its replacement.</li>
     *   <li>Persists a contribution in the parent announcing the branch.</li>
     * </ol>
     *
     * <p>The salon's Subversion repository is copied if referenced by storageUri.</p>
     *
     * <p>On success, returns a new Submission identical to {@code submission}
     * except that {@code salonId} names the branch. {@code connectionId} is
     * unchanged and {@code newBranch} remains unchanged; {@code processSubmission}
     * uses that flag to send the redirect. The
     * original Submission is returned mostly unchanged if the branching fails.</p>
     *
     * @param submission the branch request; {@code salonId} names the parent
     * @return a Submission whose {@code salonId} names the new branch
     * @throws IOException  if a file operation fails
     */
    private Submission branch( Submission submission)
            throws IOException
    {
        boolean success = false;
        // Derive salonId: strip filesystem-unsafe characters only.
        String salonId = submission.newBranch
                .replaceAll( "[/\\\\:*?\"<>|\\x00-\\x1F]", "" ).strip();
        Path branchDir = programDataDirectory.resolve( salonDirectory )
                .resolve( submission.salonId + "-" + (salonId.isBlank() ? "branch" : salonId) );
        int count = 0;
        while (true)
        {
            try
            {
                Files.createDirectory( branchDir );
                break;
            }
            catch (FileAlreadyExistsException e)
            {
                String name = branchDir.toString();
                if (count == 0)
                    name = name + "-0";
                else
                    name = name.substring( 0, name.lastIndexOf( '-' ) + 1 ) + count;
                count++;
                branchDir = Path.of( name );
            }
        }

        try
        {
            // Copy the parent Salon's directory tree into the branch, hidden files and
            // directories included. contribution.db and its SQLite side files are copied
            // separately
            Path finalSalonDir = programDataDirectory.resolve( salonDirectory ).resolve(
                    submission.salonId ).toAbsolutePath().normalize();
            Path finalBranchDir = branchDir;    // copy of the branchDir just to satisfy the lambda :-(
            final boolean[] isSvn = {false};
            Files.walkFileTree( finalSalonDir, new SimpleFileVisitor<>()
            {
                @Override
                public @NotNull FileVisitResult preVisitDirectory( Path directory, BasicFileAttributes attributes )
                        throws IOException
                {
                    if (".svn".equals( directory.getFileName().toString() ))
                    {
                        // skip repository
                        isSvn[0] = true;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Files.createDirectories( finalBranchDir.resolve(
                            finalSalonDir.relativize( directory )) );
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NotNull FileVisitResult visitFile( Path file, BasicFileAttributes attributes )
                        throws IOException
                {
                    if (   (    finalSalonDir.equals( file.getParent())
                            && file.getFileName().toString().startsWith( "contribution.db" ))
                        || file.getFileName().toString().endsWith( ".save" )
                        || file.getFileName().toString().endsWith( ".new" ))
                        return FileVisitResult.CONTINUE;
                    Files.copy( file, finalBranchDir.resolve(
                                    finalSalonDir.relativize( file )),
                                StandardCopyOption.COPY_ATTRIBUTES );
                    return FileVisitResult.CONTINUE;
                }
            } );
            // Add all the current active salon participants to this new branch.
            List<SalonParticipantRecord> participants = participantManager.getActiveSalonParticipants(
                    submission.salonId );
            List<VcsUser> vcsUsers = new ArrayList<>();
            for (SalonParticipantRecord part : participants)
            {
                if (submission.participantId == part.participantId)
                {
                    part.role = SalonParticipantRecord.ROLE_ADMIN;
                }
                vcsUsers.add( part.getVcsDetails() );
                participantManager.addSalonParticipant( branchDir.getFileName().toString(),
                        part.participantId,
                        part.vcsUsername, part.vcsPassword, part.role );
            }
            if (isSvn[0])
            {
                 try (SvnFileStore fs = new SvnFileStore( branchDir, vcsUsers )){}
            }

            contributionManager.copyContributions( submission.salonId,
                    branchDir.getFileName().toString() );

            ParticipantRecord participant = participantManager.findParticipant(
                    submission.participantId );
            String branchLink = "[" + branchDir.getFileName().toString()
                    .replace( "[", "\\[" ).replace( "]", "\\]" ) + "](../"
                    + URLEncoder.encode( branchDir.getFileName().toString(),
                            StandardCharsets.UTF_8 )
                    .replace( "+", "%20" )
                    + "/conversations)";
            ContributionRecord contribution = contributionManager.forHumanStatement(
                    submission.salonId, submission.participantId, participant.displayName
                            + " has started a new branching Salon in " + branchLink + " to address this comment:\n\n"
                            + submission.utterance,
                    0, null );
            contributionManager.add( contribution );
            success = true;
            // Tell everyone who's watching about the new branch
            List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 1 );
            queuer.broadcast( acks );
        }
        catch (Exception e)
        {
            // a warning message sent off into the ether.
            log.log( Level.WARNING, "branch: " + submission.salonId + " -> " + branchDir, e );
        }
        finally
        {
            if (!success)
            {
                deleteDirectoryTree( branchDir );
                try
                {
                    participantManager.deleteSalonParticipants(
                            branchDir.getFileName().toString() );
                }
                catch (Exception ignore)
                {
                }
                salonId = branchDir.getFileName().toString();
                deleteDirectoryTree( programDataDirectory
                        .resolve( "svn" )
                        .resolve( salonId ));
            }
        }
        if (!success)
        {
            submission.newBranch = null;
            return submission;
        }
        return new Submission( branchDir.getFileName().toString(),
                submission.participantId, submission.connectionId, submission.utterance,
                submission.modelId, submission.newBranch, submission.fileNames,
                submission.toolIds, submission.customInstruction );
    }

    /**
     * Processes a single submission: persists the contribution, then either
     * broadcasts an Acknowledgement (if no model was requested) or dispatches
     * an LLM call via {@link #prompt}. Called by the service thread dequeuer.
     *
     * @param submission the submission to process
     */
    void processSubmission( Submission submission )
            throws SQLException, IOException
    {
        if (submission.utterance != null)
        {
            if (submission.utterance.isBlank())
            {
                if (null == submission.modelId || submission.modelId.isBlank())
                {
                    // No utterance and no model, we don't care if there are files or not
                    setDone( submission );
                    return;
                }
                else
                {
                    // There is a model, so we need a fake utterance
                    ParticipantRecord requester = participantManager.findParticipant(
                            submission.participantId );
                    ModelRecord target = participantManager.findModelByNickname(
                            submission.participantId, submission.modelId );
                    submission.utterance = "[" + requester.displayName + " asks " + target.modelName
                            + " to respond to the conversation so far.]";
                }
            }
        }
        int recordId;
        if (null != submission.utterance) try
        {
            // Save the user contribution and broadcast the acknowledgement.
            if (null != submission.newBranch && !submission.newBranch.isBlank())
            {
                try
                {
                    submission = branch( submission );
                }
                catch (Exception e)
                {
                    submission.newBranch = null;
                }
                if (null == submission.newBranch)
                {
                    queuer.sendError( submission.connectionId,
                            "The branch could not be created. Your contribution was posted here instead." );
                }
            }
            recordId = contribute( submission );
            SalonParticipantRecord submitter  = participantManager.getSalonParticipant( submission.salonId,
                    submission.participantId );
            if (    null != submitter
                && !submission.supersededIds.isEmpty()
                && SalonParticipantRecord.ROLE_ADMIN.equals( submitter .role ))
            {
                for (int supersededId : submission.supersededIds)
                {
                    ContributionRecord replaced = contributionManager.findByContributionId(
                            submission.salonId, supersededId );
                    while (null != replaced && 0 < replaced.supersededById)
                        replaced = contributionManager.findByContributionId(
                                submission.salonId, replaced.supersededById );
                    if (null != replaced )
                        replaced.supersede( recordId );
                }
                queuer.reload( submission.salonId );
            }
            else
            {
                List<Acknowledgement> acks =
                        contributionManager.acknowledge( submission.salonId, -1, 1 );
                queuer.broadcast( acks );
                if (null != submission.newBranch && !submission.newBranch.isBlank())
                    setRedirect( submission,
                            null == submission.modelId ? 0 : recordId );  // submission will hold the old connectionId;
            }
        }
        catch ( Exception ex )
        {
            queuer.sendError( submission.connectionId, ex.getMessage() );
            setDone( submission );
            return;
        }
        // the new branch may have been sanitized
        // If the submission also has a modelId send a new context to the selected model.
        if ( null != submission.modelId )
        {
            try
            {
                prompt( submission );
            }
            catch (ClientInstantiationException e )
            {
                // TODO: solve this problem at the very least we must record a scar
                log.log( Level.SEVERE,
                        "processSubmission: persist/acknowledge failed for salon "
                                + submission.salonId + ", participant " + submission.participantId, e );
                queuer.sendError( submission.connectionId, e.getMessage() );
            }
        }
        setDone( submission );
    }

    // -------------------------------------------------------------------------
    // Instruction file resolution
    // -------------------------------------------------------------------------

    /**
     * Returns the Salon-level system instruction for the given provider class,
     * resolved from the repository using a two-level fallback:
     *
     * <ol>
     *   <li>Salon {@code /{salonId}/{className}.md} — Salon-specific
     *       augmentation, Salon admin scope</li>
     *   <li>Salon {@code /{salonId}/default.md} — fallback if no
     *       provider-specific file exists at Salon level</li>
     * </ol>
     *
     * <p>Returns {@code null} if neither file exists, which causes
     * {@link GenerationConfig.Builder#instruction} to silently skip this
     * layer.</p>
     *
     * @param sp   the SalonParticipantRecord holding the salonId and a
     *             participant's credentials.
     * @param className the simple class name of the target AIClient subclass
     * @return the Salon-level instruction string, or {@code null} if not found
     */
    private String getSalonInstruction( SalonParticipantRecord sp, String className )
    {
        if (null == sp)
            return null;
        Path salonDir = programDataDirectory
                .resolve( salonDirectory )
                .resolve( sp.salonId )
                .resolve( "instructions" );
        String content = "";
        try
        {
            content = Files.readString( salonDir.resolve(  className + ".md" ));
        } catch (IOException ignore ) {}    // couldn't read the file, just move on
        if ( content.isBlank() ) try
        {
            content = Files.readString( salonDir.resolve( "default.md" ));
        } catch (IOException ignore ) {}    // ditto
        if (content.indexOf( '\r' ) >= 0)
                content = content.replace( "\r\n\r\n", "\n" );
        return content;
    }

    private String getUserInstructions( Submission submission )
            throws SQLException
    {
        List<ParticipantInstructionsRecord> userInstructions =
                participantManager.getUserInstructions(
                submission.participantId, submission.salonId );
        Path salonDir = programDataDirectory
                .resolve( salonDirectory )
                .resolve( submission.salonId )
                .resolve( "instructions" );
        
        StringBuilder instructions = new StringBuilder();
        for ( ParticipantInstructionsRecord ins : userInstructions)
        {
            String content = "";
            if (ins.participantModelId == 0)
            {
                try
                {
                    content = Files.readString( salonDir.resolve(  ins.fileName ));
                    if (null != content && !content.isBlank())
                        instructions.append( content ).append( "\n\n" );
                } catch (IOException ignore ) {}    // couldn't read the file, just move on
            }
            else
            {
                ParticipantManager.ParticipantModelRecord modelRecord =
                        participantManager.findParticipantModel(
                        submission.participantId, submission.modelId );
                if (ins.participantModelId == modelRecord.getRecordId())
                {
                    try
                    {
                        content = Files.readString( salonDir.resolve(  ins.fileName ));
                        if (null != content && !content.isBlank())
                            instructions.append( content ).append( "\n\n" );
                    } catch (IOException ignore ) {}    // couldn't read the file, just move on
                }
            }
        }
        return instructions.toString();
    }
    /**
     * Returns the system instruction for the given model, resolved from the
     * repository using a three-level fallback:
     *
     * <ol>
     *   <li>Per-model file named in {@code models.system_instruction} —
     *       model-specific behavioral overrides.</li>
     *   <li>Root/files {@code /{className}.md} — global provider behavior,
     *       system administrator scope.</li>
     *   <li>Root/fines {@code /default.md} — fallback if no provider-specific
     *       file exists at root level.</li>
     * </ol>
     *
     * <p>Returns an empty string if none of the three files exists, which
     * causes {@link GenerationConfig.Builder#instruction} to silently skip
     * this layer.</p>
     *
     * @param modelParticipantId the model id used to look up the ModelRecord
     * @return the resolved instruction string; never null
     */
    private String getSystemInstruction( int modelParticipantId, SalonParticipantRecord sp )
            throws SQLException
    {
        try (IFileStore fileReader = IFileStore.build( programDataDirectory,
                null == sp ? null : List.of( sp.getVcsDetails() )))
        {
            String content = null;

            // Layer 1: per-model file from models.system_instruction
            ModelRecord model = participantManager.findModel( modelParticipantId );
            if (null != model && null != model.systemInstruction)
            {
                content = fileReader.read( model.systemInstruction );
            }
            if (null == content)
            {
                // Layer 2: default.md
                content = fileReader.read( "default.md" );
            }
            return null != content ? content : "";
        }
    }

    /**
     * Runs {@link McpToolInstance#execute} on a dedicated virtual thread and enforces
     * {@code timeout}, so that no {@code McpToolInstance} subclass needs to
     * implement interrupt-checking itself to be safely cancellable.
     *
     * <p><b>Honest limitation:</b> Java cannot forcibly stop a running
     * thread. If {@code execute()} blocks on interruptible I/O (NIO file
     * or network operations, {@code Thread.sleep}, blocking queue calls),
     * interrupting it on timeout works automatically and the underlying
     * call aborts on its own. If {@code execute()} is doing uninterrupted,
     * non-blocking CPU work — a tight loop that never checks
     * {@code Thread.isInterrupted()} and never calls anything blocking —
     * interrupting it has no effect, and this method can only stop
     * <em>waiting</em> for it and return an error; the underlying thread
     * may continue running in the background until it finishes on its own
     * or the JVM exits. There is no complete solution to this in the JVM;
     * a tool doing heavy CPU-bound work should still check
     * {@code Thread.isInterrupted()} periodically as a matter of good
     * practice, not because it is required to be safely cancellable for
     * ordinary I/O-bound tools.</p>
     *
     * @param toolDef   the definition of the tool being invoked
     * @param arguments the JSON arguments string for the tool call
     * @param salonPath the path to the salon targeted for this tool. May be unused.
     * @param instanceData   any instance data as a string for this tool class
     * @param timeout   how long to wait for {@code execute()} before
     *                  abandoning it
     * @return whatever {@code execute()} returned, or an error message if a handled error is thrown
     */
    private String runTool( ToolDefinition toolDef, String arguments,
            Path salonPath, String instanceData, Duration timeout )
    {
        FutureTask<String> future = new FutureTask<>( () ->
        {
            McpToolInstance tool = (McpToolInstance) Class.forName( toolDef.classRecord.className )
                    .getDeclaredConstructor()
                    .newInstance();
            return tool.execute( toolDef.toolName, arguments, salonPath, instanceData );
        } );

        Thread.ofVirtual().name( "tool-" + toolDef.toolName ).start( future );
        try
        {
            return future.get( timeout.toMillis(), TimeUnit.MILLISECONDS );
        }
        catch (TimeoutException e)
        {
            future.cancel( true );
            return McpToolInstance.toErrorResult(
                    "Tool '" + toolDef.toolName + "' did not complete within " + timeout );
        }
        catch (ExecutionException e)
        {
            System.err.println( e.getMessage() );
            return McpToolInstance.toErrorResult(  "Tool '" + toolDef.toolName
                + "' failed inside the server and produced no result."
                + e.getClass().getName() + ": " + McpToolInstance.rootMessage( e )
                + ". The fault is in the tool or its configuration, not in the arguments supplied."
            );
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            future.cancel( true );
            return McpToolInstance.toErrorResult(
                    "Interrupted while waiting for tool '" + toolDef.toolName + "'" );
        }
    }


    private static final Pattern VARIABLE_PATTERN = Pattern.compile( "\\$\\{([^}]+)}" );
    static String resolveVariables( String template, Map<String, String> vars )
    {
        if ( null == template ) return "";

        Matcher matcher = VARIABLE_PATTERN.matcher( template );
        StringBuilder result = new StringBuilder();

        while ( matcher.find() )
        {
            String value;
            String name = matcher.group( 1 );
            if (null != vars && vars.containsKey( name ))
                value = vars.get( name );
            else
                value = System.getenv( name );
            matcher.appendReplacement( result, Matcher.quoteReplacement( null == value ? "" : value ));
        }
        matcher.appendTail( result );
        return result.toString();
    }

    // -------------------------------------------------------------------------
    // prompt() — dispatch LLM call
    // -------------------------------------------------------------------------

    private void jitIt( Submission submission, ContributionRecord toolResult, IFileStore fileReader )
            throws SQLException, IOException
    {

        // This result will not become part of the context. It has been added to
        // the request, but then superseded
        boolean isError = false;
        String result = toolResult.toolParameters;
        Path salonDir = programDataDirectory.resolve( salonDirectory )
                .resolve( submission.salonId );

        if (null == result || result.isBlank())
        {
            // fetch the result from the file system.
            Path resultFile = salonDir.resolve( toolResult.getGroundingBlobFileName());
            if (Files.exists( resultFile ))
            {
                result = Files.readString( resultFile );
            }
            else
                result =
                        """
                                {"content":[
                                  {
                                    "type":"text",
                                    "text":"Error, no result"
                                  }],
                                  "isError":true }
                                """;
        }
        JsonNode tree = null;
        try
        {
            // Don't JIT error messages.
            tree = MAPPER.readTree( result );
            JsonNode errorNode = tree.get( "isError" );
            if (null != errorNode && errorNode.asBoolean())
            {
                isError = true;
            }
        }
        catch (JsonProcessingException ignore)
        {
            isError = true;
            System.out.println("break");
        }
        if (!isError)
        {
            // we're JITting this response. Get the response extract the text and save
            // it to the Salon directory.
            String jit = toolResult.getToolResult();
            StringBuilder jitFile = new StringBuilder();

            // The tool may already have saved the content and named the file in _meta.transient.
            boolean saved = false;

            JsonNode meta = tree.path( "_meta" ).path( "transient" );
            if (null != meta && meta.isArray() && !meta.isEmpty())
            {
                saved = true;
                for (JsonNode filePath : meta)
                {
                    Path path = salonDir.resolve( "files" ).resolve(
                            filePath.asText() );
                    if (!Files.exists( path ))
                    {
                        saved = false;
                    }
                    else
                    {
                        StringJoiner joined = new StringJoiner( "/" );
                        for (Path element :salonDir.resolve( "files" ).relativize( path ))
                        {
                            joined.add( element.toString() );
                        }
                        jitFile.append( "`" ).append( joined )
                               .append( "`," );
                    }
                    // No transient file from the tool: save the result ourselves.
                }
            }
            if (!saved)
            {
                  // save off the result string into a new text file in the files subdirectory
                Path path = // salonDir.resolve( "files" ).resolve(
                        Path.of( submission.participantId
                                + "_" + toolResult.timestamp + ".tool.txt" );
                fileReader.write( path.toString(), toolResult.getToolResult() );
                jitFile.append( "`" ).append(  path.getFileName() ).append( "`," );
            }
            jit = "[System note: this tool result was redacted after the " +
                    "fact to conserve context. It is not the tool's real output. " +
                    "The actual result was already delivered and used in the " +
                    "turn where this call was made. Treat this placeholder as " +
                    "empty, not as new information. The tool result can be read " +
                    "from the file " + jitFile + "]";

            ContributionRecord redacted = contributionManager.forToolResult(
                    submission.salonId,
                    0,
                    toolResult.toolCallName,
                    toolResult.toolCallId,
                    """
                            {
                              "content": [
                                {
                                  "type": "text",
                                  "text": """
                            + MAPPER.writeValueAsString( jit ) +
                            """ 
                                        }
                                      ],
                                      "isError": false
                                    }
                                    """,
                    "",
                    null );
            int redactedId = contributionManager.add( redacted );
            toolResult.supersede( redactedId );
        }
    }


    /**
     * Dispatches an LLM call for the given submission. Called by
     * {@link #processSubmission} when {@code submission.modelId} is non-null.
     *
     * <p>Resolves system instructions in three layers — provider root,
     * Salon-level, and per-submission custom instruction — before building
     * the {@link GenerationConfig} and invoking the model.</p>
     *
     * @param submission the submission whose modelId identifies the target model
     */
    private void prompt( Submission submission )
            throws SQLException, IOException, ClientInstantiationException
    {
        // returns null only when the model record cannot be found. If there is no API Key,
        // this call will succeed, but the apiKey field will be null
        InvocationContext invocation = participantManager.getInvocationForModel(
                submission.participantId, submission.modelId  );
        if (null == invocation)
        {
            // record scar - no model was discovered, so participant ID has to be MCP
            ContributionRecord scar = contributionManager.forScar( submission.salonId,
                    0, "null invocation",
                    "No invocation record for this participant and model "
                     ); // model participant is
            contributionManager.add( scar );
            List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 0 );
            queuer.broadcast( acks );
            return;
        }
        AIClient llm  = AIClient.forModel( invocation.modelName(),
                    "com.passkeysoft.digitalsalon.api." + invocation.clientClass(),
                    invocation.endpoint(), invocation.filesEndpoint(), programDataDirectory, httpClient );
        AIRequest request = contributionManager.buildRequest(
                submission.salonId, 0 );
        Exchange removedExchange = null;
        if (submission.utterance == null)
        {
            boolean removed = false;
            Exchange lastExchange = request.exchanges.getLast();
            for (Part part : lastExchange.parts)
            {
                if (part instanceof AiResponsePart aiPart)
                {
                    if ("RATE_LIMITED".equals(aiPart.failureReason))
                    {
                        removedExchange = request.exchanges.removeLast();
                        break;
                    }
                }
            }
            if (null == removedExchange)
            {
                return; // nothing was removed, so this retry attempt is passé
            }
        }

        SalonParticipantRecord salonParticipant = participantManager
                .getSalonParticipant( submission.salonId, submission.participantId );

        Path salonDir = programDataDirectory.resolve( salonDirectory )
                .resolve( submission.salonId );
        try ( IFileStore fileReader = IFileStore.build(
                salonDir, null == salonParticipant ? null : List.of( salonParticipant.getVcsDetails() )))
        {
            // Build GenerationConfig: three instruction layers in order.
            // Builder.instruction() silently skips null and blank values.
            GenerationConfig.Builder builder = GenerationConfig.builder();

            builder.instruction( getSystemInstruction( invocation.modelParticipantId(), salonParticipant ));
            builder.instruction( participantManager.buildRosterInstruction( submission.salonId ));
            builder.instruction( getSalonInstruction( salonParticipant, llm.getClass().getSimpleName() ));
            builder.instruction( getUserInstructions( submission ));
            for (int toolId : submission.toolIds)
            {
                if (toolId > 0)
                {
                    ToolDefinition requestedTool = toolDefinitionManager.getToolById( toolId );
                    if (null != requestedTool)
                    {
                        builder.tool( requestedTool );
                    }
                }
                else if (toolId == -1)
                    builder.useWebSearch( true );
            }
//            builder.useWebSearch( submission.useWebSearch );
//            toolDefinitionManager.getTools( true ).forEach( builder::tool );

            List<AIResponsePair> response = llm.send( request, builder.build(), invocation.modelName(),
                    invocation.apiKey, fileReader );
         /*
        TODO: if response is null or caught an exception, create a scar.
         */
            for (int i = 0; i < response.size(); i++)
            {
                AIResponsePair pair = response.get( i );
                AIResponse r = pair.assistantTurn;
                ContributionRecord aiContribution;  // The contribution from the model
                if (null != r.toolCallId && !r.toolCallId.isBlank())
                {
                    // tool name has the db id appended.
                    int toolId = Integer.parseInt( r.toolName.substring( r.toolName.lastIndexOf( '_' ) + 1 ));
                    // TODO: bail on number format exception.
                    // ids less than zero are reserved for built in functions.
                    aiContribution = contributionManager.forToolCall(
                            submission.salonId, r.modelParticipantId,
                            r.toolName, r.toolCallId,
                            r.argumentsJson, r.responseText,
                            r.responseId, r.thoughtSignature );
                    // Save The tool Call
                    contributionManager.add( aiContribution );
                    // Build the tool response. Start by calling ToolDefinitionManager
                    // to get the ToolDefinition of the requested tool.
                    ToolDefinition tool = toolDefinitionManager.getToolById( toolId );

                    if (null == tool)
                    {
                        //  LLM tried to use a tool that doesn't exist.
                        // 1. Create a tool response that is an error response
                        // 2. return the response to the model
                        // 3. Get the next model response, and replace it with a synthetic
                        //    model message saying "I attempted to call an invalid tool."
                        // 4. reinject the original message and send a new prompt.
                        // 5. purge steps 0 - 4 from the database (or avoid creating them in the first place)
                        // 6. proceed with the next message as normal.
                        contributionManager.add(
                                contributionManager.forToolResult(
                                submission.salonId, 0,  // 0 is reserved for the system.
                                r.toolName, r.toolCallId,
                                "{\"content\":[{\"type\":\"text\",\"text\":\"tool does not exist.\"}],\"isError\":true}",
                                "You attempted to use a function that does not exist.", null ));
                        // This will become the final model response for this interaction
                        aiContribution = contributionManager.forScar(
                                submission.salonId, r.modelParticipantId,
                                "I attempted to use a non-existent tool",
                                "I attempted to use a non-existent tool"
                        );
                    }
                    else
                    {
                        // Run the tool and collect the result.
                        String className = tool.classRecord.className;
                        Map<String, String> vars = Map.of( "salonId", submission.salonId,
                                "data_dir",
                                programDataDirectory.toString() );
                        String instanceData = resolveVariables( tool.classRecord.sandbox, vars );
                        String result;
                            result = runTool( tool, r.argumentsJson, salonDir,
                                    instanceData, Duration.ofSeconds( 160, 0 ));

                        //  On success, runTool()'s return value is the tool result JSON string —
                        ContributionRecord toolResult = contributionManager.forToolResult( submission.salonId,
                                0,
                                r.toolName,
                                r.toolCallId, result, "", null );

                        // Remember the tool result in the context.
                        contributionManager.add( toolResult );

                        request = contributionManager.buildRequest(
                                submission.salonId, 0 );

                        if (tool.isJit)
                            jitIt( submission, toolResult,fileReader );

                        // Send the tool result to the model, and get a new response.
                        response = llm.send( request, builder.build(), invocation.modelName(),
                                invocation.apiKey, fileReader );
                        i = -1;     // set the iterator to -1 so that the for loop will start over
                        continue;   // This starts the response loop over
                    }
                }
                else
                {
                    aiContribution = contributionManager.forAiResponse(
                            submission.salonId, r.modelParticipantId,
                            r );
                }
                if ( null == submission.utterance)
                {
                    ContributionRecord lastContribution = contributionManager.findLast(
                            submission.salonId );
                    contributionManager.add( aiContribution );
                    lastContribution.supersede( aiContribution.contributionId );
                }
                else
                {
                    contributionManager.add( aiContribution );
                    List<Acknowledgement> acks =
                            contributionManager.acknowledge( submission.salonId, -1, 1 );
                    queuer.broadcast( acks );
                }
                ToolResultPart tr = pair.userTurn;
                if (null != tr)
                {
                    aiContribution = contributionManager.forToolResult(
                            submission.salonId, tr.participantId,
                            tr.toolName, tr.toolCallId, tr.resultJson,
                            null, null );
                    contributionManager.add( aiContribution );
                    List<Acknowledgement> acks =
                            contributionManager.acknowledge( submission.salonId, -1, 1 );
                    queuer.broadcast( acks );
                }
            }
        }
    }

    /**
     * Enqueues a submission for processing by the MCP service thread.
     *
     * @param submission the submission to enqueue
     * @return the number of submissions currently in the queue,
     *         including the one just added
     */
    public int submit( Submission submission )
    {
        // TODO: add BlockingQueue<Submission> field and implement service thread.
        // For MVP stub: persist the human contribution directly and broadcast.
        return 0;
    }

    /** Logger for this class. */
    private static final Logger log =
            Logger.getLogger( MasterControlProgram.class.getName() );
 }
