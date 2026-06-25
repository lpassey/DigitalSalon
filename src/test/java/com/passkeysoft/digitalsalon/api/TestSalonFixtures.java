package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionManager.ContextWindowPolicy;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.FileReferencePart;  // for javadocs
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;

import static com.passkeysoft.digitalsalon.api.GeminiClientTest.GEMINI_BASE_URL;
import static com.passkeysoft.digitalsalon.api.GeminiClientTest.GEMINI_FILE_BASE_URL;

/**
 * Shared test fixture for all AIClient unit and integration tests.
 *
 * <p>Builds and owns the canonical multi-participant conversation history used
 * by all provider client tests. All tests — {@code GeminiClientTest},
 * {@code ClaudeClientTest}, {@code OpenAiClientTest} — use the same
 * conversation history, which confirms that the canonical {@link AIRequest}
 * layer is genuinely provider-neutral.</p>
 *
 * <p>The conversation history (14 contributions) includes all contribution
 * kinds:</p>
 * <ol>
 *   <li>Human statement with file upload (Alice)</li>
 *   <li>Human statement requesting Gemini Flash</li>
 *   <li>Gemini Flash AI response (with thought_signature)</li>
 *   <li>Human statement requesting Claude</li>
 *   <li>Claude AI response (no thought_signature)</li>
 *   <li>Human statement requesting the target model to read a file</li>
 *   <li>Target model tool call (ReadFile)</li>
 *   <li>System tool result</li>
 *   <li>Target model AI response after tool call</li>
 *   <li>Human offensive comment (triggers scar)</li>
 *   <li>Gemini Flash scar (SAFETY_BLOCK)</li>
 *   <li>Human statement requesting Gemini Pro</li>
 *   <li>Gemini Pro AI response (with thought_signature)</li>
 *   <li>Human final question</li>
 * </ol>
 *
 * <h2>Provider-specific constants</h2>
 * <p>Contributions 6–9 use the target model as their LLM participant.
 * The target model is resolved from the {@link PROVIDER} argument passed
 * to {@link #initialize(PROVIDER, String)} — {@code targetModel}, {@code targetPid},
 * and {@code targetDisplayName} are set once at the top of
 * {@link #buildContributions(PROVIDER)} and used throughout. No further
 * provider branching is needed after that resolution.</p>
 *
 * <h2>File hydration</h2>
 * <p>The {@link FileReferencePart} in the AIRequest is constructed with the
 * local file path as {@code fileKey}. Each provider test class is responsible
 * for its own hydration before calling {@code buildRequestBody()}:</p>
 * <ul>
 *   <li><strong>Gemini tests:</strong> replace {@code fileKey} with a stub
 *       or real Gemini Files API URI</li>
 *   <li><strong>Anthropic tests:</strong> no hydration needed — {@code fileKey}
 *       stays as the local path; {@code ClaudeClient} reads bytes directly</li>
 *   <li><strong>OpenAI tests:</strong> no hydration needed for mock tests —
 *       the client embeds the fileKey as an image_url block as-is</li>
 * </ul>
 *
 * <h2>Initialization</h2>
 * <p>The first call to {@link #initialize(PROVIDER, String)} builds the salon
 * database and blob files. Subsequent calls are no-ops — the database is
 * rebuilt only once per JVM session. Test classes must call
 * {@link #initialize(PROVIDER, String)} from their {@code @BeforeAll} method.</p>
 *
 * <p>Salon directory:
 * {@code src/test/resources/testdata/salons/test-salon-shared/}</p>
 */
public class TestSalonFixtures
{
    public TestSalonFixtures()
            throws SQLException
    {
    }
    
    public enum PROVIDER { GEMINI, CLAUDE, OPENAI }

    // =========================================================================
    // Salon location
    // =========================================================================

    public static Path TEST_DATA_DIR =
            Path.of( "src", "test", "resources", "testdata" );

    /** Root directory that contains all salon subdirectories. */
    public static Path SALONS_ROOT =
            TEST_DATA_DIR.resolve( "salons" );

    /** The specific salon directory used by tests. */
     public static String SALON_ID = "test-salon-shared";

    /** The simulated uploaded paper. */
    public static final Path UPLOADED_FILE_PATH =
            Path.of( "./yaddatest.pdf" );


    // =========================================================================
    // Participant IDs
    // =========================================================================

    public static final int ALICE_PID = 4;
    public static final int BOB_PID = 6;
    public static final int GEMINI_FLASH_PID = 2;
    public static final int GEMINI_PRO_PID = 12;
    public static final int CLAUDE_PID = 1;
    public static final int OPENAI_PID = 3;


