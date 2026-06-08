package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.api.AIClient;
import com.passkeysoft.digitalsalon.api.ClientInstantiationException;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.InvocationContext;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.svn.FileStore;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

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
public class MasterControlProgram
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

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs the MCP, initialises the ParticipantManager and
     * ContributionManager, and stores the Broadcaster for later use.
     *
     * <p>Safe to call once at application startup. Both managers
     * initialise their databases lazily — no explicit setup calls are
     * needed after construction.</p>
     *
     * @param programDataDirectory absolute path to the program data
     *                             directory; {@code participant.db} is
     *                             located here
     * @param salonDirectory       name of the salon directory as an immediate child
     *                             of the programDataDirectory
     * @throws SQLException if ParticipantManager table initialisation fails
     */
    public MasterControlProgram( Path        programDataDirectory,
                                 String      salonDirectory)
            throws SQLException
    {
        this.programDataDirectory = programDataDirectory;
        this.salonDirectory = salonDirectory;
        Path pd = programDataDirectory.toAbsolutePath();
        this.participantManager  = new ParticipantManager( programDataDirectory );
        this.contributionManager = new ContributionManager( programDataDirectory.resolve( salonDirectory ));
        this.toolDefinitionManager = new ToolDefinitionManager( programDataDirectory );
        this.httpClient = HttpClient.newBuilder()
                .version( HttpClient.Version.HTTP_2 )
                .connectTimeout( Duration.ofSeconds( 30 ) )
                .build();
    }

    public void setQueue( QueueDeQueue qdq )
    {
        queuer = qdq;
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
     * @return the assigned {@code record_id}, or {@code -1} on failure
     */
    public int contribute( Submission submission )
    {
        try
        {
            Path filePath = ( submission.fileNames != null )
                    ? Path.of( submission.fileNames.getFirst() )
                    : null;

            ModelRecord model = participantManager.findModel( submission.modelId );
            ContributionRecord record = contributionManager.forHumanStatement(
                    submission.salonId,
                    submission.participantId,
                    submission.utterance,
                    null == model ? 0 : model.participantId,
                    filePath );

            if ( submission.customInstruction != null )
                record.customInstruction = submission.customInstruction;

            contributionManager.add( record );
            return record.recordId;
        }
        catch ( SQLException | IOException ex )
        {
            System.err.println( "MasterControlProgram.contribute: failed to persist contribution: "
                    + ex.getMessage() );
            return -1;
        }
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
        int recordId = contribute( submission );
        if ( recordId < 0 )
            return;   //TODO: contribute() already logged the failure, but did it record the scar?

        try
        {
            List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 0 );
            queuer.broadcast( acks );
        }
        catch ( SQLException | IOException ex )
        {
            System.err.println(
                    "MasterControlProgram.processSubmission: acknowledge failed: "
                            + ex.getMessage() );
        }
        if ( null != submission.modelId ) try
        {
            prompt( submission );
        }
        catch (ClientInstantiationException ignoreForNow )
        {
            // TODO: solve this problem at the very least we must record a scar
        }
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
        Path salonDir = programDataDirectory.resolve( salonDirectory ).resolve( sp.salonId );
        try ( FileStore fileReader = FileStore.build( salonDir, sp.vcsUsername, sp.vcsPassword ) )
        {
            String content = fileReader.read( ".salon/" + className + ".md" );
            if ( null == content )
                content = fileReader.read( ".salon/default.md" );
            else if (content.indexOf( '\r' ) >= 0)
                content = content.replace( "\r\n\r\n", "\n" );
            return content;
        }
    }


    /**
     * Returns the provider-level system instruction for the given AIClient
     * subclass, resolved from the repository using a two-level fallback:
     *
     * <ol>
     *   <li>Root {@code /{className}.md} — global provider behavior,
     *       system administrator scope</li>
     *   <li>Root {@code /default.md} — fallback if no provider-specific
     *       file exists at root level</li>
     * </ol>
     *
     * <p>Returns {@code null} if neither file exists, which causes
     * {@link GenerationConfig.Builder#instruction} to silently skip this
     * layer.</p>
     *
     * <p>The class name is the simple (unqualified) name of the concrete
     * AIClient subclass: {@code ClaudeClient}, {@code GeminiClient}, etc.</p>
     *
     * @param className the simple class name of the target AIClient subclass
     * @return the provider-level instruction string, or {@code null} if
     *         not found
     */
    private String getSystemInstruction( String className )
    {
        try (FileStore fileReader = FileStore.build( programDataDirectory, null, null ))
        {
            String content = fileReader.read( className + ".md" );
            if (null == content)
                content = fileReader.read( "default.md" );
            return content;
        }
    }

    // -------------------------------------------------------------------------
    // prompt() — dispatch LLM call
    // -------------------------------------------------------------------------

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
        InvocationContext invocation = participantManager.getInvocationForModel(
                submission.participantId, submission.modelId );
        int modelParticipantId = null == participantManager.findModel( submission.modelId )
                             ? 0
                             : participantManager.findModel( submission.modelId ).participantId;
        AIResponse response;
        if (null == invocation)
        {
            // record scar
            ContributionRecord scar = contributionManager.forScar( submission.salonId,
                    0,
                    UUID.randomUUID().toString(), "null invocation",
                    "No invocation record for this participant and model ",
                    modelParticipantId ); // model participant is
            contributionManager.add( scar );
            List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 0 );
            queuer.broadcast( acks );
            return;
        }
        AIClient llm = AIClient.forModel( submission.modelId,
                "com.passkeysoft.digitalsalon.api." + invocation.clientClass,
                invocation.endpoint, invocation.filesEndpoint, programDataDirectory, httpClient );
        AIRequest request = contributionManager.buildRequest(
                submission.salonId,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY, 0 );

        SalonParticipantRecord sp = participantManager
                .getSalonParticipant( submission.salonId, submission.participantId );

        Path salonDir = programDataDirectory.resolve( salonDirectory )
                .resolve( submission.salonId );
        try ( FileStore fileReader = FileStore.build(
                salonDir,
                sp != null ? sp.vcsUsername : null,
                sp != null ? sp.vcsPassword : null ) )
        {
            llm.hydrateFileReferences( request, fileReader, invocation.apiKey );

            // Build GenerationConfig: three instruction layers in order.
            // Builder.instruction() silently skips null and blank values.
            GenerationConfig.Builder builder = GenerationConfig.builder();
            builder.instruction( getSystemInstruction( llm.getClass().getSimpleName() ) );
            builder.instruction( participantManager.buildRosterInstruction( submission.salonId ) );
            builder.instruction( getSalonInstruction( sp, llm.getClass().getSimpleName() ) );
            builder.instruction( submission.customInstruction );
            builder.useWebSearch( submission.useWebSearch );
            toolDefinitionManager.getEnabledTools().forEach( builder::tool );

            response = llm.send( request, builder.build(), submission.modelId, invocation.apiKey );
            if (response.isFailure() && "FILE_NOT_FOUND".equals( response.failureReason ))
            {
                llm.hydrateFileReferences( request, fileReader, invocation.apiKey );
                response = llm.send( request, builder.build(), submission.modelId, invocation.apiKey );
            }
        }
        /*
        TODO: If tool call, deal with it here.
         */
        /*
        TODO: if response is null or caught an exception, create a scar.
         */
        ContributionRecord aiContribution = contributionManager.forAiResponse(
                submission.salonId,
                participantManager.findModel( response.modelId ).participantId,
                response );
        contributionManager.add( aiContribution );
        List<Acknowledgement> acks =
                contributionManager.acknowledge( submission.salonId, -1, 0 );
        queuer.broadcast( acks );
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
 }
