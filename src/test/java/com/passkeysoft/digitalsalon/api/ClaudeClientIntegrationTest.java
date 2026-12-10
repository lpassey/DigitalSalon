package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.*;

import static com.passkeysoft.digitalsalon.api.ClaudeClientTest.*;
import static com.passkeysoft.digitalsalon.api.ClaudeClientTest.SALON_ID;
import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.*;
import static com.passkeysoft.digitalsalon.persistence.ContributionManager.DEFAULT_SYSTEM_INSTRUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Integration tests for {@link ClaudeClient} -- tests whose assertions depend
 * on real file content, conversation history built up via
 * {@code ContributionManager} during the test itself, or another test
 * class's persisted database, rather than only on ClaudeClient's own
 * translation logic given a fixed input.
 *
 * <p>Statically imports the shared fixtures, response JSON, and helper
 * methods from {@link ClaudeClientTest} rather than duplicating them --
 * {@code fileStore} here is this class's own field, populated by this
 * class's own {@code @BeforeAll}, since JUnit's per-class lifecycle means
 * {@link ClaudeClientTest}'s {@code @BeforeAll} is not guaranteed to have
 * run before this class's tests execute.</p>
 *
 * <p>Tests 32-33 (svn_status) depend on {@code ToolDefinitionManagerTest}
 * having already run and populated {@code tool.db} with the SVN tool
 * fixtures -- run that suite first.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class ClaudeClientIntegrationTest
{
    static IFileStore fileStore;

    @BeforeAll
    static void setup() throws Exception
    {
        Files.createDirectories( TEST_DATA_DIR );
        TestSalonFixtures.reset();
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.CLAUDE, SALON_ID );
        fileStore = IFileStore.build( SALONS_ROOT, null );
    }

    @BeforeEach
    void initConfig()
    {
        config = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .maxOutputTokens( 2048 )
                .build();
    }


    // -------------------------------------------------------------------------
    // Tests 1-4: Turn-0 file injection -- depend on real bytes read from disk
    // via FileStore, and on contributions added during the test itself.
    // -------------------------------------------------------------------------

    /**
     * Verifies that when the ultimate exchange contains a FileReferencePart
     * for a PDF, the first message in the output is a user message containing
     * a document block with source.type "base64" and media_type
     * "application/pdf", preceded by a label text part.
     */
    @Test
    @Order( 1 )
    void buildRequestBody_ultimateExchangeHasPdf_turn0IsPdfDocumentBlock()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please analyse the methodology in this paper.",
                CLAUDE_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );

        try ( IFileStore fileReader = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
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
    @Order( 2 )
    void buildRequestBody_ultimateExchangeHasNonPdfFile_turn0UsesTextFallback()
            throws Exception
    {
        Path csvPath = SALONS_ROOT.resolve( SALON_ID ).resolve( "data.csv" );
        Files.writeString( csvPath, "col1,col2\nval1,val2\n", StandardCharsets.UTF_8 );

        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Please look at this data.",
                CLAUDE_PID, Path.of( "data.csv" ) );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        try ( IFileStore fileReader = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-turn0-csv-fallback.json" );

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
    @Order( 3 )
    void buildRequestBody_ultimateExchangeHasFile_emitsFollowingTextReferencesAnnotation()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "What does the attached script to?",
                CLAUDE_PID, Path.of( "test.py" ) );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

        ClaudeClient client = clientReturning( 200, TEXT_RESPONSE_JSON );

        try ( IFileStore fileReader = IFileStore.build( SALONS_ROOT, null ))
        {
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            assertTrue( json.contains( "The following text references" ),
                    "Ultimate exchange must carry 'The following text references' annotation" );
        }
    }

    /**
     * Verifies that when a file is injected at turn 0 AND system instructions
     * are present, the initialization exchange follows at turn 1 -- it must
     * not appear before the file injection.
     */
    @Test
    @Order( 4 )
    void buildRequestBody_turn0FilePresent_initExchangeFollowsAfterTurn0()
            throws Exception
    {
        ContributionRecord r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Review section 2.",
                CLAUDE_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        AIRequest request = TestSalonFixtures.buildFullRequest();
        assertNotNull( request );

        ClaudeClient client = new ClaudeClient(
                MockHttpClient.withSequence(
                        new MockHttpClient.MockResponse( 200, TEXT_RESPONSE_JSON ) ),
                TEST_DATA_DIR,
                ANTHROPIC_MESSAGES_ENDPOINT,
                ANTHROPIC_FILES_ENDPOINT );

        try ( IFileStore fileReader = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-turn0-with-init.json" );

            int documentIdx = json.indexOf( "\"document\"" );
            int initIdx = json.indexOf( "Review the system instruction" );

            assertTrue( documentIdx > 0,
                    "document block must be present when file is in ultimate exchange" );
            assertTrue( initIdx < 0 || documentIdx < initIdx,
                    "File injection at turn 0 must precede the init exchange content" );
        }
    }


    // -------------------------------------------------------------------------
    // Tests 5-6: server-tool-use response replay -- read real fixture JSON
    // from disk and replay a multi-turn conversation via ContributionManager.
    // -------------------------------------------------------------------------

    @Test
    @Order( 5 )
    void parseResponse_serverToolUseResponse()
            throws Exception
    {
        String fetch = Files.readString( Path.of( "src/test/resources/fetch.json" ) );
        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, fetch );

        try ( IFileStore fileReader = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID,
                    MODEL_ID, fileReader, "" );
            AIResponsePair responsePair = responses.getFirst();
            AIResponse response = responsePair.assistantTurn;
            assertFalse( response.isFailure() );
            assertTrue( response.isToolCall() );
            assertEquals( responsePair.userTurn.toolCallId, response.toolCallId,
                    "toolCallId must be populated from tool_use id -- "
                            + "Anthropic tool use IDs are stable and must be round-tripped" );
            response = responses.get( 1 ).assistantTurn;
            assertEquals( "web_fetch", response.toolName );
            assertTrue( response.argumentsJson.contains( "morphogenesis/index.html" ) );

            ContributionRecord r = contributionManager.forToolCall(
                    SALON_ID, targetPid,
                    response.toolName, response.toolCallId,
                    response.argumentsJson, response.responseText,
                    getResponseId(), null );
            contributionManager.add( r );

            ToolResultPart tr = responses.getFirst().userTurn;

            r = contributionManager.forToolResult(
                    SALON_ID, tr.participantId,
                    tr.toolName, tr.toolCallId, tr.resultJson,
                    null, null );
            contributionManager.add( r );

            for ( int i = 1; i < responses.size(); i++ )
            {
                AIResponsePair pair = responses.get( i );
                response = pair.assistantTurn;
                if ( null != response.toolCallId && !response.toolCallId.isBlank() )
                {
                    r = contributionManager.forToolCall(
                            SALON_ID, targetPid,
                            response.toolName, response.toolCallId,
                            response.argumentsJson, response.responseText,
                            getResponseId(), null );
                }
                else
                {
                    r = contributionManager.forAiResponse( SALON_ID, response.modelParticipantId,
                     response );
                }
                contributionManager.add( r );

                tr = pair.userTurn;
                if ( null != tr )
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
                    CLAUDE_PID, null );
            contributionManager.add( r );

            AIRequest request = TestSalonFixtures.buildFullRequest();
            assertNotNull( request );
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );
            writeJsonToFile( json, "request-claude-tools.json" );
        }
    }

    @Test
    @Order( 6 )
    void parseResponse_serverToolUseSearchResponse()
            throws Exception
    {
        String fetch = Files.readString( Path.of( "src/test/resources/claude-websearch.json" ) );
        ClaudeClient client = clientReturning( 200, INIT_RESPONSE_JSON );
        HttpResponse<String> httpResponse = mockResponse( 200, fetch );

        try ( IFileStore fileReader = IFileStore.build(
                SALONS_ROOT.resolve( SALON_ID ), null ))
        {
            List<AIResponsePair> responses = client.parseResponse( httpResponse, CLAUDE_PID,
                    MODEL_ID, fileReader, "" );

            ContributionRecord r;
            for ( AIResponsePair pair : responses )
            {
                AIResponse response = pair.assistantTurn;
                if ( null != response.toolCallId && !response.toolCallId.isBlank() )
                {
                    r = contributionManager.forToolCall(
                            SALON_ID, targetPid,
                            response.toolName, response.toolCallId,
                            response.argumentsJson, response.responseText,
                            getResponseId(), null );
                }
                else
                {
                    r = contributionManager.forAiResponse( SALON_ID, response.modelParticipantId,
                            response );
                }
                contributionManager.add( r );

                ToolResultPart tr = pair.userTurn;
                if ( null != tr )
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
                    GEMINI_FLASH_PID, null );
            contributionManager.add( r );

            AIRequest request = TestSalonFixtures.buildFullRequest();
            assertNotNull( request );
            String json = client.buildRequestBody( request, config,
                    MODEL_ID, CLAUDE_PID,
                    FAKE_CREDENTIALS, fileReader );

            writeJsonToFile( json, "request-claude-search.json" );
        }
    }


    // -------------------------------------------------------------------------
    // Tests 7-9: cross-test-class dependency -- require ToolDefinitionManagerTest
    // to have already run and populated tool.db.
    // -------------------------------------------------------------------------

    @Test
    @Order( 7 )
    void buildRequestBody_AllEnabledTools_serializedInToolsArray()
            throws Exception
    {
        ToolDefinitionManager tdm = new ToolDefinitionManager( TEST_DATA_DIR );
        List<ToolDefinition> toolList = tdm.getTools( true );
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );
        GenerationConfig.Builder builder = GenerationConfig.builder()
                .instruction( DEFAULT_SYSTEM_INSTRUCTION )
                .maxOutputTokens( 2048 );
        for ( ToolDefinition tool : toolList )
        {
            builder.tool( tool );
        }
        GenerationConfig toolConfig = builder.build();
        CapturingClaudeClient claude = new CapturingClaudeClient();
        claude.send( request, toolConfig, MODEL_ID, FAKE_CREDENTIALS, fileStore );
        assertNotNull( claude.lastRequestBody );
        // TODO: Need more validation here.
    }

