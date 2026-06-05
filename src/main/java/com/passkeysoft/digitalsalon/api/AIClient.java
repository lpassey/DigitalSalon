package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.ParticipantRecord;
import com.passkeysoft.digitalsalon.svn.FileStore;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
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
 *   <li>{@code AnthropicClient} — Anthropic Messages API</li>
 *   <li>{@code OpenAiClient} — OpenAI Chat Completions or Responses API</li>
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
 * <h2>Subclass contract</h2>
 * <p>Subclasses must implement four methods:</p>
 * <ul>
 *   <li>{@link #getEndpointUrl(String, String)} — returns the full provider
 *       endpoint URL for the given model ID.</li>
 *   <li>{@link #buildRequestBody(AIRequest, GenerationConfig, String, int, String)}
 *       — translates the canonical AIRequest and GenerationConfig into the
 *       provider's JSON wire format.</li>
 *   <li>{@link #parseResponse(HttpResponse, int, String)} — parses the provider's response
 *      into a canonical {@link AIResponse}, which may include a failure message.</li>
 *   <li>{@link #uploadFile(byte[], String, String)} — uploads a file to the provider's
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
    protected static final ObjectMapper MAPPER = buildMapper();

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

    protected String endpoint;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs an AIClient with a shared long-lived HttpClient.
     */
//    protected AIClient()
//    {
//        this.httpClient = HttpClient.newBuilder()
//                .version( HttpClient.Version.HTTP_2 )
//                .connectTimeout( Duration.ofSeconds( 30 ) )
//                .build();
//    }
//
//    /**
//     * Test constructor that accepts a pre-built HttpClient, allowing
//     * mock injection without reflection.
//     *
//     * @param mockClient the HttpClient to use in place of a real one
//     */
//    protected AIClient( HttpClient mockClient )
//    {
//        this.httpClient = mockClient;
//    }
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
     * uses — the one containing {@code participant.db}. Provider-specific
     * cache files (e.g. {@code gemini_files.properties},
     * {@code anthropic_files.properties}) are written here alongside the
     * database. Subclasses may use this directory for any other
     * provider-specific persistence needs.</p>
     *
     * <p>This is the sole constructor. All subclass constructors must call
     * {@code super( httpClient, programDataDirectory )}. The no-arg and
     * mock-injection constructors previously used in tests are replaced by
     * this constructor — tests pass a {@link MockHttpClient} and
     * {@code Path.of( System.getProperty( "java.io.tmpdir" ) )} as
     * arguments.</p>
     *
     * @param httpClient           the shared HTTP client; never null
     * @param programDataDirectory the program data directory; never null;
     *                             must exist and be writable
     */
    protected AIClient( HttpClient httpClient, Path programDataDirectory, String endpoint )
    {
        this.httpClient           = httpClient;
        this.programDataDirectory = programDataDirectory;
        this.endpoint = endpoint;
    }

    // -------------------------------------------------------------------------
    // Abstract methods — subclass contract
    // -------------------------------------------------------------------------

    /**
     * Returns the full provider endpoint URL for the given model.
     *
     * @param modelId the model identifier, e.g. {@code "gemini-2.5-flash"}
     * @param apiKey  the provider API key
     * @return the full endpoint URL string
     */
    protected abstract String getEndpointUrl( String modelId, String apiKey );

    /**
     * Translates a canonical {@link AIRequest} and {@link GenerationConfig}
     * into the provider's JSON wire-format request body.
     *
     * @param aiRequest        the canonical request from ContributionManager
     * @param generationConfig the generation parameters for this invocation
     * @param modelId          the model identifier to target
     * @param modelParticipantId the participantId associated with this model
     * @param apiKey           the provider API key
     * @return the provider-specific JSON request body string
     */
    protected abstract String buildRequestBody( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            int modelParticipantId,
            String           apiKey );

    /**
     * Parses the provider's raw JSON response body into a canonical
     * {@link AIResponse}.
     *
     * @param httpResponse the raw HttpResponse from the provider
     * @param modelId         the model that produced this response
     * @return a canonical AIResponse; never null
     */
    protected abstract AIResponse parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelId );

    /**
     * Uploads a file to the provider's file storage and returns the full
     * provider file URI or ID. Called by MCP when a FileReferencePart's
     * sourceUri has no entry in the provider's file ID cache.
     *
     * <p>The file bytes are supplied directly — callers are responsible for
     * reading from SVN or the filesystem before invoking this method. This
     * avoids redundant I/O: SVN-sourced files are read once via
     * {@link FileStore#readBytes} and
     * passed directly; filesystem-sourced files are read once via
     * {@link java.nio.file.Files#readAllBytes}.</p>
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
            String fileName,
            String apiKey ) throws ProviderFileException;

    /**
     * Returns all files currently stored on the provider's file storage
     * service for the account associated with the given API key.
     *
     * <p>MCP uses this list to reconcile the local file ID cache against
     * what the provider actually has — detecting expired or deleted files
     * and purging stale entries from the properties file.</p>
     *
     * <p>Implementations should handle pagination transparently, returning
     * all files across all pages in a single list.</p>
     *
     * @param apiKey the provider API key
     * @return a list of {@link ProviderFile} descriptors; never null,
     *         may be empty if no files are stored
     * @throws ProviderFileException if the upload fails for any reason
     */
    public abstract List<ProviderFile> getFileList( String apiKey ) throws ProviderFileException;


    
    
    
    // -------------------------------------------------------------------------
    // Concrete send() — never throws
    // -------------------------------------------------------------------------

    /**
     * Sends an LLM request and returns a canonical {@link AIResponse}.
     *
     * <p>This method never throws. All error conditions are captured and
     * returned as a failure AIResponse.</p>
     *
     * @param aiRequest        the canonical request from ContributionManager
     * @param generationConfig the generation parameters for this invocation
     * @param modelName          the model to invoke
     * @param apiKey           the provider API key
     * @return a canonical AIResponse; never null
     */
    public AIResponse send( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelName,
            String           apiKey )
    {
        int modelParticipantId = 0;
        try
        {
            // WARNING: returns null if model name is not found.
            modelParticipantId = new ParticipantManager( programDataDirectory ).findModel( modelName ).participantId;
            String requestBody = buildRequestBody( aiRequest, generationConfig,
                    modelName, modelParticipantId, apiKey );

            HttpRequest httpRequest = buildHttpRequest(
                    requestBody, modelName, apiKey );

            HttpResponse<String> httpResponse = httpClient.send(
                    httpRequest, HttpResponse.BodyHandlers.ofString() );
            
            // TODO: subclasses must be allowed to parse the response even on failures.
            // as an example, if a file upload has expired the client must be allowed
            // to re-upload the file and retry. Perhaps parseResponse should accept
            // the httpReponse as a parameter so it can respond appropriately
            
//            if ( httpResponse.statusCode() == 200 )
            {
                return parseResponse( httpResponse, modelParticipantId, modelName );
            }
//            else
//            {
//                return AIResponse.forFailure(
//                        modelParticipantId, modelName,
//                        "HTTP_ERROR_" + httpResponse.statusCode(),
//                        httpResponse.body(), "response1" );
//            }
        }
        catch ( InterruptedException interruptedException )
        {
            Thread.currentThread().interrupt();
            return AIResponse.forFailure(
                    modelParticipantId, modelName,
                    "NETWORK_ERROR",
                    "Request interrupted: "
                            + interruptedException.getMessage(), "parseResponse(  )" );
        }
        catch ( Exception exception )
        {
            return AIResponse.forFailure(
                    modelParticipantId, modelName,
                    "NETWORK_ERROR",
                    exception.getMessage(), "response3" );
        }
    }
    
    // -------------------------------------------------------------------------
    // Singleton-per-provider client map
    //
    // Keyed by modelId. Populated lazily on first forModel() call for each
    // model. Static — one map shared across all Salons and invocations.
    // ConcurrentHashMap guarantees at-most-one instantiation per modelId
    // under concurrent access without explicit synchronization.
    // -------------------------------------------------------------------------

    private static final ConcurrentHashMap<String, AIClient>
            clientMap = new ConcurrentHashMap<>();

    /**
     * Returns the singleton {@link AIClient} for the given model,
     * instantiating it on first call via {@link Class#forName(String)}.
     *
     * <p>The {@code clientClass} value from the {@code models} table is the
     * fully-qualified class name of an {@link AIClient} subclass. All
     * subclasses must provide the canonical constructor
     * {@code (HttpClient, Path, String)} — receiving the shared HTTP client,
     * the program data directory, and the endpoint URL respectively.</p>
     *
     * <p>The singleton map is keyed by {@code modelId}. Once instantiated,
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
     * @param modelId              the model identifier; used as the singleton
     *                             map key
     * @param clientClass          the fully-qualified AIClient subclass name
     *                             from the {@code models} table
     * @param endpoint             the provider endpoint URL from the
     *                             {@code models} table; passed to the
     *                             subclass constructor
     * @param programDataDirectory the program data directory; passed to the
     *                             subclass constructor
     * @param httpClient           the shared HTTP client; passed to the
     *                             subclass constructor
     * @return the singleton AIClient for this modelId
     * @throws ClientInstantiationException if the class cannot be loaded,
     *         does not provide the canonical constructor, or throws during
     *         instantiation
     */
    public static AIClient forModel( String     modelId,
            String     clientClass,
            String     endpoint,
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
            clientForModel = clientMap.computeIfAbsent( modelId, id ->
            {
                try
                {
                    Class<?> clazz = Class.forName( clientClass );

                    java.lang.reflect.Constructor<?> ctor =
                            clazz.getDeclaredConstructor(
                                    HttpClient.class, Path.class, String.class );
                    ctor.setAccessible( true );
                    return (AIClient) ctor.newInstance(
                            httpClient, programDataDirectory, endpoint );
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
                            + clientClass + " for model " + modelId
                            + ": " + cause.getMessage() );
            throw new ClientInstantiationException(
                    modelId, clientClass,
                    "AIClient instantiation failed for model " + modelId
                            + " (class: " + clientClass + "): " + cause.getMessage(),
                    cause );
        }
        return clientForModel;
    }

    // -------------------------------------------------------------------------
    // Protected helpers
    // -------------------------------------------------------------------------

    /**
     * Produces a provider-neutral XML representation of a sequence of
     * Exchanges that cannot be passed directly to the target model as
     * native turns.
     *
     * <p>Called by {@code buildRequestBody()} implementations when a run
     * of non-target-model Exchanges has accumulated in the cache. The
     * returned string is injected as the text content of a single
     * user-role turn in the provider's native wire format.</p>
     *
     * <p>FILE and TEXT parts within the same Exchange are combined into a
     * single {@code <message type="TEXT">} element. Each file reference
     * appears as a {@code <file-name>} child element, followed by the
     * CDATA text body. If an Exchange has file references but no text,
     * a synthetic "A file was uploaded." text is used. File references
     * without an accompanying text part still produce a combined message
     * rather than a standalone FILE message.</p>
     *
     * <p>Subclasses may override this method to produce a non-XML structure
     * appropriate for their provider.</p>
     *
     * @param exchanges the accumulated non-target Exchanges to collapse;
     *                  never null, never empty
     * @return a string containing the collapsed representation; never null
     */
    protected String collapseAndBridge( List<Exchange> exchanges )
    {
        StringBuilder xml = new StringBuilder();
        xml.append( "<conversation>\n" );

        for ( Exchange exchange : exchanges )
        {
            // --- Collect parts by type within this Exchange ---
            List<FileReferencePart> fileRefs  = new ArrayList<>();
            TextPart                textPart  = null;
            List<Part>              otherParts = new ArrayList<>();

            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart frp )
                    fileRefs.add( frp );
                else if ( part instanceof TextPart tp )
                    textPart = tp;
                else
                    otherParts.add( part );
            }

            // --- Emit non FILE+TEXT parts
            for ( Part part : otherParts ) try
            {
                appendMessageElement( xml, part );
            }
            catch (SQLException ignore ) {}

            // --- Emit combined FILE+TEXT message if any file refs present ---
            if ( !fileRefs.isEmpty() )
            {
                // Use existing text if present; synthesize if not.
                String text = (textPart != null)
                              ? textPart.text
                              : "A file was uploaded.";

                // Attribution comes from the text part if present,
                // otherwise from the first file ref part.
                Part attribution = (textPart != null)
                                   ? textPart
                                   : fileRefs.getFirst();
                try
                {
                    appendFileTextMessage( xml, fileRefs, text, attribution );
                }
                catch (SQLException ignore ) {}
            
        }
            else if ( textPart != null ) try
            {
                // Plain text message — no file references in this Exchange.
                appendMessageElement( xml, textPart );
            }
            catch (SQLException ignore ) {}
        }

        xml.append( "</conversation>" );
        return xml.toString();
    }
    
    private String getParticipantName( Part part )
            throws SQLException
    {
        String displayName = "mcp";
        if (part.participantId > 0)
        {
            ParticipantRecord particpant = new ParticipantManager( programDataDirectory )
                    .findParticipant( part.participantId );
            if (null != particpant)
                displayName = particpant.participantName;
        }
        return displayName;
    }
    /**
     * Appends a combined file-and-text {@code <message>} element.
     * {@code <file-name>} children appear first (in encounter order),
     * followed by the CDATA text body.
     *
     * @param xml         the buffer to append to
     * @param fileRefs    the file reference parts to emit as {@code <file-name>} children
     * @param text        the text content for the CDATA body
     * @param attribution the Part whose contributionId, participantId, and
     *                    timestamp are used for the message attributes
     */
    private void appendFileTextMessage( StringBuilder  xml,
            List<FileReferencePart> fileRefs,
            String                text,
            Part                  attribution )
            throws SQLException
    {
        xml.append( "    <message" )
                .append( " contribution=\"" ).append( attribution.contributionId ).append( "\"" )
                .append( " type=\"TEXT\"" )
                .append( " participant=\"" ).append( getParticipantName( attribution )).append( "\"" )
                .append( " timestamp=\"" ).append( attribution.timestamp ).append( "\"" )
                .append( ">\n" );

        // File references first, text last.
        for ( FileReferencePart fileRef : fileRefs )
        {
            xml.append( "        <file-name>" )
                    .append(  fileRef.fileName )
                    .append( "</file-name>\n" );
        }

        xml.append( "        <![CDATA[" ).append( text ).append( "]]>\n" );
        xml.append( "    </message>\n" );
    }

    /**
     * Appends a single {@code <message>} element to the XML buffer for the
     * given Part. The element type and child elements are determined by the
     * runtime type of the Part.
     *
     * @param xml  the buffer to append to
     * @param part the Part to render as a {@code <message>} element
     */
    private void appendMessageElement( StringBuilder xml, Part part )
            throws SQLException
    {
        String type = messageType( part );
        xml.append( "    <message" )
                .append( " contribution=\"" ).append( part.contributionId ).append( "\"" )
                .append( " type=\"" ).append( type ).append( "\"" )
                .append( " participant=\"" ).append( getParticipantName( part )).append( "\"" )
                .append( " timestamp=\"" ).append( part.timestamp.toString() ).append( "\"" )
                .append( ">\n" );

        if ( part instanceof TextPart tp )
        {
            xml.append( "        <![CDATA[" ).append( tp.text ).append( "]]>\n" );
        }
        else if ( part instanceof FileReferencePart fp )
        {
            xml.append( "        <filename>" )
                    .append( fp.fileName )
                    .append( "</filename>\n" );
            xml.append( "        <mime-type>" ).append( fp.mimeType ).append( "</mime-type>\n" );
            xml.append( "        <file-ref>" ).append( fp.localFilePath ).append( "</file-ref>\n" );
        }
        else if ( part instanceof InlineDataPart dp )
        {
            xml.append( "        <mime-type>" ).append( dp.mimeType ).append( "</mime-type>\n" );
            xml.append( "        <data encoding=\"base64\"><![CDATA[" )
                    .append( java.util.Base64.getEncoder().encodeToString( dp.data ) )
                    .append( "]]></data>\n" );
        }
        else if ( part instanceof ToolCallPart tc )
        {
            xml.append( "        <tool-name>" ).append( tc.toolName ).append( "</tool-name>\n" );
            xml.append( "        <tool-call-id>" ).append( tc.toolCallId ).append( "</tool-call-id>\n" );
            appendToolArguments( xml, tc.argumentsJson );
        }
        else if ( part instanceof ToolResultPart tr )
        {
            xml.append( "        <tool-name>" ).append( tr.toolName ).append( "</tool-name>\n" );
            xml.append( "        <tool-call-id>" ).append( tr.toolCallId ).append( "</tool-call-id>\n" );
            xml.append( "        <content><![CDATA[" ).append( tr.resultJson ).append( "]]></content>\n" );
        }
        else if ( part instanceof ScarPart scar )
        {
            xml.append( "        <failure-reason>" )
                    .append( scar.failureReason )
                    .append( "</failure-reason>\n" );
            if ( scar.failureExplanation != null )
            {
                xml.append( "        <failure-text><![CDATA[" )
                        .append( scar.failureExplanation )
                        .append( "]]></failure-text>\n" );
            }
        }
        xml.append( "    </message>\n" );
    }

    /**
     * Formats a Part as a complete XML {@code <message>} element.
     *
     * <p>This is the canonical attribution format for all non-target
     * exchanges passed to a provider. The returned string is a complete
     * self-contained {@code <message>} element consistent with the
     * {@code <conversation>} schema produced by
     * {@link #collapseAndBridge(List)}.</p>
     *
     * <p>Subclasses may override this method to produce a provider-specific
     * attribution format. {@code ChatCompletionsClient} overrides it to
     * produce the {@code [EV | timestamp | participant]} prefix format
     * instead of XML.</p>
     *
     * @param part the Part to format; must not be null
     * @return a complete {@code <message>} element string
     */
    protected String formatAsMessage( Part part )
    {
        StringBuilder sb = new StringBuilder();
        try
        {
            appendMessageElement( sb, part );
        }
        catch (SQLException ignore)
        { }
        return sb.toString();
    }


    /**
     * Returns the XML message type string for the given Part.
     */
    private String messageType( Part part )
    {
        if ( part instanceof FileReferencePart ) return "FILE";
        if ( part instanceof InlineDataPart )    return "DATA";
        if ( part instanceof ToolCallPart )      return "TOOL_CALL";
        if ( part instanceof ToolResultPart )    return "TOOL_RESULT";
        if ( part instanceof ScarPart )          return "SCAR";
        // default
        return "TEXT";
    }

    /**
     * Hydrates all {@link FileReferencePart} instances in the AIRequest
     * with provider-specific file IDs before {@link #send} is called.
     *
     * <p>This method enforces the MCP hydration invariant: by the time
     * {@link #send} is called, every {@link FileReferencePart#fileKey} in
     * the {@link AIRequest} must contain a valid provider-specific file ID.
     * {@link #buildRequestBody} implementations rely on this unconditionally
     * — they treat {@code fileKey} as an already-hydrated provider URI and
     * use it directly without reading from disk.</p>
     *
     * <p>The {@code fileKey} on each {@link FileReferencePart} encodes the
     * storage backend via a prefix scheme:</p>
     * <ul>
     *   <li>{@code svn:} — the remainder is a repository-relative path
     *       (e.g. {@code svn:levin-salon/morphogenesis.pdf}). The file bytes
     *       are read from the SVN repository via the supplied
     *       {@link FileStore} and uploaded
     *       via {@link #uploadFile}.</li>
     *   <li>{@code file:} or no prefix — the remainder is a local filesystem
     *       path. The file bytes are read from disk and uploaded via
     *       {@link #uploadFile}.</li>
     * </ul>
     *
     * <p>The subclass cache is consulted first via {@link #getCachedFileKey}.
     * If a cached provider ID exists it is used directly, bypassing both the
     * repository read and the upload. The cache key is the normalized
     * {@code fileKey} value (forward slashes, prefix included) so that
     * SVN-sourced and filesystem-sourced files occupy distinct cache
     * namespaces.</p>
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
     * @param fileReader the FileReader to use for SVN and filesystem reads;
     *                   may be null, in which case SVN-prefixed references
     *                   are left un-hydrated
     * @param apiKey     the provider API key used for file uploads
     */
    public void hydrateFileReferences( AIRequest  aiRequest,
            FileStore fileReader,
            String     apiKey )
    {
        for ( Exchange exchange : aiRequest.exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if (   !(part instanceof FileReferencePart fileRef)
                    || null == fileRef.localFilePath )
                    continue;

                // Cache hit — use the stored provider ID directly.
                String cached = getCachedFileKey( fileRef.localFilePath );
                if ( null != cached )
                {
                    fileRef.remoteKey = cached;
                    continue;
                }

                // Read the file bytes via the FileReader, was constructed by FileReader.build()
                // according to the Salon's storageUri.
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

    /**
     * Looks up a provider file ID from this client's persistent file cache.
     *
     * <p>The cache maps local filesystem paths to provider-specific file IDs
     * (e.g. Anthropic {@code file_} IDs, Gemini Files API URIs). It is
     * persisted across process restarts — typically as a properties file in
     * the program data directory named after the provider
     * (e.g. {@code anthropic_files.properties}, {@code gemini_files.properties}).
     * </p>
     *
     * <p>Subclasses with no file storage API (e.g. {@link ChatCompletionsClient})
     * return null unconditionally.</p>
     *
     * @param localFilePath the absolute local filesystem path used as the
     *                      cache key; never null
     * @return the cached provider file ID, or null if the file has not
     *         previously been uploaded to this provider
     */
    protected abstract String getCachedFileKey( String localFilePath );
    
    /**
     * Removes a cache entry by its local file path key.
     *
     * <p>Called by MCP when a provider reports that a previously uploaded
     * file is no longer available — expired, deleted, or otherwise stale.
     * Removing the entry by path forces {@link #hydrateFileReferences} to
     * re-upload the file on the next invocation rather than attempting to
     * use the stale provider ID.</p>
     *
     * <p>Implementations must persist the removal immediately — the same
     * durability requirement as {@link #cacheFileKey}.</p>
     *
     * <p>Subclasses with no file storage API implement this as a no-op.</p>
     *
     * @param localFilePath the local filesystem path used as the cache key;
     *                      never null; no-op if the key is not present
     */
    protected abstract void evictCachedFileByPath( String localFilePath );
    
    /**
     * Removes a cache entry by its provider file key (URI or ID).
     *
     * <p>Called by MCP when reconciling the local cache against the live
     * provider file list — any entry whose provider file key no longer
     * appears in the provider's list is stale and must be evicted. This
     * allows MCP to purge expired Gemini files (48-hour TTL) or deleted
     * Anthropic files discovered during a {@link #getFileList} reconciliation
     * pass, without needing to know the original local file path.</p>
     *
     * <p>The implementation must scan the cache for entries whose value
     * matches {@code providerFileKey} and remove them. If multiple entries
     * map to the same provider key (unusual but possible if the same file
     * was uploaded twice), all matching entries are removed.</p>
     *
     * <p>Implementations must persist the removal immediately.</p>
     *
     * <p>Subclasses with no file storage API implement this as a no-op.</p>
     *
     * @param providerFileKey the provider file URI or ID value to search for;
     *                        never null; no-op if no entry has this value
     */
    
    
    protected abstract void evictCachedFileByKey( String providerFileKey );
    /**
     * Stores a provider file ID in this client's persistent file cache.
     *
     * <p>Called by {@link #hydrateFileReferences} immediately after a
     * successful {@link #uploadFile} call, before hydrating the
     * {@link FileReferencePart}. The cache entry maps the local filesystem
     * path to the provider-specific file ID so that subsequent invocations
     * referencing the same file do not re-upload it.</p>
     *
     * <p>Subclasses with no file storage API (e.g. {@link ChatCompletionsClient})
     * implement this as a no-op.</p>
     *
     * <p>Implementations must write the entry durably — to a properties file
     * or equivalent persistent store — so that the cached ID survives process
     * restarts. A cache entry that is lost on restart causes an unnecessary
     * re-upload on the next invocation, which is wasteful but not incorrect.</p>
     *
     * @param localFilePath the absolute local filesystem path; used as the
     *                      cache key; never null
     * @param fileKey       the provider file ID returned by {@link #uploadFile};
     *                      never null
     */
    protected abstract void cacheFileKey( String localFilePath, String fileKey );
    
    
    /* *
     * Extracts the filename component from a file key or URI.
     */
//    private String extractFilename( String fileKey )
//    {
//        if ( fileKey == null ) return "";
//        int slash = fileKey.lastIndexOf( '/' );
//        int backslash = fileKey.lastIndexOf( '\\' );
//        int idx = Math.max( slash, backslash );
//        return idx >= 0 ? fileKey.substring( idx + 1 ) : fileKey;
//    }

    /**
     * Parses {@code argumentsJson} and appends individual
     * {@code <argument name="...">value</argument>} elements.
     * Falls back to a single {@code <argument>} element if parsing fails.
     */
    @SuppressWarnings( "unchecked" )
    private void appendToolArguments( StringBuilder xml, String argumentsJson )
    {
        if ( argumentsJson == null || argumentsJson.isBlank() )
            return;
        try
        {
            java.util.Map<String, Object> args =
                    MAPPER.readValue( argumentsJson, java.util.Map.class );
            // unwrap {"args":{...}} wrapper if present
            Object inner = args.get( "args" );
            if ( inner instanceof java.util.Map )
                args = (java.util.Map<String, Object>) inner;
            for ( java.util.Map.Entry<String, Object> entry : args.entrySet() )
            {
                xml.append( "        <argument name=\"" )
                        .append( entry.getKey() )
                        .append( "\">" )
                        .append( entry.getValue() )
                        .append( "</argument>\n" );
            }
        }
        catch ( Exception e )
        {
            xml.append( "        <argument>" ).append( argumentsJson )
                    .append( "</argument>\n" );
        }
    }

    /**
     * Builds the provider HTTP request from a serialized request body.
     * Subclasses override this to add provider-specific headers.
     *
     * @param requestBody the serialized JSON request body
     * @param modelId     the model being invoked
     * @param apiKey      the provider API key
     * @return a fully configured {@link HttpRequest}
     */
    protected HttpRequest buildHttpRequest( String requestBody,
            String modelId,
            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( java.net.URI.create( getEndpointUrl( modelId, apiKey ) ) )
                .header( "Content-Type", "application/json" )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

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