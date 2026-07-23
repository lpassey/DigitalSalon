package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.passkeysoft.digitalsalon.core.DigitalSalon;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.svn.FileStore;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.passkeysoft.digitalsalon.api.MimeTypeDetector.*;

/**
 * Concrete AIClient base for the OpenAI Chat Completions wire format.
 *
 * <p>This class is directly instantiable for any OpenAI-compatible endpoint
 * that requires no file storage — OpenRouter, local Ollama instances,
 * corporate proxies, and similar. The endpoint URL is injected at
 * construction time via the model registry; it is never hardcoded here
 * (§4.20).</p>
 *
 * <h2>Hierarchy position</h2>
 * <pre>
 * AIClient (abstract)
 *     ChatCompletionsClient (concrete)  ← this class
 *         OpenAiChatClient              ← adds Files API support
 *             MistralClient             ← overrides endpoint (phase 2)
 *     ResponsesClient (concrete)        ← phase 2
 * </pre>
 *
 * <h2>Wire format overview</h2>
 * <ul>
 *   <li>Endpoint: {@code POST /v1/chat/completions} (or provider equivalent)</li>
 *   <li>Auth: {@code Authorization: Bearer {apiKey}}</li>
 *   <li>Required body fields: {@code model}, {@code max_tokens}, {@code messages}</li>
 *   <li>System instruction: first {@code system}-role message</li>
 *   <li>Tool results: {@code tool}-role messages with {@code tool_call_id}</li>
 * </ul>
 *
 * <h2>Role projection</h2>
 * <ul>
 *   <li>{@link AiResponsePart} with matching {@code modelId} → {@code assistant}</li>
 *   <li>{@link ToolCallPart} with matching {@code participantId} → {@code assistant}
 *       with {@code tool_calls[]}</li>
 *   <li>{@link ToolResultPart} whose {@code toolCallId} is in
 *       {@code nativeToolCallIds} → {@code tool}-role message</li>
 *   <li>Everything else → accumulated in exchange cache, collapsed via
 *       {@link #collapseAndBridge(List)} into a plain-text transcript user message</li>
 * </ul>
 *
 * <h2>Plain-text transcript format</h2>
 * <p>OpenAI Chat Completions models do not benefit from XML structure in
 * user-role turns. This class overrides {@link #collapseAndBridge(List)}
 * to produce a plain-text transcript. Each contribution is introduced by an
 * attribution prefix on its own line:</p>
 * <pre>
 * [recordId|TYPE|participantId|yyyy-MM-dd HH:mm UTC]
 * </pre>
 * <p>Free-form text content is bracketed with {@code <<<} and {@code >>>}.
 * Tool call arguments and tool result metadata use plain {@code key=value}
 * lines. {@link #formatAsMessage(Part)} is overridden to produce the same
 * format for target-model prior turns injected into assistant messages.</p>
 *
 * <h2>Consecutive user-role message handling</h2>
 * <p>The Chat Completions API rejects consecutive same-role messages.
 * Non-target exchanges are collapsed into a single user-role text message
 * by {@link #collapseAndBridge(List)}. Native {@code tool}-role messages
 * are never collapsed — each carries a distinct {@code tool_call_id}.</p>
 *
 * <h2>File references</h2>
 * <p>{@link #uploadFile} and {@link #getFileList} return null / empty list
 * at this base class level — no file storage API is available. Callers
 * (MCP) must check for null return from {@code uploadFile()} and treat it
 * as a failed upload. {@link OpenAiChatClient} overrides both methods with
 * the OpenAI Files API implementation.</p>
 *
 * <h2>Tool call IDs</h2>
 * <p>Chat Completions requires stable tool call IDs. {@code tool_calls[].id}
 * from the model must be round-tripped as {@code tool_call_id} in the
 * corresponding {@code tool}-role message. {@link AIResponse#toolCallId}
 * is populated from this field in {@link AIClient#parseResponse}.</p>
 *
 * <h2>{@code content} field serialization</h2>
 * <p>The OpenAI schema requires {@code "content": null} to be present on
 * assistant messages that carry {@code tool_calls[]} — the key must be
 * present with a JSON null value, not absent. This is enforced by the
 * absence of {@code @JsonInclude} on the {@code content} field, allowing
 * Jackson's default (always-serialize) behaviour to apply. Only
 * {@code tool_calls} and {@code tool_call_id} carry
 * {@code @JsonInclude(NON_NULL)} since those fields must be absent when
 * not applicable.</p>
 *
 * <h2>max_tokens field</h2>
 * <p>{@code max_tokens} is correct for Chat Completions (GPT-class models).
 * Reasoning models (o3, o4) use {@code max_completion_tokens} instead —
 * that is a {@code ResponsesClient} concern deferred to phase 2.</p>
 *
 * <h2>Empirical status</h2>
 * <p>Per §4.14, wire format details will be validated against real API
 * responses before this class is considered finalized.</p>
 */
public class ChatCompletionsClient extends AIClient
{
    // =========================================================================
    // Wire-format inner classes — declared before fields and methods (§3,§31)
    //
    // All multi-word JSON request field names use snake_case per §9.
    // Response field names may be camelCase — @JsonAlias provides fallback
    // deserialization per §10.
    // =========================================================================


    // -------------------------------------------------------------------------
    // Request wire-format classes
    // -------------------------------------------------------------------------

    /**
     * Returns the request object used by {@link #buildRequestBody}. Subclasses
     * may override to return a specialised subtype — for example, one that
     * serialises the token limit under a different field name.
     */
    protected ChatCompletionsRequest createRequest()
    {
        return new ChatCompletionsRequest();
    }

    /**
     * Top-level Chat Completions API request body.
     * Wire format: {@code POST /v1/chat/completions}
     */
    static class ChatCompletionsRequest
    {
        public String            model;

        /** Required on every Chat Completions request. */
        @JsonProperty( "max_tokens" )
        public Integer           max_tokens;

        public List<ChatMessage> messages;

        @JsonInclude( NON_NULL )
        public Double            temperature;

        @JsonInclude( NON_NULL )
        @JsonProperty( "top_p" )
        public Double            top_p;

        @JsonInclude( NON_NULL )
        public List<String>      stop;

        @JsonInclude( NON_NULL )
        public List<ChatTool>    tools;

        @JsonInclude( NON_NULL )
        @JsonProperty( "tool_choice" )
        public Object            tool_choice;
        @JsonInclude( JsonInclude.Include.NON_NULL )
        public Integer           seed;

