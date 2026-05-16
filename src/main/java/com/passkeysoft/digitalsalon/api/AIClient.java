package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.dto.*;

import java.util.ArrayList;
import java.util.List;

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
 *   <li>{@link #buildRequestBody(AIRequest, GenerationConfig, String, String)}
 *       — translates the canonical AIRequest and GenerationConfig into the
 *       provider's JSON wire format.</li>
 *   <li>{@link #parseResponse(String, String)} — parses the provider's raw
 *       JSON response body into a canonical {@link AIResponse}.</li>
 *   <li>{@link #uploadFile(Path, String)} — uploads a file to the provider's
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
    
    private static ObjectMapper buildMapper()
    {
        return new ObjectMapper()
                .configure( SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .setSerializationInclusion( JsonInclude.Include.NON_NULL );
    }
    
    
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
    
    
    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------
    
    /**
     * Constructs an AIClient with a shared long-lived HttpClient.
     */
    protected AIClient()
    {
        this.httpClient = HttpClient.newBuilder()
                .version( HttpClient.Version.HTTP_2 )
                .connectTimeout( Duration.ofSeconds( 30 ) )
                .build();
    }
    
    /**
     * Test constructor that accepts a pre-built HttpClient, allowing
     * mock injection without reflection.
     *
     * @param mockClient the HttpClient to use in place of a real one
     */
    protected AIClient( HttpClient mockClient )
    {
        this.httpClient = mockClient;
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
     * @param apiKey           the provider API key
     * @return the provider-specific JSON request body string
     */
    protected abstract String buildRequestBody( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            String           apiKey );
    
    /**
     * Parses the provider's raw JSON response body into a canonical
     * {@link AIResponse}.
     *
     * @param rawResponseBody the raw JSON string from the provider
     * @param modelId         the model that produced this response
     * @return a canonical AIResponse; never null
     */
    protected abstract AIResponse parseResponse( String rawResponseBody,
            String modelId );
    
    /**
     * Uploads a file to the provider's file storage and returns the full
     * provider file URI. Called by MCP when a FileReferencePart's local path
     * has no entry in the provider's file ID cache.
     *
     * @param localFilePath the absolute path of the file to upload
     * @param apiKey        the provider API key
     * @return the provider file URI string
     */
    public abstract String uploadFile( Path localFilePath, String apiKey );
    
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
     * @throws RuntimeException if the request fails
     */
    public abstract List<ProviderFile> getFileList( String apiKey );
    
    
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
     * @param modelId          the model to invoke
     * @param apiKey           the provider API key
     * @return a canonical AIResponse; never null
     */
    public AIResponse send( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            String           apiKey )
    {
        try
        {
            String requestBody = buildRequestBody( aiRequest, generationConfig,
                    modelId, apiKey );
            
            HttpRequest httpRequest = buildHttpRequest(
                    requestBody, modelId, apiKey );
            
            HttpResponse<String> httpResponse = httpClient.send(
                    httpRequest, HttpResponse.BodyHandlers.ofString() );
            
            if ( httpResponse.statusCode() == 200 )
            {
                return parseResponse( httpResponse.body(), modelId );
            }
            else
            {
                return AIResponse.forFailure(
                        modelId,
                        "HTTP_ERROR_" + httpResponse.statusCode(),
                        httpResponse.body() );
            }
        }
        catch ( InterruptedException interruptedException )
        {
            Thread.currentThread().interrupt();
            return AIResponse.forFailure(
                    modelId,
                    "NETWORK_ERROR",
                    "Request interrupted: "
                            + interruptedException.getMessage() );
        }
        catch ( Exception exception )
        {
            return AIResponse.forFailure(
                    modelId,
                    "NETWORK_ERROR",
                    exception.getMessage() );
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
     * fully-qualified class name of an {@link AIClient} subclass, e.g.
     * {@code "com.passkeysoft.digitalsalon.api.ClaudeClient"}. The class is
     * loaded at runtime so that new provider implementations can be added to
     * the classpath without recompiling this class.</p>
     *
     * <p>Instantiation tries the single-{@code String} endpoint constructor
     * first. All concrete {@link AIClient} subclasses must provide this
     * constructor — the endpoint URL from the {@code models} table is passed
     * as its argument, allowing the MCP to override provider defaults for
     * proxies, OpenRouter, or local model endpoints without code changes.
     * If the single-String constructor is absent, the no-arg constructor is
     * tried as a fallback with a logged warning.</p>
     *
     * <p>The typical MCP call sequence is:</p>
     * <pre>
     *   InvocationContext ctx =
     *       participantManager.getInvocationForModel( participantId, modelId );
     *   AIClient client =
     *       AIClient.forModel( modelId, ctx.clientClass, ctx.endpoint );
     *   AIResponse response =
     *       client.send( aiRequest, generationConfig, modelId, ctx.apiKey );
     * </pre>
     *
     * <p>Returns {@code null} on any instantiation failure — class not found,
     * no usable constructor, security manager rejection — with the cause
     * logged to {@code System.err}. The MCP must treat a null return as a
     * configuration error and produce a Scar for the affected invocation.</p>
     *
     * <p>The singleton map is never cleared during normal operation. Clients
     * are long-lived for the lifetime of the process. If a model's
     * {@code clientClass} or {@code endpoint} is changed in the database,
     * the process must be restarted for the change to take effect.</p>
     *
     * @param modelId     the model identifier, e.g. {@code "claude-sonnet-4-6"};
     *                    used as the singleton map key
     * @param clientClass the fully-qualified AIClient subclass name from the
     *                    {@code models} table
     * @param endpoint    the provider endpoint URL from the {@code models}
     *                    table; passed to the single-String constructor
     * @return the singleton AIClient for this modelId, or null on failure
     */
    public static AIClient forModel( String modelId,
            String clientClass,
            String endpoint )
    {
        return clientMap.computeIfAbsent( modelId, id ->
        {
            try
            {
                Class<?> clazz = Class.forName( clientClass );
                
                // All production AIClient subclasses accept a single String
                // endpoint URL. This is the standard instantiation path —
                // the endpoint from the models table overrides any hardcoded
                // default, enabling proxy and routing configurations.
                try
                {
                    java.lang.reflect.Constructor<?> ctor =
                            clazz.getDeclaredConstructor( String.class );
                    ctor.setAccessible( true );
                    return (AIClient) ctor.newInstance( endpoint );
                }
                catch ( NoSuchMethodException noSingleStringConstructor )
                {
                    // Fallback: no-arg constructor. The endpoint argument is
                    // silently ignored — log a warning so misconfiguration is
                    // visible in the server log.
                    System.err.println(
                            "WARNING: AIClient.forModel(): " + clientClass
                                    + " has no single-String constructor. "
                                    + "Falling back to no-arg constructor. "
                                    + "Endpoint ignored: " + endpoint );
                    java.lang.reflect.Constructor<?> ctor =
                            clazz.getDeclaredConstructor();
                    ctor.setAccessible( true );
                    return (AIClient) ctor.newInstance();
                }
            }
            catch ( Exception exception )
            {
                System.err.println(
                        "ERROR: AIClient.forModel(): failed to instantiate "
                                + clientClass + " for model " + modelId
                                + ": " + exception.getMessage() );
                // Null signals configuration failure to the MCP caller.
                // ConcurrentHashMap.computeIfAbsent() does not permit null
                // return values — throw instead so no poisoned entry is stored.
                // The MCP catches this and produces a Scar.
                throw new RuntimeException(
                        "AIClient instantiation failed for model "
                                + modelId + " (class: " + clientClass + "): "
                                + exception.getMessage(), exception );
            }
        } );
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
            for ( Part part : otherParts )
            {
                appendMessageElement( xml, part );
            }
            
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
                
                appendFileTextMessage( xml, fileRefs, text, attribution );
            }
            else if ( textPart != null )
            {
                // Plain text message — no file references in this Exchange.
                appendMessageElement( xml, textPart );
            }
        }
        
        xml.append( "</conversation>" );
        return xml.toString();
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
    private void appendFileTextMessage( StringBuilder         xml,
            List<FileReferencePart> fileRefs,
            String                text,
            Part                  attribution )
    {
        xml.append( "    <message" )
                .append( " contribution=\"" ).append( attribution.contributionId ).append( "\"" )
                .append( " type=\"TEXT\"" )
                .append( " participant=\"" ).append( attribution.participantId ).append( "\"" )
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
    {
        String type = messageType( part );
        xml.append( "    <message" )
                .append( " contribution=\"" ).append( part.contributionId ).append( "\"" )
                .append( " type=\"" ).append( type ).append( "\"" )
                .append( " participant=\"" ).append( part.participantId ).append( "\"" )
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
            xml.append( "        <file-ref>" ).append( fp.fileKey ).append( "</file-ref>\n" );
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
        appendMessageElement( sb, part );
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
     * <p>For each {@link FileReferencePart} with a non-null {@code fileKey},
     * the subclass cache is consulted first via {@link #getCachedFileKey}.
     * If a cached ID exists it is used directly. Otherwise the file is
     * uploaded via {@link #uploadFile} and the returned ID is stored in
     * the cache via {@link #cacheFileKey} before hydrating the part.</p>
     *
     * <p>If {@link #uploadFile} returns null — indicating a failed upload or
     * a provider with no file storage API — {@code fileKey} is left as the
     * local filesystem path. {@code buildRequestBody()} will emit an error
     * text block for any un-hydrated reference rather than reading the file
     * from disk.</p>
     *
     * <p>A null {@code fileKey} means no file was attached to this part.
     * Such parts are skipped silently — null is a valid and expected value
     * for contributions that reference no file.</p>
     *
     * <p>The canonical precondition for this method is that all
     * {@code fileKey} values are local filesystem paths on entry. A
     * {@code fileKey} is never already hydrated when this method is called —
     * hydration is a one-way transition from local path to provider ID that
     * occurs exactly once per file per provider.</p>
     *
     * <p>The typical MCP call sequence is:</p>
     * <pre>
     *   client.hydrateFileReferences( aiRequest, ctx.apiKey );
     *   AIResponse response = client.send( aiRequest, config, modelId,
     *                                      ctx.apiKey );
     * </pre>
     *
     * @param aiRequest the AIRequest to hydrate; mutated in place
     * @param apiKey    the provider API key used for file uploads
     */
    public void hydrateFileReferences( AIRequest aiRequest, String apiKey )
    {
        for ( Exchange exchange : aiRequest.exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart fileRef
                        && null != fileRef.fileKey )
                {
                    // Normalize to forward slashes for cross-platform cache key consistency.
                    String normalizedPath = fileRef.fileKey.replace( '\\', '/' );
                    
                    String cached = getCachedFileKey( normalizedPath );
                    if ( null != cached )
                    {
                        fileRef.fileKey = cached;
                    }
                    else
                    {
                        String providerFileRef = uploadFile(
                                Path.of( fileRef.fileKey ), apiKey );
                        if ( null != providerFileRef )
                        {
                            cacheFileKey( normalizedPath, providerFileRef );
                            fileRef.fileKey = providerFileRef;
                        }
                        // null return from uploadFile() means upload failed —
                        // fileKey remains the local path. buildDocumentBlock()
                        // will emit an error text block for un-hydrated refs.
                    }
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
     *                      cache key; ne
     *                      ver null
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