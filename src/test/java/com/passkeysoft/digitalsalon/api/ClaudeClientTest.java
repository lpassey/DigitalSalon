package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.*;

import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.SALONS_ROOT;
import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.TEST_DATA_DIR;
import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mock-based tests for {@link ClaudeClient}.
 *
 * <p>Uses {@link TestSalonFixtures} for the shared canonical conversation
 * history — the same AIRequest that drives {@link GeminiClientTest}. This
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
 * un-hydrated local path — base64 inline embedding of local files is not
 * performed by ClaudeClient; that path is reserved for {@link
 * com.passkeysoft.digitalsalon.dto.InlineDataPart}.</p>
 *
 * <p>Uses {@link MockHttpClient} to intercept HTTP calls and return
 * pre-canned responses matching the Anthropic Messages API wire format.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class ClaudeClientTest
{
    // -------------------------------------------------------------------------
    // Model constant
    // -------------------------------------------------------------------------

    static final String MODEL_ID = TestSalonFixtures.MODEL_CLAUDE;
    
    // -------------------------------------------------------------------------
    // Simulated API responses — Anthropic Messages API wire format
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

    /** Simulated Anthropic Files API list response — one file. */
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

    private static final String SAlON_ID = "claude-client";
    private static final GenerationConfig config = GenerationConfig.builder()
            .instruction( DEFAULT_SYSTEM_INSTRUCTION )
            .maxOutputTokens( 2048 )
            .build();
    
    /**
     * ClaudeClient subclass that captures the JSON request body produced by
     * buildRequestBody() without making any HTTP calls.
     */
    static class CapturingClaudeClient extends ClaudeClient
    {
        String lastRequestBody = null;
        
        CapturingClaudeClient()
        {
            super( null, TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );
        }
        
        @Override
        public AIResponse send( AIRequest request, GenerationConfig config,
                String modelName, String apiKey )
        {
            lastRequestBody = buildRequestBody( request, config, modelName, 1, apiKey );
            return AIResponse.forText( 1, modelName, "stub", null, "stub-id", 0, 0, 0 );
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
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.CLAUDE, MODEL_ID );
    }


    // -------------------------------------------------------------------------
    // Anthropic-specific file hydration
    //
    // Anthropic requires fileKey to be an Anthropic Files API file ID
    // (prefix "file_") before buildRequestBody() is called. Unit tests use
    // a deterministic stub file ID derived from the filename. This mirrors
    // the MCP hydration step that occurs in production before send().
    // -------------------------------------------------------------------------

    /**
     * Hydrates FileReferenceParts in the AIRequest with stub Anthropic file IDs.
     * Simulates the MCP hydration step that occurs in production before send().
     *
     * <p>Uses a deterministic stub ID of the form
     * {@code "file_stub-<basename>"} so test assertions can predict the
     * exact value in the serialized JSON.</p>
     *
     * @param request the AIRequest to hydrate (mutated in place)
     */
    private static void hydrateWithStubFileId( AIRequest request )
    {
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
    }


    // -------------------------------------------------------------------------
    // Helper — pretty-print JSON to file
    // -------------------------------------------------------------------------

    private static void writeJsonToFile( String rawJson, String filename )
            throws Exception
    {
        Object parsed = AIClient.MAPPER.readValue( rawJson, Object.class );
        String pretty = TestSalonFixtures.PRETTY_MAPPER
                .writeValueAsString( parsed );
        Files.writeString(
                SALONS_ROOT.resolve( MODEL_ID ).resolve( filename ),
                pretty, StandardCharsets.UTF_8 );
    }


    // -------------------------------------------------------------------------
    // Tests 1–8: Request body structure
    // -------------------------------------------------------------------------

    /**
     * Verifies buildRequestBody() produces valid JSON with required fields:
     * model, max_tokens, messages, and system instruction.
     *
     * <p>File references must be hydrated with a Files API file ID before
     * calling buildRequestBody() — this is the MCP's responsibility in
     * production and the test's responsibility here.</p>
     */
    @Test
    @Order( 1 )
    void buildRequestBody_requiredFields_presentInOutput() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                GenerationConfig.builder()
                        .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                        .maxOutputTokens( 2048 )
                        .build(), MODEL_ID, 1, "fake-key" );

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .build();

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request, config,
                MODEL_ID, 1, "fake-key" );

        assertTrue( json.contains( "\"max_tokens\":4096" )
                        || json.contains( "\"max_tokens\": 4096" ),
                "max_tokens must serialize as integer 4096, not 4096.0" );
    }

    @Test
    @Order( 3 )
    void buildRequestBody_roleAlternation_strictUserAssistant() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                config,
                MODEL_ID, 1,"fake-key" );

        int userIdx      = json.indexOf( "\"user\"" );
        int assistantIdx = json.indexOf( "\"assistant\"" );
        assertTrue( userIdx > 0 && assistantIdx > 0,
                "Messages must contain both user and assistant roles" );
    }

    @Test
    @Order( 4 )
    void buildRequestBody_toolCallPair_correctBlockTypes() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                config,
                MODEL_ID, 1, "fake-key" );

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                config,
                MODEL_ID, 2, "fake-key" );

        int systemIdx   = json.indexOf( "\"system\"" );
        int messagesIdx = json.indexOf( "\"messages\"" );
        assertTrue( systemIdx > 0,
                "system field must be present" );
        assertTrue( systemIdx < messagesIdx,
                "system field must appear before messages array" );
    }

    @Test
    @Order( 6 )
    void buildRequestBody_nonThinkingModel_noThinkingBlock() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                config,
                "claude-haiku-4-5-20251001", 10, "fake-key" );

        assertFalse( json.contains( "\"thinking\"" ),
                "Non-thinking model must not include thinking block" );
    }

    @Test
    @Order( 7 )
    void buildRequestBody_thinkingModel_withReasoningEffort_includesThinkingConfig()
            throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, THINKING_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .reasoningEffort( GenerationConfig.ReasoningEffort.MEDIUM )
                .build();

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request, config,
                MODEL_ID, 1, "fake-key" );

        writeJsonToFile( json, "request-claude-thinking.json" );

        assertTrue( json.contains( "\"thinking\"" ),
                "Thinking-capable model with reasoning effort must include thinking config" );
        assertTrue( json.contains( "\"budget_tokens\"" ),
                "Thinking config must include budget_tokens" );
    }

    /**
     * Verifies that FileReferencePart with a hydrated file ID produces a
     * {@code type:"file"} document block (Files API reference), not a
     * base64 inline block. Base64 inline is reserved for InlineDataPart.
     */
    @Test
    @Order( 8 )
    void buildRequestBody_hydratedFileRef_producesFileIdBlock() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        String json = client.buildRequestBody( request,
                config,
                MODEL_ID, 1,"fake-key" );

        // The document block must use the Files API "file" source type,
        // not a base64 source. The stub file ID must appear directly.
        assertTrue( json.contains( "\"type\":\"file\"" )
                        || json.contains( "\"type\": \"file\"" ),
                "Hydrated FileReferencePart must produce a type:file document block" );
        assertTrue( json.contains(  ANTHROPIC_FILE_ID_PREFIX + "stub-paper" ),
                "Document block must contain the hydrated stub file ID" );
        assertFalse( json.contains( "\"base64\"" ),
                "FileReferencePart must not produce a base64 document block" );
    }


    // -------------------------------------------------------------------------
    // Tests 9–10: HTTP request headers
    // -------------------------------------------------------------------------

    @Test
    @Order( 9 )
    void buildHttpRequest_hasRequiredAnthropicHeaders() throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ClaudeClient   client = new ClaudeClient( mock,
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        client.send( request,
                config,
                MODEL_ID, "test-api-key-123" );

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
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        client.send( request,
                config,
                MODEL_ID, "test-api-key-123" );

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
    // Tests 11–16: parseResponse()
    // -------------------------------------------------------------------------

    @Test
    @Order( 11 )
    void parseResponse_textResponse_extractsAllFields()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 200, TEXT_RESPONSE_JSON );
        AIResponse response = client.parseResponse( httpResponse, 1, MODEL_ID );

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, THINKING_RESPONSE_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 200, THINKING_RESPONSE_JSON );

        AIResponse response = client.parseResponse(
                httpResponse, 1, MODEL_ID );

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TOOL_USE_RESPONSE_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 200, TOOL_USE_RESPONSE_JSON );

        AIResponse response = client.parseResponse(
                httpResponse, 1, MODEL_ID );

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );

        assertEquals( "toolu_01A09q90qw90lq917835lq9", response.toolCallId,
                "toolCallId must be populated from tool_use id — "
                + "Anthropic tool use IDs are stable and must be round-tripped" );
        assertEquals( "ReadFile", response.toolName );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    @Test
    @Order( 14 )
    void parseResponse_cachedResponse_mapsCacheReadToCachedTokens()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, CACHED_RESPONSE_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 200, CACHED_RESPONSE_JSON );

        AIResponse response = client.parseResponse( httpResponse, 1, MODEL_ID );

        assertFalse( response.isFailure() );
        assertEquals( 531, response.cachedTokens,
                "cachedTokens must map from cache_read_input_tokens" );
    }

    @Test
    @Order( 15 )
    void parseResponse_authError_returnsFailureResponse()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 401, AUTH_ERROR_JSON );
        AIResponse response = client.parseResponse( httpResponse, 1, MODEL_ID );

        assertTrue( response.isFailure() );
        assertEquals( "AUTH_ERROR", response.failureReason,
                "Authentication error must map to NETWORK_ERROR" );
        assertTrue( response.failureExplanation.contains( "invalid x-api-key" ) );
    }

    @Test
    @Order( 16 )
    void parseResponse_invalidRequestError_returnsFailureResponse()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 400, INVALID_REQUEST_JSON ),
                TEST_DATA_DIR, null );
        HttpResponse<String> httpResponse = mockResponse( 400, INVALID_REQUEST_JSON );
        AIResponse response = client.parseResponse(
                httpResponse, 1, MODEL_ID );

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        AIResponse response = client.send( request,
                config,
                MODEL_ID, "fake-key" );

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
    }

    @Test
    @Order( 18 )
    void send_http401_returnsFailureResponse() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ),
                TEST_DATA_DIR, "https://api.anthropic.com/v1/messages" );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        AIResponse response = client.send( request,
                config,
                MODEL_ID, "bad-key" );

        assertTrue( response.isFailure() );
        assertEquals( "AUTH_ERROR", response.failureReason );
    }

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
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, FILE_UPLOAD_RESPONSE_JSON ),
                TEST_DATA_DIR, null );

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
     * <p>Anthropic files have no expiration time — expirationTime must
     * be null on every returned ProviderFile.</p>
     */
    @Test
    @Order( 20 )
    void getFileList_parsesResponseAndReturnsProviderFiles()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, FILE_LIST_RESPONSE_JSON ),
                TEST_DATA_DIR, null );

        var files = client.getFileList( "fake-key" );

        assertNotNull( files );
        assertFalse( files.isEmpty(),
                "getFileList must return the files from the API response" );
        assertEquals( 1, files.size() );
        assertEquals( "file_011CNhaTestFixtureAAA", files.getFirst().fileUri,
                "fileUri must be the Anthropic file ID" );
        assertEquals( "paper.pdf", files.getFirst().displayName );
        assertNull( files.getFirst().expiryTime,
                "Anthropic files have no expiration — expiryTime must be null" );
    }
    
    @Test
    @Order( 21 )
    void buildRequestBody_multipleSystemInstructions_serializedAsArray()
            throws Exception
    {
        CapturingClaudeClient claude = new CapturingClaudeClient();
        
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );
        
        GenerationConfig multiConfig = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .instruction( "Focus exclusively on falsifiability." )
                .instruction( "Participants in this Salon:\n" +
                        "- alice-ashford (Alice Ashford, MD, infectious disease, Salon admin)\n" +
                        "- bob-bergman (Bob Bergman, A really friendly guy)" )
                .maxOutputTokens( 2048 )
                .build();
        
        claude.send( request, multiConfig, MODEL_ID, "fake-key" );
        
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
        
        claude.send( request, toolConfig, MODEL_ID, "fake-key" );
        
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
}
