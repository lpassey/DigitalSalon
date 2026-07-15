package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.svn.FileStore;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;


/**
 * AIClient implementation for the OpenAI Chat Completions API.
 *
 * <p>This client handles the Chat Completions API
 * ({@code POST /v1/chat/completions}), which covers GPT-class models
 * (e.g. {@code gpt-4o}, {@code gpt-4.1}) and is also the wire format
 * used by OpenRouter for all proxied models. The OpenAI Responses API
 * (o3, o4 reasoning models) is deferred to phase 2.</p>
 *
 * <h2>Chat Completions wire format</h2>
 * <p>The conversation is represented as a {@code messages[]} array. Each
 * message carries a {@code role} of {@code system}, {@code user},
 * {@code assistant}, or {@code tool}. The system instruction is the first
 * message with role {@code system}. All other providers in the Digital
 * Salon use similar alternating-turn structures, but OpenAI's field names
 * differ in key places from both Gemini and Anthropic.</p>
 *
 * <h2>Tool call IDs</h2>
 * <p>Unlike Gemini (which uses name-only tool matching), OpenAI Chat
 * Completions requires stable tool call IDs:</p>
 * <ul>
 *   <li>The model's tool call response carries an {@code id} field on each
 *       element of the {@code tool_calls[]} array in the {@code assistant}
 *       message.</li>
 *   <li>The matching tool result must be a {@code tool}-role message with a
 *       {@code tool_call_id} field whose value matches that {@code id}.</li>
 * </ul>
 * <p>{@link AIResponse#toolCallId} is populated from
 * {@code tool_calls[].id} in {@link AIClient#parseResponse}. The MCP persists this
 * in {@code ContributionRecord.toolCallId}, and {@code ContributionManager}
 * round-trips it via {@link ToolResultPart#toolCallId} when building the
 * next request.</p>
 *
 * <h2>Role projection</h2>
 * <ul>
 *   <li>{@link AiResponsePart} whose {@code modelId} matches the target
 *       → {@code assistant} role</li>
 *   <li>{@link ToolCallPart} whose {@code modelId} matches the target
 *       → {@code assistant} message with {@code tool_calls[]}</li>
 *   <li>{@link ToolResultPart} whose {@code toolCallId} matches an owned
 *       tool call → {@code tool}-role message with {@code tool_call_id}</li>
 *   <li>Everything else → {@code user} role</li>
 * </ul>
 *
 * <h2>Message collapse</h2>
 * <p>Consecutive {@code user}-role messages are merged into a single message
 * by concatenating their text content with a newline separator. This is
 * necessary because OpenAI rejects consecutive same-role messages (except
 * {@code tool}, which must remain distinct because each carries a unique
 * {@code tool_call_id}).</p>
 *
 * <h2>File references</h2>
 * <p>OpenAI Chat Completions accepts files as {@code image_url} content
 * blocks within a {@code user} message. The {@code fileKey} from
 * {@link FileReferencePart} (hydrated to a provider file ID by MCP before
 * {@code send()} is called) is embedded as the URL value. For non-image
 * files, the Files API file ID is the correct reference.</p>
 *
 * <h2>OpenRouter compatibility</h2>
 * <p>OpenRouter speaks this same Chat Completions wire format for all models
 * it proxies. Pointing this client at
 * {@code https://openrouter.ai/api/v1/chat/completions} with an OpenRouter
 * key is sufficient for empirical validation and multi-provider
 * experimentation without separate provider accounts. The endpoint is
 * externally configured via the model registry — it is never hardcoded
 * in this class (§4.20).</p>
 *
 * <h2>Empirical status</h2>
 * <p>Per §4.14, wire format details will be validated against real API
 * responses before this class is considered finalized. The response
 * wire-format classes are specified from documentation and will be extended
 * or corrected as real responses reveal their content.</p>
 */
public class OpenAiClient extends AIClient
{
    // =========================================================================
    // Wire-format inner classes — declared before fields and methods (§4.19)
    //
    // Package-private for test access. All multi-word JSON request field names
    // use snake_case via @JsonProperty (§4.16). Response field names may be
    // camelCase — @JsonAlias provides fallback deserialization (§4.17).
    // Null fields are excluded from serialization via @JsonInclude(NON_NULL).
    // =========================================================================


    // -------------------------------------------------------------------------
    // Request wire-format classes
    // -------------------------------------------------------------------------

    /**
     * Top-level Chat Completions API request body.
     * Wire format: {@code POST /v1/chat/completions}
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ChatCompletionsRequest
    {
        ChatCompletionsRequest() {}

        public String model;

        @JsonProperty("max_tokens")
        public Integer maxTokens;

        public List<ChatMessage> messages;
        public Double            temperature;

        @JsonProperty( "top_p" )
        public Double            topP;

        @JsonProperty( "stop" )
        public List<String>      stop;

        public List<ChatTool>    tools;

        @JsonProperty( "tool_choice" )
        public Object            toolChoice;
    }

    /**
     * A single message in the Chat Completions {@code messages} array.
     *
     * <p>The {@code role} field determines which other fields are populated:
     * <ul>
     *   <li>{@code system}: carries {@code content} as a plain string.</li>
     *   <li>{@code user}: carries {@code content} as a plain string or a
     *       list of content blocks (when a file reference is included).</li>
     *   <li>{@code assistant}: carries either {@code content} (text response)
     *       or {@code tool_calls} (tool call request), or both.</li>
     *   <li>{@code tool}: carries {@code content} (tool result string) and
     *       {@code tool_call_id} (reference to the originating call).</li>
     * </ul>
     * </p>
     *
     * <p>{@code content} is typed as {@code Object} to accommodate both a
     * plain {@code String} (the common case) and a
     * {@code List<ChatContentBlock>} (when file references are present in
     * a user message). Jackson serializes a {@code String} as a JSON string
     * and a {@code List} as a JSON array, which is the correct wire
     * behaviour for both cases.</p>
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ChatMessage
    {
        ChatMessage()
        {
        }

        public String role;

        @JsonInclude(JsonInclude.Include.ALWAYS)
        public Object content;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("tool_calls")
        public List<ChatToolCall> tool_calls;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("tool_call_id")
        public String tool_call_id;

        // Static factory helpers for clean message construction

        static ChatMessage system( String text )
        {
            ChatMessage msg = new ChatMessage();
            msg.role    = "system";
            msg.content = text;
            return msg;
        }

        static ChatMessage userText( String text )
        {
            ChatMessage msg = new ChatMessage();
            msg.role    = "user";
            msg.content = text;
            return msg;
        }

        static ChatMessage assistantText( String text )
        {
            ChatMessage msg = new ChatMessage();
            msg.role = "assistant";
            msg.content = text;
            return msg;
        }

        static ChatMessage assistantToolCalls( List<ChatToolCall> toolCalls )
        {
            ChatMessage msg = new ChatMessage();
            msg.role = "assistant";
            msg.content = null;
            msg.tool_calls = toolCalls;
            return msg;
        }

        static ChatMessage toolResult( String toolCallId, String resultContent )
        {
            ChatMessage msg = new ChatMessage();
            msg.role = "tool";
            msg.tool_call_id = toolCallId;
            msg.content = resultContent;
            return msg;
        }
    }

    /**
     * A single tool call in an {@code assistant} message's {@code tool_calls}
     * array.
     *
     * <p>The {@code id} field is stable and must be round-tripped as
     * {@code tool_call_id} in the corresponding {@code tool}-role message.
     * See class Javadoc for the full round-trip lifecycle.</p>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static class ChatToolCall
    {
        ChatToolCall() {}

        /** Unique tool call ID assigned by the model. */
        public String           id;

