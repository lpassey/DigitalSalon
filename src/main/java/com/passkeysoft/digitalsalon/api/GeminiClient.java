package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

/**
 * AIClient implementation for the Google Gemini generateContent API.
 * TODO: refine file upload capabilities for large (> 15mb) files
 *
 * <p>GeminiClient is the most complex of the three provider clients because
 * Gemini is the most demanding and least fault-tolerant provider.</p>
 *
 * <h2>Model version branching</h2>
 * <p>Gemini 2.5 and Gemini 3.x have meaningful API differences, gated by
 * {@link #isGemini3(String)}:</p>
 * <ul>
 *   <li><strong>Function call ID:</strong> Gemini 3 always returns a unique
 *       {@code id} on function calls (model output) and expects it round-tripped
 *       as {@code id} in the function response (client response). Gemini
 *       2.5 uses name-only matching.</li>
 *   <li><strong>Thinking config:</strong> Gemini 2.5 uses {@code thinking_budget}
 *       (integer token count). Gemini 3 uses {@code thinking_level} (string
 *       enum). Mutually exclusive — using the wrong one causes a 400 error.</li>
 *   <li><strong>thought_signature:</strong> Required for Gemini 3 multi-turn
 *       conversations when tools are in use. Set on the first text Part of the
 *       last model turn — not as a standalone Part.</li>
 * </ul>
 *
 * <h2>File reference handling</h2>
 * <p>By the time {@link #buildRequestBody} is called, all
 * {@link FileReferencePart} instances have been hydrated by MCP —
 * {@code fileKey} contains the full Gemini file URI as returned by
 * {@link #uploadFile}.</p>
 *
 * <h2>Tool architecture</h2>
 * <p>The {@code tools} array is the registry for the entire request — it must
 * declare every tool referenced anywhere in the conversation history. The
 * {@code tool_config} is the execution policy for the current turn only,
 * derived from {@link GenerationConfig#toolChoice}.</p>
 *
 * <h2>Web search grounding</h2>
 * <p>When {@link GenerationConfig#useWebSearch} is true, a
 * {@code {"google_search": {}}} entry is appended to the tools array as a
 * standalone object alongside any function declarations. This is NOT a
 * {@code function_declaration} entry. The {@code allowed_function_names}
 * whitelist in {@code tool_config} must never include {@code "google_search"} —
 * Gemini rejects built-in tool names in that list.</p>
 *
 * <h2>tool_config / allowed_function_names pattern</h2>
 * <p>Historic tool declarations always appear in the tools registry (required
 * for conversation history validation). {@code allowed_function_names} contains
 * only currently-active custom tools from {@link GenerationConfig#tools}.
 * Mode is AUTO when current tools exist, NONE when the active list is empty.
 * This prevents Gemini from calling historic tools on the current turn while
 * still satisfying the API validator.</p>
 *
 * <h2>Gemini wire-format constraints</h2>
 * <ul>
 *   <li>Strict role alternation — contents must strictly alternate user/model</li>
 *   <li>First and last turn must be user</li>
 *   <li>Tool call pairs must remain as separate sequential Content objects</li>
 * </ul>
 *
 * <h2>Role projection</h2>
 * <ul>
 *   <li>{@link AiResponsePart} whose {@code modelId} matches target → model</li>
 *   <li>{@link ToolCallPart} whose {@code modelId} matches target → model</li>
 *   <li>Everything else → user (collapsed into XML via collapseAndBridge())</li>
 * </ul>
 */
public class GeminiClient extends AIClient
{
//    enum ROLE { user, model }

    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

    private static final String GEMINI_GENERATE_SUFFIX = ":generateContent";

    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 8192;

    private static int nvl( Integer value )
    {
        return value != null ? value : 0;
    }


    // =========================================================================
    // Wire-format model classes — Gemini generateContent request and response
    //
    // Package-private for test access. All multi-word JSON field names use
    // snake_case via @JsonProperty. Null fields are excluded from serialization
    // via @JsonInclude(NON_NULL) at the class level.
    // =========================================================================