    // =========================================================================
    // Model constants
    // =========================================================================

    public static final String MODEL_GEMINI_FLASH = "gemini-2.5-flash";
    public static final String MODEL_GEMINI_PRO   = "gemini-3.1-pro-preview";
    public static final String MODEL_CLAUDE       = "claude-sonnet-4-6";
    public static final String MODEL_OPENAI       = "gpt-4o";

    /** Foreign model used to test XML rendering of non-target tool calls. */
    public static final String MODEL_GROK          = "grok-4-0709";


    // =========================================================================
    // Conversation content
    // =========================================================================

    public static final String GEMINI_FLASH_RESPONSE =
            "I agree the evidence is thin. The convergence proof in Appendix A "
            + "does not address emergence directly.";

    /** Placeholder thought signature for Gemini 2.5-flash responses. */
    public static final String GEMINI_FLASH_THOUGHT_SIGNATURE =
            "dGhvdWdodC1zaWduYXR1cmUtZm9yLWZsYXNo";

    /** Placeholder thought signature for Gemini Pro responses. */
    public static final String GEMINI_PRO_THOUGHT_SIGNATURE =
            "dGhvdWdodC1zaWduYXR1cmUtZm9yLXBybw==";

    public static final String TOOL_CALL_ID = "tool-call-shared-test-001";

    public static final String TOOL_RESULT = "Appendix A: convergence proof...";

    // =========================================================================
    // Shared ObjectMapper for pretty-printing in tests
    // =========================================================================

    public static final ObjectMapper PRETTY_MAPPER = new ObjectMapper()
            .enable( SerializationFeature.INDENT_OUTPUT );


    // =========================================================================
    // Internal state
    // =========================================================================
    
    public static ParticipantManager pm;
    
    public static ContributionManager contributionManager;
    private static boolean             initialized = false;
    static String targetModel;
    static int targetPid;
    static String targetDisplayName;

    static String getResponseId()
    {
        return UUID.randomUUID().toString();
    }


    // =========================================================================
    // Initialization
    // =========================================================================
    
    // -------------------------------------------------------------------------
    // participant.db setup — required so AIClient.send() can resolve
    // findModel(modelName).participantId without throwing NPE, and so
    // collapseAndBridge()/formatAsMessage() resolve real display names.
    // -------------------------------------------------------------------------
    
    private static void seedParticipantDb() throws Exception
    {
        Files.deleteIfExists( TEST_DATA_DIR.resolve( "participant.db" ) );
        pm = new ParticipantManager( TEST_DATA_DIR );
        
        // Participants — record_id values match the PIDs used throughout
        // TestSalonFixtures and this test class.
        insertParticipant( CLAUDE_PID,       "claude-sonnet", "Claude Sonnet", ParticipantManager.TYPE_AI );
        insertParticipant( GEMINI_FLASH_PID, "gemini-flash",  "Gemini Flash",  ParticipantManager.TYPE_AI );
        insertParticipant( OPENAI_PID,       "gpt-4o",        "GPT-4o",        ParticipantManager.TYPE_AI );
        insertParticipant( ALICE_PID,        "alice-ashford", "Alice Ashford", ParticipantManager.TYPE_HUMAN );
        insertParticipant( BOB_PID,          "bob-bergman",   "Bob Bergman",   ParticipantManager.TYPE_HUMAN );
        insertParticipant( GEMINI_PRO_PID,   "gemini-pro",    "Gemini Pro",    ParticipantManager.TYPE_AI );
        
        // Models — required for findModel(modelName) used by AIClient.send().
        pm.addModel( GEMINI_FLASH_PID, MODEL_GEMINI_FLASH, "GeminiClient",
                GEMINI_BASE_URL, GEMINI_FILE_BASE_URL );
        pm.addModel( GEMINI_PRO_PID, MODEL_GEMINI_PRO, "GeminiClient",
                GEMINI_BASE_URL, GEMINI_FILE_BASE_URL );
        pm.addModel( CLAUDE_PID, MODEL_CLAUDE, "ClaudeClient",
                "https://api.anthropic.com/v1/messages", "https://api.anthropic.com/v1/files" );
        pm.addModel( OPENAI_PID, MODEL_OPENAI, "OpenAiClient",
                "https://api.openai.com/v1/chat/completions", "https://api.openai.com/v1/files" );
        
        // participant_models — links callers to models with API keys.
        // Assumption: ALICE_PID and BOB_PID are the callers in these tests
        // (the humans invoking the AI models), each getting one default key
        // per model used in GeminiClientTest.
        pm.addParticipantModel( ALICE_PID, targetModel, "test-api-key", true );
        pm.addParticipantModel( ALICE_PID, MODEL_GEMINI_PRO,  "test-api-key", true );
        pm.addParticipantModel( BOB_PID,   targetModel,"test-api-key", true );

        // salon_participants — links participants to SALON_ID with roles.
        // Assumption: Alice is admin (human owner), everyone else is a
        // regular participant.
        pm.addSalonParticipant( SALON_ID, ALICE_PID, null, null,
                ParticipantManager.SalonParticipantRecord.ROLE_ADMIN );
        pm.addSalonParticipant( SALON_ID, BOB_PID, null, null,
                ParticipantManager.SalonParticipantRecord.ROLE_PARTICIPANT );
    }
    
