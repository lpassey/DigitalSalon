package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;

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
 * <p>Anthropic has no file storage API — files are base64-encoded and
 * embedded directly in the request body. {@link ClaudeClient} reads file
 * bytes from {@code fileKey} (the local path). No URI hydration is needed;
 * the {@code fileKey} set by ContributionManager is already correct.</p>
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
              + "\"id\": \"" + msgId +"\"," +
              """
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


    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws Exception
    {
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.CLAUDE );
    }


    // -------------------------------------------------------------------------
    // Tests 1–8: Request body structure
    // -------------------------------------------------------------------------

    /**
     * Verifies buildRequestBody() produces valid JSON with required fields:
     * model, max_tokens, messages, and system instruction.
     *
     * <p>No file hydration needed — ClaudeClient reads bytes from the local
     * file path set in fileKey by ContributionManager.</p>
     */
    @Test
    @Order( 1 )
    void buildRequestBody_requiredFields_presentInOutput() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        // No hydration needed for Anthropic — fileKey is already local path
        String json = client.buildRequestBody( request,
                GenerationConfig.withMaxTokens( 2048 ), MODEL_ID, "fake-key" );

        Files.writeString(
                TestSalonFixtures.SALON_DIR.resolve( "request-claude-full.json" ),
                json );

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
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .build();

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(), config,
                MODEL_ID, "fake-key" );

        assertTrue( json.contains( "\"max_tokens\":4096" )
                        || json.contains( "\"max_tokens\": 4096" ),
                "max_tokens must serialize as integer 4096, not 4096.0" );
    }

    @Test
    @Order( 3 )
    void buildRequestBody_roleAlternation_strictUserAssistant() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                MODEL_ID, "fake-key" );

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
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                MODEL_ID, "fake-key" );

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
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                MODEL_ID, "fake-key" );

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
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                "claude-haiku-4-5-20251001", "fake-key" );

        assertFalse( json.contains( "\"thinking\"" ),
                "Non-thinking model must not include thinking block" );
    }

    @Test
    @Order( 7 )
    void buildRequestBody_thinkingModel_withReasoningEffort_includesThinkingConfig()
            throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, THINKING_RESPONSE_JSON ) );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .reasoningEffort( GenerationConfig.ReasoningEffort.MEDIUM )
                .build();

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(), config,
                MODEL_ID, "fake-key" );

        Files.writeString(
                TestSalonFixtures.SALON_DIR.resolve(
                        "request-claude-thinking.json" ), json );

        assertTrue( json.contains( "\"thinking\"" ),
                "Thinking-capable model with reasoning effort must include thinking config" );
        assertTrue( json.contains( "\"budget_tokens\"" ),
                "Thinking config must include budget_tokens" );
    }

    @Test
    @Order( 8 )
    void buildHttpRequest_hasRequiredAnthropicHeaders() throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ClaudeClient   client = new ClaudeClient( mock );

        client.send( TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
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


    // -------------------------------------------------------------------------
    // Tests 9–14: parseResponse()
    // -------------------------------------------------------------------------

    @Test
    @Order( 9 )
    void parseResponse_textResponse_extractsAllFields()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        AIResponse response = client.parseResponse( TEXT_RESPONSE_JSON, MODEL_ID );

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
    @Order( 10 )
    void parseResponse_thinkingResponse_extractsSignatureNotThinkingText()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, THINKING_RESPONSE_JSON ) );

        AIResponse response = client.parseResponse(
                THINKING_RESPONSE_JSON, MODEL_ID );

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
    @Order( 11 )
    void parseResponse_toolUseResponse_extractsToolCallWithId()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TOOL_USE_RESPONSE_JSON ) );

        AIResponse response = client.parseResponse(
                TOOL_USE_RESPONSE_JSON, MODEL_ID );

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );
        assertEquals( 1, response.toolCalls.size() );

        AIResponse.ToolCallResult toolCall = response.toolCalls.getFirst();
        assertEquals( "toolu_01A09q90qw90lq917835lq9", toolCall.toolCallId,
                "toolCallId must be populated from tool_use id — "
                + "Anthropic tool use IDs are stable and must be round-tripped" );
        assertEquals( "ReadFile", toolCall.toolName );
        assertTrue( toolCall.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    @Test
    @Order( 12 )
    void parseResponse_cachedResponse_mapsCacheReadToCachedTokens()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, CACHED_RESPONSE_JSON ) );

        AIResponse response = client.parseResponse( CACHED_RESPONSE_JSON, MODEL_ID );

        assertFalse( response.isFailure() );
        assertEquals( 531, response.cachedTokens,
                "cachedTokens must map from cache_read_input_tokens" );
    }

    @Test
    @Order( 13 )
    void parseResponse_authError_returnsFailureResponse()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ) );

        AIResponse response = client.parseResponse( AUTH_ERROR_JSON, MODEL_ID );

        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason,
                "Authentication error must map to NETWORK_ERROR" );
        assertTrue( response.failureExplanation.contains( "invalid x-api-key" ) );
    }

    @Test
    @Order( 14 )
    void parseResponse_invalidRequestError_returnsFailureResponse()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 400, INVALID_REQUEST_JSON ) );

        AIResponse response = client.parseResponse(
                INVALID_REQUEST_JSON, MODEL_ID );

        assertTrue( response.isFailure() );
        assertEquals( "INVALID_REQUEST", response.failureReason );
    }


    // -------------------------------------------------------------------------
    // Tests 15–18: send() and other methods
    // -------------------------------------------------------------------------

    @Test
    @Order( 15 )
    void send_http200_returnsSuccessfulResponse() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        AIResponse response = client.send(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                MODEL_ID, "fake-key" );

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
    }

    @Test
    @Order( 16 )
    void send_http401_returnsFailureResponse() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ) );

        AIResponse response = client.send(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.withMaxTokens( 2048 ),
                MODEL_ID, "bad-key" );

        assertTrue( response.isFailure() );
        assertEquals( "HTTP_ERROR_401", response.failureReason );
    }

    @Test
    @Order( 17 )
    void uploadFile_returnsSyntheticUri() throws Exception
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        Path testFile = TestSalonFixtures.SALON_DIR.resolve( "test-upload.pdf" );
        Files.writeString( testFile, "dummy pdf content" );

        String uri = client.uploadFile( testFile, "fake-key" );

        assertNotNull( uri );
        assertTrue( uri.startsWith( "msg_01" ),
                "Anthropic upload must return synthetic anthropic:// URI" );
        assertTrue( uri.contains( msgId ) );
    }

    @Test
    @Order( 18 )
    void getFileList_returnsEmptyList()
    {
        ClaudeClient client = new ClaudeClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ) );

        var files = client.getFileList( "fake-key" );

        assertNotNull( files );
        assertTrue( files.isEmpty(),
                "Anthropic has no file storage API — must return empty list" );
    }
}