//    @Test
//    @Order( 8 )
    void buildClaudeTools_svnStatusDisabled_embedsInputSchemaAsJsonObject()
            throws Exception
    {
        // svn_status is disabled by registerSvnTools() and never re-enabled
        // by ToolDefinitionManagerTest -- exercising it here confirms that
        // is_enabled has no bearing on how getTool()/buildClaudeTools()
        // retrieve or serialize a tool; enabled/disabled filtering happens
        // upstream of GenerationConfig, not in ClaudeClient.
        ToolDefinitionManager manager = new ToolDefinitionManager( TEST_DATA_DIR );
        ToolDefinition svnStatus = manager.getToolById( 4 );
        assertNotNull( svnStatus, "svn_status must exist -- run ToolDefinitionManagerTest first" );

        CapturingClaudeClient claude = new CapturingClaudeClient();
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        GenerationConfig toolConfig = GenerationConfig.builder()
                .maxOutputTokens( 2048 )
                .tool( svnStatus )
                .build();

        claude.send( request, toolConfig, MODEL_ID, FAKE_CREDENTIALS, fileStore );

        assertNotNull( claude.lastRequestBody );

        JsonNode root = new ObjectMapper().readTree( claude.lastRequestBody );
        JsonNode toolNode = null;
        for ( JsonNode t : root.get( "tools" ) )
        {
            if ( "svn_status".equals( t.get( "name" ).asText() ) )
            {
                toolNode = t;
                break;
            }
        }
        assertNotNull( toolNode, "svn_status must appear in the tools array" );

        JsonNode inputSchema = toolNode.get( "input_schema" );
        assertTrue( inputSchema.isObject(),
                "input_schema must be embedded as a JSON object, not a string -- "
                        + "got: " + inputSchema.getNodeType() );
        assertEquals( "object", inputSchema.get( "type" ).asText() );
        assertTrue( inputSchema.at( "/properties/repo_path" ).has( "type" ) );
        assertFalse( inputSchema.get( "additionalProperties" ).asBoolean() );
    }