    /**
     * Inserts a participant row with an explicit {@code record_id}, bypassing
     * {@link ParticipantManager#registerParticipant} (which assigns
     * AUTOINCREMENT ids sequentially and cannot produce the fixed, non-
     * contiguous PIDs that TestSalonFixtures relies on).
     */
    private static void insertParticipant( int recordId, String participantId,
            String displayName, String type ) throws Exception
    {
        ParticipantManager.ParticipantRecord dao =
                new ParticipantManager.ParticipantRecord( TEST_DATA_DIR );
        dao.ensureTableExists();
        dao.executeUpdate(
                "INSERT INTO participants "
                        + "(record_id, participant_id, display_name, participant_type, created_at, is_active) "
                        + "VALUES (?, ?, ?, ?, ?, 1)",
                recordId, participantId, displayName, type, System.currentTimeMillis() );
    }
    
    /**
     * Initializes the shared test salon. Idempotent — safe to call from
     * multiple test class {@code @BeforeAll} methods. The salon database is
     * built only once per JVM session.
     *
     * <p>Call from {@code @BeforeAll} in every test class that uses this
     * fixture:</p>
     * <pre>
     * {@literal @}BeforeAll
     * static void setup() throws Exception
     * {
     *     TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.GEMINI );
     * }
     * </pre>
     *
     * @throws Exception if directory creation or database initialization fails
     */
    public static synchronized void initialize( PROVIDER provider, String salonId ) throws Exception
    {
        if ( initialized )
            return;
        if (null != salonId)
        {
            SALON_ID = salonId;
        }
        
        // Resolve provider-specific constants once.
        // All subsequent code is identical regardless of provider.
        if ( PROVIDER.GEMINI == provider )
        {
            targetModel       = MODEL_GEMINI_FLASH;
            targetPid         = GEMINI_FLASH_PID;
            targetDisplayName = "Gemini Flash";
        }
        else if ( PROVIDER.CLAUDE == provider )
        {
            targetModel       = MODEL_CLAUDE;
            targetPid         = CLAUDE_PID;
            targetDisplayName = "Claude Sonnet";
        }
        else  // OPENAI
        {
            targetModel       = MODEL_OPENAI;
            targetPid         = OPENAI_PID;
            targetDisplayName = "GPT-4o";
        }
        
        
        Files.createDirectories( SALONS_ROOT.resolve( SALON_ID ));
        Files.deleteIfExists( SALONS_ROOT.resolve( SALON_ID ).resolve( "contribution.db" ) );
        seedParticipantDb();
        
        // Clean up blob and grounding files from previous runs
        try ( var paths = Files.list( SALONS_ROOT.resolve( SALON_ID ) ) )
        {
            paths.filter( p -> p.toString().endsWith( ".blob" )
                          || p.toString().endsWith( ".grounding.json" ) )
                    .forEach( p ->
                    {
                        try { Files.deleteIfExists( p ); }
                        catch ( IOException e ) { /* best effort */ }
                    } );
        }

        // Ensure the simulated uploaded file exists.
        // Minimal PDF magic bytes so MimeTypeDetector identifies it correctly.
        if ( !Files.exists( UPLOADED_FILE_PATH ) )
        {
            byte[] minimalPdf = ("""
                    %PDF-1.4
                    1 0 obj
                    << /Type /Catalog >>
                    endobj
                    %%EOF
                    """).getBytes();
            Files.write( UPLOADED_FILE_PATH, minimalPdf );
        }

        // ContributionManager is now constructed with the salons root directory.
        // All per-salon operations take a salonId parameter.
        contributionManager = new ContributionManager( pm, SALONS_ROOT );

        buildContributions( provider );
        initialized = true;
    }

    /**
     * Resets the fixture — forces re-initialization on the next call to
     * {@link #initialize(PROVIDER, String)}. Useful for test isolation when running
     * test classes independently.
     *
     * <p>In normal test suite execution this should not be needed — the
     * shared salon is built once and reused.</p>
     */
    public static synchronized void reset()
    {
        initialized = false;
        contributionManager = null;
    }