        @JsonInclude( JsonInclude.Include.NON_NULL )
        @JsonProperty( "presence_penalty" )
        public Double            presence_penalty;

        @JsonInclude( JsonInclude.Include.NON_NULL )
        @JsonProperty( "frequency_penalty" )
        public Double            frequency_penalty;

        @JsonInclude( JsonInclude.Include.NON_NULL )
        @JsonProperty( "reasoning_effort" )
        public String            reasoning_effort;

        ChatCompletionsRequest() {}
    }

    /**
     * A single message in the Chat Completions {@code messages} array.
     *
     * <p>The {@code role} field determines which other fields are populated:</p>
     * <ul>
     *   <li>{@code system}: carries {@code content} as a plain string.</li>
     *   <li>{@code user}: carries {@code content} as a plain string.</li>
     *   <li>{@code assistant}: carries either {@code content} (text response)
     *       or {@code tool_calls} (tool call request), or both. When
     *       {@code tool_calls} is present, {@code content} must be
     *       explicitly null — the OpenAI schema requires the key to be
     *       present with a JSON null value, not absent.</li>
     *   <li>{@code tool}: carries {@code content} (tool result string) and
     *       {@code tool_call_id} (reference to the originating call).</li>
     * </ul>
     *
     * <p>{@code content} has no {@code @JsonInclude} annotation — Jackson's
     * default always-serialize behavior applies, ensuring {@code "content":null}
     * is present on assistant tool-call messages as required by the OpenAI
     * schema. {@code tool_calls} and {@code tool_call_id} carry
     * {@code @JsonInclude(NON_NULL)} so they are absent when not applicable.</p>
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ChatMessage
    {
        public String role;

        /** Always serialized, including as JSON null. Required by OpenAI schema. */
        @JsonInclude(JsonInclude.Include.ALWAYS)
        public Object content;

        @JsonInclude( NON_NULL )
        @JsonProperty( "tool_calls" )
        public List<ChatToolCall> tool_calls;

        @JsonInclude( NON_NULL )
        @JsonProperty( "tool_call_id" )
        public String tool_call_id;

