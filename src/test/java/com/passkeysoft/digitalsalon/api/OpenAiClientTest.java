package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AIResponsePair;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.TEST_DATA_DIR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mock-based tests for {@link OpenAiClient}.
 *
 * <p>Uses {@link TestSalonFixtures} for the shared canonical conversation
 * history — the same AIRequest that drives {@link GeminiClientTest} and
 * {@link ClaudeClientTest}. This confirms that the canonical AIRequest layer
 * is provider-neutral: all three providers receive identical conversation
 * history and each client is responsible for translating it into its own
 * wire format.</p>
 *
 * <h2>Two APIs under test</h2>
 * <p>OpenAI exposes two structurally different APIs. This test class covers
 * both:</p>
 * <ul>
 *   <li><strong>Chat Completions API</strong> ({@code gpt-4o}): uses
 *       {@code messages[]}, tool IDs via {@code tool_calls[].id} →
 *       {@code tool_call_id} on {@code tool} role message.</li>
 *   <li><strong>Responses API</strong> ({@code o3-mini}): uses
 *       {@code input[]}, tool IDs via {@code call_id} on both
 *       {@code function_call} and {@code function_call_output} items.
 *       Server-side reasoning state is chained via
 *       {@code previous_response_id}.</li>
 * </ul>
 *
 * <h2>File hydration</h2>
 * <p>OpenAI files are referenced by file ID (returned by the Files API).
 * In unit tests the {@code fileKey} in the {@link com.passkeysoft.digitalsalon.dto.FileReferencePart}
 * is not replaced — tests verify the structural wire format rather than
 * live file upload behavior.</p>
 *
 * <p>Uses {@link MockHttpClient} to intercept HTTP calls and return
 * pre-canned responses matching the respective OpenAI API wire formats.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class OpenAiClientTest
{
    // =========================================================================
    // Model constants
    // =========================================================================

    /** GPT-class model — uses Chat Completions API. */
    static final String MODEL_GPT   = "gpt-4o";

    /** Reasoning model — uses Responses API. */
    static final String MODEL_O3    = "o3-mini";


    // =========================================================================
    // Shared UserCredentials for send()/buildRequestBody() calls
    // =========================================================================

    static final String FAKE_CREDENTIALS =
            "fake-key" ;

    static final String BAD_KEY_CREDENTIALS =
            "bad-key" ;

    static final String TEST_OPENAI_KEY_XYZ_CREDENTIALS =
            "test-openai-key-xyz" ;

    static final String TEST_OPENAI_KEY_ABC_CREDENTIALS =
            "test-openai-key-abc" ;


    // =========================================================================
    // Simulated Chat Completions API responses
    // =========================================================================

    static final String CHAT_TEXT_RESPONSE_JSON = """
            {
              "id": "chatcmpl-abc123TextResponse",
              "object": "chat.completion",
              "model": "gpt-4o-2024-11-20",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "The sorting algorithm exhibits convergence but the paper does not demonstrate emergence. These are distinct properties requiring separate experimental validation."
                  },
                  "finish_reason": "stop"
                }
              ],
              "usage": {
                "prompt_tokens": 812,
                "completion_tokens": 47,
                "total_tokens": 859
              }
            }
            """;

    static final String CHAT_TOOL_USE_RESPONSE_JSON = """
            {
              "id": "chatcmpl-abc456ToolCall",
              "object": "chat.completion",
              "model": "gpt-4o-2024-11-20",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": null,
                    "tool_calls": [
                      {
                        "id": "call_abc789ToolCallId",
                        "type": "function",
                        "function": {
                          "name": "ReadFile",
                          "arguments": "{\\"path\\":\\"appendix-a.pdf\\"}"
                        }
                      }
                    ]
                  },
                  "finish_reason": "tool_calls"
                }
              ],
              "usage": {
                "prompt_tokens": 650,
                "completion_tokens": 28,
                "total_tokens": 678
              }
            }
            """;

    static final String CHAT_CONTENT_FILTER_RESPONSE_JSON = """
            {
              "id": "chatcmpl-blockedResponse",
              "object": "chat.completion",
              "model": "gpt-4o-2024-11-20",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": null
                  },
                  "finish_reason": "content_filter"
                }
              ],
              "usage": {
                "prompt_tokens": 100,
                "completion_tokens": 0,
                "total_tokens": 100
              }
            }
            """;

    static final String CHAT_AUTH_ERROR_JSON = """
            {
              "error": {
                "message": "Incorrect API key provided.",
                "type": "invalid_request_error",
                "code": "invalid_api_key"
              }
            }
            """;


    // =========================================================================
    // Simulated Responses API responses
    // =========================================================================

    static final String RESPONSES_TEXT_RESPONSE_JSON = """
            {
              "id": "resp_001ReasoningResponse",
              "object": "response",
              "model": "o3-mini-2025-01-31",
              "output": [
                {
                  "type": "message",
                  "role": "assistant",
                  "content": [
                    {
                      "type": "output_text",
                      "text": "Without a null hypothesis for emergence, the claim is not falsifiable as stated. The convergence proof in Appendix A is necessary but not sufficient."
                    }
                  ]
                }
              ],
              "usage": {
                "input_tokens": 900,
                "output_tokens": 60
              },
              "stop_reason": "end_turn"
            }
            """;

    static final String RESPONSES_TOOL_USE_JSON = """
            {
              "id": "resp_002ToolCallResponse",
              "object": "response",
              "model": "o3-mini-2025-01-31",
              "output": [
                {
                  "type": "tool_call",
                  "call_id": "call_o3ToolCallId001",
                  "name": "ReadFile",
                  "arguments": "{"path":"appendix-a.pdf"}"
                }
              ],
              "usage": {
                "input_tokens": 720,
                "output_tokens": 30
              },
              "stop_reason": "tool_calls"
            }
            """;

    static final String RESPONSES_AUTH_ERROR_JSON = """
            {
              "error": {
                "message": "Invalid API key.",
                "type": "authentication_error",
                "code": "invalid_api_key"
              }
            }
            """;


    // =========================================================================
    // Simulated file upload response
    // =========================================================================

    static final String FILE_UPLOAD_RESPONSE_JSON = """
            {
              "id": "file-openai12345abc",
              "object": "file",
              "bytes": 1234,
              "created_at": 1234567890,
              "filename": "paper.pdf",
              "purpose": "assistants"
            }
            """;

    static final String FILE_LIST_RESPONSE_JSON = """
            {
              "object": "list",
              "data": [
                {
                  "id": "file-openai12345abc",
                  "object": "file",
                  "bytes": 1234,
                  "created_at": 1234567890,
                  "filename": "paper.pdf",
                  "purpose": "assistants"
                }
              ]
            }
            """;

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

    // =========================================================================
    // Setup
    // =========================================================================

    @BeforeAll
    static void setup() throws Exception
    {
        TestSalonFixtures.reset();
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.OPENAI, null );
    }


    // =========================================================================
    // Tests 1–4: API selection predicate
    // =========================================================================

    /**
     * Verifies that GPT-class models are routed to the Chat Completions
     * endpoint, not the Responses API.
     */
    @Test
    @Order( 1 )
    void getEndpointUrl_gptModel_returnsChatCompletionsEndpoint()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String url = client.getEndpointUrl( "gpt-4o", "fake-key" );

        assertEquals( OpenAiClient.CHAT_COMPLETIONS_ENDPOINT, url,
                "GPT models must use the Chat Completions endpoint" );
    }

    /**
     * Verifies that o3-class models are routed to the Responses API
     * endpoint, not Chat Completions.
     */
    @Test
    @Order( 2 )
    void getEndpointUrl_o3Model_returnsResponsesApiEndpoint()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String url = client.getEndpointUrl( "o3-mini", "fake-key" );

        assertEquals( OpenAiClient.RESPONSES_API_ENDPOINT, url,
                "o3 models must use the Responses API endpoint" );
    }

    /**
     * Verifies that o4-class models are also routed to the Responses API.
     */
    @Test
    @Order( 3 )
    void getEndpointUrl_o4Model_returnsResponsesApiEndpoint()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String url = client.getEndpointUrl( "o4-mini", "fake-key" );

        assertEquals( "https://api.openai.com/v1/responses", url,
                "o4 models must use the Responses API endpoint" );
    }

    /**
     * Verifies that gpt-4.1 routes to Chat Completions (not Responses API).
     */
    @Test
    @Order( 4 )
    void getEndpointUrl_gpt41Model_returnsChatCompletionsEndpoint()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String url = client.getEndpointUrl( "gpt-4.1", "fake-key" );

        assertEquals( "https://api.openai.com/v1/chat/completions", url,
                "gpt-4.1 must use Chat Completions endpoint" );
    }


    // =========================================================================
    // Tests 5–9: Chat Completions request body structure
    // =========================================================================

    /**
     * Verifies buildRequestBody() for a GPT model produces valid JSON with
     * required fields: model, max_tokens, messages.
     */
    @Test
    @Order( 5 )
    void buildRequestBody_gptModel_chatCompletionsStructure() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        String json = client.buildRequestBody( request,
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_GPT, 3, FAKE_CREDENTIALS, null );

        Path output = Path.of( "src", "test", "resources", "testdata",
                "salons", "openai-client", "request-openai-chat-full.json" );
        Files.writeString(
                output,
                json );

        assertNotNull( json );
        assertTrue( json.contains( "\"model\"" ) );
        assertTrue( json.contains( "\"max_tokens\"" ) );
        assertTrue( json.contains( "\"messages\"" ) );
        assertFalse( json.contains( "\"input\"" ),
                "Chat Completions must use 'messages', not 'input'" );
        assertFalse( json.contains( "\"previous_response_id\"" ),
                "Chat Completions must not include previous_response_id" );
    }

    /**
     * Verifies that the system instruction appears as a system-role message
     * before all other messages in the Chat Completions format.
     */
    @Test
    @Order( 6 )
    void buildRequestBody_chatCompletions_systemAsSystemRoleMessage()
            throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_GPT, 3, FAKE_CREDENTIALS, null );

        // System instruction must be the first message with role "system".
        int systemRoleIdx  = json.indexOf( "\"system\"" );
        int messagesIdx    = json.indexOf( "\"messages\"" );
        int userRoleIdx    = json.indexOf( "\"user\"" );

        assertTrue( systemRoleIdx > messagesIdx,
                "system role message must be inside the messages array" );
        assertTrue( systemRoleIdx < userRoleIdx,
                "system role message must precede the first user message" );
    }

    /**
     * Verifies that tool call pairs in the Chat Completions format use
     * the correct types and ID field names.
     *
     * <p>The tool call from the model must be in an assistant message with
     * {@code tool_calls[].id}. The tool result must be in a {@code tool}
     * role message with {@code tool_call_id}.</p>
     */
    @Test
    @Order( 7 )
    void buildRequestBody_chatCompletions_toolCallPair_correctFieldNames()
            throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_GPT, 3, FAKE_CREDENTIALS, null );

        // tool_calls array on the assistant message
        assertTrue( json.contains( "\"tool_calls\"" ),
                "Chat Completions tool call must use tool_calls array" );

        // tool_call_id on the tool result message
        assertTrue( json.contains( "\"tool_call_id\"" ),
                "Chat Completions tool result must use tool_call_id field" );

        // Must NOT use the Responses API field names
        assertFalse( json.contains( "\"call_id\"" ),
                "Chat Completions must not use call_id (that is a Responses API field)" );

        // The tool call ID from the fixture must appear
        assertTrue( json.contains( TestSalonFixtures.TOOL_CALL_ID ),
                "tool_call_id value must match the fixture's TOOL_CALL_ID" );
    }

    /**
     * Verifies that max_tokens serializes as a JSON integer, not a float.
     */
    @Test
    @Order( 8 )
    void buildRequestBody_chatCompletions_maxTokens_serializesAsInteger()
            throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .build();

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(), config,
                MODEL_GPT, 3, FAKE_CREDENTIALS, null );

        assertTrue( json.contains( "\"max_tokens\":4096" )
                        || json.contains( "\"max_tokens\": 4096" ),
                "max_tokens must serialize as integer 4096, not 4096.0" );
    }

    /**
     * Verifies the Chat Completions request carries the correct HTTP header:
     * Authorization: Bearer {apiKey}.
     */
    @Test
    @Order( 9 )
    void buildHttpRequest_chatCompletions_hasAuthorizationBearerHeader()
            throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON );
        OpenAiClient   client = new OpenAiClient( mock,
                TEST_DATA_DIR, null, null );

        client.send( TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_GPT, TEST_OPENAI_KEY_XYZ_CREDENTIALS, null );

        assertNotNull( mock.lastRequest );
        assertEquals(
                "Bearer " + TEST_OPENAI_KEY_XYZ_CREDENTIALS,
                mock.lastRequest.headers()
                        .firstValue( "Authorization" ).orElse( "" ),
                "Authorization header must be 'Bearer {apiKey}'" );
        assertEquals(
                "application/json",
                mock.lastRequest.headers()
                        .firstValue( "Content-Type" ).orElse( "" ) );
    }


    // =========================================================================
    // Tests 10–13: Responses API request body structure
    // =========================================================================

    /**
     * Verifies buildRequestBody() for an o3 model produces the Responses API
     * format: input[] items, not messages[].
     */
    // @Test      // Not testing yet, but will soon
    @ Order( 10 )
    void buildRequestBody_o3Model_responsesApiStructure() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        String json = client.buildRequestBody( request,
                GenerationConfig.builder().maxOutputTokens( 2048 )
                        .build(), MODEL_O3, 3, FAKE_CREDENTIALS, null );

        Files.writeString(
                Path.of( "src", "test", "resources", "testdata",
                        "salons", "openai-client", "request-openai-responses-full.json" ),
                json );

        assertNotNull( json );
        assertTrue( json.contains( "\"model\"" ) );
        assertTrue( json.contains( "\"input\"" ),
                "Responses API must use 'input' array, not 'messages'" );
        assertFalse( json.contains( "\"messages\"" ),
                "Responses API must not use 'messages' array" );
    }

    /**
     * Verifies that the Responses API format uses call_id for tool call items
     * and function_call_output for tool result items.
     */
    // @Test      // Not testing yet, but will soon
    @Order( 11 )
    void buildRequestBody_responsesApi_toolCallPair_usesCallId() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_O3, 3, FAKE_CREDENTIALS, null );

        assertTrue( json.contains( "\"function_call\"" ),
                "Responses API tool call must be a function_call item" );
        assertTrue( json.contains( "\"function_call_output\"" ),
                "Responses API tool result must be a function_call_output item" );
        assertTrue( json.contains( "\"call_id\"" ),
                "Responses API must use call_id field, not tool_call_id" );
        assertFalse( json.contains( "\"tool_call_id\"" ),
                "Responses API must not use tool_call_id (that is Chat Completions)" );
        assertTrue( json.contains( TestSalonFixtures.TOOL_CALL_ID ),
                "call_id value must match the fixture's TOOL_CALL_ID" );
    }

    /**
     * Verifies that the Responses API format uses max_output_tokens (not
     * max_tokens, which is the Chat Completions field name).
     */
    // @Test      // Not testing yet, but will soon
    @Order( 12 )
    void buildRequestBody_responsesApi_usesMaxOutputTokensField() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 2048 )
                .build();

        String json = client.buildRequestBody(
                TestSalonFixtures.buildFullRequest(), config,
                MODEL_O3, 3, FAKE_CREDENTIALS, null );

        assertTrue( json.contains( "\"max_output_tokens\"" ),
                "Responses API must use max_output_tokens field" );
        assertFalse( json.contains( "\"max_tokens\"" ),
                "Responses API must not use max_tokens (that is Chat Completions)" );
    }

    /**
     * Verifies that the Responses API request carries the Authorization:
     * Bearer header with the correct API key.
     */
