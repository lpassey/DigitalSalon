package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.*;
import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link GeminiClient#buildRequestBody} and the
 * full pipeline from ContributionRecord to AIRequest to Gemini JSON.
 *
 * <p>Uses {@link TestSalonFixtures} for the shared canonical conversation
 * history. The same AIRequest that drives these tests also drives
 * {@link ClaudeClientTest}, confirming provider-neutral design.</p>
 *
 * <p>No real HTTP calls are made. JSON request body output files are written
 * to the Salon directory for inspection and API submission.</p>
 *
 * <h2>Hydration</h2>
 * <p>Gemini requires {@link FileReferencePart#remoteKey} to be a provider
 * file URI before {@code buildRequestBody()} is called. Unit tests use
 * a deterministic stub URI via {@link #hydrateWithStubUri}. Empirical
 * API tests use the real Gemini Files API URI from a prior upload.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class GeminiClientTest
{
    // -------------------------------------------------------------------------
    // Model constants — local because model names are configuration
    // -------------------------------------------------------------------------

    static final String MODEL_GEMINI_FLASH =
            TestSalonFixtures.MODEL_GEMINI_FLASH;
    static final String MODEL_GEMINI_PRO   =
            TestSalonFixtures.MODEL_GEMINI_PRO;

    // -------------------------------------------------------------------------
    // Shared state
    // -------------------------------------------------------------------------

    static GenerationConfig defaultConfig;
    static GeminiClient     client;

    static String customEndpoint = "https://custom.example.com/v1beta/models/";
    private static final String SALON_ID = "gemini-client";
    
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
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.GEMINI, SALON_ID );
        ToolDefinition readFile =
                new ToolDefinition(
                        "ReadFile",
                        "Reads a file from the working directory.",
                        new com.passkeysoft.digitalsalon.dto.ToolDefinition.InputSchema(
                                "object",
                                java.util.Map.of( "filename",
                                        new ToolDefinition
                                                .InputSchema.ParameterDescriptor(
                                                "string",
                                                "The name of the file to read." ) ),
                                java.util.List.of( "filename" ) ) );
        
        defaultConfig = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .tool( readFile )
                .maxOutputTokens( 8192 )
                .build();
        client = new GeminiClient(MockHttpClient.returning( 200, "success" ),
                TEST_DATA_DIR, customEndpoint );
    }


    // -------------------------------------------------------------------------
    // Gemini-specific file hydration
    //
    // Gemini requires fileKey to be a provider file URI. Unit tests use a
    // deterministic stub URI derived from the filename. The real Gemini
    // Files API URI is only available after a real upload (GeminiApiTest).
    // -------------------------------------------------------------------------

    /**
     * Hydrates FileReferenceParts in the AIRequest with stub Gemini file URIs.
     * Simulates the MCP hydration step that occurs in production before send().
     *
     * <p>Uses the same stub URI format that {@link GeminiClient#uploadFile}
     * returns in its phase 1 stub implementation.</p>
     *
     * @param request the AIRequest to hydrate (mutated in place)
     */
    private static void hydrateWithStubUri( AIRequest request )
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
                    fileRef.remoteKey = GeminiClient.GEMINI_FILE_BASE_URL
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
                TEST_DATA_DIR.resolve("salons").resolve( SALON_ID ).resolve( filename ),
                pretty, StandardCharsets.UTF_8 );
    }


    // -------------------------------------------------------------------------
    // Tests 1–4: AIRequest structure
    // -------------------------------------------------------------------------

    @Test
    @Order( 1 )
    void buildRequest_fullHistory_returns14Exchanges() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );
        assertEquals(18 , request.exchanges.size() );
    }

    @Test
    @Order( 2 )
    void buildRequest_geminiFlashResponse_compilesToAiResponsePart()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        Exchange exchange = request.exchanges.get( 2 );
        assertEquals( 1, exchange.parts.size() );

        Part part = exchange.parts.getFirst();
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( GEMINI_FLASH_PID, aiPart.modelId );
//        assertEquals( TestSalonFixtures.PROVIDER_GEMINI, aiPart.provider );
        assertEquals( TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE,
                aiPart.thoughtSignature );
        assertEquals( TestSalonFixtures.GEMINI_FLASH_RESPONSE, aiPart.text );
    }

    @Test
    @Order( 3 )
    void buildRequest_claudeResponse_compilesToAiResponsePart_noThoughtSignature()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        Part part = request.exchanges.get( 4 ).parts.getFirst();
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( TestSalonFixtures.CLAUDE_PID, aiPart.modelId );

        assertNull( aiPart.thoughtSignature );
    }

    @Test
    @Order( 4 )
    void buildRequest_geminiProResponse_hasCorrectThoughtSignature()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        Exchange ex = request.exchanges.get( 12 );
        Part part =ex.parts.getFirst();
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( GEMINI_PRO_PID, aiPart.modelId );
        assertEquals( TestSalonFixtures.GEMINI_PRO_THOUGHT_SIGNATURE,
                aiPart.thoughtSignature );
        assertNotEquals( TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE, aiPart.thoughtSignature,
                "Gemini Pro signature must differ from Gemini Flash signature" );
    }


    // -------------------------------------------------------------------------
    // Tests 5–10: buildRequestBody() for gemini-2.5-flash
    // -------------------------------------------------------------------------

    @Test
    @Order( 5 )
    void buildRequestBody_geminiFlash_producesValidJson() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = assertDoesNotThrow(
                () -> client.buildRequestBody( request, defaultConfig,
                        MODEL_GEMINI_FLASH, 2,"test-api-key" ) );

        assertNotNull( json );
        assertFalse( json.isBlank() );
        assertTrue( json.contains( "\"contents\"" ) );
        assertTrue( json.contains( "\"system_instruction\"" ) );
        assertTrue( json.contains( "\"generation_config\"" ) );
        assertTrue( json.contains( "\"safety_settings\"" ) );