//    @Test
//    @Order( 9 )
    void buildClaudeTools_svnStatusEnabled_embedsInputSchemaAsJsonObject()
            throws Exception
    {
        ToolDefinitionManager manager = new ToolDefinitionManager( TEST_DATA_DIR );
        manager.setEnabled( "svn_status", true );
        ToolDefinition svnStatus = manager.getToolById( 4 );
        assertNotNull( svnStatus );

        CapturingClaudeClient claude = new CapturingClaudeClient();
        AIRequest request = TestSalonFixtures.buildFullRequest();
        hydrateWithStubFileId( request );

        GenerationConfig toolConfig = GenerationConfig.builder()
                .maxOutputTokens( 2048 )
                .tool( svnStatus )
                .build();

        claude.send( request, toolConfig, MODEL_ID, FAKE_CREDENTIALS, fileStore );

        assertNotNull( claude.lastRequestBody );

        JsonNode root = new ObjectMapper().readTree( claude.lastRequestBody );
        JsonNode toolNode = null;
        for ( JsonNode t : root.get( "tools" ) )
        {
            if ( "svn_status".equals( t.get( "name" ).asText() ) )
            {
                toolNode = t;
                break;
            }
        }
        assertNotNull( toolNode, "svn_status must appear in the tools array" );

        JsonNode inputSchema = toolNode.get( "input_schema" );
        assertTrue( inputSchema.isObject(),
                "input_schema must be embedded as a JSON object, not a string -- "
                        + "got: " + inputSchema.getNodeType() );
        assertEquals( "object", inputSchema.get( "type" ).asText() );
        assertTrue( inputSchema.at( "/properties/repo_path" ).has( "type" ) );
        assertFalse( inputSchema.get( "additionalProperties" ).asBoolean() );
        inputSchema = toolNode.get( "output_schema" );
        assertTrue( inputSchema.isObject(),
                "output_schema must be embedded as a JSON object, not a string -- "
                        + "got: " + inputSchema.getNodeType() );
        assertTrue( inputSchema.get( "additionalProperties" ).asBoolean() );
    }
}