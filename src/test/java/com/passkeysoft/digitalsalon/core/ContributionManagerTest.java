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
//    static final String PROVIDER_ANTHROPIC = "ANTHROPIC";
//    static final String PROVIDER_GEMINI    = "GEMINI";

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

        // This triggers lazy initialization — no explicit ensureTableExists()
        // needed anywhere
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
}
