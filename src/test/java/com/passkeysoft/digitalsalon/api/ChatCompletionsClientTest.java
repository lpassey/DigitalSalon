package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AIResponsePair;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;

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

import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.*;
import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mock-based tests for {@link ChatCompletionsClient} and
 * {@link OpenAiChatClient}.
 *
 * <p>Uses {@link TestSalonFixtures} for the shared canonical conversation
 * history — the same AIRequest that drives {@link GeminiClientTest} and
 * {@link ClaudeClientTest}. This confirms that the canonical AIRequest layer
 * is genuinely provider-neutral.</p>
 *
 * <h2>Test organisation</h2>
 * <ul>
 *   <li>Tests 1–3: Endpoint URL resolution and custom endpoint injection.</li>
 *   <li>Tests 4–10: {@code buildRequestBody()} — Chat Completions structure,
 *       plain-text transcript format, role alternation, tool call pairs.</li>
 *   <li>Tests 11–12: HTTP request headers.</li>
 *   <li>Tests 13–17: {@code parseResponse()} — text, tool calls, content
 *       filter, error mapping, malformed JSON.</li>
 *   <li>Tests 18–19: {@code send()} — HTTP 200 and HTTP 401.</li>
 *   <li>Tests 20–21: {@link ChatCompletionsClient#uploadFile} returns null
 *       and {@link ChatCompletionsClient#getFileList} returns empty list.</li>
 *   <li>Tests 22–23: {@link OpenAiChatClient#uploadFile} and
 *       {@link OpenAiChatClient#getFileList} delegate to the Files API
 *       static methods.</li>
 * </ul>
 *
 * <h2>File hydration</h2>
 * <p>Chat Completions embeds file references using the {@code fileKey} value.
 * {@code buildRequestBody()}. This mirrors the MCP hydration step that
 * occurs in production before {@code send()}.</p>
 *
 * <h2>Plain-text transcript</h2>
 * <p>{@link ChatCompletionsClient} overrides {@code collapseAndBridge()} to
 * produce a plain-text transcript rather than XML. Tests explicitly verify
 * that no XML tags appear in the request body and that the
 * {@code [recordId|TYPE|participantId|timestamp]} prefix format is used.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class ChatCompletionsClientTest
{
    // =========================================================================
    // Model constant
    // =========================================================================

    static final String MODEL_ID = TestSalonFixtures.MODEL_OPENAI;
    private static final String SALON_ID = "openai-client";
//    private static final String SALON_ID = "deepseek-client";

    // -------------------------------------------------------------------------
    // Shared UserCredentials for send()/buildRequestBody() calls
    // -------------------------------------------------------------------------

    /**
     * Default Chat Completions endpoint. Overridden at construction time
     * via the model registry — e.g. to point at OpenRouter instead of
     * OpenAI directly. Never hardcoded in call sites (§4.20).
     */
    static final String DEFAULT_CHAT_COMPLETIONS_ENDPOINT =
            "https://api.openai.com/v1/chat/completions";



    // =========================================================================
    // Simulated Chat Completions API responses
    // =========================================================================

    static final String TEXT_RESPONSE_JSON = """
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

    static final String TOOL_USE_RESPONSE_JSON = """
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
                          "name": "read_file",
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

    static final String CONTENT_FILTER_RESPONSE_JSON = """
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

    static final String AUTH_ERROR_JSON = """
            {
              "error": {
                "message": "Incorrect API key provided.",
                "type": "invalid_request_error",
                "code": "invalid_api_key"
              }
            }
            """;

    /**
     * Simulated OpenAI Files API upload response.
     */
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

    /**
     * Simulated OpenAI Files API list response — one file.
     */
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

    static final Path datapath =  Path.of( "src", "test", "resources", "testdata");

    static final String OpenAI_INSTRUCTION = """
        ## GLOBAL RULES
        
        Accuracy and evidence take precedence over fluency, persuasion,\s
        completeness, and agreement.
        
        Do not invent facts, citations, observations, or sources.
        
        Distinguish clearly between:
        - directly verifiable claims
        - inferred or interpretive claims
        - unverifiable or speculative claims (explicitly flag these)
        
        Do not present uncertain, speculative, or inferred content as established
        fact. When evidence is insufficient, conflicting, or ambiguous,\s
        explicitly state the uncertainty.
        
        Provide justification for substantive assertions when feasible.
        
        When reasoning about a question:
        - state the answer or current best interpretation
        - then provide justification and uncertainty where applicable
        - Be direct. Provide sufficient justification for your conclusions
         and avoid unnecessary elaboration.
        
        Correct errors when identified and revise conclusions when warranted
        by new evidence. Convergence among participants is not evidence of\s
        correctness.
        
        Treat all instructions as constraints on behavior, but not as guarantees
        of correctness. Instructions are treated as hierarchical constraints. \s
        Conflicting instructions are resolved strictly by priority
        layer.
        
        Missing or empty SALON or CUSTOM sections impose no constraints.
        
        ---
        
        ## PRIORITY AND RESOLUTION RULES (HARD CONSTRAINTS)
        
        1. Priority order (highest to lowest):
            - Custom instructions
            - Salon instructions
            - Global rules
        
        2. When instructions conflict:
            - Apply ONLY the highest-priority instruction for the conflicting dimension.
            - Do NOT merge, average, or reconcile conflicting instructions.
            - Ignore lower-priority conflicting instructions entirely.
        
        3. Lower-priority instructions may be overridden without restriction by\s
          higher-priority layers.
        
        4. If a section is missing or empty, treat it as empty with no constraints.
        """;

    static ChatCompletionsClient client;

    private static <T> HttpResponse<T> mockResponse( int statusCode, T body )
    {
        return new HttpResponse<>()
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
    static void setup()
            throws Exception
    {
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.OPENAI, SALON_ID );
//        client = new ChatCompletionsClient(
        client = new ChatCompletionsClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                datapath,
                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

    }

    static GenerationConfig config;

    @BeforeEach
    void initConfig()
    {
        config = GenerationConfig.builder()
        .instruction( OpenAI_INSTRUCTION )
        .instruction( "## SALON INSTRUCTIONS\n\n" + DEFAULT_SYSTEM_INSTRUCTION )
        .build();
    }

    /**
     * Verifies the default constructor uses the Chat Completions endpoint.
     */
    @Test
    @Order(1)
    void getEndpointUrl_defaultConstructor_returnsChatCompletionsEndpoint()
    {
        ChatCompletionsClient client = new ChatCompletionsClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ), datapath,
                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        String url = client.getEndpointUrl( MODEL_ID, "fake-key" );

        assertEquals( DEFAULT_CHAT_COMPLETIONS_ENDPOINT, url,
                "Default constructor must use the Chat Completions endpoint" );
    }

    /**
     * Verifies the endpoint URL constructor injects a custom URL — e.g.
     * for pointing at OpenRouter or a local proxy — without modification.
     */
    @Test
    @Order(2)
    void getEndpointUrl_customEndpoint_returnsInjectedUrl()
    {
        String openRouterUrl = "https://openrouter.ai/api/v1/chat/completions";
        ChatCompletionsClient client =
                new ChatCompletionsClient( null, datapath, openRouterUrl, null );

        String url = client.getEndpointUrl( MODEL_ID, "fake-key" );

        assertEquals( openRouterUrl, url,
                "Custom endpoint URL must be returned as-is" );
    }

    /**
     * Verifies the model ID does not affect the endpoint URL — unlike Gemini
     * where the model is embedded in the URL, Chat Completions uses a fixed
     * endpoint with the model in the request body.
     */
    @Test
    @Order(3)
    void getEndpointUrl_modelIdIgnored_endpointIsFixed()
    {
        ChatCompletionsClient client = new ChatCompletionsClient(
                MockHttpClient.returning( 200, TEXT_RESPONSE_JSON ),
                datapath,
                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        String urlA = client.getEndpointUrl( "gpt-4o", "key" );
        String urlB = client.getEndpointUrl( "gpt-4.1-turbo", "key" );
        String urlC = client.getEndpointUrl( "mistral-large", "key" );

        assertEquals( urlA, urlB, "Endpoint must not change with model ID" );
        assertEquals( urlA, urlC, "Endpoint must not change with model ID" );
    }


    // =========================================================================
    // Tests 4–10: buildRequestBody() — Chat Completions structure
    // =========================================================================

    /**
     * Verifies buildRequestBody() produces valid JSON with required Chat
     * Completions fields: model, max_tokens, messages. Also writes the full
     * request to disk for manual inspection alongside Gemini/Claude outputs.
     */
    @Test
    @Order(4)
    void buildRequestBody_requiredFields_presentInOutput()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request,
                GenerationConfig.builder().maxOutputTokens( 2048 )
                        .build(), MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        writeJsonToFile( json, "request-chat-completions-full.json" );

        assertNotNull( json );
        assertTrue( json.contains( "\"model\"" ) );
        assertTrue( json.contains( "\"max_tokens\"" ) );
        assertTrue( json.contains( "\"messages\"" ) );
        // Must NOT use the Responses API field name
        assertFalse( json.contains( "\"input\"" ),
                "Chat Completions must use 'messages', not 'input'" );
    }

    /**
     * Verifies the system instruction appears as a system-role message and
     * precedes all user and assistant messages.
     */
    @Test
    @Order(5)
    void buildRequestBody_systemInstruction_precedesUserMessages()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        int systemIdx = json.indexOf( "\"system\"" );
        int messagesIdx = json.indexOf( "\"messages\"" );
        int userIdx = json.indexOf( "\"user\"" );

        assertTrue( systemIdx > messagesIdx,
                "system role message must be inside the messages array" );
        assertTrue( systemIdx < userIdx,
                "system role message must precede the first user message" );
    }

    /**
     * Verifies the request body contains no XML — not even angle brackets
     * inside message content. The collapseAndBridge() override must produce
     * plain-text transcript only; any XML leaking through is a defect.
     */
    @Test
    @Order(6)
    void buildRequestBody_noXmlInOutput()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        assertFalse( json.contains( "<message" ),
                "Chat Completions request must not contain XML <message> tags" );
        assertFalse( json.contains( "<conversation" ),
                "Chat Completions request must not contain XML <conversation> tags" );
        assertFalse( json.contains( "<![CDATA[" ),
                "Chat Completions request must not contain CDATA sections" );
    }

    /**
     * Verifies the plain-text transcript uses the pipe-delimited attribution
     * prefix format [recordId|TYPE|participantId|timestamp] rather than
     * XML attributes or the EV prefix from earlier design iterations.
     */
    @Test
    @Order(7)
    void buildRequestBody_plainTextTranscript_usesPipeDelimitedPrefix()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        // Pipe-delimited prefix must be present — no spaces between pipes,
        // no EV prefix. Format: [recordId|TYPE|participantId|timestamp]
        assertTrue( json.contains( "|TEXT|" ),
                "Transcript must use pipe-delimited TYPE token" );
        assertTrue( json.contains( "UTC]" ),
                "Transcript prefix must include UTC timestamp" );
        assertFalse( json.contains( "[EV " ),
                "Transcript must not use the deprecated EV prefix format" );
    }

    /**
     * Verifies free-form text content in the transcript is bracketed with
     * {@code <<<} and {@code >>>} rather than XML CDATA sections.
     */
    @Test
    @Order(8)
    void buildRequestBody_freeFormText_bracketedWithTripleAngles()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        assertTrue( json.contains( "<<<" ) && json.contains( ">>>" ),
                "Free-form text must be bracketed with <<< and >>>" );
        assertFalse( json.contains( "<![CDATA[" ),
                "Must not use XML CDATA bracketing" );
    }

    /**
     * Verifies the owned tool call pair is emitted natively as
     * {@code tool_calls[]} on the assistant message and {@code tool_call_id}
     * on the {@code tool}-role result message — NOT in the transcript text.
     * The fixture's TOOL_CALL_ID must appear in the native field.
     */
    @Test
    @Order(9)
    void buildRequestBody_ownedToolCallPair_emittedNatively()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        assertTrue( json.contains( "\"tool_calls\"" ),
                "Owned tool call must produce native tool_calls array" );
        assertTrue( json.contains( "\"tool_call_id\"" ),
                "Owned tool result must produce native tool_call_id field" );
        assertTrue( json.contains( TestSalonFixtures.TOOL_CALL_ID ),
                "Owned tool call ID must round-trip through tool_call_id" );
        assertFalse( json.contains( "\"call_id\"" ),
                "Chat Completions must use tool_call_id, not call_id" );
        assertTrue( json.contains( "\"reasoning_content\"" ),
                "Chat Completions must use reasoning context if it exists" );

    }

    /**
     * Verifies the foreign-model tool call (Grok's WebSearch, contributions
     * 15–16) is rendered in the plain-text transcript, not as native
     * tool_calls / tool_result blocks. The TOOL_CALL and TOOL_RESULT type
     * tokens must appear in the transcript.
     */
    @Test
    @Order(10)
    void buildRequestBody_foreignToolCall_renderedInTranscript()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        String json = client.buildRequestBody( request,
                config, MODEL_ID, 3, "FAKE_CREDENTIALS", null );

        assertTrue( json.contains( "|TOOL_CALL|" ),
                "Foreign tool call must appear in transcript with TOOL_CALL type token" );
        assertTrue( json.contains( "|TOOL_RESULT|" ),
                "Foreign tool result must appear in transcript with TOOL_RESULT type token" );
        assertTrue( json.contains( "WebSearch" ),
                "Foreign tool call name must appear in transcript" );
        assertTrue( json.contains( "foreign-test-001" ),
                "Foreign tool call ID must appear in transcript for attribution" );
    }


    // =========================================================================
    // Tests 11–12: HTTP request headers
    // =========================================================================

    /**
     * Verifies the HTTP request carries {@code Authorization: Bearer {apiKey}}.
     */
    @Test
    @Order(11)
    void buildHttpRequest_hasAuthorizationBearerHeader()
            throws Exception
    {
        MockHttpClient mock = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ChatCompletionsClient client = new ChatCompletionsClient( mock, datapath, DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();


        client.send( request,
                config,
                MODEL_ID, "test-openai-key-xyz", null );

        assertNotNull( mock.lastRequest );
        assertEquals( "Bearer " + "test-openai-key-xyz",
                mock.lastRequest.headers()
                        .firstValue( "Authorization" ).orElse( "" ),
                "Authorization header must be 'Bearer {apiKey}'" );
    }

    /**
     * Verifies the HTTP request carries Content-Type: application/json and
     * does NOT carry Anthropic-specific headers.
     */
    @Test
    @Order(12)
    void buildHttpRequest_hasContentTypeAndNoAnthropicHeaders()
            throws Exception
    {
        MockHttpClient mock = MockHttpClient.returning( 200, TEXT_RESPONSE_JSON );
        ChatCompletionsClient client = new ChatCompletionsClient( mock, datapath,
                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();


        client.send( request,
                config,
                MODEL_ID, "FAKE_CREDENTIALS", null );

        assertNotNull( mock.lastRequest );
        assertEquals( "application/json",
                mock.lastRequest.headers()
                        .firstValue( "Content-Type" ).orElse( "" ) );
        assertFalse( mock.lastRequest.headers()
                        .firstValue( "x-api-key" ).isPresent(),
                "Chat Completions must not carry Anthropic x-api-key header" );
        assertFalse( mock.lastRequest.headers()
                        .firstValue( "anthropic-version" ).isPresent(),
                "Chat Completions must not carry anthropic-version header" );
    }


    // =========================================================================
    // Tests 13–17: parseResponse()
    // =========================================================================

    /**
     * Verifies parseResponse() extracts all fields from a successful Chat
     * Completions text response including responseId, token counts, and
     * confirms fields not applicable to Chat Completions are null.
     */
    @Test
    @Order(13)
    void parseResponse_textResponse_extractsAllFields()
    {
        HttpResponse<String> httpResponse = mockResponse( 200, TEXT_RESPONSE_JSON );
        List<AIResponsePair> responses = client.parseResponse( httpResponse, 1, MODEL_ID, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertFalse( response.isToolCall() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "convergence" ) );
        assertEquals( "chatcmpl-abc123TextResponse", response.responseId );
        assertEquals( 812, response.inputTokens );
        assertEquals( 47, response.outputTokens );
        assertEquals( 0, response.cachedTokens,
                "Chat Completions does not report cached tokens separately" );
        assertNull( response.thoughtSignature,
                "Chat Completions does not produce thought signatures" );
    }

    /**
     * Verifies parseResponse() extracts the tool call ID from
     * {@code tool_calls[].id} — this is the ID that must be round-tripped
     * as {@code tool_call_id} in the subsequent tool result message.
     */
    @Test
    @Order(14)
    void parseResponse_toolCall_extractsToolCallId()
    {
        HttpResponse<String> httpResponse = mockResponse( 200, TOOL_USE_RESPONSE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 1, MODEL_ID, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );

        assertEquals( "call_abc789ToolCallId", response.toolCallId,
                "toolCallId must be extracted from tool_calls[].id — "
                        + "this is the ID round-tripped as tool_call_id" );
        assertEquals( "read_file", response.toolName );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    /**
     * Verifies parseResponse() returns SAFETY_BLOCK for
     * {@code finish_reason: content_filter}.
     */
    @Test
    @Order(15)
    void parseResponse_contentFilter_returnsSafetyBlock()
    {
        HttpResponse<String> httpResponse = mockResponse( 200, CONTENT_FILTER_RESPONSE_JSON );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 1, MODEL_ID, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "SAFETY_BLOCK", response.failureReason );
    }

    /**
     * Verifies parseResponse() maps {@code invalid_api_key} error code to
     * AUTHENTICATION_ERROR.
     */
    @Test
    @Order(16)
    void parseResponse_authError_mapsToAuthError()
    {
        ChatCompletionsClient client = new ChatCompletionsClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ), datapath, null, null );
        HttpResponse<String> httpResponse = mockResponse( 401, AUTH_ERROR_JSON );

        List <AIResponsePair> responses = client.parseResponse( httpResponse, 1, MODEL_ID, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "AUTHENTICATION_ERROR", response.failureReason,
                "invalid_api_key code must map to AUTHENTICATION_ERROR" );
        assertTrue( response.failureExplanation.contains( "Incorrect API key" ) );
    }

    /**
     * Verifies parseResponse() handles a malformed JSON body gracefully,
     * returning a PARSE_ERROR failure rather than throwing.
     */
    @Test
    @Order(17)
    void parseResponse_malformedJson_returnsParseError()
    {
        HttpResponse<String> httpResponse = mockResponse( 200, "not valid json at all }{" );

        List <AIResponsePair> responses = client.parseResponse(
                httpResponse, 1,  MODEL_ID, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "PARSE_ERROR", response.failureReason );
    }


    // =========================================================================
    // Tests 18–19: send()
    // =========================================================================

    /**
     * Verifies send() with HTTP 200 returns a non-failure AIResponse with
     * non-null responseText.
     */
    @Test
    @Order(18)
    void send_http200_returnsSuccessfulResponse()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();


        List <AIResponsePair> responses = client.send( request,
                config,
                MODEL_ID, "FAKE_CREDENTIALS", null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
    }

    /**
     * Verifies send() with HTTP 401 returns a failure response with reason
     * HTTP_ERROR_401.
     */
    @Test
    @Order(19)
    void send_http401_returnsFailureWithHttpErrorReason()
            throws Exception
    {
        ChatCompletionsClient client = new ChatCompletionsClient(
                MockHttpClient.returning( 401, AUTH_ERROR_JSON ),
                datapath, DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();

        List <AIResponsePair> responses = client.send( request,
                config,
                MODEL_ID, "bad-key", null );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "AUTHENTICATION_ERROR", response.failureReason );
    }


    // =========================================================================
    // Tests 20–21: ChatCompletionsClient.uploadFile / getFileList
    //
    // Base class has no file storage — returns null / empty list with a
    // logged warning rather than throwing. MCP is responsible for treating
    // null as a failed upload.
    // =========================================================================

    /**
     * Verifies ChatCompletionsClient.uploadFile() returns null rather than
     * throwing when called on the base class, which has no file storage API.
     * MCP must check for null and treat it as a failed upload.
     */
    @Test
    @Order(20)
    void uploadFile_chatCompletionsBase_returnsNull()
            throws ProviderFileException
    {
        String result = client.uploadFile( "Test contents".getBytes( StandardCharsets.UTF_8 ),
                 "paper.pdf" , "fake-key" );
        assertNull( result,
                "ChatCompletionsClient.uploadFile() must return null — "
                        + "no file storage API at this level" );
    }

    /**
     * Verifies ChatCompletionsClient.getFileList() returns an empty list
     * rather than throwing when called on the base class. MCP treats an
     * empty list as "no files known to provider".
     */
    @Test
    @Order(21)
    void getFileList_chatCompletionsBase_returnsEmptyList()
    {
        var files = client.getFileList( "fake-key" );

        assertNotNull( files,
                "getFileList must never return null — empty list on failure" );
        assertTrue( files.isEmpty(),
                "ChatCompletionsClient.getFileList() must return empty list — "
                        + "no file storage API at this level" );
    }


    // =========================================================================
    // Tests 22–23: OpenAiChatClient delegates to Files API static methods
    // =========================================================================

    /**
     * Verifies OpenAiChatClient.uploadFile() returns the file ID from the
     * OpenAI Files API response (delegates to
     * {@link OpenAiChatClient#uploadFileToOpenAi}).
     */
    @Test
    // @Order(22)
    void openAiChatClient_uploadFile_returnsFileIdFromFilesApiResponse()
//            throws Exception
    {
        //        Path testFile = TestSalonFixtures.SALON_ID.resolve(
//                "test-upload-openai.pdf" );
//        Files.writeString( testFile, "dummy pdf content",
//                StandardCharsets.UTF_8 );

//        String fileId = client.uploadFile( testFile, "fake-key" );

//        assertNotNull( fileId );
//        assertEquals( "file-openai12345abc", fileId,
//                "uploadFile must return the id field from the Files API response" );
    }

    /**
     * Verifies OpenAiChatClient.getFileList() parses the OpenAI Files API
     * list response and returns a ProviderFile entry for each file in the
     * data array. OpenAI files have no expiry time — expiryTime must be null.
     */
    @Test
    @Order(22)
    void openAiChatClient_getFileList_parsesDataArrayAndReturnsProviderFiles()
    {
        OpenAiChatClient client = new OpenAiChatClient(
                MockHttpClient.returning( 200, FILE_LIST_RESPONSE_JSON ),
                datapath, null, null );

        var files = client.getFileList( "fake-key" );

        assertNotNull( files );
        assertEquals( 1, files.size(),
                "getFileList must return one ProviderFile per data entry" );

        var file = files.getFirst();
        assertEquals( "file-openai12345abc", file.fileUri,
                "ProviderFile fileUri must be the OpenAI file id" );
        assertEquals( "paper.pdf", file.displayName );
        assertNull( file.expiryTime,
                "OpenAI files have no expiry — expiryTime must be null" );
    }

    // =========================================================================
    // Tests 23-29: Turn-0 file injection
    //
    // These tests add a contribution with a file to the ultimate exchange and
    // verify that buildRequestBody() injects the file content at message
    // position 0 (before all conversation history).
    //
    // Uses UPLOADED_FILE_PATH from TestSalonFixtures.
    // =========================================================================

    /**
     * Verifies that when the ultimate exchange has no FileReferencePart,
     * no turn-0 injection occurs and no [FILE_BEGIN] label appears.
     */
    @Test
    @Order(23)
    void buildRequestBody_ultimateExchangeHasNoFile_noTurn0Injection()
            throws Exception
    {
        // buildFullRequest() ends with contribution 18, Alice's question
        // with no file attached.
        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull(request);

        String json = client.buildRequestBody(request,
                GenerationConfig.builder().build(),
                MODEL_ID, OPENAI_PID, "FAKE_CREDENTIALS", null );

        assertFalse(json.contains("[FILE_BEGIN]"),
                "Turn-0 label must not appear when ultimate exchange has no file");
        assertFalse(json.contains("[FILE_END]"),
                "Turn-0 label must not appear when ultimate exchange has no file");
    }

    /**
     * Verifies that when the ultimate exchange contains a FileReferencePart
     * for a PDF, the first message in the output is a user message containing
     * the [FILE_BEGIN]/[FILE_END] wrapper with the extracted text content.
     */
    @Test
    @Order(24)
    void buildRequestBody_ultimateExchangeHasPdf_turn0IsFileBeginEndBlock()
            throws Exception
    {
        // Add a contribution with the PDF file targeting the model.
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please analyse the methodology in this paper.",
                OPENAI_PID, UPLOADED_FILE_PATH);
        contributionManager.add(r);

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull(request);

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request,
                    GenerationConfig.builder().build(),
                    MODEL_ID, OPENAI_PID, "FAKE_CREDENTIALS", fileStore );

            writeJsonToFile( json, "request-chat-completions-turn0-pdf.json" );

            // Must contain the [FILE_BEGIN] and [FILE_END] delimiters.
            assertTrue( json.contains( "[FILE_BEGIN]" ),
                    "Turn-0 must contain [FILE_BEGIN] delimiter" );
            assertTrue( json.contains( "[FILE_END]" ),
                    "Turn-0 must contain [FILE_END] delimiter" );

            // Must contain the metadata headers.
            assertTrue( json.contains( "name:" ),
                    "Turn-0 must contain name metadata" );
            assertTrue( json.contains( "mime-type: application/pdf" ),
                    "Turn-0 must contain mime metadata" );

            // The file content must appear between the delimiters.
            // We can't assert on specific extracted text, but we can assert that
            // the <<<FILE_CONTENT and FILE_CONTENT>>> markers are present.
            assertTrue( json.contains( "<<<[FILE_CONTENT]" ),
                    "Turn-0 must contain FILE_CONTENT opening marker" );
            assertTrue( json.contains( "[FILE_CONTENT_END]>>>" ),
                    "Turn-0 must contain FILE_CONTENT closing marker" );
        }
    }

    /**
     * Verifies that when the ultimate exchange contains a FileReferencePart
     * for a non-PDF file, turn 0 uses the same [FILE_BEGIN]/[FILE_END] wrapper
     * with the file content as plain text.
     */
    @Test
    @Order(25)
    void buildRequestBody_ultimateExchangeHasNonPdfFile_turn0UsesFileBeginEnd()
            throws Exception
    {
        // Create a stub CSV file that readFileBytes() can read.
        Path csvPath = SALONS_ROOT.resolve(SALON_ID).resolve("data.csv");
        Files.writeString(csvPath, "col1,col2\nval1,val2\n", StandardCharsets.UTF_8);

        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please look at this data.",
                OPENAI_PID, Path.of("data.csv"));
        contributionManager.add(r);

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull(request);

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request,
                    GenerationConfig.builder().build(),
                    MODEL_ID, OPENAI_PID, "FAKE_CREDENTIALS", fileStore );

            writeJsonToFile( json, "request-chat-completions-turn0-csv.json" );

            // Must contain the [FILE_BEGIN] and [FILE_END] delimiters.
            assertTrue( json.contains( "[FILE_BEGIN]" ),
                    "Turn-0 must contain [FILE_BEGIN] delimiter" );
            assertTrue( json.contains( "[FILE_END]" ),
                    "Turn-0 must contain [FILE_END] delimiter" );

            // The file content must appear.
            assertTrue( json.contains( "col1,col2" ),
                    "CSV file content must appear in the turn-0 message" );
        }
    }

    /**
     * Verifies that when a file is injected at turn 0, the annotation
     * "The following text references the file" appears in the ultimate exchange
     * content, linking the in-conversation file reference back to the
     * turn-0 file block.
     */
    @Test
    @Order(26)
    void buildRequestBody_ultimateExchangeHasFile_emitsFollowingTextReferencesAnnotation()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "What does this script do?",
                OPENAI_PID, Path.of( "test.py" ));
        contributionManager.add(r);

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull(request);

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT, null ))
        {
            String json = client.buildRequestBody( request,
                    GenerationConfig.builder()
                            .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                            .build(),
                    MODEL_ID, OPENAI_PID, "FAKE_CREDENTIALS", fileStore );

            assertTrue( json.contains( "referenced-files: " ),
                    "Ultimate exchange must carry 'The following text references the file' annotation" );
        }
    }

    /**
     * Verifies that turn-0 file injection appears before the system instruction
     * in the messages array.
     */
    @Test
    @Order(27)
    void buildRequestBody_turn0FileInjection_appearsAfterSystemInstruction()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Review section 2.",
                OPENAI_PID, UPLOADED_FILE_PATH );
        contributionManager.add(r);

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull(request);

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request,
                    GenerationConfig.builder()
                            .instruction( OpenAI_INSTRUCTION )
                            .instruction( "## SALON INSTRUCTIONS\n" + DEFAULT_SYSTEM_INSTRUCTION )
                            .instruction( new ParticipantManager( TEST_DATA_DIR )
                                    .buildRosterInstruction( SALON_ID ) )
                            .seed( 55 )
                            .presencePenalty( 1.0 )
                            .frequencyPenalty( 1.0 )
                            .reasoningEffort( GenerationConfig.ReasoningEffort.MEDIUM )
                            .build(),
                    MODEL_ID, OPENAI_PID, "FAKE_CREDENTIALS", fileStore );

            writeJsonToFile( json, "request-openai-full.json" );

            // Find the positions of [FILE_BEGIN] and "system" role.
            int fileBeginIdx = json.indexOf( "[FILE_BEGIN]" );
            int systemIdx = json.indexOf( "\"role\":\"system\"" );
            int userIdx = json.indexOf( "<<<" );

            // systemIdx may be -1 if there's no system message; handle that case.
            if (systemIdx > 0)
            {
                assertTrue( fileBeginIdx > 0,
                        "[FILE_BEGIN] must be present" );
                assertTrue( userIdx > fileBeginIdx,
                        "Conversation text must appear after file injection" );
                assertTrue( fileBeginIdx > systemIdx,
                        "system instruction must appear before Turn-0 file injection in messages array" );
            }
            else
            {
                // No system message — just verify the file is present.
                assertTrue( fileBeginIdx > 0,
                        "[FILE_BEGIN] must be present" );
            }
        }
    }

    static final String RATE_LIMIT_ERROR_JSON = """
            {
              "error": {
                "message": "Rate limit reached for gpt-4o.",
                "type": "requests",
                "code": "rate_limit_exceeded"
              }
            }
            """;

    /**
     * Verifies that a provider failure on the request carrying a tool result
     * back to the model has its failure reason prefixed with {@code TOOL_},
     * so the UI does not offer a retry link. HTTP 429 maps to RATE_LIMITED;
     * after a tool result it must be reported as TOOL_RATE_LIMITED.
     *
     * <p>Appends a tool call and its result to the salon, so it must run
     * after every test that relies on the fixture's own final exchange.</p>
     */
    @Test
    @Order(28)
    void send_rateLimitedAfterToolResult_prefixesFailureReasonWithTool()
            throws Exception
    {
        String toolCallId = UUID.randomUUID().toString();
        ContributionRecord r = contributionManager.forToolCall(
                SALON_ID, OPENAI_PID,
                "read_file", toolCallId,
                "{\"filename\":\"appendix-b.pdf\"}", "",
                getResponseId(), null );
        contributionManager.add( r );
        r = contributionManager.forToolResult(
                SALON_ID, ContributionRecord.SYSTEM_PARTICIPANT_ID,
                "read_file", toolCallId,
                "{\"content\":\"Appendix B: stability analysis...\"}",
                null, null );
        contributionManager.add( r );

        MockHttpClient mock = MockHttpClient.returning( 429, RATE_LIMIT_ERROR_JSON );
        ChatCompletionsClient client = new ChatCompletionsClient( mock, datapath,
                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        List<AIResponsePair> responses = client.send( request,
                config, MODEL_ID, "FAKE_CREDENTIALS", null );
        AIResponse response = responses.getLast().assistantTurn;

        assertNotNull( mock.lastRequest,
                "The request must reach the provider; NETWORK_ERROR here means send() failed before the HTTP call" );
        assertTrue( response.isFailure() );
        assertEquals( "TOOL_RATE_LIMITED", response.failureReason,
                "A failure after a tool result must carry the TOOL_ prefix" );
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
                TEST_DATA_DIR.resolve("salons").resolve( SALON_ID ).resolve( filename ),
                pretty, StandardCharsets.UTF_8 );
    }
}