        /** Always {@code "function"} for function-type tool calls. */
        public String           type;

        public ChatFunctionCall function;

        ChatToolCall( String id, String functionName, String argumentsJson )
        {
            this.id = id;
            this.type = "function";
            this.function = new ChatFunctionCall( functionName, argumentsJson );
        }
    }

    /**
     * The function call details embedded in a {@link ChatToolCall}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static class ChatFunctionCall
    {
        ChatFunctionCall() {}

        public String name;

        /**
         * Function arguments as a JSON-encoded string. OpenAI represents
         * arguments as a JSON string rather than a parsed object.
         */
        public String arguments;

        ChatFunctionCall( String name, String arguments )
        {
            this.name = name;
            this.arguments = arguments;
        }
    }

    /**
     * A tool definition in the Chat Completions {@code tools} array.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static class ChatTool
    {
        ChatTool() {}

        /** Always {@code "function"} for function-type tools. */
        public String           type;

        public ChatToolFunction function;

        ChatTool( String name, String description, Map<String, Object> parameters )
        {
            this.type     = "function";
            this.function = new ChatToolFunction( name, description, parameters );
        }
    }

    /**
     * The function definition embedded in a {@link ChatTool}.
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ChatToolFunction
    {
        ChatToolFunction() {}

        public String              name;
        public String              description;
        public Map<String, Object> parameters;

        ChatToolFunction( String name, String description,
                          Map<String, Object> parameters )
        {
            this.name        = name;
            this.description = description;
            this.parameters  = parameters;
        }
    }

    /**
     * A content block in a {@code user} message that contains a file
     * reference. Used when a user message includes a file attachment
     * alongside or instead of plain text.
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ChatContentBlock
    {
        ChatContentBlock() {}

        /** Block type: {@code "text"} or {@code "image_url"}. */
        public String      type;

        /** For {@code type=text}: the text content. */
        public String      text;

        @JsonProperty( "image_url" )
        public ChatImageUrl imageUrl;

        static ChatContentBlock text( String text )
        {
            ChatContentBlock block = new ChatContentBlock();
            block.type = "text";
            block.text = text;
            return block;
        }

        static ChatContentBlock imageUrl( String url )
        {
            ChatContentBlock block = new ChatContentBlock();
            block.type     = "image_url";
            block.imageUrl = new ChatImageUrl( url );
            return block;
        }
    }

    /**
     * An image URL reference in a {@link ChatContentBlock}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static class ChatImageUrl
    {
        ChatImageUrl()
        {
        }

        public String url;

        ChatImageUrl( String url )
        {
            this.url = url;
        }
    }


    // -------------------------------------------------------------------------
    // Response wire-format classes
    //
    // Specified from OpenAI documentation. Will be corrected empirically
    // against real API responses per §4.14.
    // -------------------------------------------------------------------------

    /**
     * Top-level Chat Completions API response body.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ChatCompletionsResponse
    {
        ChatCompletionsResponse()
        {
        }

        /**
         * Unique completion ID, e.g. {@code "chatcmpl-abc123"}.
         */
        public String id;

        /**
         * Always {@code "chat.completion"} for successful responses.
         */
        public String object;

        /**
         * The model that generated this response.
         */
        public String model;

        /**
         * One or more response candidates. We use only {@code choices[0]}.
         */
        public List<ChatChoice> choices;

        public ChatUsage usage;
    }

    /**
     * A single choice (candidate) in the Chat Completions response.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ChatChoice
    {
        ChatChoice()
        {
        }

        public int index;
        public ChatMessage message;

        /**
         * Reason the model stopped generating. Typical values:
         * {@code "stop"}, {@code "tool_calls"}, {@code "length"},
         * {@code "content_filter"}.
         */
        @JsonProperty("finish_reason")
        @JsonAlias("finishReason")
        public String finishReason;
    }

    /**
     * Token usage metadata from a Chat Completions response.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ChatUsage
    {
        ChatUsage()
        {
        }

        @JsonProperty("prompt_tokens")
        @JsonAlias("promptTokens")
        public Integer promptTokens;

        @JsonProperty("completion_tokens")
        @JsonAlias("completionTokens")
        public Integer completionTokens;

        @JsonProperty("total_tokens")
        @JsonAlias("totalTokens")
        public Integer totalTokens;
    }


    // -------------------------------------------------------------------------
    // PHASE 2 — Responses API request wire-format classes (commented out)
    //
    // The Responses API is used for OpenAI reasoning models (o3, o4).
    // Deferred pending empirical validation. Retained here for review.
    // -------------------------------------------------------------------------

//    /**
//     * Top-level Responses API request body.
//     * Wire format: POST /v1/responses
//     */
//    @JsonInclude( JsonInclude.Include.NON_NULL )
//    static class ResponsesApiRequest
//    {
//        ResponsesApiRequest() {}
//
//        public String                    model;
//        public List<ResponsesInputItem>  input;
//
//        /**
//         * Chains server-side reasoning state from a prior invocation.
//         * The value is the {@code id} from the previous Responses API
//         * response. When present, the model continues its prior reasoning
//         * chain across turns.
//         */
//        @JsonProperty( "previous_response_id" )
//        public String                    previousResponseId;
//
//        @JsonProperty( "max_output_tokens" )
//        public Integer                   maxOutputTokens;
//
//        public List<ResponsesTool>       tools;
//
//        @JsonProperty( "tool_choice" )
//        public Object                    toolChoice;
//
//        public Double                    temperature;
//
//        @JsonProperty( "top_p" )
//        public Double                    topP;
//    }

