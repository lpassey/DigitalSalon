package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.api.ClaudeClient;
import com.passkeysoft.digitalsalon.api.MockAIClient;
import com.passkeysoft.digitalsalon.api.MockHttpClient;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.*;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.passkeysoft.digitalsalon.tool.FileAccessTool;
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

    static class MockTron implements TronFacade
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
        public void sendError( String salonId, int participantId, String connectionId, String message )
        {
            lastErrorMessage = message;
        }

        @Override
        public void setDone( String connectionId )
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
            paths.filter( p -> p.toString().endsWith( ".blob" ) )
                    .forEach( p ->
                    {
                        try { Files.deleteIfExists( p ); }
                        catch ( IOException e ) { /* best effort */ }
                    } );
        }
        // Add model as participant
        ParticipantManager pm = new ParticipantManager( PROGRAM_DATA_DIR );

        // and model type and participantId.
        MODEL_ID = pm.addModel(  MODEL_CLAUDE, "MockAIClient", ENDPOINT, ANTHROPIC_FILES_ENDPOINT );
        pm.updateModelInstructions( MODEL_ID, Path.of("default.md" ));
        PARTICIPANT_ID = pm.registerHumanParticipant( "alice-ashford", "password",
                "Alice Ashford", "alice@example.com", null, "HUMAN" );
        pm.addParticipantModel( PARTICIPANT_ID, MODEL_CLAUDE, "", API_KEY, true );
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
        Submission submission = new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Does the sorting algorithm exhibit morphogenetic properties?",
                null,   // no model invocation
                null,   // no file
                false,  // not using web search.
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
                null,
                false,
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
                null,
                false,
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
                null,
                false,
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
                null,
                false,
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
        List<ContributionRecord> contribution = cm.findMostRecentCurrent(
                SALON_ID, 1 );
        assertEquals( contribution.getFirst().contributionId, recordId );
        assertNotNull( contribution.getFirst().responseId);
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
                null,
                false,
                null ) );

        assertNotNull( lastBroadcast,
                "broadcast() must be called when invocation is null" );

        ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
        List<ContributionRecord> recent = cm.findMostRecentCurrent( SALON_ID, 1 );
        assertNotNull( recent.getFirst().failureReason,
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
                    null,
                    false,
                    null ) );

            assertNotNull( lastBroadcast,
                    "broadcast() must be called after a failure response" );

            ContributionManager cm = new ContributionManager( pm, SALONS_ROOT );
            List<ContributionRecord> recent = cm.findMostRecentCurrent( SALON_ID, 1 );
            assertNotNull( recent.getFirst().failureReason,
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
                null,
                false,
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
        ToolDefinitionManager.ToolClassRecord fileAccessClass = tdm.addToolClass(
                "com.passkeysoft.digitalsalon.tool.MockTool",
                "Mock Tool",
                "For testing only",
                "${salonId}" );

        tdm.addToolDefinition( new ToolDefinition(
                fileAccessClass,
                "mock",
                "Yet another mock",
                FileAccessTool.readInputSchema, null ));

        mcp.processSubmission( new Submission(
                SALON_ID,
                PARTICIPANT_ID,
                CONNECTION_ID,
                "Claude, read appendix.pdf.",
                MODEL_CLAUDE,
                null,
                false,
                null ) );
        
        assertNotNull( MockAIClient.lastConfig,
                "send() must have been called" );
        assertNotNull( MockAIClient.lastConfig.tools,
                "tools must not be null when enabled tools exist" );
        assertTrue( MockAIClient.lastConfig.tools.stream()
                        .anyMatch( t -> "read_file".equals( t.name ) ),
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
                null,
                false,
                null ) );
        String request = MockAIClient.lastRequest;
        assertNotNull( MockAIClient.lastConfig,
                "send() must have been called" );
        assertNotNull( MockAIClient.lastConfig.tools,
                "tools must not be null when enabled tools exist" );
        assertTrue( MockAIClient.lastConfig.tools.stream()
                        .anyMatch( t -> "mock".equals( t.name ) ),
                "read_file tool must appear in GenerationConfig.tools" );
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
                null,
                false,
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
                null, null, false, null ) );

        assertEquals( 1, firstDepth,
                "First submit must return queue depth of 1" );

        int secondDepth = qdq.submit( new Submission(
                SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Second — queue already full.",
                null, null, false, null ) );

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
                null, null, false, null );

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
                CONNECTION_ID, "First.",  null, null, false, null ) );
        qdq.submit( new Submission( SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Second.", null, null, false, null ) );
        qdq.submit( new Submission( SALON_ID, PARTICIPANT_ID,
                CONNECTION_ID, "Third.",  null, null, false, null ) );

        assertTrue( broadcastLatch.await( 10, TimeUnit.SECONDS ),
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
}