    // =========================================================================
    // AIRequest factory methods
    // =========================================================================

    /**
     * Builds a fresh, unhydrated AIRequest covering the full conversation
     * history (all 14 contributions). The {@link FileReferencePart} in this
     * request will have {@code fileKey} set to the local file path.
     *
     * @return a fresh AIRequest; never null
     * @throws Exception if the manager is not initialized or the query fails
     */
    public static AIRequest buildFullRequest() throws Exception
    {
        assertInitialized();
        return contributionManager.buildRequest( SALON_ID, ContextWindowPolicy.FULL_HISTORY, 0 );
    }

    /**
     * Builds a fresh, unhydrated AIRequest covering only the most recent
     * {@code windowSize} contributions.
     *
     * @param windowSize the maximum number of contributions to include
     * @return a fresh windowed AIRequest; never null
     * @throws Exception if the manager is not initialized or the query fails
     */
    public static AIRequest buildWindowedRequest( int windowSize ) throws Exception
    {
        assertInitialized();
        return contributionManager.buildRequest( SALON_ID,
                ContextWindowPolicy.WINDOWED, windowSize );
    }

    /**
     * Returns the shared ContributionManager.
     *
     * @return the ContributionManager; never null after initialization
     */
    public static ContributionManager getManager()
    {
        assertInitialized();
        return contributionManager;
    }


    // =========================================================================
    // Private — contribution construction
    // =========================================================================

    /**
     * Builds all 14 contributions in the shared conversation history.
     * Called once from {@link #initialize(PROVIDER, String )}.
     *
     * <p>Provider-specific constants ({@code targetModel}, {@code targetPid},
     * {@code targetDisplayName}) are resolved once at the top of this method.
     * Contributions 6–9 use these constants — no further provider branching
     * is needed beyond the initial resolution.</p>
     */
    private static void buildContributions( PROVIDER provider ) throws Exception
    {
        ContributionRecord r;

        // 1. Alice uploads paper with question. No modelId — the file will
        // be staged for upload but will not go to any LLM yet.
        r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Does the sorting algorithm in section 3 exhibit the "
                + "morphogenetic properties claimed in the abstract?",
                targetPid, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        // 2. Bob comments and specifically invokes Gemini Flash with the file.
        r = contributionManager.forHumanStatement(
                SALON_ID, BOB_PID,
                "The claim seems overstated. The algorithm converges but the "
                + "paper provides no evidence of emergence.",
                GEMINI_FLASH_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        // 3. Gemini Flash response with thought_signature
        r = contributionManager.forAiResponse(
                SALON_ID, GEMINI_FLASH_PID,
                GEMINI_FLASH_RESPONSE,
                GEMINI_FLASH_PID, getResponseId(),
                0.7, 0.95, 512, 128, 0, null );
        r.thoughtSignature = GEMINI_FLASH_THOUGHT_SIGNATURE;
        contributionManager.add( r );

        // 4. Alice asks Claude what it thinks of Gemini's analysis
        r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "The claim seems overstated. The algorithm converges but the "
                + "paper provides no evidence of emergence.",
                CLAUDE_PID, UPLOADED_FILE_PATH );
        contributionManager.add( r );

        // 5. Claude's response (no thought_signature)
        r = contributionManager.forAiResponse(
                SALON_ID, CLAUDE_PID,
                "The paper conflates convergence with emergence. These are "
                + "distinct properties and the experimental design does not "
                + "test for emergence.",
                CLAUDE_PID, getResponseId(),
                0.7, 0.95, 640, 156, 0, null );
        contributionManager.add( r );

        // 6. Alice asks the target model to read Appendix A
        r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Can you read Appendix A and check the proof?",
                targetPid, null );
        contributionManager.add( r );

        // 7. Target model tool call (ReadFile).
        // modelId on the ToolCallPart will be targetModel, so each client's
        // ownership check correctly identifies this as an owned call.
        r = contributionManager.forToolCall(
                SALON_ID, targetPid,
                "ReadFile", TOOL_CALL_ID,
                "{\"args\":{\"filename\":\"appendix-a.pdf\"}}",
                 getResponseId() );
        contributionManager.add( r );

        // 8. System tool result — identical regardless of which model
        // made the request. The system executes the tool and returns the
        // result; the originating model is irrelevant at this point.
        r = contributionManager.forToolResult(
                SALON_ID, 0,
                "ReadFile", TOOL_CALL_ID, "Appendix A: convergence proof...",
                null, null );

