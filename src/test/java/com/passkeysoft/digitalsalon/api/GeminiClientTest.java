package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.util.UUID;
import tools.FileAccessTool;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.passkeysoft.digitalsalon.api.AIClient.ROLE.user;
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
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class GeminiClientTest
{
    /*
    {
  "tools": [
    {
      "functionDeclarations": [
        {
          "name": "ReadFile",
          "description": "Reads and returns the complete text contents of a specified file from the filesystem.",
          "parameters": {
            "type": "OBJECT",
            "properties": {
              "filePath": {
                "type": "STRING",
                "description": "The absolute or relative path to the file to be read."
              },
              "encoding": {
                "type": "STRING",
                "description": "The text encoding of the file."
              }
            },
            "required": [
              "filePath"
            ]
          }
        },
        {
          "name": "WriteFile",
          "description": "Writes or overwrites text content to a specified file on the filesystem.",
          "parameters": {
            "type": "OBJECT",
            "properties": {
              "filePath": {
                "type": "STRING",
                "description": "The target path where the file should be created or overwritten."
              },
              "content": {
                "type": "STRING",
                "description": "The raw string content to write into the file."
              }
            },
            "required": [
              "filePath",
              "content"
            ]
          }
        }
      ]
    }
  ]
}
     */
    // -------------------------------------------------------------------------
    // Model constants — local because model names are configuration
    // -------------------------------------------------------------------------
    public static final String GEMINI_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/";

    /** Full Gemini Files API base URL. uploadFile() returns URIs using this. */
    static final String GEMINI_FILE_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/files/";


    static final String MODEL_GEMINI_FLASH =
            TestSalonFixtures.MODEL_GEMINI_FLASH;
    static final String MODEL_GEMINI_PRO   =
            TestSalonFixtures.MODEL_GEMINI_PRO;

    // -------------------------------------------------------------------------
    // Shared state
    // -------------------------------------------------------------------------

    static GenerationConfig defaultConfig;
    static GeminiClient     client;

    static ToolDefinitionManager.ToolClassRecord toolClass =
            new ToolDefinitionManager.ToolClassRecord( TEST_DATA_DIR );

    static String customEndpoint = "https://custom.example.com/v1beta/models/";
    private static final String SALON_ID = "gemini-client";

    private static AIRequest request;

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

    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws Exception
    {
        Files.createDirectories( TEST_DATA_DIR );
        Files.deleteIfExists( TEST_DATA_DIR.resolve( "participant.db" ) );
        TestSalonFixtures.reset();
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.GEMINI, SALON_ID );
        ToolDefinition readFile =
                new ToolDefinition(
                        toolClass,  -1,
                        "read_file","read_file",
                        "Reads a file from the working directory.",
                        FileAccessTool.readInputSchema, null, 0, true );

        defaultConfig = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .tool( readFile )
                .maxOutputTokens( 8192 )
                .build();
        client = new GeminiClient(MockHttpClient.returning( 200, "success" ),
                TEST_DATA_DIR, customEndpoint, null );
        request = TestSalonFixtures.buildFullRequest();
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
    void buildRequest_fullHistory_returns18Exchanges()
    {
        assertNotNull( request );
        assertEquals(18 , request.exchanges.size() );
    }

    @Test
    @Order( 2 )
    void buildRequest_geminiFlashResponse_compilesToAiResponsePart()
    {
        Exchange exchange = request.exchanges.get( 2 );
        assertEquals( 1, exchange.parts.size() );

        Part part = exchange.parts.getFirst();
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( GEMINI_FLASH_PID, aiPart.modelId );
        assertEquals( aiPart.modelId, aiPart.participantId );
        assertEquals( TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE,
                aiPart.thoughtSignature );
        assertEquals( TestSalonFixtures.GEMINI_FLASH_RESPONSE, aiPart.text );
    }

    @Test
    @Order( 3 )
    void buildRequest_claudeResponse_compilesToAiResponsePart_noThoughtSignature()
    {
        Part part = request.exchanges.get( 4 ).parts.getFirst();
        assertInstanceOf( AiResponsePart.class, part );

        AiResponsePart aiPart = (AiResponsePart) part;
        assertEquals( TestSalonFixtures.CLAUDE_PID, aiPart.modelId );

        assertNull( aiPart.thoughtSignature );
    }

    @Test
    @Order( 4 )
    void buildRequest_geminiProResponse_hasCorrectThoughtSignature()
    {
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
        String json = assertDoesNotThrow(
                () -> client.buildRequestBody( request, defaultConfig,
                        MODEL_GEMINI_FLASH, 2, "test-api-key", null ) );

        assertNotNull( json );
        assertFalse( json.isBlank() );

        // save the context for debugging.
        writeJsonToFile( json, "request-gemini-flash-full.json" );

        assertTrue( json.contains( "\"contents\"" ) );
        assertTrue( json.contains( "\"system_instruction\"" ) );
        assertTrue( json.contains( "\"generation_config\"" ) );
        assertTrue( json.contains( "\"safety_settings\"" ) );
    }

    @Test
    @Order( 6 )
    void buildRequestBody_geminiFlash_collapsesSameRoleTurns() throws Exception
    {
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            String prevRole = parsed.contents.get( i - 1 ).role.name();
            String currRole = parsed.contents.get( i ).role.name();
            assertNotEquals( prevRole, currRole,
                    "Consecutive same-role turns at index " + i
                    + ": " + prevRole );
        }
    }

    @Test
    @Order( 7 )
    void buildRequestBody_geminiFlash_firstTurnIsUser() throws Exception
    {
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertEquals( user, parsed.contents.getFirst().role,
                "First content turn must be user" );
    }

    @Test
    @Order( 8 )
    void buildRequestBody_geminiFlash_lastTurnIsUser() throws Exception
    {
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        List<GeminiClient.GeminiContent> contents = parsed.contents;
        assertEquals( user, contents.getLast().role,
                "Last content turn must be user" );
    }

    @Test
    @Order( 9 )
    void buildRequestBody_generationConfig_hasCorrectMaxOutputTokens()
            throws Exception
    {
        GenerationConfig config = GenerationConfig.builder()
                .maxOutputTokens( 4096 )
                .temperature( 0.7 )
                .build();

        String json = client.buildRequestBody( request, config,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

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
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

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
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_PRO, GEMINI_PRO_PID, "test-api-key", null );

        assertNotNull( json );
        writeJsonToFile( json, "request-gemini-pro-full.json" );
        assertTrue( json.contains(
                        TestSalonFixtures.GEMINI_PRO_THOUGHT_SIGNATURE ),
                "Gemini Pro thought_signature must be present" );
        assertFalse( json.contains(
                        TestSalonFixtures.GEMINI_FLASH_THOUGHT_SIGNATURE ),
                "Gemini Flash signature must NOT appear in Gemini Pro request" );
    }

    @Test
    @Order( 12 )
    void buildRequestBody_geminiPro_strictRoleAlternation() throws Exception
    {
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_PRO, 2, "test-api-key", null );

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
        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, 2, "test-api-key", null );

        writeJsonToFile( json, "request-gemini-flash-windowed.json" );

        GeminiClient.GeminiGenerateContentRequest parsed =
                AIClient.MAPPER.readValue( json,
                        GeminiClient.GeminiGenerateContentRequest.class );

        assertNotNull( parsed.contents );
        assertFalse( parsed.contents.isEmpty() );
        assertEquals( user, parsed.contents.getFirst().role,
                "First content turn must be user" );
        for ( int i = 1; i < parsed.contents.size(); i++ )
        {
            assertNotEquals( parsed.contents.get( i - 1 ).role, parsed.contents.get( i ).role,
                    "Role alternation violated at index " + i );
        }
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
        List <AIResponsePair> responses = client.parseResponse( httpResponse, GEMINI_PRO_PID,
                MODEL_GEMINI_PRO, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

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
        // toolCallId is generated when missing for Gemini responses.
        String simulatedResponse = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [
                      {
                        "function_call":
                        {
                          "name": "read_file",
                          "args": { "filename": "appendix-a.pdf" }
                        }
                      }
                      ]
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
        List <AIResponsePair> responses = client.parseResponse( httpResponse,
                GEMINI_FLASH_PID, MODEL_GEMINI_FLASH, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );

        assertEquals( "read_file", response.toolName );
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
        List <AIResponsePair> responses = client.parseResponse( httpResponse,
                GEMINI_FLASH_PID, MODEL_GEMINI_FLASH, null, "" );
        AIResponse response = responses.getFirst().assistantTurn;

        assertTrue( response.isFailure() );
        assertEquals( "SAFETY_BLOCK", response.failureReason );
    }


    // -------------------------------------------------------------------------
    // Test 17: send() network failure handling
    // -------------------------------------------------------------------------

    @Test
    @Order( 17 )
    void send_networkFailure_returnsFailureResponse_doesNotThrow()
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

        GeminiClient mockClient = new GeminiClient( mock, TEST_DATA_DIR, GEMINI_BASE_URL, GEMINI_FILE_BASE_URL );

        List <AIResponsePair> responses = assertDoesNotThrow(
                () -> mockClient.send( request, defaultConfig,
                        MODEL_GEMINI_FLASH, "FAKE_CREDENTIALS", null ) );
        AIResponse response = responses.getFirst().assistantTurn;

        assertNotNull( response );
        assertTrue( response.isFailure() );
        assertEquals( "NETWORK_ERROR", response.failureReason );
        assertTrue( response.failureExplanation.contains( "network failure" ) );
    }

    @Test
    @Order( 18 )
    void getEndpointUrl_usesEndpointFieldAndModelIdAndApiKey()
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

        GeminiClient mockClient = new GeminiClient( mock, TEST_DATA_DIR, GEMINI_BASE_URL, GEMINI_FILE_BASE_URL );
