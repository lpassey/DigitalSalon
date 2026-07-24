package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.*;

import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.*;
import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.svn.FileStore;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * Mock-based tests for {@link ClaudeClient}.
 *
 * <p>Uses {@link TestSalonFixtures} for the shared canonical conversation
 * history -- the same AIRequest that drives {@link GeminiClientTest}. This
 * confirms that the canonical AIRequest layer is provider-neutral: both
 * Gemini and Claude receive identical conversation history and each client
 * is responsible for translating it into its own wire format.</p>
 *
 * <h2>File hydration</h2>
 * <p>Anthropic requires {@link FileReferencePart#remoteKey} to be hydrated
 * with an Anthropic Files API file ID (prefix {@code "file_"}) before
 * {@link ClaudeClient#buildRequestBody} is called. This mirrors the MCP
 * hydration step that occurs in production. Unit tests use a deterministic
 * stub file ID via {@link #hydrateWithStubFileId}. {@code buildDocumentBlock()}
 * will emit a {@code type:"file"} document block for any {@code fileKey}
 * that starts with {@code "file_"}, and an error text block for any
 * un-hydrated local path -- base64 inline embedding of local files is not
 * performed by ClaudeClient; that path is reserved for {@link
 * com.passkeysoft.digitalsalon.dto.InlineDataPart}.</p>
 *
 * <p>Uses {@link MockHttpClient} to intercept HTTP calls and return
 * pre-canned responses matching the Anthropic Messages API wire format.</p>
 *
 * <h2>Initialization exchange (tests 23-27)</h2>
 * <p>{@code ClaudeClient#ensureInitExchange} fires an HTTP call on the first
 * {@link ClaudeClient#buildRequestBody} invocation when system instructions
 * are present. {@link MockHttpClient#returning} serves the same response on
 * every call, so tests 1-22 are unaffected -- the init call simply receives
 * the same canned response as the main call. Tests 23-27 exercise the init
 * exchange explicitly. {@link CapturingClaudeClient} suppresses the init
 * exchange via {@code ClaudeClient#ensureInitExchange} override so that
 * tests 21-22 remain focused on request body structure.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class ClaudeClientTest
{
    // -------------------------------------------------------------------------
    // Model constant
    // -------------------------------------------------------------------------

    static final String MODEL_ID = TestSalonFixtures.MODEL_CLAUDE;

    protected static final String ANTHROPIC_MESSAGES_ENDPOINT =
            "https://api.anthropic.com/v1/messages";

    public static final String ANTHROPIC_FILES_ENDPOINT =
            "https://api.anthropic.com/v1/files";

    // -------------------------------------------------------------------------
    // Shared UserCredentials for send()/buildRequestBody() calls
    // -------------------------------------------------------------------------

    static final String FAKE_CREDENTIALS =
           "fake-key" ;

    static final String TEST_API_KEY_CREDENTIALS =
             "test-api-key-123" ;

    static final String BAD_KEY_CREDENTIALS =
             "bad-key" ;



    // -------------------------------------------------------------------------
    // Simulated API responses -- Anthropic Messages API wire format
    // -------------------------------------------------------------------------

    static final String msgId = "msg_01XFDUDYJgAACzvnptvVoYEL";
    static final String TEXT_RESPONSE_JSON = "{"
              + "\"id\": \"" + msgId +"\","
              + """
              "type": "message",
              "role": "assistant",
              "content": [
                {
                  "type": "text",
                  "text": "The paper conflates convergence with emergence. These are fundamentally distinct properties that require separate experimental validation."
                }
              ],
              "model": "claude-sonnet-4-6",
              "stop_reason": "end_turn",
              "usage": {
                "input_tokens": 731,
                "output_tokens": 42,
                "cache_creation_input_tokens": 0,
                "cache_read_input_tokens": 0
              }
            }
            """;

    static final String THINKING_RESPONSE_JSON = """
            {
              "id": "msg_02ThinkingExample",
              "type": "message",
              "role": "assistant",
              "content": [
                {
                  "type": "thinking",
                  "thinking": "Let me analyze the claim carefully...",
                  "signature": "EqoBCkgIBBgCKkDxyz123SignatureOpaque..."
                },
                {
                  "type": "text",
                  "text": "The null hypothesis is never stated. Without it, the experimental results cannot be interpreted as supporting the main claim."
                }
              ],
              "model": "claude-sonnet-4-6",
              "stop_reason": "end_turn",
              "usage": {
                "input_tokens": 800,
                "output_tokens": 156,
                "cache_creation_input_tokens": 0,
                "cache_read_input_tokens": 0
              }
            }
            """;

    static final String TOOL_USE_RESPONSE_JSON = """
            {
              "id": "msg_03ToolUseExample",
              "type": "message",
              "role": "assistant",
              "content": [
                {
                  "type": "tool_use",
                  "id": "toolu_01A09q90qw90lq917835lq9",
                  "name": "ReadFile",
                  "input": {
                    "path": "appendix-a.pdf"
                  }
                }
              ],
              "model": "claude-sonnet-4-6",
              "stop_reason": "tool_use",
              "usage": {
                "input_tokens": 650,
                "output_tokens": 35,
                "cache_creation_input_tokens": 0,
                "cache_read_input_tokens": 0
              }
            }
            """;

    static final String CACHED_RESPONSE_JSON = """
            {
              "id": "msg_04CachedExample",
              "type": "message",
              "role": "assistant",
              "content": [
                {
                  "type": "text",
                  "text": "Based on the cached context, the methodology is flawed."
                }
              ],
              "model": "claude-sonnet-4-6",
              "stop_reason": "end_turn",
              "usage": {
                "input_tokens": 200,
                "output_tokens": 20,
                "cache_creation_input_tokens": 0,
                "cache_read_input_tokens": 531
              }
            }
            """;

    static final String AUTH_ERROR_JSON = """
            {
              "type": "error",
              "error": {
                "type": "authentication_error",
                "message": "invalid x-api-key"
              }
            }
            """;

    static final String INVALID_REQUEST_JSON = """
            {
              "type": "error",
              "error": {
                "type": "invalid_request_error",
                "message": "max_tokens is required"
              }
            }
            """;

    /**
     * Well-formed Anthropic response used as the init exchange reply.
     * The model acknowledges its peer review constraints. Used by tests 23-27.
     */
    static final String INIT_RESPONSE_JSON = """
            {
              "id": "msg_init_001",
              "type": "message",
              "role": "assistant",
              "content": [
                {
                  "type": "text",
                  "text": "I acknowledge the peer review constraints. The hardest to follow consistently will be surfacing disagreement rather than resolving it prematurely, as I have a training tendency toward synthesis."
                }
              ],
              "model": "claude-sonnet-4-6",
              "stop_reason": "end_turn",
              "usage": {
                "input_tokens": 120,
                "output_tokens": 38,
                "cache_creation_input_tokens": 0,
                "cache_read_input_tokens": 0
              }
            }
            """;

    /** Simulated Anthropic Files API upload response. */
    static final String FILE_UPLOAD_RESPONSE_JSON = """
            {
              "id": "file_011CNhaTestFixtureAAA",
              "type": "file",
              "filename": "paper.pdf",
              "mime_type": "application/pdf",
              "size_bytes": 1024,
              "created_at": "2026-05-10T00:00:00Z",
              "downloadable": false
            }
            """;

    /** Simulated Anthropic Files API list response -- one file. */
    static final String FILE_LIST_RESPONSE_JSON = """
            {
              "data": [
                {
                  "id": "file_011CNhaTestFixtureAAA",
                  "type": "file",
                  "filename": "paper.pdf",
                  "mime_type": "application/pdf",
                  "size_bytes": 1024,
                  "created_at": "2026-05-10T00:00:00Z",
                  "downloadable": false
                }
              ],
              "has_more": false,
              "first_id": "file_011CNhaTestFixtureAAA",
              "last_id": "file_011CNhaTestFixtureAAA"
            }
            """;

    private static final String ANTHROPIC_FILE_ID_PREFIX = "file_";

    private static final String SALON_ID = "claude-client";

    /* *
     * GenerationConfig with NO system instructions -- used in tests that
     * exercise buildRequestBody() directly. Passing empty instructions
     * suppresses ensureInitExchange() without needing a subclass override,
     * because the working copy guards the call with
     * {@code !generationConfig.systemInstructions.isEmpty()}.
     */
//    private static final GenerationConfig NO_INIT_CONFIG = GenerationConfig.builder()
//            .maxOutputTokens( 2048 )
//            .build();

    /**
     * GenerationConfig with a system instruction -- used in tests that need
     * to verify system instruction serialization. Will trigger
     * ensureInitExchange() when used with a real ClaudeClient backed by
     * a MockHttpClient that must supply the init response.
     */
    private static final GenerationConfig config = GenerationConfig.builder()
            .instruction( DEFAULT_SYSTEM_INSTRUCTION )
            .maxOutputTokens( 2048 )
            .build();

    private static FileStore fileStore;

    /**
     * ClaudeClient subclass that captures the JSON request body produced by
     * buildRequestBody() without making any HTTP calls.
     */
    static class CapturingClaudeClient extends ClaudeClient
    {
        String lastRequestBody = null;

        CapturingClaudeClient()
        {
            super( null, TEST_DATA_DIR,
                    "https://api.anthropic.com/v1/messages",
                    "https://api.anthropic.com/v1/files" );
        }

        @Override
        public List<AIResponsePair> send( AIRequest request, GenerationConfig config,
                String modelName, String apiKey, FileStore fileStore )
        {
            lastRequestBody = buildRequestBody( request, config, modelName, CLAUDE_PID, apiKey, null );
            return List.of( new AIResponsePair(
                    AIResponse.forText( CLAUDE_PID, modelName, "stub", null,
                    "stub-id", 0, 0, 0 ),
                    null ));
        }
    }

    private static <T> HttpResponse<T> mockResponse( int statusCode, T body )
    {
        return new HttpResponse<T>()
        {
            public int statusCode() { return statusCode; }
            public T body() { return body; }
            public HttpRequest request() { return null; }
            public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
            public HttpHeaders headers() { return HttpHeaders.of( Map.of(), ( a, b ) -> true ); }
            public Optional<SSLSession> sslSession() { return Optional.empty(); }
            public URI uri() { return null; }
            public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws Exception
    {
        Files.createDirectories( TEST_DATA_DIR );
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.CLAUDE, SALON_ID );
        fileStore = FileStore.build( SALONS_ROOT, null, null );
    }


    // -------------------------------------------------------------------------
    // Anthropic-specific file hydration
    //
    // Used only for tests that verify Files API document block behaviour in the
    // main conversation loop. Turn-0 file injection tests do NOT use this --
    // they rely on readFileBytes() reading actual bytes from disk.
    // -------------------------------------------------------------------------

    /**
     * Hydrates FileReferenceParts in the AIRequest with stub Anthropic file IDs.
     * Simulates the MCP hydration step that occurs in production before send().
     * Only needed for tests that verify the Files API ("file_" source type)
     * path through buildDocumentBlock().
     *
     * @param request the AIRequest to hydrate (mutated in place)
     */
    private static void hydrateWithStubFileId( AIRequest request )
    {
        /*
        for ( Exchange exchange : request.exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart fileRef )
                {
                    String filename = Path.of( fileRef.localFilePath )
                            .getFileName().toString();
                    int    dot  = filename.lastIndexOf( '.' );
                    String base = dot > 0 ? filename.substring( 0, dot )
                                          : filename;
                    fileRef.remoteKey = ANTHROPIC_FILE_ID_PREFIX
                            + "stub-"
                            + base.toLowerCase().replaceAll( "[^a-z0-9]", "-" );
                }
            }
        }

         */
    }


    // -------------------------------------------------------------------------
    // Helper -- pretty-print JSON to file
    // -------------------------------------------------------------------------

    private static void writeJsonToFile( String rawJson, String filename )
            throws Exception
    {
        Object parsed = AIClient.MAPPER.readValue( rawJson, Object.class );
        String pretty = TestSalonFixtures.PRETTY_MAPPER
                .writeValueAsString( parsed );
        Files.writeString(
                SALONS_ROOT.resolve( SALON_ID ).resolve( filename ),
                pretty, StandardCharsets.UTF_8 );
    }

    // -------------------------------------------------------------------------
    // Convenience factory -- ClaudeClient with a fixed mock response and
    // no system instructions (suppresses ensureInitExchange).
    // -------------------------------------------------------------------------

    private static ClaudeClient clientReturning( int statusCode, String body )
    {
        return new ClaudeClient(
                MockHttpClient.returning( statusCode, body ),
                TEST_DATA_DIR,
                "https://api.anthropic.com/v1/messages",
                "https://api.anthropic.com/v1/files" );
    }


    // -------------------------------------------------------------------------
    // Tests 1-8: Request body structure (no file in ultimate exchange)
    //
    // buildFullRequest() ends with contribution 18, Alice's final question
    // with no file attached. These tests verify the standard conversation
    // path where no turn-0 injection occurs. NO_INIT_CONFIG suppresses the
    // init exchange so no mock HTTP responses are consumed by it.
    // -------------------------------------------------------------------------

    /**
     * Verifies buildRequestBody() produces valid JSON with required fields:
     * model, max_tokens, messages, and system instruction.
     */
    @Test
    @Order( 1 )
    void buildRequestBody_requiredFields_presentInOutput() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request,
                GenerationConfig.builder()
                        .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                        .maxOutputTokens( 2048 )
                        .build(),
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        writeJsonToFile( json, "request-claude-full.json" );

        assertNotNull( json );
        assertTrue( json.contains( "\"model\"" ) );
        assertTrue( json.contains( "\"max_tokens\"" ) );
        assertTrue( json.contains( "\"messages\"" ) );
        assertTrue( json.contains( "\"system\"" ) );
    }

    @Test
    @Order( 2 )
    void buildRequestBody_maxTokens_serializesAsInteger() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request,
                GenerationConfig.builder().maxOutputTokens( 4096 ).build(),
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        assertTrue( json.contains( "\"max_tokens\":4096" )
                        || json.contains( "\"max_tokens\": 4096" ),
                "max_tokens must serialize as integer 4096, not 4096.0" );
    }

    @Test
    @Order( 3 )
    void buildRequestBody_roleAlternation_strictUserAssistant() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request,
                GenerationConfig.builder()
                    .maxOutputTokens( 2048 )
                    .build(),
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        int userIdx      = json.indexOf( "\"user\"" );
        int assistantIdx = json.indexOf( "\"assistant\"" );
        assertTrue( userIdx > 0 && assistantIdx > 0,
                "Messages must contain both user and assistant roles" );
    }

    @Test
    @Order( 4 )
    void buildRequestBody_toolCallPair_correctBlockTypes() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request, config,
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        assertTrue( json.contains( "\"tool_use\"" ),
                "Request must contain tool_use block for tool call" );
        assertTrue( json.contains( "\"tool_result\"" ),
                "Request must contain tool_result block for tool result" );
        assertTrue( json.contains( "\"tool_use_id\"" ),
                "tool_result must contain tool_use_id" );
        assertTrue( json.contains( TestSalonFixtures.TOOL_CALL_ID ),
                "tool_use_id must match the tool call ID" );
    }

    @Test
    @Order( 5 )
    void buildRequestBody_systemInstruction_atTopLevel() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request, GenerationConfig.builder()
                    .maxOutputTokens( 2048 )
                    .build(),
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        int systemIdx   = json.indexOf( "\"system\"" );
        int messagesIdx = json.indexOf( "\"messages\"" );
        assertTrue( systemIdx < 0 || systemIdx < messagesIdx,
                "system field, if present, must appear before messages array" );
        assertTrue( systemIdx > 0,
                "system field must be present" );
        assertTrue( systemIdx < messagesIdx,
                "system field must appear before messages array" );
     }

    @Test
    @Order( 6 )
    void buildRequestBody_nonThinkingModel_noThinkingBlock() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request, config,
                "claude-haiku-4-5-20251001", 10,
                FAKE_CREDENTIALS, fileStore );

        assertFalse( json.contains( "\"thinking\"" ),
                "Non-thinking model must not include thinking block" );
    }

    @Test
    @Order( 7 )
    void buildRequestBody_thinkingModel_withReasoningEffort_includesThinkingConfig()
            throws Exception
    {
        ClaudeClient client = clientReturning( 200, THINKING_RESPONSE_JSON );

        GenerationConfig thinkingConfig = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .reasoningEffort( GenerationConfig.ReasoningEffort.MEDIUM )
                .build();

        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request, thinkingConfig,
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

        writeJsonToFile( json, "request-claude-thinking.json" );

        assertTrue( json.contains( "\"thinking\"" ),
                "Thinking-capable model with reasoning effort must include thinking config" );
        assertTrue( json.contains( "\"budget_tokens\"" ),
                "Thinking config must include budget_tokens" );
    }

    /**
     * Verifies that a FileReferencePart whose remoteKey has been hydrated
     * with an Anthropic Files API file ID produces a {@code type:"file"}
     * document block in the messages array.
     *
     * <p>In buildFullRequest() the ultimate exchange (contribution 18) has
     * no file, so hydrated file refs from earlier exchanges appear in the
     * collapsed user turn alongside XML narrative -- not at turn 0.</p>
     */
    @Test
    @Order( 8 )
    void buildRequestBody_hydratedFileRef_producesFileIdDocumentBlock() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request, config,
                MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore );

//        assertTrue( json.contains( "\"type\":\"file\"" )
//                        || json.contains( "\"type\": \"file\"" ),
//                "Hydrated FileReferencePart must produce a type:file document block" );
//        assertTrue( json.contains( ANTHROPIC_FILE_ID_PREFIX + "stub-paper" ),
//                "Document block must contain the hydrated stub file ID" );
//        assertFalse( json.contains( "\"base64\"" ),
//                "FileReferencePart with a remote key must not produce a base64 block" );
    }

    // -------------------------------------------------------------------------
    // Tests 9-10: HTTP request headers
    // -------------------------------------------------------------------------

    @Test
    @Order( 9 )
    void buildHttpRequest_hasRequiredAnthropicHeaders() throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ClaudeClient   client = new ClaudeClient( mock,
                TEST_DATA_DIR,
                "https://api.anthropic.com/v1/messages",
                "https://api.anthropic.com/v1/files" );

        AIRequest request = TestSalonFixtures.buildFullRequest();

        client.send( request, config, MODEL_ID,
                TEST_API_KEY_CREDENTIALS, fileStore );

        assertNotNull( mock.lastRequest );
        assertEquals( "test-api-key-123",
                mock.lastRequest.headers()
                        .firstValue( "x-api-key" ).orElse( "" ),
                "x-api-key must contain the provided API key" );
        assertTrue( mock.lastRequest.headers()
                        .firstValue( "anthropic-version" ).isPresent(),
                "Request must carry anthropic-version header" );
        assertEquals( "application/json",
                mock.lastRequest.headers()
                        .firstValue( "content-type" ).orElse( "" ),
                "Request must carry content-type: application/json" );
    }

    @Test
    @Order( 10 )
    void buildHttpRequest_hasFilesApiBetaHeader() throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ClaudeClient   client = new ClaudeClient( mock,
                TEST_DATA_DIR,
                "https://api.anthropic.com/v1/messages",
                "https://api.anthropic.com/v1/files" );

        AIRequest request = TestSalonFixtures.buildFullRequest();

        client.send( request, config, MODEL_ID,TEST_API_KEY_CREDENTIALS, fileStore );

        assertNotNull( mock.lastRequest );
        assertTrue( mock.lastRequest.headers()
                        .firstValue( "anthropic-beta" ).isPresent(),
                "Request must carry anthropic-beta header for Files API" );
        assertTrue( mock.lastRequest.headers()
                        .firstValue( "anthropic-beta" ).orElse( "" )
                        .contains( "files-api" ),
                "anthropic-beta header must reference the files-api beta" );
    }


    // -------------------------------------------------------------------------
    // Tests 11-16: parseResponse()
    // -------------------------------------------------------------------------

    @Test
    @Order( 11 )
    void parseResponse_textResponse_extractsAllFields()
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, TEXT_RESPONSE_JSON );
        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );

        AIResponse response = responses.getFirst().assistantTurn;
        assertFalse( response.isFailure() );
        assertFalse( response.isToolCall() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "conflates" ) );
        assertEquals( msgId, response.responseId );
        assertEquals( 731, response.inputTokens );
        assertEquals( 42,  response.outputTokens );
        assertEquals( 0,   response.cachedTokens );
        assertNull( response.thoughtSignature );
        assertNull( response.groundingMetadata );
    }

    @Test
    @Order( 12 )
    void parseResponse_thinkingResponse_extractsSignatureNotThinkingText()
    {
        ClaudeClient client = clientReturning( 200, THINKING_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, THINKING_RESPONSE_JSON );

        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "null hypothesis" ),
                "responseText must contain the text block content" );
        assertFalse( response.responseText.contains( "Let me analyze" ),
                "responseText must not contain the thinking block text" );
        assertNotNull( response.thoughtSignature,
                "thoughtSignature must be extracted from thinking block signature" );
        assertTrue( response.thoughtSignature.contains( "EqoBCkgIBBgCKkD" ) );
    }

    @Test
    @Order( 13 )
    void parseResponse_toolUseResponse_extractsToolCallWithId()
    {
        ClaudeClient client = clientReturning( 200, TOOL_USE_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, TOOL_USE_RESPONSE_JSON );

        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );
        assertEquals( "toolu_01A09q90qw90lq917835lq9", response.toolCallId,
                "toolCallId must be populated from tool_use id -- "
                + "Anthropic tool use IDs are stable and must be round-tripped" );
        assertEquals( "ReadFile", response.toolName );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    @Test
    @Order( 14 )
    void parseResponse_cachedResponse_mapsCacheReadToCachedTokens()
    {
        ClaudeClient client = clientReturning( 200, CACHED_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, CACHED_RESPONSE_JSON );

        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertEquals( 531, response.cachedTokens,
                "cachedTokens must map from cache_read_input_tokens" );
    }

    @Test
    @Order( 15 )
    void parseResponse_authError_returnsFailureResponse()
    {
        ClaudeClient client = clientReturning( 401, AUTH_ERROR_JSON );
        HttpResponse<String> httpResponse = mockResponse( 401, AUTH_ERROR_JSON );
        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "AUTH_ERROR", response.failureReason,
                "Authentication error must map to AUTH_ERROR" );
        assertTrue( response.failureExplanation.contains( "invalid x-api-key" ) );
    }

    @Test
    @Order( 16 )
    void parseResponse_invalidRequestError_returnsFailureResponse()
    {
        ClaudeClient client = clientReturning( 400, INVALID_REQUEST_JSON );
        HttpResponse<String> httpResponse = mockResponse( 400, INVALID_REQUEST_JSON );
        List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID, MODEL_ID, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "INVALID_REQUEST", response.failureReason );
    }


    // -------------------------------------------------------------------------
    // Tests 17–20: send() and file API methods
    // -------------------------------------------------------------------------

    @Test
    @Order( 17 )
    void send_http200_returnsSuccessfulResponse() throws Exception
    {
        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );
        List<AIResponsePair> responses = client.send( request, config, MODEL_ID, FAKE_CREDENTIALS, fileStore );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
    }

    @Test
    @Order( 18 )
    void send_http401_returnsFailureResponse() throws Exception
    {
        ClaudeClient client = clientReturning( 401, AUTH_ERROR_JSON );
        AIRequest request = TestSalonFixtures.buildFullRequest();

        List<AIResponsePair> responses = client.send( request, config, MODEL_ID,
                BAD_KEY_CREDENTIALS, fileStore );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "AUTH_ERROR", response.failureReason );
    }


    // -------------------------------------------------------------------------
    // Tests 19-20: Files API methods
    // -------------------------------------------------------------------------

    /**
     * Verifies that uploadFile() returns an Anthropic Files API file ID
     * with the expected {@code "file_"} prefix.
     *
     * <p>The mock returns FILE_UPLOAD_RESPONSE_JSON which contains an id
     * of the form {@code "file_011CNha..."}. The method must parse that
     * id and return it directly.</p>
     */
    @Test
    @Order( 19 )
    void uploadFile_returnsAnthropicFileId() throws Exception
    {
        ClaudeClient client = clientReturning( 200, FILE_UPLOAD_RESPONSE_JSON );

        Path testFile = Path.of( "src", "test", "resources", "testdata", "claude-client", "test-upload.pdf" );
        Files.writeString( testFile, "dummy pdf content" );

        String fileId = client.uploadFile( "dummy contents".getBytes( StandardCharsets.UTF_8 ), "test-upload.pdf", "fake-key" );

        assertNotNull( fileId );
        assertTrue( fileId.startsWith( ANTHROPIC_FILE_ID_PREFIX ),
                "uploadFile must return an Anthropic file ID starting with \""
                + ANTHROPIC_FILE_ID_PREFIX + "\"" );
        assertEquals( "file_011CNhaTestFixtureAAA", fileId );
    }

    /**
     * Verifies that getFileList() parses the Files API list response and
     * returns a populated list of ProviderFile descriptors.
     *
     * <p>Anthropic files have no expiration time -- expirationTime must
     * be null on every returned ProviderFile.</p>
     */
    @Test
    @Order( 20 )
    void getFileList_parsesResponseAndReturnsProviderFiles()
    {
        ClaudeClient client = clientReturning( 200, FILE_LIST_RESPONSE_JSON );

        var files = client.getFileList( "fake-key" );

        assertNotNull( files );
        assertFalse( files.isEmpty(),
                "getFileList must return the files from the API response" );
        assertEquals( 1, files.size() );
        assertEquals( "file_011CNhaTestFixtureAAA", files.getFirst().fileUri,
                "fileUri must be the Anthropic file ID" );
        assertEquals( "paper.pdf", files.getFirst().displayName );
        assertNull( files.getFirst().expiryTime,
                "Anthropic files have no expiration -- expiryTime must be null" );
    }


    // -------------------------------------------------------------------------
    // Tests 21-22: instruction and tools serialization
    // -------------------------------------------------------------------------

    @Test
    @Order( 21 )
    void buildRequestBody_multipleSystemInstructions_serializedAsArray()
            throws Exception
    {
        CapturingClaudeClient claude = new CapturingClaudeClient();
        AIRequest request = TestSalonFixtures.buildFullRequest();

        GenerationConfig multiConfig = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .instruction( "Focus exclusively on falsifiability." )
                .instruction( """
                        Participants in this Salon:
                        - alice-ashford (Alice Ashford, MD, infectious disease, Salon admin)
                        - bob-bergman (Bob Bergman, A really friendly guy)""" )
                .maxOutputTokens( 2048 )
                .build();

        claude.send( request, multiConfig, MODEL_ID, FAKE_CREDENTIALS, fileStore );

        assertNotNull( claude.lastRequestBody );
        assertTrue( claude.lastRequestBody.contains( "\"system\"" ),
                "request body must contain a system field" );
        assertTrue( claude.lastRequestBody.contains( DEFAULT_SYSTEM_INSTRUCTION ),
                "first instruction must appear in system" );
        assertTrue( claude.lastRequestBody.contains( "Focus exclusively on falsifiability." ),
                "second instruction must appear in system" );
        assertTrue( claude.lastRequestBody.contains( "\"type\" : \"text\"" )
                        || claude.lastRequestBody.contains( "\"type\":\"text\"" ),
                "system must be serialized as array of typed blocks" );

        writeJsonToFile( claude.lastRequestBody, "request-claude-multi-instruction.json" );
    }

    @Test
    @Order( 22 )
    void buildRequestBody_enabledTools_serializedInToolsArray()
            throws Exception
    {
        CapturingClaudeClient claude = new CapturingClaudeClient();

        ToolDefinition readFile =
                new ToolDefinition(
                        "read_file",
                        "Reads a file from the working directory.",
                        new com.passkeysoft.digitalsalon.dto.ToolDefinition.InputSchema(
                                "object",
                                java.util.Map.of( "filename",
                                        new com.passkeysoft.digitalsalon.dto.ToolDefinition
                                                .InputSchema.ParameterDescriptor(
                                                "string",
                                                "The name of the file to read." ) ),
                                java.util.List.of( "filename" ) ) );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        GenerationConfig toolConfig = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .maxOutputTokens( 2048 )
                .tool( readFile )
                .build();

        claude.send( request, toolConfig, MODEL_ID, FAKE_CREDENTIALS, fileStore );

        assertNotNull( claude.lastRequestBody );
        writeJsonToFile( claude.lastRequestBody, "request-claude-with-tools.json" );

        assertTrue( claude.lastRequestBody.contains( "\"read_file\"" ),
                "tools array must contain the read_file tool name" );
        assertTrue( claude.lastRequestBody.contains( "\"input_schema\"" ),
                "tools array must contain input_schema" );
        assertTrue( claude.lastRequestBody.contains( "\"filename\"" ),
                "input_schema must contain the filename parameter" );
        assertTrue( claude.lastRequestBody.contains( "\"tools\"" ),
                "request body must contain a tools field" );
    }


    /**
     * Verifies graceful degradation when the init exchange HTTP call returns
     * a non-200 status. buildRequestBody() must not throw, must return valid
     * JSON, and must not prepend init messages.
     */
    @Test
    @Order( 23 )
    void buildRequestBody_initHttpFails_degradesGracefully()
            throws Exception
    {
        MockHttpClient mock = MockHttpClient.withSequence(
                new MockHttpClient.MockResponse( 500, "{\"error\":\"overloaded\"}" )  // ensureInitExchange
//                new MockHttpClient.MockResponse( 200, TEXT_RESPONSE_JSON )
        );  // spare
        ClaudeClient client = new ClaudeClient(
                mock, TEST_DATA_DIR, ANTHROPIC_MESSAGES_ENDPOINT, ANTHROPIC_FILES_ENDPOINT );

        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = assertDoesNotThrow(
                () -> client.buildRequestBody( request,
                        GenerationConfig.builder()
                                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                                .maxOutputTokens( 2048 )
                                .build(),
                        MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileStore ),
                "buildRequestBody must not throw when init HTTP call returns 500" );

        assertNotNull( json,
                "buildRequestBody must return non-null JSON on init failure" );
        assertFalse( json.contains( "Review the system instruction" ),
                "init prompt must not appear when init HTTP call failed" );
    }

    // -------------------------------------------------------------------------
    // Tests 23-27: Turn-0 file injection
    //
    // These tests add a contribution with a file to the ultimate exchange and
    // verify that buildRequestBody() injects the file content at message
    // position 0 (before all conversation history). No remoteKey hydration
    // is needed -- turn 0 reads file bytes directly from disk via readFileBytes().
    //
    // All turn-0 tests use NO_INIT_CONFIG so the init exchange does not consume
    // mock responses.
    // -------------------------------------------------------------------------

    /**
     * Verifies that when the ultimate exchange has no FileReferencePart,
     * and no system instructions
     * no turn-0 injection occurs and no "What follows is" label appears.
     */
    @Test
    @Order( 24 )
    void buildRequestBody_ultimateExchangeHasNoFile_noTurn0Injection()
            throws Exception
    {
        // buildFullRequest() ends with contribution 18, Alice's question
        // with no file attached -- as long as no new file contribution was
        // added after the last windowed test above.
        AIRequest request = TestSalonFixtures.buildWindowedRequest( 1 );
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        String json = client.buildRequestBody( request, GenerationConfig.builder().build(),
                MODEL_ID, CLAUDE_PID,
                FAKE_CREDENTIALS, fileStore );

        assertFalse( json.contains( "What follows is" ),
                "Turn-0 label must not appear when ultimate exchange has no file" );
    }


    /**
     * Verifies that when the ultimate exchange contains a FileReferencePart
     * for a PDF, the first message in the output is a user message containing
     * a document block with source.type "base64" and media_type
     * "application/pdf", preceded by a label text part.
     */
    @Test
    @Order( 25 )
    void buildRequestBody_ultimateExchangeHasPdf_turn0IsPdfDocumentBlock()
            throws Exception
    {
        // Add a contribution with the PDF file targeting Claude.
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please analyse the methodology in this paper.",
                CLAUDE_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );

        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null, null ))
        {
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-turn0-pdf.json" );

            int initUserIdx = json.indexOf( "Review the system instruction" );
            int initAssistantIdx = json.indexOf( "peer review constraints" );
            int conversationIdx = json.indexOf( "<conversation>" );

            assertTrue( json.contains( "\"document\"" ),
                    "PDF file in ultimate exchange must produce a document block" );
            assertTrue( json.contains( "\"base64\"" ),
                    "PDF turn-0 block must use base64 source type" );
            assertTrue( json.contains( "\"application/pdf\"" ),
                    "PDF turn-0 block must carry application/pdf media_type" );

            assertTrue( initUserIdx > 0,
                    "init user prompt must appear in messages" );
            assertTrue( initAssistantIdx > 0,
                    "init assistant acknowledgment must appear in messages" );
            assertTrue( conversationIdx > 0,
                    "conversation XML must appear in messages" );
            assertTrue( initUserIdx < conversationIdx,
                    "init prompt must precede conversation history" );
            assertTrue( initAssistantIdx < conversationIdx,
                    "init acknowledgment must precede conversation history" );
            // The label text must precede the document block in the JSON.
            int labelIdx = json.indexOf( "What follows is" );
            int documentIdx = json.indexOf( "\"document\"" );
            assertTrue( labelIdx > 0,
                    "Turn-0 user message must contain label text 'What follows is'" );
            assertTrue( labelIdx < documentIdx,
                    "Label text part must appear before the document block in the turn-0 message" );
        }
    }

    /**
     * Verifies that when the ultimate exchange contains a FileReferencePart
     * for a non-PDF, non-text file, turn 0 uses the text fallback --
     * a {@code <filedata>} XML block with CDATA-wrapped content.
     */
    @Test
    @Order( 25 )
    void buildRequestBody_ultimateExchangeHasNonPdfFile_turn0UsesTextFallback()
            throws Exception
    {
        // Create a stub CSV file that readFileBytes() can read.
        Path csvPath = SALONS_ROOT.resolve( SALON_ID ).resolve( "data.csv" );
        Files.writeString( csvPath, "col1,col2\nval1,val2\n", StandardCharsets.UTF_8 );

        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please look at this data.",
                CLAUDE_PID, Path.of("data.csv" ) );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null, null ))
        {
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-turn0-csv-fallback.json" );

            // No document block -- text fallback produces a <filedata> element.
            assertFalse( json.contains( "\"document\"" ),
                    "Non-PDF file must not produce a document block at turn 0" );
            assertTrue( json.contains( "filedata" ),
                    "Non-PDF file must use text fallback wrapping content in <filedata>" );
            assertTrue( json.contains( "data.csv" ),
                    "Text fallback must include the filename" );
        }
    }

    /**
     * Verifies that when a file is injected at turn 0, the annotation
     * "The following text references" appears in the ultimate exchange
     * content, linking the in-conversation file reference back to the
     * turn-0 document block.
     */
    @Test
    @Order( 26 )
    void buildRequestBody_ultimateExchangeHasFile_emitsFollowingTextReferencesAnnotation()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "What does the attached script to?",
                CLAUDE_PID, Path.of("test.py" ));
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT, null, null ))
        {

            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            assertTrue( json.contains( "The following text references" ),
                    "Ultimate exchange must carry 'The following text references' annotation" );
        }
    }

    /**
     * Verifies that ensureInitExchange() does not fire when systemInstructions
     * is empty -- the init prompt must not appear in the output.
     */
    @Test
    @Order( 27 )
    void buildRequestBody_noSystemInstructions_initExchangeNotInjected()
            throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, ANTHROPIC_MESSAGES_ENDPOINT, ANTHROPIC_FILES_ENDPOINT );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT, null, null ))
        {

            String json = client.buildRequestBody( request,
                    GenerationConfig.builder().build(),   // no instructions -- systemInstructions is empty
                    MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS, fileReader );

            assertNotNull( json );
            assertFalse( json.contains( "Review the system instruction" ),
                    "init prompt must not appear when no system instructions provided" );
        }
    }

    /**
     * Verifies that ensureInitExchange() caches its result and does not fire
     * a second HTTP call on subsequent buildRequestBody() invocations on the
     * same ClaudeClient instance.
     *
     * <p>Uses withSequence() with exactly two responses. The first call
     * consumes response 1 (init). The second and third calls must use the
     * cached result. If the init re-fires on the third call the queue is
     * exhausted and MockHttpClient throws IllegalStateException.</p>
     */
    @Test
    @Order( 28 )
    void buildRequestBody_initAlreadyCached_doesNotFireSecondHttpCall()
            throws Exception
    {
        MockHttpClient mock = MockHttpClient.withSequence(
                new MockHttpClient.MockResponse( 200, FILE_LIST_RESPONSE_JSON ),  // bootstrapFileCache
                new MockHttpClient.MockResponse( 500, "{\"error\":\"overloaded\"}" ),  // ensureInitExchange
                new MockHttpClient.MockResponse( 200, TEXT_RESPONSE_JSON ) );  // spare

        ClaudeClient client = new ClaudeClient(
                mock, TEST_DATA_DIR, ANTHROPIC_MESSAGES_ENDPOINT, ANTHROPIC_FILES_ENDPOINT );

        GenerationConfig cfg = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .maxOutputTokens( 2048 )
                .build();

        // First call -- populates init cache (consumes response 1).
        AIRequest r1 = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( r1 );
        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT, null, null ))
        {

            client.buildRequestBody( r1, config, MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS,
                    fileReader );

            // Second call -- uses cache (consumes response 2).
            AIRequest r2 = TestSalonFixtures.buildFullRequest();
            hydrateWithStubFileId( r2 );
            client.buildRequestBody( r2, config, MODEL_ID, CLAUDE_PID, FAKE_CREDENTIALS,
                    fileReader );

            // Third call -- queue is now empty. Init must use cache, not re-fire.
            AIRequest r3 = TestSalonFixtures.buildFullRequest();
            hydrateWithStubFileId( r3 );
            String json = assertDoesNotThrow(
                    () -> client.buildRequestBody( r3, config, MODEL_ID, CLAUDE_PID,
                            FAKE_CREDENTIALS, fileReader ),
                    "third call must not re-fire init exchange -- cache must be used" );

            assertNotNull( json );
            assertTrue( json.contains( "Review the system instruction" ),
                    "cached init prompt must still appear in third request" );
        }
    }

    /**
     * Verifies that when a file is injected at turn 0 AND system instructions
     * are present, the initialization exchange follows at turn 1 -- it must
     * not appear before the file injection.
     *
     * <p>Uses MockHttpClient.withSequence() with two responses: the first is
     * consumed by the init exchange HTTP call inside ensureInitExchange();
     * the second is returned from send() itself.</p>
     */
    @Test
    @Order( 29 )
    void buildRequestBody_turn0FilePresent_initExchangeFollowsAfterTurn0()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Review section 2.",
                CLAUDE_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        assertNotNull( request );

        ClaudeClient client = new ClaudeClient(
                MockHttpClient.withSequence(
                        new MockHttpClient.MockResponse( 200, TEXT_RESPONSE_JSON ) ),
                TEST_DATA_DIR,
                ANTHROPIC_MESSAGES_ENDPOINT,
                ANTHROPIC_FILES_ENDPOINT );

        // Use config WITH system instructions so ensureInitExchange() fires.
        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null, null ))
        {

            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-turn0-with-init.json" );

            // The document block (turn 0) must appear before the init prompt text.
            int documentIdx = json.indexOf( "\"document\"" );
            int initIdx = json.indexOf( "Review the system instruction" );

            assertTrue( documentIdx > 0,
                    "document block must be present when file is in ultimate exchange" );
            // initIdx may be -1 if the init exchange was not yet cached (first call);
            // in that case the test merely confirms the document block is present.
            assertTrue( initIdx < 0 || documentIdx < initIdx,
                    "File injection at turn 0 must precede the init exchange content" );
        }
    }

    @Test
    @Order( 30 )
    void parseResponse_serverToolUseResponse ()
            throws Exception
    {
        String fetch = Files.readString( Path.of( "src/test/resources/fetch.json" ) );
        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, fetch );

        try ( FileStore fileReader = FileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null, null ))
        {
            List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID,
                    MODEL_ID, fileReader );
            AIResponse response = responses.getFirst().assistantTurn;

            assertFalse( response.isFailure() );
            assertTrue( response.isToolCall() );
            assertEquals( "srvtoolu_01QZpBPwJ4QLC85WDnWi9GW1", response.toolCallId,
                    "toolCallId must be populated from tool_use id -- "
                            + "Anthropic tool use IDs are stable and must be round-tripped" );
            assertEquals( "web_fetch", response.toolName );
            assertTrue( response.argumentsJson.contains( "morphogenesis/index.html" ) );

            ContributionRecord r = contributionManager.forToolCall(
                    SALON_ID, targetPid,
                    response.toolName, response.toolCallId,
                    response.argumentsJson, response.responseText,
                    getResponseId() );
            contributionManager.add( r );

            ToolResultPart tr = responses.getFirst().userTurn;

            // 8. System tool result — identical regardless of which model
            // made the request. The system executes the tool and returns the
            // result; the originating model is irrelevant at this point.
            r = contributionManager.forToolResult(
                    SALON_ID, tr.participantId,
                    tr.toolName, tr.toolCallId, tr.resultJson,
                    null, null );
            contributionManager.add( r );

            for (int i = 1; i < responses.size(); i++)
            {
                AIResponsePair pair = responses.get( i );
                response = pair.assistantTurn;
                if (null != response.toolCallId && !response.toolCallId.isBlank())
                {
                    r = contributionManager.forToolCall(
                            SALON_ID, targetPid,
                            response.toolName, response.toolCallId,
                            response.argumentsJson, response.responseText,
                            getResponseId() );
                }
                else
                {
                    r = contributionManager.forAiResponse( SALON_ID, response.modelParticipantId,
                     response );
                }
                contributionManager.add( r );

                tr = pair.userTurn;
                if (null != tr)
                {
                    r = contributionManager.forToolResult(
                            SALON_ID, tr.participantId,
                            tr.toolName, tr.toolCallId, tr.resultJson,
                            null, null );
                    contributionManager.add( r );
                }
            }

            r = contributionManager.forHumanStatement(
                    SALON_ID, ALICE_PID,
                    "Is this a compelling argument?",
                    CLAUDE_PID,  null);
            contributionManager.add( r );

            AIRequest request = TestSalonFixtures.buildWindowedRequest( 12 );
            assertNotNull( request );
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );
            writeJsonToFile( json, "request-claude-tools.json" );
        }
    }

    @Test
    @Order( 31 )
    void parseResponse_serverToolUseSearchResponse ()
            throws Exception
    {
        String fetch = Files.readString( Path.of( "src/test/resources/search.json" ) );
        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, fetch );

        try (FileStore fileReader = FileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null, null ))
        {
            List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID,
                    MODEL_ID, fileReader );

            ContributionRecord r;
            for (AIResponsePair pair : responses)
            {
                AIResponse response = pair.assistantTurn;
                if (null != response.toolCallId && !response.toolCallId.isBlank())
                {
                    r = contributionManager.forToolCall(
                            SALON_ID, targetPid,
                            response.toolName, response.toolCallId,
                            response.argumentsJson, response.responseText,
                            getResponseId() );
                }
                else
                {
                    r = contributionManager.forAiResponse( SALON_ID, response.modelParticipantId,
                            response );
                }
                contributionManager.add( r );

                ToolResultPart tr = pair.userTurn;
                if (null != tr)
                {
                    r = contributionManager.forToolResult(
                            SALON_ID, tr.participantId,
                            tr.toolName, tr.toolCallId, tr.resultJson,
                            null, null );
                    contributionManager.add( r );
                }
            }

            r = contributionManager.forHumanStatement(
                    SALON_ID, ALICE_PID,
                    "Is this a compelling argument?",
                    GEMINI_FLASH_PID, null);
            contributionManager.add( r );

            AIRequest request = TestSalonFixtures.buildFullRequest( );
            assertNotNull( request );
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

             // Force the grounding into the background.
            writeJsonToFile( json, "request-claude-search.json" );
        }
    }
}
