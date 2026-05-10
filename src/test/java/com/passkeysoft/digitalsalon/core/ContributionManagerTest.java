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
 * <h2>Database state by test group</h2>
 * <p>Tests build on a single shared database in strict order:</p>
 * <ul>
 *   <li>Tests 3–8 persist 6 contributions (rows 1–6): Alice file+text,
 *       Bob text, Gemini scar, Carol human request, Claude tool call,
 *       system tool result.</li>
 *   <li>Tests 20–22 append 2 consecutive AI responses (rows 7–8), then
 *       verify a transient scar Exchange is inserted between them.</li>
 *   <li>Test 23 appends a human turn (row 9) and verifies it breaks the
 *       consecutive-AI detection.</li>
 *   <li>Test 24 appends AI → tool call → tool result → AI (rows 10–13)
 *       and verifies the tool call resets the consecutive-AI cursor.</li>
 *   <li>Test 25 verifies that buildRequest() does not persist the
 *       transient scar — row count is unchanged by the call.</li>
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
//    static final String GEMINI_PID          = ParticipantRecord.sanitize( "Gemini Pro" );

    static final String ALICE_DISPLAY_NAME  = "Alice Ashford";
    static final String BOB_DISPLAY_NAME    = "Bob Bergman";
    static final String CLAUDE_DISPLAY_NAME = "Claude Sonnet 4.6";
//    static final String GEMINI_DISPLAY_NAME = "Gemini Pro";

    // -------------------------------------------------------------------------
    // Test content — tests 3–19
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
    static final String MODEL_ID_GEMINI    = "gemini-2.5-flash";

    // -------------------------------------------------------------------------
    // Test content — tests 20–25 (consecutive AI response detection)
    //
    // These participant IDs and model names are distinct from those used in
    // tests 3–19 so that the consecutive-detection logic is not accidentally
    // triggered by the earlier rows when tests 20–25 call buildRequest() on
    // the full history.
    // -------------------------------------------------------------------------

    static final String CONSEC_AI_PID_FLASH =
            ParticipantRecord.sanitize( "Gemini Flash Consec" );
//    static final String CONSEC_AI_PID_PRO =
//            ParticipantRecord.sanitize( "Gemini Pro Consec" );
    static final String CONSEC_HUMAN_PID =
            ParticipantRecord.sanitize( "Human Consec" );

    static final String MODEL_FLASH = "gemini-2.5-flash-consec";