        ChatMessage() {}
        ChatMessage( String role, String content )
        {
            this.role = role;
            this.content = content;
        }
    }

    /**
     * A single tool call in an {@code assistant} message's {@code tool_calls}
     * array.
     *
     * <p>The {@code id} field is stable and must be round-tripped as
     * {@code tool_call_id} in the corresponding {@code tool}-role message.</p>
     */
    static class ChatToolCall
    {
        ChatToolCall() {}

        /** Unique tool call ID assigned by the model. Must be round-tripped. */
        public String           id;

        /** Always {@code "function"} for function-type tool calls. */
        public String           type;

        public ChatFunctionCall function;

        ChatToolCall( String id, String functionName, String argumentsJson )
        {
            this.id       = id;
            this.type     = "function";
            this.function = new ChatFunctionCall( functionName, argumentsJson );
        }
    }

    /**
     * The function call details embedded in a {@link ChatToolCall}.
     */
    static class ChatFunctionCall
    {
        public String name;

        ChatFunctionCall() {}

        /**
         * Function arguments as a JSON-encoded string. OpenAI represents
         * arguments as a JSON string rather than a parsed object.
         */
        public String arguments;

        ChatFunctionCall( String name, String arguments )
        {
            this.name      = name;
            this.arguments = arguments;
        }
    }

    /**
     * A tool definition in the Chat Completions {@code tools} array.
     */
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


    // -------------------------------------------------------------------------
    // Response wire-format classes
    //
    // Specified from OpenAI documentation. Will be corrected empirically
    // against real API responses per §4.14 / design principle §10.
    // -------------------------------------------------------------------------

    /**
     * Top-level Chat Completions API response body.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ChatCompletionsResponse
    {
        ChatCompletionsResponse() {}

        /** Unique completion ID, e.g. {@code "chatcmpl-abc123"}. */
        public String           id;

        /** The model that generated this response. */
        public String           model;

        /** One or more response candidates. We use only {@code choices[0]}. */
        public List<ChatChoice> choices;

        public ChatUsage        usage;

        public String           system_fingerprint;
    }

    /**
     * A single choice (candidate) in the Chat Completions response.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ChatChoice
    {
        public int         index;
        public ChatMessage message;

        ChatChoice() {}

        /**
         * Reason the model stopped generating. Typical values:
         * {@code "stop"}, {@code "tool_calls"}, {@code "length"},
         * {@code "content_filter"}.
         */
        @JsonProperty( "finish_reason" )
        @JsonAlias( "finishReason" )
        public String finishReason;
    }

    /**
     * Token usage metadata from a Chat Completions response.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ChatUsage
    {
        ChatUsage() {}

        @JsonProperty( "prompt_tokens" )
        @JsonAlias( "promptTokens" )
        public Integer prompt_tokens;

        @JsonProperty( "completion_tokens" )
        @JsonAlias( "completionTokens" )
        public Integer completion_tokens;
    }

    /**
     * OpenAI error response body. Returned for all non-200 HTTP responses.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class OpenAiErrorResponse
    {
        OpenAiErrorResponse() {}

        public OpenAiError error;
    }

    /**
     * The error detail object within an {@link OpenAiErrorResponse}.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class OpenAiError
    {
        OpenAiError() {}

        public String message;
        public String type;
        public String code;
    }


    // =========================================================================
    // Constants
    // =========================================================================

    private static final int DEFAULT_MAX_TOKENS = 8192;

    /**
     * Formatter for the plain-text transcript attribution prefix timestamp.
     * Format: {@code yyyy-MM-dd HH:mm UTC}
     */
    private static final DateTimeFormatter TRANSCRIPT_TIME_FORMATTER =
            DateTimeFormatter.ofPattern( "yyyy-MM-dd HH:mm" )
                    .withZone( ZoneOffset.UTC );


    // =========================================================================
    // Instance state
    // =========================================================================

    /* *
     * The endpoint URL for this client instance. Set at construction time
     * from the model registry. Defaults to
     * {@link #DEFAULT_CHAT_COMPLETIONS_ENDPOINT} if not overridden.
     */

    // =========================================================================
    // Constructor
    // =========================================================================

    /**
     * Production constructor. Uses the default Chat Completions endpoint.
     */
    public ChatCompletionsClient( HttpClient httpClient, Path programDataDirectory,
            String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );
    }

    public static boolean isText(String mimeType)
    {
        if (mimeType == null)
        {
            return false;
        }

        mimeType = mimeType.toLowerCase(Locale.ROOT).trim();

        // All standard text types
        if (mimeType.startsWith("text/"))
        {
            return true;
        }

        switch (mimeType)
        {
            // Structured text
            case "application/json":
            case "application/ld+json":
            case "application/xml":
            case "application/xhtml+xml":
            case "application/svg+xml":
            case "application/mathml+xml":
            case "application/rss+xml":
            case "application/atom+xml":

            // Configuration formats (common, though not all officially registered)
            case "application/yaml":
            case "application/x-yaml":
            case "application/toml":
            case "application/x-toml":

                // Rich text
            case "application/rtf":

                // SQL
            case "application/sql":

                // JavaScript
            case "application/javascript":
            case "application/ecmascript":

                // Miscellaneous text formats occasionally encountered
            case "application/graphql":
            case "application/x-sh":
            case "application/x-httpd-php":
                return true;
            default:
                return false;
        }
    }

    private String convertPdfToHtml( byte[] fileContent )
    {
        Properties props = new Properties();
        Path tempFile = null;
        String content = "";
        String transformer = "";
        try
        {
            props.load( DigitalSalon.class.getClassLoader().getResourceAsStream( "tron.properties" ));
            transformer = props.getProperty( "tools.kreuzberg" );
            tempFile = Files.createTempFile( "kreuzberg-", ".pdf" );
            Files.write( tempFile, fileContent );
            Process process = new ProcessBuilder(
                    transformer, "extract",
                    tempFile.toString(),
//                    "--layout",   // structure is important, layout is not.
                    "--include-structure", "true",
                    "--content-format", "html" )
//                    .redirectErrorStream( true )   // merge stderr into stdout
                    .start();
            content = new String(
                    process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8 );
            int retval = process.waitFor();
            if (0 != retval)
                System.out.println( retval );
        }
        catch (IOException | InterruptedException ignore)
        {
            System.out.println( ignore.getMessage());
        }
        finally
        {
            try
            {
                if (null != tempFile)
                    Files.deleteIfExists( tempFile );
            }
            catch (IOException ignore ) {}
        }
        return  new StringBuilder()
                .append( "<html>\n<head>\n<meta name=\"transformer\" content=\"")
                .append( transformer )
                .append( "\" />\n</head>\n<body>\n" )
                .append( content )
                .append( "</body>\n</html>")
                .toString();
    }

    // =========================================================================
    // AIClient abstract method implementations
    // =========================================================================

    /**
     * Returns the Chat Completions endpoint URL for this client instance.
     *
     * <p>Unlike Gemini, the model ID and API key do not appear in the URL —
     * the model travels in the request body and the key in the
     * {@code Authorization} header.</p>
     *
     * @param modelId unused in URL construction for Chat Completions
     * @param apiKey  unused in URL construction for Chat Completions
     * @return the endpoint URL supplied at construction time
     */
    @Override
    protected String getEndpointUrl( String modelId, String apiKey )
    {
        return endpoint;
    }

    /**
     * Builds the Chat Completions JSON request body from a canonical
     * {@link AIRequest} and {@link GenerationConfig}.
     *
     * <p>Exchange iteration follows the canonical pattern from §4.24 /
     * Part-3 §buildRequestBody():</p>
     * <ol>
     *   <li>Exchanges owned by the target model (containing
     *       {@link AiResponsePart} or {@link ToolCallPart} with matching
     *       {@code participantId}) are translated directly to assistant-role
     *       {@link ChatMessage}s.</li>
     *   <li>All other exchanges accumulate in {@code exchangeCache}. Native
     *       tool results for owned calls accumulate separately.</li>
     *   <li>When an assistant-role exchange is encountered the cache is
     *       flushed: {@link #collapseAndBridge(List)} produces a single
     *       user-role plain-text transcript message, followed by any
     *       native tool result messages, then the assistant message.</li>
     *   <li>A final flush handles any remaining cached exchanges after
     *       the loop.</li>
     * </ol>
     *
     * <p>The system instruction, if present, is prepended as the first
     * {@code system}-role message.</p>
     *
     * @param aiRequest        the canonical, fully hydrated request
     * @param generationConfig the generation parameters for this invocation
     * @param modelId          the model to invoke
     * @param apiKey           unused here — key travels in the header
     * @return the JSON request body string
     */
    @Override
    protected String buildRequestBody( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            int              modelParticipantId,
            String           apiKey,
            FileStore        fileStore )
    {
        List<ChatMessage> messages          = new ArrayList<>();
        List<Exchange>    exchangeCache     = new ArrayList<>();
        List<ChatMessage> nativeToolResults = new ArrayList<>();
        // Tracks tool call IDs issued by the target model. Used to determine
        // whether a ToolResultPart should be emitted natively or go into
        // the transcript.
        Set<String> nativeToolCallIds = new HashSet<>();

        // System instruction
        if (   null != generationConfig
            && null != generationConfig.systemInstructions
            && !generationConfig.systemInstructions.isEmpty())
        {
            ChatMessage systemMessage = new ChatMessage();
            systemMessage.role = "system";
            generationConfig.systemInstructions.add(
                "When a contribution contains a referenced-files: field, those "
              + "files are relevant to that contribution. Refer only to files "
              + "that are present in the current context." );
            systemMessage.content = String.join( "\n\n", generationConfig.systemInstructions );
            messages.add( systemMessage );
        }

        // --- Step 1: File injection pre-scan ---
        // Examine the last exchange. If it contains a FileReferencePart,
        // inject the file content as the very first message.
        Exchange lastExchange = aiRequest.exchanges.getLast();
        for (Part part : lastExchange.parts)
        {
            if (part instanceof FileReferencePart fileRef)
            {
                // Read the file bytes from the Salon's FileStore.
                byte[] fileContent = fileStore.readBytes( fileRef.localFilePath );
                if (fileContent != null)
                {
                    String mimetype = getMimeTypeByMagicNumber( fileContent );
                    if (null == mimetype)
                        mimetype = getMimeTypeByExtension( fileRef.localFilePath );

                    String content = null;
                    if ( mimetype.contains( "pdf" ) )
                    {
                        // 1. Derive the .html sibling path
                        Path pdfPath = Path.of( fileRef.localFilePath );
                        String baseName = pdfPath.getFileName().toString().replaceAll( "\\.[^.]+$",
                                "" );
                        String htmlFilePath = pdfPath.resolveSibling(
                                baseName + ".html" ).toString();

                        // 2. Try to load a cached .html version from FileStore
                        byte[] htmlBytes = fileStore.readBytes( htmlFilePath );
//                                credentials.vcsUsername, credentials.vcsPassword );

                        if (htmlBytes != null)
                        {
                            content = new String( htmlBytes, StandardCharsets.UTF_8 );
                        }
                        else
                        {
                            content = convertPdfToHtml( fileContent );
                            if (content != null && !content.isBlank())
                            {
                                // 3. Cache the .html version back to FileStore (best-effort)
                                fileStore.write( Path.of( htmlFilePath ), content );
//                                writeFileString( htmlFilePath, content,
//                                        credentials.vcsUsername, credentials.vcsPassword );
                            }
                        }
                    }
                    if (null == content || content.isBlank())
                    {
                        if (isText( mimetype ) || looksLikeText( fileContent ))
                        {
                            // TODO: This assumes UTF-8. UTF-16 and other encodings
                            //  will be misclassified or incorrectly decoded unless
                            //  encoding detection is added.
                            content = new String( fileContent, StandardCharsets.UTF_8 );
                        }
                    }
                    if (null != content)
                    {
                        String formattedContent = "[FILE_BEGIN]\n" +
                                "original-file-name: " + fileRef.localFilePath + "\n" +
                                "original-mime-type: " + mimetype + "\n"
                                + "<<<[FILE_CONTENT]\n" +
                                content +
                                "\n[FILE_CONTENT_END]>>>\n" +
                                "[FILE_END]\n";
                        ChatMessage fileMessage = new ChatMessage();
                        fileMessage.role = "user";
                        fileMessage.content = formattedContent;
                        messages.add( fileMessage );

                        // Synthetic assistant acknowledgment -->
                        ChatMessage assistantAck = new ChatMessage();
                        assistantAck.role = "assistant";
                        assistantAck.content = "Attachment recorded.";
                        messages.add( assistantAck );
                    }
                }
            }
        }

        for ( Exchange exchange : aiRequest.exchanges.subList( 0, aiRequest.exchanges.size() - 1 ) )
        {
            String role = projectRole( exchange, modelParticipantId );

            if ( "assistant".equals( role ) )
            {
                // Flush accumulated cache before this assistant turn.
                flushCache( exchangeCache, nativeToolResults, messages );

                // Track owned tool call IDs so matching results are
                // identified as native when encountered later.
                for ( Part part : exchange.parts )
                {
                    if ( part instanceof ToolCallPart tc && tc.toolCallId != null )
                        nativeToolCallIds.add( tc.toolCallId );
                }

                // Translate this assistant exchange directly to native messages.
                messages.addAll( buildAssistantMessages( exchange, modelParticipantId ) );
            }
            else
            {
                boolean addedAsNativeToolResult = false;

                for ( Part part : exchange.parts )
                {
                    if (   part instanceof ToolResultPart tr
                        && nativeToolCallIds.contains( tr.toolCallId ) )
                    {
                        // Result for an owned call — emit as native tool message.
                        // Tool results are never collapsed into the transcript.
                        ChatMessage toolResultMessage = new ChatMessage();
                        toolResultMessage.role         = "tool";
                        toolResultMessage.tool_call_id = tr.toolCallId;
                        toolResultMessage.content      = tr.resultJson;
                        nativeToolResults.add( toolResultMessage );
                        addedAsNativeToolResult = true;
                    }
                }
                if ( !addedAsNativeToolResult )
                    exchangeCache.add( exchange );
            }
        }

        // Final flush — remaining cached exchanges after the loop ends.
        if (0 != flushCache( exchangeCache, nativeToolResults, messages ))
        {
            messages.add( new ChatMessage( "assistant",
                    "Historical transcript complete.\n" +
                            "Awaiting next contribution." ) );
        }
        exchangeCache.add( lastExchange );
        flushCache( exchangeCache, nativeToolResults, messages );

        // Ensure the first non-system message is user role.
        ensureFirstNonSystemIsUser( messages );

        // ChatCompletionsRequest request = new ChatCompletionsRequest();
        ChatCompletionsRequest request = createRequest();
        request.model      = modelId;
        request.max_tokens = resolveMaxTokens( generationConfig );
        request.messages   = messages;

        if ( generationConfig != null )
        {
            request.temperature = generationConfig.temperature;
            request.top_p = generationConfig.topP;
            request.stop = generationConfig.stopSequences;

            request.seed = generationConfig.seed;
            request.presence_penalty = generationConfig.presencePenalty;
            request.frequency_penalty = generationConfig.frequencyPenalty;

            if (   null != generationConfig.tools
                && !generationConfig.tools.isEmpty()
                && generationConfig.toolChoice != null)
            {
                request.tool_choice = buildToolChoice( generationConfig );
            }

            if (generationConfig.reasoningEffort != null)
                request.reasoning_effort = switch (generationConfig.reasoningEffort)
                {
                    case MINIMAL -> "low";
                    case LOW -> "low";
                    case MEDIUM -> "medium";
                    case HIGH -> "high";
                    case MAX -> "high";
                };

            if (generationConfig.tools != null && !generationConfig.tools.isEmpty())
                request.tools = buildChatTools( generationConfig.tools );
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
     * <p>Tool calls are extracted from {@code choices[0].message.tool_calls[]}
     * with the {@code id} field stored as
     * {@link AIResponse#toolCallId}. Text is extracted from
     * {@code choices[0].message.content}.</p>
     *
     * <p>Chat Completions does not produce thought signatures or grounding
     * metadata. {@code cachedTokens} is always 0 — OpenAI's prompt caching
     * is automatic and not reported separately in the standard usage object.</p>
     *
     * @param httpResponse the raw HttpResponse from the provider
     * @param modelId         the model that produced this response
     * @return a canonical AIResponse; never null
     */
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelId, FileStore fileStore )
    {
        int statusCode = httpResponse.statusCode();
        String rawBody = httpResponse.body();

        // --- Step 1: Handle all provider errors (non-200 status codes) ---
        if ( statusCode != 200 )
        {
            // Try to extract a structured provider error (OpenAI/DeepSeek format)
            OpenAiErrorResponse errorCheck = fromJson( rawBody, OpenAiErrorResponse.class );
            if ( errorCheck != null && errorCheck.error != null && errorCheck.error.message != null )
            {
                String reason = mapProviderError( errorCheck.error.code, errorCheck.error.type, statusCode );
                String message = buildProviderErrorMessage(
                        statusCode, reason, errorCheck.error.message, errorCheck.error.code );
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        reason, message, responseId() ),
                        null ));
            }

            // No structured error body — still a provider error, not a scar.
            // The MCP will decide whether to treat this as a scar based on the reason.
            String reason = "PROVIDER_ERROR_" + statusCode;
            String message = "The provider returned HTTP " + statusCode
                    + " with no structured error body: " + truncate( rawBody, 300 );
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    reason, message, responseId() ),
                    null ));
        }

        // --- Step 2: Deserialize the successful response ---
        ChatCompletionsResponse response;
        try
        {
            response = fromJson( rawBody, ChatCompletionsResponse.class );
        }
        catch ( Exception e )
        {
            String message = "The provider returned a 200 status but the response could not be parsed as valid JSON. "
                    + "Raw response (truncated): " + truncate( rawBody, 500 );
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "PARSE_ERROR", message, responseId() ),
                    null ));
        }

        if ( response == null )
        {
            String message = "The provider returned a 200 status but the response body was null or empty. "
                    + "Raw response: " + ( rawBody != null ? truncate( rawBody, 200 ) : "(empty)" );
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "PARSE_ERROR", message, responseId() ),
                    null ));
        }

        if ( response.choices == null || response.choices.isEmpty() )
        {
            String message = "The provider returned a 200 status but the response contained no choices. "
                    + "This typically means the model produced no output. Raw response: "
                    + truncate( rawBody, 300 );
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "INVALID_RESPONSE", message, responseId() ),
                    null ));
        }

        ChatChoice choice = response.choices.getFirst();

        // --- Step 3: Handle provider-specific "finish_reason" values ---
        if ( "content_filter".equals( choice.finishReason ) )
        {
            String message = "The model's response was blocked by the provider's content safety filter. "
                    + "No output was generated. If you believe this was in error, consider rephrasing your request.";
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "SAFETY_BLOCK", message, responseId() ),
                    null ));
        }

        if ( "length".equals( choice.finishReason ) )
        {
            String message = "The model stopped generating because it reached the maximum token limit. "
                    + "Consider increasing max_tokens in the generation configuration or shortening the input context.";
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "TRUNCATED", message, responseId() ),
                    null ));
        }

        // --- Step 4: Extract the message object ---
        ChatMessage message = choice.message;
        if ( message == null )
        {
            String errorMsg = "The provider returned a 200 status but the 'message' field was null. "
                    + "This may indicate a provider API change or a malformed response. "
                    + "Raw response preview: " + truncate( rawBody, 300 );
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                    "INVALID_RESPONSE", errorMsg, responseId() ),
                    null ));
        }

        // --- Step 5: Extract text and token usage ---
        String responseText = null;
        if ( message.content instanceof String text && !text.isBlank() )
            responseText = text;

        int inputTokens  = 0;
        int outputTokens = 0;
        if ( response.usage != null )
        {
            inputTokens  = nvl( response.usage.prompt_tokens );
            outputTokens = nvl( response.usage.completion_tokens );
        }

        // --- Step 6: Tool call or plain text response ---
        if ( message.tool_calls != null && !message.tool_calls.isEmpty() )
        {
            ChatToolCall toolCall = message.tool_calls.getFirst();
            if ( toolCall == null || toolCall.function == null )
            {
                String errorMsg = "The provider returned a tool_calls array but the first entry was malformed. "
                        + "Raw response preview: " + truncate( rawBody, 300 );
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        "INVALID_RESPONSE", errorMsg, responseId() ),
                null ));
            }
            return List.of( new AIResponsePair( AIResponse.forToolCalls( modelParticipantId, modelId, toolCall.id,
                    toolCall.function.name,
                    toolCall.function.arguments,
                    responseText, null,
                    response.id != null ? response.id : responseId(),
                    inputTokens, outputTokens, 0 ),
                    null ));
        }

        // Plain text response
        return List.of( new AIResponsePair( AIResponse.forText( modelParticipantId, modelId, responseText,
                null,
                response.id != null ? response.id : responseId(),
                inputTokens, outputTokens, 0 ),
                null ));
    }

