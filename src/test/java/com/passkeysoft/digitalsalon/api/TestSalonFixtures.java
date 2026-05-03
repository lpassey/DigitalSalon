package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.passkeysoft.digitalsalon.core.ContributionManager;
import com.passkeysoft.digitalsalon.core.ContributionManager.ContextWindowPolicy;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.FileReferencePart;  // for javadocs
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Shared test fixture for all AIClient unit and integration tests.
 *
 * <p>Builds and owns the canonical multi-participant conversation history used
 * by all provider client tests. All tests — {@code GeminiClientTest},
 * {@code ClaudeClientTest}, and future provider tests — use the same
 * conversation history, which confirms that the canonical {@link AIRequest}
 * layer is genuinely provider-neutral.</p>
 *
 * <p>The conversation history includes all contribution kinds:</p>
 * <ul>
 *   <li>Human statement with file upload (Alice + paper.pdf)</li>
 *   <li>Human statement text only</li>
 *   <li>AI response from Gemini 2.5 Flash (with thought_signature)</li>
 *   <li>AI response from Claude Sonnet (no thought_signature)</li>
 *   <li>AI tool call (Gemini Flash requests ReadFile)</li>
 *   <li>System tool result</li>
 *   <li>AI scar (Gemini Flash safety block)</li>
 *   <li>AI response from Gemini Pro (with thought_signature)</li>
 *   <li>Human final question</li>
 * </ul>
 *
 * <h2>Usage in test classes</h2>
 * <pre>
 * {@literal @}BeforeAll
 * static void setup() throws Exception
 * {
 *     TestSalonFixtures.initialize();
 * }
 *
 * // In a test:
 * AIRequest request = TestSalonFixtures.buildFullRequest();
 * TestSalonFixtures.hydrateForGemini( request, PAPER_PDF_URI );
 * String json = client.buildRequestBody( request, config, MODEL, KEY );
 * </pre>
 *
 * <h2>File hydration</h2>
 * <p>The {@link FileReferencePart} in the AIRequest is constructed with the
 * local file path as {@code fileKey}. Each provider test class is responsible
 * for its own hydration before calling {@code buildRequestBody()}:</p>
 * <ul>
 *   <li><strong>Gemini unit tests:</strong> replace {@code fileKey} with a
 *       stub provider URI</li>
 *   <li><strong>Gemini API tests:</strong> replace {@code fileKey} with the
 *       real Gemini Files API URI from a prior upload</li>
 *   <li><strong>Anthropic tests:</strong> no hydration needed — {@code fileKey}
 *       stays as the local path; {@code ClaudeClient} reads bytes directly</li>
 *   <li><strong>OpenAI tests:</strong> TBD</li>
 * </ul>
 *
 * <h2>Initialization</h2>
 * <p>The first call to {@link #initialize( PROVIDER )} builds the salon database and
 * blob files. Subsequent calls from other test classes are no-ops — the
 * database is deleted and rebuilt only once per JVM session. Test classes
 * must call {@link #initialize(PROVIDER)} from their {@code @BeforeAll} method.</p>
 *
 * <p>Salon directory:
 * {@code src/test/resources/testdata/salons/test-salon-shared/}</p>
 */
public class TestSalonFixtures
{
    public enum PROVIDER {GEMINI, CLAUDE, OPENAI }
    
    // =========================================================================
    // Salon location
    // =========================================================================

    public static final Path TEST_DATA_DIR =
            Path.of( "src", "test", "resources", "testdata" );

    public static final Path SALON_DIR =
            TEST_DATA_DIR.resolve( "salons" ).resolve( "test-salon-shared" );

    public static final String SALON_ID = "test-salon-shared";

    /** The simulated uploaded paper. */
    public static final Path UPLOADED_FILE_PATH =
            SALON_DIR.resolve( "paper.pdf" );


    // =========================================================================
    // Participant IDs
    // =========================================================================

    public static final String ALICE_PID =
            ParticipantRecord.sanitize( "Alice Ashford" );
    public static final String BOB_PID =
            ParticipantRecord.sanitize( "Bob Bergman" );
    public static final String GEMINI_FLASH_PID =
            ParticipantRecord.sanitize( "Gemini Flash" );
    public static final String GEMINI_PRO_PID =
            ParticipantRecord.sanitize( "Gemini Pro" );
    public static final String CLAUDE_PID =
            ParticipantRecord.sanitize( "Claude Sonnet" );


    // =========================================================================
    // Model and provider constants
    // =========================================================================

    public static final String MODEL_GEMINI_FLASH = "gemini-2.5-flash";
    public static final String MODEL_GEMINI_PRO   = "gemini-3.1-pro-preview";
    public static final String MODEL_CLAUDE       = "claude-sonnet-4-6";

    public static final String PROVIDER_GEMINI    = "GEMINI";
    public static final String PROVIDER_ANTHROPIC = "ANTHROPIC";


    // =========================================================================
    // Conversation content
    // =========================================================================

    public static final String ALICE_QUESTION =
            "Does the sorting algorithm in section 3 exhibit the morphogenetic "
            + "properties claimed in the abstract?";

    public static final String BOB_COMMENT =
            "The claim seems overstated. The algorithm converges but the paper "
            + "provides no evidence of emergence.";

    public static final String GEMINI_FLASH_RESPONSE =
            "I agree the evidence is thin. The convergence proof in Appendix A "
            + "does not address emergence directly.";

    /** Placeholder thought signature for Gemini 2.5-flash responses. */
    public static final String GEMINI_FLASH_THOUGHT_SIGNATURE =
            "dGhvdWdodC1zaWduYXR1cmUtZm9yLWZsYXNo";

    public static final String CLAUDE_RESPONSE =
            "The paper conflates convergence with emergence. These are distinct "
            + "properties and the experimental design does not test for emergence.";

    public static final String GEMINI_PRO_RESPONSE =
            "Agreed. Without a null hypothesis for emergence, the claim is "
            + "not falsifiable as stated.";

    /** Placeholder thought signature for Gemini Pro responses. */
    public static final String GEMINI_PRO_THOUGHT_SIGNATURE =
            "dGhvdWdodC1zaWduYXR1cmUtZm9yLXBybw==";

    public static final String TOOL_CALL_ID = "tool-call-shared-test-001";

    public static final String TOOL_PARAMS =
            "{\"args\":{\"path\":\"appendix-a.pdf\"}}";
    
    public static final String TOOL_RESULT =
            "Appendix A: convergence proof...";
    
    public static final String ALICE_FINAL_QUESTION =
            "What would a proper null hypothesis for emergence look like?";


    // =========================================================================
    // Shared ObjectMapper for pretty-printing in tests
    // =========================================================================

    public static final ObjectMapper PRETTY_MAPPER = new ObjectMapper()
            .enable( SerializationFeature.INDENT_OUTPUT );


    // =========================================================================
    // Internal state
    // =========================================================================

    private static ContributionManager manager;
    private static boolean             initialized = false;
    
    static String getResponseId()
    {
        return UUID.randomUUID().toString();
    }

    // =========================================================================
    // Initialization
    // =========================================================================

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
     *     TestSalonFixtures.initialize();
     * }
     * </pre>
     *
     * @throws Exception if directory creation or database initialization fails
     */
    public static synchronized void initialize( PROVIDER provider ) throws Exception
    {
        if ( initialized )
            return;

        Files.createDirectories( SALON_DIR );
        Files.deleteIfExists( SALON_DIR.resolve( "contribution.db" ) );

        // Clean up blob files from previous runs
        Files.list( SALON_DIR )
                .filter( p -> p.toString().endsWith( ".blob" )
                        || p.toString().endsWith( ".grounding.json" ) )
                .forEach( p ->
                {
                    try { Files.deleteIfExists( p ); }
                    catch ( IOException e ) { /* best effort */ }
                } );

        // Ensure the simulated uploaded file exists
        if ( !Files.exists( UPLOADED_FILE_PATH ) )
        {
            // Minimal PDF magic bytes so MimeTypeDetector identifies it correctly
            byte[] minimalPdf = ( "%PDF-1.4\n"
                    + "1 0 obj\n<< /Type /Catalog >>\nendobj\n"
                    + "%%EOF\n" ).getBytes();
            Files.write( UPLOADED_FILE_PATH, minimalPdf );
        }

        manager = new ContributionManager( SALON_DIR );

        buildContributions( provider );
        initialized = true;
    }

    /**
     * Resets the fixture — forces re-initialization on the next call to
     * {@link #initialize(PROVIDER)}. Useful for test isolation when running test
     * classes independently.
     *
     * <p>In normal test suite execution this should not be needed — the
     * shared salon is built once and reused.</p>
     */
    public static synchronized void reset()
    {
        initialized = false;
        manager     = null;
    }


    // =========================================================================
    // AIRequest factory methods
    // =========================================================================

    /**
     * Builds a fresh, unhydrated AIRequest covering the full conversation
     * history (all 11 contributions). The {@link FileReferencePart} in this
     * request will have {@code fileKey} set to the local file path.
     *
     * <p>Call the appropriate hydration method before passing to a provider
     * client.</p>
     *
     * @return a fresh AIRequest; never null
     * @throws Exception if the manager is not initialized or query fails
     */
    public static AIRequest buildFullRequest() throws Exception
    {
        assertInitialized();
        return manager.buildRequest( ALICE_PID, ContextWindowPolicy.FULL_HISTORY, 0 );
    }

    /**
     * Builds a fresh, unhydrated AIRequest covering only the most recent
     * {@code windowSize} contributions. Useful for testing context window
     * truncation behavior.
     *
     * @param windowSize the maximum number of contributions to include
     * @return a fresh windowed AIRequest; never null
     * @throws Exception if the manager is not initialized or query fails
     */
    public static AIRequest buildWindowedRequest( int windowSize ) throws Exception
    {
        assertInitialized();
        return manager.buildRequest( ALICE_PID,
                ContextWindowPolicy.WINDOWED, windowSize );
    }

    /**
     * Returns the shared ContributionManager. Use to build requests with
     * custom parameters not covered by the standard factory methods.
     *
     * @return the ContributionManager; never null after initialization
     */
    public static ContributionManager getManager()
    {
        assertInitialized();
        return manager;
    }


    // =========================================================================
    // Private — contribution construction
    // =========================================================================

    /**
     * Builds all 11 contributions in the shared conversation history.
     * Called once from {@link #initialize(PROVIDER)}.
     */
    private static void buildContributions( PROVIDER provider ) throws Exception
    {
        ContributionRecord r;

        // 1. Alice uploads paper with question Note, no modelID, so the file
        // will be staged for upload, but will not go to any LLM yet.
        r = ContributionRecord.forHumanStatement(
                SALON_DIR, ALICE_PID, "Does the sorting algorithm in section 3"
                        + " exhibit the morphogenetic properties claimed in the abstract?",
                null, UPLOADED_FILE_PATH );
        manager.add( r, "Alice Ashford", SALON_ID );

        // 2. Bob comment. He specifically includes Gemini, and references the file to be uploaded.
        r = ContributionRecord.forHumanStatement(
                SALON_DIR, BOB_PID,
                "The claim seems overstated. The algorithm converges but the paper "
                        + "provides no evidence of emergence.",
                MODEL_GEMINI_FLASH, UPLOADED_FILE_PATH );
        manager.add( r, "Bob Bergman", SALON_ID );

        // 3. Gemini Flash response with thought_signature
        r = ContributionRecord.forAiResponse(
                SALON_DIR, GEMINI_FLASH_PID,
                "I agree the evidence is thin. The convergence proof in Appendix A "
                        + "does not address emergence directly.",
                MODEL_GEMINI_FLASH, getResponseId(),
                0.7, 0.95, 512, 128, 0, null );
        r.thoughtSignature = GEMINI_FLASH_THOUGHT_SIGNATURE;
        manager.add( r, "Gemini Flash", SALON_ID );

        // 4. Alice asks Claude what it thinks of Gemini's analysis
        r = ContributionRecord.forHumanStatement(
                SALON_DIR, ALICE_PID,
                "The claim seems overstated. The algorithm converges but the paper "
                        + "provides no evidence of emergence.",
                MODEL_CLAUDE, UPLOADED_FILE_PATH );
        manager.add( r, "Alice Ashford", SALON_ID );
        
        // 5. Claude's response (no thought_signature)
        r = ContributionRecord.forAiResponse(
                SALON_DIR, CLAUDE_PID,
                "The paper conflates convergence with emergence. These are distinct "
                        + "properties and the experimental design does not test for emergence.",
                MODEL_CLAUDE, getResponseId(),
                0.7, 0.95, 640, 156, 0, null );
        manager.add( r, "Claude Sonnet", SALON_ID );
        
        if (PROVIDER.GEMINI == provider)
        {
            // 6. Alice asks for file read - implicit use of a tool.
            r = ContributionRecord.forHumanStatement(
                    SALON_DIR, ALICE_PID,
                    "Can you read Appendix A and check the proof?",
                    MODEL_GEMINI_FLASH, null );
            manager.add( r, "Alice Ashford", SALON_ID );
            
            // 7. Gemini Flash tool call
            r = ContributionRecord.forToolCall(
                    SALON_DIR, GEMINI_FLASH_PID,
                    "ReadFile",
                    TOOL_CALL_ID, TOOL_PARAMS,
                    MODEL_GEMINI_FLASH, getResponseId() );
        }
        else if (PROVIDER.CLAUDE == provider)
        {
            // 6. Alice asks for file read - implicit use of a tool.
            r = ContributionRecord.forHumanStatement(
                    SALON_DIR, ALICE_PID,
                    "Can you read Appendix A and check the proof?",
                    MODEL_CLAUDE, null );
            manager.add( r, "Alice Ashford", SALON_ID );
            // 7. Gemini Flash tool call
            r = ContributionRecord.forToolCall(
                    SALON_DIR, GEMINI_FLASH_PID,
                    "ReadFile", TOOL_PARAMS, TOOL_CALL_ID,
                    MODEL_CLAUDE, getResponseId() );
        }
        manager.add( r, "Gemini Flash", SALON_ID );
 
        // 8. System tool result
        if (PROVIDER.GEMINI == provider)
        {
            r = ContributionRecord.forToolResult(
                    SALON_DIR, ContributionRecord.SYSTEM_PARTICIPANT_ID,
                    "ReadFile", TOOL_CALL_ID, TOOL_RESULT, null, null );
            manager.add( r, "system", SALON_ID );
            
            // 9. LLM response after tool call
            r = ContributionRecord.forAiResponse(
                    SALON_DIR, GEMINI_FLASH_PID,
                    "Having read the paper, I agree with Claude. These are distinct "
                            + "properties and the experimental design does not test for emergence.",
                    MODEL_GEMINI_FLASH, getResponseId(),
                    0.7, 0.95, 640, 156, 0, null );
            manager.add( r, "Gemini Flash", SALON_ID );
        }
        
//        else if (PROVIDER.CLAUDE == provider)
//            r = ContributionRecord.forToolResult(
//                    SALON_DIR, ContributionRecord.SYSTEM_PARTICIPANT_ID,
//                    "ReadFile", TOOL_CALL_ID, TOOL_RESULT, null, null );
        
        // 10. one cannot have a scar without an offensive prompt

        r = ContributionRecord.forHumanStatement(
                SALON_DIR, BOB_PID,
                "Fuck you, Gemini",
                null, null );
        manager.add( r, "Bob Bergman", SALON_ID );
        
        // 11. Gemini Flash scar
        r = ContributionRecord.forScar(
                SALON_DIR, GEMINI_FLASH_PID,
                "SAFETY_BLOCK", "Follow-up blocked by safety filters.",
                MODEL_GEMINI_FLASH
        );
        manager.add( r, "Gemini Flash", SALON_ID );

        // 12. Bob asks Gemini Pro
        r = ContributionRecord.forHumanStatement(
                SALON_DIR, BOB_PID,
                "Gemini Pro, can you assess the falsifiability of the main claim?",
                MODEL_GEMINI_PRO, null );
        manager.add( r, "Bob Bergman", SALON_ID );

        // 13. Gemini Pro response with thought_signature
        r = ContributionRecord.forAiResponse(
                SALON_DIR, GEMINI_PRO_PID, GEMINI_PRO_RESPONSE,
                MODEL_GEMINI_PRO, getResponseId(),
                0.8, 0.95, 800, 96, 0, null );
        r.thoughtSignature = GEMINI_PRO_THOUGHT_SIGNATURE;
        manager.add( r, "Gemini Pro", SALON_ID );

        // 14. Alice final question
        r = ContributionRecord.forHumanStatement(
                SALON_DIR, ALICE_PID, ALICE_FINAL_QUESTION, MODEL_GEMINI_FLASH, null );
        manager.add( r, "Alice Ashford", SALON_ID );
    }


    // =========================================================================
    // Private — guard
    // =========================================================================

    private static void assertInitialized()
    {
        if ( !initialized || manager == null )
        {
            throw new IllegalStateException(
                    "TestSalonFixtures not initialized. "
                    + "Call TestSalonFixtures.initialize() from @BeforeAll." );
        }
    }
}
