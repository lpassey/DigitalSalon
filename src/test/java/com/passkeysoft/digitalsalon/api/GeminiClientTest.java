package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AiResponsePart;
import com.passkeysoft.digitalsalon.dto.Exchange;
import com.passkeysoft.digitalsalon.dto.FileReferencePart;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.Part;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * <p>Gemini requires {@link FileReferencePart#fileKey} to be a provider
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


    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws Exception
    {
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.GEMINI);
        defaultConfig = GenerationConfig.withMaxTokens( 8192 );
        client        = new GeminiClient();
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
                    String filename = java.nio.file.Path.of( fileRef.fileKey )
                            .getFileName().toString();
                    int    dot  = filename.lastIndexOf( '.' );
                    String base = dot > 0 ? filename.substring( 0, dot )
                                          : filename;
                    fileRef.fileKey = GeminiClient.GEMINI_FILE_BASE_URL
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
                TestSalonFixtures.SALON_DIR.resolve( filename ),
                pretty, StandardCharsets.UTF_8 );
    }


    // -------------------------------------------------------------------------
    // Tests 1–4: AIRequest structure
    // -------------------------------------------------------------------------

    @Test
    @Order( 1 )
    void buildRequest_fullHistory_returns11Exchanges() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );
        assertEquals( 11, request.exchanges.size() );
    }

    @Test
    @Order( 2 )
    void buildRequest_geminiFlashResponse_compilesToAiResponsePart()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        Exchange exchange = request.exchanges.get( 2 );
        assertEquals( 1, exchange.parts.size() );

        Part part = exchange.parts.get( 0 );
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( MODEL_GEMINI_FLASH, aiPart.modelId );
        assertEquals( TestSalonFixtures.PROVIDER_GEMINI, aiPart.provider );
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

        Part part = request.exchanges.get( 3 ).parts.get( 0 );
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( TestSalonFixtures.MODEL_CLAUDE, aiPart.modelId );
        assertEquals( TestSalonFixtures.PROVIDER_ANTHROPIC, aiPart.provider );
        assertNull( aiPart.thoughtSignature );
    }

    @Test
    @Order( 4 )
    void buildRequest_geminiProResponse_hasCorrectThoughtSignature()
            throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();

        Part part = request.exchanges.get( 9 ).parts.get( 0 );
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( MODEL_GEMINI_PRO, aiPart.modelId );
        assertEquals( TestSalonFixtures.GEMINI_PRO_THOUGHT_SIGNATURE,
                aiPart.thoughtSignature );
        assertFalse( TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE
                        .equals( aiPart.thoughtSignature ),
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
                        MODEL_GEMINI_FLASH, "test-api-key" ) );

        assertNotNull( json );
        assertFalse( json.isBlank() );
        assertTrue( json.contains( "\"contents\"" ) );
        assertTrue( json.contains( "\"system_instruction\"" ) );
        assertTrue( json.contains( "\"generation_config\"" ) );
        assertTrue( json.contains( "\"safety_settings\"" ) );
        assertTrue( json.contains( "\"file_data\"" ),
                "Request must contain a file_data part" );
        assertTrue( json.contains(
                        GeminiClient.GEMINI_FILE_BASE_URL + "stub-paper" ),
                "file_uri must use the stub file ID" );

        writeJsonToFile( json, "request-gemini-flash-full.json" );
    }

    @Test
    @Order( 6 )
    void buildRequestBody_geminiFlash_collapsesSameRoleTurns() throws Exception
    {
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubUri( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            String prevRole = parsed.contents.get( i - 1 ).role;
            String currRole = parsed.contents.get( i ).role;
            assertFalse( prevRole.equals( currRole ),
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
                MODEL_GEMINI_FLASH, "test-api-key" );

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
                MODEL_GEMINI_FLASH, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        List<GeminiClient.GeminiContent> contents = parsed.contents;
        assertEquals( "user", contents.get( contents.size() - 1 ).role,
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
                MODEL_GEMINI_FLASH, "test-api-key" );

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
                MODEL_GEMINI_FLASH, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.systemInstruction );
        assertNotNull( parsed.systemInstruction.parts );
        assertFalse( parsed.systemInstruction.parts.isEmpty() );
        assertTrue( parsed.systemInstruction.parts.get( 0 ).text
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
                MODEL_GEMINI_PRO, "test-api-key" );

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
                MODEL_GEMINI_PRO, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        List<GeminiClient.GeminiContent> contents = parsed.contents;
        for ( int i = 1; i < contents.size(); i++ )
        {
            assertFalse( contents.get( i - 1 ).role.equals(
                            contents.get( i ).role ),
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
                MODEL_GEMINI_FLASH, "test-api-key" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        assertEquals( "user", parsed.contents.get( 0 ).role,
                "First content turn must be user" );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            assertFalse(
                    parsed.contents.get( i - 1 ).role.equals(
                            parsed.contents.get( i ).role ),
                    "Role alternation violated at index " + i );
        }

        writeJsonToFile( json, "request-gemini-flash-windowed.json" );
    }


    // -------------------------------------------------------------------------
    // Tests 14–16: parseResponse()
    // -------------------------------------------------------------------------

    @Test
    @Order( 14 )
    void parseResponse_textResponse_withThoughtSignature() throws Exception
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

        AIResponse response = client.parseResponse( simulatedResponse,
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
    void parseResponse_toolCallResponse() throws Exception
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

        AIResponse response = client.parseResponse( simulatedResponse,
                MODEL_GEMINI_FLASH );

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );
        assertEquals( 1, response.toolCalls.size() );

        AIResponse.ToolCallResult toolCall = response.toolCalls.get( 0 );
        assertEquals( "ReadFile", toolCall.toolName );
        assertNotNull( toolCall.toolCallId,
                "Gemini public API should return a random UUID on function_call" );
        assertNotNull( toolCall.argumentsJson );
        assertTrue( toolCall.argumentsJson.contains( "appendix-a.pdf" ) );
    }

    @Test
    @Order( 16 )
    void parseResponse_safetyBlock_returnsFailureResponse() throws Exception
    {
        String simulatedResponse = """
                {
                  "prompt_feedback": {
                    "block_reason": "SAFETY"
                  }
                }
                """;

        AIResponse response = client.parseResponse( simulatedResponse,
                MODEL_GEMINI_FLASH );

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

        GeminiClient mockClient = new GeminiClient( mock );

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
}