//    /**
//     * A single item in the Responses API {@code input} array.
//     *
//     * Item types:
//     *   "message"              — conversation message with role and content
//     *   "function_call"        — tool call from the model (assistant output)
//     *   "function_call_output" — tool result from the client
//     *
//     * Note: call_id on the wire (not tool_call_id as in Chat Completions).
//     */
//    @JsonInclude( JsonInclude.Include.NON_NULL )
//    static class ResponsesInputItem
//    {
//        ResponsesInputItem() {}
//
//        public String  type;
//        public String  role;
//        public Object  content;
//
//        @JsonProperty( "call_id" )
//        public String  callId;
//
//        public String  name;
//        public String  arguments;
//        public String  output;
//
//        static ResponsesInputItem userMessage( Object content )
//        {
//            ResponsesInputItem item = new ResponsesInputItem();
//            item.type    = "message";
//            item.role    = "user";
//            item.content = content;
//            return item;
//        }
//
//        static ResponsesInputItem assistantMessage( String text )
//        {
//            ResponsesInputItem item = new ResponsesInputItem();
//            item.type    = "message";
//            item.role    = "assistant";
//            item.content = text;
//            return item;
//        }
//
//        static ResponsesInputItem functionCall( String callId, String name,
//                                                String argumentsJson )
//        {
//            ResponsesInputItem item = new ResponsesInputItem();
//            item.type      = "function_call";
//            item.callId    = callId;
//            item.name      = name;
//            item.arguments = argumentsJson;
//            return item;
//        }
//
//        static ResponsesInputItem functionCallOutput( String callId, String output )
//        {
//            ResponsesInputItem item = new ResponsesInputItem();
//            item.type   = "function_call_output";
//            item.callId = callId;
//            item.output = output;
//            return item;
//        }
//    }

//    /**
//     * A tool definition in the Responses API {@code tools} array.
//     */
//    @JsonInclude( JsonInclude.Include.NON_NULL )
//    static class ResponsesTool
//    {
//        ResponsesTool() {}
//
//        public String              type;
//        public String              name;
//        public String              description;
//        public Map<String, Object> parameters;
//
//        ResponsesTool( String name, String description,
//                       Map<String, Object> parameters )
//        {
//            this.type        = "function";
//            this.name        = name;
//            this.description = description;
//            this.parameters  = parameters;
//        }
//    }


    // -------------------------------------------------------------------------
    // PHASE 2 — Responses API response wire-format classes (commented out)
    // -------------------------------------------------------------------------

//    /**
//     * Top-level Responses API response body.
//     */
//    @JsonIgnoreProperties( ignoreUnknown = true )
//    static class ResponsesApiResponse
//    {
//        ResponsesApiResponse() {}
//
//        /**
//         * Unique response ID — used as {@code previous_response_id} in the
//         * next request to chain server-side reasoning state.
//         */
//        public String                    id;
//        public String                    object;
//        public String                    model;
//        public List<ResponsesOutputItem> output;
//        public ResponsesUsage            usage;
//
//        @JsonProperty( "stop_reason" )
//        @JsonAlias( "stopReason" )
//        public String                    stopReason;
//    }

//    /**
//     * A single output item in the Responses API response.
//     *
//     * Item types:
//     *   "message"       — text response; content is List<ResponsesContentBlock>
//     *   "function_call" — tool call; carries call_id, name, arguments
//     *   "reasoning"     — internal reasoning steps (opaque, not consumed)
//     */
//    @JsonIgnoreProperties( ignoreUnknown = true )
//    static class ResponsesOutputItem
//    {
//        ResponsesOutputItem() {}
//
//        public String                      type;
//        public List<ResponsesContentBlock> content;
//
//        @JsonProperty( "call_id" )
//        @JsonAlias( "callId" )
//        public String                      callId;
//
//        public String                      name;
//        public String                      arguments;
//        public String                      role;
//    }

//    /**
//     * A content block within a Responses API message output item.
//     */
//    @JsonIgnoreProperties( ignoreUnknown = true )
//    static class ResponsesContentBlock
//    {
//        ResponsesContentBlock() {}
//
//        /** Block type: "output_text" for text content. */
//        public String type;
//        public String text;
//    }

