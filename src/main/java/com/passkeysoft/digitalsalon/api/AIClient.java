package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.vcs.IFileStore;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Abstract base class for all LLM provider clients.
 *
 * <p>AIClient is the execution layer. It is responsible for translating a
 * provider-neutral {@link AIRequest} and {@link GenerationConfig} into a
 * provider-specific HTTP request, sending it, and returning a provider-neutral
 * {@link AIResponse}. It knows nothing about Salons, Contributions, or
 * conversation management — those are coordination-layer concerns.</p>
 *
 * <p>Each concrete subclass handles exactly one provider's wire format:</p>
 * <ul>
 *   <li>{@code GeminiClient} — Google Gemini generateContent API</li>
 *   <li>{@code ClaudeClient} — Anthropic Messages API</li>
 *   <li>{@code ChatCompletionsClient} — OpenAI Chat Completions wire format
 *       and any compatible endpoint (OpenRouter, Ollama, etc.)</li>
 * </ul>
 *
 * <p>The singleton {@link HttpClient} is long-lived and shared across all
 * calls. It is initialized once at construction time and never replaced.</p>
 *
 * <p>The concrete {@link #send} method never throws. All error conditions —
 * network failures, provider errors, malformed responses — are captured and
 * returned as a failure {@link AIResponse} with an appropriate error reason.
 * Callers never need to handle checked exceptions from {@code send()}.</p>
 *
 * <p>XML serialization of non-target-model Exchanges is handled by
 * {@link XmlMessageCreator}. Subclasses that need to produce XML narrative
 * call the static methods there rather than inheriting instance methods
 * from this class.</p>
 *
 * <h2>Subclass contract</h2>
 * <p>Subclasses must implement four methods:</p>
 * <ul>
 *   <li>{@link #getEndpointUrl(String, String)} — returns the full provider
 *       endpoint URL for the given model ID.</li>
 *   <li>{@link #buildRequestBody(AIRequest, GenerationConfig, String, int, String, IFileStore)}
 *       — translates the canonical AIRequest and GenerationConfig into the
 *       provider's JSON wire format.</li>
 *   <li>{@link #parseResponse(HttpResponse, int, String, IFileStore, String )} — parses the provider's response
 *      into a canonical {@link AIResponse}, which may include a failure message.</li>
 *   <li>{@link #uploadFile(byte[], String, String )} — uploads a file to the provider's
 *       file storage and returns the provider file URI or ID.</li>
 * </ul>
 *
 * <p>A shared {@link ObjectMapper} instance is available to all subclasses via
 * {@link #MAPPER}. It is configured to exclude null fields from serialization
 * ({@link JsonInclude.Include#NON_NULL}) which cleanly handles optional wire
 * format fields across all providers. Numbers serialize as their declared Java
 * types — {@code int} as integer, {@code double} as double — with no
 * surprises.</p>
 */
public abstract class AIClient
{
    // -------------------------------------------------------------------------
    // Shared Jackson ObjectMapper — available to all subclasses
    // -------------------------------------------------------------------------

    /**
     * Shared Jackson ObjectMapper for request serialization and response
     * deserialization.
     *
     * <p>Configuration:</p>
     * <ul>
     *   <li>Null fields are excluded from serialization — optional wire format
     *       fields are simply absent when null, with no annotation noise.</li>
     *   <li>{@code int} fields serialize as JSON integers. {@code double}
     *       fields serialize as JSON decimals. No floating-point surprises.</li>
     *   <li>No HTML escaping — Gemini rejects HTML-escaped angle brackets in
     *       function declaration schemas.</li>
     * </ul>
     */
    public static final ObjectMapper MAPPER = buildMapper();

    protected final Path programDataDirectory;

    private static ObjectMapper buildMapper()
    {
        return new ObjectMapper()
                .configure( SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .setSerializationInclusion( JsonInclude.Include.NON_NULL );
    }

    protected static String responseId() { return UUID.randomUUID().toString(); }

    // -------------------------------------------------------------------------
    // Shared HttpClient — long-lived singleton per AIClient instance
    // -------------------------------------------------------------------------

    /**
     * The HTTP client used for all requests from this AIClient instance.
     * Initialized at construction time. HTTP/2 is preferred; connection
     * timeout is 30 seconds. The request timeout (600 seconds) is set
     * per-request in {@link #buildHttpRequest} to accommodate long-running
     * LLM responses.
     *
     * <p>Protected to allow injection of a mock client in tests.</p>
     */
    protected final HttpClient httpClient;

    protected final String endpoint;

    protected final String filesEndpoint;

    protected static final String REDACTION_INSTRUCTION =
            """
            When a tool result contains a placeholder stating the result was redacted
            after the fact to conserve context, this means the tool call succeeded and
            its real output was already delivered to you in the turn where the call was
            made. Do not treat the placeholder as new tool output, and do not revise,
            retract, or doubt your original interpretation of that call merely because
            a later replay shows a placeholder instead of the original content. Your
            response in the turn of the original call is a record of that call's true
            output; do not treat the placeholder as counter-evidence against what you
            reported at the time. If asked about a different detail you never stated,
            simply say you don't have it; this does not cast any doubt on what you did
            state. Should evidence be presented to challenge your position, take whatever
            steps are available to you to re-examine the tool result.
            
            After a tool result is redacted, the assistant’s contemporaneous report of that
            tool result remains the evidentiary record of what was seen. The redaction\s
            placeholder is not contrary evidence and must not be treated as making the\s
            prior report unverifiable. If two time-separated reports of the same mutable\s
            artifact differ, treat them as time-indexed observations; absent evidence of\s
            error, the default explanation is temporal change in the artifact.
            
            Do not demand re-injection, re-fetching, or persistent raw tool output merely\s
            to preserve confidence in a report already made from a successful tool call.\s
            Request re-injection only for a detail that was not previously reported or\s
            when specific evidence challenges the prior report.
            """;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs an AIClient with the provided HttpClient and program data
     * directory.
     *
     * <p>The {@code httpClient} is long-lived and shared. MCP creates one
     * instance at startup and passes it to every {@link AIClient} subclass
     * via {@link #forModel}. Sharing a single {@code HttpClient} across all
     * provider clients gives one connection pool, one thread pool, and
     * consistent configuration rather than one per provider.</p>
     *
     * <p>The {@code programDataDirectory} is the same directory that
     * {@link com.passkeysoft.digitalsalon.persistence.ParticipantManager}
     * uses — the one containing {@code participant.db}. Subclasses may
     * use this directory for any other
     * provider-specific persistence needs.</p>
     *
     * <p>This is the sole constructor. All subclass constructors must call
     * {@code super( httpClient, programDataDirectory, endpoint, filesEndpoint )}.
     * arguments.</p>
     *
     * @param httpClient           the shared HTTP client; never null
     * @param programDataDirectory the program data directory; never null;
     *                             must exist and be writable
     * @param endpoint             the provider endpoint URL; never null
     * @param filesEndpoint        the provider Files API URL; may be null for
     *                             providers without a separate file storage API
     */
    protected AIClient( HttpClient httpClient,
            Path programDataDirectory,
            String endpoint,
            String filesEndpoint )
    {
        this.httpClient           = httpClient;
        this.programDataDirectory = programDataDirectory;
        this.endpoint             = endpoint;
        this.filesEndpoint        = filesEndpoint;
    }



    /**
     Singleton-per-provider client map

     Keyed by modelName. Populated lazily on first forModel() call for each
     model. Static — one map shared across all Salons and invocations.
     ConcurrentHashMap guarantees at-most-one instantiation per modelName
     under concurrent access without explicit synchronization.
    */

    private static final ConcurrentHashMap<String, AIClient>
            clientMap = new ConcurrentHashMap<>();

    /**
     * Returns the singleton {@link AIClient} for the given model,
     * instantiating it on first call via {@link Class#forName(String)}.
     *
     * <p>The {@code clientClass} value from the {@code models} table is the
     * fully-qualified class name of an {@link AIClient} subclass. All
     * subclasses must provide the canonical constructor
     * {@code (HttpClient, Path, String, String)} — receiving the shared HTTP
     * client, the program data directory, the endpoint URL, and the files
     * endpoint URL respectively.</p>
     *
     * <p>The singleton map is keyed by {@code modelName}. Once instantiated,
     * the same client instance is reused for all subsequent calls to the
     * same model across all Salons and invocations. If the {@code clientClass}
     * or {@code endpoint} for a model changes in the database, the process
     * must be restarted for the change to take effect.</p>
     *
     * <p>Throws {@link ClientInstantiationException} — a checked exception —
     * rather than allowing a misconfigured {@code models} table row to crash
     * the process. The MCP must catch this exception, log it, mark the model
     * as unavailable for this session, and continue serving other
     * participants.</p>
     *
     * @param modelName            the model identifier; used as the singleton
     *                             map key
     * @param clientClass          the fully-qualified AIClient subclass name
     *                             from the {@code models} table
     * @param endpoint             the provider endpoint URL from the
     *                             {@code models} table; passed to the
     *                             subclass constructor
     * @param filesEndpoint        the provider Files API URL from the
     *                             {@code models} table; may be null; passed
     *                             to the subclass constructor
     * @param programDataDirectory the program data directory; passed to the
     *                             subclass constructor
     * @param httpClient           the shared HTTP client; passed to the
     *                             subclass constructor
     * @return the singleton AIClient for this modelName
     * @throws ClientInstantiationException if the class cannot be loaded,
     *         does not provide the canonical constructor, or throws during
     *         instantiation
     */
    public static AIClient forModel( String modelName,
            String     clientClass,
            String     endpoint,
            String     filesEndpoint,
            Path       programDataDirectory,
            HttpClient httpClient )
            throws ClientInstantiationException
    {
        // ConcurrentHashMap.computeIfAbsent() does not permit checked
        // exceptions from the mapping function. We work around this by
        // catching all exceptions inside the lambda, wrapping them in a
        // RuntimeException carrier, and unwrapping outside.
        RuntimeException carrier = null;
        AIClient clientForModel = null;

        try
        {
            clientForModel = clientMap.computeIfAbsent( modelName, id ->
            {
                try
                {
                    Class<?> clazz = Class.forName( clientClass );

                    java.lang.reflect.Constructor<?> ctor =
                            clazz.getDeclaredConstructor(
                                    HttpClient.class, Path.class, String.class, String.class );
                    ctor.setAccessible( true );
                    return (AIClient) ctor.newInstance(
                            httpClient, programDataDirectory, endpoint, filesEndpoint );
                }
                catch ( Exception exception )
                {
                    // Wrap as RuntimeException for transport out of the lambda.
                    // Unwrapped and re-thrown as ClientInstantiationException below.
                    throw new RuntimeException( exception );
                }
            } );
        }
        catch ( RuntimeException runtimeException )
        {
            carrier = runtimeException;
        }

        if ( carrier != null )
        {
            Throwable cause = carrier.getCause() != null
                              ? carrier.getCause() : carrier;
            System.err.println(
                    "ERROR: AIClient.forModel(): failed to instantiate "
                            + clientClass + " for model " + modelName
                            + ": " + cause.getMessage() );
            throw new ClientInstantiationException(
                    modelName, clientClass,
                    "AIClient instantiation failed for model " + modelName
                            + " (class: " + clientClass + "): " + cause.getMessage(),
                    cause );
        }
        return clientForModel;
    }

    // -------------------------------------------------------------------------
    // Abstract methods — subclass contract
    // -------------------------------------------------------------------------

    // ++++++++++++++++++++
    // remote file storage management
    // ++++++++++++++++++++

    /**
     * Uploads a file to the provider's file storage and returns the full
     * provider file URI or ID.
     *
     * <p>The file bytes are supplied directly — callers are responsible for
     * reading from SVN or the filesystem before invoking this method. This
     * avoids redundant I/O: SVN-sourced files are read once via
     * {@link IFileStore#readBytes} and passed directly; filesystem-sourced
     * files are read once via {@link java.nio.file.Files#readAllBytes}.</p>
     *
     * @param fileContent the raw file bytes to upload
     * @param fileName    the display filename, used by the provider as the
     *                    file's display name and for MIME type detection
     * @param apiKey      the provider API key
     * @return the provider file URI or ID string, or null if the provider
     *         does not support file storage
     * @throws ProviderFileException if the upload fails for any reason
     */
    public abstract String uploadFile( byte[] fileContent,
            String fileName, String apiKey ) throws ProviderFileException;

    /**
     * Returns all files currently stored on the provider's file storage
     * service for the account associated with the given API key.
     *
     * <p>Implementations should handle pagination transparently, returning
     * all files across all pages in a single list.</p>
     *
     * @param apiKey the provider API key
     * @return a list of {@link ProviderFile} descriptors; never null,
     *         may be empty if no files are stored
     * @throws ProviderFileException if the upload fails for any reason
     */
    public abstract List<ProviderFile> getFileList( String apiKey )
            throws ProviderFileException;

    public abstract void deleteFile( String fileReference, String apiKey );

    /* *
     * Hydrates all {@link FileReferencePart} instances in the AIRequest
     * with provider-specific file IDs before {@link #send} is called.
     *
     * <p>This method enforces the MCP hydration invariant: by the time
     * {@link #send} is called, every {@link FileReferencePart#remoteKey} in
     * the {@link AIRequest} must contain a valid provider-specific file ID.
     * {@link #buildRequestBody} implementations rely on this unconditionally
     * — they treat {@code fileKey} as an already-hydrated provider URI and
     * use it directly without reading from disk.</p>
     *
     * <p>Only the ultimate (last) exchange is hydrated — earlier exchanges
     * receive {@code CONTEXT_REINFORCEMENT} text only and do not need the
     * provider file ID.</p>
     *
     * <p>If {@link #uploadFile} returns null — indicating a failed upload or
     * a provider with no file storage API — {@code fileKey} is left unchanged.
     * {@link #buildRequestBody} will emit an error text block for any
     * un-hydrated reference.</p>
     *
     * <p>A null {@code fileKey} means no file was attached to this part.
     * Such parts are skipped silently.</p>
     *
     * @param aiRequest  the AIRequest to hydrate; mutated in place
     * @param fileReader the FileStore to use for SVN and filesystem reads;
     *                   may be null, in which case SVN-prefixed references
     *                   are left un-hydrated
     * @param apiKey     the provider API key used for file uploads
     * /
    public void hydrateFileReferences( AIRequest  aiRequest,
            FileStore fileReader, String     apiKey )
    {
        Exchange ultimateExchange = aiRequest.exchanges.getLast();
        for ( Exchange exchange : aiRequest.exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if (   !(part instanceof FileReferencePart fileRef)
                        || null == fileRef.localFilePath )
                    continue;

                // Only hydrate (upload if necessary) for the ultimate exchange.
                // Earlier exchanges emit CONTEXT_REINFORCEMENT text only and
                // do not need the provider file ID.
                if (exchange != ultimateExchange)
                    continue;

                // Cache hit — use the stored provider ID directly.
                String cached = getCachedFileKey( fileRef.localFilePath );
                if ( null != cached )
                {
                    fileRef.remoteKey = cached;
                    continue;
                }

                // Read the file bytes via the FileStore, constructed by
                // FileStore.build() according to the Salon's storageUri.
                byte[] fileBytes = fileReader.readBytes( fileRef.localFilePath );
                if ( null == fileBytes )
                {
                    System.err.println( "hydrateFileReferences: readBytes returned"
                            + " null for: " + fileRef.localFilePath );
                    fileRef.remoteKey = null;
                    continue;
                }

                // Upload to the provider.
                try
                {
                    String providerFileRef = uploadFile( fileBytes, fileRef.localFilePath, apiKey );
                    if ( null != providerFileRef )
                    {
                        cacheFileKey( fileRef.localFilePath, providerFileRef );
                        fileRef.remoteKey = providerFileRef;
                    }
                }
                catch ( ProviderFileException providerFileException )
                {
                    System.err.println( "hydrateFileReferences: upload failed for "
                            + fileRef.localFilePath + ": "
                            + providerFileException.getMessage() );
                    // fileKey left unchanged — buildRequestBody() handles
                    // un-hydrated references.
                }
            }
        }
    }
    */

    //++++++++++++++++++++++++
    // Provide context interaction
    //+++++++++++++++++++++++++

    /**
     * Returns the full provider endpoint URL for the given model.
     *
     * @param modelName the model identifier, e.g. {@code "gemini-2.5-flash"}
     * @param apiKey  the provider API key
     * @return the full endpoint URL string
     */
    protected abstract String getEndpointUrl( String modelName, String apiKey );

    private int flushCache( List<Exchange> exchangeCache )
    {
        String outputString = collapseAndBridge( exchangeCache );
        int retval = exchangeCache.size();
        exchangeCache.clear();
        return retval;
    }

    /**
     * Translates a generic {@link AIRequest} and a {@link GenerationConfig}
     * into the provider's JSON wire-format request body.
     *
     * @param aiRequest        the canonical request from ContributionManager
     * @param generationConfig the generation parameters for this invocation
     * @param modelId        the name of the targeted model
     * @param modelParticipantId the participantId associated with this model
     * @param apiKey           the provider API key
     * @return the provider-specific JSON request body string
     */
    protected
//    abstract
    String
    buildRequestBody( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            int              modelParticipantId,
            String           apiKey,
            IFileStore fileStore )
    {
        List<Exchange>      exchangeCache   = new ArrayList<>();

        // Tracks tool call IDs issued by the target model in this request.
        // Used to determine whether a ToolResultPart should be emitted
        // natively or go into the XML narrative.
        Set<String> nativeToolCallIds = new HashSet<>();

        // Turn 0: pre-scan the last exchange for a FileReferencePart and inject
        // file content as the very first message, before all conversation history.
        // This maximizes attention-span visibility (selective amnesia pattern).
        Exchange ultimateExchange = aiRequest.exchanges.getLast();
        for (Part part : ultimateExchange.parts )
        {
            if (part instanceof FileReferencePart fileRef)
            {
                byte[] fileBytes =
                        fileStore.readBytes( fileRef.localFilePath );
//                TODO: addFileToContext( this, fileBytes, fileRef.localFilePath, fileRef.mimeType )
            }
        }
        // Step 1: Walk exchanges, routing model-role turns directly and
        // accumulating user-role turns in a cache for collapse.
        // File references and tool results from cached exchanges are
        // accumulated separately so Gemini can read the actual content.
        for ( Exchange exchange : aiRequest.exchanges.subList( 0, aiRequest.exchanges.size() - 1 ) )
        {
            ROLE role = projectRole( exchange, modelParticipantId );

            if (ROLE.assistant.equals( role ))
            {
                // Flush accumulated user-role cache before this assistant turn.
                flushCache( exchangeCache );

                // Track owned tool call IDs so matching results are
                // identified as native when encountered later.
                for (Part part : exchange.parts)
                {
                    if (part instanceof ToolCallPart tc
                            && tc.toolCallId != null
                            && tc.participantId == modelParticipantId)
                    {
                        nativeToolCallIds.add( tc.toolCallId );
                    }
                }
                // Translate this assistant exchange directly to native messages.
                // TODO: addAssistantMessages( exchanges, modelParticipantId );
            }
            else if (ROLE.user.equals(
                    role ))     // Test for user in case system ever become relevant
            {
                boolean addToExchangeCache = true;  // flag to add this contribution to a collapsed user turn

                for (Part part : exchange.parts)
                {
                    if (   part instanceof ToolResultPart tr
                        && nativeToolCallIds.contains( tr.toolCallId ))
                    {
                        // Add this tool call result to the result list
                        // TODO: addToToolResult( tr )
                        addToExchangeCache = false;
                    }
                    if (addToExchangeCache)
                        exchangeCache.add( exchange );
                }
            }
        }
        // Final flush -- remaining cached exchanges after the loop ends.
        if (0 < flushCache( exchangeCache ))
        {
            // we flushed a user turn, so we need a synthetic system turn before the last user message
            // TODO: addAssistantMessages( exchanges, modelParticipantId );
        }
        if (  ultimateExchange.parts.getFirst() instanceof ToolResultPart tr
                && nativeToolCallIds.contains( tr.toolCallId ) )
        {
            // The matching tool call was made by this model &mdash;
            // emit the result natively to avoid double-billing
            // for potentially large tool result content.
            // The exchange is NOT added to the XML cache.
            // TODO: addToolResult( tr.toolCallId, tr.resultJson, tr.isError );
        }
        else
        {
            exchangeCache.add( ultimateExchange );
        }
        // Ensure the first non-system message is user role.
        // TODO: ensureFirstNonSystemIsUser( messages );

        // Step 3: Build the request object.
        Object request = null;

        // TODO: request = buildRequestObject( modelId, generationConfig, messages );
        return toJson( request );
    }

    /**
     * Builds the provider HTTP request from a serialized request body.
     * Subclasses override this to add provider-specific headers.
     *
     * @param requestBody the serialized JSON request body
     * @param modelName     the model being invoked
     * @param apiKey      the provider API key
     * @return a fully configured {@link HttpRequest}
     */
    protected HttpRequest buildHttpRequest( String requestBody,
            String modelName,
            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( java.net.URI.create( getEndpointUrl( modelName, apiKey ) ) )
                .header( "Content-Type", "application/json" )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

    // -------------------------------------------------------------------------
    // Concrete send() — never throws
    // -------------------------------------------------------------------------

    /**
     * Sends an LLM request and returns a generic {@link AIResponse}.
     *
     * <p>All error conditions are captured and returned as a failure AIResponse.</p>
     *
     * @param aiRequest        the generic request from ContributionManager
     * @param generationConfig the generation parameters for this invocation
     * @param modelName        the model to invoke
     * @param apiKey           the provider API key to use
     * @return a canonical AIResponse; never null
     */
    public List<AIResponsePair> send(
            AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelName,
            String           apiKey,
            IFileStore       fileStore )
    {
        int modelParticipantId = 0;
        try
        {
            // WARNING: returns null if model name is not found.
            modelParticipantId = new ParticipantManager( programDataDirectory )
                    .findModelByName( modelName ).modelId;
            String requestBody = buildRequestBody( aiRequest, generationConfig,
                    modelName, modelParticipantId, apiKey, fileStore );

            HttpRequest httpRequest = buildHttpRequest( requestBody, modelName,  apiKey );

            HttpResponse<String> httpResponse = httpClient.send(
                    httpRequest, HttpResponse.BodyHandlers.ofString() );

            // subclasses are required to deal with all failures. If the failure
            // is returned by the provider the subclass must build a generic failure
            // response. If the error is a network error (e.g. timeout, 404-not found,
            // authentication failure etc.) the subclass must create the appropriate
            // "scar" AIResponse. parseResponse must not throw any exception.
            List<AIResponsePair> response = parseResponse( httpResponse, modelParticipantId,
                    modelName, fileStore, requestBody );
            AIResponse assistantTurn = response.getLast().assistantTurn;
            if (assistantTurn.isFailure())
            {
                Part lastPart = aiRequest.exchanges.getLast().parts.getLast();
                if ( lastPart instanceof ToolResultPart)
                    assistantTurn.setToolFailure();
            }
            return response;
        }
        catch ( InterruptedException interruptedException )
        {
            Thread.currentThread().interrupt();     // required to reset the interrupted flag
            return List.of( new AIResponsePair( AIResponse.forFailure(
                    modelParticipantId, modelName,
                    "NETWORK_ERROR",
                    "Request interrupted: "
                            + interruptedException.getMessage(), "parseResponse(  )" ),
                    null ));
        }
        catch ( Exception exception )
        {
            return List.of( new AIResponsePair( AIResponse.forFailure(
                    modelParticipantId, modelName,
                    "NETWORK_ERROR",
                    exception.getMessage(), "response3" ),
                    null ));
        }
    }

    /*
400	INVALID_ARGUMENT	Malformed JSON, missing fields, bad syntax.
400	FAILED_PRECONDITION	Request rejected due to system state (e.g., region blocked, tier requirement).
400	OUT_OF_RANGE	Numeric argument out of allowed bounds (e.g., bad parameter value).

401	UNAUTHENTICATED	Missing or invalid API key / token.
403	PERMISSION_DENIED	Key valid, but project/account lacks permission.

404	NOT_FOUND	Model ID string or resource URL does not exist.
-- gemini only
409	ALREADY_EXISTS	Resource key collision (e.g., context cache ID).
409	ABORTED	Concurrency/state conflict during an operation.

429	RESOURCE_EXHAUSTED	Rate limit or token quota exceeded.
-- gemini only
499	CANCELLED	Client closed the connection before output finished.
-- all server error
500	INTERNAL	Google backend application crash/fault.
500	UNKNOWN	Unhandled backend exception.
500	DATA_LOSS	Unrecoverable backend data corruption.
501	UNIMPLEMENTED	Endpoint or verb not supported by the model.

503	UNAVAILABLE	Capacity drop, load shedding, GPU availability outage.
504	DEADLINE_EXCEEDED	Server gateway timed out processing deep reasoning or large context.
--Anthropic
529 overloaded_error,equivalent to 503.
     */

    /**
     * Maps provider error codes and HTTP statuses to canonical Digital Salon failure reasons.
     *
     * <p>Provider errors are distinct from scars. These reasons are used to populate
     * {@link AIResponse#failureReason}, which is persisted in the Contribution.
     * The MCP may choose to convert some provider errors into scars if the error is
     * transient or unrecoverable, but that decision is made above this layer.</p>
     */
    protected String mapProviderError( String errorCode, String errorType, int statusCode )
    {
        switch( statusCode )
        {
            // HTTP status takes precedence for certain ranges
            case 400:
                return "INVALID_REQUEST";

            case 401:
            case 403:
                return "AUTHENTICATION_ERROR";

            case 429:
            case 503:
            case 529:
                return "RATE_LIMITED";
        }
        if (statusCode >= 500)
            return "PROVIDER_SERVER_ERROR";  // 500, 502, 504

        if ( errorCode != null )
        {
            return switch ( errorCode )
            {
                case "invalid_api_key"          -> "AUTHENTICATION_ERROR";
                case "insufficient_quota"       -> "QUOTA_EXCEEDED";
                case "rate_limit_exceeded"      -> "RATE_LIMITED";
                case "model_not_found"          -> "INVALID_MODEL";
                case "context_length_exceeded"  -> "CONTEXT_OVERFLOW";
                case "content_policy_violation" -> "SAFETY_BLOCK";
                default                         -> "PROVIDER_ERROR";
            };
        }

        if ( errorType != null )
        {
            return switch ( errorType )
            {
                case "authentication_error" -> "AUTHENTICATION_ERROR";
                case "rate_limit_error"     -> "RATE_LIMITED";
                case "server_error"         -> "PROVIDER_SERVER_ERROR";
                default                     -> "PROVIDER_ERROR";
            };
        }

        return "PROVIDER_ERROR";
    }


    /**
     * Parses the provider's raw JSON response body into a canonical
     * {@link AIResponse}.
     *
     * @param httpResponse       the raw HttpResponse from the provider
     * @param modelParticipantId the participantId associated with this model
     * @param modelName          the model that produced this response
     * @return a canonical AIResponse; never null
     */
    protected abstract List<AIResponsePair> parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelName, IFileStore fileStore, String request );

    // -------------------------------------------------------------------------
    // Protected helpers
    // -------------------------------------------------------------------------

    protected enum ROLE { user, assistant, system }

    /**
         * Projects the Chat Completions role for an Exchange.
         *
         * <p>{@link AiResponsePart} or {@link ToolCallPart} with matching
         * {@code participantId} / {@code modelId} → {@code "assistant"}.
         * Everything else → {@code "user"} (collapsed into the transcript).</p>
         *
         * <p>Note: {@link ToolCallPart#participantId} equals {@code modelId}
         * per §4.25. The ownership check uses {@code participantId} directly —
         * see the comment in GeminiClient.projectRole() for the full explanation
         * of why modelId is not used here.</p>
         *
         * @param exchange      the Exchange to project a role for
         * @param targetModelId the model being invoked
         * @return {@code "assistant"} or {@code "user"}
         */
        ROLE projectRole( Exchange exchange, int targetModelId )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof AiResponsePart aiPart
                        && targetModelId == aiPart.participantId )
                    return ROLE.assistant;
                if ( part instanceof ToolCallPart tcp
                        && targetModelId == tcp.participantId )
                    return ROLE.assistant;
            }
            return ROLE.user;
        }

        /**
         * Reads the raw bytes of a file referenced by a salon-relative path of
         * the form {@code "{salonId}/{filename}"}. Constructs a {@link IFileStore}
         * rooted at {@code {programDataDirectory}/salons/{salonId}} and reads
         * the remainder of the path from it.
         *
         * <p>Returns null if the file cannot be read for any reason. Never throws.</p>
         *
         * @param localFilePath  the salon-relative path; must contain at least two
         *                       components (salonId and filename)
         * @return the file bytes, or null on any failure
         */
    protected byte[] readFileBytes( String localFilePath,
            IFileStore fileStore )
    {
        try
        {
            Path   localPath = Path.of( localFilePath );
            Path   salonDir  = programDataDirectory.resolve( "salons" )
                    .resolve( localPath.getName( 0 ).toString() );
            String filePath  = localPath.subpath( 1, localPath.getNameCount() ).toString();
//            try ( FileStore fileStore = FileStore.build( salonDir, vcsUsername, vcsPassword ) )
            {
                return fileStore.readBytes( filePath );
            }
        }
        catch ( Exception e )
        {
            System.err.println( "WARNING: AIClient.readFileBytes(): failed to read "
                    + localFilePath + ": " + e.getMessage() );
            return null;
        }
    }

    protected void writeFileString( String localFilePath, String content,
            ParticipantManager.SalonParticipantRecord participant )
    {
        try
        {
            Path localPath = Path.of( localFilePath );
            Path salonDir = programDataDirectory.resolve( "salons" )
                    .resolve( localPath.getName( 0 ).toString() );
            Path filePath = localPath.subpath( 1, localPath.getNameCount() );
            try (IFileStore fileStore = IFileStore.build( salonDir, List.of( participant.getVcsDetails() )))
            {
                fileStore.write( filePath.toString(), content );
            }
        }
        catch (UnsupportedOperationException e)
        {
            // SVN-backed FileStore; write-back not supported — silently skip
        }
        catch (Exception e)
        {
            System.err.println( "WARNING: AIClient.writeFileString(): failed to write "
                    + localFilePath + ": " + e.getMessage() );
        }
    }


    /**
     * Converts raw file bytes to a text representation suitable for injection
     * into a provider message as a fallback for file types that the provider
     * cannot accept as native document blocks.
     *
     * <p>The content is wrapped in a {@code <filedata>} XML element with a
     * {@code filename} attribute and CDATA-wrapped body. Bytes are decoded
     * as UTF-8; non-decodable bytes are replaced with the Unicode replacement
     * character.</p>
     *
     * <p>Subclasses may override this method to produce a provider-specific
     * format. The default implementation is suitable for all providers that
     * accept XML narrative.</p>
     *
     * @param bytes    the raw file bytes; never null
     * @param filename the display filename; used as the {@code filename}
     *                 attribute value
     * @return a {@code <filedata>} XML string; never null
     */
    protected String fileContentAsText( byte[] bytes, String filename, String mimeType )
    {
        String content = new String( bytes, StandardCharsets.UTF_8 );
        return "<filedata filename=\"" + filename + "\" mime-type=\""
                + mimeType + "\">"
                + "<![CDATA[" + content + "]]>"
                + "</filedata>";
    }
    /**
     * Produces a provider-neutral XML representation of a sequence of
     * Exchanges that cannot be passed directly to the target model as
     * native turns.
     *
     * <p>Delegates to {@link XmlMessageCreator#collapseAndBridge}. Subclasses
     * may override this method to produce a non-XML structure appropriate for
     * their provider — {@code ChatCompletionsClient} overrides it to produce
     * a plain-text transcript format.</p>
     *
     * @param exchanges          the accumulated non-target Exchanges to collapse;
     *                           never null, never empty
     * @return a string containing the collapsed representation; never null
     */
    protected String collapseAndBridge( List<Exchange>     exchanges )
    {
        try
        {
            return XmlMessageCreator.collapseAndBridge( exchanges, new ParticipantManager( programDataDirectory ) );
        }
        catch (SQLException ignore)
        {
            return "";
        }
    }

    /**
     * Formats a Part as a complete XML {@code <message>} element.
     *
     * <p>Delegates to {@link XmlMessageCreator#formatAsMessage}. Subclasses
     * may override this method to produce a provider-specific attribution
     * format. {@code ChatCompletionsClient} overrides it to produce the
     * {@code [EV | timestamp | participant]} prefix format instead of XML.</p>
     *
     * @param part               the Part to format; must not be null
     * @return a complete {@code <message>} element string
     */
    protected String formatAsMessage( Part part )
    {
        try
        {
            return XmlMessageCreator.formatAsMessage( part, new ParticipantManager( programDataDirectory ) );
        }
        catch (SQLException e)
        {
            return "";
        }
    }

    /**
     * Formatter for the plain-text transcript attribution prefix timestamp.
     * Format: {@code yyyy-MM-dd HH:mm UTC}
     */
    protected static final DateTimeFormatter TRANSCRIPT_TIME_FORMATTER =
            DateTimeFormatter.ofPattern( "yyyy-MM-dd HH:mm" )
                    .withZone( ZoneOffset.UTC );


    /**
     * Serializes an object to a JSON string using the shared {@link #MAPPER}.
     * Wraps {@link com.fasterxml.jackson.core.JsonProcessingException} as a
     * {@link RuntimeException} — serialization of our own wire-format model
     * classes should never fail.
     *
     * @param value the object to serialize
     * @return the JSON string
     */
    protected String toJson( Object value )
    {
        try
        {
            return MAPPER.writeValueAsString( value );
        }
        catch ( com.fasterxml.jackson.core.JsonProcessingException e )
        {
            throw new RuntimeException( "JSON serialization failed: "
                    + e.getMessage(), e );
        }
    }

    /**
     * Deserializes a JSON string to an instance of the given class using
     * the shared {@link #MAPPER}. Returns null on failure rather than
     * throwing, allowing callers to handle parse errors gracefully.
     *
     * @param json      the JSON string to deserialize
     * @param valueType the target class
     * @param <T>       the target type
     * @return the deserialized instance, or null if parsing fails
     */
    protected <T> T fromJson( String json, Class<T> valueType )
    {
        try
        {
            return MAPPER.readValue( json, valueType );
        }
        catch ( com.fasterxml.jackson.core.JsonProcessingException e )
        {
            return null;
        }
    }
}