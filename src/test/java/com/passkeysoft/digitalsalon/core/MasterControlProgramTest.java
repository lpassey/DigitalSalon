package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.api.MockAIClient;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.*;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.FileAccessTool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;

import static com.passkeysoft.digitalsalon.api.ClaudeClientTest.ANTHROPIC_FILES_ENDPOINT;
import static com.passkeysoft.digitalsalon.api.TestSalonFixtures.MODEL_CLAUDE;
import static com.passkeysoft.digitalsalon.core.Helpers.deleteDirectoryTree;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link MasterControlProgram}.
 *
 * <p>Tests run against real SQLite databases in fixed directories under
 * {@code src/test/resources/testdata/}. Database files and blob files are
 * deleted before the test suite runs so each run starts from a known clean
 * state. Artifacts are intentionally preserved after the tests complete for
 * manual inspection with DB Browser or equivalent tools.</p>
 *
 * <p>Program data directory (participant.db):
 * {@code src/test/resources/testdata/mcp-data/}</p>
 *
 * <p>Salon root directory:
 * {@code src/test/resources/testdata/salons/}</p>
 *
 * <p>Test Salon directory:
 * {@code src/test/resources/testdata/salons/mcp-test-salon/}</p>
 *
 * <p>A no-op {@link Broadcaster} stub is used throughout — broadcasting
 * is not under test here.</p>
 *
 * <h2>Database state by test</h2>
 * <ul>
 *   <li>Test 2 persists contribution 1: text only, no model.</li>
 *   <li>Test 3 persists contribution 2: text only, no model.</li>
 *   <li>Test 4 persists contribution 3: text with modelId.</li>
 *   <li>Test 5 queries acknowledge() and verifies count and modelId.</li>
 * </ul>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class MasterControlProgramTest
{
    // -------------------------------------------------------------------------
    // Salon and participant identity
    // -------------------------------------------------------------------------

    static final String SALON_ID    = "test-salon-shared";
    static int PARTICIPANT_ID = 10;
    static String CONNECTION_ID ="some random string";
    static public int MODEL_ID    = 11;

    // -------------------------------------------------------------------------
    // Directory constants
    // -------------------------------------------------------------------------

    static final Path TEST_DATA_DIR =
            Path.of( "src", "test", "resources", "testdata" );

    static final Path PROGRAM_DATA_DIR = TEST_DATA_DIR;

    static final Path SALONS_ROOT =
            TEST_DATA_DIR.resolve( "salons" );

    static final Path SALON_DIR =
            SALONS_ROOT.resolve( SALON_ID );

    static final String ENDPOINT     = "https://api.anthropic.com/v1/messages";
    static final String API_KEY      = "sk-test-key-001";


    // -------------------------------------------------------------------------
    // Shared MCP instance
    // -------------------------------------------------------------------------

    static MasterControlProgram mcp;

    private static List<Acknowledgement>  lastBroadcast;
    private static volatile CountDownLatch broadcastLatch;
    private static String       lastErrorMessage;
    private static List<Integer> broadcastRecordIds;
    private static ParticipantManager pm;

    static class MockTron implements UserFacade
    {
        @Override
        public void broadcast( List<Acknowledgement> acknowledgements )
        {
            lastBroadcast = acknowledgements;
            if ( null != broadcastLatch )
                broadcastLatch.countDown();
            if ( null != broadcastRecordIds )
                acknowledgements.forEach( a -> broadcastRecordIds.add( a.contributionRecordId ) );
        }

        @Override
        public void sendError( String connectionId, String message )
        {
            lastErrorMessage = message;
        }

        @Override
        public void setDone( String connectionId )
        {

        }

        @Override
        public void setRedirect( String connectionId, String salonId, int waiter )
        {
        }

        @Override
        public void setQueue( QueueDeQueue queue )
        {
        }
    }


    // -------------------------------------------------------------------------
    // Setup — delete db and blob files before each run; leave for inspection
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws Exception
    {
        Files.createDirectories( PROGRAM_DATA_DIR );
        Files.createDirectories( SALON_DIR );

        Files.deleteIfExists( PROGRAM_DATA_DIR.resolve( "participant.db" ) );
        Files.deleteIfExists( SALON_DIR.resolve( "contribution.db" ) );
//        Files.deleteIfExists( PROGRAM_DATA_DIR.resolve( "mcp/tool.db" ) );

        try ( Stream<Path> paths = Files.list( SALON_DIR ) )
        {
            paths.filter( p -> (p.toString().endsWith( ".blob" ) )
                    || p.toString().endsWith( "tool.json" ))
                    .forEach( p ->
                    {
                        try { Files.deleteIfExists( p ); }
                        catch ( IOException e ) { /* best effort */ }
                    } );
        }
        deleteDirectoryTree( SALON_DIR.resolve( "files" ));
//        try (Stream<Path> paths = Files.walk( SALON_DIR.resolve( "files" )))
//        {
//            paths.sorted( Comparator.reverseOrder() )            // children before their parents
//                    .forEach( path -> path.toFile().delete() );
//        }
        // Add model as participant
        ParticipantManager pm = new ParticipantManager( PROGRAM_DATA_DIR );

        // and model type and participantId.
        MODEL_ID = pm.addModel(  MODEL_CLAUDE, "MockAIClient", ENDPOINT, ANTHROPIC_FILES_ENDPOINT );
        pm.updateModelInstructions( MODEL_ID, Path.of("default.md" ));
        PARTICIPANT_ID = pm.registerHumanParticipant( "alice-ashford", "password",
                "Alice Ashford", "alice@example.com", null, "HUMAN" );
        pm.addParticipantModel( PARTICIPANT_ID, MODEL_CLAUDE, MODEL_CLAUDE, API_KEY, true );
        pm.addSalonParticipant( SALON_ID, PARTICIPANT_ID, null, null,
                ParticipantManager.SalonParticipantRecord.ROLE_PARTICIPANT );
    }


    // -------------------------------------------------------------------------
    // Test 1: construction
    // -------------------------------------------------------------------------

    @Test
    @Order( 1 )
    void constructor_succeeds_mcpIsNotNull()
            throws SQLException
    {
        mcp = new MasterControlProgram(
                PROGRAM_DATA_DIR,
                "salons", null, null );

        pm = new ParticipantManager( PROGRAM_DATA_DIR );

        assertNotNull( mcp,
                "MasterControlProgram must be non-null after construction" );
        new QueueDeQueue( 10, new MockTron(), mcp );    // The constructor inserts the new object into tron and mcp.
    }


    // -------------------------------------------------------------------------
    // Test 2: contribute() — text-only submission
    // -------------------------------------------------------------------------

    @Test
    @Order( 2 )
    void contribute_textOnlySubmission_returnsPositiveRecordId()
            throws SQLException, IOException
    {
        List<Integer> foo = List.of();
        Submission submission = new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Does the sorting algorithm exhibit morphogenetic properties?",
                null,   // no model invocation
                null,               // not branching
                null,   // no file
                foo,  // not using web search.
                null ); // no custom instruction

        int recordId = mcp.contribute( submission );

        assertTrue( recordId > 0,
                "contribute() must return a positive record_id on success" );
    }


    // -------------------------------------------------------------------------
    // Test 3: contribute() — second submission gets a higher record_id
    // -------------------------------------------------------------------------

    @Test
    @Order( 3 )
    void contribute_secondSubmission_returnsHigherRecordId()
            throws SQLException, IOException
    {
        Submission submission = new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "A follow-up observation about the methodology.",
                null,
                null,    // not branching
                null, List.of(),
                null );

        int recordId = mcp.contribute( submission );

        assertTrue( recordId > 1,
                "Second contribution must receive a higher record_id than the first" );
    }


    // -------------------------------------------------------------------------
    // Test 4: contribute() with modelId — persists modelId on the record
    // -------------------------------------------------------------------------

    @Test
    @Order( 4 )
    void contribute_submissionWithModelId_persistsModelId()
            throws SQLException, IOException
    {
        Submission submission = new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, please assess the falsifiability of the main claim.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of(),
                null );

        int recordId = mcp.contribute( submission );

        assertTrue( recordId > 0,
                "contribute() with modelId must return a positive record_id" );
    }


    // -------------------------------------------------------------------------
    // Test 5: acknowledge() — verifies record count and modelId persistence
    // -------------------------------------------------------------------------

    @Test
    @Order( 5 )
    void acknowledge_afterThreeContributions_returnsCorrectCountAndModelId()
            throws Exception
    {
        // Construct a ContributionManager over the same salon root to query
        // independently of the MCP — same pattern as ContributionManagerTest.
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );

        List<Acknowledgement> acknowledgements =
                cm.acknowledge( SALON_ID, -1, 10 );

        // Three contributions were persisted by tests 2, 3, and 4.
        assertEquals( 3, acknowledgements.size(),
                "acknowledge() must return exactly 3 contributions" );

        // The most recent acknowledgement (last in chronological order)
        // is the one from test 4, which carried MODEL_ID.
        Acknowledgement mostRecent =
                acknowledgements.getLast();
        assertEquals( MODEL_ID, mostRecent.modelParticipantId,
                "modelId must be persisted and returned in the Acknowledgement" );

        // The first two contributions had no modelId.
        assertEquals(0, acknowledgements.get( 0 ).modelParticipantId,
                "First contribution must have 0 modelId" );
        assertEquals( 0, acknowledgements.get( 1 ).modelParticipantId,
                "Second contribution must have 0 modelId" );
    }

    // -------------------------------------------------------------------------
    // Test 6: processSubmission — no modelId broadcasts one Acknowledgement
    // -------------------------------------------------------------------------

    @Test
    @Order( 6 )
    void processSubmission_noModelId_broadcastsCalled()
            throws SQLException, IOException
    {
        lastBroadcast = null;

        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "A contribution with no model request.",
                null,
                null,    // not branching
                null,
                List.of(),
                null ) );

        assertNotNull( lastBroadcast,
                "broadcast() must be called when modelId is null" );
        assertEquals( 1, lastBroadcast.size(),
                "broadcast() must receive exactly one Acknowledgement" );
        assertEquals( PARTICIPANT_ID, lastBroadcast.getFirst().participantId,
                "Acknowledgement must carry the correct participantId" );
        assertEquals(0,  lastBroadcast.getFirst().modelParticipantId,
                "Acknowledgement modelId must be 0" );
    }


    // -------------------------------------------------------------------------
    // Test 7: processSubmission — with modelId does not broadcast
    // -------------------------------------------------------------------------

    @Test
    @Order( 7 )
    void processSubmission_withModelId_broadcastNotCalled()
            throws SQLException, IOException
    {
        lastBroadcast = null;

        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, what do you make of this?",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of(),
                null ) );

        assertNotNull( lastBroadcast,
                "broadcast() must be called after a successful LLM response" );
        assertEquals( 1, lastBroadcast.size(),
                "broadcast() must receive exactly one Acknowledgement for the AI response" );
        Acknowledgement ack = lastBroadcast.getFirst();
        assertEquals( MODEL_ID, ack.modelParticipantId,
                "Acknowledgement must carry the model's ID as participantId" );
        int recordId = ack.contributionRecordId;
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> contribution = cm.findAll( SALON_ID );
        assertEquals( contribution.getLast().contributionId, recordId );
        assertNotNull( contribution.getLast().responseId);
    }

    // -------------------------------------------------------------------------