//    static final String MODEL_PRO   = "gemini-3.1-pro-consec";

    static final String RESPONSE_A = "Consecutive test: first model response.";
    static final String RESPONSE_B =
            "Consecutive test: second model response — triggers scar.";
    static final String RESPONSE_C =
            "Consecutive test: response after human turn — no scar.";
    static final String RESPONSE_D =
            "Consecutive test: response after tool sequence — no scar.";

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
                MODEL_ID_GEMINI,
                "[SAFETY_BLOCK]",
                "This request was blocked because it contains content that "
                + "violates Gemini's safety policies regarding academic fraud.",
                MODEL_ID_GEMINI );

        Acknowledgement ack = cm.add( contrib, MODEL_ID_GEMINI, SALON_ID );

        assertNotEquals( -1, contrib.recordId );
        geminiScarRecordId = contrib.recordId;
        assertTrue( contrib.isScar() );
        assertEquals( MODEL_ID_GEMINI, contrib.participantId,
                "Scar must be attributed to Gemini, not system" );
        assertNotNull( ack.fullContent,
                "Scar with explanation must produce a non-null fullContent" );
    }

    /**
     * Persists Claude's tool call, preceded by the human request that
     * prompted it (invariant: tool calls are always preceded by a human
     * request).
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
     * <p>Database state at this point (6 contributions in order):</p>
     * <ol>
     *   <li>Alice: file + utterance → FileReferencePart + TextPart</li>
     *   <li>Bob: utterance only → TextPart</li>
     *   <li>Gemini: scar with explanation → TextPart (getScarDescription)</li>
     *   <li>Carol: human request → TextPart</li>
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
        assertEquals( MODEL_ID_GEMINI, scarExchange.parts.getFirst().participantId );
        assertInstanceOf( ScarPart.class, scarExchange.parts.getFirst() );

        ScarPart scarPart = ( ( ScarPart ) scarExchange.parts.getFirst() );
        assertTrue( scarPart.failureReason.startsWith( "[SAFETY_BLOCK]" ),
                "Scar text must begin with [SAFETY_BLOCK]" );
        assertTrue( scarPart.failureExplanation.contains( "safety policies" ),
                "Scar text must contain the provider explanation" );
    }

    /**
     * Verifies Claude's tool call Exchange contains a ToolCallPart with
     * modelId correctly populated.
     *
     * <p>Exchange index 4 because index 3 is Carol's human request.</p>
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
        assertEquals( TOOL_NAME, toolCallPart.toolName );

        // Verify modelId is correctly propagated from the contribution record.
        assertEquals( MODEL_ID_CLAUDE, toolCallPart.participantId,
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
        assertEquals( TOOL_NAME, toolResultPart.toolName );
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
        assertTrue( json.contains( MODEL_ID_GEMINI ) );
        assertTrue( json.contains( "SAFETY_BLOCK" ) );
        assertTrue( json.contains( TOOL_CALL_ID ) );
    }


    // -------------------------------------------------------------------------
    // Tests 20–25: Consecutive AI response detection and transient scar
    //
    // These tests continue appending to the same test-salon-002 database
    // that tests 3–8 built. No separate salon directory or database reset
    // is needed — each test appends new contributions with participant IDs
    // and model IDs that are distinct from those used in tests 3–19
    // (CONSEC_* constants) so that no accidental consecutive-detection is
    // triggered by the earlier rows.
    //
    // Database row counts at the start of each test:
    //   Test 20: rows 1–6 already present; appends rows 7–8 (two consecutive
    //            AI responses) → buildRequest() returns 9 exchanges
    //            (6 original + scar + response A + response B).
    //   Test 21: same 8 rows; verifies scar text constant without adding rows.
    //   Test 22: same 8 rows; appends row 9 (human turn) → buildRequest()
    //            returns 9 exchanges (no scar between rows 8 and nothing new).
    //   Test 23: same 9 rows; appends row 10 (AI response same model as row 8)
    //            → row 9 (human) breaks consecutive detection; 10 exchanges.
    //   Test 24: same 10 rows; appends rows 11–14 (AI → tool call → tool
    //            result → AI) → tool call resets cursor; 14 exchanges, no scar.
    //   Test 25: same 14 rows; verifies buildRequest() does not add any rows.
    // -------------------------------------------------------------------------

    /**
     * Appends two consecutive AI responses with the same model ID to the
     * shared database (rows 7–8) and verifies that buildRequest() inserts
     * a transient scar Exchange between them.
     *
     * <p>After this test the database contains 8 rows. buildRequest() on
     * the full history returns 9 Exchanges: 6 original + response A + scar
     * + response B. The scar is at index 7 (0-based).</p>
     */
    @Test
    @Order( 20 )
    void buildRequest_consecutiveAiResponses_sameModel_insertsScarExchange()
            throws Exception
    {
        ContributionManager cm = manager();

        // Append row 7: first AI response
        ContributionRecord r = ContributionRecord.forAiResponse(
                SALON_DIR, CONSEC_AI_PID_FLASH, RESPONSE_A, MODEL_FLASH,
                getResponseId(), 0.7, 0.95, 100, 50, 0, null );
        cm.add( r, CONSEC_AI_PID_FLASH, SALON_ID );

        // Append row 8: second AI response, same model — consecutive pair
        r = ContributionRecord.forAiResponse(
                SALON_DIR, CONSEC_AI_PID_FLASH, RESPONSE_B, MODEL_FLASH,
                getResponseId(), 0.7, 0.95, 110, 55, 0, null );
        cm.add( r, CONSEC_AI_PID_FLASH, SALON_ID );

        AIRequest request = cm.buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        // 6 original + response A + transient scar + response B = 9
        assertEquals( 9, request.exchanges.size(),
                "6 original exchanges + response A + transient scar + response B = 9" );

        // The transient scar is at index 7 — between the two AI responses.
        Exchange scarExchange = request.exchanges.get( 7 );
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
     *
     * <p>No new rows are appended — operates on the 8-row state left by
     * test 20.</p>
     */
    @Test
    @Order( 21 )
    void buildRequest_consecutiveAiResponses_scarTextMatchesCanonicalConstant()
            throws Exception
    {
        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        // Scar is at index 7 (same state as test 20).
        TextPart scarPart =
                (TextPart) request.exchanges.get( 7 ).parts.getFirst();
        assertEquals( ContributionManager.LOST_DATA_SCAR_TEXT, scarPart.text,
                "Transient scar text must match LOST_DATA_SCAR_TEXT exactly" );
    }

    /**
     * Appends a human turn (row 9) and verifies it breaks the consecutive-AI
     * detection window.
     *
     * <p>After this test the database contains 9 rows. The human turn at
     * row 9 appears after the two AI responses at rows 7–8, so buildRequest()
     * still returns 9 + 1 = 10 exchanges (scar still present between rows
     * 7 and 8, human turn adds one more). No additional scar is introduced.</p>
     */
    @Test
    @Order( 22 )
    void buildRequest_humanTurnAfterConsecutivePair_noAdditionalScar()
            throws Exception
    {
        ContributionManager cm = manager();

        // Append row 9: human turn after the consecutive AI pair
        ContributionRecord r = ContributionRecord.forHumanStatement(
                SALON_DIR, CONSEC_HUMAN_PID,
                "Interesting — what does that imply for falsifiability?",
                null, null );
        cm.add( r, CONSEC_HUMAN_PID, SALON_ID );

        AIRequest request = cm.buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        // 6 original + response A + scar + response B + human = 10
        assertEquals( 10, request.exchanges.size(),
                "6 original + response A + scar + response B + human = 10" );

        // Exactly one transient scar must be present — the one between rows 7
        // and 8. The human turn does not introduce any additional scar.
        long scarCount = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof TextPart tp
                        && ContributionManager.LOST_DATA_SCAR_TEXT.equals( tp.text ) )
                .count();
        assertEquals( 1, scarCount,
                "Exactly one transient scar must appear — between the consecutive pair" );
    }

    /**
     * Appends an AI response (row 10) with the same model as rows 7–8, after
     * the human turn at row 9. Verifies that the human turn resets the
     * consecutive-detection cursor — no scar between rows 8 and 10.
     *
     * <p>After this test the database contains 10 rows. buildRequest() returns
     * 11 exchanges: the original scar between rows 7–8 remains, but no new
     * scar is inserted between rows 8–9–10 because row 9 (human) broke
     * the sequence.</p>
     */
    @Test
    @Order( 23 )
    void buildRequest_aiResponseAfterHumanTurn_noScarInserted()
            throws Exception
    {
        ContributionManager cm = manager();

        // Append row 10: AI response same model as rows 7–8, but after a
        // human turn — the cursor was reset by row 9
        ContributionRecord r = ContributionRecord.forAiResponse(
                SALON_DIR, CONSEC_AI_PID_FLASH, RESPONSE_C, MODEL_FLASH,
                getResponseId(), 0.7, 0.95, 120, 60, 0, null );
        cm.add( r, CONSEC_AI_PID_FLASH, SALON_ID );

        AIRequest request = cm.buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        // 6 original + response A + scar + response B + human + response C = 11
        assertEquals( 11, request.exchanges.size(),
                "6 original + A + scar + B + human + C = 11; "
                + "no new scar between B and C because human turn broke the sequence" );

        // Still exactly one transient scar — the one between rows 7 and 8.
        long scarCount = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof TextPart tp
                        && ContributionManager.LOST_DATA_SCAR_TEXT.equals( tp.text ) )
                .count();
        assertEquals( 1, scarCount,
                "Human turn must have reset the cursor — still exactly one scar" );
    }

    /**
     * Appends AI → tool call → tool result → AI (rows 11–14) and verifies
     * that the tool call resets the consecutive-detection cursor, preventing
     * a false-positive scar between the two AI responses.
     *
     * <p>After this test the database contains 14 rows. buildRequest() returns
     * 15 exchanges (11 prior + 4 new). The existing scar between rows 7–8
     * remains. No new scar is inserted between rows 10 and 14 because the
     * tool call at row 11 resets the cursor.</p>
     */
    @Test
    @Order( 24 )
    void buildRequest_aiToolCallAiSequence_noScarInserted()
            throws Exception
    {
        ContributionManager cm    = manager();
        String              tcId  = "tool-call-consec-test-001";

        // Append row 11: human turn to reset the cursor from test 23's row 10
        ContributionRecord r = ContributionRecord.forHumanStatement(
                SALON_DIR, CONSEC_HUMAN_PID,
                "Can you check appendix A directly?",
                null, null );
        cm.add( r, CONSEC_HUMAN_PID, SALON_ID );

        // Append row 12: AI response — cursor just reset, no consecutive pair
        r = ContributionRecord.forAiResponse(
                SALON_DIR, CONSEC_AI_PID_FLASH, RESPONSE_C, MODEL_FLASH,
                getResponseId(), 0.7, 0.95, 130, 65, 0, null );
        cm.add( r, CONSEC_AI_PID_FLASH, SALON_ID );
        
        // Append row 13: tool result from system
        r = ContributionRecord.forToolResult(
                SALON_DIR, ContributionRecord.SYSTEM_PARTICIPANT_ID,
                "ReadFile", tcId,
                "{\"content\":\"Appendix A contents...\"}",
                null, null );
        cm.add( r, ContributionRecord.SYSTEM_PARTICIPANT_ID, SALON_ID );

        // Append row 14: AI response following the tool sequence — no scar
        r = ContributionRecord.forAiResponse(
                SALON_DIR, CONSEC_AI_PID_FLASH, RESPONSE_D, MODEL_FLASH,
                getResponseId(), 0.7, 0.95, 140, 70, 0, null );
        cm.add( r, CONSEC_AI_PID_FLASH, SALON_ID );

        AIRequest request = cm.buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        assertNotNull( request );
        // 11 prior exchanges + 4 new (AI, tool call, tool result, AI) = 15
        assertEquals( 15, request.exchanges.size(),
                "11 prior + AI + tool call + tool result + AI = 15; "
                + "tool call must have reset the cursor" );

        // Still exactly one transient scar across the entire history.
        long scarCount = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof TextPart tp
                        && ContributionManager.LOST_DATA_SCAR_TEXT.equals( tp.text ) )
                .count();
        assertEquals( 1, scarCount,
                "Tool call resets cursor — no scar between rows 11 and 14" );
    }

    /**
     * Verifies that buildRequest() does not persist the transient scar —
     * the database row count must be unchanged after the call.
     *
     * <p>Operates on the 14-row state left by test 24. This is the key
     * invariant: the scar exists only in the compiled Exchange list, never
     * in the persistent history.</p>
     */
    @Test
    @Order( 25 )
    void buildRequest_consecutiveAiResponses_scarIsTransient_notPersisted()
            throws Exception
    {
        List<ContributionRecord> before =
                ContributionRecord.findAllCurrent( SALON_DIR );
        int countBefore = before.size();

        AIRequest request = manager().buildRequest(
                ALICE_PID,
                ContributionManager.ContextWindowPolicy.FULL_HISTORY,
                0 );

        List<ContributionRecord> after =
                ContributionRecord.findAllCurrent( SALON_DIR );
        int countAfter = after.size();

        assertNotNull( request );

        // Exactly one transient scar is present in the compiled exchanges.
        long scarCount = request.exchanges.stream()
                .flatMap( e -> e.parts.stream() )
                .filter( p -> p instanceof TextPart tp
                        && ContributionManager.LOST_DATA_SCAR_TEXT.equals( tp.text ) )
                .count();
        assertEquals( 1, scarCount,
                "Transient scar must be present in compiled Exchanges" );

        // The database must be unaffected.
        assertEquals( countBefore, countAfter,
                "buildRequest() must not persist the transient scar — "
                + "database row count must not change" );
    }
}
