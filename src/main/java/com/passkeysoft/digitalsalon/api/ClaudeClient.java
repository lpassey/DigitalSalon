package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.svn.FileStore;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static com.passkeysoft.digitalsalon.api.ClaudeClient.ClaudeBlock.text;
import static com.passkeysoft.digitalsalon.api.MimeTypeDetector.isText;
import static com.passkeysoft.digitalsalon.api.MimeTypeDetector.looksLikeText;
import static com.passkeysoft.digitalsalon.dto.GenerationConfig.ToolChoice.NONE;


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
 *   <li>{@link AiResponsePart} with matching modelId &rarr; {@code assistant}</li>
 *   <li>{@link ToolCallPart} with matching modelId &rarr; {@code assistant}</li>
 *   <li>Everything else &rarr; {@code user} (collapsed into XML via
 *       {@link #collapseAndBridge(List)})</li>
 * </ul>
 * <p>Tool results travel in a {@code user} message as content blocks of
 * {@code type: "tool_result"} with a {@code tool_use_id} referencing the
 * corresponding tool call &mdash; but only when the matching tool call was itself
 * native (i.e., made by the target model). Tool results whose matching call
 * was made by another model appear in the XML narrative only.</p>
 *
 * <h2>Content block types</h2>
 * <ul>
 *   <li>{@code text} &mdash; plain text; may carry {@code citations} (ignored)</li>
 *   <li>{@code thinking} &mdash; extended reasoning block; carries opaque
 *       {@code thinking} text and a {@code signature} for round-tripping</li>
 *   <li>{@code tool_use} &mdash; tool call from the model; carries {@code id},
 *       {@code name}, and {@code input} map</li>
 *   <li>{@code tool_result} &mdash; tool result from the client; carries
 *       {@code tool_use_id} and {@code content}</li>
 *   <li>{@code document} &mdash; file reference; source type is either
 *       {@code "base64"} (inline bytes) or {@code "file"} (Files API ID)</li>
 * </ul>
 *
 * <h2>Exchange iteration strategy</h2>
 * <p>Exchanges attributable to the target model (via {@link AiResponsePart}
 * or {@link ToolCallPart} with matching {@code modelId}) are translated
 * directly to assistant-role {@link ClaudeMessage} objects via
 * {@link #buildBlocks}. All other Exchanges accumulate in a cache. When an
 * assistant-role Exchange is encountered, the cache is flushed via
 * {@link #collapseAndBridge(List)} &mdash; producing a single user-role message
 * containing XML narrative history &mdash; before the assistant turn is added.
 * File references found in cached Exchanges are also accumulated as native
 * document blocks and prepended to the flushed user message so Claude can
 * read the actual file content.</p>
 *
 * <h2>Native tool result handling</h2>
 * <p>When the target model makes a tool call, the tool call ID is saved in
 * {@code nativeToolCallIds}. When the matching {@link ToolResultPart} is
 * encountered, it is emitted natively into {@code docBlockCache} rather than
 * into the XML narrative &mdash; avoiding double-billing for potentially large tool
 * results. Tool results whose matching call was made by another model (and
 * therefore does not appear in {@code nativeToolCallIds}) go into the exchange
 * cache and appear in the XML in full.</p>
 *
 * <h2>Thinking (extended reasoning)</h2>
 * <p>Only available on models where {@link #supportsThinking(String)} is
 * true (Claude 3.5 Sonnet and newer, Claude 3.7 Sonnet and newer).
 * When enabled, thinking blocks appear in the response before text blocks.
 * The {@code signature} on each thinking block must be round-tripped in
 * subsequent requests &mdash; it is stored as {@code thoughtSignature} in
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
 * <p>Unlike Gemini, Anthropic DOES use tool call IDs &mdash; the {@code id}
 * field on tool_use blocks is stable and must be round-tripped in
 * tool_result blocks. {@link AIResponse#toolCallId} is
 * populated from this field.</p>
 *
 * <h2>File references &mdash; dual-mode handling</h2>
 * <p>Anthropic supports two ways to reference files in document blocks:</p>
 * <ul>
 *   <li><strong>Base64 inline</strong>: file bytes are read from the local
 *       filesystem and embedded directly in the request as a
 *       {@code {"type":"base64","media_type":"...","data":"..."}} source.
 *       This is the path taken when {@code fileKey} is a local filesystem
 *       path (i.e., when MCP has not yet uploaded the file via the Files API,
 *       or when the Files API is not in use).</li>
 *   <li><strong>Files API reference</strong>: when {@code fileKey} is an
 *       Anthropic file ID (begins with {@code "file_"}), the document source
 *       is {@code {"type":"file","file_id":"..."}}. This avoids re-uploading
 *       large files on every request and requires the
 *       {@code anthropic-beta: files-api-2025-04-14} header.</li>
 * </ul>
 * <p>The MCP determines which path to take by managing the provider file ID
 * cache in {@code anthropic_files.properties}. If a file ID is cached, MCP
 * hydrates {@code FileReferencePart.fileKey} with the Anthropic file ID
 * before calling {@link #buildRequestBody}. If no cache entry exists, MCP
 * calls {@link #uploadFile} to obtain an ID, caches it, then hydrates.</p>
 *
 * <h2>Files API empirical status</h2>
 * <p>The Anthropic Files API was launched in beta on 2025-04-14. It is
 * accessed via {@code https://api.anthropic.com/v1/files} with the header
 * {@code anthropic-beta: files-api-2025-04-14}. Files persist until
 * explicitly deleted (no expiry, unlike Gemini's 48-hour limit). Empirical
 * validation against the real API is pending per §4.14.</p>
 */
@SuppressWarnings("StringBufferReplaceableByString")
public class ClaudeClient extends AIClient
{
//    enum ROLE { user, assistant }

    // =========================================================================
    // Wire-format inner classes &mdash; declared before fields per §4.19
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
        public List<ClaudeBlock>   system;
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

        public String            role;
        public List<ClaudeBlock> content;

        ClaudeMessage( String role, List<ClaudeBlock> content )
        {
            this.role    = role;
            this.content = content;
        }
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class Caller
    {
        public String type;
        public String tool_id;

        Caller() {}
    }

    /**
     * A content block within a message. The {@code type} field determines
     * which other fields are populated. Unused fields are null and omitted
     * by Jackson.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    @JsonPropertyOrder({ "type", "text", "signature", "tool_use_id", "content" })
    static class ClaudeBlock
    {
        ClaudeBlock() {}

        /** Block type: text, thinking, tool_use, tool_result, document. others */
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

        public Caller caller;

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

        /**
         * For type=document: the document source. May be a base64 source
         * or a Files API file reference &mdash; see {@link ClaudeDocumentSource}.
         */
        public ClaudeDocumentSource source;

        /**
         * For type=text: inline citations supporting this text block, if any.
         * Each citation identifies the web-search result that provided evidence
         * for the passage. Null for text blocks produced without web search.
         */
        public List<ClaudeCitation> citations;

        // Static factory helpers for clean block construction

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

        /** Creates a document block with inline base64-encoded bytes. */
        static ClaudeBlock documentBase64( String mediaType, String base64Data )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type        = "document";
            block.source      = ClaudeDocumentSource.base64( mediaType, base64Data );
            return block;
        }

        /**
         * Creates a document block referencing a file previously uploaded
         * via the Anthropic Files API.
         *
         * @param fileId the Anthropic file ID, e.g. {@code "file_011CNha..."}
         */
        static ClaudeBlock documentFileId( String fileId )
        {
            ClaudeBlock block = new ClaudeBlock();
            block.type        = "document";
            block.source      = ClaudeDocumentSource.fileReference( fileId );
            return block;
        }
    }

    /*
          "type": "web_search_result",
          "title": "Web search tool - Claude Platform Docs",
          "url": "https://platform.claude.com/docs/en/agents-and-tools/tool-use/web-search-tool",
          "encrypted_content": "ErEa==",
          "page_age": null

     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class WebSearchResult
    {
        public String title;
        public String url;
        public String page_age;
    }


    /**
     * A single citation attached to a text response block, indicating which
     * web-search result was drawn upon to produce that specific passage.
     *
     * <p>{@code citedText} is the verbatim excerpt from the source page
     * (≤ 150 characters per API spec). It is the raw evidence, and may differ
     * substantially from the Claude-authored text in the enclosing block.
     * {@code encryptedIndex} is an opaque multi-turn conversation-state token;
     * it must be passed back verbatim in subsequent turns and is not resolvable
     * via any external HTTP endpoint.</p>
     */
    @SuppressWarnings("unused")
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ClaudeCitation
    {
        /** Verbatim excerpt from the cited source page (≤ 150 chars). */
        @JsonProperty( "cited_text" )
        public String citedText;

        /** URL of the cited source page. */
        public String url;

        /** Title of the cited source page. */
        public String title;

        /**
         * Opaque multi-turn state token. Must be passed back verbatim in
         * subsequent turns; not resolvable via any external HTTP endpoint.
         */
        @JsonProperty( "encrypted_index" )
        public String encryptedIndex;

        public String text;
    }


    /**
     * The source of a document content block. Supports two variants:
     * <ul>
     *   <li>{@code type: "base64"} &mdash; inline base64-encoded file bytes.
     *       Used when the file has not been uploaded to the Files API,
     *       or when the Files API is not in use.</li>
     *   <li>{@code type: "file"} &mdash; reference to a file previously uploaded
     *       via the Anthropic Files API. Only the {@code file_id} field is
     *       populated. Requires the {@code anthropic-beta: files-api-2025-04-14}
     *       header on the messages request.</li>
     * </ul>
     *
     * <p>Jackson will serialize only non-null fields, so base64 documents
     * will include {@code media_type} and {@code data} but not
     * {@code file_id}, and file-reference documents will include only
     * {@code file_id}.</p>
     */
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeDocumentSource
    {
        ClaudeDocumentSource() {}

        /** Source type: {@code "base64"} or {@code "file"}. */
        public String type;

        /** For type=base64: the MIME type of the file. */
        @JsonProperty( "media_type" )
        public String mediaType;

        /** For type=base64: the base64-encoded file bytes. */
        public String data;

        /**
         * For type=file: the Anthropic file ID returned by the Files API,
         * e.g. {@code "file_011CNha8iCJcU1wXNR6q4V8w"}.
         */
        @JsonProperty( "file_id" )
        public String fileId;

        static ClaudeDocumentSource base64( String mediaType, String data )
        {
            ClaudeDocumentSource source = new ClaudeDocumentSource();
            source.type      = "base64";
            source.mediaType = mediaType;
            source.data      = data;
            return source;
        }

        static ClaudeDocumentSource fileReference( String fileId )
        {
            ClaudeDocumentSource source = new ClaudeDocumentSource();
            source.type   = "file";
            source.fileId = fileId;
            return source;
        }
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeTool
    {
        public String   type;
        public String   name;
        public String   description;

        @JsonProperty( "input_schema" )
        public JsonNode inputSchema;

        @JsonProperty( "output_schema" )
        public JsonNode outputSchema;


        ClaudeTool() {}
    }

    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeToolChoice
    {
        ClaudeToolChoice() {}

        /** Values: auto, any, tool (for specific tool), none. */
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
        public String  type = "enabled";

        @JsonProperty( "budget_tokens" )
        public Integer budgetTokens;

        ClaudeThinking( int budgetTokens )
        {
            this.budgetTokens = budgetTokens;
        }
    }


    // -------------------------------------------------------------------------
    // Files API wire-format classes
    // -------------------------------------------------------------------------

    /**
     * Response body from a successful file upload or file list entry.
     * Both the upload response and each entry in the list response share
     * this structure.
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ClaudeFileObject
    {
        ClaudeFileObject() {}

        /** Unique file ID, e.g. {@code "file_011CNha8iCJcU1wXNR6q4V8w"}. */
        public String id;

        /** Always {@code "file"}. */
        public String type;

        /** The original filename provided at upload time. */
        public String filename;

        /** MIME type of the file. */
        @JsonProperty( "mime_type" )
        public String mimeType;

        /** File size in bytes. */
        @JsonProperty( "size_bytes" )
        public Long   sizeBytes;

        /** ISO-8601 creation timestamp. */
        @JsonProperty( "created_at" )
        public String createdAt;

        /**
         * Whether this file can be downloaded. Only files created by the
         * code execution tool or skills are downloadable &mdash; uploaded files
         * are not.
         */
        public Boolean downloadable;
    }

    /**
     * Response body from the Files API list endpoint ({@code GET /v1/files}).
     */
    @JsonIgnoreProperties( ignoreUnknown = true )
    static class ClaudeFileListResponse
    {
        ClaudeFileListResponse() {}

        public List<ClaudeFileObject> data;

        /** Pagination: true if there are more files after this page. */
        @JsonProperty( "has_more" )
        public Boolean hasMore;

        /** Pagination: ID of the first file in this page. */
        @JsonProperty( "first_id" )
        public String firstId;

        /** Pagination: ID of the last file in this page. */
        @JsonProperty( "last_id" )
        public String lastId;
    }


    // -------------------------------------------------------------------------
    // Response wire-format classes
    // -------------------------------------------------------------------------

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeResponse
    {
        ClaudeResponse() {}

        public String            id;
        public String            type;
        public String            role;
        public List<ClaudeBlock> content;
        public String            model;

        @JsonProperty( "stop_reason" )
        public String            stopReason;

        public ClaudeUsage       usage;
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeUsage
    {
        @JsonProperty( "input_tokens" )
        public Integer inputTokens = 0;

        @JsonProperty( "output_tokens" )
        public Integer outputTokens = 0;

        @JsonProperty( "cache_creation_input_tokens" )
        public Integer cacheCreationInputTokens = 0;

        @JsonProperty( "cache_read_input_tokens" )
        public Integer cacheReadInputTokens = 0;

        ClaudeUsage() {}
    }

    @JsonIgnoreProperties( ignoreUnknown = true )
    @JsonInclude( JsonInclude.Include.NON_NULL )
    static class ClaudeErrorResponse
    {
        ClaudeErrorResponse() {}

        public String      type;
        public ClaudeError error;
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
//    private static final String ANTHROPIC_FILES_ENDPOINT =
//            "https://api.anthropic.com/v1/files";

     /* *
     * Prefix that all Anthropic Files API file IDs begin with.
     * Used to distinguish a hydrated file ID from a local filesystem path
     * in {@link #buildDocumentBlock}.
     */
//    private static final String ANTHROPIC_FILE_ID_PREFIX = "file_";

    /**
     * Boundary string for multipart/form-data file upload requests.
     */
    private static final String MULTIPART_BOUNDARY = "DigitalSalonBoundary42";

    private static final int DEFAULT_MAX_TOKENS = 8192;

    /**
     * Default thinking budget in tokens when reasoning effort is requested
     * but no explicit budget is set.
     */
    private static final int DEFAULT_THINKING_BUDGET = 8000;

    private final String anthropicVersion;
    private final String anthropicBetaFiles;

    // =========================================================================
    // Constructors
    // =========================================================================

    /** Production constructor. */
    public ClaudeClient( HttpClient httpClient, Path programDataDirectory,
            String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );

        Properties anthropicProps = new Properties();
        Path propsFile = programDataDirectory.resolve( "anthropic.properties" );
        if (Files.exists( propsFile ))
        {
            try ( var in = Files.newInputStream( propsFile ) )
            {
                anthropicProps.load( in );
            }
            catch (java.io.IOException e)
            {
                // Non-fatal -- fall through to defaults.
            }
        }
        anthropicVersion   = anthropicProps.getProperty( "anthropic.version",
                "2023-06-01" );
        anthropicBetaFiles = anthropicProps.getProperty( "anthropic.beta.files",
                "files-api-2025-04-14" );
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
        return endpoint;
    }

    // -------------------------------------------------------------------------
    // Initialization exchange cache
    // -------------------------------------------------------------------------

    private ClaudeMessage cachedInitUserMessage    = null;
    private ClaudeMessage cachedInitAssistantMessage = null;

    private static final String INIT_PROMPT =
            "Review the system instruction you have been given. " +
                    "Acknowledge the constraints and identify which you " +
                    "expect to be hardest to follow consistently.";

    private List<ClaudeMessage> ensureInitExchange( String apiKey, String model,
            List<String> systemInstructions )
    {
        if (null == cachedInitUserMessage || null == cachedInitAssistantMessage) try
        {
            // Serialize system instructions as Anthropic text blocks.
            List<Map<String, String>> sysBlocks = new ArrayList<>();
            if (null != systemInstructions)
            {
                for (String instruction : systemInstructions)
                    sysBlocks.add( Map.of( "type", "text", "text", instruction ) );
            }

            String requestBody = """
                {
                  "model": "%s",
                  "max_tokens": 1024,
                  "system": %s,
                  "messages": [
                    {"role": "user", "content": %s}
                  ]
                }
                """.formatted(
                    model,
                    MAPPER.writeValueAsString( sysBlocks ),
                    MAPPER.writeValueAsString( INIT_PROMPT ) );

            HttpRequest request = HttpRequest.newBuilder()
                    .uri( URI.create( getEndpointUrl( model, "" ) ) )
                    .header( "Content-Type",      "application/json" )
                    .header( "x-api-key",         apiKey )
                    .header( "anthropic-version", anthropicVersion )
                    .header( "anthropic-beta",    anthropicBetaFiles )
                    .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString() );

            if (response.statusCode() == 200)
            {
                JsonNode root = MAPPER.readTree( response.body() );
                String responseText = root.path( "content" )
                        .path( 0 )
                        .path( "text" )
                        .asText( null );

                if (null != responseText)
                {
                    cachedInitUserMessage = new ClaudeMessage( "user",
                            List.of( text( INIT_PROMPT ) ) );
                    cachedInitAssistantMessage = new ClaudeMessage( "assistant",
                            List.of( text( responseText ) ) );
                }
            }
        }
        catch (Exception e)
        {
            // Non-fatal — proceed without priming exchange.
        }

        if (null == cachedInitUserMessage || null == cachedInitAssistantMessage)
            return Collections.emptyList();
        return List.of( cachedInitUserMessage, cachedInitAssistantMessage );
    }

    /**
     * Builds the Anthropic Messages API JSON request body from a canonical
     * AIRequest and GenerationConfig.
     *
     * <p>Exchange iteration strategy: Exchanges attributable to the target
     * model (via {@link AiResponsePart} or {@link ToolCallPart} with matching
     * {@code modelId}) are translated directly to assistant-role
     * {@link ClaudeMessage} objects via {@link #buildBlocks}. All other
     * Exchanges accumulate in a cache. When an assistant-role Exchange is
     * encountered, the cache is flushed via {@link #collapseAndBridge(List)}
     * &mdash; producing a single user-role message containing XML narrative history
     * &mdash; before the assistant turn is added.</p>
     *
     * <p>File references found in cached Exchanges are accumulated as native
     * document blocks and prepended to the flushed user message so Claude can
     * read the actual file content. Each unique file is included only once per
     * request to avoid double-billing (deduplicated by {@code fileKey}).</p>
     *
     * <p>Tool results whose matching tool call was made by the target model
     * are emitted natively as {@code tool_result} blocks alongside the XML,
     * avoiding double-billing for large tool results. Tool results whose
     * matching call was made by another model go into the XML in full.</p>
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
           int              modelParticipantId,
           String           apiKey,
           FileStore        fileStore  )
    {
        boolean thinking = supportsThinking( modelId );

        // Step 1: Walk exchanges, routing assistant-role turns directly and
        // accumulating user-role turns in a cache for XML collapse.
        // File references from cached exchanges are accumulated separately
        // so Claude receives native document blocks alongside the XML narrative.
        List<Exchange>      exchangeCache = new ArrayList<>();
        List<ClaudeBlock>   docBlockCache = new ArrayList<>();
        List<ClaudeMessage> messages = new ArrayList<>();

        // Tracks tool call IDs issued by the target model in this request.
        // Used to determine whether a ToolResultPart should be emitted
        // natively (matching call was by this model) or in the XML narrative
        // (matching call was by another model).
        Set<String> nativeToolCallIds = new HashSet<>();

        // Turn 0: pre-scan the last exchange for a FileReferencePart and inject
        // file content as the very first message, before all conversation history.
        // This maximises attention-span visibility (selective amnesia pattern).
        Exchange ultimateExchange = aiRequest.exchanges.getLast();
        for ( Part part : ultimateExchange.parts )
        {
            if ( part instanceof FileReferencePart fileRef )
            {
                byte[] fileBytes = fileStore.readBytes( fileRef.localFilePath );
                if (null != fileBytes)
                {
                    String filename = Path.of( fileRef.localFilePath ).getFileName().toString();
                    String labelText = "What follows is the contents of " + fileRef.localFilePath;

                    ClaudeBlock contentBlock = null;
                    if ("application/pdf".equals( fileRef.mimeType ))
                    {
                        contentBlock = ClaudeBlock.documentBase64(
                                "application/pdf",
                                Base64.getEncoder().encodeToString( fileBytes ) );
                    }
                    else
                    {
                        if ((fileRef.mimeType.contains( "octet-stream" )
                                && looksLikeText( fileBytes ))
                                || (isText( fileRef.mimeType ).contains( "text" ))
                        )
                        {
                            // This assumes UTF-8. UTF-16 and other encodings
                            //  will be misclassified or incorrectly decoded unless
                            //  encoding detection is added.
                            {
                                contentBlock = text( fileContentAsText( fileBytes, filename, fileRef.mimeType ) );
                            }
                        }
                    }
                    if (null != contentBlock)
                    {
                        messages.add( new ClaudeMessage( "user",
                                List.of( text( labelText ), contentBlock ) ) );
                        messages.add( new ClaudeMessage( "assistant",
                                List.of( text( fileRef.localFilePath + " received." ) ) ) );
                        break;
                    }
                }
            }
        }
        /* special for claude, because it can't be trusted to follow system instructions. */
        if ( null != generationConfig && !generationConfig.systemInstructions.isEmpty() )
            messages.addAll( ensureInitExchange(
                    apiKey, modelId, generationConfig.systemInstructions ) );


        for ( Exchange exchange : aiRequest.exchanges.subList( 0, aiRequest.exchanges.size() - 1 ) )
        {
            ROLE role = projectRole( exchange, modelParticipantId );

            if ( ROLE.assistant.equals( role ) )
            {
                // Flush accumulated user-role cache before this assistant turn.
                flushCache( exchangeCache, docBlockCache, messages );

                // Track tool call IDs so matching tool results can be
                // identified as native when encountered later.
                for ( Part part : exchange.parts )
                {
                    if (   part instanceof ToolCallPart tc
                        && tc.toolCallId != null
                        && tc.participantId == modelParticipantId )
                        nativeToolCallIds.add( tc.toolCallId );
                }

                // Translate this assistant-role exchange directly to blocks.
                List<ClaudeBlock> blocks = buildBlocks( exchange, modelParticipantId, thinking );
                if ( !blocks.isEmpty() )
                    messages.add( new ClaudeMessage( "assistant",
                            new ArrayList<>( blocks ) ) );
            }
            else
            {
                boolean addToExchangeCache = true;

                // Accumulate file references as native document blocks.
                // Deduplicate by fileKey &mdash; same file should not be passed
                // twice as a document block in one request.
                for ( Part part : exchange.parts )
                {
                    if (   part instanceof ToolResultPart tr
                        && nativeToolCallIds.contains( tr.toolCallId ) )
                    {
                        // The matching tool call was made by this model &mdash;
                        // emit the result natively to avoid double-billing
                        // for potentially large tool result content.
                        // The exchange is NOT added to the XML cache.
                        docBlockCache.add( ClaudeBlock.toolResult(
                                tr.toolCallId, tr.resultJson ) );
                        addToExchangeCache = false;
                    }
                }
                // Accumulate in the exchange cache for XML collapse.
                if (addToExchangeCache)
                    exchangeCache.add( exchange );
            }
        }

        // Final flush &mdash; remaining cached exchanges after the loop ends.
        if (0 < flushCache( exchangeCache, docBlockCache, messages ))
        {
            // we flushed a user turn, so we need a synthetic system turn before the last user message
            messages.add( new ClaudeMessage( "assistant",
                    List.of( text( "[SYSTEM: Context reconstructed. Awaiting next contribution.]" ) ) ) );
        }
        if (  ultimateExchange.parts.getFirst() instanceof ToolResultPart tr
                && nativeToolCallIds.contains( tr.toolCallId ) )
        {
            // The matching tool call was made by this model &mdash;
            // emit the result natively to avoid double-billing
            // for potentially large tool result content.
            // The exchange is NOT added to the XML cache.
            docBlockCache.add( ClaudeBlock.toolResult(
                    tr.toolCallId, tr.resultJson ) );
        }
        else
        {
            exchangeCache.add( ultimateExchange );
        }
        flushCache( exchangeCache, docBlockCache, messages );


        // Step 2: Ensure the first message is user role.
        if ( messages.isEmpty() )
        {
            messages.add( new ClaudeMessage( "user",
                    List.of( text(
                            "[System: empty conversation]" ) ) ) );
        }
        else if ( "assistant".equals( messages.getFirst().role ) )
        {
            messages.addFirst( new ClaudeMessage( "user",
                    List.of( text(
                            "[System: conversation history begins "
                            + "with assistant turn]" ) ) ) );
        }

        // Step 3: Build the request object.
        ClaudeRequest request = new ClaudeRequest();
        request.model     = modelId;
        request.messages  = messages;

        if (null != generationConfig)
        {

            request.maxTokens = generationConfig.maxOutputTokens != null
                ? generationConfig.maxOutputTokens
                : DEFAULT_MAX_TOKENS;

            // System instruction goes at the top level, not as a message.
//            request.system = new ArrayList<>();
//            if (!generationConfig.systemInstructions.isEmpty())
//            {
//                generationConfig.systemInstructions.forEach( instruction -> {
//                    request.system.add( text( instruction) );
//                } );
//            }

            // Sampling parameters.
            request.temperature = generationConfig.temperature;
            request.stopSequences = generationConfig.stopSequences;

            // Thinking config &mdash; only for supporting models.
            if (thinking && generationConfig.reasoningEffort != null)
            {
                int budget = generationConfig.reasoningBudgetTokens != null
                             ? generationConfig.reasoningBudgetTokens
                             : switch (generationConfig.reasoningEffort)
                             {
                                 case MINIMAL -> 1024;
                                 case LOW -> 2048;
                                 case MEDIUM -> 8000;
                                 case HIGH -> 16000;
                                 case MAX -> 32000;
                             };
                request.thinking = new ClaudeThinking( budget );
            }

            // Tools &mdash; currently active tools only (no history re-declaration needed).
            if (generationConfig.tools != null && !generationConfig.tools.isEmpty())
                request.tools = buildClaudeTools( generationConfig.tools );
            if (generationConfig.useWebSearch)
            {
                if (null == request.tools)
                    request.tools = new ArrayList<>();
                ClaudeTool webSearch = new ClaudeTool();
                webSearch.type = "web_search_20250305";
                webSearch.name = "web_search";
                request.tools.add( webSearch );
                ClaudeTool webFetch = new ClaudeTool();
                webFetch.type = "web_fetch_20260318";
                webFetch.name = "web_fetch";
                request.tools.add( webFetch );
                generationConfig.systemInstructions.add( "When fetching a specific URL with "
                        + "web_fetch, if the result is url_not_accessible, use web_search to find "
                        + "an alternative source for the same content." );
            }
            // Tool choice policy.
            if (   generationConfig.toolChoice != null
                && !generationConfig.toolChoice.equals( NONE ) )
            {
                request.toolChoice = buildToolChoice( generationConfig );
            }
            request.system = new ArrayList<>();
            if (!generationConfig.systemInstructions.isEmpty())
                generationConfig.systemInstructions.forEach(
                        instruction -> request.system.add( text( instruction ) ) );
        }
        return toJson( request );
    }


    // Returns {mergedText, overlapLengthAsString}; overlapLength is -1 if no overlap found.
    private static String[] tryMerge( String a, String b )
    {
        NormalizedText normA = normalize( a );
        NormalizedText normB = normalize( b );

        int[] match = longestCommonSubstring( normA.text, normB.text );
        int matchLength = match[ 0 ];

        if (matchLength == 0)
        {
            return new String[] { a + " " + b, "-1" };
        }

        int startA = match[ 1 ];
        int startB = match[ 2 ];

        int origStartA = normA.origIndex[ startA ];
        int origEndA = normA.origIndex[ startA + matchLength - 1 ] + 1;
        int origStartB = normB.origIndex[ startB ];
        int origEndB = normB.origIndex[ startB + matchLength - 1 ] + 1;

        String prefixA = a.substring( 0, origStartA );
        String suffixA = a.substring( origEndA );
        String prefixB = b.substring( 0, origStartB );
        String suffixB = b.substring( origEndB );

        String sharedText = (origEndA - origStartA >= origEndB - origStartB)
                ? a.substring( origStartA, origEndA )
                : b.substring( origStartB, origEndB );

        // Prefer whichever prefix/suffix is longer, on the assumption that a
        // shorter (possibly empty) one just means that string starts/ends at
        // the shared text rather than carrying extra context.
        String chosenPrefix = prefixA.length() >= prefixB.length() ? prefixA : prefixB;
        String chosenSuffix = suffixA.length() >= suffixB.length() ? suffixA : suffixB;

        return new String[] { chosenPrefix + sharedText + chosenSuffix, String.valueOf( matchLength ) };
    }

    // Standard O(n*m) DP longest-common-substring; returns {length, startInX, startInY}.
    private static int[] longestCommonSubstring( String x, String y )
    {
        int[][] table = new int[ x.length() + 1 ][ y.length() + 1 ];
        int bestLength = 0, bestEndX = 0, bestEndY = 0;

        for (int i = 1; i <= x.length(); i++)
        {
            for (int j = 1; j <= y.length(); j++)
            {
                if (x.charAt( i - 1 ) == y.charAt( j - 1 ))
                {
                    table[ i ][ j ] = table[ i - 1 ][ j - 1 ] + 1;
                    if (table[ i ][ j ] > bestLength)
                    {
                        bestLength = table[ i ][ j ];
                        bestEndX = i;
                        bestEndY = j;
                    }
                }
            }
        }

        return new int[] { bestLength, bestEndX - bestLength, bestEndY - bestLength };
    }

//    private static int overlapLength( String head, String tail )
//    {
//        int max = Math.min( head.length(), tail.length() );
//        for (int len = max; len > 0; len--)
//        {
//            if (head.regionMatches( head.length() - len, tail, 0, len )) return len;
//        }
//        return 0;
//    }

    // Builds a normalized (lowercased, quote-unified, hyphen-linebreak-collapsed,
    // whitespace-collapsed) copy of the string, with an index map back to the
    // original string's character positions.
    private static NormalizedText normalize( String original )
    {
        StringBuilder normalized = new StringBuilder();
        List< Integer > origIndexList = new ArrayList<>();

        int i = 0;
        while (i < original.length())
        {
            char c = original.charAt( i );

            if ('-' == c && i + 1 < original.length() && Character.isWhitespace( original.charAt( i + 1 ) ))
            {
                int j = i + 1;
                while (j < original.length() && Character.isWhitespace( original.charAt( j ) ))
                {
                    j++;
                }
                i = j;
                continue;
            }

            char normalizedChar = Character.toLowerCase( unifyPunctuation( c ) );

            if (Character.isWhitespace( normalizedChar ))
            {
                normalizedChar = ' ';
                if (!normalized.isEmpty() && ' ' == normalized.charAt( normalized.length() - 1 ))
                {
                    i++;
                    continue;
                }
            }

            normalized.append( normalizedChar );
            origIndexList.add( i );
            i++;
        }

        int[] origIndex = new int[ origIndexList.size() ];
        for (int k = 0; k < origIndex.length; k++)
        {
            origIndex[ k ] = origIndexList.get( k );
        }

        return new NormalizedText( normalized.toString(), origIndex );
    }

    private static char unifyPunctuation( char c )
    {
        if ('\u2018' == c || '\u2019' == c) return '\'';
        if ('\u201C' == c || '\u201D' == c) return '"';
        return c;
    }

    private static final class NormalizedText
    {
        final String text;
        final int[] origIndex;

        NormalizedText( String text, int[] origIndex )
        {
            this.text = text;
            this.origIndex = origIndex;
        }
    }

    public static String mergeWithOverlap( String textA, String textB )
    {
        List< String > fragments = new ArrayList<>();
        splitOnEllipsis( textA, fragments );
        splitOnEllipsis( textB, fragments );

        while (fragments.size() > 1)
        {
            int bestI = -1, bestJ = -1, bestOverlap = -1;
            String bestMerged = null;

            for (int i = 0; i < fragments.size(); i++)
            {
                for (int j = 0; j < fragments.size(); j++)
                {
                    if (i == j) continue;

                    String[] result = tryMerge( fragments.get( i ), fragments.get( j ) );
                    int overlapScore = Integer.parseInt( result[ 1 ] );
                    if (overlapScore > bestOverlap)
                    {
                        bestOverlap = overlapScore;
                        bestI = i;
                        bestJ = j;
                        bestMerged = result[ 0 ];
                    }
                }
            }

            if (bestOverlap <= 0) break;

            List< String > next = new ArrayList<>();
            for (int k = 0; k < fragments.size(); k++)
            {
                if (k != bestI && k != bestJ) next.add( fragments.get( k ) );
            }
            next.add( bestMerged );
            fragments = next;
        }

        StringBuilder joined = new StringBuilder();
        for (String fragment : fragments)
        {
            if (!joined.isEmpty())
                joined.append( " " );
            joined.append( fragment );
        }
        return joined.toString();
    }

    private static void splitOnEllipsis( String input, List< String > fragments )
    {
        for (String piece : input.split( "\\.\\.\\." ))
        {
            if (!piece.trim().isEmpty())
            {
                fragments.add( piece.trim() );
            }
        }
    }

    // Replaces the existing block-iteration loop in parseResponse().
    // Called after fromJson() succeeds and response.content is confirmed non-null.
    private List<AIResponsePair> parseBlocks( List<ClaudeBlock> blocks,
            int modelParticipantId,
            String modelId,
            String responseId,
            ClaudeUsage usage,
            FileStore fileStore )
    {
        String thoughtSignature = null;
        List<AIResponsePair> pairs    = new ArrayList<>();
        StringBuilder        preamble = new StringBuilder();
        //        List<ClaudeCitation> allCitations = new ArrayList<>();

        int i = 0;

        while ( i < blocks.size() )
        {
            ClaudeBlock block = blocks.get( i );
            if ( null == block.type )
            {
                i++;
                continue;
            }
            if (null != block.toolUseId)
            {
                ToolResultPart userTurn;
                // This is a response to an earlier tool use. find it and add this block.
                for (AIResponsePair pair : pairs)
                {
                    if (block.toolUseId.equals( pair.assistantTurn.toolCallId ))
                    {
                        switch (pair.assistantTurn.toolName)
                        {
                            case "code_execution" -> userTurn = buildCodeExecutionResultPart( block,
                                    modelParticipantId,
                                    modelId, fileStore );
                            case "web_fetch" ->
                                    userTurn = buildWebFetchResultPart( block, modelParticipantId,
                                            modelId,
                                            fileStore );
                            case "web_search" ->
                                    userTurn =
                                        buildWebSearchResultPart( block,  preamble, modelParticipantId, modelId, fileStore );
                            default -> userTurn = null; // make this real
                        }
                        pair.userTurn = userTurn;
                        break;
                    }

                    // the matching assistant.
                }
            }
            else switch ( block.type )
            {
                case "text" ->
                {
                    if ( null != block.citations )
                    {
                        // special block.
                        // start by adding the text as a blockquote.
                        ClaudeCitation cite = block.citations.getFirst();
                        String cited = cite.citedText;
//                        if (cited.endsWith( "..." ))
//                        {
//                            cited = cited.substring( 0, cited.length() - 3 ).stripTrailing();
//                        }

                        preamble.append( "\n\n> " ).append( mergeWithOverlap( block.text,  cited ));
                        preamble.append( " [" ).append( cite.title ).append( "] (" );
                        preamble.append( cite.url ).append( ")\n" );
//                        allCitations.addAll( block.citations );
                    }
                    else if ( null != block.text )
                    {
                        if ( !preamble.isEmpty() )
                            preamble.append( "\n" );
                        preamble.append( block.text );
                    }
                }
                case "thinking" ->
                {
                    // Capture the signature for round-tripping.
                    // The thinking text itself is not included in responseText.
                    if ( block.signature != null )
                        thoughtSignature = block.signature;
                }
                case "server_tool_use" ->
                {
                    AIResponse assistantTurn = AIResponse.forToolCalls(
                            modelParticipantId, modelId,
                            block.id, block.name, toJson( block.input ),
                            preamble.isEmpty() ? null : preamble.toString(),
                            null, null, 0, 0, 0 );
                    preamble.setLength( 0 );
                    pairs.add( new AIResponsePair( assistantTurn, null ) );
                }
                case "tool_use" ->
                {
                    if ( block.name != null )
                    {
                        String toolName = block.name;
                        String toolId =   block.id;
                        String toolArgs = toJson( block.input );

                        if  (!toolName.isBlank())
                        {
                            pairs.add( new AIResponsePair(
                                    AIResponse.forToolCalls( modelParticipantId, modelId, toolId,
                                            toolName, toolArgs, preamble.toString(),
                                            thoughtSignature, responseId,
                                            usage.inputTokens, usage.outputTokens, usage.cacheReadInputTokens ),
                                    null ) );
                            return pairs;       // tool use must be last.
                        }
                    }
                }
//                default -> i++;   // skip tool_result and code_execution_tool_result
                // at top level — consumed inside handleServerTool
            }
            i++;
        }

        // Whatever text accumulated after the last tool exchange is the final response.
        String finalText = preamble.isEmpty() ? null : preamble.toString();

        // token counts from usage go on this final response only, no user Turn.
        AIResponse finalResponse = AIResponse.forText( modelParticipantId, modelId, finalText,
                thoughtSignature, responseId, usage.inputTokens, usage.outputTokens, usage.cacheReadInputTokens );
        pairs.add( new AIResponsePair( finalResponse, null ));
        pairs = collapseWebSearch( pairs );     // This removes the web_search tool pair, and adds the sources to the grounding data.
        return pairs;
     }

    /**
     * Parses a {@code web_fetch_tool_result} block, writes the fetched content
     * to the salon's FileStore, and returns a ToolResultPart carrying the file
     * metadata.
     *
     * <p>The raw content is written to {@code fetch/{filename}} relative to the
     * FileStore root, where {@code filename} is derived from the URL's last path
     * segment. The returned ToolResultPart carries url, retrieved_at, title,
     * media_type, and local_path in its resultJson — never the raw content.</p>
     *
     * <p>If the FileStore write fails, the failure is logged and the
     * ToolResultPart is still returned with metadata intact; local_path will
     * reference a file that was not successfully written.</p>
     *
     * @param resultBlock the {@code web_fetch_tool_result} block; block.content
     *                    is a LinkedHashMap from Jackson deserialization
     * @param fileStore   the open FileStore for the current salon
     * @return a ToolResultPart with contributionId=0 (not yet persisted)
     */
    @SuppressWarnings("unchecked")
    private ToolResultPart buildWebFetchResultPart( ClaudeBlock resultBlock,
            int modelParticipantId,
            String modelId,
            FileStore fileStore )
    {
        Map<String, Object> outerContent = (Map<String, Object>) resultBlock.content;
        String url         = (String) outerContent.get( "url" );
        String retrievedAt = (String) outerContent.get( "retrieved_at" );

        Map<String, Object> innerContent = (Map<String, Object>) outerContent.get( "content" );
        String title = (String) innerContent.get( "title" );

        Map<String, Object> source    = (Map<String, Object>) innerContent.get( "source" );
        String              mediaType = (String) source.get( "media_type" );
        String              data      = (String) source.get( "data" );

        // Derive file extension from media type.
        String ext = switch ( null != mediaType ? mediaType : "" )
        {
            case "text/html"        -> "html";
            case "text/markdown"    -> "md";
            case "application/json" -> "json";
            default                 -> "txt";
        };

        // Derive base name from the last non-empty segment of the URL path.
        String baseName = "fetch";
        if ( null != url )
        {
            try
            {
                String urlPath = new java.net.URI( url ).getPath();
                if ( null != urlPath )
                {
                    String[] segments = urlPath.split( "/" );
                    for ( int j = segments.length - 1; j >= 0; j-- )
                    {
                        if ( !segments[j].isBlank() )
                        {
                            int dot = segments[j].lastIndexOf( '.' );
                            String candidate = dot > 0
                                    ? segments[j].substring( 0, dot )
                                    : segments[j];
                            if ( !candidate.isBlank() )
                            {
                                baseName = candidate;
                                break;
                            }
                        }
                    }
                }
            }
            catch ( Exception ignore ) {}
        }

        // Use forward slashes in the stored path for cross-platform consistency.
        String localPath = "fetch/" + baseName + "." + ext;
        fileStore.write( Path.of( localPath ), data );

        // Metadata only — raw content is in the FileStore, not in the database record.
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put( "url",          url );
        meta.put( "retrieved_at", retrievedAt );
        meta.put( "title",        title );
        meta.put( "media_type",   mediaType );
        meta.put( "local_path",   localPath );

        return new ToolResultPart(
                modelParticipantId, modelId,
                Instant.now(),
                0,
                "web_fetch",
                resultBlock.toolUseId,
                toJson( meta ),
                false );
    }

    /**
     * Parses a {@code code_execution_tool_result} block and returns a
     * ToolResultPart carrying the execution outcome.
     *
     * <p>The result JSON captures stdout, stderr, return_code, and — when
     * non-null — abort_reason. The {@code content} array within the result
     * block may carry binary artefacts produced by the execution; these are
     * not yet handled.</p>
     *
     * <p>TODO: when {@code content} is non-empty, write each artefact to
     * FileStore and record the paths in the result JSON rather than
     * inlining the binary data.</p>
     *
     * @param resultBlock the {@code code_execution_tool_result} block;
     *                    block.content is a LinkedHashMap from Jackson
     *                    deserialization
     * @param fileStore   the open FileStore for the current salon
     * @return a ToolResultPart with contributionId=0 (not yet persisted)
     */
    @SuppressWarnings("unchecked")
    private ToolResultPart buildCodeExecutionResultPart( ClaudeBlock resultBlock, int modelParticipantId,
            String modelId, FileStore fileStore )
    {
        Map<String, Object> content     = (Map<String, Object>) resultBlock.content;
        String              stdout      = (String)  content.get( "stdout" );
        String              stderr      = (String)  content.get( "stderr" );
        Integer             returnCode  = (Integer) content.get( "return_code" );
        String              abortReason = (String)  content.get( "abort_reason" );

        boolean isError = (null != returnCode && returnCode != 0) || null != abortReason;

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put( "return_code", returnCode );
        meta.put( "stdout",      stdout );
        meta.put( "stderr",      stderr );
        if ( null != abortReason )
            meta.put( "abort_reason", abortReason );

        return new ToolResultPart(
                modelParticipantId, modelId,
                Instant.now(),
                0,
                "code_execution",
                resultBlock.toolUseId,
                toJson( meta ),
                isError );
    }


    private ToolResultPart buildWebSearchResultPart( ClaudeBlock resultBlock, StringBuilder preamble,
            int modelParticipantId,
            String modelId, FileStore fileStore )
    {
        List<ClaudeCitation> results = MAPPER.convertValue(
                resultBlock.content,
                new TypeReference<>()
                {
                } );

        String contents;
        try
        {
            contents = MAPPER.writeValueAsString( results );
        }
        catch (JsonProcessingException e)
        {
            contents = resultBlock.content.toString();
        }
        return new ToolResultPart( modelParticipantId, modelId, Instant.now(), 0,
                "web_search_tool_result", resultBlock.toolUseId, contents, false  );
    }

    /* DEAD CODE retained in case it may need to be revived.


    // Returns the index of the first unconsumed block after this tool exchange.
    // Builds one AIResponsePair and appends it to pairs.
    private void handleServerTool( List<ClaudeBlock> blocks,
            int startIndex,
            StringBuilder preamble,
            int modelParticipantId,
            String modelId,
            List<AIResponsePair> pairs, FileStore fileStore )
            throws JsonProcessingException
    {
        ClaudeBlock block     = blocks.get( startIndex );
        String      toolId       = block.id;
        String      toolName     = block.name;
        int         i            = startIndex + 1;

        // scan the list of blocks for the tool result matching the tool id. maybe only one.
        while ( i < blocks.size() )
        {
            ClaudeBlock next = blocks.get( i );
            if ( null == next.type ) { i++; continue; }

            if ( "server_tool_use".equals( next.type ) )
            {
                AIResponse assistantTurn = AIResponse.forToolCalls(
                        modelParticipantId, modelId,
                        toolId, toolName, toJson( block.input ),
                        preamble.isEmpty() ? null : preamble.toString(),
                        null, null, 0, 0, 0 );

                pairs.add( new AIResponsePair( assistantTurn, null ) );
            }
            else if ( toolId.equals( next.toolUseId ) )
            {
                // Matching result found
                ToolResultPart userTurn = switch ( toolName )
                {
                    case "web_fetch"      -> buildWebFetchResultPart( next, modelParticipantId, modelId, fileStore );
                    case "web_search"     -> new ToolResultPart( modelParticipantId, modelId, Instant.now(), 0,
                            "web_search_tool_result", next.toolUseId, MAPPER.writeValueAsString( next.content ), false  );
//                            buildWebSearchResultPart( next,  modelParticipantId, modelId, fileStore );
                    case "code_execution" -> buildCodeExecutionResultPart( next, modelParticipantId, modelId, fileStore );
                    default               -> null;
                };

                AIResponse assistantTurn = AIResponse.forToolCalls(
                        modelParticipantId, modelId,
                        toolId, toolName, toJson( block.input ),
                        preamble.isEmpty() ? null : preamble.toString(),
                        null, null, 0, 0, 0 );

                pairs.add( new AIResponsePair( assistantTurn, userTurn ) );
//                return; //  i + 1;
            }
//            else
            {
                i++;
            }
        }

        // Sentinel: reached end of blocks without finding the matching result.
//        return blocks.size();
    }
*/

    /**
     * Parses an Anthropic Messages API JSON response into a canonical
     * {@link AIResponse}.
     *
     * @param httpResponse the raw HttpResponse from Anthropic
     * @param modelId      the model that produced this response
     * @return a canonical AIResponse; never null
     */
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> httpResponse,
            int modelParticipantId, String modelId, FileStore fileStore )
    {
        String rawResponseBody = httpResponse.body();   //the raw JSON string from Anthropic
        /*
        if (   rawResponseBody.contains( "\"citations\": [" )
            || rawResponseBody.contains( "web_search_tool_result" ))
        {
            try
            {
                Path debugFile = Files.createTempFile( "claude-websearch-", ".json" );
                Files.writeString( debugFile, rawResponseBody, StandardCharsets.UTF_8 );
//                log.info( "parseResponse: saved web-search response sample to " + debugFile );
            }
            catch ( IOException e )
            {
//                log.warning( "parseResponse: failed to save web-search response sample: " + e.getMessage() );
            }
        }
         */
        try
        {
            // Check for error response first
            ClaudeErrorResponse errorResponse =
                    fromJson( rawResponseBody, ClaudeErrorResponse.class );
            if (   errorResponse != null
                && "error".equals( errorResponse.type )
                && errorResponse.error != null )
            {
                return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId,
                        mapErrorType( errorResponse.error.type ),
                        errorResponse.error.message, responseId() ),
                        null ));
            }

            ClaudeResponse response =
                    fromJson( rawResponseBody, ClaudeResponse.class );

            if ( null == response )
            {
                return List.of( new AIResponsePair(
                        AIResponse.forFailure( modelParticipantId, modelId, "PARSE_ERROR",
                        "Failed to parse response body", responseId() ),
                        null ));
            }

            if ( "error".equals( response.type ) )
            {
                 return List.of( new AIResponsePair(
                         AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Response type was error: " + rawResponseBody, responseId() ),
                         null ));
            }

            if ( response.content == null || response.content.isEmpty() )
            {
                return List.of( new AIResponsePair(
                        AIResponse.forFailure( modelParticipantId, modelId, "INVALID_REQUEST",
                        "Response contained no content blocks", responseId() ),
                        null ));
            }

            StringBuilder textBuilder      = new StringBuilder();
            String        thoughtSignature = null;

            String toolName = null;
            String toolId   = null;
            String toolArgs = null;
            return parseBlocks( response.content, modelParticipantId, modelId, response.id, response.usage, fileStore );
        }
        catch ( Exception exception )
        {
            return List.of( new AIResponsePair( AIResponse.forFailure( modelParticipantId, modelId, "PARSE_ERROR",
                    "Exception parsing response: " + exception.getMessage(), responseId() ),
                    null ));
        }
    }

    List<AIResponsePair> collapseWebSearch( List<AIResponsePair> responses )
    {
        StringBuilder groundingBuilder = new StringBuilder();
        List<AIResponsePair> kept      = new ArrayList<>();

        for (AIResponsePair pair : responses)
        {
            AIResponse response = pair.assistantTurn;
            ToolResultPart result = pair.userTurn;
            if ("web_search".equals( response.toolName ))
            {
                try
                {
                    JsonNode args = MAPPER.readTree( pair.assistantTurn.argumentsJson );
                    groundingBuilder.append( "## Grounding Context (Anthropic Search)\n\n**Queries:** " )
                            .append( args.path( "query" ).asText() )
                            .append( "\n" );

                    // parse the resultJson field.
                    List<WebSearchResult> results =
                        MAPPER.readValue(
                            pair.userTurn.resultJson,
                                new TypeReference<>()
                                {
                                } );
                    groundingBuilder.append( "\n**Sources:**\n" );
                    for (WebSearchResult r : results)
                    {
                        groundingBuilder.append( "- [" ).append( r.title )
                                .append( "](" ).append( r.url ).append( ")" );
                        if (null != r.page_age)
                            groundingBuilder.append( " (" ).append( r.page_age ).append( ")" );
                        groundingBuilder.append( "\n" );
                    }
                }
                catch (JsonProcessingException ignore) {
                    // If we can't process the exception, just ignore the pair.
                    // Never, never, NEVER throw runtime exceptions.
                }
            }
            // Prepend sources section to whatever groundingMetadata already exists
            // on the final kept pair (e.g., a **Supported claims:** block from parseBlocks).
            else if (!groundingBuilder.isEmpty())
            {
                response.groundingMetadata = groundingBuilder.toString();
                kept.add( new AIResponsePair( response, result ) );
                groundingBuilder.setLength( 0 );
            }
            else
                kept.add( new AIResponsePair( response, result ));
         }
        return kept;
    }

    /**
     * Builds the HTTP request with Anthropic-specific headers.
     *
     * <p>The {@code anthropic-beta: files-api-2025-04-14} header is included
     * on all messages requests so that file ID references in document blocks
     * are accepted. Including it unconditionally is safe &mdash; Anthropic ignores
     * beta headers for features not being used in the request.</p>
     */
    @Override
    protected HttpRequest buildHttpRequest( String requestBody,
                                            String modelId,
                                            String apiKey )
    {
        return HttpRequest.newBuilder()
                .uri( URI.create( getEndpointUrl( modelId, apiKey )))
                .header( "Content-Type",      "application/json" )
                .header( "x-api-key",         apiKey )
                .header( "anthropic-version", anthropicVersion )
                .header( "anthropic-beta",    anthropicBetaFiles )
                .timeout( Duration.ofSeconds( 600 ) )
                .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                .build();
    }

    /**
     * Uploads a file to the Anthropic Files API and returns the file ID.
     * Required by AIClient interface. part of the upload process, which may be deprecated.
     *
     * <p>Uses a {@code multipart/form-data} POST to
     * {@code https://api.anthropic.com/v1/files}. The
     * {@code anthropic-beta: files-api-2025-04-14} header is required.
     * The response JSON contains an {@code id} field — e.g.,
     * {@code "file_011CNha8iCJcU1wXNR6q4V8w"} — which is returned as the
     * provider file reference for storage in the MCP's file ID cache.</p>
     *
     * <p>Unlike Gemini, Anthropic files do not expire automatically. They
     * persist until explicitly deleted via {@code DELETE /v1/files/{id}}.
     * The MCP therefore does not need to check expiry when looking up
     * cached Anthropic file IDs.</p>
     *
     * <p>Per §4.14, this implementation follows the documented API. It will
     * be corrected empirically against real API responses when an API key
     * is available.</p>
     *
     * @param fileContent the raw file bytes to upload
     * @param fileName    the display filename; used in the multipart header
     *                    and for MIME type detection
     * @param apiKey      the Anthropic API key
     * @return the Anthropic file ID string,
     *         e.g. {@code "file_011CNha8iCJcU1wXNR6q4V8w"}
     * @throws RuntimeException if the upload fails
     */
    @Override
    public String uploadFile( byte[] fileContent, String fileName, String apiKey )
    {
        String mimeType = MimeTypeDetector.getMimeType( fileContent, fileName );

        // Build multipart/form-data body. The Files API expects a single
        // "file" part containing the file bytes.
        String crlf = "\r\n";

        StringBuilder headerBuilder = new StringBuilder()
                .append( "--" ).append( MULTIPART_BOUNDARY ).append( crlf )
                .append( "Content-Disposition: form-data; name=\"file\"; " )
                .append( "filename=\"" ).append( fileName ).append( "\"" ).append( crlf )
                .append( "Content-Type: " ).append( mimeType )
                .append( crlf ).append( crlf );

        String footer = crlf + "--" + MULTIPART_BOUNDARY + "--" + crlf;

        byte[] headerBytes = headerBuilder.toString()
                .getBytes( java.nio.charset.StandardCharsets.UTF_8 );
        byte[] footerBytes = footer
                .getBytes( java.nio.charset.StandardCharsets.UTF_8 );

        byte[] body = new byte[
                headerBytes.length + fileContent.length + footerBytes.length ];
        System.arraycopy( headerBytes,  0, body, 0,                               headerBytes.length );
        System.arraycopy( fileContent,  0, body, headerBytes.length,              fileContent.length );
        System.arraycopy( footerBytes,  0, body, headerBytes.length + fileContent.length,
                footerBytes.length );

        HttpRequest request = HttpRequest.newBuilder()
                .uri( URI.create( filesEndpoint ))
                .header( "Content-Type",
                        "multipart/form-data; boundary=" + MULTIPART_BOUNDARY )
                .header( "x-api-key",         apiKey )
                .header( "anthropic-version", anthropicVersion )
                .header( "anthropic-beta",    anthropicBetaFiles )
                .timeout( Duration.ofSeconds( 300 ) )
                .POST( HttpRequest.BodyPublishers.ofByteArray( body ) )
                .build();

        HttpResponse<String> response;
        try
        {
            response = httpClient.send( request,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch ( Exception e )
        {
            throw new RuntimeException(
                    "uploadFile: HTTP request failed for " + fileName
                            + ": " + e.getMessage(), e );
        }

        String responseBody = response.body();
        if ( response.statusCode() != 200 )
        {
            throw new RuntimeException(
                    "uploadFile: Files API returned HTTP "
                            + response.statusCode() + " for " + fileName
                            + ": " + responseBody );
        }

        try
        {
            ClaudeFileObject fileObject =
                    fromJson( responseBody, ClaudeFileObject.class );

            if ( null == fileObject || null == fileObject.id )
            {
                throw new RuntimeException(
                        "uploadFile: response missing id field for "
                                + fileName + ": " + responseBody );
            }

            return fileObject.id;
        }
        catch ( Exception e )
        {
            throw new RuntimeException(
                    "uploadFile: failed to parse upload response for "
                            + fileName + ": " + e.getMessage(), e );
        }
    }


    /**
     * Returns all files currently stored on the Anthropic Files API for
     * the workspace associated with the given API key.
     *
     * <p>The Files API returns paginated results. This method follows the
     * {@code has_more} / {@code last_id} pagination cursor transparently
     * until all pages are exhausted.</p>
     *
     * <p>Response JSON shape per page:
     * <pre>
     * {
     *   "data": [
     *     { "id": "file_011CNha...", "type": "file",
     *       "filename": "paper.pdf", "mime_type": "application/pdf",
     *       "size_bytes": 1024000, "created_at": "2025-01-01T00:00:00Z",
     *       "downloadable": false },
     *     ...
     *   ],
     *   "has_more": false,
     *   "first_id": "file_011CNha...",
     *   "last_id": "file_011ZZZa..."
     * }
     * </pre>
     * </p>
     *
     * <p>Unlike Gemini files, Anthropic files have no expiration time.
     * The {@code expirationTime} field of each returned {@link ProviderFile}
     * is therefore always null.</p>
     *
     * @param apiKey the Anthropic API key
     * @return list of all {@link ProviderFile} descriptors; never null
     * @throws RuntimeException if the request fails
     */
    @Override
    public List<ProviderFile> getFileList( String apiKey )
    {
        List<ProviderFile> allFiles = new ArrayList<>();
        String             afterId  = null;

        do
        {
            String url = filesEndpoint
                    + ( null != afterId ? "?after_id=" + afterId : "" );

            HttpRequest request = HttpRequest.newBuilder()
                    .uri( java.net.URI.create( url ) )
                    .header( "x-api-key",         apiKey )
                    .header( "anthropic-version", anthropicVersion )
                    .header( "anthropic-beta",    anthropicBetaFiles )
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
                throw new RuntimeException(
                        "getFileList: request failed: " + e.getMessage(), e );
            }

            String body = response.body();
            if ( response.statusCode() != 200 )
            {
                throw new RuntimeException(
                        "getFileList: Files API returned HTTP "
                        + response.statusCode() + ": " + body );
            }

            try
            {
                ClaudeFileListResponse page =
                        fromJson( body, ClaudeFileListResponse.class );

                if ( page != null && page.data != null )
                {
                    for ( ClaudeFileObject file : page.data )
                    {
                        if ( null != file.id && null != file.filename )
                        {
                            // Anthropic file IDs are the canonical reference &mdash;
                            // there is no separate URI. Expiry is not applicable.
                            allFiles.add( new ProviderFile(
                                    file.id,        // uri
                                    file.filename,  // displayName
                                    file.id,        // name (same as uri)
                                    file.mimeType,  // mimeType
                                    null            // expirationTime &mdash; files persist until deleted
                            ) );
                        }
                    }

                    // Advance pagination cursor if more pages exist.
                    afterId = ( Boolean.TRUE.equals( page.hasMore )
                                && null != page.lastId )
                            ? page.lastId
                            : null;
                }
                else
                {
                    afterId = null;
                }
            }
            catch ( Exception e )
            {
                throw new RuntimeException(
                        "getFileList: failed to parse response: "
                        + e.getMessage(), e );
            }

        } while ( null != afterId );

        return Collections.unmodifiableList( allFiles );
    }

    /**
     * Required by AiClient interface. part of the upload process, which may be deprecated.
     * @param fileReference
     * @param apiKey
     */
    @Override
    public void deleteFile( String fileReference, String apiKey )
    {
    }

    // =========================================================================
    // Private &mdash; model version predicate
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
        if ( null == modelId ) return false;
        // claude-3-5-sonnet, claude-3-7-sonnet, claude-sonnet-4-x, claude-opus-4-x
        return modelId.contains( "sonnet-4" )
                || modelId.contains( "opus-4" )
                || modelId.contains( "3-7-sonnet" )
                || modelId.contains( "3-5-sonnet" );
    }


    // =========================================================================
    // Private &mdash; role projection
    // =========================================================================

    /**
     * Projects the Anthropic role for an Exchange.
     * AiResponsePart with matching modelId &rarr; assistant.
     * ToolCallPart with matching modelId &rarr; assistant.
     * Everything else &rarr; user (will be collapsed into XML narrative).
     */
//    private ROLE projectRole( Exchange exchange, int targetModelId )
//    {
//        for ( Part part : exchange.parts )
//        {
//            if ( part instanceof AiResponsePart aiPart
//                    && targetModelId == aiPart.participantId )
//                return ROLE.assistant;
//            if ( part instanceof ToolCallPart tcp
//                    && targetModelId == tcp.participantId )
//                // For ToolCallParts the participantId is the modelId
//                return ROLE.assistant;
//        }
//        return ROLE.user;
//    }


    // =========================================================================
    // Private &mdash; cache flush
    // =========================================================================

    /**
     * Flushes the exchange cache and document block cache into a single
     * user-role {@link ClaudeMessage} and appends it to {@code messages}.
     *
     * <p>The flushed user message contains:</p>
     * <ol>
     *   <li>All accumulated document blocks from {@code docBlockCache}
     *       (file references) &mdash; placed first so Claude can read the actual
     *       file content before the XML narrative that references it.</li>
     *   <li>A single text block containing the XML produced by
     *       {@link #collapseAndBridge(List)} from the exchange cache.</li>
     * </ol>
     *
     * <p>Does nothing if both caches are empty.</p>
     *
     * @param exchangeCache  accumulated non-assistant Exchanges; cleared on return
     * @param docBlockCache  accumulated document and tool_result ClaudeBlocks;
     *                       cleared on return
     * @param messages       the messages list to append the flushed turn to
     */
    private int flushCache( List<Exchange>    exchangeCache,
                             List<ClaudeBlock> docBlockCache,
                             List<ClaudeMessage> messages )
    {
        if ( exchangeCache.isEmpty() && docBlockCache.isEmpty() )
            return 0;

        List<ClaudeBlock> userBlocks = new ArrayList<>( docBlockCache );

        // XML narrative of the collapsed exchange history.
        if ( !exchangeCache.isEmpty() )
        {
            String xml = collapseAndBridge( exchangeCache );
            userBlocks.add( text( xml ) );
        }
        messages.add( new ClaudeMessage( "user", userBlocks ) );
        exchangeCache.clear();
        docBlockCache.clear();
        return userBlocks.size();
    }


    // =========================================================================
    // Private &mdash; block construction
    // =========================================================================

    /**
     * Builds a Claude document content block for a FileReferencePart.
     *
     * <p>If {@code fileKey} begins with "file_"
     * ({@code "file_"}), the file was previously uploaded via the Files API
     * and is referenced by ID. Otherwise, the file is read from the local
     * filesystem and embedded as base64.</p>
     *
     * <p>On read failure, returns a text block noting the unavailability
     * rather than throwing &mdash; a missing file should not abort the entire
     * request.</p>
     *
     * @param fileRef the file reference part to convert
     * @return a document ClaudeBlock; never null
     */
    private ClaudeBlock buildDocumentBlock( FileReferencePart fileRef )
    {
        if (   fileRef.remoteKey != null
            && fileRef.remoteKey.startsWith( "file_" ) )
        {
            // File was uploaded via the Files API &mdash; reference by ID.
            return ClaudeBlock.documentFileId( fileRef.remoteKey );
        }
        try
        {
            // fileKey is a local filesystem path &mdash; read and encode.
            byte[] bytes = Files.readAllBytes(
                    Path.of( fileRef.localFilePath ) );
            String base64 = Base64.getEncoder()
                    .encodeToString( bytes );
            return ClaudeBlock.documentBase64( fileRef.mimeType, base64 );
        }
        catch ( java.io.IOException e )
        {
            // File not readable &mdash; emit a text note rather than failing the request.
            return text(
                    "[File not available: " + fileRef.localFilePath + "]" );
        }
    }

    /**
     * Translates the Parts of an assistant-role Exchange into Anthropic
     * content blocks.
     *
     * <p>This method is only called for assistant-role exchanges (those
     * attributable to the target model). User-role exchanges are handled
     * entirely by {@link #collapseAndBridge(List)} and
     * {@link #flushCache}.</p>
     *
     * <p>Part types handled here:</p>
     * <ul>
     *   <li>{@link AiResponsePart}: if it carries a {@code thoughtSignature},
     *       a {@code thinking} block is prepended before the text block so
     *       that the model's prior reasoning state is preserved. The text
     *       is wrapped in a {@code <message>} XML element via
     *       {@link #formatAsMessage(Part)} for consistent attribution.</li>
     *   <li>{@link ToolCallPart}: becomes a {@code tool_use} block. The
     *       {@code toolCallId} is the Anthropic tool use ID.</li>
     *   <li>{@link TextPart}: becomes a {@code text} block wrapped in a
     *       {@code <message>} XML element via {@link #formatAsMessage(Part)}.</li>
     * </ul>
     * <p>FileReferencePart, ToolResultPart, and InlineDataPart do not appear
     * in assistant-role exchanges and are handled by
     * {@link #buildDocumentBlock} and {@link #flushCache}.</p>
     *
     * @param exchange      the assistant-role Exchange to translate
     * @param targetModelId the model being invoked
     * @param thinking      true if the model supports extended thinking
     * @return list of ClaudeBlocks, possibly empty
     */
    private List<ClaudeBlock> buildBlocks( Exchange exchange,
                                           int     targetModelId,
                                           boolean  thinking )
    {
        List<ClaudeBlock> blocks = new ArrayList<>();

        for ( Part part : exchange.parts )
        {
            if ( part instanceof ToolCallPart toolCall )
            {
                Map<String, Object> args = extractArgs( toolCall.argumentsJson );
                blocks.add( ClaudeBlock.toolUse(
                        toolCall.toolCallId,
                        toolCall.toolName,
                        args ) );
            }
            else if ( part instanceof ToolResultPart toolResult )
            {
                // Tool results from this model's own prior calls are passed
                // natively as tool_result blocks, not through the XML cache.
                blocks.add( ClaudeBlock.toolResult(
                        toolResult.toolCallId,
                        toolResult.resultJson ) );
            }
            else if ( part instanceof AiResponsePart aiPart
                    && targetModelId == aiPart.modelId )
            {
                // Round-trip the thought signature as a thinking block
                // before the text block, so the model can continue its
                // reasoning chain.
                if ( thinking && aiPart.thoughtSignature != null )
                {
                    blocks.add( ClaudeBlock.thinking(
                            "", aiPart.thoughtSignature ) );
                }
                // Wrap text in XML message element for consistent attribution.
                blocks.add( text( formatAsMessage( part ) ) );
            }
            else if ( part instanceof TextPart )
            {
                // Wrap text in XML message element for consistent attribution.
                blocks.add( text( formatAsMessage( part ) ) );
            }
            // FileReferencePart, ToolResultPart, InlineDataPart, ScarPart &mdash;
            // handled by buildDocumentBlock() and flushCache() for user-role
            // exchanges. Not expected in assistant-role exchanges.
        }

        return blocks;
    }


    // =========================================================================
    // Private &mdash; tools
    // =========================================================================

    /**
     * Builds the Anthropic tools array from the provided tool definitions.
     * Unlike Gemini, only currently active tools are declared &mdash; no history
     * re-declaration required.
     */
    private List<ClaudeTool> buildClaudeTools( List<ToolDefinition> toolDefinitions )
    {
        List<ClaudeTool> tools = new ArrayList<>();
        for ( ToolDefinition td : toolDefinitions )
        {
            if ( td.name == null || td.name.isBlank() ) continue;

            ClaudeTool tool = new ClaudeTool();
            tool.name        = td.name;
            tool.description = td.description;
            try
            {
                tool.inputSchema = MAPPER.readTree( td.inputSchema );
            }
            catch ( JsonProcessingException ignore )
            {
                // Never, never, NEVER throw runtime exceptions.
                tool.inputSchema = MAPPER.createObjectNode();
            }

            if (null != td.outputSchema) try
            {
                tool.outputSchema = MAPPER.readTree( td.outputSchema );
            }
            catch ( JsonProcessingException ignore )
            {
                // Never, never, NEVER throw runtime exceptions.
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
//            case NONE     -> new ClaudeToolChoice( "none", null );
            case SPECIFIC -> new ClaudeToolChoice( "tool", config.toolChoiceName );
            default -> null;
        };
    }


    // =========================================================================
    // Private &mdash; argument extraction
    // =========================================================================

    /**
     * Extracts the args map from a tool parameters JSON string.
     * If the JSON has the form {@code {"args":{...}}}, returns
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
    // Private &mdash; error type mapping
    // =========================================================================

    /**
     * Maps Anthropic error type strings to our canonical failure reason codes.
     *
     * @param anthropicErrorType the error type from the Anthropic response
     * @return a canonical failure reason code
     */
    private String mapErrorType( String anthropicErrorType )
    {
        if ( null == anthropicErrorType ) return "INVALID_REQUEST";
        return switch ( anthropicErrorType )
        {
            case "authentication_error"  -> "AUTH_ERROR";
            case "permission_error"      -> "AUTH_ERROR";
            case "not_found_error"       -> "INVALID_REQUEST";
            case "rate_limit_error"      -> "NETWORK_ERROR";
            case "api_error"             -> "NETWORK_ERROR";
            case "overloaded_error"      -> "NETWORK_ERROR";
            case "invalid_request_error" -> "INVALID_REQUEST";
            default                      -> "INVALID_REQUEST";
        };
    }
}