    @JsonInclude( JsonInclude.Include.NON_NULL )
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class GeminiGenerateContentRequest
    {
        GeminiGenerateContentRequest() {}
        public List<GeminiContent>              contents;

        @JsonProperty( "generation_config" )
        public GeminiGenerationConfig           generationConfig;

        public List<GeminiFunctionDeclarations> tools;

        @JsonProperty( "tool_config" )
        public GeminiToolConfig                 toolConfig;

        @JsonProperty( "system_instruction" )
        public GeminiContent                    systemInstruction;

        @JsonProperty( "safety_settings" )
        public List<GeminiSafetySetting>        safetySettings;

        GeminiGenerateContentRequest( List<GeminiContent>              contents,
                GeminiGenerationConfig           generationConfig,
                List<GeminiFunctionDeclarations> tools,
                GeminiToolConfig                 toolConfig,
                GeminiContent                    systemInstruction )
        {
            this.contents          = contents;
            this.generationConfig  = generationConfig;
            this.systemInstruction = systemInstruction;
            this.tools             = tools;
            this.toolConfig        = toolConfig;

            this.safetySettings = List.of(
                    new GeminiSafetySetting(
                            "HARM_CATEGORY_HARASSMENT",        "BLOCK_NONE" ),
                    new GeminiSafetySetting(
                            "HARM_CATEGORY_HATE_SPEECH",       "BLOCK_NONE" ),
                    new GeminiSafetySetting(
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_NONE" ),
                    new GeminiSafetySetting(
                            "HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_NONE" )
            );
        }
    }

    static class GeminiRoleSerializer extends JsonSerializer<ROLE>
    {
        @Override
        public void serialize( ROLE role, JsonGenerator gen, SerializerProvider provider )
                throws IOException
        {
            gen.writeString( ROLE.assistant == role ? "model" : "user" );
        }
    }

    static class GeminiRoleDeserializer extends JsonDeserializer<ROLE>
    {
        @Override
        public ROLE deserialize( JsonParser parser, DeserializationContext context )
                throws IOException
        {
            return "model".equals( parser.getText() ) ? ROLE.assistant : ROLE.user;
        }
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiContent
    {
        @JsonSerialize( using = GeminiRoleSerializer.class )
        @JsonDeserialize( using = GeminiRoleDeserializer.class )
        public ROLE             role;
        public List<GeminiPart> parts;

        GeminiContent( ROLE role, List<GeminiPart> parts )
        {
            this.role  = role;
            this.parts = parts;
        }

        GeminiContent() {}
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiPart
    {
        public String text;

        @JsonAlias( "file_data" )
        public GeminiFileData fileData;

        @JsonAlias( "inline_data" )
        public GeminiInlineData inlineData;

        @JsonAlias( "function_call" )
        public GeminiFunctionCall functionCall;

        @JsonAlias( "function_response" )
        public GeminiFunctionResponse functionResponse;

        /**
         * Gemini 3 thought_signature. May appear on a text Part alongside
         * the text field, or as a standalone Part. Never set for Gemini 2.5.
         */
        @JsonAlias( "thoughtSignature" )
        public String thought_signature;

        /** True if this Part is a thinking/reasoning block. */
        public Boolean thought;

        GeminiPart() {}
        GeminiPart( String text ) { this.text = text; }
        boolean isThought() { return Boolean.TRUE.equals( thought ); }
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFileData
    {
        GeminiFileData() {}
        @JsonProperty( "mime_type" ) public String mimeType;
        @JsonProperty( "file_uri" )  public String fileUri;

        GeminiFileData( String mimeType, String fileUri )
        {
            this.mimeType = mimeType;
            this.fileUri  = fileUri;
        }
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiInlineData
    {
        GeminiInlineData() {}   // bad practice, included only for Jackson

        @JsonProperty( "mime_type" ) public String mimeType;
        @JsonProperty( "data" )      public String data;     // base64-encoded bytes

        GeminiInlineData( String mimeType, String data )
        {
            this.mimeType = mimeType;
            this.data     = data;
        }
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFunctionCall
    {
        /** Gemini 3 only — null for 2.5, omitted by Jackson. */
        public String       id;
        public String       name;
        public JsonNode     args;

        GeminiFunctionCall( String id, String name, String args )
        {
            this.id = id;
            this.name = name;
            try
            {
                this.args = MAPPER.readTree( args );
            }
            catch (JsonProcessingException ignore)
            {
            }

        }

        GeminiFunctionCall () {}
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFunctionResponse
    {
        /** Gemini 3 only — null for 2.5, omitted by Jackson. */
        @JsonProperty( "id" )
        public String              callId;
        public String              name;
        public Object response;

        GeminiFunctionResponse( String name, String response, String id )
        {
            this.name = name;
            this.callId = id;
            try
            {
                this.response = MAPPER.readTree( response );
            }
            catch (JsonProcessingException e)
            {
                this.response = response;
            }
        }

        // for use by Jackson
        GeminiFunctionResponse() {}
    }

    /**
     * One entry in the Gemini {@code tools} array. An entry may carry either
     * {@code functionDeclarations} (for custom tools) or {@code googleSearch}
     * (for the Google Search grounding built-in) — never both in the same
     * entry. {@code @JsonInclude(NON_NULL)} ensures the absent field is
     * omitted from the serialized JSON.
     *
     * <p>CRITICAL: {@code googleSearch} entries must never appear in
     * {@code allowed_function_names} — Gemini rejects built-in names in
     * that whitelist. {@link #buildToolConfig} handles this exclusion.</p>
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFunctionDeclarations
    {
        @JsonProperty( "function_declarations" )
        public List<GeminiFunctionDeclaration> functionDeclarations;

        /**
         * Google Search grounding tool. When non-null, serializes as
         * {@code "google_search": {}} in the tools array. Mutually exclusive
         * with {@code functionDeclarations} in the same entry — a Google
         * Search entry is always a standalone object in the tools array.
         */
        @JsonProperty( "google_search" )
        public Map<String, Object> googleSearch;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFunctionDeclaration
    {
        public String  name;
        public String  description;
        public Object  parameters;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiToolConfig
    {
        @JsonProperty( "function_calling_config" )
        public GeminiFunctionCallingConfig functionCallingConfig;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiFunctionCallingConfig
    {
        public String       mode;

        @JsonProperty( "allowed_function_names" )
        public List<String> allowedFunctionNames;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiGenerationConfig
    {
        public Double       temperature;

        @JsonProperty( "top_p" )
        public Double       topP;

        @JsonProperty( "top_k" )
        public Integer      topK;

        @JsonProperty( "max_output_tokens" )
        public int          maxOutputTokens;

        @JsonProperty( "stop_sequences" )
        public List<String> stopSequences;

        public Integer      seed;

        @JsonProperty( "thinking_config" )
        public GeminiThinkingConfig thinkingConfig;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiThinkingConfig
    {
        // Only one field is populated per request based on model version.
        // Gemini 2.5: thinking_budget (integer).
        // Gemini 3.x: thinking_level (string).
        // Using the wrong one causes a 400 error.
        @JsonProperty( "thinking_budget" ) public Integer thinkingBudget;
        @JsonProperty( "thinking_level" )  public String  thinkingLevel;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiSafetySetting
    {
        GeminiSafetySetting() {}
        public String category;
        public String threshold;

        GeminiSafetySetting( String category, String threshold )
        {
            this.category  = category;
            this.threshold = threshold;
        }
    }

    // -------------------------------------------------------------------------
    // Response model classes
    // -------------------------------------------------------------------------

    /**
     * The {@code error} object within a {@link GeminiErrorResponse}.
     * {@code status} is the uppercase gRPC status enum (e.g. "UNAVAILABLE",
     * "RESOURCE_EXHAUSTED") — present on most responses but omitted by some
     * older HTTP load-balancer error templates.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class GeminiError
    {
        GeminiError() {}

        public Integer code;
        public String  message;
        public String  status;

//        public List<GeminiErrorDetail> details;
//        public List<GeminiLegacyError> errors;
    }

    /**
     * Top-level Gemini/Google API error response body. Returned for non-200
     * HTTP responses — follows the {@code google.rpc.Status} JSON mapping.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class GeminiErrorResponse
    {
        GeminiErrorResponse() {}

        public GeminiError error;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiGenerateContentResponse
    {
        GeminiGenerateContentResponse() {}

        @JsonAlias( "usage_metadata" )
        public GeminiUsageMetadata   usageMetadata;

        public List<GeminiCandidate> candidates;

        @JsonAlias( "prompt_feedback" )
        public GeminiPromptFeedback  promptFeedback;

        @JsonAlias( "model_version" )
        public String modelVersion; // This will return "gemini-2.5-flash-002" etc.

        @JsonAlias( "response_id")
        public String responseId;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiCandidate
    {
        GeminiCandidate() {}
        public GeminiContent                          content;

        @JsonProperty( "finishReason" )
        @JsonAlias( "finish_reason" )
        public String                                 finishReason;

        @JsonProperty( "groundingMetadata" )
        @JsonAlias( "grounding_metadata" )
        public com.fasterxml.jackson.databind.JsonNode groundingMetadata;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiUsageMetadata
    {
        GeminiUsageMetadata() {}
        @JsonAlias( "prompt_token_count" )
        public Integer promptTokenCount;

        @JsonAlias( "candidates_token_count" )
        public Integer candidatesTokenCount;

        @JsonAlias( "cached_content_token_count" )
        public Integer cachedContentTokenCount;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class GeminiPromptFeedback
    {
        GeminiPromptFeedback() {}
        @JsonProperty( "block_reason" )
        public String blockReason;
    }

    // -------------------------------------------------------------------------
    // Constructors
    // -------------------------------------------------------------------------

    /** Production constructor. */
    public GeminiClient(  HttpClient httpClient, Path programDataDirectory, String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );
    }


    /**
     * Returns the Gemini generateContent endpoint URL. Gemini uses an API
     * key as a URL query parameter rather than a request header.
     */
    @Override
    protected String getEndpointUrl( String modelId, String apiKey )
    {

        return endpoint + modelId + GEMINI_GENERATE_SUFFIX
                + "?key=" + apiKey;
    }


    /**
     * Uploads a file to the Gemini Files API using the resumable upload
     * protocol and returns the full file URI.
     *
     * <p>The resumable protocol is used for all files — it is more reliable
     * than simple multipart upload for PDFs and larger files, and works
     * equally well for small ones.</p>
     *
     * <p>Two HTTP calls are made:</p>
     * <ol>
     *   <li><strong>Start session:</strong> POST to the upload endpoint with
     *       file metadata (display name and MIME type). The response header
     *       {@code X-Goog-Upload-URL} contains the session URI for step 2.</li>
     *   <li><strong>Upload bytes:</strong> POST raw file bytes to the session
     *       URI. The response body contains the file metadata JSON including
     *       the {@code uri} field to use in subsequent generateContent
     *       requests.</li>
     * </ol>
     *
     * <p>The MIME type is determined by magic number detection (via
     * {@link MimeTypeDetector}) with extension-based fallback. The display
     * name is the filename component of the path.</p>
     *
     * <p>Files uploaded via the Gemini Files API expire after 48 hours.
     * MCP is responsible for tracking expiry and re-uploading as needed.</p>
     *
     * @param fileContent the raw file bytes to upload
     * @param fileName  the base file name of the file to upload
     * @param apiKey        the Gemini API key
     * @return the full Gemini file URI (e.g.
     *         {@code "https://generativelanguage.googleapis.com/v1beta/files/abc123"})
     * @throws ProviderFileException if the upload fails at either step
     */
    @Override
    public String uploadFile( byte[] fileContent, String fileName, String apiKey )
            throws ProviderFileException
    {
        String mimeType = MimeTypeDetector.getMimeType( fileContent, fileName );

        // ---------------------------------------------------------------
        // Step 1: Start the resumable upload session.
        // POST file metadata to the upload endpoint. The response header
        // X-Goog-Upload-URL contains the session URI for step 2.
        // ---------------------------------------------------------------
        String metadataJson = toJson( java.util.Map.of(
                "file", java.util.Map.of(
                        "display_name", fileName,
                        "mime_type", mimeType ) ) );

        HttpRequest startRequest = HttpRequest.newBuilder()
                .uri( URI.create( filesEndpoint + "?key=" + apiKey ) )
                .header( "Content-Type", "application/json" )
                .header( "X-Goog-Upload-Protocol", "resumable" )
                .header( "X-Goog-Upload-Command", "start" )
                .header( "X-Goog-Upload-Header-Content-Type", mimeType )
                .timeout( Duration.ofSeconds( 30 ) )
                .POST( HttpRequest.BodyPublishers.ofString( metadataJson ) )
                .build();

        HttpResponse<String> startResponse;
        try
        {
            startResponse = httpClient.send( startRequest,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch (Exception e)
        {
            throw new ProviderFileException(
                    "uploadFile: failed to start resumable session for "
                            + fileName + ": " + e.getMessage(), e );
        }

        String startBody = startResponse.body();
        if (startResponse.statusCode() != 200)
        {
            throw new ProviderFileException(
                    "uploadFile: start session returned HTTP "
                            + startResponse.statusCode()
                    + " for " + fileName + ": " + startBody );
        }

        String sessionUri = startResponse.headers()
                .firstValue( "X-Goog-Upload-URL" )
                .orElseThrow( () -> new ProviderFileException(
                        "uploadFile: start session response missing "
                                + "X-Goog-Upload-URL header for " + fileName ) );

        // ---------------------------------------------------------------
        // Step 2: Upload the file bytes to the session URI.
        // POST raw bytes with upload offset and finalize command.
        // Response body contains the file metadata JSON with the uri field.
        // ---------------------------------------------------------------
        HttpRequest uploadRequest = HttpRequest.newBuilder()
                .uri( URI.create( sessionUri ) )
                .header( "Content-Type", "application/octet-stream" )
                .header( "X-Goog-Upload-Offset", "0" )
                .header( "X-Goog-Upload-Command", "upload, finalize" )
                .timeout( Duration.ofSeconds( 300 ) )
                .POST( HttpRequest.BodyPublishers.ofByteArray( fileContent ) )
                .build();

        HttpResponse<String> uploadResponse;
        try
        {
            uploadResponse = httpClient.send( uploadRequest,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch (Exception e)
        {
            throw new ProviderFileException(
                    "uploadFile: failed to upload bytes for "
                            + fileName + ": " + e.getMessage(), e );
        }

        String uploadBody = uploadResponse.body();
        if (uploadResponse.statusCode() != 200)
        {
            throw new ProviderFileException(
                    "uploadFile: upload bytes returned HTTP "
                            + uploadResponse.statusCode()
                    + " for " + fileName + ": " + uploadBody );
        }

        // Parse the file URI from the response body.
        // Response JSON: { "file": { "uri": "https://...", ... } }
        try
        {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> responseMap =
                    MAPPER.readValue( uploadBody, java.util.Map.class );
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> fileMap =
                    (java.util.Map<String, Object>) responseMap.get( "file" );
            if (fileMap != null)
            {
                Object uri = fileMap.get( "uri" );
                if (uri instanceof String fileUri)
                    return fileUri;
                }
            throw new ProviderFileException(
                    "uploadFile: response missing file.uri for "
                    + fileName + ": " + uploadBody );
        }
        catch ( JsonProcessingException e)
        {
            throw new ProviderFileException(
                    "uploadFile: failed to parse upload response for "
                            + fileName + ": " + e.getMessage(), e );
        }
    }

    /**
     * Builds the Gemini generateContent JSON request body.
     *
     * <p>Precondition: all {@link FileReferencePart} instances have been
     * hydrated by MCP — {@code fileKey} is a full Gemini file URI.</p>
     *
     * <p>Exchange iteration strategy: Exchanges attributable to this model
     * (via {@link AiResponsePart} or {@link ToolCallPart} with matching
     * {@code modelId}) are translated directly to model-role
     * {@link GeminiContent} objects. All other Exchanges accumulate in a
     * cache. When a model-role Exchange is encountered, the cache is flushed
     * via {@link #collapseAndBridge(List)} — producing a single user-role
     * turn containing XML narrative history — before the model turn is
     * added. File references and tool results found in cached Exchanges are
     * also accumulated in a {@code GeminiPart} list and prepended to the
     * flushed user turn so Gemini can actually read the referenced content.</p>
     *
     * @param aiRequest        the canonical, fully hydrated request
     * @param generationConfig the generation parameters for this turn
     * @param modelId          the Gemini model to invoke
     * @param apiKey      API key is in the URL. only used for FileStore access
     * @return the JSON request body string
     */
    @Override
    protected String buildRequestBody( AIRequest        aiRequest,
                                       GenerationConfig generationConfig,
                                       String           modelId,
                                       int              modelParticipantId,
            String           apiKey,
            IFileStore fileStore  )
    {
        boolean gemini3 = isGemini3( modelId );

        // Step 1: Walk exchanges, routing model-role turns directly and
        // accumulating user-role turns in a cache for XML collapse.
        // File references and tool results from cached exchanges are
        // accumulated separately so Gemini can read the actual content.
        List<Exchange> exchangeCache = new ArrayList<>();
        List<GeminiContent> contents = new ArrayList<>();
        List<GeminiPart> geminiPartsCache = new ArrayList<>();
        ToolCallPart toolCall = null;
        ToolResultPart toolResult = null;
        boolean hasRedacted = false;
//        List<FileReferencePart> fileRefCache = new ArrayList<>();

        // Turn 0: pre-scan the last exchange for a FileReferencePart and inject
        // file content as the very first message, before all conversation history.
        // This maximises attention-span visibility (selective amnesia pattern).
        Exchange ultimateExchange = aiRequest.exchanges.getLast();
        for (Part part : ultimateExchange.parts)
        {
            if (part instanceof FileReferencePart fileRef)
            {
                byte[] fileBytes =
                        fileStore.readBytes( fileRef.localFilePath );
                // don't do anything until we get the file contents
                if (null != fileBytes)
                {
                    List<GeminiPart> turn0Parts = new ArrayList<>();
//                    String mimeType = MimeTypeDetector.getMimeType(
//                            fileBytes,
//                            Path.of( fileRef.localFilePath ).getFileName().toString() );
                    GeminiPart dataPart = new GeminiPart();
                    dataPart.inlineData = new GeminiInlineData( fileRef.mimeType,
                            Base64.getEncoder().encodeToString( fileBytes ) );
                    turn0Parts.add( dataPart );

                    contents.add( new GeminiContent( ROLE.user, turn0Parts ) );
                    String labelText = "ATTACHMENT_METADATA: The preceding binary data is the file '"
                            + fileRef.localFilePath + "'.";
                    turn0Parts.add( new GeminiPart( labelText ) );

                    contents.add( new GeminiContent( ROLE.assistant,
                            new ArrayList<>( List.of( new GeminiPart( "[SYSTEM_EVENT: File '"
                                    + fileRef.localFilePath + "' successfully cached to working memory.]" ) ) ) ) );
                }
                break; // one file per turn 0
            }
        }

        // Step 1: Walk exchanges, routing model-role turns directly and
        // accumulating user-role turns in a cache for collapse.
        // File references and tool results from cached exchanges are
        // accumulated separately so Gemini can read the actual content.
        // Get a list of all allowed tool calls. Anything not in this list becomes text
        List<String> toolNames = new ArrayList<>();
        for (ToolDefinition tool : generationConfig.tools)
        {
            if (tool != null && tool.toolName != null && ! tool.toolName.isBlank())
            {
                toolNames.add( tool.getToolRef() );
            }
        }
        for (Exchange exchange : aiRequest.exchanges.subList( 0, aiRequest.exchanges.size() - 1 ))
        {
            ROLE role = projectRole( exchange, modelParticipantId );
            if (role == ROLE.assistant)
            {
                // Flush the accumulated user-role cache before this model turn.
                flushCache( exchangeCache, geminiPartsCache, contents );
                for (Part part : exchange.parts)
                {
                    if (part instanceof ToolCallPart tc)
                    {
                        toolCall = tc;
                    }
                }
//                GeminiPart redacted = null;
                // This assistant message is either a tool call or an
                // assistant message after a tool result.
                if (null != toolCall && null != toolResult)
                {
//                    if (null != toolResult && null != toolResult.contentParts && !toolResult.contentParts.isEmpty())
//                    {
//                        // A result of a gemini text output call immediately following
//                        // a tool call response pair. Add a text part to the list of parts.
//                        redacted = new GeminiPart( formatAsMessage( part )
//                                "This text is a result of a function call that has been redacted." );
//                        hasRedacted = true;
//
                        toolCall = null;
//                        toolResult = null;
//                    }
               }
                if (null == toolCall) // not a tool call part.
                {
                     // Is there an unrecorded tool result? If so, add it to this list as grounding data
                    AiResponsePart extra = null;
                    if (null != toolResult)
                    {
                        String grounding = toolResult.resultJson;
                        try
                        {
                            JsonNode trNode = MAPPER.readTree( grounding );
                            grounding = trNode.path( "content" ).path( 0 ).path( "text" ).asText();
                        }
                        catch (JsonMappingException ignore)
                        { }
                        catch (JsonProcessingException e)
                        {
                            throw new RuntimeException( e );
                        }
                        Part refPart = exchange.parts.getFirst();
                            extra = new AiResponsePart( refPart.participantId,
                                    refPart.participantName, refPart.timestamp,
                                    refPart.contributionId, grounding,
                                    refPart.participantId, null, null, null );
                            extra.setGrounding();
                    }
                    List<GeminiPart> parts = buildGeminiParts( exchange, extra );
                    toolResult = null;
                    if (!parts.isEmpty())
                        contents.add(
                                new GeminiContent( ROLE.assistant, new ArrayList<>( parts ) ) );
                }
            }
            else
            {
                boolean addToExchangeCache = true;

                for (Part part : exchange.parts)
                {
                    if (part instanceof ToolResultPart tr)
                    {
                        if (toolCall != null && toolCall.toolName.equals( tr.toolName ))
                        {
                            toolResult = tr;
                            addToExchangeCache = false;
                        }
                        else    // a tool call by a different LLM.
                        // Tool results from other models must appear as native
                        // function_response parts so Gemini's tool call
                        // validation is satisfied.
                        {
                            toolResult = null;  // Non paired call/responses. forget it happened.
                            toolCall = null;
                            GeminiPart gp = new GeminiPart();

                            StringBuilder sb = new StringBuilder( "[Tool Response for " )
                                    .append( tr.toolName )
                                    .append( tr.resultJson )
                                    .append( "]" );
                            gp.text = sb.toString();
                            hasRedacted = true;
//                            geminiPartsCache.add( gp );
                        }
                    }
                }
                // Accumulate in the exchange cache for XML collapse.
                if (addToExchangeCache)
                    exchangeCache.add( exchange );
            }
        }
        List<GeminiPart> geminiToolCache = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        for (Part part : ultimateExchange.parts)
        {
            if (part instanceof ToolResultPart tr
                    && null != toolCall)
            {
                // Because the tool response is the last exchange, any dangling tool request will
                // also have to be emitted as well, just so long as it's an authorized tool
                for (ToolDefinition td : generationConfig.tools)
                {
                    if (td.toolName == null || td.toolName.isBlank())
                        continue;
                    if (td.getToolRef().equals( toolCall.toolName ))
                    {
                        // This tool call is allowed by the configuration, go ahead and use it
                        GeminiPart gp = new GeminiPart();
                        GeminiFunctionCall fc = new GeminiFunctionCall(
                                toolCall.toolCallId, toolCall.toolName, toolCall.argumentsJson );
                        gp.functionCall = fc;
                        geminiToolCache.add( gp );

                        GeminiFunctionResponse fr = new GeminiFunctionResponse( tr.toolName,
                                tr.resultJson, tr.toolCallId );
                        gp = new GeminiPart();
                        gp.functionResponse = fr;
                        geminiToolCache.add( gp );
                        hasRedacted = true;
                    }
                }
            }
            else // part not a tool result, add it to the exchanges.
            {
                parts.add( part );
            }
        }
        if (!parts.isEmpty())
        {
            Exchange ex = new Exchange( parts, modelParticipantId );
            exchangeCache.add( ex );
        }
        flushCache( exchangeCache, geminiPartsCache, contents );
        for (GeminiPart gp : geminiToolCache)
        {
            if (null != gp.functionCall)
            {
                contents.add( new GeminiContent( ROLE.assistant, List.of( gp ) ) );
            }
            if (null != gp.functionResponse)
            {
                contents.add( new GeminiContent( ROLE.user, List.of( gp ) ) );
            }
        }
        // Step 2: Ensure the first turn is a user turn.
        if (contents.isEmpty())    // Should never happen
        {
            contents.add( new GeminiContent( ROLE.user,
                    List.of( new GeminiPart( "[System: empty conversation]" ) ) ) );
        }
        else if (ROLE.assistant.equals( contents.getFirst().role ))
        {
            contents.addFirst( new GeminiContent( ROLE.user,
                    List.of( new GeminiPart(
                            "[System: conversation history begins "
                                    + "with model turn]" ) ) ) );
        }

        // Step 3: Inject thought_signature for Gemini 3 models.
        if (gemini3)
        {
            String sig = extractThoughtSignature( aiRequest, modelParticipantId );
            if (sig != null)
                injectThoughtSignature( contents, sig );
        }

        // Step 4: Build system instructions.
        GeminiContent systemInstruction = null; // in case there are no instructions.
        if (generationConfig.systemInstructions == null)
        {
            generationConfig.systemInstructions = new ArrayList<>();
        }
        if (hasRedacted)
            generationConfig.systemInstructions.add( REDACTION_INSTRUCTION );
        if (!generationConfig.systemInstructions.isEmpty())
        {
            List<GeminiPart> instructionList = new ArrayList<>();
            generationConfig.systemInstructions.forEach( instruction ->
                    instructionList.add( new GeminiPart( instruction ) ) );
            systemInstruction = new GeminiContent( null, instructionList );
        }

        // Step 5: Build generation config.
        GeminiGenerationConfig geminiGenConfig =
                buildGeminiGenerationConfig( generationConfig, gemini3 );

        // Step 6: Build tools registry.
        List<GeminiFunctionDeclarations> tools =
                buildGeminiTools( aiRequest, generationConfig, modelParticipantId );

        // Step 7: Build tool_config from GenerationConfig.
        GeminiToolConfig toolConfig =
                tools.isEmpty() ? null : buildToolConfig( generationConfig );

        // Step 8: Assemble and serialize.
        GeminiGenerateContentRequest request = new GeminiGenerateContentRequest(
                contents,
                geminiGenConfig,
                tools.isEmpty() ? null : tools,
                toolConfig,
                systemInstruction );

        return toJson( request );
    }


    /**
     * Triage method to identify which specific file triggered an API failure.
     * Returns the file identifier (URI or resource name) if missing/expired,
     * otherwise returns null.
     */
    private String getMissingFileReference( HttpResponse<String> response )
    {
        if (response == null) return null;

        int statusCode = response.statusCode();
        String body = response.body() != null ? response.body() : "";

        // Regex to find Gemini file identifiers:
        // Matches "https://.../files/abc-123" OR "files/abc-123"
        Pattern // filePattern = Pattern.compile( "(https?://[\\w./-]+/files/[\\w-]+|files/[\\w-]+)" );
                filePattern = Pattern.compile("(?:files/|File\\s+)([\\w-]+)", Pattern.CASE_INSENSITIVE);
        // 1. Standardize checks for known "Missing" signatures
        boolean isFileError = false;
        String lowerBody = body.toLowerCase();

        if (statusCode == 404)
        {
            isFileError = true;
        }
        else if (statusCode == 403 && lowerBody.contains( "it may not exist" ))
        {
            isFileError = true;
        }
        else if (statusCode == 400 && (lowerBody.contains( "invalid file_uri" ) ||
                lowerBody.contains( "file state is deleted" )))
        {
            isFileError = true;
        }

        // 2. If an error is confirmed, extract the specific reference from the body
        if (isFileError)
        {
            Matcher matcher = filePattern.matcher( body );
            if (matcher.find())
            {
                return matcher.group( 1 ); // Returns the first matched file reference
            }

            // Fallback: If status is 404 but no specific string found,
            // the error might be model-related, not file-related.
        }

        return null;
    }

    /**
     * Parses a Gemini generateContent JSON response into a canonical
     * {@link AIResponse}.
     *
     * @param httpResponse the raw JSON string from Gemini
     * @param modelId         the participantId of the model that produced this response
     * @return a canonical AIResponse; never null
     */
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelId, IFileStore fileStore, String request )
    {
        String rawResponseBody = httpResponse.body();
        if (httpResponse.statusCode() != 200)
        {
            /*
400	INVALID_ARGUMENT	Malformed JSON, missing fields, bad syntax.
400	FAILED_PRECONDITION	Request rejected due to system state (e.g., region blocked, tier requirement).
400	OUT_OF_RANGE	Numeric argument out of allowed bounds (e.g., bad parameter value).
401	UNAUTHENTICATED	Missing or invalid API key / token.
403	PERMISSION_DENIED	Key valid, but project/account lacks permission.
404	NOT_FOUND	Model ID string or resource URL does not exist.
409	ALREADY_EXISTS	Resource key collision (e.g., context cache ID).
409	ABORTED	Concurrency/state conflict during an operation.
429	RESOURCE_EXHAUSTED	Rate limit or token quota exceeded.
499	CANCELLED	Client closed the connection before output finished.
500	INTERNAL	Google backend application crash/fault.
500	UNKNOWN	Unhandled backend exception.
500	DATA_LOSS	Unrecoverable backend data corruption.
501	UNIMPLEMENTED	Endpoint or verb not supported by the model.
503	UNAVAILABLE	Capacity drop, load shedding, GPU availability outage.
504	DEADLINE_EXCEEDED	Server gateway timed out processing deep reasoning or large context.
             */
            // TODO: Deal with all gemini's vagaries here.
            String missing = getMissingFileReference( httpResponse );
            if (null != missing)
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        "FILE_NOT_FOUND", missing, null ),
                        null ));
            }
            GeminiError geminiError = fromJson( httpResponse.body(), GeminiError.class );
            String failureReason = mapProviderError(null, null, httpResponse.statusCode());
            if ("PROVIDER_ERROR".equals( failureReason ))
                failureReason = geminiError.status;
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    failureReason, // failureReason,
                    httpResponse.body(),    // failureExplanation,
                    responseId() ),
                    null ));
        }
        else try
        {
            GeminiGenerateContentResponse response =
                    fromJson( rawResponseBody, GeminiGenerateContentResponse.class );

            if (response == null )
            {
                // Jackson returned null — unknown deserialization failure.
                // Write the raw body to the output directory for inspection
                // rather than embedding it in the failure explanation.
                String truncated =    rawResponseBody != null
                                   && rawResponseBody.length() > 500
                                   ? rawResponseBody.substring( 0, 500 ) + "... [truncated]"
                                   : rawResponseBody;

                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        "PARSE_ERROR",
                        "Jackson returned null deserializing response. "
                                + "Raw body (truncated): " + truncated, responseId() ),
                        null ));
            }

            if (  response.promptFeedback != null
                && response.promptFeedback.blockReason != null )
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "SAFETY_BLOCK",
                        "Blocked: " + response.promptFeedback.blockReason, responseId() ),
                        null ));
            }

            if (response.candidates == null || response.candidates.isEmpty() )
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Response contained no candidates: " + rawResponseBody, responseId() ),
                        null ));
            }

            GeminiCandidate candidate = response.candidates.getFirst();

            if (candidate.finishReason != null )
            {
                // TODO: These are actual messages, not scars. they should be treated as such
                switch ( candidate.finishReason )
                {
                    case "SAFETY":
                        return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "SAFETY_BLOCK",
                                "Candidate blocked by safety filters.", responseId() ),
                                null ));
                    case "RECITATION":
                        return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "MODEL_REFUSAL",
                                "Candidate stopped due to recitation policy.", responseId() ),
                                null ));
                    case "OTHER":
                        return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "MODEL_REFUSAL",
                                "Candidate stopped for unspecified reason.", responseId() ),
                                null ));
                }
            }

            if (candidate.content == null || candidate.content.parts == null )
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Candidate has no content parts." + rawResponseBody,
                        responseId() ),
                        null ));
            }

            StringBuilder   textBuilder      = new StringBuilder();
            String          thoughtSignature = null;
            String          groundingJson    = null;
            String          toolName = null;
            String          toolId   = null;
            String          toolArgs = null;

            if (response.responseId == null)
                response.responseId = responseId();

            /*
            You will still get an HTTP 200 OK, but the candidates array will be empty.

The JSON response would look like this:
code JSON

{
  "promptFeedback": {
    "blockReason": "SAFETY",
    "safetyRatings": [
      {
        "category": "HARM_CATEGORY_HARASSMENT",
        "probability": "HIGH",
        "blocked": true
      }
    ]
  }
}
             */
            for (GeminiPart part : candidate.content.parts )
            {
                if (part.text != null && !part.isThought() )
                {
                    if (!textBuilder.isEmpty())
                        textBuilder.append( "\n" );
                    textBuilder.append( part.text );
                }
                if (part.thought_signature != null )
                    thoughtSignature = part.thought_signature;

                // Only capture the first tool call per response — per design §4,
                // one tool call per MCP loop iteration.
                if (part.functionCall != null && null == toolName )
                {
                    toolName = part.functionCall.name;
                    toolId   = part.functionCall.id != null
                               ? part.functionCall.id
                               : UUID.randomUUID().toString();  // Gemini 2.5 has no id
                    toolArgs = toJson( part.functionCall.args );
                }
            }

            // Capture raw grounding metadata as JSON string for blob storage.
            if (candidate.groundingMetadata != null )
            {
                try
                {
                    groundingJson = convertGroundingMetadataToMarkdown(
                            MAPPER.writeValueAsString( candidate.groundingMetadata ));
                }
                catch ( Exception ignored ) { /* best effort */ }
            }

            int inputTokens  = 0;
            int outputTokens = 0;
            int cachedTokens = 0;
            if (response.usageMetadata != null )
            {
                inputTokens  = nvl( response.usageMetadata.promptTokenCount );
                outputTokens = nvl( response.usageMetadata.candidatesTokenCount );
                cachedTokens = nvl( response.usageMetadata.cachedContentTokenCount );
            }

            String responseText = (!textBuilder.isEmpty())
                    ? textBuilder.toString() : null;

            if (null != toolName && !toolName.isEmpty() )
            {
                return List.of( new AIResponsePair( AIResponse.forToolCalls( modelParticipantId, modelId, toolId,
                        toolName, toolArgs, responseText,
                        thoughtSignature, response.responseId,
                        inputTokens, outputTokens, cachedTokens ),
                        null ));
             }

            AIResponse aiResponse =  AIResponse.forText( modelParticipantId, modelId, responseText,
                    thoughtSignature, response.responseId,
                    inputTokens, outputTokens, cachedTokens );
            if (null != groundingJson)
                aiResponse.groundingMetadata = groundingJson;
            return List.of( new AIResponsePair( aiResponse,
                    null ));

        }
        catch ( Exception exception )
        {
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                    "Failed to parse Gemini response: "
                    + exception.getMessage()
                    + " | Raw: " + rawResponseBody, responseId() ),
                    null ));
        }
    }

    /** Gemini uses API key as URL query param — Content-Type is sufficient. */
    @Override
    protected HttpRequest buildHttpRequest( String requestBody,
                                            String modelId,
                                            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( URI.create( getEndpointUrl( modelId, apiKey ) ) )
                .header( "Content-Type", "application/json" )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }


    // -------------------------------------------------------------------------
    // Private — model version predicate
    // -------------------------------------------------------------------------

    /**
     * Returns true if the model is a Gemini 3.x model. Gates all
     * version-specific behavior: function call IDs, thought_signature
     * injection, and thinking_level vs thinking_budget.
     */
    private boolean isGemini3( String modelId )
    {
        return modelId != null && modelId.startsWith( "gemini-3" );
    }


    // -------------------------------------------------------------------------
    // Private — role projection
    // -------------------------------------------------------------------------

