package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link ContributionManager}.
 *
 * <p>Tests run against a real SQLite database in a dedicated Salon
 * subdirectory of the test data directory. The database file and blob
 * files are deleted before the test suite runs so each run starts from
 * a known clean state. Artifacts are intentionally preserved after the
 * tests complete.</p>
 *
 * <p><strong>Important:</strong> delete
 * {@code src/test/resources/testdata/salons/test-salon-002/contribution.db}
 * and any {@code .blob} files before the first run after a schema change.</p>
 *
 * <p>Test Salon directory:
 * {@code src/test/resources/testdata/salons/test-salon-002/}</p>
 *
 * <h2>New tests in this revision</h2>
 * <p>Tests 20–25 cover the two new behaviors added to
 * {@link ContributionManager#buildRequest}:</p>
 * <ul>
 *   <li><strong>Consecutive AI response detection (tests 20–22):</strong>
 *       When two consecutive AI-generated contributions share the same
 *       {@code modelId}, a transient lost-data scar Exchange is inserted
 *       between them. The scar text contains the
 *       {@link ContributionManager#LOST_DATA_SCAR_TEXT} sentinel. The
 *       Exchange count increases by one per detected pair. The scar is
 *       never persisted to the database.</li>
 *   <li><strong>Non-consecutive AI responses (test 23):</strong>
 *       Two AI responses from the same model separated by a human
 *       contribution must NOT trigger scar insertion.</li>
 *   <li><strong>Tool call / AI response interleave (test 24):</strong>
 *       An AI response followed by its own tool call (which satisfies
 *       {@code isAiGenerated()}) followed by another AI response must
 *       not trigger a false-positive scar.</li>
 *   <li><strong>Scar is transient (test 25):</strong>
 *       The database must not contain any new rows after
 *       {@code buildRequest()} detects consecutive AI responses.</li>
 * </ul>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class ContributionManagerTest
{
    // -------------------------------------------------------------------------
    // Directory and Salon identity
    // -------------------------------------------------------------------------

    static final Path TEST_DATA_DIR =
            Path.of( "src", "test", "resources", "testdata" );

    static final Path SALON_DIR =
            TEST_DATA_DIR
                    .resolve( "salons" )
                    .resolve( "test-salon-002" );

    static final String SALON_ID = "test-salon-002";

    // -------------------------------------------------------------------------
    // Participant IDs and display names
    // -------------------------------------------------------------------------

    static final String ALICE_PID           = ParticipantRecord.sanitize( "Alice Ashford" );
    static final String BOB_PID             = ParticipantRecord.sanitize( "Bob Bergman" );
    static final String CLAUDE_PID          = ParticipantRecord.sanitize( "Claude Sonnet 4.6" );
    static final String GEMINI_PID          = ParticipantRecord.sanitize( "Gemini Pro" );

    static final String ALICE_DISPLAY_NAME  = "Alice Ashford";
    static final String BOB_DISPLAY_NAME    = "Bob Bergman";
    static final String CLAUDE_DISPLAY_NAME = "Claude Sonnet 4.6";
    static final String GEMINI_DISPLAY_NAME = "Gemini Pro";

    // -------------------------------------------------------------------------
    // Test content
    // -------------------------------------------------------------------------

    static final String SHORT_TEXT =
            "The evidence in table 2 does not support the conclusion in section 4.";

    static final String BOB_TEXT =
            "I disagree — the methodology follows standard practice in the field.";

    static final String TOOL_CALL_ID         = "tool-call-mgr-xyz-456";
    static final String TOOL_NAME            = "ReadFile";
    static final String TOOL_PARAMETERS_JSON =
            "{\"args\":{\"path\":\"appendix-b.pdf\"}}";
    static final String TOOL_RESULT_JSON     =
            "{\"content\":\"Appendix B: supplementary data...\"}";

    static final String MODEL_ID_CLAUDE    = "claude-sonnet-4-6";
    static final String MODEL_ID_GEMINI    = "gemini-1.5-pro";

    // -------------------------------------------------------------------------
    // Simulated uploaded file
    // -------------------------------------------------------------------------

    static final Path UPLOADED_FILE_PATH =
            SALON_DIR.resolve( "morphogenesis.pdf" );

    // -------------------------------------------------------------------------
    // Jackson ObjectMapper for JSON output in test 19
    // -------------------------------------------------------------------------

    static final ObjectMapper JSON_MAPPER = new ObjectMapper()
            .registerModule( new JavaTimeModule() )
            .disable( SerializationFeature.WRITE_DATES_AS_TIMESTAMPS )
            .enable( SerializationFeature.INDENT_OUTPUT )
            .setPropertyNamingStrategy( PropertyNamingStrategies.SNAKE_CASE )
            .setVisibility(
                    PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY );

    // -------------------------------------------------------------------------
    // Record IDs captured across ordered test methods
    // -------------------------------------------------------------------------

    static int aliceRecordId            = -1;
    static int bobRecordId              = -1;
    static int geminiScarRecordId       = -1;
    static int claudeToolCallRecordId   = -1;
    static int systemToolResultRecordId = -1;
    
    static String getResponseId()
    {
        return UUID.randomUUID().toString();
    }
    
    // -------------------------------------------------------------------------
    // Test suite setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void prepareTestSalonDirectory() throws IOException
    {
        Files.createDirectories( SALON_DIR );
        Files.deleteIfExists( SALON_DIR.resolve( "contribution.db" ) );
        
        try (Stream<Path> paths = Files.list(SALON_DIR))
        {
            paths.filter( p -> p.toString().endsWith( ".blob" ) )
                .forEach( p ->
                {
                    try { Files.deleteIfExists( p ); }
                    catch ( IOException e ) { /* best effort */ }
                } );
        }
        
        if ( !Files.exists( UPLOADED_FILE_PATH ) )
        {
            Files.writeString( UPLOADED_FILE_PATH,
                    "Dummy PDF content for testing." );
        }
    }

    // -------------------------------------------------------------------------
    // Helper
    // -------------------------------------------------------------------------

    private ContributionManager manager()
    {
        return new ContributionManager( SALON_DIR );
    }

    // -------------------------------------------------------------------------
    // Tests — persistence
    // -------------------------------------------------------------------------

    /**
     * Verifies the ContributionManager constructor binds the Salon directory.
     * The table is initialized lazily by ContributionRecord on first use —
     * verified by calling findByToolCallId() on an empty database without
     * any explicit ensureTableExists() call.
     */
    @Test
    @Order( 1 )
    void constructor_bindsSalonDirectory_tableInitializedLazily()
            throws Exception
    {
        ContributionManager cm = manager();

        assertEquals( SALON_DIR, cm.getSalonDirectory() );

        List<ContributionRecord> result =
                cm.findByToolCallId( "nonexistent-tool-call-id" );
        assertNotNull( result );
        assertTrue( result.isEmpty() );
    }

    /**
     * Verifies idempotent construction — no state carried between instances.
     */
    @Test
    @Order( 2 )
    void constructor_isIdempotent_whenTableAlreadyExists()
    {
        assertNotNull( manager() );
    }

    /**
     * Persists Alice's file upload with utterance — the revised section 2.1
     * scenario: one contribution, one file, one comment.
     */
    @Test
    @Order( 3 )
    void add_aliceFileUploadWithUtterance_returnsCorrectAcknowledgement()
            throws Exception
    {
        ContributionManager cm      = manager();
        ContributionRecord  contrib = ContributionRecord.forHumanStatement(
                SALON_DIR, ALICE_PID, SHORT_TEXT, null, UPLOADED_FILE_PATH );

        Acknowledgement ack = cm.add( contrib, ALICE_DISPLAY_NAME, SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        aliceRecordId = contrib.recordId;

        assertEquals( ALICE_PID, ack.participantId );
        assertEquals( ALICE_DISPLAY_NAME, ack.displayName );
        assertEquals( SALON_ID, ack.salonId );
        assertEquals( SHORT_TEXT, ack.fullContent );
        assertTrue( contrib.hasFile() );
        assertTrue( contrib.hasUtterance() );
    }

    /**
     * Persists Bob's plain text response.
     */
    @Test
    @Order( 4 )
    void add_bobTextContribution() throws Exception
    {
        ContributionManager cm      = manager();
        ContributionRecord  contrib = ContributionRecord.forHumanStatement(
                SALON_DIR, BOB_PID, BOB_TEXT, null, null );

        Acknowledgement ack = cm.add( contrib, BOB_DISPLAY_NAME, SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        bobRecordId = contrib.recordId;
        assertNotNull( ack.fullContent );
    }

    /**
     * Verifies add() rejects a contribution with recordId already assigned.
     */
    @Test
    @Order( 5 )
    void add_throwsIllegalArgumentException_whenRecordIdAlreadyAssigned()
            throws Exception
    {
        ContributionManager cm      = manager();
        ContributionRecord  contrib = ContributionRecord.forHumanStatement(
                SALON_DIR, BOB_PID, SHORT_TEXT, null, null );
        contrib.recordId = 99;

        assertThrows( IllegalArgumentException.class,
                () -> cm.add( contrib, BOB_DISPLAY_NAME, SALON_ID ) );
    }

    /**
     * Persists a Gemini scar with a full provider explanation. This
     * exercises the scar-in-AIRequest path — the next LLM needs to know
     * what happened.
     */
    @Test
    @Order( 6 )
    void add_geminiScarWithExplanation() throws Exception
    {
        ContributionManager cm      = manager();
        ContributionRecord  contrib = ContributionRecord.forScar(
                SALON_DIR,
                GEMINI_PID,
                "SAFETY_BLOCK",
                "This request was blocked because it contains content that "
                + "violates Gemini's safety policies regarding academic fraud.",
                MODEL_ID_GEMINI );

        Acknowledgement ack = cm.add( contrib, GEMINI_DISPLAY_NAME, SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        geminiScarRecordId = contrib.recordId;
        assertTrue( contrib.isScar() );
        assertEquals( GEMINI_PID, contrib.participantId,
                "Scar must be attributed to Gemini, not system" );
        assertNotNull( ack.fullContent,
                "Scar with explanation must produce a non-null preview" );
    }

    /**
     * Persists Claude's tool call.
     */
    @Test
    @Order( 7 )
    void add_claudeToolCallContribution() throws Exception
    {
        ContributionManager cm      = manager();
        
        // To preserve requirements, we will never see a tool call without a LLM request first.
        ContributionRecord  contrib = ContributionRecord.forHumanStatement(
                SALON_DIR, ParticipantRecord.sanitize( "Carol Chen" ),
                "Claude, please add appendix-b.pdf to our context",
                MODEL_ID_CLAUDE, null );
        
        Acknowledgement ack = cm.add( contrib, "Carol Chen", SALON_ID );
        
        contrib = ContributionRecord.forToolCall(
                SALON_DIR,
                CLAUDE_PID,
                TOOL_NAME,
                TOOL_CALL_ID,
                TOOL_PARAMETERS_JSON,
                MODEL_ID_CLAUDE,
                getResponseId() );

        ack = cm.add( contrib, CLAUDE_DISPLAY_NAME, SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        claudeToolCallRecordId = contrib.recordId;
        assertNull( ack.fullContent );
        assertTrue( contrib.isToolCall() );
    }

    /**
     * Persists the matching system tool result.
     */
    @Test
    @Order( 8 )
    void add_systemToolResultContribution() throws Exception
    {
        ContributionManager cm      = manager();
        ContributionRecord  contrib = ContributionRecord.forToolResult(
                SALON_DIR,
                ContributionRecord.SYSTEM_PARTICIPANT_ID,
                TOOL_NAME,
                TOOL_CALL_ID,
                TOOL_RESULT_JSON,
                null,
                null );

        Acknowledgement ack = cm.add(
                contrib,
                ContributionRecord.SYSTEM_PARTICIPANT_ID,
                SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        systemToolResultRecordId = contrib.recordId;
        assertNull( ack.fullContent );
        assertTrue( contrib.isToolResult() );
    }

    /**
     * Verifies findByToolCallId() returns both halves of the pair.
     */
    @Test
    @Order( 9 )
    void findByToolCallId_returnsBothHalvesOfToolCallPair() throws Exception
    {
        List<ContributionRecord> pair =
                manager().findByToolCallId( TOOL_CALL_ID );

        assertEquals( 2, pair.size() );
        assertTrue( pair.stream().anyMatch( ContributionRecord::isToolCall ) );
        assertTrue( pair.stream().anyMatch( ContributionRecord::isToolResult ) );
        assertTrue( pair.stream()
                        .allMatch( c -> TOOL_CALL_ID.equals( c.toolCallId ) ) );
        assertTrue( pair.stream()
                        .anyMatch( c -> c.recordId == claudeToolCallRecordId ) );
        assertTrue( pair.stream()
                        .anyMatch( c -> c.recordId == systemToolResultRecordId ) );
    }

    /**
     * Verifies findByToolCallId() returns empty list for unknown ID.
     */
    @Test
    @Order( 10 )
    void findByToolCallId_returnsEmptyList_forUnknownId() throws Exception
    {
        List<ContributionRecord> result =
                manager().findByToolCallId( "no-such-id" );
        assertNotNull( result );
        assertTrue( result.isEmpty() );
    }


    // -------------------------------------------------------------------------
    // Tests — buildRequest()
    // -------------------------------------------------------------------------

    /**
     * Verifies buildRequest() with FULL_HISTORY returns a non-null AIRequest
     * containing one Exchange per contribution.
     *
     * <p>Database state (5 contributions in order):</p>
     * <ol>
     *   <li>Alice: file + utterance → FileReferencePart + TextPart</li>
     *   <li>Bob: utterance only → TextPart</li>
     *   <li>Gemini: scar with explanation → TextPart (getScarDescription)</li>
     *   <li>Claude: tool call → ToolCallPart</li>
     *   <li>System: tool result → ToolResultPart</li>
     * </ol>
     */
    @Test
    @Order( 11 )
    void buildRequest_fullHistory_returnsAIRequestWithCorrectExchangeCount()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        assertNotNull( request.systemInstruction );
        assertFalse( request.systemInstruction.isBlank() );
        assertEquals( 6, request.exchanges.size(),
                "Full history must produce one Exchange per contribution" );
    }

    /**
     * Verifies Alice's Exchange contains FileReferencePart then TextPart.
     */
    @Test
    @Order( 12 )
    void buildRequest_aliceExchange_containsFileReferencePartThenTextPart()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        Exchange aliceExchange = request.exchanges.getFirst();

        assertEquals( 2, aliceExchange.parts.size() );
        assertEquals( ALICE_PID, aliceExchange.parts.get(0).participantId );
        
        assertInstanceOf( FileReferencePart.class, aliceExchange.parts.get( 0 ),
                "First Part must be FileReferencePart" );
        assertInstanceOf( TextPart.class, aliceExchange.parts.get( 1 ),
                "Second Part must be TextPart" );

        FileReferencePart filePart =
                ( FileReferencePart ) aliceExchange.parts.get( 0 );
        assertEquals( "application/pdf", filePart.mimeType );
        assertNotNull( filePart.fileKey );

        TextPart textPart = ( TextPart ) aliceExchange.parts.get( 1 );
        assertEquals( SHORT_TEXT, textPart.text );
    }

    /**
     * Verifies Bob's Exchange contains a single TextPart.
     */
    @Test
    @Order( 13 )
    void buildRequest_bobExchange_containsSingleTextPart() throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        Exchange bobExchange = request.exchanges.get( 1 );

        assertEquals( 1, bobExchange.parts.size() );
        assertEquals( BOB_PID, bobExchange.parts.getFirst().participantId );
        assertInstanceOf( TextPart.class, bobExchange.parts.getFirst() );
        assertEquals( BOB_TEXT,
                ( ( TextPart ) bobExchange.parts.getFirst() ).text );
    }

    /**
     * Verifies the Gemini scar Exchange contains a TextPart formatted as
     * "[FAILURE_REASON] explanation".
     */
    @Test
    @Order( 14 )
    void buildRequest_geminiScarExchange_containsFormattedScarDescription()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        Exchange scarExchange = request.exchanges.get( 2 );

        assertEquals( 1, scarExchange.parts.size() );
        assertEquals( GEMINI_PID, scarExchange.parts.getFirst().participantId );
        assertInstanceOf( TextPart.class, scarExchange.parts.getFirst() );

        String scarText = ( ( TextPart ) scarExchange.parts.getFirst() ).text;
        assertTrue( scarText.startsWith( "[SAFETY_BLOCK]" ),
                "Scar text must begin with [SAFETY_BLOCK]" );
        assertTrue( scarText.contains( "safety policies" ),
                "Scar text must contain the provider explanation" );
    }

    /**
     * Verifies Claude's tool call Exchange contains a ToolCallPart.
     */
    @Test
    @Order( 15 )
    void buildRequest_claudeToolCallExchange_containsToolCallPart()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        Exchange toolCallExchange = request.exchanges.get( 4 );

        assertEquals( 1, toolCallExchange.parts.size() );
        assertEquals( CLAUDE_PID, toolCallExchange.parts.getFirst().participantId );
        assertInstanceOf( ToolCallPart.class, toolCallExchange.parts.getFirst() );

        ToolCallPart toolCallPart =
                ( ToolCallPart ) toolCallExchange.parts.getFirst();
        assertEquals( TOOL_CALL_ID, toolCallPart.toolCallId );
        assertEquals( "ReadFile", toolCallPart.toolName );

        // Verify modelId is correctly propagated from the contribution record.
        assertEquals( MODEL_ID_CLAUDE, toolCallPart.modelId,
                "ToolCallPart.modelId must be populated from the contribution" );
    }

    /**
     * Verifies the system tool result Exchange contains a ToolResultPart.
     */
    @Test
    @Order( 16 )
    void buildRequest_systemToolResultExchange_containsToolResultPart()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        Exchange toolResultExchange = request.exchanges.get( 5 );

        assertEquals( 1, toolResultExchange.parts.size() );
        assertEquals( ContributionRecord.SYSTEM_PARTICIPANT_ID,
                toolResultExchange.parts.getFirst().participantId );
        assertInstanceOf( ToolResultPart.class, toolResultExchange.parts.getFirst() );

        ToolResultPart toolResultPart =
                ( ToolResultPart ) toolResultExchange.parts.getFirst();
        assertEquals( TOOL_CALL_ID, toolResultPart.toolCallId );
        assertEquals( "ReadFile", toolResultPart.toolName );
        assertFalse( toolResultPart.isError );
    }

    /**
     * Verifies WINDOWED policy returns only the most recent N exchanges.
     */
    @Test
    @Order( 17 )
    void buildRequest_windowed_returnsCorrectNumberOfExchanges() throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.WINDOWED,
                3 );

        assertNotNull( request );
        assertEquals( 3, request.exchanges.size() );
    }

    /**
     * Verifies AIRequest.validate() passes — tool call / result pair is
     * matched correctly by toolCallId.
     */
    @Test
    @Order( 18 )
    void buildRequest_fullHistory_passesValidation() throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        request.validate();
    }

    /**
     * Serializes the full history AIRequest to JSON and prints it to stdout
     * for visual inspection. Always passes — exists for eyeball verification.
     *
     * <p>Run with: {@code ./gradlew test --info} to see stdout output.</p>
     */
    @Test
    @Order( 19 )
    void buildRequest_fullHistory_printJsonForVisualInspection() throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );

        String json = JSON_MAPPER.writeValueAsString( request );

        System.out.println(
                "\n=====================================================" );
        System.out.println(
                "AIRequest JSON — full history (test-salon-002)" );
        System.out.println(
                "=====================================================" );
        System.out.println( json );
        System.out.println(
                "=====================================================" );

        assertTrue( json.contains( ALICE_PID ) );
        assertTrue( json.contains( GEMINI_PID ) );
        assertTrue( json.contains( "SAFETY_BLOCK" ) );
        assertTrue( json.contains( TOOL_CALL_ID ) );
    }


    // -------------------------------------------------------------------------
    // Tests 20–25: Consecutive AI response detection and transient scar
    //
    // These tests operate on a fresh in-memory manager over a separate,
    // independently constructed contribution sequence so they do not
    // interfere with the shared database state built by tests 3–8.
    //
    // The separate salon directory used here is test-salon-003, which is
    // already declared in the test resources. We build a minimal in-memory
    // set of contributions directly via ContributionRecord factory methods
    // without going through the full Salon setup ceremony.
    // -------------------------------------------------------------------------

    /** Salon directory used only for the consecutive-response tests. */
    static final Path CONSECUTIVE_SALON_DIR =
            TEST_DATA_DIR.resolve( "salons" ).resolve( "test-salon-003" );

    static final String CONSECUTIVE_SALON_ID = "test-salon-003";

    static final String AI_PID_A = ParticipantRecord.sanitize( "Gemini Flash A" );
    static final String AI_PID_B = ParticipantRecord.sanitize( "Gemini Flash B" );
    static final String HUMAN_PID = ParticipantRecord.sanitize( "Human Reviewer" );

    static final String MODEL_FLASH = "gemini-2.5-flash";
    static final String MODEL_PRO   = "gemini-3.1-pro-preview";

    static final String RESPONSE_A = "First model response.";
    static final String RESPONSE_B = "Second model response — this should trigger scar insertion.";
    static final String RESPONSE_C = "Third model response after human turn — no scar.";

    /**
     * Returns a fresh manager bound to {@link #CONSECUTIVE_SALON_DIR},
     * wiping the database first to guarantee test isolation.
     */
    private ContributionManager freshConsecutiveManager() throws IOException
    {
        Files.createDirectories( CONSECUTIVE_SALON_DIR );
        Files.deleteIfExists( CONSECUTIVE_SALON_DIR.resolve( "contribution.db" ) );
        Files.list( CONSECUTIVE_SALON_DIR )
                .filter( p -> p.toString().endsWith( ".blob" ) )
                .forEach( p ->
                {
                    try { Files.deleteIfExists( p ); }
                    catch ( IOException e ) { /* best effort */ }
                } );
        return new ContributionManager( CONSECUTIVE_SALON_DIR );
    }

    /**
     * Helper that persists an AI response contribution and returns the manager's
     * add() acknowledgement. The contribution is a minimal text response.
     */
    private static void addAiResponse( ContributionManager cm,
                                       String              participantId,
                                       String              text,
                                       String              modelId )
            throws Exception
    {
        ContributionRecord r = ContributionRecord.forAiResponse(
                cm.getSalonDirectory(),
                participantId,
                text,
                modelId,
                getResponseId(),
                0.7, 0.95, 100, 50, 0,
                null );
        cm.add( r, participantId, CONSECUTIVE_SALON_ID );
    }

    /**
     * Helper that persists a human statement contribution.
     */
    private static void addHumanStatement( ContributionManager cm,
                                           String              participantId,
                                           String              text )
            throws Exception
    {
        ContributionRecord r = ContributionRecord.forHumanStatement(
                cm.getSalonDirectory(),
                participantId,
                text,
                null,
                null );
        cm.add( r, participantId, CONSECUTIVE_SALON_ID );
    }

    /**
     * Verifies that two consecutive AI responses from the same model cause
     * a transient scar Exchange to be inserted between them.
     *
     * <p>Sequence: AI(Flash) → AI(Flash) — two consecutive, same model.
     * Expected: 3 Exchanges (AI, transient scar, AI).</p>
     */
    @Test
    @Order( 20 )
    void buildRequest_consecutiveAiResponses_sameModel_insertsScarExchange()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );
        addAiResponse( cm, AI_PID_A, RESPONSE_B, MODEL_FLASH );

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        assertEquals( 3, request.exchanges.size(),
                "Two consecutive AI responses must produce 3 Exchanges: "
                + "AI, transient scar, AI" );

        // The middle Exchange must be the transient scar.
        Exchange scarExchange = request.exchanges.get( 1 );
        assertEquals( 1, scarExchange.parts.size() );
        assertInstanceOf( TextPart.class, scarExchange.parts.getFirst() );

        TextPart scarPart = (TextPart) scarExchange.parts.getFirst();
        assertEquals( ContributionRecord.SYSTEM_PARTICIPANT_ID,
                scarPart.participantId,
                "Transient scar must be attributed to SYSTEM_PARTICIPANT_ID" );
        assertTrue( scarPart.text.contains( "contributions were lost" ),
                "Transient scar text must contain the lost-data sentinel" );
    }

    /**
     * Verifies that the scar text matches the canonical
     * {@link ContributionManager#LOST_DATA_SCAR_TEXT} constant exactly.
     */
    @Test
    @Order( 21 )
    void buildRequest_consecutiveAiResponses_scarTextMatchesCanonicalConstant()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );
        addAiResponse( cm, AI_PID_A, RESPONSE_B, MODEL_FLASH );

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        TextPart scarPart = (TextPart) request.exchanges.get( 1 ).parts.getFirst();
        assertEquals( ContributionManager.LOST_DATA_SCAR_TEXT, scarPart.text,
                "Transient scar text must match LOST_DATA_SCAR_TEXT exactly" );
    }

    /**
     * Verifies that two consecutive AI responses from DIFFERENT models also
     * trigger a transient scar. The alternation constraint is universal —
     * any two consecutive AI-generated text responses violate it regardless
     * of which models are involved.
     *
     * <p>Sequence: AI(Flash) → AI(Pro). Expected: 3 Exchanges.</p>
     */
    @Test
    @Order( 22 )
    void buildRequest_consecutiveAiResponses_differentModels_insertsScarExchange()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );
        addAiResponse( cm, AI_PID_B, RESPONSE_B, MODEL_PRO );

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        assertEquals( 3, request.exchanges.size(),
                "Two consecutive AI responses from different models must also "
                + "produce a transient scar Exchange" );
    }

    /**
     * Verifies that two AI responses separated by a human contribution do NOT
     * trigger a transient scar.
     *
     * <p>Sequence: AI(Flash) → Human → AI(Flash). Expected: 3 Exchanges,
     * none of which is a transient scar.</p>
     */
    @Test
    @Order( 23 )
    void buildRequest_aiResponseSeparatedByHumanTurn_noScarInserted()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );
        addHumanStatement( cm, HUMAN_PID, "What do you think of that analysis?" );
        addAiResponse( cm, AI_PID_A, RESPONSE_C, MODEL_FLASH );

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        assertEquals( 3, request.exchanges.size(),
                "AI → Human → AI must produce exactly 3 Exchanges, no scar" );

        // Verify none of the Exchanges is a transient scar.
        for ( Exchange exchange : request.exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof TextPart tp )
                {
                    assertFalse(
                            ContributionManager.LOST_DATA_SCAR_TEXT.equals( tp.text ),
                            "No transient scar must appear when AI responses "
                            + "are separated by a human turn" );
                }
            }
        }
    }

    /**
     * Verifies that a tool call (which satisfies isAiGenerated()) between
     * two AI text responses does NOT trigger a false-positive scar.
     *
     * <p>Sequence: AI(Flash) → ToolCall(Flash) → ToolResult → AI(Flash).
     * Expected: 4 Exchanges, no transient scar. The tool call resets the
     * consecutive-AI cursor so the final AI response is not considered
     * consecutive with the first one.</p>
     */
    @Test
    @Order( 24 )
    void buildRequest_aiToolCallAiSequence_noScarInserted()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();
        String toolCallId = "tool-call-consecutive-test-001";

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );

        // Tool call from the same AI participant
        ContributionRecord toolCall = ContributionRecord.forToolCall(
                cm.getSalonDirectory(),
                AI_PID_A,
                "ReadFile",
                toolCallId,
                "{\"args\":{\"path\":\"appendix-a.pdf\"}}",
                MODEL_FLASH,
                getResponseId() );
        cm.add( toolCall, AI_PID_A, CONSECUTIVE_SALON_ID );

        // Matching tool result from system
        ContributionRecord toolResult = ContributionRecord.forToolResult(
                cm.getSalonDirectory(),
                ContributionRecord.SYSTEM_PARTICIPANT_ID,
                "ReadFile",
                toolCallId,
                "{\"content\":\"Appendix A contents...\"}",
                null,
                null );
        cm.add( toolResult, ContributionRecord.SYSTEM_PARTICIPANT_ID,
                CONSECUTIVE_SALON_ID );

        addAiResponse( cm, AI_PID_A, RESPONSE_C, MODEL_FLASH );

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        assertEquals( 4, request.exchanges.size(),
                "AI → ToolCall → ToolResult → AI must produce 4 Exchanges "
                + "with no transient scar: tool call resets the cursor" );

        // Confirm no scar text appears.
        boolean scarFound = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof TextPart )
                .map( p -> (TextPart) p )
                .anyMatch( tp -> ContributionManager.LOST_DATA_SCAR_TEXT
                        .equals( tp.text ) );
        assertFalse( scarFound,
                "No transient scar must appear in AI → Tool → AI sequence" );
    }

    /**
     * Verifies that the transient scar Exchange is NOT persisted to the
     * database. The database must contain the same number of rows after
     * buildRequest() as before.
     *
     * <p>This is the key invariant: the scar exists only in the
     * compiled Exchange list, never in the persistent history.</p>
     */
    @Test
    @Order( 25 )
    void buildRequest_consecutiveAiResponses_scarIsTransient_notPersisted()
            throws Exception
    {
        ContributionManager cm = freshConsecutiveManager();

        addAiResponse( cm, AI_PID_A, RESPONSE_A, MODEL_FLASH );
        addAiResponse( cm, AI_PID_A, RESPONSE_B, MODEL_FLASH );

        // Count rows before buildRequest().
        List<ContributionRecord> before =
                ContributionRecord.findAllCurrent( cm.getSalonDirectory() );
        int countBefore = before.size();

        AIRequest request = cm.buildRequest(
                HUMAN_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        // Count rows after buildRequest().
        List<ContributionRecord> after =
                ContributionRecord.findAllCurrent( cm.getSalonDirectory() );
        int countAfter = after.size();

        assertNotNull( request );
        assertEquals( 3, request.exchanges.size(),
                "Transient scar must be present in compiled Exchanges" );
        assertEquals( countBefore, countAfter,
                "buildRequest() must not persist the transient scar — "
                + "database row count must not change" );
    }
}