//        assertTrue( json.contains( "\"file_data\"" ),
//                "Request must contain a file_data part" );
//        assertTrue( json.contains(
//                        GeminiClient.GEMINI_FILE_BASE_URL + "stub-paper" ),
//                "file_uri must use the stub file ID" );

        writeJsonToFile( json, "request-gemini-flash-full.json" );
    }

    @Test
    @Order( 6 )
    void buildRequestBody_geminiFlash_collapsesSameRoleTurns() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2,"test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            String prevRole = parsed.contents.get( i - 1 ).role;
            String currRole = parsed.contents.get( i ).role;
            assertNotEquals( prevRole, currRole,
                    "Consecutive same-role turns at index " + i
                    + ": " + prevRole );
        }
    }

    @Test
    @Order( 7 )
    void buildRequestBody_geminiFlash_firstTurnIsUser() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertEquals( "user", parsed.contents.getFirst().role,
                "First content turn must be user" );
    }

    @Test
    @Order( 8 )
    void buildRequestBody_geminiFlash_lastTurnIsUser() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        List<GeminiClient.GeminiContent> contents = parsed.contents;
        assertEquals( "user", contents.getLast().role,
                "Last content turn must be user" );
    }

    @Test
    @Order( 9 )
    void buildRequestBody_generationConfig_hasCorrectMaxOutputTokens()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .temperature( 0.7 )
                .build();

        String json = client.buildRequestBody( request, config,
                MODEL_GEMINI_FLASH, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.generationConfig );
        assertEquals( 4096, parsed.generationConfig.maxOutputTokens );
        assertEquals( 0.7, parsed.generationConfig.temperature, 0.001 );
        assertTrue( json.contains( "\"max_output_tokens\": 4096" )
                        || json.contains( "\"max_output_tokens\":4096" ),
                "maxOutputTokens must serialize as integer, not float" );
    }

    @Test
    @Order( 10 )
    void buildRequestBody_systemInstruction_isPresent() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.systemInstruction );
        assertNotNull( parsed.systemInstruction.parts );
        assertFalse( parsed.systemInstruction.parts.isEmpty() );
        assertTrue( parsed.systemInstruction.parts.getFirst().text
                .contains( "peer review" ) );
    }


    // -------------------------------------------------------------------------
    // Tests 11–13: buildRequestBody() for gemini-3.x-pro
    // -------------------------------------------------------------------------

    @Test
    @Order( 11 )
    void buildRequestBody_geminiPro_injectsCorrectThoughtSignature()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_PRO, GEMINI_PRO_PID, "test-api-key" );

        assertNotNull( json );
        assertTrue( json.contains(
                        TestSalonFixtures.GEMINI_PRO_THOUGHT_SIGNATURE ),
                "Gemini Pro thought_signature must be present" );
        assertFalse( json.contains(
                        TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE ),
                "Gemini Flash signature must NOT appear in Gemini Pro request" );

        writeJsonToFile( json, "request-gemini-pro-full.json" );
    }

    @Test
    @Order( 12 )
    void buildRequestBody_geminiPro_strictRoleAlternation() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_PRO, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        List<GeminiClient.GeminiContent> contents = parsed.contents;
        for ( int i = 1; i < contents.size(); i++ )
        {
            assertNotEquals( contents.get( i - 1 ).role, contents.get( i ).role,
                    "Consecutive same-role turns at index " + i
                            + " for gemini-pro: " + contents.get( i ).role );
        }
    }

    @Test
    @Order( 13 )
    void buildRequestBody_windowedContext_stillAlternates() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildWindowedRequest( 5 );
        assertNotNull( request );
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        assertEquals( "user", parsed.contents.getFirst().role,
                "First content turn must be user" );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            assertNotEquals( parsed.contents.get( i - 1 ).role, parsed.contents.get( i ).role,
                    "Role alternation violated at index " + i );
        }

        writeJsonToFile( json, "request-gemini-flash-windowed.json" );
    }


    // -------------------------------------------------------------------------
    // Tests 14–16: parseResponse()
    // -------------------------------------------------------------------------

    @Test
    @Order( 14 )
    void parseResponse_textResponse_withThoughtSignature()
    {
        String simulatedResponse = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [
                        { "text": "thinking...", "thought": true },
                        { "thought_signature": "bmV3LXRob3VnaHQtc2lnbmF0dXJl" },
                        { "text": "The null hypothesis would state that the observed convergence pattern is indistinguishable from random sorting." }
                      ]
                    },
                    "finishReason": "STOP"
                  }],
                  "usageMetadata": {
                    "promptTokenCount": 1024,
                    "candidatesTokenCount": 64,
                    "cachedContentTokenCount": 0
                  },
                  "responseId": "test-response-id-001"
                }
                """;
        
        HttpResponse<String> httpResponse = mockResponse( 200, simulatedResponse );
        AIResponse response = client.parseResponse( httpResponse, GEMINI_PRO_PID,
                MODEL_GEMINI_PRO );

        assertFalse( response.isFailure() );
        assertNotNull( response.responseText );
        assertTrue( response.responseText.contains( "null hypothesis" ) );
        assertEquals( "bmV3LXRob3VnaHQtc2lnbmF0dXJl",
                response.thoughtSignature );
        assertEquals( 1024, response.inputTokens );
        assertEquals( 64,   response.outputTokens );
        assertFalse( response.isToolCall() );
    }

    @Test
    @Order( 15 )
    void parseResponse_toolCallResponse()
    {
        // Note: Gemini public v1beta API does not return id on function_call.
        // toolCallId is always null for Gemini responses.
        String simulatedResponse = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "function_call": {
                          "name": "ReadFile",
                          "args": { "path": "appendix-a.pdf" }
                        }
                      }]
                    },
                    "finishReason": "STOP"
                  }],
                  "usageMetadata": {
                    "promptTokenCount": 512,
                    "candidatesTokenCount": 32
                  }
                }
                """;

        HttpResponse<String> httpResponse = mockResponse( 200, simulatedResponse );
        AIResponse response = client.parseResponse( httpResponse,
                GEMINI_FLASH_PID, MODEL_GEMINI_FLASH );

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );
 
        assertEquals( "ReadFile", response.toolName );
        assertNotNull( response.toolCallId,
                "Gemini public API should return a random UUID on function_call" );
        assertNotNull( response.argumentsJson );
        assertTrue( response.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    @Test
    @Order( 16 )
    void parseResponse_safetyBlock_returnsFailureResponse()
    {
        String simulatedResponse = """
                {
                  "prompt_feedback": {
                    "block_reason": "SAFETY"
                  }
                }
                """;
        HttpResponse<String> httpResponse = mockResponse( 200, simulatedResponse );
        AIResponse response = client.parseResponse( httpResponse,
                GEMINI_FLASH_PID, MODEL_GEMINI_FLASH );

        assertTrue( response.isFailure() );
        assertEquals( "SAFETY_BLOCK", response.failureReason );
    }


    // -------------------------------------------------------------------------
    // Test 17: send() network failure handling
    // -------------------------------------------------------------------------

    @Test
    @Order( 17 )
    void send_networkFailure_returnsFailureResponse_doesNotThrow()
            throws Exception
    {
        // Use MockHttpClient throwing IOException to simulate network failure
        MockHttpClient mock = new MockHttpClient(
                new MockHttpClient.MockResponse( 200, "" ) )
        {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                    java.net.http.HttpRequest              request,
                    java.net.http.HttpResponse.BodyHandler<T> handler )
                    throws java.io.IOException
            {
                throw new java.io.IOException( "Simulated network failure" );
            }
        };

        GeminiClient mockClient = new GeminiClient( mock, TEST_DATA_DIR, GeminiClient.GEMINI_FILE_BASE_URL );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        AIResponse response = assertDoesNotThrow(
                () -> mockClient.send( request, defaultConfig,
                        MODEL_GEMINI_FLASH, "fake-key" ) );

        assertNotNull( response );
        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason );
        assertTrue( response.failureExplanation.contains( "network failure" ) );
    }
    
    @Test
    @Order( 18 )
    void getEndpointUrl_usesEndpointFieldAndModelIdAndApiKey()
            throws Exception
    {
        String url = client.getEndpointUrl( "gemini-2.5-flash", "test-key" );
        assertEquals(
                customEndpoint + "gemini-2.5-flash:generateContent?key=test-key",
                url,
                "getEndpointUrl must use the injected endpoint field, not the "
                        + "hardcoded GEMINI_BASE_URL constant" );
        
        // Use MockHttpClient throwing IOException to simulate network failure
        MockHttpClient mock = new MockHttpClient(
                new MockHttpClient.MockResponse( 200, "" ) )
        {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                    java.net.http.HttpRequest              request,
                    java.net.http.HttpResponse.BodyHandler<T> handler )
                    throws java.io.IOException
            {
                throw new java.io.IOException( "Simulated network failure" );
            }
        };
        
        GeminiClient mockClient = new GeminiClient( mock, TEST_DATA_DIR, GeminiClient.GEMINI_FILE_BASE_URL );
        
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        AIResponse response = assertDoesNotThrow(
                () -> mockClient.send( request, defaultConfig,
                        MODEL_GEMINI_FLASH, "fake-key" ) );
    }
    
    // -------------------------------------------------------------------------
    // Tests 19-20: file anchoring behavior
    // -------------------------------------------------------------------------
    
    @Test
    @Order( 19 )
    void buildRequestBody_ultimateExchangeHasNoFile_omitsFileDataEmitsReinforcement()
            throws Exception
    {
        // buildFullRequest() ends at contribution 18 (Alice's final question,
        // no file attached) — but earlier exchanges reference paper.pdf.
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );
        
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key" );
        
        assertFalse( json.contains( "\"file_data\"" ),
                "file_data must NOT be emitted when the ultimate exchange has no file" );
        assertTrue( json.contains( "CONTEXT_REINFORCEMENT" ),
                "CONTEXT_REINFORCEMENT must be emitted for earlier exchanges that reference files" );
    }
    
    @Test
    @Order( 20 )
    void buildRequestBody_ultimateExchangeHasFile_emitsFileDataAndAnchor()
            throws Exception
    {
        // buildWindowedRequest(3) ends at contribution 2 (Bob's comment
        // with paper.pdf attached) — the ultimate exchange has a FileReferencePart.
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please analyse the methodology in this paper.",
                GEMINI_FLASH_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );
        
        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        assertNotNull( request );
        hydrateWithStubUri( request );
        
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key" );
        
        assertTrue( json.contains( "\"file_data\"" ),
                "file_data must be emitted when the ultimate exchange has a file" );
        assertTrue( json.contains( "ATTACHMENT_METADATA" ),
                "ATTACHMENT_METADATA anchor must follow the file_data part" );
        assertTrue( json.contains( "paper.pdf" ),
                "Anchor text must include the filename" );
    }
}