//    @Test      // Not testing yet, but will soon
//    @Order( 13 )
    void buildHttpRequest_responsesApi_hasAuthorizationBearerHeader()
            throws Exception
    {
        MockHttpClient mock   = MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON );
        OpenAiClient   client = new OpenAiClient( mock,
                TEST_DATA_DIR, null, null );
        client.send( TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_O3, TEST_OPENAI_KEY_ABC_CREDENTIALS, null );

        assertNotNull( mock.lastRequest );
        assertEquals(
                "Bearer " + TEST_OPENAI_KEY_ABC_CREDENTIALS,
                mock.lastRequest.headers()
                        .firstValue( "Authorization" ).orElse( "" ),
                "Responses API Authorization header must be 'Bearer {apiKey}'" );
    }


    // =========================================================================
    // Tests 14–18: parseChatCompletionsResponse()
    // =========================================================================

    /**
     * Verifies parseResponse() extracts all fields from a successful Chat
     * Completions text response.
     */
    @Test
    @Order( 14 )
    void parseResponse_chatCompletions_textResponse_extractsAllFields()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, CHAT_TEXT_RESPONSE_JSON );
        List<AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_GPT, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertFalse( response.isToolCall() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "convergence" ) );
        assertEquals( "chatcmpl-abc123TextResponse", response.responseId );
        assertEquals( 812, response.inputTokens );
        assertEquals( 47,  response.outputTokens );
        assertEquals( 0,   response.cachedTokens );
        assertNull( response.thoughtSignature,
                "Chat Completions does not use thought signatures" );
    }

    /**
     * Verifies parseResponse() extracts tool call details including the
     * tool call ID from a Chat Completions tool_calls response.
     *
     * <p>The {@code id} on {@code tool_calls[]} is the ID that must be
     * round-tripped as {@code tool_call_id} in the subsequent tool result
     * message. This ID must appear in {@link AIResponse#toolCallId}.</p>
     */
    @Test
    @Order( 15 )
    void parseResponse_chatCompletions_toolCall_extractsIdCorrectly()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_TOOL_USE_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, CHAT_TOOL_USE_RESPONSE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_GPT, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );

        assertEquals( "call_abc789ToolCallId", response.toolCallId,
                "toolCallId must be populated from tool_calls[].id — "
                + "this is the ID that must be round-tripped as tool_call_id" );
        assertEquals( "ReadFile", response.toolName );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    /**
     * Verifies parseResponse() returns a SAFETY_BLOCK failure when
     * finish_reason is content_filter.
     */
    @Test
    @Order( 16 )
    void parseResponse_chatCompletions_contentFilter_returnsSafetyBlock()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, CHAT_CONTENT_FILTER_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, CHAT_CONTENT_FILTER_RESPONSE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_GPT, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "SAFETY_BLOCK", response.failureReason );
    }

    /**
     * Verifies parseResponse() returns a NETWORK_ERROR failure for an
     * authentication error response.
     */
    @Test
    @Order( 17 )
    void parseResponse_chatCompletions_authError_returnsNetworkError()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 401, CHAT_AUTH_ERROR_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 401, CHAT_AUTH_ERROR_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_GPT, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason,
                "invalid_api_key error code must map to NETWORK_ERROR" );
        assertTrue( response.failureExplanation.contains( "Incorrect API key" ) );
    }

    /**
     * Verifies send() with HTTP 401 returns a failure AIResponse.
     */
    @Test
    @Order( 18 )
    void send_chatCompletions_http401_returnsFailureResponse() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 401, CHAT_AUTH_ERROR_JSON ),
                TEST_DATA_DIR, null, null );

        List<AIResponsePair> responses = client.send(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens( 2048 ).build(),
                MODEL_GPT, BAD_KEY_CREDENTIALS, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason );
    }


    // =========================================================================
    // Tests 19–22: parseResponsesApiResponse()
    // =========================================================================

    /**
     * Verifies parseResponse() for the Responses API extracts text from
     * message output items, skipping reasoning items.
     */
    // Not testing yet, but will soon  @Test
    @Order( 19 )
    void parseResponse_responsesApi_textResponse_extractsTextSkipsReasoning()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, RESPONSES_TEXT_RESPONSE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_O3, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertFalse( response.isToolCall() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "null hypothesis" ),
                "Text must be extracted from message output items" );
        assertNull( response.thoughtSignature,
                "Responses API uses previous_response_id, not thought signatures" );

        // response.id is the Responses API response ID — stored for chaining
        assertEquals( "resp_001ReasoningResponse", response.responseId,
                "responseId must be populated from the Responses API response id field "
                + "for use as previous_response_id in the next request" );
    }

    /**
     * Verifies parseResponse() for the Responses API extracts tool calls
     * from function_call output items, using call_id as the toolCallId.
     *
     * <p>The {@code call_id} on a {@code function_call} output item is the
     * ID that must be round-tripped as {@code call_id} on the corresponding
     * {@code function_call_output} input item in the next request. This
     * differs from Chat Completions where the field name is
     * {@code tool_call_id}.</p>
     */
    // Not testing yet, but will soon   @Test
    @Order( 20 )
    void parseResponse_responsesApi_toolCall_extractsCallIdCorrectly()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TOOL_USE_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, RESPONSES_TOOL_USE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_O3, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );

        assertEquals( "call_o3ToolCallId001", response.toolCallId,
                "toolCallId must be populated from function_call call_id — "
                + "Responses API uses call_id (not tool_call_id)" );
        assertEquals( "ReadFile", response.toolName );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    /**
     * Verifies parseResponse() for the Responses API maps authentication
     * errors to NETWORK_ERROR.
     */
    // Not testing yet, but will soon  @Test
    @Order( 21 )
    void parseResponse_responsesApi_authError_returnsNetworkError()
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 401, RESPONSES_AUTH_ERROR_JSON ),
                TEST_DATA_DIR, null, null );
        HttpResponse<String> httpResponse = mockResponse( 200, RESPONSES_AUTH_ERROR_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 3, MODEL_O3, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason,
                "authentication_error type must map to NETWORK_ERROR" );
    }

    /**
     * Verifies send() with the Responses API model and HTTP 200 returns
     * a successful AIResponse.
     */
    // Not testing yet, but will soon  @Test
    @Order( 22 )
    void send_responsesApi_http200_returnsSuccessfulResponse() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, RESPONSES_TEXT_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        List <AIResponsePair> responses = client.send(
                TestSalonFixtures.buildFullRequest(),
                GenerationConfig.builder().maxOutputTokens(  2048 ).build(),
                MODEL_O3, FAKE_CREDENTIALS, null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
    }


    // =========================================================================
    // Tests 23–24: uploadFile() and getFileList()
    // =========================================================================

    /**
     * Verifies uploadFile() returns the file ID from the OpenAI Files API
     * response. NB: only the responses API can handle uploaded files. Except
     * sometimes that ChatGPT can't identify.
     */
    @Test
    @Order( 23 )
    void uploadFile_returnsFileIdFromFilesApiResponse() throws Exception
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, FILE_UPLOAD_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        String fileId = client.uploadFile( "dummy pdf content".getBytes(), "dummy.pdf", "fake-key" );

        assertNotNull( fileId );
        assertEquals( "file-openai12345abc", fileId,
                "uploadFile must return the id field from the OpenAI Files API response" );
    }

    /**
     * Verifies getFileList() parses the OpenAI Files API list response and
     * returns a ProviderFile entry for each file in the data array.
     */
    @Test
    @Order( 24 )
    void getFileList_parsesDataArrayAndReturnsProviderFiles()
            throws ProviderFileException
    {
        OpenAiClient client = new OpenAiClient(
                MockHttpClient.returning( 200, FILE_LIST_RESPONSE_JSON ),
                TEST_DATA_DIR, null, null );

        var files = client.getFileList( "fake-key" );

        assertNotNull( files );
        assertEquals( 1, files.size(),
                "getFileList must return one ProviderFile per data entry" );

        var file = files.getFirst();
        assertEquals( "file-openai12345abc", file.fileUri,
                "ProviderFile uri must be the OpenAI file id" );
        assertEquals( "paper.pdf", file.displayName );
    }
}