//        List <AIResponsePair> responses =
                assertDoesNotThrow(
                () -> mockClient.send( request, defaultConfig,
                        MODEL_GEMINI_FLASH, "FAKE_CREDENTIALS", null ) );
    }

    // -------------------------------------------------------------------------
    // Tests 19: file anchoring behavior
    // -------------------------------------------------------------------------

    @Test
    @Order( 19 )
    void buildRequestBody_ultimateExchangeHasNoFile_omitsFileDataEmitsReinforcement()
    {
        // buildFullRequest() ends at contribution 18 (Alice's final question,
        // no file attached) — but earlier exchanges reference yaddatest.pdf.
        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", null );

        assertFalse( json.contains( "\"file_data\"" ),
                "file_data must NOT be emitted when the ultimate exchange has no file" );
        assertTrue( json.contains( "The following text references" ),
                "CONTEXT_REINFORCEMENT must be emitted for earlier exchanges that reference files" );
    }

    // -------------------------------------------------------------------------
    // Tests 20-24: turn 0 file injection
    // -------------------------------------------------------------------------

    @Test
    @Order( 20 )
    void buildRequestBody_ultimateExchangeHasFile_emitsFileDataAndAnchor()
            throws Exception
    {
        // buildWindowedRequest(2) ends at contribution 19 (Bob's comment
        // with yaddatest.pdf attached) — the ultimate exchange has a FileReferencePart.
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please analyse the methodology in this paper.",
                GEMINI_FLASH_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );
        SalonParticipantRecord alice = pm.getSalonParticipant( SALON_ID,
                ALICE_PID );
        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), List.of( alice.getVcsDetails() )))
        {
            String json = client.buildRequestBody( request, defaultConfig,
                    MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", fileStore );

            assertTrue( json.contains( "\"inlineData\"" ),
                    "file_data must be emitted when the ultimate exchange has a file" );
            assertTrue( json.contains( "yaddatest.pdf" ),
                    "Anchor text must include the filename" );
        }
    }

    @Test
    @Order( 21 )
    void buildRequestBody_withFileInUltimateExchange_firstContentTurnIsUserWithFileData()
            throws Exception
    {
        // After TestSalonFixtures ensures the last exchange has a FileReferencePart,
        // turn 0 must be a user-role content entry containing a file_data part.
        request = TestSalonFixtures.buildFullRequest(); // Now 19 exchanges with file reference last
        SalonParticipantRecord alice = pm.getSalonParticipant( SALON_ID,
                ALICE_PID );

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request, defaultConfig,
                    MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", fileStore );

            writeJsonToFile( json, "request-gemini-flash-file.json" );

            GeminiClient.GeminiGenerateContentRequest parsed =
                    AIClient.MAPPER.readValue( json,
                            GeminiClient.GeminiGenerateContentRequest.class );

            assertNotNull( parsed.contents );
            assertFalse( parsed.contents.isEmpty() );

            GeminiClient.GeminiContent turn0 = parsed.contents.getFirst();
            assertEquals( user, turn0.role,
                    "Turn 0 must be a user-role turn" );
            assertNotNull( turn0.parts,
                    "Turn 0 must have parts" );

            boolean hasFileData = turn0.parts.stream()
                    .anyMatch( p -> p.inlineData != null );
            assertTrue( hasFileData,
                    "Turn 0 must contain an inline_data part" );
        }
    }

    @Test
    @Order( 22 )
    void buildRequestBody_turn0LabelText_containsWhatFollowsAndFilename()
            throws Exception
    {
        // The second part of turn 0 must be a text label of the form
        // "What follows is the contents of {SalonName}/{FileName}".
        // AIRequest request = TestSalonFixtures.buildFullRequest();

        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ),  null ))
        {
            String json = client.buildRequestBody( request, defaultConfig,
                    MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", fileStore );

            GeminiClient.GeminiGenerateContentRequest parsed =
                    AIClient.MAPPER.readValue( json,
                            GeminiClient.GeminiGenerateContentRequest.class );

            GeminiClient.GeminiContent turn0 = parsed.contents.getFirst();
            assertNotNull( turn0.parts );
            assertFalse( turn0.parts.isEmpty() );

            // The second part must be the text label, after the file_data part.
            String labelText = turn0.parts.get( 1 ).text;
            assertNotNull( labelText,
                    "First part of turn 0 must be a text label" );
            assertTrue( labelText.contains( "ATTACHMENT_METADATA" ),
                    "Turn 0 label must contain 'The name of this inline data is'; got: " + labelText );
            assertTrue( labelText.contains( "yaddatest.pdf" ),
                    "Turn 0 label must contain the filename; got: " + labelText );
        }
    }

    @Test
    @Order( 23 )
    void buildRequestBody_ultimateExchangeWithFile_emitsFollowingTextReferencesAnnotation()
    {
        // When the ultimate exchange contains a FileReferencePart the mandatory
        // annotation "The following text references" must appear in the
        // corresponding target-exchange user-role turn (not turn 0).
        try ( IFileStore fileStore = IFileStore.build(
                SALONS_ROOT, null ))
        {
            String json = client.buildRequestBody( request, defaultConfig,
                    MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", fileStore );

            assertTrue( json.contains( "The following text references" ),
                    "Mandatory file annotation must appear in the ultimate exchange turn" );
        }
    }

    /**
     * Verifies that a tool_use response naming svn_status -- the real tool
     * registered by ToolDefinitionManagerTest -- round-trips correctly
     * through parseBlocks(), including its actual argument shape
     * (repo_path), not a generic placeholder argument.
     */
    @Test
    @Order( 24 )
    void parseResponse_toolUseResponse_svnStatus_extractsToolCallWithRepoPath()
    {
        String svnStatusToolUseJson = """
                {
                  "candidates": [
                  {
                    "content": 
                    {
                      "role": "model",
                      "parts": 
                      [
                        {
                          "function_call" :
                          {
                            "id": "toolu_01SvnStatusExample",
                            "name": "svn_status",
                            "args":
                            {
                              "repo_path": "C:/projects/digitalsalon"
                            }
                          } 
                        }
                      ]
                    },
                    "finishReason": "STOP"
                  } ],
                  "model_version": "gemini-flash",
                  "usage_metadata": {},
                  "responseId": "resp_abc123"
                }
                """;

        HttpResponse<String> httpResponse = mockResponse( 200, svnStatusToolUseJson );

        List<AIResponsePair> responses = client.parseResponse( httpResponse, GEMINI_FLASH_PID, MODEL_GEMINI_FLASH, null, "" );
        AIResponse response = responses.getLast().assistantTurn;

        assertFalse( response.isFailure() );
        assertTrue( response.isToolCall() );
        assertEquals( "toolu_01SvnStatusExample", response.toolCallId );
        assertEquals( "svn_status", response.toolName );
        assertTrue( response.argumentsJson.contains( "repo_path" ) );
        assertTrue( response.argumentsJson.contains( "digitalsalon" ) );
    }

//    @Test
//    @Order( 25 )

    /**
     * This test is no longer applicable. When Gemini sees a native tool call it assumes that
     * it is enabled going forward, no mather what the enabled tool list says. Therefore, the
     * only way to deal with Gemini is to simply collapse all native tool calls into user messages.
     * Only the last model message and the last user message may reference tool calls.
     * @throws Exception
     */
    void buildRequestBody_toolCallResultFromTargetModel_appearsAsNativeMessagesNotCollapsed()
            throws Exception
    {
        // must match an allowed name, or it will be excluded.
        ContributionRecord call = contributionManager.forToolCall(
                SALON_ID, GEMINI_FLASH_PID,
                "read_file", "toolu_same_model_001",
                "{\"path\":\"foo.bar\"}",
                null, "resp_same_model_001", "reasoning" );
        contributionManager.add( call );

        ContributionRecord result = contributionManager.forToolResult(
                SALON_ID, 0,
                "read_file", "toolu_same_model_001",
                "{\"content\":[{\"type\":\"text\",\"text\":\"M file.txt\"}],\"isError\":false}",
                null, null );
        contributionManager.add( result );

//        AIRequest request = TestSalonFixtures.buildWindowedRequest( 2 );
        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

//        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        String json = client.buildRequestBody( request, defaultConfig,
                MODEL_GEMINI_FLASH, GEMINI_FLASH_PID, "test-api-key", null );

        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree( json );
        JsonNode messages = root.get( "contents" );
        int last = messages.size() - 1;

        JsonNode userMessage      = messages.get( last );
        JsonNode assistantMessage = messages.get( last - 1 );

        assertEquals( "user", userMessage.get( "role" ).asText(),
                "Last message must be the tool_result, as a user-role message" );
        assertEquals( "model", assistantMessage.get( "role" ).asText(),
                "Second-to-last message must be the tool_use, as an assistant-role message" );

        JsonNode parts = userMessage.path(  "parts" );
        for ( JsonNode part : parts )
        {
            if ( part.has( "functionResponse" ) )
            {
                JsonNode functionResponse = part.get( "functionResponse" );
                String   name             = functionResponse.path( "name" ).asText();
                JsonNode response         = functionResponse.path( "response" );
                assertEquals( "read_file", name );
                for (JsonNode r : response.get( "content" ) )
                {
                    JsonNode foo = r.get( "text" );
                    assertEquals( "M file.txt", foo.asText() );
                    {
                        JsonNode f = foo;
                    }
                }
            }
        }

        JsonNode toolUseBlock = assistantMessage.get( "parts" ).get( 0 ).get("functionCall");
        assertEquals( "read_file", toolUseBlock.get( "name" ).asText() );
//        assertEquals( "tool_use", toolUseBlock.get(0).get( "type" ).asText() );
        JsonNode args = toolUseBlock.get( "args" );
        assertEquals( "foo.bar", args.get( "path" ).asText() );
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


        MockHttpClient mock = MockHttpClient.returning( 503, RATE_LIMIT_ERROR_JSON );

//        ChatCompletionsClient client = new ChatCompletionsClient( mock, datapath,
//                DEFAULT_CHAT_COMPLETIONS_ENDPOINT, null );
        client = new GeminiClient(mock,
                TEST_DATA_DIR, customEndpoint, null );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        List<AIResponsePair> responses = client.send( request,
                GenerationConfig.builder()
                        .maxOutputTokens( 4096 )
                        .temperature( 0.7 )
                        .build(),
                MODEL_GEMINI_FLASH, "FAKE_CREDENTIALS", null );
        AIResponse response = responses.getLast().assistantTurn;

        assertNotNull( mock.lastRequest,
                "The request must reach the provider; NETWORK_ERROR here means send() failed before the HTTP call" );
        assertTrue( response.isFailure() );
        assertEquals( "TOOL_RATE_LIMITED", response.failureReason,
                "A failure after a tool result must carry the TOOL_ prefix" );
    }
}