// -------------------------------------------------------------------------
// Private helpers
// -------------------------------------------------------------------------

    /**
     * Builds a human- and LLM-readable error message from provider error details.
     * The message is structured to be clear to both a human reader and an LLM
     * that may be evaluating the contribution later.
     */
    private String buildProviderErrorMessage( int statusCode, String reason,
            String rawMessage, String errorCode )
    {
        StringBuilder sb = new StringBuilder();
        sb.append( "The provider returned an error while processing this request.\n" );
        sb.append( "HTTP status: " ).append( statusCode ).append( "\n" );
        sb.append( "Error reason: " ).append( reason ).append( "\n" );
        if ( errorCode != null && !errorCode.isBlank() )
            sb.append( "Provider error code: " ).append( errorCode ).append( "\n" );
        sb.append( "Provider message: " ).append( rawMessage != null ? rawMessage : "(no message)" );
        return sb.toString();
    }

    /**
     * Truncates a string to the specified maximum length and appends an ellipsis.
     * Used to prevent enormous error messages from bloating the Contribution.
     */
    private String truncate( String text, int maxLength )
    {
        if ( text == null )
            return "(null)";
        if ( text.length() <= maxLength )
            return text;
        return text.substring( 0, maxLength ) + "… (truncated)";
    }

    /**
     * Maps provider error codes and HTTP statuses to canonical Digital Salon failure reasons.
     *
     * <p>Provider errors are distinct from scars. These reasons are used to populate
     * {@link AIResponse#failureReason}, which is persisted in the Contribution.
     * The MCP may choose to convert some provider errors into scars if the error is
     * transient or unrecoverable, but that decision is made above this layer.</p>
     */
    private String mapProviderError( String errorCode, String errorType, int statusCode )
    {
        // HTTP status takes precedence for certain ranges
        if ( statusCode >= 500 )
            return "PROVIDER_SERVER_ERROR";  // 500, 502, 503, 504

        if ( statusCode == 429 )
            return "RATE_LIMITED";

        if ( statusCode == 401 || statusCode == 403 )
            return "AUTHENTICATION_ERROR";

        if ( statusCode == 400 )
            return "INVALID_REQUEST";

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
     * Builds the HTTP request with Chat Completions headers.
     *
     * <p>OpenAI uses {@code Authorization: Bearer {apiKey}} — different from
     * Anthropic's custom {@code x-api-key} header and from Gemini's URL
     * query parameter.</p>
     */
    @Override
    protected HttpRequest buildHttpRequest( String requestBody,
            String modelId,
            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( java.net.URI.create( getEndpointUrl( modelId, apiKey ) ) )
                .header( "Content-Type",  "application/json" )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( java.time.Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

    /**
     * Returns null — this base class has no file storage API.
     *
     * <p>MCP must check for null return and treat it as a failed upload.
     * {@link OpenAiChatClient} overrides this with the OpenAI Files API
     * implementation. For OpenRouter and similar proxies, files must be
     * embedded inline or referenced by URL — no upload is possible at
     * this level.</p>
     *
     * @return null always
     */
    @Override
    public String uploadFile( byte[] fileContent, String fileName, String apiKey )
            throws ProviderFileException
    {
        System.err.println( "WARNING: uploadFile() called on ChatCompletionsClient "
                + "which has no file storage API. Returning null. "
                + "Use OpenAiChatClient for OpenAI Files API support." );
        return null;
    }

    /**
     * Returns an empty list — this base class has no file storage API.
     *
     * <p>MCP interprets an empty list as "no files known to provider" and
     * treats the local cache as authoritative. {@link OpenAiChatClient}
     * overrides this with the OpenAI Files API implementation.</p>
     *
     * @param apiKey unused
     * @return empty unmodifiable list always
     */
    @Override
    public List<ProviderFile> getFileList( String apiKey )
    {
        System.err.println( "WARNING: getFileList() called on ChatCompletionsClient "
                + "which has no file storage API. Returning empty list. "
                + "Use OpenAiChatClient for OpenAI Files API support." );
        return Collections.emptyList();
    }

    @Override
    public void deleteFile( String fileReference, String apiKey )
    {
        // No-op for Chat Completions base
    }


    // =========================================================================
    // collapseAndBridge() and formatAsMessage() overrides
    //
    // OpenAI Chat Completions models do not benefit from XML structure.
    // These overrides produce a plain-text transcript using the
    // [recordId|TYPE|participantId|yyyy-MM-dd HH:mm UTC] prefix format.
    // Free-form text content is bracketed with <<< and >>>.
    // Tool arguments and metadata use plain key=value lines.
    //
    // Deviation from design doc: design doc shows [EV recordId | ...] format
    // with spaces; ChatGPT confirmed it prefers [recordId|TYPE|...] with
    // no spaces between pipes. Updated format adopted. To be reconciled in
    // design doc.
    // =========================================================================

    /**
     * Produces a plain-text transcript of the given non-target Exchanges
     * for injection as a single user-role Chat Completions message.
     *
     * <p>Overrides the XML format produced by {@link AIClient#collapseAndBridge}
     * because OpenAI Chat Completions models do not benefit from XML
     * structure in user-role turns.</p>
     *
     * <p>Attribution prefix format (one line per contribution):</p>
     * <pre>
     * [recordId|TYPE|participantId|yyyy-MM-dd HH:mm UTC]
     * </pre>
     *
     * <p>Type tokens match the XML schema: {@code TEXT}, {@code FILE},
     * {@code DATA}, {@code TOOL_CALL}, {@code TOOL_RESULT}, {@code SCAR}.</p>
     *
     * <p>Free-form text is bracketed with {@code <<<} and {@code >>>}.
     * Tool call arguments and result metadata use plain {@code key=value}
     * lines. Example:</p>
     * <pre>
     * [1|TEXT|alice-ashford|2026-05-11 06:00 UTC]
     * <<<Does the sorting algorithm exhibit morphogenetic properties?>>>
     *
     * [15|TOOL_CALL|grok-4-0709|2026-05-11 06:07 UTC]
     * tool-call: WebSearch
     * id: foreign-test-001
     * query=morphogenesis emergence algorithms
     *
     * [16|TOOL_RESULT|mcp|2026-05-11 06:07 UTC]
     * tool-result: WebSearch
     * id: foreign-test-001
     * results: <<<3 recent papers found on morphogenetic emergence.>>>
     * </pre>
     *
     * @param exchanges the accumulated non-target Exchanges; never null, never empty
     * @return the plain-text transcript string; never null
     */
    protected String collapseAndBridge( List<Exchange> exchanges )
    {
        StringBuilder transcript = new StringBuilder();

        for ( Exchange exchange : exchanges )
        {
            List<FileReferencePart> fileRefs   = new ArrayList<>();
            List<TextPart>          textParts   = new ArrayList<>();
            List<Part>              otherParts = new ArrayList<>();

            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart frp )
                    fileRefs.add( frp );
                else if ( part instanceof TextPart tp )
                    textParts.add( tp );
                else
                    otherParts.add( part );
            }

            // Emit non-FILE, non-TEXT parts first (tool calls, tool results,
            // scars, inline data).
            for ( Part part : otherParts )
            {
                transcript.append( formatAsMessage( part ) );
            }

            // Emit combined file+text entry if file refs are present.
            if ( !fileRefs.isEmpty() )
            {
                Part   attribution = !textParts.isEmpty() ? textParts.getFirst() : fileRefs.getFirst();
                String text        = !textParts.isEmpty() ? textParts.getFirst().text : "A file was uploaded.";

                transcript.append( attributionPrefix( attribution, "TEXT" ) ).append( "\n" );

                for ( FileReferencePart fileRef : fileRefs )
                {
                    transcript.append( "referenced-files: " ).append( fileRef.localFilePath ).append( "\n" );
                }
                transcript.append( "<<<" ).append( text ).append( ">>>" )
                        .append( "\n\n" );
            }
            else if ( !textParts.isEmpty() )for (TextPart textPart : textParts )
            {
                transcript.append( attributionPrefix( textPart, "TEXT" ) ).append( "\n" );
                transcript.append( "<<<" ).append( textPart.text ).append( ">>>" )
                        .append( "\n\n" );
            }
        }
        return transcript.toString().stripTrailing();
    }

    /**
     * Formats a single Part as a plain-text attributed block for the
     * transcript.
     * @param part the Part to format; must not be null
     * @return a formatted plain-text string with attribution prefix
     */
    protected String formatAsMessage( Part part )
    {
         if ( part instanceof TextPart tp )
        {
            return attributionPrefix( part, "TEXT" ) + "\n"
                    + "<<<" + tp.text + ">>>" + "\n\n";
        }
        else if ( part instanceof ToolCallPart tc )
        {
            StringBuilder sb = new StringBuilder();
            sb.append( attributionPrefix( part, "TOOL_CALL" ) ).append( "\n" );
            sb.append( "tool-name: " ).append( tc.toolName ).append( "\n" );
            sb.append( "id: " ).append( tc.toolCallId ).append( "\n" );
            appendArgsAsKeyValue( sb, tc.argumentsJson );
            sb.append( "\n" );
            return sb.toString();
        }
        else if ( part instanceof ToolResultPart tr )
        {
            @SuppressWarnings("StringBufferReplaceableByString")
            StringBuilder sb = new StringBuilder();
            sb.append( attributionPrefix( part, "TOOL_RESULT" ) ).append( "\n" );
            sb.append( "tool-name: " ).append( tr.toolName ).append( "\n" );
            sb.append( "id: " ).append( tr.toolCallId ).append( "\n" );
            sb.append( "results: <<<" )
                    .append( tr.resultJson != null ? tr.resultJson : "" )
                    .append( ">>>" ).append( "\n\n" );
            return sb.toString();
        }
        else if ( part instanceof FileReferencePart fp )
        {
            return attributionPrefix( part, "FILE" ) + "\n"
                    + "file: " + fp.localFilePath + "\n\n";
        }
        else if ( part instanceof InlineDataPart dp )
        {
            return attributionPrefix( part, "DATA" ) + "\n"
                    + "mime-type: " + dp.mimeType + "\n"
                    + "size: " + ( dp.data != null ? dp.data.length : 0 ) + " bytes\n\n";
        }
        // Fallback for any future Part subtypes.
        return attributionPrefix( part, "TEXT" ) + "\n"
                + "<<<" + part.describe() + ">>>" + "\n\n";
    }

    // =========================================================================
    // Protected — role projection
    // =========================================================================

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
    String projectRole( Exchange exchange, int targetModelId )
    {
        for ( Part part : exchange.parts )
        {
            if ( part instanceof AiResponsePart aiPart
                    && targetModelId == aiPart.modelId )
                return "assistant";
            if ( part instanceof ToolCallPart tcp
                    && targetModelId == tcp.participantId )
                return "assistant";
        }
        return "user";
    }


    // =========================================================================
    // Private — cache flush
    // =========================================================================

    /**
     * Flushes the exchange cache and native tool results into {@code messages}.
     *
     * <p>If the exchange cache is non-empty, {@link #collapseAndBridge(List)}
     * produces a single user-role plain-text transcript message which is
     * appended first. Then any accumulated native tool result messages are
     * appended in order. Both collections are cleared on return.</p>
     *
     * <p>Does nothing if both collections are empty.</p>
     */
    private int flushCache( List<Exchange>    exchangeCache,
            List<ChatMessage> nativeToolResults,
            List<ChatMessage> messages )
    {
        if ( exchangeCache.isEmpty() && nativeToolResults.isEmpty() )
            return 0;

        int count = 0;
        if ( !exchangeCache.isEmpty() )
        {
            String transcript = collapseAndBridge( exchangeCache );
            if ( !transcript.isBlank() )
            {
                ChatMessage userMessage = new ChatMessage();
                userMessage.role    = "user";
                userMessage.content = transcript;
                messages.add( userMessage );
            }
            count = exchangeCache.size();
            exchangeCache.clear();
        }

        // Native tool results follow the transcript user message.
        messages.addAll( nativeToolResults );
        nativeToolResults.clear();
        return count;
    }


    // =========================================================================
    // Private — assistant message construction
    // =========================================================================

    /**
     * Translates an assistant-role Exchange into one or more
     * {@link ChatMessage}s.
     *
     * <p>Only called for Exchanges owned by the target model.</p>
     *
     * <ul>
     *   <li>{@link ToolCallPart} → assistant message with {@code tool_calls[]}.
     *       {@code content} is explicitly null as required by the OpenAI schema.</li>
     *   <li>{@link AiResponsePart} / {@link TextPart} → assistant text message
     *       wrapped in the attribution prefix via {@link #formatAsMessage(Part)}.</li>
     * </ul>
     */
    private List<ChatMessage> buildAssistantMessages( Exchange exchange, int targetModelId )
    {
        List<ChatMessage> result = new ArrayList<>();

        for ( Part part : exchange.parts )
        {
            if ( part instanceof ToolCallPart toolCall )
            {
                // content must be explicitly null — OpenAI schema requires the
                // key to be present with value null on tool_calls messages.
                ChatMessage assistantToolCallMessage = new ChatMessage();
                assistantToolCallMessage.role       = "assistant";
                assistantToolCallMessage.content    = null;
                assistantToolCallMessage.tool_calls = List.of(
                        new ChatToolCall(
                                toolCall.toolCallId,
                                toolCall.toolName,
                                toJson( extractArgs( toolCall.argumentsJson ) ) ) );
                result.add( assistantToolCallMessage );
            }
            else if ( part instanceof AiResponsePart aiPart
                    && targetModelId == aiPart.modelId )
            {
                // Wrap in attribution prefix so the model can identify its
                // own prior turns by record ID in the transcript.
                ChatMessage assistantTextMessage = new ChatMessage();
                assistantTextMessage.role    = "assistant";
                assistantTextMessage.content = formatAsMessage( part );
                result.add( assistantTextMessage );
            }
            else if ( part instanceof TextPart )
            {
                ChatMessage assistantTextMessage = new ChatMessage();
                assistantTextMessage.role    = "assistant";
                assistantTextMessage.content = formatAsMessage( part );
                result.add( assistantTextMessage );
            }
            // FileReferencePart, ToolResultPart, InlineDataPart do not appear
            // in assistant-role exchanges.
        }

        return result;
    }


    // =========================================================================
    // Private — first user turn enforcement
    // =========================================================================

    /**
     * Ensures the first non-system message in the list has {@code user} role.
     * If the first non-system message has {@code assistant} role, a synthetic
     * user message is prepended immediately before it to satisfy the Chat
     * Completions constraint that conversations must begin with a user turn.
     */
    private void ensureFirstNonSystemIsUser( List<ChatMessage> messages )
    {
        for ( int i = 0; i < messages.size(); i++ )
        {
            String role = messages.get( i ).role;
            if ( "system".equals( role ) )
                continue;

            if ( "assistant".equals( role ) )
            {
                ChatMessage syntheticUser = new ChatMessage();
                syntheticUser.role    = "user";
                syntheticUser.content = "[System: conversation history begins "
                        + "with assistant turn]";
                messages.add( i, syntheticUser );
            }
            return;
        }

        // All messages were system messages, or the list was empty.
        ChatMessage syntheticUser = new ChatMessage();
        syntheticUser.role    = "user";
        syntheticUser.content = "[System: empty conversation]";
        messages.add( syntheticUser );
    }


    // =========================================================================
    // Private — tool definitions and choice
    // =========================================================================

    /**
     * Builds the Chat Completions {@code tools} array from the provided
     * tool definitions.
     */
    private List<ChatTool> buildChatTools( List<ToolDefinition> toolDefinitions )
    {
        List<ChatTool> tools = new ArrayList<>();
        for ( ToolDefinition td : toolDefinitions )
        {
            if ( td.name == null || td.name.isBlank() )
                continue;

            Map parameters = null;
            if ( td.arguments != null )
            {
                try
                {
                    parameters = td.arguments.parameters;
                }
                catch ( Exception ignored ) { /* fall through to minimal schema */ }
            }
            if ( parameters == null )
                parameters = Map.of( "type", "object", "properties", Map.of() );

            tools.add( new ChatTool( td.name, td.description, parameters ) );
        }
        return tools;
    }

    /**
     * Builds the Chat Completions {@code tool_choice} value from
     * {@link GenerationConfig}.
     *
     * <p>OpenAI tool_choice values: {@code "auto"}, {@code "none"},
     * {@code "required"} (maps to ANY), or a named function object
     * (maps to SPECIFIC).</p>
     */
    private Object buildToolChoice( GenerationConfig config )
    {
        return switch ( config.toolChoice )
        {
            case AUTO     -> "auto";
            case NONE     -> "none";
            case ANY      -> "required";
            case SPECIFIC -> Map.of(
                    "type",     "function",
                    "function", Map.of(
                            "name",
                            config.toolChoiceName != null
                            ? config.toolChoiceName : "" ) );
        };
    }


    // =========================================================================
    // Private — error code mapping
    // =========================================================================

    /**
     * Maps OpenAI error {@code code} and {@code type} strings to canonical
     * Digital Salon failure reason codes.
     *
     * <p>Per design principle §10, this mapping will be corrected empirically
     * as real API error responses are observed.</p>
     */
    private String mapErrorCode( String code, String type )
    {
        if ( code != null )
        {
            return switch ( code )
            {
                case "invalid_api_key"          -> "NETWORK_ERROR";
                case "insufficient_quota"       -> "NETWORK_ERROR";
                case "rate_limit_exceeded"      -> "NETWORK_ERROR";
                case "model_not_found"          -> "INVALID_REQUEST";
                case "context_length_exceeded"  -> "INVALID_REQUEST";
                case "content_policy_violation" -> "SAFETY_BLOCK";
                default                         -> "INVALID_REQUEST";
            };
        }
        if ( type != null )
        {
            return switch ( type )
            {
                case "authentication_error" -> "NETWORK_ERROR";
                case "rate_limit_error"     -> "NETWORK_ERROR";
                case "server_error"         -> "NETWORK_ERROR";
                default                     -> "INVALID_REQUEST";
            };
        }
        return "INVALID_REQUEST";
    }


    // =========================================================================
    // Private — plain-text transcript helpers
    // =========================================================================

    /**
     * Formats the attribution prefix for a Part.
     *
     * <p>Format: {@code [recordId|TYPE|participantId|yyyy-MM-dd HH:mm UTC]}</p>
     *
     * <p>Deviation from design doc: design doc shows spaces between pipes;
     * ChatGPT confirmed it prefers no spaces. No-space format adopted.
     * To be reconciled in design doc.</p>
     *
     * @param part the Part to produce a prefix for
     * @param type the TYPE token (TEXT, TOOL_CALL, TOOL_RESULT, SCAR, FILE, DATA)
     * @return the formatted attribution prefix string
     */
    private String attributionPrefix( Part part, String type )
    {
        String timeStr = part.timestamp != null
                         ? TRANSCRIPT_TIME_FORMATTER.format( part.timestamp ) + " UTC"
                         : "unknown time";
        return "[" + part.contributionId
                + "|" + type
                + "|" + part.participantName
                + "|" + timeStr + "]";
    }

    /**
     * Appends tool arguments from a JSON string as plain {@code key=value}
     * lines. Used by {@link #formatAsMessage(Part)} for tool call Parts.
     *
     * <p>Unwraps the {@code {"args":{...}}} wrapper if present. Falls back
     * to appending the raw JSON string if parsing fails.</p>
     */
    @SuppressWarnings( "unchecked" )
    private void appendArgsAsKeyValue( StringBuilder sb, String json )
    {
        if ( json == null || json.isBlank() )
            return;
        try
        {
            Map<String, Object> map = MAPPER.readValue( json, Map.class );
            Object inner = map.get( "args" );
            if ( inner instanceof Map )
                map = (Map<String, Object>) inner;
            for ( Map.Entry<String, Object> entry : map.entrySet() )
            {
                sb.append( entry.getKey() )
                        .append( ": " )
                        .append( entry.getValue() )
                        .append( "\n" );
            }
        }
        catch ( Exception e )
        {
            sb.append( json ).append( "\n" );
        }
    }


    // =========================================================================
    // Private — argument extraction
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
    @SuppressWarnings( "unchecked" )
    private Map<String, Object> extractArgs( String json )
    {
        if ( json == null || json.isBlank() )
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


    // =========================================================================
    // Private — helpers
    // =========================================================================

    /** Resolves max tokens from config, falling back to the default. */
    private int resolveMaxTokens( GenerationConfig config )
    {
        if ( config != null && config.maxOutputTokens != null )
            return config.maxOutputTokens;
        return DEFAULT_MAX_TOKENS;
    }

    private static int nvl( Integer value )
    {
        return value != null ? value : 0;
    }
}