//    /**
//     * Projects the Gemini role for an Exchange.
//     * AiResponsePart with matching modelId → model.
//     * ToolCallPart with matching modelId → model.
//     * Everything else → user.
//     */
//    private ROLE projectRole( Exchange exchange, int targetModelId )
//    {
//        for (Part part : exchange.parts )
//        {
//            if (part instanceof AiResponsePart aiPart
//                    && targetModelId == aiPart.modelId )
//                return ROLE.model;
//
//            if (  part instanceof ToolCallPart tcp
//                && targetModelId == tcp.participantId )
//                // For ToolCallParts the participantId is the modelId
//                return ROLE.model;
//        }
//        return ROLE.user;
//    }


    // -------------------------------------------------------------------------
    // Private — cache flush
    // -------------------------------------------------------------------------

    /**
     * Flushes the exchange cache and GeminiParts cache into a single user-role
     * {@link GeminiContent} and appends it to {@code contents}.
     *
     * <p>The flushed user turn contains:</p>
     * <ol>
     *   <li>All accumulated {@link GeminiPart}s from {@code geminiPartsCache}
     *       (file references and tool results) — placed first so Gemini
     *       processes them before the narrative text.</li>
     *   <li>A single text {@link GeminiPart} containing the XML produced by
     *       {@link #collapseAndBridge(List)} from the exchange cache.</li>
     * </ol>
     *
     * <p>Does nothing if both caches are empty.</p>
     *
     * @param exchangeCache    accumulated non-model Exchanges; cleared on return
     * @param geminiPartsCache accumulated file/tool-result GeminiParts; cleared on return
     * @param contents         the contents list to append the flushed turn to
     */
    private int flushCache( List<Exchange>   exchangeCache,
                            List<GeminiPart> geminiPartsCache,
                            List<GeminiContent> contents )
    {
        if (exchangeCache.isEmpty() && geminiPartsCache.isEmpty() )
            return 0;

        // File references and tool results first — Gemini must see the
        // actual content before the XML narrative that references it.
        List<GeminiPart> userParts = new ArrayList<>( geminiPartsCache );

        // XML narrative of the collapsed exchange history.
        if (!exchangeCache.isEmpty() )
        {
            String xml = collapseAndBridge( exchangeCache );
            userParts.add( new GeminiPart( xml ) );
        }
        contents.add( new GeminiContent( ROLE.user, userParts ) );
//        int count = userParts.size();
        exchangeCache.clear();
        geminiPartsCache.clear();
        return userParts.size();
    }


    // -------------------------------------------------------------------------
    // Private — Part translation
    // -------------------------------------------------------------------------

    /**
     * Translates the Parts of a model-role Exchange into Gemini wire-format
     * Parts.
     *
     * <p>This method is only called for model-role exchanges (those
     * attributable to the target model). User-role exchanges are handled
     * entirely by {@link #collapseAndBridge(List)} and
     * {@link #flushCache( List<Exchange>, List<GeminiPart>, List<GeminiContent> )}.</p>
     *
     * <p>ToolCallPart: argumentsJson may contain a full
     * {@code {"name":"...","args":{...}}} wrapper — if so, only the
     * {@code args} sub-object is used. This unwrapping is GeminiClient's
     * responsibility; ContributionManager stays canonical.</p>
     *
     * @param exchange the model-role Exchange to translate
     * @return list of GeminiParts, possibly empty
     */
    private List<GeminiPart> buildGeminiParts( Exchange exchange, Part extra ) // , GeminiPart extra )
    {
        List<GeminiPart> geminiParts = new ArrayList<>();
        if ( null != extra )
        {
            geminiParts.add( new GeminiPart( formatAsMessage( extra )));
        }
        for (Part part : exchange.parts )
        {
            if (part instanceof ToolCallPart toolCall)
            {
                GeminiFunctionCall fc = new GeminiFunctionCall(
                toolCall.toolName,
                toolCall.toolCallId,
                toolCall.argumentsJson );

                // argumentsJson may be {"name":"ReadFile","args":{...}}
                // or just {"path":"..."}. Extract "args" sub-object if present.
                GeminiPart gp = new GeminiPart();
                {
                    StringBuilder sb = new StringBuilder("[Executed Tool Call: ")
                            .append( fc.name ).append( fc.args ).append("}");
                    gp.text = sb.toString();
                }
                geminiParts.add( gp );
            }
             else if (part instanceof AiResponsePart )
            {
                geminiParts.add( new GeminiPart( formatAsMessage( part ) ) );
            }
            else if (part instanceof TextPart )
            {
                geminiParts.add( new GeminiPart( formatAsMessage( part ) ) );
            }
            // FileReferencePart, ToolResultPart, InlineDataPart do not appear
            // in model-role exchanges and are handled by flushCache().
        }
        return geminiParts;
    }


    // -------------------------------------------------------------------------
    // Private — thought_signature handling
    // -------------------------------------------------------------------------

    /**
     * Scans AIRequest for the most recent AiResponsePart whose modelId
     * matches the target model and returns its thoughtSignature.
     */
    private String extractThoughtSignature( AIRequest aiRequest,
                                            int    targetModelId )
    {
        String last = null;
        for (Exchange exchange : aiRequest.exchanges )
        {
            for (Part part : exchange.parts )
            {
                if (part instanceof AiResponsePart aiPart
                        && targetModelId == aiPart.modelId
                        && aiPart.thoughtSignature != null )
                {
                    last = aiPart.thoughtSignature;
                }
            }
        }
        return last;
    }

    /**
     * Injects the thought_signature into the first text Part of the last
     * model-role Content. Falls back to a standalone Part if no text Part
     * exists in that turn.
     */
    private void injectThoughtSignature( List<GeminiContent> contents,
                                         String              thoughtSignature )
    {
        for (int i = contents.size() - 1; i >= 0; i-- )
        {
            GeminiContent content = contents.get( i );
            if (!ROLE.assistant.equals( content.role ) ) continue;

            for (GeminiPart part : content.parts )
            {
                if (part.text != null )
                {
                    part.thought_signature = thoughtSignature;
                    return;
                }
            }

            // Fallback: no text Part — prepend standalone signature Part
            GeminiPart sigPart = new GeminiPart();
            sigPart.thought_signature = thoughtSignature;
            content.parts.addFirst( sigPart );
            return;
        }
    }

    // -------------------------------------------------------------------------
    // Private — tools
    // -------------------------------------------------------------------------

    /**
     * Builds the Gemini tools registry array.
     *
     * <p>Declares every custom tool referenced in the conversation history.
     * Full schemas from {@code config.tools} take precedence; historic
     * tools not in that list get minimal declarations inferred from
     * actual args used in conversation history.</p>
     *
     * <p>When {@link GenerationConfig#useWebSearch} is true, a standalone
     * {@code {"google_search": {}}} entry is appended to the returned list.
     * This entry is distinct from function declarations and must never
     * appear in {@code allowed_function_names} — {@link #buildToolConfig}
     * handles that exclusion.</p>
     */
    private List<GeminiFunctionDeclarations> buildGeminiTools(
            AIRequest        aiRequest,
            GenerationConfig config,
            int modelParticipantId)
    {
        Map<String, GeminiFunctionDeclaration> declarations = new LinkedHashMap<>();

        if (config.tools != null )
        {
            for (ToolDefinition td : config.tools )
            {
                if (td.toolName == null || td.toolName.isBlank() )
                    continue;

                GeminiFunctionDeclaration decl = new GeminiFunctionDeclaration();
                decl.name        = td.getToolRef();
                decl.description = td.description;
//                decl.parameters = td.inputSchema;
                try
                {
                    decl.parameters = MAPPER.readTree( td.inputSchema );
                }
                catch (JsonProcessingException e)
                {
                    decl.parameters = "{\"type\": \"object\"}";
                }

                declarations.put( td.getToolRef(), decl );
            }
        }
/*
        // Historic tool inference — for tools appearing in conversation history
        // but not in config.tools. Infer minimal schema from actual args used.
        for (String name : historicNames )
        {
            if (!declarations.containsKey( name ) )
            {
                GeminiFunctionDeclaration decl = new GeminiFunctionDeclaration();
                decl.name        = name;
                decl.description = "DO NOT EXECUTE. HISTORICAL ARTIFACT ONLY. The '" + decl.name
                        + "' tool is permanently disabled and unavailable. Respond in"
                        + " plain text instead of calling this function.";
                try
                {
                    decl.parameters = MAPPER.readTree( "{\"type\": \"object\",\"properties\": {}}");
                }
                catch (JsonProcessingException e)
                {
                    decl.parameters = "{\"type\": \"object\"}";
                }
                /*
                LinkedHashMap<String, Object> parameters = new LinkedHashMap<>();
                parameters.put( "type", "object" );
                parameters.put( "properties", properties );
                if (!properties.isEmpty() )
                    parameters.put( "required", new ArrayList<>( properties.keySet() ) );
* /
                declarations.put( name, decl );
            }
        }
        */

        List<GeminiFunctionDeclarations> result = new ArrayList<>();

        if (!declarations.isEmpty() )
        {
            GeminiFunctionDeclarations functionDeclarations = new GeminiFunctionDeclarations();
            functionDeclarations.functionDeclarations = new ArrayList<>( declarations.values() );
            result.add( functionDeclarations );
        }

        // Append the Google Search grounding tool as a standalone entry when
        // useWebSearch is true. This is NOT a function_declaration — it is a
        // distinct object in the tools array. It must never appear in
        // allowed_function_names; buildToolConfig() handles that exclusion.
        if (config.useWebSearch )
        {
            GeminiFunctionDeclarations googleSearchEntry = new GeminiFunctionDeclarations();
            googleSearchEntry.googleSearch = new LinkedHashMap<>();
            result.add( googleSearchEntry );
        }

        return result;
    }

    /**
     * Builds the {@code tool_config} from {@link GenerationConfig}.
     *
     * <p>Mode is derived from {@link GenerationConfig#toolChoice}. For AUTO
     * mode, {@code allowed_function_names} is populated with the names of
     * currently-active custom tools from {@link GenerationConfig#tools}.
     * This restricts Gemini to only the tools available on the current turn,
     * preventing it from calling tools that appeared in conversation history
     * but are no longer active.</p>
     *
     * <p>Provider built-ins (google_search) are excluded from the whitelist —
     * Gemini rejects built-in names in {@code allowed_function_names}. Since
     * google_search is injected directly by {@link #buildGeminiTools} and
     * never appears in {@link GenerationConfig#tools}, it is naturally absent
     * from the whitelist computed here.</p>
     */
    private GeminiToolConfig buildToolConfig( GenerationConfig config )
    {
        String       mode                 = "NONE";
        List<String> allowedFunctionNames = null;

        if (config != null && config.toolChoice != null )
        {
            mode = switch ( config.toolChoice )
            {
                case AUTO     -> "AUTO";
                case ANY      -> "ANY";
                case NONE     -> "NONE";
                case SPECIFIC -> "ANY";
            };

            if (config.toolChoice == GenerationConfig.ToolChoice.SPECIFIC
                    && config.toolChoiceName != null )
            {
                allowedFunctionNames = List.of( config.toolChoiceName );
            }
            else if ("AUTO".equals( mode )
                    && config.tools != null
                    && !config.tools.isEmpty() )
            {
                // Whitelist only the currently-active custom tools. Historic
                // tools declared in the registry but not in config.tools are
                // intentionally excluded. Provider built-ins (google_search)
                // never appear in config.tools, so they are excluded here too.
                List<String> activeNames = config.tools.stream()
                        .map( td -> td.getToolRef() )
                        .filter( name -> name != null && !name.isBlank() )
                        .collect( Collectors.toList() );
//                if (!activeNames.isEmpty() )
//                    allowedFunctionNames = activeNames;
            }
        }

        GeminiFunctionCallingConfig fcConfig = new GeminiFunctionCallingConfig();
        fcConfig.mode                 = mode;
//        fcConfig.allowedFunctionNames = allowedFunctionNames;

        GeminiToolConfig toolConfig = new GeminiToolConfig();
        toolConfig.functionCallingConfig = fcConfig;
        return toolConfig;
    }


    // -------------------------------------------------------------------------
    // Private — generation config
    // -------------------------------------------------------------------------

    /**
     * Maps provider-neutral GenerationConfig to Gemini's wire-format
     * generation_config.
     *
     * <p>thinking_config is version-specific and mutually exclusive:</p>
     * <ul>
     *   <li>Gemini 2.5: {@code thinking_budget} (integer)</li>
     *   <li>Gemini 3.x: {@code thinking_level} (string)</li>
     * </ul>
     */
    private GeminiGenerationConfig buildGeminiGenerationConfig(
            GenerationConfig config,
            boolean          gemini3 )
    {
        GeminiGenerationConfig gc = new GeminiGenerationConfig();

        if (config == null )
        {
            gc.maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS;
            return gc;
        }

        gc.maxOutputTokens = config.maxOutputTokens != null
                ? config.maxOutputTokens
                : DEFAULT_MAX_OUTPUT_TOKENS;

        gc.temperature   = config.temperature;
        gc.topP          = config.topP;
        gc.topK          = config.topK;
        gc.stopSequences = config.stopSequences;
        gc.seed          = config.seed;

        if (config.reasoningEffort != null )
        {
            GeminiThinkingConfig tc = new GeminiThinkingConfig();

            if (gemini3 )
            {
                tc.thinkingLevel = switch ( config.reasoningEffort )
                {
                    case MINIMAL -> "minimal";
                    case LOW     -> "low";
                    case MEDIUM  -> "medium";
                    case HIGH    -> "high";
                    case MAX     -> "high";
                };
            }
            else
            {
                tc.thinkingBudget = config.reasoningBudgetTokens != null
                        ? config.reasoningBudgetTokens
                        : switch ( config.reasoningEffort )
                        {
                            case MINIMAL ->   512;
                            case LOW     ->  1024;
                            case MEDIUM  ->  4096;
                            case HIGH    ->  8192;
                            case MAX     -> 16384;
                        };
            }
            gc.thinkingConfig = tc;
        }

        return gc;
    }

    // -------------------------------------------------------------------------
    // AIClient.getFileList() implementation
    // -------------------------------------------------------------------------

    /**
     * Returns all files currently stored on the Gemini Files API for the
     * account associated with the given API key.
     *
     * <p>Handles pagination transparently — if the response contains a
     * {@code next_page_token}, subsequent requests are made until all
     * pages are exhausted.</p>
     *
     * <p>Response JSON shape per page:
     * <pre>
     * {
     *   "files": [
     *     {
     *       "name":        "files/abc-123",
     *       "display_name": "paper.pdf",
     *       "mime_type":   "application/pdf",
     *       "uri":         "https://generativelanguage.googleapis.com/v1beta/files/abc-123",
     *       "expiration_time": "2026-04-29T12:00:00Z"
     *     },
     *     ...
     *   ],
     *   "next_page_token": "..."   // absent on last page
     * }
     * </pre>
     * </p>
     *
     * @param apiKey the Gemini API key
     * @return list of all ProviderFile descriptors; never null, may be empty
     * @throws ProviderFileException if the request or response parsing fails
     */
    @Override
    public List<ProviderFile> getFileList( String apiKey )
            throws ProviderFileException
    {
        List<ProviderFile> allFiles  = new ArrayList<>();
        String             pageToken = null;

        do
        {
            String url = filesEndpoint + "?key=" + apiKey
                    + ( pageToken != null ? "&pageToken=" + pageToken : "" );

            HttpRequest request = HttpRequest.newBuilder()
                    .uri( URI.create( url ) )
                    .header( "Content-Type", "application/json" )
                    .timeout( Duration.ofSeconds( 30 ) )
                    .GET()
                    .build();

            HttpResponse<String> response;
            try
            {
                response = httpClient.send( request,
                        HttpResponse.BodyHandlers.ofString() );
            }
            catch ( Exception e )
            {
                throw new ProviderFileException(
                        "getFileList: request failed: " + e.getMessage(), e );
            }

            String body = response.body();
            if (response.statusCode() != 200 )
            {
                throw new ProviderFileException(
                        "getFileList: HTTP " + response.statusCode()
                        + ": " + body );
            }

            // Parse the page response.
            try
            {
                @SuppressWarnings( "unchecked" )
                java.util.Map<String, Object> pageMap =
                        MAPPER.readValue( body, java.util.Map.class );

                @SuppressWarnings( "unchecked" )
                java.util.List<java.util.Map<String, Object>> files =
                        (java.util.List<java.util.Map<String, Object>>)
                        pageMap.get( "files" );

                if (files != null )
                {
                    for (java.util.Map<String, Object> file : files )
                    {
                        String uri         = getField( file, "uri",            "uri" );
                        String displayName = getField( file, "displayName",    "display_name" );
                        String name        = getField( file, "name",           "name" );
                        String mimeType    = getField( file, "mimeType",       "mime_type" );
                        String expiry      = getField( file, "expirationTime", "expiration_time" );

                        if (uri != null && displayName != null )
                        {
                            allFiles.add( new ProviderFile(
                                    uri, displayName, name, mimeType, expiry ) );
                        }
                    }
                }

                // Check for next page.
                pageToken = getField( pageMap, "nextPageToken", "next_page_token" );
            }
            catch ( com.fasterxml.jackson.core.JsonProcessingException e )
            {
                throw new ProviderFileException(
                        "getFileList: failed to parse response: "
                        + e.getMessage(), e );
            }

        } while ( pageToken != null );

        return Collections.unmodifiableList( allFiles );
    }

    @Override
    public void deleteFile( String fileReference, String apiKey )
    {

    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Converts raw Gemini grounding metadata JSON into a compact Markdown
     * summary suitable for inclusion in cross-model context.
     *
     * <p>The raw grounding blob contains several fields. This method retains
     * only what is meaningful to a downstream LLM:</p>
     * <ul>
     *   <li>{@code webSearchQueries} — the queries Gemini actually ran</li>
     *   <li>{@code groundingChunks} — source titles and resolved final URLs</li>
     *   <li>{@code groundingSupports} — mappings from response text spans
     *       to the chunk indices that supported them</li>
     * </ul>
     *
     * <p>{@code searchEntryPoint} is discarded — it contains only a rendered
     * HTML attribution badge with no informational content.</p>
     *
     * <p>Each redirect URL in {@code groundingChunks} is resolved to its final
     * destination via an HTTP HEAD request with
     * {@link java.net.http.HttpClient.Redirect#ALWAYS} redirect following.
     * The redirect URLs are opaque and ephemeral; the final URLs are what
     * carry source attribution and credibility signal for downstream LLMs.
     * If resolution fails for any chunk, the title is retained without a URL
     * rather than failing the entire conversion.</p>
     *
     * <p>Returns null if the input is null, blank, or cannot be parsed.</p>
     *
     * @param groundingJson the raw grounding metadata JSON string from the
     *                      Gemini response
     * @return a Markdown string summarising the grounding context, or null
     *         if the input is absent or unparseable
     */
    static String convertGroundingMetadataToMarkdown( String groundingJson )
    {
        if (groundingJson == null || groundingJson.isBlank() )
            return null;

        // A dedicated client that follows all redirects, used only for
        // resolving grounding chunk URLs to their final destinations.
        HttpClient redirectFollowingClient = HttpClient.newBuilder()
                .followRedirects( HttpClient.Redirect.ALWAYS )
                .connectTimeout( Duration.ofSeconds( 10 ) )
                .build();

        try
        {
            @SuppressWarnings( "unchecked" )
            Map<String, Object> root = MAPPER.readValue( groundingJson, Map.class );

            StringBuilder md = new StringBuilder();
            md.append( "## Grounding Context (Google Search)\n\n" );

            // Section 1: queries Gemini ran.
            @SuppressWarnings( "unchecked" )
            List<String> queries = (List<String>) root.get( "webSearchQueries" );
            if (queries != null && !queries.isEmpty() )
            {
                md.append( "**Queries:** " );
                md.append( String.join( "; ", queries ) );
                md.append( "\n\n" );
            }

            // Section 2: sources consulted — title and redirect URL.
            // Index position matters: groundingSupports references these by index.
            @SuppressWarnings( "unchecked" )
            List<Map<String, Object>> chunks =
                    (List<Map<String, Object>>) root.get( "groundingChunks" );
            List<String> sourceTitles = new ArrayList<>(); // parallel list for supports section
            if (chunks != null && !chunks.isEmpty() )
            {
                md.append( "**Sources:**\n" );
                for (int i = 0; i < chunks.size(); i++ )
                {
                    @SuppressWarnings( "unchecked" )
                    Map<String, Object> web =
                            (Map<String, Object>) chunks.get( i ).get( "web" );
                    if (web == null )
                    {
                        sourceTitles.add( "Source " + ( i + 1 ) );
                        continue;
                    }
                    String title = (String) web.get( "title" );
                    String uri   = (String) web.get( "uri" );
                    if (title == null ) title = "Source " + ( i + 1 );
                    sourceTitles.add( title );

                    // Resolve the opaque redirect URL to the final destination.
                    // Fall back to no URL rather than emitting a meaningless redirect.
                    String finalUri = resolveRedirect( uri, redirectFollowingClient );
                    if (finalUri != null )
                        md.append( "- [" ).append( title ).append( "](" )
                                .append( finalUri ).append( ")\n" );
                    else
                        md.append( "- [" ).append( title ).append( "](" )
                                .append( uri ).append( ")\n" );
                }
                md.append( "\n" );
            }

            // Section 3: which sources support which spans of Gemini's response.
            @SuppressWarnings( "unchecked" )
            List<Map<String, Object>> supports =
                    (List<Map<String, Object>>) root.get( "groundingSupports" );
            if (supports != null && !supports.isEmpty() )
            {
                md.append( "**Supported claims:**\n" );
                for (Map<String, Object> support : supports )
                {
                    @SuppressWarnings( "unchecked" )
                    Map<String, Object> segment =
                            (Map<String, Object>) support.get( "segment" );
                    String text = segment != null ? (String) segment.get( "text" ) : null;
                    if (text == null || text.isBlank() )
                        continue;

                    @SuppressWarnings( "unchecked" )
                    List<Integer> indices =
                            (List<Integer>) support.get( "groundingChunkIndices" );

                    md.append( "- \"" ).append( text ).append( "\"" );
                    if (indices != null && !indices.isEmpty() && !sourceTitles.isEmpty() )
                    {
                        md.append( " — " );
                        for (int i = 0; i < indices.size(); i++ )
                        {
                            int idx = indices.get( i );
                            if (i > 0 ) md.append( ", " );
                            md.append( idx < sourceTitles.size()
                                       ? sourceTitles.get( idx )
                                       : "Source " + ( idx + 1 ) );
                        }
                    }
                    md.append( "\n" );
                }
                md.append( "\n" );
            }

            String result = md.toString().trim();
            return result.isEmpty() ? null : result;
        }
        catch ( Exception e )
        {
            // Grounding metadata is supplementary — a parse failure should not
            // abort any operation. Return null and let the caller proceed without it.
            return null;
        }
    }

    /**
     * Resolves a redirect URL to its final destination by issuing an HTTP HEAD
     * request and following all redirects.
     *
     * <p>Returns the final URL as a string, or null if the input is null,
     * blank, not a valid URI, or the request fails for any reason. Failures
     * are best-effort — grounding metadata is supplementary context and a
     * single unresolvable URL must not abort the conversion.</p>
     *
     * @param redirectUri             the opaque redirect URL to resolve
     * @param redirectFollowingClient an HttpClient configured with
     *                                {@link java.net.http.HttpClient.Redirect#ALWAYS}
     * @return the final resolved URL string, or null on any failure
     */
    private static String resolveRedirect( String     redirectUri,
            HttpClient redirectFollowingClient )
    {
        if (redirectUri == null || redirectUri.isBlank() )
            return null;
        try
        {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri( URI.create( redirectUri ) )
                    .method( "HEAD", HttpRequest.BodyPublishers.noBody() )
                    .timeout( Duration.ofSeconds( 10 ) )
                    .build();

            HttpResponse<Void> response = redirectFollowingClient.send(
                    request, HttpResponse.BodyHandlers.discarding() );

            // After following all redirects, the request URI on the final
            // response is the resolved destination URL.
            return response.uri().toString();
        }
        catch ( Exception e )
        {
            return null;
        }
    }

    /**
     * Retrieves a string value from a map by trying camelCase key first,
     * then snake_case fallback. Google API responses have been observed
     * to use either convention depending on which backend serves the request.
     *
     * @param map      the map to query
     * @param camelKey camelCase key name e.g. "displayName"
     * @param snakeKey snake_case key name e.g. "display_name"
     * @return the string value, or null if neither key is present
     */
    private static String getField( java.util.Map<String, Object> map,
            String camelKey,
            String snakeKey )
    {
        Object value = map.get( camelKey );
        if (value == null )
            value = map.get( snakeKey );
        return value instanceof String ? (String) value : null;
    }

    /**
     * Extracts the args map from a tool parameters JSON string.
     * If the JSON has the form {@code {"name":"...","args":{...}}}, returns
     * the value of the {@code "args"} key. Otherwise returns the whole map.
     *
     * @param json the tool parameters JSON string; may be null
     * @return the args map, or an empty map if parsing fails
     */
    @SuppressWarnings( "unchecked" )
    private Map<String, Object> extractArgs( String json )
    {
        if (json == null || json.isBlank() )
            return Map.of();
        try
        {
            Map<String, Object> map = MAPPER.readValue( json, Map.class );
            Object args = map.get( "args" );
            return ( args instanceof Map ) ? (Map<String, Object>) args : map;
        }
        catch ( Exception e )
        {
            return Map.of();
        }
    }

    /**
     * Extracts the response map from a tool result JSON string.
     *
     * @param content the tool result content string; may not be null
     * @return the response map, or an empty map if parsing fails
     */
    private Map<String, Object> extractResponse( String content )
    {
        if (content == null || content.isBlank() )
            return Map.of();
        try
        {
            Map<String, Object> map = new HashMap<>();
            map.put( "content", content );
            return map;
        }
        catch ( Exception e )
        {
            return Map.of();
        }
    }
}