// Test 8: prompt() — null invocation persists a scar and broadcasts
// -------------------------------------------------------------------------

    @Test
    @Order( 8 )
    void prompt_nullInvocation_persistsScarAndBroadcasts()
            throws SQLException, IOException
    {
        lastBroadcast = null;

        // Use a participantId that has no model association.
        mcp.processSubmission( new Submission(
                SALON_ID,
                9,
                CONNECTION_ID,
                "This participant has no model association.",
                "unknown",
                null,    // not branching
                null,
                List.of(),
                null ) );

        assertNotNull( lastBroadcast,
                "broadcast() must be called when invocation is null" );

        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> recent = cm.findAll( SALON_ID );
        assertNotNull( recent.getLast().failureReason,
                "Most recent contribution must be a scar when invocation is null" );
    }


// -------------------------------------------------------------------------
// Test 9: prompt() — failure response persists a scar and broadcasts
// -------------------------------------------------------------------------

    @Test
    @Order( 9 )
    void prompt_failureResponse_persistsScarAndBroadcasts()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.returnFailure = true;

        try
        {
            mcp.processSubmission( new Submission(
                    SALON_ID,
                    PARTICIPANT_ID,
                    CONNECTION_ID,
                    "Claude, assess this claim.",
                    MODEL_CLAUDE,
                    null,    // not branching
                    null,
                    List.of(),
                    null ) );

            assertNotNull( lastBroadcast,
                    "broadcast() must be called after a failure response" );

            ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
            List<ContributionRecord> recent = cm.findAll( SALON_ID );
            assertNotNull( recent.getLast().failureReason,
                    "Most recent contribution must have a reason on failure response" );
        }
        finally
        {
            MockAIClient.returnFailure = false;
        }
    }

    // -------------------------------------------------------------------------
    // Test 10: prompt() — custom instruction appears in GenerationConfig
    // -------------------------------------------------------------------------

    @Test
    @Order( 10 )
    void prompt_customInstruction_appearsInGenerationConfig()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;
        ParticipantManager pm = new ParticipantManager( PROGRAM_DATA_DIR );
        pm.addParticipantModel( PARTICIPANT_ID, MODEL_CLAUDE, "backup", "phony key", true );
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, evaluate this claim.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of(),  // No tools
                "Focus exclusively on falsifiability." ) );

        assertNotNull( MockAIClient.lastConfig,
                "send() must have been called" );
        assertNotNull( MockAIClient.lastConfig.systemInstructions,
                "systemInstructions must not be null" );
        assertTrue( MockAIClient.lastConfig.systemInstructions
                        .contains( "Focus exclusively on falsifiability." ),
                "Custom instruction must appear in GenerationConfig.systemInstructions" );
    }

    // -------------------------------------------------------------------------
    // Test 11: enabled tools in tool.db propagate to GenerationConfig.tools
    // -------------------------------------------------------------------------

    @Test
    @Order( 11 )
    void prompt_enabledTools_propagateToGenerationConfig()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;

        // Register a tool directly against tool.db — the MCP's ToolDefinitionManager
        // reads the same database and will include it in getEnabledTools().
        ToolDefinitionManager tdm = new ToolDefinitionManager( PROGRAM_DATA_DIR );
        ToolDefinition td;
        try (Connection connection = new ToolDefinitionManager
                .ToolRecord( PROGRAM_DATA_DIR ).openConnection())
        {
            ToolDefinitionManager.ToolClassRecord fileAccessClass = tdm.addToolClass(
                    connection,
                    "com.passkeysoft.digitalsalon.tool.MockTool",
                    "Mock Tool",
                    "For testing only",
                    "${salonId}" );

            td = new ToolDefinition(
                    fileAccessClass,  -1,
                    "mock", "mock",
                    "Yet another mock",
                    FileAccessTool.readInputSchema, null, 0, false );

            tdm.addToolDefinition( connection, td );
        }
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of( 1 ),
                null ) );

        assertNotNull( MockAIClient.lastConfig,
                "send() must have been called" );
        assertNotNull( MockAIClient.lastConfig.tools,
                "tools must not be null when enabled tools exist" );
        assertTrue( MockAIClient.lastConfig.tools.stream()
                        .anyMatch( t -> t.toolName.startsWith( "save_file" )),
                "read_file tool must appear in GenerationConfig.tools" );
    }

    // -------------------------------------------------------------------------
    // Test 11: enabled tools in tool.db propagate to GenerationConfig.tools
    // -------------------------------------------------------------------------

    @Test
    @Order( 12 )
    void prompt_enabledTools_ExcuteTools()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix-a.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of(2 ),
                null ) );
        String request = MockAIClient.lastRequest;
        assertNotNull( MockAIClient.lastConfig,
                "send() must have been called" );
        assertNotNull( MockAIClient.lastConfig.tools,
                "tools must not be null when enabled tools exist" );
        assertTrue( MockAIClient.lastConfig.tools.stream()
                        .anyMatch( t -> "read_file".equals( t.toolName ) ),
                "mock tool must appear in GenerationConfig.tools" );
    }

    // -------------------------------------------------------------------------
    // Test 12: submit() — queued submission is processed on MCP thread
    // -------------------------------------------------------------------------

    @Test
    @Order( 13 )
    void submit_queuedSubmission_isProcessedOnMcpThread()
            throws InterruptedException
    {
        broadcastLatch = new CountDownLatch( 1 );
        lastBroadcast  = null;

        QueueDeQueue qdq = new QueueDeQueue( 10, new MockTron(), mcp );

        Thread mcpThread = new Thread( mcp, "test-mcp-12" );
        mcpThread.setDaemon( true );
        mcpThread.start();

        int depth = qdq.submit( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "A submission dispatched via the queue.",
                null,
                null,    // not branching
                null,
                List.of(),
                null ) );

        assertTrue( depth > 0,
                "submit() must return a positive queue depth on success" );
        assertTrue( broadcastLatch.await( 5, TimeUnit.SECONDS ),
                "broadcast() must be called within 5 seconds of submit()" );
        assertNotNull( lastBroadcast,
                "lastBroadcast must be set after MCP processes the submission" );
        assertEquals( 1, lastBroadcast.size(),
                "broadcast() must receive exactly one Acknowledgement" );
        assertEquals( PARTICIPANT_ID, lastBroadcast.getFirst().participantId,
                "Acknowledgement must carry the correct participantId" );

        mcpThread.interrupt();
        mcpThread.join( 2000 );
        assertFalse( mcpThread.isAlive(),
                "MCP thread must exit within 2 seconds of interrupt" );
    }

    // -------------------------------------------------------------------------
    // Test 13: submit() — queue full returns -1 and calls sendError
    // -------------------------------------------------------------------------

    @Test
    @Order( 14 )
    void submit_queueFull_returnsMinus1AndCallsSendError()
    {
        lastErrorMessage = null;

        QueueDeQueue qdq = new QueueDeQueue( 1, new MockTron(), mcp );

        int firstDepth = qdq.submit( new Submission(
                SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "First — fills the queue.",
                null, null,    // not branching
                null, List.of(), null ) );

        assertEquals( 1, firstDepth,
                "First submit must return queue depth of 1" );

        int secondDepth = qdq.submit( new Submission(
                SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Second — queue already full.",
                null, null,    // not branching
                null, List.of(), null ) );

        assertEquals( -1, secondDepth,
                "submit() must return -1 when the queue is full" );
        assertNotNull( lastErrorMessage,
                "sendError() must be called when the queue is full" );
    }


    // -------------------------------------------------------------------------
    // Test 14: submit() — return value tracks queue depth
    // -------------------------------------------------------------------------

    @Test
    @Order( 15 )
    void submit_returnsQueueDepthOnSuccess()
    {
        QueueDeQueue qdq = new QueueDeQueue( 3, new MockTron(), mcp );

        Submission submission = new Submission(
                SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Depth test.",
                null, null,    // not branching
                null, List.of(), null );

        assertEquals( 1, qdq.submit( submission ),
                "First submit must return depth 1" );
        assertEquals( 2, qdq.submit( submission ),
                "Second submit must return depth 2" );
        assertEquals( 3, qdq.submit( submission ),
                "Third submit must return depth 3" );
    }


    // -------------------------------------------------------------------------
    // Test 15: MCP thread exits cleanly on interrupt
    // -------------------------------------------------------------------------

    @Test
    @Order( 16 )
    void mcpThread_interrupted_exitsCleanly()
            throws InterruptedException
    {
        new QueueDeQueue( 10, new MockTron(), mcp );    // The constructor inserts the new object into tron and mcp.

        Thread mcpThread = new Thread( mcp, "test-mcp-15" );
        mcpThread.setDaemon( true );
        mcpThread.start();

        // Allow the thread to reach queue.take() before interrupting.
        Thread.sleep( 100 );

        mcpThread.interrupt();
        mcpThread.join( 2000 );

        assertFalse( mcpThread.isAlive(),
                "MCP thread must exit within 2 seconds of interrupt" );
    }


    // -------------------------------------------------------------------------
    // Test 16: submit() — multiple submissions processed in FIFO order
    // -------------------------------------------------------------------------

    @Test
    @Order( 17 )
    void submit_multipleSubmissions_processedInFifoOrder()
            throws InterruptedException
    {
        broadcastLatch     = new CountDownLatch( 3 );
        broadcastRecordIds = new ArrayList<>();
        lastBroadcast      = null;

        QueueDeQueue qdq = new QueueDeQueue( 10, new MockTron(), mcp );

        Thread mcpThread = new Thread( mcp, "test-mcp-16" );
        mcpThread.setDaemon( true );
        mcpThread.start();

        qdq.submit( new Submission( SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "First.",  null, null,    // not branching
                null, List.of(), null ) );
        qdq.submit( new Submission( SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Second.", null, null,    // not branching
                null, List.of(), null ) );
        qdq.submit( new Submission( SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Third.",  null, null,    // not branching
                null, List.of(), null ) );

        assertTrue( broadcastLatch.await( 60, TimeUnit.SECONDS ),
                "All three broadcasts must complete within 10 seconds" );

        assertEquals( 3, broadcastRecordIds.size(),
                "broadcast() must be called exactly three times" );
        assertTrue( broadcastRecordIds.get( 0 ) < broadcastRecordIds.get( 1 ),
                "Second record ID must be greater than first" );
        assertTrue( broadcastRecordIds.get( 1 ) < broadcastRecordIds.get( 2 ),
                "Third record ID must be greater than second" );

        mcpThread.interrupt();
        mcpThread.join( 2000 );
        assertFalse( mcpThread.isAlive(),
                "MCP thread must exit within 2 seconds of interrupt" );
    }


    // =========================================================================
    // Test 20: prompt() — verifies the LLM's tool call actually executes
    // the reflectively-loaded tool class, not just that it was offered
    // =========================================================================

    /**
     * Isolates and verifies MasterControlProgram.prompt()'s tool-call branch
     * (the {@code if (null != r.toolCallId...)} block, roughly lines 536-580).
     * Unlike {@code prompt_enabledTools_ExcuteTools} (test 12), which only
     * re-checks that a tool name appears in GenerationConfig.tools, this test
     * asserts on the actual output MockTool.execute() produced, proving
     * runTool() genuinely reflectively instantiated and invoked the tool
     * class rather than the call silently failing inside the
     * catch (ClassNotFoundException | ...) block around it.
     *
     * <p>Given a high, out-of-sequence @Order value deliberately, so it can
     * be run alone in the debugger without needing tests 1-17's accumulated
     * state — it registers everything it needs itself.</p>
     */
    @Test
    @Order( 20 )
    void prompt_toolCallFromLlm_reflectivelyExecutesRealToolClass()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;

        ToolDefinitionManager tdm = new ToolDefinitionManager( PROGRAM_DATA_DIR );
        try (Connection connection = new ToolDefinitionManager
                .ToolRecord( PROGRAM_DATA_DIR ).openConnection())
        {
            ToolDefinitionManager.ToolClassRecord walkClass = tdm.addToolClass( connection,
                    "com.passkeysoft.digitalsalon.tool.MockTool",
                    "Walk-the-code Tool",
                    "For stepping through MasterControlProgram.prompt()'s tool-call branch.",
                    "${salonId}" );
            tdm.addToolDefinition( connection, new ToolDefinition(
                    walkClass, -1,
                    "walk_tool", "walk_tool",
                    "A tool used only to walk MasterControlProgram's tool-execution code.",
                    FileAccessTool.readInputSchema, null, 0, false ) );
        }

        // MockAIClient's synthetic tool-call trigger is hardcoded to the
        // substring "read appendix-a" in the request text — see
        // MockAIClient.send(). Anything else in the utterance is free text.
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix-a.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of( 8 ),   // the only tool offered — MockAIClient
                // returns a call for config.tools.getLast()
                null ) );

        assertNotNull( MockAIClient.lastConfig, "send() must have been called" );
        assertEquals( 1, MockAIClient.lastConfig.tools.size(),
                "Only the tool named in Submission.toolNames should be offered" );
        assertEquals( "walk_tool", MockAIClient.lastConfig.tools.getLast().toolName );

        // MockAIClient always uses the fixed toolCallId "A_tool_call_id" for
        // its synthetic tool call — findByToolCallId pulls exactly the pair
        // this submission should have produced.
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> pair = cm.findByToolCallId( SALON_ID, "walk_toolA_tool_call_id" );

        assertTrue( 2 <= pair.size(),
                "Both the tool-call and tool-result contributions must be persisted" );

        ContributionRecord toolCall = pair.get( pair.size() - 2 );
        assertTrue (toolCall.isToolCall());

         ContributionRecord toolResult = pair.get( pair.size() - 1 );
         assertTrue( toolResult.isToolResult() );

        assertNotNull( toolCall, "A tool-call contribution must be persisted" );
        assertNotNull( toolResult, "A tool-result contribution must be persisted" );
        assertEquals( "walk_tool_8", toolCall.toolCallName );
        assertEquals( "walk_tool_8", toolResult.toolCallName );

        // MockTool.execute() ignores toolName/arguments entirely and returns
        // exactly "Tool mocked for " + sandbox, where sandbox here is
        // "${salonId}" resolved by MasterControlProgram.resolveVariables()
        // to the real salon ID. Asserting on this exact, resolved string is
        // the proof that runTool() actually ran MockTool.execute() — a
        // silently swallowed exception in the catch block around runTool()
        // would leave toolResult null or empty instead.
        assertTrue( toolResult.toolParameters.contains( "Tool mocked for " ));
        assertTrue( toolResult.toolParameters.contains( SALON_ID ),
                "Tool result must contain MockTool's real output, proving execute() actually ran: "
                        + toolResult.toolParameters );
    }

    // =========================================================================
    // Test 21: is_jit success — the original result is superseded/redacted,
    // but only after the current turn already consumed the real content.
    // =========================================================================

    /**
     * Companion to Test 50, isolating the new is_jit supersession block
     * (MasterControlProgram.java, between the buildRequest() and llm.send()
     * calls inside the tool-execution branch). MockTool always succeeds, so
     * this exercises the "successful JIT result gets redacted" path.
     */
    @Test
    @Order( 21 )
    void prompt_jitToolSucceeds_supersedesResultWithRedactedPlaceholder()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;

        ToolDefinitionManager tdm = new ToolDefinitionManager( PROGRAM_DATA_DIR );
        try (Connection connection = new ToolDefinitionManager
                .ToolRecord( PROGRAM_DATA_DIR ).openConnection())
        {
            ToolDefinitionManager.ToolClassRecord walkClass = tdm.addToolClass( connection,
                    "com.passkeysoft.digitalsalon.tool.MockTool",
                    "Walk-the-code Tool",
                    "For stepping through MasterControlProgram.prompt()'s tool-call branch.",
                    "" );
            tdm.addToolDefinition( connection, new ToolDefinition(
                    walkClass, -1,
                    "jit_success_tool", "jit_success_tool",
                    "A JIT tool that always succeeds, for supersession testing.",
                    FileAccessTool.readInputSchema, null, 0, true ) );
        }
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix-a.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of( 9 ),
                null ) );

        // See Test 50's comment: MockAIClient always uses the fixed toolCallId
        // "A_tool_call_id", and this shared salon accumulates rows across
        // every test that triggers a tool call — take the last pair.
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> pair = cm.findByToolCallId( SALON_ID, "jit_success_toolA_tool_call_id" );
        ContributionRecord toolResult = pair.get( pair.size() - 2 );

        assertTrue( toolResult.toolParameters.isBlank());
        assertTrue( toolResult.hasGrounding(),
                "the original result row must still hold MockTool's real output — "
                        + "supersession must never rewrite history, only add to it" );
        assertTrue( toolResult.supersededById > 0,
                "a successful JIT tool result must be superseded once the turn "
                        + "that needed its real content has completed" );

        ContributionRecord redacted = cm.findAll( SALON_ID ).stream()
                .filter( c -> c.getRecordId() == toolResult.supersededById )
                .findFirst()
                .orElseThrow( () -> new AssertionError(
                        "the superseding placeholder record was not found" ) );

        assertEquals( 0, redacted.supersededById,
                "a replacement record hides itself as a standalone entry by "
                        + "carrying supersededById == 0 — see ContributionRecord.supersede()" );
        assertTrue( redacted.toolParameters.contains( "this tool result was redacted" ),
                "the placeholder must use the redaction text, got: " + redacted.toolParameters );
        assertFalse( redacted.toolParameters.contains( "Tool mocked for" ),
                "the placeholder must not carry the original content" );
    }


    // =========================================================================
    // Test 22: is_jit + error result — never superseded, even though the
    // tool is JIT. The user's explicit decision: tolerate long error text.
    // =========================================================================

    /**
     * Registers the real {@code read_file} tool (already declared
     * {@code isJit = true} in FileAccessTool.getTools()) against a sandbox
     * directory that genuinely does not contain "appendix-a.pdf" — see the
     * directory listing under salons/test-salon-shared/ confirmed before
     * writing this test. MockAIClient's hardcoded call arguments
     * ({@code {"filename":"appendix-a.pdf"}}) therefore drive a real,
     * non-simulated FileAccessTool error result, not a mocked one.
     */
    @Test
    @Order( 22 )
    void prompt_jitToolErrors_doesNotSupersedeResult()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;

        ToolDefinitionManager tdm = new ToolDefinitionManager( PROGRAM_DATA_DIR );
        try (Connection connection = new ToolDefinitionManager
                .ToolRecord( PROGRAM_DATA_DIR ).openConnection())
        {
            ToolDefinitionManager.ToolClassRecord fileAccessClass = tdm.addToolClass( connection,
                    "tools.FileAccessTool",
                    "File Access",
                    "Reads, writes, and inspects files inside a repository.",
                    "" );
            tdm.addToolDefinition( connection, new ToolDefinition(
                    fileAccessClass, -1,
                    "read_file", "read_file",
                    "Read the text content of a file.",
                    FileAccessTool.readInputSchema, null, 0, true ) );
        }
        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix-a.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of( 2 ),
                null ) );

        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> pair = cm.findByToolCallId( SALON_ID, "read_fileA_tool_call_id" );
        ContributionRecord toolResult = pair.get( pair.size() - 1 );

        assertTrue( toolResult.toolParameters.contains( "No such file, or failed to read" ),
                "expected a genuine FileAccessTool error result, got: "
                        + toolResult.toolParameters );
        assertEquals( -1, toolResult.supersededById,
                "an error result must never be superseded/redacted, even for a "
                        + "JIT tool — the user chose to tolerate long error text in full" );
    }


    // =========================================================================
    // Test 23: buildRequest() on a later turn compiles the redacted
    // placeholder, not the original content — proving the supersession
    // actually reaches ContributionManager.buildRequest()'s output, not
    // just the contributions table.
    // =========================================================================

    /**
     * Deliberately depends on Test 51 (and, incidentally, Test 50 — also a
     * JIT success case) having already run in this shared salon: it calls
     * buildRequest() directly and inspects the compiled AIRequest, rather
     * than re-triggering a submission.
     */
    @Test
    @Order( 23 )
    void buildRequest_afterJitSupersession_compilesRedactedContentNotOriginal()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );

        AIRequest request = cm.buildRequest(
                SALON_ID, 0 );

        List<ToolResultPart> toolResults = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof ToolResultPart )
                .map( p -> (ToolResultPart) p )
                .toList();

        assertTrue( toolResults.stream()
                        .anyMatch( tr -> null != tr.resultJson
                                  && tr.resultJson.contains( "this tool result was redacted" ) ),
                "a subsequent buildRequest() must compile the redacted placeholder "
                        + "for every superseded JIT tool result" );

        assertTrue( toolResults.stream()
                .filter( tr -> tr.toolName.equals( "jit_success_tool" ) )
                .noneMatch( tr -> null != tr.resultJson
                                   && tr.resultJson.contains( "Tool mocked for" ) ),
                "jit_success_tool ToolResultPart must resolve, via the "
                        + "supersession chain, to its redacted replacement" );

        assertTrue( toolResults.stream().anyMatch( tr -> null != tr.resultJson
                        && tr.resultJson.contains( "No such file, or failed to read" ) ),
                "Test 52's error result must still be compiled verbatim, unredacted" );
    }

    // =========================================================================
    // Test 24: is_jit with _meta.transient — the redaction points to the tool's
    // own file, and the JIT handler does not save a second copy.
    // =========================================================================

    /**
     * MockTool's jit_transient_tool saves its content under files/ and names
     * that file in _meta.transient, as extract() will. The handler must
     * supersede the result with a placeholder naming that file, and must not
     * write its own {participantId}_{timestamp}.tool.txt copy.
     */
    @Test
    @Order( 24 )
    void prompt_jitToolWithTransient_pointsToToolFileAndSavesNoCopy()
            throws SQLException, IOException
    {
        lastBroadcast = null;
        MockAIClient.lastConfig = null;
        Path filesDir = SALON_DIR.resolve( "files" );

        ToolDefinitionManager tdm = new ToolDefinitionManager( PROGRAM_DATA_DIR );
        try (Connection connection = new ToolDefinitionManager
                .ToolRecord( PROGRAM_DATA_DIR ).openConnection())
        {
            ToolDefinitionManager.ToolClassRecord mockClass = tdm.addToolClass( connection,
                    "com.passkeysoft.digitalsalon.tool.MockTool",
                    "Walk-the-code Tool",
                    "For stepping through MasterControlProgram.prompt()'s tool-call branch.",
                    "" );
            tdm.addToolDefinition( connection, new ToolDefinition(
                    mockClass, -1,
                    "jit_transient_tool", "jit_transient_tool",
                    "A JIT tool that saves its own content and names it in _meta.transient.",
                    FileAccessTool.readInputSchema, null, 0, true ) );
        }

        long jitCopiesBefore;
        try (Stream<Path> paths = Files.walk( filesDir ))
        {
            jitCopiesBefore = paths.filter( p -> p.toString().endsWith( ".tool.txt" ) ).count();
        }

        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix-a.pdf.",
                MODEL_CLAUDE,
                null,    // not branching
                null,
                List.of( 10 ),   // the jit_transient_tool definition's record id — adjust as in tests 20-22
                null ) );

        // The handler did not save a second copy.
        long jitCopiesAfter;
        try (Stream<Path> paths = Files.walk( filesDir ))
        {
            jitCopiesAfter = paths.filter( p -> p.toString().endsWith( ".tool.txt" ) ).count();
        }
        assertEquals( jitCopiesBefore, jitCopiesAfter,
                "with _meta.transient set, the JIT handler must not write its own .tool.txt copy" );

        // The original result is superseded by a placeholder that names the tool's file.
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> pair = cm.findByToolCallId( SALON_ID, "jit_transient_toolA_tool_call_id" );
        ContributionRecord toolResult = pair.get( pair.size() - 2 );
        assertTrue( toolResult.supersededById > 0,
                "a successful JIT tool result must be superseded" );

        ContributionRecord redacted = cm.findAll( SALON_ID ).stream()
                .filter( c -> c.getRecordId() == toolResult.supersededById )
                .findFirst()
                .orElseThrow( () -> new AssertionError(
                        "the superseding placeholder record was not found" ) );
        assertTrue( redacted.toolParameters.contains( "this tool result was redacted" ),
                "the placeholder must use the redaction text, got: " + redacted.toolParameters );
        assertTrue( redacted.toolParameters.contains( "yaddatest.pdf" ),
                "the placeholder must name the tool's transient file exactly, got: " + redacted.toolParameters );
        Matcher match = Pattern.compile( "`([^`]*)`" ).matcher( redacted.toolParameters );
        String quoted = match.find() ? match.group( 1 ) : null;
        assertNotNull( quoted );
        // The tool's own file exists and holds the content.
        Path savedFile = filesDir.resolve( quoted );
        assertTrue( Files.exists( savedFile ), "the tool must have saved " + savedFile );

        assertFalse( redacted.toolParameters.contains( "Mock page content." ),
                "the placeholder must not carry the original content" );
    }

    // =========================================================================
    // Retry tests. A retry is a Submission whose utterance is null; see
    // SalonController.handlePostRetryContribution.
    // =========================================================================

    // -------------------------------------------------------------------------
    // Test 30: retry after RATE_LIMITED adds no human contribution, and the
    // new response supersedes the rate-limited one.
    // -------------------------------------------------------------------------

    @Test
    @Order( 30 )
    void retry_afterRateLimited_supersedesRateLimitedResponse()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        MockAIClient.returnFailure = true;
        MockAIClient.failureReason = "RATE_LIMITED";
        try
        {
            mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                    "Claude, please summarize the argument so far.", MODEL_CLAUDE,
                    null, null, List.of(), null ) );
        }
        finally
        {
            MockAIClient.returnFailure = false;
            MockAIClient.failureReason = "HTTP_ERROR_500";
        }

        List<ContributionRecord> before = cm.findAll( SALON_ID );
        ContributionRecord rateLimited = before.getLast();
        assertEquals( "RATE_LIMITED", rateLimited.failureReason,
                "setup: the last contribution must be the rate-limited response" );

        MockAIClient.lastRequest = null;
        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                null, MODEL_CLAUDE, null, null, List.of(), null ) );

        List<ContributionRecord> after = cm.findAll( SALON_ID );
        assertEquals( before.size() + 1, after.size(),
                "a retry must add only the model's response, never a human contribution" );

        ContributionRecord retried = after.getLast();
        assertNull( retried.failureReason, "the retried response must be a valid response" );
        assertEquals( MODEL_ID, retried.participantId );
        assertEquals( 0, retried.supersededById,
                "a replacement record is hidden as a standalone entry (supersededById == 0)" );

        ContributionRecord original = after.stream()
                .filter( c -> c.getRecordId() == rateLimited.getRecordId() )
                .findFirst()
                .orElseThrow();
        assertEquals( retried.getRecordId(), original.supersededById,
                "the rate-limited response must be superseded by the retried response" );

        assertNotNull( MockAIClient.lastRequest, "send() must have been called" );
        assertFalse( MockAIClient.lastRequest.contains( "RATE_LIMITED" ),
                "the rate-limited exchange must be removed from the retry request" );
    }

    // -------------------------------------------------------------------------
    // Test 31: a retry that is rate limited again supersedes the first
    // rate-limited response; a further retry succeeds and supersedes that.
    // -------------------------------------------------------------------------
    @Test
    @Order( 31 )
    void retry_rateLimitedAgain_thenSecondRetrySucceeds()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        ContributionRecord firstRateLimited;
        ContributionRecord secondRateLimited;
        MockAIClient.returnFailure = true;
        MockAIClient.failureReason = "RATE_LIMITED";
        try
        {
            mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                    "Claude, which claim is weakest?", MODEL_CLAUDE,
                    null, null, List.of(), null ) );
            firstRateLimited = cm.findAll( SALON_ID ).getLast();
            assertEquals( "RATE_LIMITED", firstRateLimited.failureReason,
                    "setup: the last contribution must be the rate-limited response" );

            // First retry: rate limited again.
            mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                    null, MODEL_CLAUDE, null, null, List.of(), null ) );
            secondRateLimited = cm.findAll( SALON_ID ).getLast();
            assertEquals( "RATE_LIMITED", secondRateLimited.failureReason );
            assertEquals( secondRateLimited.getRecordId(),
                    cm.findByContributionId( SALON_ID, firstRateLimited.getRecordId() ).supersededById,
                    "the second rate-limited response must supersede the first" );
        }
        finally
        {
            MockAIClient.returnFailure = false;
            MockAIClient.failureReason = "HTTP_ERROR_500";
        }

        // Second retry: succeeds.
        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                null, MODEL_CLAUDE, null, null, List.of(), null ) );

        ContributionRecord response = cm.findAll( SALON_ID ).getLast();
        assertNull( response.failureReason, "the second retry must produce a valid response" );
        assertEquals( 0, response.supersededById );
        assertEquals( response.getRecordId(),
                cm.findByContributionId( SALON_ID, secondRateLimited.getRecordId() ).supersededById,
                "the valid response must supersede the second rate-limited response" );
    }

    // -------------------------------------------------------------------------
    // Test 32: a retry when the last contribution is not rate limited does
    // nothing, and the model is not called.
    // -------------------------------------------------------------------------

    @Test
    @Order( 32 )
    void retry_lastResponseNotRateLimited_doesNothing()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                "Claude, is the sample size adequate?", MODEL_CLAUDE,
                null, null, List.of(), null ) );
        int countBefore = cm.findAll( SALON_ID ).size();

        MockAIClient.lastConfig = null;
        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                null, MODEL_CLAUDE, null, null, List.of(), null ) );

        assertEquals( countBefore, cm.findAll( SALON_ID ).size(),
                "a retry with nothing to retry must not save anything" );
        assertNull( MockAIClient.lastConfig,
                "send() must not be called when the last response is not rate limited" );
    }

    // -------------------------------------------------------------------------
    // Test 33: a blank utterance targeting a model posts the placeholder,
    // then the model's response (asking model B to respond to model A).
    // -------------------------------------------------------------------------

    @Test
    @Order( 33 )
    void blankUtteranceWithModel_postsPlaceholderAndResponse()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        int countBefore = cm.findAll( SALON_ID ).size();

        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                "", MODEL_CLAUDE, null, null, List.of(), null ) );

        List<ContributionRecord> after = cm.findAll( SALON_ID );
        assertEquals( countBefore + 2, after.size(),
                "a blank utterance with a model must save the placeholder and the response" );

        ContributionRecord placeholder = after.get( after.size() - 2 );
        assertEquals( PARTICIPANT_ID, placeholder.participantId );
        assertTrue( placeholder.getUtterance().startsWith( "[Alice Ashford asks " ),
                "unexpected placeholder: " + placeholder.getUtterance() );

        assertNull( after.getLast().failureReason );
        assertEquals( MODEL_ID, after.getLast().participantId );
    }

    // -------------------------------------------------------------------------
    // Test 34: a null utterance with no model does nothing.
    // -------------------------------------------------------------------------

    @Test
    @Order( 34 )
    void nullUtteranceWithoutModel_doesNothing()
            throws SQLException, IOException
    {
        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        int countBefore = cm.findAll( SALON_ID ).size();

        MockAIClient.lastConfig = null;
        mcp.processSubmission( new Submission( SALON_ID, PARTICIPANT_ID, CONNECTION_ID,
                null, null, null, null, List.of(), null ) );

        assertEquals( countBefore, cm.findAll( SALON_ID ).size() );
        assertNull( MockAIClient.lastConfig );
    }
}