//    /**
//     * Token usage metadata from a Responses API response.
//     */
//    @JsonIgnoreProperties( ignoreUnknown = true )
//    static class ResponsesUsage
//    {
//        ResponsesUsage() {}
//
//        @JsonProperty( "input_tokens" )
//        @JsonAlias( "inputTokens" )
//        public Integer inputTokens;
//
//        @JsonProperty( "output_tokens" )
//        @JsonAlias( "outputTokens" )
//        public Integer outputTokens;
//    }


    // -------------------------------------------------------------------------
    // Shared error response — same shape for all non-200 responses
    // -------------------------------------------------------------------------

    /**
     * OpenAI error response body. Returned for all non-200 HTTP responses.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OpenAiErrorResponse
    {
        OpenAiErrorResponse()
        {
        }

        public OpenAiError error;
    }

    /**
     * The error detail object within an {@link OpenAiErrorResponse}.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OpenAiError
    {
        OpenAiError()
        {
        }

        public String message;
        public String type;
        public String code;
    }


    // =========================================================================
    // Constants
    // =========================================================================

    /**
     * Default Chat Completions endpoint. May be overridden at the model
     * registry level — e.g. to point at OpenRouter instead of OpenAI
     * directly. Never hardcoded in call sites (§4.20).
     */
    static final String CHAT_COMPLETIONS_ENDPOINT =
            "https://api.openai.com/v1/chat/completions";

    // PHASE 2: Responses API endpoint
    static final String RESPONSES_API_ENDPOINT =
            "https://api.openai.com/v1/responses";

    /**
     * Files API endpoint for upload and list operations.
     */
    static final String OPENAI_FILES_ENDPOINT =
            "https://api.openai.com/v1/files";

    private static final int DEFAULT_MAX_TOKENS = 8192;

    /**
     * Boundary string for multipart/form-data file upload requests.
     * Must be unique and must not appear in any uploaded file content.
     */
    private static final String MULTIPART_BOUNDARY = "DigitalSalonBoundary42";


    // =========================================================================
    // Constructors
    // =========================================================================

    /**
     * Production constructor.
     */
    public OpenAiClient( HttpClient httpClient, Path programDataDirectory,
            String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );
    }


    // =========================================================================
    // AIClient abstract method implementations
    // =========================================================================

    /**
     * Returns the Chat Completions endpoint URL.
     *
     * <p>Unlike Gemini, OpenAI does not embed the API key in the URL —
     * the key travels in the {@code Authorization: Bearer} header.</p>
     *
     * <p>PHASE 2: When Responses API support is added, this method will
     * branch on {@code isResponsesApiModel(modelId)} to return either
     * {@code CHAT_COMPLETIONS_ENDPOINT} or {@code RESPONSES_API_ENDPOINT}.</p>
     *
     * @param modelId the model identifier (currently unused in URL construction)
     * @param apiKey  the API key (currently unused in URL construction)
     * @return the Chat Completions endpoint URL string
     */
    @Override
    protected String getEndpointUrl( String modelId, String apiKey )
    {
//        return CHAT_COMPLETIONS_ENDPOINT;

//         PHASE 2: route reasoning models to the Responses API
        if (isResponsesApiModel( modelId ))
        {
            return RESPONSES_API_ENDPOINT;
        }
        return CHAT_COMPLETIONS_ENDPOINT;
    }

    /**
     * Builds the Chat Completions JSON request body from a canonical
     * {@link AIRequest} and {@link GenerationConfig}.
     *
     * <p>Role projection rules:</p>
     * <ul>
     *   <li>{@link AiResponsePart} with matching {@code modelId}
     *       → {@code assistant} message</li>
     *   <li>{@link ToolCallPart} with matching {@code modelId}
     *       → {@code assistant} message with {@code tool_calls[]}</li>
     *   <li>{@link ToolResultPart} whose {@code toolCallId} is in the
     *       owned set → {@code tool}-role message with
     *       {@code tool_call_id}</li>
     *   <li>Everything else → {@code user} message</li>
     * </ul>
     *
     * <p>The system instruction, if present, is prepended as the first
     * {@code system}-role message.</p>
     *
     * <p>Consecutive {@code user}-role messages are merged by
     * {@link #collapseMessages} to satisfy the Chat Completions
     * alternation constraint.</p>
     *
     * @param aiRequest        the canonical, fully hydrated request
     * @param generationConfig the generation parameters for this invocation
     * @param modelId          the OpenAI model to invoke
     * @param apiKey           unused here — key travels in the header
     * @return the JSON request body string
     */
    @Override
    protected String buildRequestBody( AIRequest aiRequest,
            GenerationConfig generationConfig,
            String modelId,
            int modelParticipantId,
            String           apiKey,
            FileStore fileStore  )
    {
        // Compute which tool call IDs are owned by the target model.
        // Owned tool calls are emitted as structured tool_calls / tool
        // messages. Foreign-model tool calls are flattened to user-role
        // text, preventing phantom tool activity from being attributed to
        // the target model.
        java.util.Set<String> ownedToolCallIds =
                computeOwnedToolCallIds( aiRequest, modelParticipantId );

        List<ChatMessage> rawMessages = new ArrayList<>();

        // System instruction is the first message, before all turns.
//        if (aiRequest.systemInstruction != null
//                && !aiRequest.systemInstruction.isBlank())
        {
            rawMessages.add( ChatMessage.system( DEFAULT_SYSTEM_INSTRUCTION ) );
        }

        for (Exchange exchange : aiRequest.exchanges)
        {
            rawMessages.addAll(
                    buildChatMessages( exchange, modelParticipantId, ownedToolCallIds ) );
        }

        List<ChatMessage> messages = collapseMessages( rawMessages );
        ensureFirstNonSystemIsUser( messages );

        ChatCompletionsRequest request = new ChatCompletionsRequest();
        request.model = modelId;
        request.maxTokens = resolveMaxTokens( generationConfig );
        request.messages = messages;
        request.temperature = generationConfig != null
                              ? generationConfig.temperature : null;
        request.topP = generationConfig != null
                       ? generationConfig.topP : null;
        request.stop = generationConfig != null
                       ? generationConfig.stopSequences : null;

        if (generationConfig.tools != null && !generationConfig.tools.isEmpty())
        {
            request.tools = buildChatTools( generationConfig.tools );
        }

        if (generationConfig != null && generationConfig.toolChoice != null)
        {
            request.toolChoice = buildToolChoice( generationConfig );
        }

        return toJson( request );
    }

    /**
     * Parses the Chat Completions JSON response body into a canonical
     * {@link AIResponse}.
     *
     * <p>The error response shape is checked first — OpenAI returns error
     * JSON with an {@code error} top-level field for non-200 responses.
     * If an error is present, a failure {@link AIResponse} is returned
     * immediately.</p>
     *
     * <p>Tool calls are extracted from
     * {@code choices[0].message.tool_calls[]} with the {@code id} field
     * stored as {@link AIResponse#toolCallId}. Text is
     * extracted from {@code choices[0].message.content}.</p>
     *
     * @param httpResponse the raw HttpResponse from OpenAI
     * @param modelId         the model that produced this response
     * @return a canonical AIResponse; never null
     */
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelId, FileStore fileStore )
    {
        String rawResponseBody = httpResponse.body();   // the raw JSON string from OpenAI
        try
        {
            // Check for error response first. OpenAI returns errors with
            // an "error" top-level field regardless of HTTP status.
            OpenAiErrorResponse errorCheck =
                    fromJson( rawResponseBody, OpenAiErrorResponse.class );
            if (errorCheck != null
                    && errorCheck.error != null
                    && errorCheck.error.message != null)
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        mapErrorCode( errorCheck.error.code,
                                errorCheck.error.type ),
                        errorCheck.error.message, responseId() ),
                null ));
            }

            ChatCompletionsResponse response =
                    fromJson( rawResponseBody, ChatCompletionsResponse.class );

            if ( response == null )
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "PARSE_ERROR",
                        "Failed to deserialize Chat Completions response", responseId() ),
                null ));
            }

            if (response.choices == null || response.choices.isEmpty())
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Response contained no choices: " + rawResponseBody, responseId() ),
                null ));
            }

            ChatChoice choice = response.choices.getFirst();

            if ("content_filter".equals( choice.finishReason ))
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "SAFETY_BLOCK",
                        "Response blocked by content filter.", responseId() ),
                null ));
            }

            ChatMessage message = choice.message;
            if (message == null)
            {
                return List.of( new AIResponsePair(
                        AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Choice contained no message.", responseId() ),
                null ));
            }

            String toolCallId   = null;
            String toolName     = null;
            String argumentsJson = null;
            String responseText  = null;

            if ( message.tool_calls != null && !message.tool_calls.isEmpty() )
            {
                // Only the first tool call per response — per design, one tool
                // call per MCP loop iteration.
                ChatToolCall tc = message.tool_calls.getFirst();
                if ( tc.function != null && tc.function.name != null )
                {
                    toolCallId    = tc.id;
                    toolName      = tc.function.name;
                    argumentsJson = tc.function.arguments;
                }
            }

            if ( message.content instanceof String text && !text.isBlank() )
                responseText = text;

            // Chat Completions does not produce thought signatures or
            // grounding metadata. cachedTokens is always 0 — OpenAI's
            // prompt caching is automatic and not reported separately
            // in the standard usage object.

            int inputTokens  = 0;
            int outputTokens = 0;
            if ( response.usage != null )
            {
                inputTokens  = nvl( response.usage.promptTokens );
                outputTokens = nvl( response.usage.completionTokens );
            }

            if ( null != toolName )
            {
                return List.of( new AIResponsePair( AIResponse.forToolCalls( modelParticipantId, modelId,
                        toolCallId, toolName, argumentsJson, responseText,
                        null,        /* thoughtSignature — not applicable */
                        response.id,
                        inputTokens, outputTokens, 0 ),
                null ));
            }

            return List.of( new AIResponsePair( AIResponse.forText( modelParticipantId, modelId, responseText,
                    null,        /* thoughtSignature — not applicable */
                    response.id,
                    inputTokens, outputTokens, 0 ),
            null ));

        }
        catch (Exception exception)
        {
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "PARSE_ERROR",
                    "Exception parsing Chat Completions response: "
                            + exception.getMessage(), responseId() ),
            null ));
        }
    }

    /**
     * Builds the HTTP request with OpenAI-specific headers.
     *
     * <p>OpenAI uses {@code Authorization: Bearer {apiKey}} — different from
     * Anthropic's custom {@code x-api-key} header and from Gemini's
     * URL query parameter.</p>
     */
    @Override
    protected HttpRequest buildHttpRequest( String requestBody,
            String modelId,
            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( java.net.URI.create( getEndpointUrl( modelId, apiKey ) ) )
                .header( "Content-Type", "application/json" )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

    /**
     * Uploads a file to the OpenAI Files API and returns the file ID.
     *
     * <p>Uses a {@code multipart/form-data} POST to {@code /v1/files}. The
     * {@code purpose} field is set to {@code "assistants"}, which is the
     * correct purpose for files used in document analysis and tool calls.
     * The response JSON contains a top-level {@code id} field — e.g.,
     * {@code "file-abc123"} — which is returned as the provider file
     * reference and stored in the MCP's file ID cache.</p>
     *
     * @param fileName the absolute path of the file to upload
     * @param apiKey        the OpenAI API key
     * @return the OpenAI file ID string, e.g. {@code "file-abc123"}
     * @throws ProviderFileException if the upload fails
     */
    @Override
    public String uploadFile( byte[] contents, String fileName, String apiKey ) throws ProviderFileException
    {
        String mimeType = MimeTypeDetector.getMimeType( contents, fileName );

        // Build multipart/form-data body manually — HttpClient has no
        // built-in multipart support.
        // Body structure:
        //   --boundary
        //   Content-Disposition: form-data; name="purpose"
        //
        //   assistants
        //   --boundary
        //   Content-Disposition: form-data; name="file"; filename="..."
        //   Content-Type: {mimeType}
        //
        //   {file bytes}
        //   --boundary--
        String crlf = "\r\n";

        StringBuilder headerBuilder = new StringBuilder();
        headerBuilder.append( "--" ).append( MULTIPART_BOUNDARY ).append( crlf );
        headerBuilder.append( "Content-Disposition: form-data; name=\"purpose\"" )
                .append( crlf ).append( crlf );
        headerBuilder.append( "assistants" ).append( crlf );
        headerBuilder.append( "--" ).append( MULTIPART_BOUNDARY ).append( crlf );
        headerBuilder.append( "Content-Disposition: form-data; name=\"file\"; " )
                .append( "filename=\"" ).append( fileName ).append( "\"" )
                .append( crlf );
        headerBuilder.append( "Content-Type: " ).append( mimeType )
                .append( crlf ).append( crlf );

        String footer = crlf + "--" + MULTIPART_BOUNDARY + "--" + crlf;

        byte[] headerBytes = headerBuilder.toString()
                .getBytes( java.nio.charset.StandardCharsets.UTF_8 );
        byte[] footerBytes = footer
                .getBytes( java.nio.charset.StandardCharsets.UTF_8 );

        byte[] body = new byte[
                headerBytes.length + contents.length + footerBytes.length];
        System.arraycopy( headerBytes, 0, body, 0,
                headerBytes.length );
        System.arraycopy( contents, 0, body, headerBytes.length,
                contents.length );
        System.arraycopy( footerBytes, 0, body, headerBytes.length + contents.length,
                footerBytes.length );

        HttpRequest request = HttpRequest.newBuilder()
                .uri( java.net.URI.create( OPENAI_FILES_ENDPOINT ) )
                .header( "Content-Type",
                        "multipart/form-data; boundary=" + MULTIPART_BOUNDARY )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( Duration.ofSeconds( 300 ) )
                .POST( HttpRequest.BodyPublishers.ofByteArray( body ) )
                .build();

        HttpResponse<String> response;
        try
        {
            response = httpClient.send( request,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch (Exception e)
        {
            throw new ProviderFileException(
                    "uploadFile: HTTP request failed for " + fileName
                            + ": " + e.getMessage(), e );
        }

        String responseBody = response.body();
        if (response.statusCode() != 200)
        {
            throw new ProviderFileException(
                    "uploadFile: Files API returned HTTP "
                            + response.statusCode() + " for " + fileName
                            + ": " + responseBody );
        }

        try
        {
            @SuppressWarnings("unchecked")
            Map<String, Object> responseMap =
                    MAPPER.readValue( responseBody, Map.class );

            Object id = responseMap.get( "id" );
            if (id instanceof String fileId)
            {
                return fileId;
            }

            throw new ProviderFileException(
                    "uploadFile: response missing id field for "
                            + fileName + ": " + responseBody );
        }
        catch (com.fasterxml.jackson.core.JsonProcessingException e)
        {
            throw new ProviderFileException(
                    "uploadFile: failed to parse upload response for "
                            + fileName + ": " + e.getMessage(), e );
        }
    }

    /**
     * Returns all files currently stored on the OpenAI Files API.
     *
     * <p>The OpenAI Files API returns all files in a single response — there
     * is no pagination token. If the account has many files the response
     * may be large, but this is the documented API behaviour.</p>
     *
     * <p>Response JSON shape:
     * <pre>
     * {
     *   "object": "list",
     *   "data": [
     *     { "id": "file-abc123", "filename": "paper.pdf",
     *       "purpose": "assistants", "created_at": 1234567890 },
     *     ...
     *   ]
     * }
     * </pre>
     * </p>
     *
     * @param apiKey the OpenAI API key
     * @return list of all {@link ProviderFile} descriptors; never null,
     * may be empty
     * @throws RuntimeException if the request fails
     */
    @Override
    public List<ProviderFile> getFileList( String apiKey )
            throws ProviderFileException
    {
        HttpRequest request = HttpRequest.newBuilder()
                .uri( java.net.URI.create( OPENAI_FILES_ENDPOINT ) )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( Duration.ofSeconds( 30 ) )
                .GET()
                .build();

        HttpResponse<String> response;
        try
        {
            response = httpClient.send( request,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch (Exception e)
        {
            throw new ProviderFileException(
                    "getFileList: request failed: " + e.getMessage(), e );
        }

        String body = response.body();
        if (response.statusCode() != 200)
        {
            throw new ProviderFileException(
                    "getFileList: Files API returned HTTP "
                            + response.statusCode() + ": " + body );
        }

        try
        {
            @SuppressWarnings("unchecked")
            Map<String, Object> responseMap =
                    MAPPER.readValue( body, Map.class );

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> data =
                    (List<Map<String, Object>>) responseMap.get( "data" );

            List<ProviderFile> files = new ArrayList<>();
            if (data != null)
            {
                for (Map<String, Object> file : data)
                {
                    String id = stringField( file, "id" );
                    String filename = stringField( file, "filename" );
                    String purpose = stringField( file, "purpose" );

                    if (id != null && filename != null)
                    {
                        // OpenAI files have no separate URI — the id is the
                        // reference. Expiry is not documented on the Files API.
                        files.add( new ProviderFile(
                                id,        // uri
                                filename,  // displayName
                                id,        // name (same as uri for OpenAI)
                                purpose,   // mimeType field carries purpose
                                null       // expirationTime — not applicable
                        ) );
                    }
                }
            }
            return Collections.unmodifiableList( files );
        }
        catch (JsonProcessingException e)
        {
            throw new ProviderFileException(
                    "getFileList: failed to parse response: "
                            + e.getMessage(), e );
        }
    }

    @Override
    public void deleteFile( String fileReference, String apiKey )
    {

    }

    // =========================================================================
    // Private — API selection predicate
    // =========================================================================

    /**
     * Returns true if the model should use the Responses API rather than the
     * Chat Completions API.
     *
     * <p>OpenAI reasoning models (o3, o4 family) use the Responses API and
     * support server-side reasoning state via {@code previous_response_id}.
     * All GPT-class models use the Chat Completions API.</p>
     *
     * <p>This predicate must be updated empirically as OpenAI releases new
     * model families. Per §4.13, documentation is advisory — validate against
     * actual API behavior.</p>
     *
     * @param modelId the OpenAI model identifier
     * @return true for Responses API models, false for Chat Completions models
     */
    boolean isResponsesApiModel( String modelId )
    {
        if (modelId == null) return false;
        return modelId.startsWith( "o3" )
                || modelId.startsWith( "o4" );
    }


    // =========================================================================
    // Private — tool ownership
    // =========================================================================

    /**
     * Returns the set of tool call IDs owned by the target model.
     *
     * <p>A tool call is owned if its {@link Part#participantId} matches
     * the target model. Owned tool calls are emitted as structured
     * {@code tool_calls} / {@code tool} message pairs. Foreign-model tool
     * calls are flattened to descriptive text in user-role messages,
     * preventing phantom tool activity from being attributed to the target.
     * This is the same ownership model used by {@code GeminiClient}.</p>
     *
     * <p>Note: this requires {@code modelId} to be populated on
     * {@link ToolCallPart}, which {@code ContributionManager.buildRequest()}
     * does from {@code ContributionRecord.modelId}. See §4.10.</p>
     *
     * @param aiRequest     the canonical request being translated
     * @param targetModelId the model being invoked
     * @return an unmodifiable set of owned tool call IDs; never null
     */
    private java.util.Set<String> computeOwnedToolCallIds( AIRequest aiRequest,
            int targetModelId )
    {
        java.util.Set<String> owned = new java.util.HashSet<>();
        for (Exchange exchange : aiRequest.exchanges)
        {
            for (Part part : exchange.parts)
            {
                if (part instanceof ToolCallPart tcp
                        && tcp.toolCallId != null
                        && targetModelId == tcp.participantId )
                {
                    owned.add( tcp.toolCallId );
                }
            }
        }
        return Collections.unmodifiableSet( owned );
    }


    // =========================================================================
    // Private — message construction
    // =========================================================================

    /**
     * Translates an Exchange into one or more {@link ChatMessage}s.
     *
     * <p>Each Part type maps to a specific message shape. Foreign-model
     * tool calls and results (whose tool call IDs are not in
     * {@code ownedToolCallIds}) are flattened to descriptive text in
     * user-role messages rather than emitted as structured tool call pairs.
     * This prevents the target model from being falsely attributed with
     * tool activity it did not originate.</p>
     */
    private List<ChatMessage> buildChatMessages( Exchange exchange,
            int targetModelId,
            Set<String> ownedToolCallIds )
    {
        List<ChatMessage> messages = new ArrayList<>();

        for (Part part : exchange.parts)
        {
            if (part instanceof FileReferencePart fileRef)
            {
                // File as image_url content block in a user message.
                // fileKey is the provider file ID (hydrated by MCP).
                List<ChatContentBlock> blocks = new ArrayList<>();
                blocks.add( ChatContentBlock.imageUrl( fileRef.remoteKey ) );
                ChatMessage msg = new ChatMessage();
                msg.role = "user";
                msg.content = blocks;
                messages.add( msg );
            }
            else if (part instanceof ToolCallPart toolCall)
            {
                if (toolCall.toolCallId != null
                        && ownedToolCallIds.contains( toolCall.toolCallId ))
                {
                    // Owned tool call — emit as assistant message with tool_calls.
                    Map<String, Object> args = extractArgs( toolCall.argumentsJson );
                    messages.add( ChatMessage.assistantToolCalls(
                            List.of( new ChatToolCall(
                                    toolCall.toolCallId,
                                    toolCall.toolName,
                                    toJson( args ) ) ) ) );
                }
                else
                {
                    // Foreign-model tool call — flatten to attributed text.
                    messages.add( ChatMessage.userText(
                            flattenToolCallToText( toolCall ) ) );
                }
            }
            else if (part instanceof ToolResultPart toolResult)
            {
                if (toolResult.toolCallId != null
                        && ownedToolCallIds.contains( toolResult.toolCallId ))
                {
                    // Result for an owned call — emit as tool-role message.
                    messages.add( ChatMessage.toolResult(
                            toolResult.toolCallId,
                            toolResult.resultJson ) );
                }
                else
                {
                    // Result for a foreign-model call — flatten to text.
                    messages.add( ChatMessage.userText(
                            flattenToolResultToText( toolResult ) ) );
                }
            }
            else if (part instanceof AiResponsePart aiPart
                    && targetModelId == aiPart.modelId )
            {
                // This model's own prior response — assistant message.
                messages.add( ChatMessage.assistantText(
                        formatAsMessage( part ) ) );
            }
            else if (part instanceof TextPart textPart)
            {
                // Human or other-model text — user message.
                messages.add( ChatMessage.userText(
                        formatAsMessage( part ) ) );
            }
        }

        return messages;
    }

    /**
     * Collapses consecutive same-role messages by merging their text content.
     *
     * <p>{@code tool}-role messages are never collapsed — each carries a
     * distinct {@code tool_call_id} and must remain a separate message.
     * {@code assistant} messages carrying {@code tool_calls} are also never
     * merged — the tool call IDs on each must remain distinct and
     * unambiguous.</p>
     *
     * <p>Consecutive {@code user}-role plain text messages are merged with
     * a newline separator. Non-string content (e.g. file content blocks)
     * is kept as a separate message.</p>
     */
    private List<ChatMessage> collapseMessages( List<ChatMessage> raw )
    {
        List<ChatMessage> result = new ArrayList<>();

        for (ChatMessage current : raw)
        {
            if (result.isEmpty())
            {
                result.add( shallowCopy( current ) );
                continue;
            }

            ChatMessage last = result.getLast();

            // Never collapse tool messages or assistant messages with
            // tool_calls — both kinds must remain structurally distinct.
            boolean lastIsSpecial = "tool".equals( last.role )
                    || (last.tool_calls != null && !last.tool_calls.isEmpty());
            boolean currentIsSpecial = "tool".equals( current.role )
                    || (current.tool_calls != null && !current.tool_calls.isEmpty());

            if (lastIsSpecial || currentIsSpecial)
            {
                result.add( shallowCopy( current ) );
                continue;
            }

            if (last.role.equals( current.role )
                    && last.content instanceof String lastText
                    && current.content instanceof String currentText)
            {
                // Same role, both plain text — merge.
                last.content = lastText + "\n" + currentText;
            }
            else
            {
                result.add( shallowCopy( current ) );
            }
        }

        return result;
    }

    /**
     * Ensures the first non-system message in the list is a {@code user}
     * message. If it is an {@code assistant} message, a synthetic user
     * message is prepended immediately before it to satisfy the Chat
     * Completions constraint that conversations must begin with a user turn.
     */
    private void ensureFirstNonSystemIsUser( List<ChatMessage> messages )
    {
        for (int i = 0; i < messages.size(); i++)
        {
            String role = messages.get( i ).role;
            if ("system".equals( role ))
            {
                continue;
            }

            if ("assistant".equals( role ))
            {
                messages.add( i, ChatMessage.userText(
                        "[System: conversation history begins with "
                                + "assistant turn]" ) );
            }
            return;
        }

        // All messages were system messages or the list was empty.
        messages.add( ChatMessage.userText( "[System: empty conversation]" ) );
    }


    // =========================================================================
    // Private — tool definitions and choice
    // =========================================================================

    /**
     * Builds the Chat Completions {@code tools} array from the provided
     * tool definitions.
     *
     * <p>Unlike Gemini, Chat Completions does not require re-declaring tools
     * that appear only in conversation history — only the tools available for
     * the current turn need to be declared. The {@code tools} array here
     * comes from {@code AIRequest.tools}, which the MCP populates from the
     * active tool registry for this invocation.</p>
     */
    private List<ChatTool> buildChatTools( List<ToolDefinition> toolDefinitions )
    {
        List<ChatTool> tools = new ArrayList<>();
        for (ToolDefinition td : toolDefinitions)
        {
            if (td.name == null || td.name.isBlank()) continue;

            // Translate InputSchema to the Chat Completions wire-format
            // parameters map:
            // { "type": "object",
            //   "properties": { "path": { "type": "string",
            //                             "description": "..." } },
            //   "required": [ "path" ] }
            Map<String, Object> parameters;
            if ( td.arguments != null )
            {
                parameters = new LinkedHashMap<>();
                parameters.put( "type", "object" );

                if (   td.arguments.parameters != null
                        && !td.arguments.parameters.isEmpty() )
                {
                    Map<String, Object> properties = new LinkedHashMap<>();
                    for ( Map.Entry<String, ToolDefinition.InputSchema.ParameterDescriptor>
                            entry : td.arguments.parameters.entrySet() )
                    {
                        Map<String, String> propDef = new LinkedHashMap<>();
                        propDef.put( "type", entry.getValue().type );
                        if (   entry.getValue().description != null
                                && !entry.getValue().description.isBlank() )
                            propDef.put( "description", entry.getValue().description );
                        properties.put( entry.getKey(), propDef );
                    }
                    parameters.put( "properties", properties );
                }

                if (   td.arguments.required != null
                        && !td.arguments.required.isEmpty() )
                    parameters.put( "required", td.arguments.required );
            }
            else
            {
                // No schema defined — emit minimal object schema.
                parameters = Map.of( "type", "object", "properties", Map.of() );
            }

            tools.add( new ChatTool( td.name, td.description, parameters ) );
        }
        return tools;
    }

    /**
     * Builds the Chat Completions {@code tool_choice} value from
     * {@link GenerationConfig}.
     *
     * <p>OpenAI tool_choice values:
     * <ul>
     *   <li>{@code "auto"} — model decides whether to call a tool</li>
     *   <li>{@code "none"} — model must not call any tool</li>
     *   <li>{@code "required"} — model must call a tool (maps to ANY)</li>
     *   <li>{@code {"type":"function","function":{"name":"..."}}}
     *       — model must call the specified function (SPECIFIC)</li>
     * </ul>
     * </p>
     */
    private Object buildToolChoice( GenerationConfig config )
    {
        return switch (config.toolChoice)
        {
            case AUTO -> "auto";
            case NONE -> "none";
            case ANY -> "required";
            case SPECIFIC -> Map.of(
                    "type", "function",
                    "function", Map.of(
                            "name",
                            config.toolChoiceName != null
                            ? config.toolChoiceName
                            : "" ) );
        };
    }


    // =========================================================================
    // Private — error code mapping
    // =========================================================================

    /**
     * Maps OpenAI error {@code code} and {@code type} strings to canonical
     * Digital Salon failure reason codes.
     *
     * <p>Per §4.14, this mapping will be corrected empirically as real API
     * error responses are observed.</p>
     *
     * @param code the {@code code} field from the error response; may be null
     * @param type the {@code type} field from the error response; may be null
     * @return a canonical failure reason string
     */
    private String mapErrorCode( String code, String type )
    {
        if (code != null)
        {
            return switch (code)
            {
                case "invalid_api_key" -> "NETWORK_ERROR";
                case "insufficient_quota" -> "NETWORK_ERROR";
                case "rate_limit_exceeded" -> "NETWORK_ERROR";
                case "model_not_found" -> "INVALID_REQUEST";
                case "context_length_exceeded" -> "INVALID_REQUEST";
                case "content_policy_violation" -> "SAFETY_BLOCK";
                default -> "INVALID_REQUEST";
            };
        }
        if (type != null)
        {
            return switch (type)
            {
                case "authentication_error" -> "NETWORK_ERROR";
                case "rate_limit_error" -> "NETWORK_ERROR";
                case "server_error" -> "NETWORK_ERROR";
                default -> "INVALID_REQUEST";
            };
        }
        return "INVALID_REQUEST";
    }


    // =========================================================================
    // Private — helpers
    // =========================================================================

    /**
     * Extracts the args map from a tool parameters JSON string.
     *
     * <p>ContributionManager stores tool parameters in the canonical wrapper
     * format {@code {"args":{...}}}. If the top-level map contains an
     * {@code "args"} key whose value is a map, that sub-map is returned.
     * Otherwise the whole map is returned as-is.</p>
     *
     * @param json the tool parameters JSON string; may be null
     * @return the args map, or an empty map if parsing fails or input is null
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> extractArgs( String json )
    {
        if (json == null || json.isBlank())
        {
            return Map.of();
        }
        try
        {
            Map<String, Object> map = MAPPER.readValue( json, Map.class );
            Object args = map.get( "args" );
            return (args instanceof Map) ? (Map<String, Object>) args : map;
        }
        catch (Exception e)
        {
            return Map.of();
        }
    }

    /**
     * Renders a foreign-model {@link ToolCallPart} as descriptive text
     * for a user-role message. The target model sees a record of what
     * another participant did with tools without a phantom tool call
     * being attributed to itself.
     */
    private String flattenToolCallToText( ToolCallPart toolCall )
    {
        String args = toolCall.argumentsJson != null
                      ? toolCall.argumentsJson : "{}";
        return "[" + toolCall.participantId
                + " invoked tool '" + toolCall.toolName
                + "' with arguments: " + args + "]";
    }

    /**
     * Renders a foreign-model {@link ToolResultPart} as descriptive text
     * for a user-role message. Pairs with {@link #flattenToolCallToText}
     * to preserve the call/result narrative in context.
     */
    private String flattenToolResultToText( ToolResultPart toolResult )
    {
        String result = toolResult.resultJson != null
                        ? toolResult.resultJson : "(multimodal content)";
        return "[Tool '" + toolResult.toolName
                + "' returned"
                + (toolResult.isError ? " an error" : "")
                + ": " + result + "]";
    }

    /**
     * Returns a shallow copy of a ChatMessage to avoid list aliasing.
     */
    private ChatMessage shallowCopy( ChatMessage original )
    {
        ChatMessage copy = new ChatMessage();
        copy.role = original.role;
        copy.content = original.content;
        copy.tool_calls = original.tool_calls;
        copy.tool_call_id = original.tool_call_id;
        return copy;
    }

    /**
     * Resolves max tokens from config, falling back to the default.
     */
    private int resolveMaxTokens( GenerationConfig config )
    {
        if (config != null && config.maxOutputTokens != null)
        {
            return config.maxOutputTokens;
        }
        return DEFAULT_MAX_TOKENS;
    }

    /**
     * Retrieves a string value from a map by key; returns null if absent.
     */
    private static String stringField( Map<String, Object> map, String key )
    {
        Object value = map.get( key );
        return value instanceof String ? (String) value : null;
    }

    private static int nvl( Integer value )
    {
        return value != null ? value : 0;
    }
}