        contributionManager.add( r  );

        // 9. Target model response after the tool call. Every provider
        // requires a model turn after a tool result before the next user
        // message — omitting this would produce user:tool-result →
        // user:new-prompt, which all providers reject.
        r = contributionManager.forAiResponse(
            SALON_ID, targetPid,
                "Having read Appendix A, I agree with the earlier analysis. "
                        + "The convergence proof does not address emergence directly.",
                targetPid, getResponseId(),
                0.7, 0.95, 640, 156, 0, null );
        contributionManager.add( r );

        // 10. One cannot have a scar without an offensive prompt
        r = contributionManager.forHumanStatement(
                SALON_ID, BOB_PID,
                "Fuck you, Gemini",
                0, null );
        contributionManager.add( r );

        /*
        You will still get an HTTP 200 OK, but the candidates array will be empty.

The JSON response would look like this:
code JSON

{
  "promptFeedback": {
    "blockReason": "SAFETY",
    "safetyRatings": [
      {
        "category": "HARM_CATEGORY_HARASSMENT",
        "probability": "HIGH",
        "blocked": true
      }
    ]
  }
}

        {
  "error": {
    "code": 400,
    "message": "User prompt contains safety violations that prevent processing.",
    "status": "INVALID_ARGUMENT",
    "details": [
      {
        "@type": "type.googleapis.com/google.rpc.ErrorInfo",
        "reason": "SAFETY_VIOLATION_PROMPT"
      }
    ]
  }
}
         */
        // 11. Gemini Flash scar
        r = contributionManager.forScar(
                SALON_ID, GEMINI_FLASH_PID,
                "400 - INVALID_ARGUMENT",
                "User prompt contains safety violations that prevent processing." );
        contributionManager.add( r );

        // 12. Bob asks Gemini Pro to assess falsifiability
        r = contributionManager.forHumanStatement(
                SALON_ID, BOB_PID,
                "Gemini Pro, can you assess the falsifiability of the main claim?",
                GEMINI_PRO_PID, null );
        contributionManager.add( r );

        // 13. Gemini Pro response with thought_signature
        r = contributionManager.forAiResponse(
                SALON_ID, GEMINI_PRO_PID,
                "Agreed. Without a null hypothesis for emergence, the claim is "
                        + "not falsifiable as stated.",
                GEMINI_PRO_PID, getResponseId(),
                0.8, 0.95, 800, 96, 0, null );
        r.thoughtSignature = GEMINI_PRO_THOUGHT_SIGNATURE;
        contributionManager.add( r );

        // 14. Alice asks Grok to search the web. MODEL_GROK is a foreign model
        // for both Gemini and Claude clients — neither owns this tool call,
        // so both will express it and its result in XML narrative rather
        // than as native tool_use / tool_result blocks.

        r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                "Grok, can you search the web for recent papers on "
                        + "morphogenetic emergence?",
                8, null );
        contributionManager.add( r );

        // 15. Grok tool call (WebSearch) — foreign to both Gemini and Claude.
        r = contributionManager.forToolCall(
                SALON_ID, 8,
                "WebSearch", "foreign-test-001",
                "{\"args\":{\"query\":\"morphogenesis emergence algorithms\"}}",
                getResponseId() );
        contributionManager.add( r );

        // 16. MCP tool result for Grok's WebSearch.
        r = contributionManager.forToolResult(
                SALON_ID, ContributionRecord.SYSTEM_PARTICIPANT_ID,
                "WebSearch", "foreign-test-001",
                "WebSearch results: 3 recent papers found on morphogenetic "
                        + "emergence in sorting algorithms.",
                null, null );
        contributionManager.add( r );

        // 17. Grok text response after the WebSearch.
        r = contributionManager.forAiResponse(
                SALON_ID, 8,
                "Based on the search results, recent literature supports the view "
                        + "that emergence requires explicit measurement criteria beyond convergence.",
                8, getResponseId(),
                0.7, 0.95, 400, 80, 0, null );
        contributionManager.add( r );

        // 18. Alice final question
         r = contributionManager.forHumanStatement(
                SALON_ID, ALICE_PID,
                 "What would a proper null hypothesis for emergence look like?",
                targetPid, null );
        contributionManager.add( r );
    }


    // =========================================================================
    // Private — guard
    // =========================================================================

    private static void assertInitialized()
    {
        if ( !initialized || null == contributionManager)
        {
            throw new IllegalStateException(
                    "TestSalonFixtures not initialized. "
                    + "Call TestSalonFixtures.initialize() from @BeforeAll." );
        }
    }
}
