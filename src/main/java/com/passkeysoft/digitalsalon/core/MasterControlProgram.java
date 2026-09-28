package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.passkeysoft.digitalsalon.api.AIClient;
import com.passkeysoft.digitalsalon.api.ClientInstantiationException;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.InvocationContext;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.svn.FileStore;
import com.passkeysoft.digitalsalon.tool.McpToolInstance;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Tool;

import static com.passkeysoft.digitalsalon.api.AIClient.MAPPER;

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

    private final Map<String, AIClient> clientCache = new HashMap<>();

    private final Path programDataDirectory;

    private final String salonDirectory;
    private final String systemUser;
    private final String systemPass;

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
                .connectTimeout( Duration.ofSeconds( 30 ) )
                .build();
    }

    public void setQueue( QueueDeQueue qdq )
    {
        queuer = qdq;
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
            try
            {
                processSubmission( queuer.getSubmission() );
                Thread.sleep(100 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
                break;
            }
            catch ( SQLException | IOException e )
            {
                log.warning( "MasterControlProgram.run: unhandled exception: "
                        + e.getMessage() );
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
        Path filePath = (submission.fileNames != null)
                ? Path.of( submission.fileNames.getFirst() )
                : null;

        ModelRecord model = participantManager.findModelByName( submission.modelId );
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
     * Processes a single submission: persists the contribution, then either
     * broadcasts an Acknowledgement (if no model was requested) or dispatches
     * an LLM call via {@link #prompt}. Called by the service thread dequeuer.
     *
     * @param submission the submission to process
     */
    void processSubmission( Submission submission )
            throws SQLException, IOException
    {
        if ( null != submission.utterance) try
        {
            // Save the user contribution and broadcast the acknowledgement.
            int recordId = contribute( submission );

             List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 1 );
            queuer.broadcast( acks );
        }
        catch ( SQLException | IOException ex )
        {
            System.err.println(
                    "MasterControlProgram.processSubmission: acknowledge failed: "
                            + ex.getMessage() );
            queuer.sendError( submission.salonId, submission.participantId,
                    submission.connectionId, ex.getMessage() );
            queuer.setDone( submission.connectionId );
            return;
        }
        // If the submission also has a modelId send a new context to the selected model.
        if ( null != submission.modelId )
        {
            try
            {
                prompt( submission );
            }
            catch (ClientInstantiationException ignoreForNow )
            {
                // TODO: solve this problem at the very least we must record a scar
                log.log( java.util.logging.Level.SEVERE,
                        "processSubmission: persist/acknowledge failed for salon "
                                + submission.salonId + ", participant " + submission.participantId, ignoreForNow );
                queuer.sendError( submission.salonId, submission.participantId,
                        submission.connectionId, ignoreForNow.getMessage() );

            }
            finally
            {
                queuer.setDone( submission.connectionId );
                return;
            }
        }
        queuer.setDone( submission.connectionId );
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
            content = Files.readString( salonDir.resolve(  className + ".md" ) );
        } catch (IOException ignore ) {}    // couldn't read the file, just move on
        if ( content.isBlank() ) try
        {
            content = Files.readString( salonDir.resolve( "default.md" ) );
        } catch (IOException ignore ) {}    // ditto
        if (content.indexOf( '\r' ) >= 0)
                content = content.replace( "\r\n\r\n", "\n" );
        return content;
    }


    /**
     * Returns the system instruction for the given model, resolved from the
     * repository using a three-level fallback:
     *
     * <ol>
     *   <li>Per-model file named in {@code models.system_instruction} —
     *       model-specific behavioral overrides.</li>
     *   <li>Root {@code /{className}.md} — global provider behavior,
     *       system administrator scope.</li>
     *   <li>Root {@code /default.md} — fallback if no provider-specific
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
    private String getSystemInstruction( int modelParticipantId, String username, String password )
            throws SQLException
    {
        try (FileStore fileReader = FileStore.build( programDataDirectory, username, password ))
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
     * <p>This is the only way {@code execute()} should ever be invoked —
     * {@code execute()} is {@code protected} specifically so that a caller
     * outside this package cannot bypass this method and call it directly.</p>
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
     * @param sandbox   the sandbox string for this tool class
     * @param timeout   how long to wait for {@code execute()} before
     *                  abandoning it
     * @return whatever {@code execute()} returned
     * @throws RuntimeException if {@code execute()} threw (the original
     *         exception is rethrown directly if unchecked, or wrapped if
     *         checked), or if the timeout elapsed
     */
    private String runTool( ToolDefinition toolDef, String arguments, // String toolName,
            String sandbox, Duration timeout )
            throws ClassNotFoundException, NoSuchMethodException, InvocationTargetException, InstantiationException,
                   IllegalAccessException
    {
        try
        {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();

//            System.out.println("Tool:");
            String className = toolDef.classRecord.className;
//            loader.getResources(className.replace('.', '/') + ".class")
//                    .asIterator()
//                    .forEachRemaining(System.out::println);
//
//            System.out.println("WebDriver: " +
//                    loader.getResource("org/openqa/selenium/WebDriver.class"));
//
//            System.out.println("Classpath: " +
//                    System.getProperty("java.class.path"));
            Class<?> clazz = Class.forName( className );
//            System.out.println("Loaded: " + clazz);
            Object instance = clazz.getDeclaredConstructor().newInstance();

            McpToolInstance tool = (McpToolInstance) instance;
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            Future<String> future = executor.submit( () -> tool.execute( toolDef.toolName, arguments, sandbox ) );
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
                return McpToolInstance.toErrorResult( e.getCause().getMessage() );
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                future.cancel( true );
                return McpToolInstance.toErrorResult( "Interrupted while waiting for tool '" + toolDef.toolName + "'" );
            }
            finally
            {
                executor.shutdownNow();
            }
        }
        catch (ClassNotFoundException e)
        {
            throw new RuntimeException( e );
        }
        catch (InstantiationException e)
        {
            throw new RuntimeException( e );
        }
        catch (IllegalAccessException e)
        {
            throw new RuntimeException( e );
        }
        catch (IllegalArgumentException e)
        {
            throw new RuntimeException( e );
        }
        catch (InvocationTargetException e)
        {
            throw new RuntimeException( e );
        }
        catch (NoSuchMethodException e)
        {
            throw new RuntimeException( e );
        }
        catch (SecurityException e)
        {
            throw new RuntimeException( e );
        }
        catch( Throwable e )
        {
            e.printStackTrace();
            throw new RuntimeException( e );
        }
    }

    private static final Pattern VARIABLE_PATTERN = Pattern.compile( "\\$\\{([^}]+)\\}" );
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
            matcher.appendReplacement( result, Matcher.quoteReplacement( null == value ? "" : value ) );
        }
        matcher.appendTail( result );
        return result.toString();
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
                submission.participantId, submission.modelId, null );
        int modelParticipantId = (null == participantManager.findModelByName( submission.modelId ))
                             ? 0
                             : participantManager.findModelByName( submission.modelId ).modelId;
        if (null == invocation)
        {
            // record scar
            ContributionRecord scar = contributionManager.forScar( submission.salonId,
                    modelParticipantId, "null invocation",
                    "No invocation record for this participant and model "
                     ); // model participant is
            contributionManager.add( scar );
            List<Acknowledgement> acks =
                    contributionManager.acknowledge( submission.salonId, -1, 0 );
            queuer.broadcast( acks );
            return;
        }
        AIClient llm = clientCache.get( submission.modelId );
        if (null == llm)
        {
            llm = AIClient.forModel( submission.modelId,
                    "com.passkeysoft.digitalsalon.api." + invocation.clientClass,
                    invocation.endpoint, invocation.filesEndpoint, programDataDirectory, httpClient );
            clientCache.put( submission.modelId, llm );
        }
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

        SalonParticipantRecord sp = participantManager
                .getSalonParticipant( submission.salonId, submission.participantId );

        Path salonDir = programDataDirectory.resolve( salonDirectory )
                .resolve( submission.salonId );
        try ( FileStore fileReader = FileStore.build(
                salonDir,
                sp != null ? sp.vcsUsername : null,
                sp != null ? sp.vcsPassword : null ) )
        {
            // Build GenerationConfig: three instruction layers in order.
            // Builder.instruction() silently skips null and blank values.
            GenerationConfig.Builder builder = GenerationConfig.builder();

            builder.instruction( getSystemInstruction( modelParticipantId, systemUser, systemPass ) );
            builder.instruction( participantManager.buildRosterInstruction( submission.salonId ) );
            builder.instruction( getSalonInstruction( sp, llm.getClass().getSimpleName() ) );
            builder.instruction( submission.customInstruction );
            for (int toolId : submission.toolIds)
            {
                if (toolId > 0)
                    builder.tool( toolDefinitionManager.getToolById( toolId ));
                else if (toolId == -1)
                    builder.useWebSearch( true );
            }
//            builder.useWebSearch( submission.useWebSearch );
//            toolDefinitionManager.getTools( true ).forEach( builder::tool );

            List<AIResponsePair> response;
            response = llm.send( request, builder.build(), submission.modelId,
                    invocation.apiKey, fileReader );
         /*
        TODO: if response is null or caught an exception, create a scar.
         */
            for (int i = 0; i < response.size(); i++)
            {
                AIResponsePair pair = response.get( i );
                AIResponse r = pair.assistantTurn;
                ContributionRecord aiContribution;
                if (null != r.toolCallId && !r.toolCallId.isBlank())
                {
                    // tool name has the db id appended.
                    int toolId = Integer.parseInt( r.toolName.substring( r.toolName.lastIndexOf( '_' ) + 1 ) );
                    // TODO: bail on number format exception.
                    // ids less than zero are reserved for built in functions.
                    aiContribution = contributionManager.forToolCall(
                            submission.salonId, r.modelParticipantId,
                            r.toolName, r.toolCallId,
                            r.argumentsJson, r.responseText,
                            r.responseId );
                    // Save The tool Call
                    contributionManager.add( aiContribution );
                    // Now build the tool response.
// 2. Call ToolDefinitionManager to get the ToolDefinition of the
//    requested tool.
                    ToolDefinition tool = toolDefinitionManager.getToolById( toolId );

// 3. From the resolved ToolDefinition, get classRecord.className and
//    classRecord.sandbox (field names per the tool_classes schema —
                    if (null != tool)
                    {
                        String className = tool.classRecord.className;

// 4. Resolve ${var} substitutions in the sandbox string
                        Map<String, String> vars = Map.of( "salonId", submission.salonId, "data_dir",
                                programDataDirectory.toString() );
                        String sandbox = resolveVariables( tool.classRecord.sandbox, vars );

// 6. Call instance.runTool( r.toolName, r.argumentsJson, resolvedSandbox,
//    TOOL_TIMEOUT )
                        try
                        {
                            String result = runTool( tool, r.argumentsJson,
                                    sandbox, Duration.ofSeconds( 10, 00000 ) );
// 8. On success, runTool()'s return value is the tool result JSON string —
//    persist via contributionManager.forToolResult(...), same as the
//    existing ToolResultPart handling below for tr.resultJson. Likely
//    the same code path, not a new one.
                            aiContribution = contributionManager.forToolResult( submission.salonId,
                                    0,
                                    r.toolName,
                                    r.toolCallId, result, "", null );

                            // Remember the tool result
                            contributionManager.add( aiContribution );

                            request = contributionManager.buildRequest(
                                    submission.salonId, 0 );
                            if (tool.isJit)
                            {
                                boolean isError = false;
                                try
                                {
                                    JsonNode tree = MAPPER.readTree( result );
                                    JsonNode errorNode = tree.get( "isError" );
                                    if ( null != errorNode && errorNode.asBoolean())
                                    {
                                        isError = true;
                                    }
                                }
                                catch (JsonProcessingException ignore ) {}
                                if (!isError)
                                {
                                    ContributionRecord redacted = contributionManager.forToolResult(
                                            submission.salonId,
                                            0,
                                            r.toolName,
                                            r.toolCallId,
                                            """
                                                    {
                                                      "content": [
                                                        {
                                                          "type": "text",
                                                          "text": "[System note: this tool result was redacted after the fact to conserve context. It is not the tool's real output. The actual result was already delivered and used in the turn where this call was made. treat this placeholder as empty, not as new information.]"
                                                        }
                                                      ],
                                                      "isError": false
                                                    }
                                                    """,
                                            "",
                                            null );
                                    int redactedId = contributionManager.add( redacted );
                                    aiContribution.supersede( redactedId );
                                }
                            }
                            response = llm.send( request, builder.build(), submission.modelId,
                                    invocation.apiKey, fileReader );
                            i = -1;
                            continue;
                        }
                        catch (ClassNotFoundException | InvocationTargetException |
                               NoSuchMethodException
                               | InstantiationException | IllegalAccessException e)
                        {
                            System.out.println( e.getMessage() );
                            // Create a scar
                        }
                    }
                    else
                    {
                        // 0. LLM tried to use a tool that doesn't exist.
                        // 1. Create a tool response that is an error response
                        // 2. return the response to the model (probably Gemini)
                        // 3. Get the next model response, and replace it with a synthetic
                        //    model message saying "I attempted to call an invalid tool."
                        // 4. reinject the original message and send a new prompt.
                        // 5. purge steps 0 - 4 from the database (or avoid creating them in the first place)
                        // 6. proceed with the next message as normal.
                        aiContribution = contributionManager.forToolResult(
                                submission.salonId, 0,  // 0 is reserved for the system.
                                r.toolName, r.toolCallId,
                                "{\"content\":[{\"type\":\"text\",\"text\":\"tool does not exist.\"}],\"isError\":true}",
                                "You attempted to use a function that does not exist.", null );
                        contributionManager.add( aiContribution );
                        aiContribution = contributionManager.forScar(
                             submission.salonId, r.modelParticipantId,
                             "I attempted to use a non-existent tool",
                          "I attempted to use a non-existent tool"
                        );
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
    private static final java.util.logging.Logger log =
            java.util.logging.Logger.getLogger( MasterControlProgram.class.getName() );
 }
