package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AiResponsePart;
import com.passkeysoft.digitalsalon.dto.Exchange;
import com.passkeysoft.digitalsalon.dto.FileReferencePart;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.InstructionPart;
import com.passkeysoft.digitalsalon.dto.Part;
import com.passkeysoft.digitalsalon.dto.TextPart;
import com.passkeysoft.digitalsalon.dto.ToolCallPart;
import com.passkeysoft.digitalsalon.dto.ToolDefinition;
import com.passkeysoft.digitalsalon.dto.ToolResultPart;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AIClient implementation for the Anthropic Messages API.
 *
 * <p>ClaudeClient is considerably simpler than GeminiClient. The Anthropic
 * API is stable, well-documented, and consistent across model versions.
 * There are no field name casing surprises, no tool registry requirements,
 * and no strict adjacency constraints beyond role alternation.</p>
 *
 * <h2>Wire format overview</h2>
 * <ul>
 *   <li>Endpoint: {@code POST https://api.anthropic.com/v1/messages}</li>
 *   <li>Required headers: {@code x-api-key}, {@code anthropic-version},
 *       {@code content-type: application/json}</li>
 *   <li>Required body fields: {@code model}, {@code max_tokens},
 *       {@code messages}</li>
 *   <li>System instruction: top-level {@code system} string, not a message</li>
 * </ul>
 *
 * <h2>Role convention</h2>
 * <p>Strict alternating {@code user} / {@code assistant} roles.</p>
 * <ul>
 *   <li>{@link AiResponsePart} with matching modelId → {@code assistant}</li>
 *   <li>Everything else → {@code user}</li>
 * </ul>
 * <p>Tool results travel in a {@code user} message as content blocks of
 * {@code type: "tool_result"} with a {@code tool_use_id} referencing the
 * corresponding tool call.</p>
 *
 * <h2>Content block types</h2>
 * <ul>
 *   <li>{@code text} — plain text; may carry {@code citations} (ignored)</li>
 *   <li>{@code thinking} — extended reasoning block; carries opaque
 *       {@code thinking} text and a {@code signature} for round-tripping</li>
 *   <li>{@code tool_use} — tool call from the model; carries {@code id},
 *       {@code name}, and {@code input} map</li>
 *   <li>{@code tool_result} — tool result from the client; carries
 *       {@code tool_use_id} and {@code content}</li>
 *   <li>{@code image} — base64 or URL image (not yet used)</li>
 *   <li>{@code document} — file reference; carries {@code source} with
 *       {@code type: "base64"}, {@code media_type}, and {@code data}</li>
 * </ul>
 *
 * <h2>Thinking (extended reasoning)</h2>
 * <p>Only available on models where {@link #supportsThinking(String)} is
 * true (Claude 3.5 Sonnet and newer, Claude 3.7 Sonnet and newer).
 * When enabled, thinking blocks appear in the response before text blocks.
 * The {@code signature} on each thinking block must be round-tripped in
 * subsequent requests — it is stored as {@code thoughtSignature} in
 * {@link AIResponse} and {@link com.passkeysoft.digitalsalon.persistence.ContributionRecord}.</p>
 *
 * <h2>Tool use</h2>
 * <p>Tool definitions are included in the top-level {@code tools} array.
 * Unlike Gemini, tools used only in conversation history do not need to
 * be re-declared in the current request. Only currently available tools
 * are declared.</p>
 *
 * <p>Tool calls from the assistant use {@code type: "tool_use"} content
 * blocks with a unique {@code id}. Tool results from the client use
 * {@code type: "tool_result"} content blocks in a user message, with
 * {@code tool_use_id} matching the tool call's {@code id}.</p>
 *
 * <p>Note: Unlike Gemini, Anthropic DOES use tool call IDs — the {@code id}
 * field on tool_use blocks is stable and must be round-tripped in
 * tool_result blocks. {@link AIResponse.ToolCallResult#toolCallId} is
 * populated from this field.</p>
 *
 * <h2>File references</h2>
 * <p>Anthropic accepts files as base64-encoded {@code document} content
 * blocks. The {@link #uploadFile} implementation reads the file bytes and
 * encodes them directly — Anthropic has no separate file storage API.
 * The "file URI" returned by uploadFile() is a synthetic key used only
 * in the provider file ID cache; the actual bytes are re-encoded on each
 * request.</p>
 */
public class ClaudeClient extends AIClient
{
    // =========================================================================
    // Wire-format inner classes — declared before fields per §4.18
    // =========================================================================

    // -------------------------------------------------------------------------
    // Request wire-format classes
    // -------------------------------------------------------------------------

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeRequest
    {
        ClaudeRequest() {}

        public String              model;

        @JsonProperty( "max_tokens" )
        public int                 maxTokens;
        public String              system;
        public List<ClaudeMessage> messages;
        public Double              temperature;

        @JsonProperty( "top_p" )
        public Double              topP;

        @JsonProperty( "top_k" )
        public Integer             topK;

        @JsonProperty( "stop_sequences" )
        public List<String>        stopSequences;

        public List<ClaudeTool>    tools;

        @JsonProperty( "tool_choice" )
        public ClaudeToolChoice    toolChoice;

        public ClaudeThinking      thinking;
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeMessage
    {
        ClaudeMessage() {}

        public String             role;
        public List<ClaudeBlock>  content;

        ClaudeMessage( String role, List<ClaudeBlock> content )
        {
            this.role    = role;
            this.content = content;
        }
    }

    /**
     * A content block within a message. The {@code type} field determines
     * which other fields are populated. Unused fields are null and omitted
     * by Jackson.
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    @JsonPropertyOrder({ "type", "text", "signature", "tool_use_id", "content" })
    static class ClaudeBlock
    {
        ClaudeBlock() {}

        /** Block type: text, thinking, tool_use, tool_result, image, document. */
        public String              type;

        /** For type=text: the text content. */
        public String              text;

        /** For type=thinking: the opaque thinking text. */
        public String              thinking;

        /**
         * For type=thinking: opaque signature for round-tripping.
         * Maps to {@code thoughtSignature} in AIResponse.
         */
        public String              signature;

        /** For type=tool_use: the tool call ID assigned by the model. */
        public String              id;

        /** For type=tool_use: the tool name. */
        public String              name;

        /** For type=tool_use: the tool arguments map. */
        public Map<String, Object> input;

        /**
         * For type=tool_result: the ID of the tool_use block this corresponds to.
         */
        @JsonProperty( "tool_use_id" )
        public String              toolUseId;

        /**
         * For type=tool_result: the result content. May be a String (simple
         * text result) or a List (multimodal result). Typed as Object to
         * accommodate both.
         */
        public Object              content;

        /** For type=document: the document source. */
        public ClaudeDocumentSource source;

        // -------------------------------------------------------------------------
        // Static factory helpers for clean block construction
        // -------------------------------------------------------------------------

        static ClaudeBlock text( String text )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type = "text";
            block.text = text;
            return block;
        }

        static ClaudeBlock toolUse( String id, String name,
                                     Map<String, Object> input )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type  = "tool_use";
            block.id    = id;
            block.name  = name;
            block.input = input;
            return block;
        }

        static ClaudeBlock toolResult( String toolUseId, String resultJson )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type      = "tool_result";
            block.toolUseId = toolUseId;
            block.content   = resultJson;
            return block;
        }

        static ClaudeBlock thinking( String thinkingText, String signature )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type      = "thinking";
            block.thinking  = thinkingText;
            block.signature = signature;
            return block;
        }

        static ClaudeBlock document( String mediaType, String base64Data )
        {
            ClaudeBlock block  = new ClaudeBlock();
            block.type         = "document";
            block.source       = new ClaudeDocumentSource( mediaType, base64Data );
            return block;
        }
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeDocumentSource
    {
        ClaudeDocumentSource() {}

        public String type     = "base64";

        @JsonProperty( "media_type" )
        public String mediaType;

        public String data;

        ClaudeDocumentSource( String mediaType, String data )
        {
            this.mediaType = mediaType;
            this.data      = data;
        }
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeTool
    {
        ClaudeTool() {}

        public String              name;
        public String              description;

        @JsonProperty( "input_schema" )
        public Map<String, Object> inputSchema;
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeToolChoice
    {
        ClaudeToolChoice() {}

        /** Values: auto, any, tool (for specific tool). */
        public String type;

        /** Required when type=tool. */
        public String name;

        ClaudeToolChoice( String type, String name )
        {
            this.type = type;
            this.name = name;
        }
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeThinking
    {
        ClaudeThinking() {}

        /** Always "enabled". */
        public String  type           = "enabled";

        @JsonProperty( "budget_tokens" )
        public Integer budgetTokens;

        ClaudeThinking( int budgetTokens )
        {
            this.budgetTokens = budgetTokens;
        }
    }


    // -------------------------------------------------------------------------
    // Response wire-format classes
    // -------------------------------------------------------------------------

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeResponse
    {
        ClaudeResponse() {}

        public String             id;
        public String             type;
        public String             role;
        public List<ClaudeBlock>  content;
        public String             model;

        @JsonProperty( "stop_reason" )
        public String             stopReason;

        public ClaudeUsage        usage;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeUsage
    {
        ClaudeUsage() {}

        @JsonProperty( "input_tokens" )
        public Integer inputTokens;

        @JsonProperty( "output_tokens" )
        public Integer outputTokens;

        @JsonProperty( "cache_creation_input_tokens" )
        public Integer cacheCreationInputTokens;

        @JsonProperty( "cache_read_input_tokens" )
        public Integer cacheReadInputTokens;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeErrorResponse
    {
        ClaudeErrorResponse() {}

        public String             type;
        public ClaudeError        error;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ClaudeError
    {
        ClaudeError() {}

        public String type;
        public String message;
    }


    // =========================================================================
    // Constants
    // =========================================================================

    private static final String ANTHROPIC_ENDPOINT =
            "https://api.anthropic.com/v1/messages";

    /**
     * Anthropic API version header value. This is the stable version string
     * required on all requests. Update when Anthropic deprecates this version.
     */
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private static final int DEFAULT_MAX_TOKENS = 8192;

    /**
     * Default thinking budget in tokens when reasoning effort is requested
     * but no explicit budget is set.
     */
    private static final int DEFAULT_THINKING_BUDGET = 8000;


    // =========================================================================
    // Constructors
    // =========================================================================

    /** Production constructor. */
    public ClaudeClient()
    {
        super();
    }

    /**
     * Test constructor. Accepts a mock HttpClient for unit testing.
     *
     * @param mockClient the HttpClient to use in tests
     */
    ClaudeClient( HttpClient mockClient )
    {
        super( mockClient );
    }


    // =========================================================================
    // AIClient abstract method implementations
    // =========================================================================

    /**
     * Returns the Anthropic Messages API endpoint URL. The model ID is
     * passed in the request body, not in the URL.
     */
    @Override
    protected String getEndpointUrl( String modelId, String apiKey )
    {
        return ANTHROPIC_ENDPOINT;
    }

    /**
     * Builds the Anthropic Messages API JSON request body from a canonical
     * AIRequest and GenerationConfig.
     *
     * @param aiRequest        the canonical request
     * @param generationConfig the generation parameters
     * @param modelId          the Claude model to invoke
     * @param apiKey           unused here (key is in the request header)
     * @return the JSON request body string
     */
    @Override
    protected String buildRequestBody( AIRequest        aiRequest,
                                       GenerationConfig generationConfig,
                                       String           modelId,
                                       String           apiKey )
    {
        boolean thinking = supportsThinking( modelId );

        // Step 1: Project roles and build messages from exchanges.
        List<ClaudeMessage> rawMessages = new ArrayList<>();
        for ( Exchange exchange : aiRequest.exchanges )
        {
            String             role   = projectRole( exchange, modelId );
            List<ClaudeBlock>  blocks = buildBlocks( exchange, modelId, thinking );
            if ( !blocks.isEmpty() )
                rawMessages.add( new ClaudeMessage( role, blocks ) );
        }

        // Step 2: Collapse consecutive same-role messages. Unlike Gemini,
        // tool pairs do NOT need strict adjacency enforcement here — they
        // naturally alternate because tool_use is assistant-role and
        // tool_result is user-role.
        List<ClaudeMessage> messages = collapseMessages( rawMessages );

        // Step 3: Ensure the first message is user role.
        if ( messages.isEmpty() )
        {
            messages.add( new ClaudeMessage( "user",
                    List.of( ClaudeBlock.text(
                            "[System: empty conversation]" ) ) ) );
        }
        else if ( "assistant".equals( messages.get( 0 ).role ) )
        {
            messages.add( 0, new ClaudeMessage( "user",
                    List.of( ClaudeBlock.text(
                            "[System: conversation history begins "
                            + "with assistant turn]" ) ) ) );
        }

        // Step 4: Build the request object.
        ClaudeRequest request = new ClaudeRequest();
        request.model     = modelId;
        request.maxTokens = generationConfig != null
                && generationConfig.maxOutputTokens != null
                ? generationConfig.maxOutputTokens
                : DEFAULT_MAX_TOKENS;
        request.messages  = messages;

        // System instruction goes at the top level, not as a message.
        if (   aiRequest.systemInstruction != null
            && !aiRequest.systemInstruction.isBlank() )
        {
            request.system = aiRequest.systemInstruction;
        }

        // Sampling parameters.
        if ( generationConfig != null )
        {
            request.temperature   = generationConfig.temperature;
            request.topP          = generationConfig.topP;
            request.topK          = generationConfig.topK;
            request.stopSequences = generationConfig.stopSequences;
        }

        // Thinking config — only for supporting models.
        if ( thinking && generationConfig != null
                && generationConfig.reasoningEffort != null )
        {
            int budget = generationConfig.reasoningBudgetTokens != null
                    ? generationConfig.reasoningBudgetTokens
                    : switch ( generationConfig.reasoningEffort )
                    {
                        case MINIMAL ->  1024;
                        case LOW     ->  2048;
                        case MEDIUM  ->  8000;
                        case HIGH    -> 16000;
                        case MAX     -> 32000;
                    };
            request.thinking = new ClaudeThinking( budget );
        }

        // Tools — currently active tools only (no history re-declaration needed).
        if ( aiRequest.tools != null && !aiRequest.tools.isEmpty() )
        {
            request.tools = buildClaudeTools( aiRequest.tools );
        }

        // Tool choice policy.
        if ( generationConfig != null && generationConfig.toolChoice != null )
        {
            request.toolChoice = buildToolChoice( generationConfig );
        }

        return toJson( request );
    }

    /**
     * Parses an Anthropic Messages API JSON response into a canonical
     * {@link AIResponse}.
     *
     * @param rawResponseBody the raw JSON string from Anthropic
     * @param modelId         the model that produced this response
     * @return a canonical AIResponse; never null
     */
    @Override
    protected AIResponse parseResponse( String rawResponseBody, String modelId )
    {
        try
        {
            // Check for error response first
            ClaudeErrorResponse errorResponse =
                    fromJson( rawResponseBody, ClaudeErrorResponse.class );
            if ( errorResponse != null
                    && "error".equals( errorResponse.type )
                    && errorResponse.error != null )
            {
                return AIResponse.forFailure( modelId,
                        mapErrorType( errorResponse.error.type ),
                        errorResponse.error.message );
            }

            ClaudeResponse response =
                    fromJson( rawResponseBody, ClaudeResponse.class );

            if ( response == null )
            {
                return AIResponse.forFailure( modelId, "PARSE_ERROR",
                        "Failed to parse response body" );
            }

            if ( "error".equals( response.type ) )
            {
                return AIResponse.forFailure( modelId, "INVALID_REQUEST",
                        "Response type was error: " + rawResponseBody );
            }

            if ( response.content == null || response.content.isEmpty() )
            {
                return AIResponse.forFailure( modelId, "INVALID_REQUEST",
                        "Response contained no content blocks" );
            }

            // Map stop_reason to failure if appropriate
            if ( response.stopReason != null )
            {
                switch ( response.stopReason )
                {
                    case "max_tokens":
                        // Not a failure — just truncated. Fall through to parse.
                        break;
                    // Other stop reasons are normal — end_turn, tool_use, stop_sequence
                }
            }

            StringBuilder                   textBuilder      = new StringBuilder();
            List<AIResponse.ToolCallResult> toolCalls        = new ArrayList<>();
            String                          thoughtSignature = null;

            for ( ClaudeBlock block : response.content )
            {
                if ( block.type == null ) continue;

                switch ( block.type )
                {
                    case "text" ->
                    {
                        if ( block.text != null )
                        {
                            if ( textBuilder.length() > 0 )
                                textBuilder.append( "\n" );
                            textBuilder.append( block.text );
                        }
                    }
                    case "thinking" ->
                    {
                        // Capture the signature for round-tripping.
                        // The thinking text itself is not included in responseText.
                        if ( block.signature != null )
                            thoughtSignature = block.signature;
                    }
                    case "tool_use" ->
                    {
                        if ( block.name != null )
                        {
                            toolCalls.add( new AIResponse.ToolCallResult(
                                    block.id,
                                    block.name,
                                    toJson( block.input ) ) );
                        }
                    }
                }
            }

            int inputTokens  = 0;
            int outputTokens = 0;
            int cachedTokens = 0;
            if ( response.usage != null )
            {
                inputTokens  = nvl( response.usage.inputTokens );
                outputTokens = nvl( response.usage.outputTokens );
                // cachedTokens = tokens served from cache
                cachedTokens = nvl( response.usage.cacheReadInputTokens );
            }

            String responseText = textBuilder.length() > 0
                    ? textBuilder.toString() : null;

            // response.id is the Anthropic message ID — stored as responseId
            String responseId = response.id;

            if ( !toolCalls.isEmpty() )
            {
                return AIResponse.forToolCalls( modelId, toolCalls, responseText,
                        thoughtSignature, responseId,
                        inputTokens, outputTokens, cachedTokens );
            }

            return AIResponse.forText( modelId, responseText,
                    thoughtSignature, responseId,
                    inputTokens, outputTokens, cachedTokens );
        }
        catch ( Exception exception )
        {
            return AIResponse.forFailure( modelId, "PARSE_ERROR",
                    "Exception parsing response: " + exception.getMessage() );
        }
    }

    /**
     * Builds the HTTP request with Anthropic-specific headers.
     * Anthropic requires {@code x-api-key} and {@code anthropic-version}.
     */
    @Override
    protected HttpRequest buildHttpRequest( String requestBody,
                                            String modelId,
                                            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( java.net.URI.create( ANTHROPIC_ENDPOINT ) )
                .header( "Content-Type",      "application/json" )
                .header( "x-api-key",         apiKey )
                .header( "anthropic-version", ANTHROPIC_VERSION )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

    /**
     * Anthropic has no separate file storage API. Files are embedded as
     * base64-encoded document blocks directly in the request. This method
     * returns a synthetic key for the provider file ID cache — the actual
     * file bytes are re-read and re-encoded on each request via the cache
     * lookup path in MCP.
     *
     * <p>Phase 1: returns a deterministic synthetic key derived from the
     * filename. The key is used as the cache key in
     * {@code anthropic_files.properties} with the local file path as value,
     * allowing MCP to detect when a file reference needs hydration.</p>
     *
     * @param localFilePath the absolute path of the file
     * @param apiKey        unused — Anthropic has no file storage API
     * @return a synthetic file key string
     */
    @Override
    public String uploadFile( Path localFilePath, String apiKey )
    {
        // Anthropic embeds files as base64 in the request body.
        // Return a synthetic key so MCP can track which files are "uploaded".
        return "anthropic://local/" + localFilePath.getFileName().toString();
    }

    /**
     * Anthropic has no file storage API — there is no file list to retrieve.
     * Returns an empty list.
     *
     * @param apiKey unused
     * @return an empty list
     */
    @Override
    public List<com.passkeysoft.digitalsalon.dto.ProviderFile> getFileList(
            String apiKey )
    {
        return List.of();
    }


    // =========================================================================
    // Private — model version predicate
    // =========================================================================

    /**
     * Returns true if the model supports extended thinking (reasoning blocks).
     * Thinking is available on Claude 3.5 Sonnet and newer, Claude 3.7 Sonnet
     * and newer. Claude Haiku and older Opus models do not support thinking.
     *
     * @param modelId the Claude model identifier
     * @return true if the model supports extended thinking
     */
    private boolean supportsThinking( String modelId )
    {
        if ( modelId == null ) return false;
        // claude-3-5-sonnet, claude-3-7-sonnet, claude-sonnet-4-x, claude-opus-4-x
        return modelId.contains( "sonnet-4" )
                || modelId.contains( "opus-4" )
                || modelId.contains( "3-7-sonnet" )
                || modelId.contains( "3-5-sonnet" );
    }


    // =========================================================================
    // Private — role projection
    // =========================================================================

    /**
     * Projects the Anthropic role for an Exchange.
     * AiResponsePart with matching modelId → assistant.
     * ToolCallPart → assistant.
     * Everything else → user.
     */
    private String projectRole( Exchange exchange, String targetModelId )
    {
        for ( Part part : exchange.parts )
        {
            if ( part instanceof AiResponsePart aiPart
                    && targetModelId.equals( aiPart.modelId ) )
                return "assistant";
            if ( part instanceof ToolCallPart )
                return "assistant";
        }
        return "user";
    }


    // =========================================================================
    // Private — block construction
    // =========================================================================

    /**
     * Translates the Parts of an Exchange into Anthropic content blocks.
     *
     * <p>Key behaviors:</p>
     * <ul>
     *   <li>{@link AiResponsePart}: if it carries a {@code thoughtSignature},
     *       a {@code thinking} block is prepended before the text block so
     *       that the model's prior reasoning state is preserved.</li>
     *   <li>{@link ToolCallPart}: becomes a {@code tool_use} block. The
     *       {@code toolCallId} is the Anthropic tool use ID.</li>
     *   <li>{@link ToolResultPart}: becomes a {@code tool_result} block.
     *       The {@code toolCallId} references the tool_use block's ID.</li>
     *   <li>{@link FileReferencePart}: becomes a {@code document} block with
     *       base64-encoded file bytes. {@code fileKey} is expected to contain
     *       the local file path — re-read and encoded here.</li>
     *   <li>{@link TextPart}: becomes a {@code text} block with attribution
     *       prefix.</li>
     * </ul>
     *
     * @param exchange      the Exchange to translate
     * @param targetModelId the model being invoked
     * @param thinking      true if the model supports extended thinking
     * @return list of ClaudeBlocks, possibly empty
     */
    private List<ClaudeBlock> buildBlocks( Exchange exchange,
                                           String   targetModelId,
                                           boolean  thinking )
    {
        List<ClaudeBlock> blocks = new ArrayList<>();

        for ( Part part : exchange.parts )
        {
            if ( part instanceof FileReferencePart fileRef )
            {
                // fileKey is the local file path for Anthropic —
                // read the bytes and encode as base64 document block.
                try
                {
                    byte[] bytes = java.nio.file.Files.readAllBytes(
                            Path.of( fileRef.fileKey ) );
                    String base64 = java.util.Base64.getEncoder()
                            .encodeToString( bytes );
                    blocks.add( ClaudeBlock.document( fileRef.mimeType, base64 ) );
                }
                catch ( java.io.IOException e )
                {
                    // File not readable — emit a text note rather than failing
                    blocks.add( ClaudeBlock.text(
                            "[File not available: " + fileRef.fileKey + "]" ) );
                }
            }
            else if ( part instanceof ToolCallPart toolCall )
            {
                Map<String, Object> args = extractArgs( toolCall.argumentsJson );
                blocks.add( ClaudeBlock.toolUse(
                        toolCall.toolCallId,
                        toolCall.toolName,
                        args ) );
            }
            else if ( part instanceof ToolResultPart toolResult )
            {
                blocks.add( ClaudeBlock.toolResult(
                        toolResult.toolCallId,
                        toolResult.resultJson ) );
            }
            else if ( part instanceof AiResponsePart aiPart
                    && targetModelId.equals( aiPart.modelId ) )
            {
                // Round-trip the thought signature as a thinking block
                // before the text block, so the model can continue its
                // reasoning chain.
                if ( thinking && aiPart.thoughtSignature != null )
                {
                    blocks.add( ClaudeBlock.thinking(
                            "", aiPart.thoughtSignature ) );
                }
                String attributed = aiPart.formatAttributionPrefix()
                        + " " + aiPart.text;
                blocks.add( ClaudeBlock.text( attributed ) );
            }
            else if ( part instanceof TextPart textPart )
            {
                String attributed = textPart.formatAttributionPrefix()
                        + " " + textPart.text;
                blocks.add( ClaudeBlock.text( attributed ) );
            }
        }

        return blocks;
    }


    // =========================================================================
    // Private — message collapsing
    // =========================================================================

    /**
     * Collapses consecutive same-role messages by merging their content
     * block lists. Unlike Gemini, there are no tool-pair adjacency
     * constraints to preserve — tool_use and tool_result blocks naturally
     * alternate roles (assistant / user).
     */
    private List<ClaudeMessage> collapseMessages( List<ClaudeMessage> raw )
    {
        List<ClaudeMessage> result = new ArrayList<>();

        for ( ClaudeMessage current : raw )
        {
            if ( result.isEmpty() )
            {
                result.add( new ClaudeMessage( current.role,
                        new ArrayList<>( current.content ) ) );
                continue;
            }

            ClaudeMessage last = result.get( result.size() - 1 );
            if ( last.role.equals( current.role ) )
            {
                last.content.addAll( current.content );
            }
            else
            {
                result.add( new ClaudeMessage( current.role,
                        new ArrayList<>( current.content ) ) );
            }
        }

        return result;
    }


    // =========================================================================
    // Private — tools
    // =========================================================================

    /**
     * Builds the Anthropic tools array from the provided tool definitions.
     * Unlike Gemini, only currently active tools are declared — no history
     * re-declaration required.
     *
     * @param toolDefinitions the tools available for this invocation
     * @return list of ClaudeTool; empty if no tools
     */
    private List<ClaudeTool> buildClaudeTools(
            List<ToolDefinition> toolDefinitions )
    {
        List<ClaudeTool> tools = new ArrayList<>();
        for ( ToolDefinition td : toolDefinitions )
        {
            if ( td.name == null || td.name.isBlank() ) continue;

            ClaudeTool tool = new ClaudeTool();
            tool.name        = td.name;
            tool.description = td.description;

            if ( td.schemaJson != null && !td.schemaJson.isBlank() )
            {
                try
                {
                    tool.inputSchema = MAPPER.readValue( td.schemaJson, Map.class );
                }
                catch ( Exception ignored ) { /* use null schema */ }
            }
            else
            {
                // Minimal schema — accepts any input
                tool.inputSchema = Map.of( "type", "object",
                                           "properties", Map.of() );
            }
            tools.add( tool );
        }
        return tools;
    }

    /**
     * Builds the Anthropic tool_choice object from GenerationConfig.
     */
    private ClaudeToolChoice buildToolChoice( GenerationConfig config )
    {
        return switch ( config.toolChoice )
        {
            case AUTO     -> new ClaudeToolChoice( "auto", null );
            case ANY      -> new ClaudeToolChoice( "any",  null );
            case NONE     -> new ClaudeToolChoice( "none", null );
            case SPECIFIC -> new ClaudeToolChoice( "tool",
                    config.toolChoiceName );
        };
    }


    // =========================================================================
    // Private — argument extraction (same as GeminiClient)
    // =========================================================================

    /**
     * Extracts the args map from a tool parameters JSON string.
     * If the JSON has the form {@code {"name":"...","args":{...}}}, returns
     * the value of the {@code "args"} key. Otherwise returns the whole map.
     */
    @SuppressWarnings( "unchecked" )
    private Map<String, Object> extractArgs( String json )
    {
        if ( json == null || json.isBlank() ) return Map.of();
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


    // =========================================================================
    // Private — error type mapping
    // =========================================================================

    /**
     * Maps Anthropic error type strings to our canonical failure reason codes.
     *
     * @param anthropicErrorType the error type from the Anthropic response
     * @return a canonical failure reason code
     */
    private String mapErrorType( String anthropicErrorType )
    {
        if ( anthropicErrorType == null ) return "INVALID_REQUEST";
        return switch ( anthropicErrorType )
        {
            case "authentication_error"  -> "NETWORK_ERROR";
            case "permission_error"      -> "NETWORK_ERROR";
            case "not_found_error"       -> "INVALID_REQUEST";
            case "rate_limit_error"      -> "NETWORK_ERROR";
            case "api_error"             -> "NETWORK_ERROR";
            case "overloaded_error"      -> "NETWORK_ERROR";
            case "invalid_request_error" -> "INVALID_REQUEST";
            default                      -> "INVALID_REQUEST";
        };
    }


    // =========================================================================
    // Private helpers
    // =========================================================================

    private static int nvl( Integer value )
    {
        return value != null ? value : 0;
    }
}
