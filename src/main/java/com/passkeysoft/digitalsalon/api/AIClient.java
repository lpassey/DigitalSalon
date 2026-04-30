package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.ProviderFile;
import java.util.List;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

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
    // Protected helpers
    // -------------------------------------------------------------------------
    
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