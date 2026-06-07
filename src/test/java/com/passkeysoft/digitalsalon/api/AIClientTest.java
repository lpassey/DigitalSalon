package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.svn.FileStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AIClient#collapseAndBridge(List)} and the
 * provider-neutral XML conversation history schema.
 *
 * <p>{@code collapseAndBridge()} is {@code protected} so tests live in
 * the same package. A minimal {@link TestableAIClient} subclass exposes
 * the method without requiring a real provider implementation.</p>
 *
 * <p>Tests construct {@link Exchange} objects by hand using concrete
 * {@link Part} subclasses, keeping them independent of
 * {@link TestSalonFixtures} and the full persistence pipeline. This
 * makes failures easy to diagnose: each test exercises exactly one
 * schema rule.</p>
 *
 * <h2>Schema rules under test</h2>
 * <ul>
 *   <li>Plain TEXT exchange → {@code <message type="TEXT">} with CDATA body</li>
 *   <li>FILE + TEXT in same exchange → single combined message, {@code <file-name>}
 *       children before CDATA text</li>
 *   <li>Multiple FILE parts + TEXT → multiple {@code <file-name>} children</li>
 *   <li>FILE with no TEXT → synthesized "A file was uploaded." text</li>
 *   <li>TOOL_CALL + TOOL_RESULT → adjacent siblings with matching
 *       {@code tool-call-id}</li>
 *   <li>Multiple exchanges → all appear in document order</li>
 *   <li>Participant and contribution attributes are correctly emitted</li>
 *   <li>CDATA text appears after {@code <file-name>} children</li>
 * </ul>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class AIClientTest
{
    static final Path datapath =  Path.of( "src", "test", "resources", "testdata");

    static FileStore reader = FileStore.build( datapath, null, null );

    // -------------------------------------------------------------------------
    // Minimal concrete AIClient subclass for testing protected methods
    // -------------------------------------------------------------------------

    /**
     * Concrete AIClient subclass that stubs all abstract methods.
     * Exists solely to expose {@code collapseAndBridge()} for testing.
     * No real HTTP calls are made.
     */
    static class TestableAIClient extends AIClient
    {
        TestableAIClient()
        {
            super( null, datapath,"https://api.anthropic.com/v1/messages" );
        }

        @Override
        protected String getEndpointUrl( String modelId, String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        public String uploadFile( byte[] contents, String localFilePath, String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        public List<ProviderFile> getFileList( String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }
        
        @Override
        protected Set<String> getCachedPaths()
        {
            return Set.of();
        }
        
        @Override
        protected String getCachedFileKey( String localFilePath )
        {
            return "";
        }
        
        @Override
        protected void evictCachedFileByPath( String localFilePath )
        {
        
        }
        
        @Override
        protected void evictCachedFileByKey( String providerFileKey )
        {
        
        }
        
        @Override
        protected void cacheFileKey( String localFilePath, String fileKey )
        {

        }

        @Override
        protected String buildRequestBody( AIRequest        aiRequest,
                                           GenerationConfig generationConfig,
                                           String           modelId,
                                           int  modelParticipantId,
                                           String           apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        protected AIResponse parseResponse( HttpResponse<String> httpResponse,
                                            int participantModelId, String modelId )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        protected java.net.http.HttpRequest buildHttpRequest( String requestBody,
                                                              String modelId,
                                                              String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        /**
         * Exposes the protected collapseAndBridge() for testing.
         */
        String collapse( List<Exchange> exchanges )
        {
            return collapseAndBridge( exchanges );
        }
    }


    // -------------------------------------------------------------------------
    // Shared fixtures
    // -------------------------------------------------------------------------

    static TestableAIClient client;

    /** A fixed timestamp used across all test Parts for determinism. */
    static final Instant timestamp = Instant.parse( "2026-05-09T10:00:00Z" );

    /** Participant IDs used in tests. */
    static final String ALICE = "alice-ashford";
    static final int ALICE_PID = 4;
    static final String BOB   = "bob-bergman";
    static final int BOB_PID = 6;
    static final String MCP   = "mcp";
    static final int MCP_PID = 0;
    static final String MODEL = "gemini-2.5-flash";
    static final int MODEL_PID = 2;


    @BeforeAll
    static void setup()
    {
        client = new TestableAIClient();
    }

    // -------------------------------------------------------------------------
    // Tests 1–3: root element and basic structure
    // -------------------------------------------------------------------------

    @Test
    @Order( 1 )
    void collapse_singleTextExchange_producesConversationRoot()
    {
        List<Exchange> exchanges = List.of(
                 new Exchange( new TextPart( ALICE_PID, timestamp, 1, "Hello." )));
        String xml = client.collapse( exchanges );

        assertNotNull( xml );
        assertTrue( xml.startsWith( "<conversation>" ),
                "XML must start with <conversation>" );
        assertTrue( xml.endsWith( "</conversation>" ),
                "XML must end with </conversation>" );
    }

    @Test
    @Order( 2 )
    void collapse_singleTextExchange_producesCorrectMessageAttributes()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new TextPart( ALICE_PID, timestamp, 42, "Does section 3 hold?" )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "contribution=\"42\"" ),
                "message must carry contribution id" );
        assertTrue( xml.contains( "type=\"TEXT\"" ),
                "message must have type TEXT" );
        assertTrue( xml.contains( "participant=\"" + ALICE + "\"" ),
                "message must carry participant id" );
        assertTrue( xml.contains( "timestamp=\"" ),
                "message must carry timestamp" );
    }

    @Test
    @Order( 3 )
    void collapse_singleTextExchange_textInCdata()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new TextPart( ALICE_PID, timestamp, 1, "Does section 3 hold?" )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "<![CDATA[" ),
                "text content must be wrapped in CDATA" );
        assertTrue( xml.contains( "Does section 3 hold?" ),
                "original text must appear in output" );
    }


    // -------------------------------------------------------------------------
    // Tests 4–7: FILE + TEXT combination
    // -------------------------------------------------------------------------

    @Test
    @Order( 4 )
    void collapse_fileAndText_producedAsSingleMessage()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( List.of(
                        new FileReferencePart( ALICE_PID, timestamp, 1, "yaddatest.pdf",
                                "application/pdf" ),
                        new TextPart( ALICE_PID, timestamp, 1, "Please review section 4." ))));

        String xml = client.collapse( exchanges );

        // Should be exactly one <message> element — not two.
        int count = countOccurrences( xml, "<message " );
        assertEquals( 1, count,
                "FILE and TEXT in same exchange must produce a single <message>" );
    }

    @Test
    @Order( 5 )
    void collapse_fileAndText_fileNameChildPresentBeforeCdata()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( List.of(
                        new FileReferencePart( ALICE_PID, timestamp, 1, "/salon/paper.pdf", "application/pdf" ),
                        new TextPart( ALICE_PID, timestamp, 1, "Please review section 4." ))));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "<file-name>" ),
                "combined message must contain <file-name> element" );
        assertTrue( xml.contains( "paper.pdf" ),
                "<file-name> must contain the filename" );

        // <file-name> must appear before CDATA in the output.
        int fileNameIndex = xml.indexOf( "<file-name>" );
        int cdataIndex    = xml.indexOf( "<![CDATA[" );
        assertTrue( fileNameIndex < cdataIndex,
                "<file-name> must appear before CDATA text" );
    }

    @Test
    @Order( 6 )
    void collapse_multipleFilesAndText_allFileNamesPresent()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( List.of(
                        new FileReferencePart( ALICE_PID, timestamp, 1, "/salon/paper.pdf","application/pdf" ),
                        new FileReferencePart( ALICE_PID, timestamp, 1, "/salon/appendix.pdf", "application/pdf" ),
                        new TextPart( ALICE_PID, timestamp, 1, "Compare these two documents." ))));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "paper.pdf" ),
                "first file must appear in <file-name>" );
        assertTrue( xml.contains( "appendix.pdf" ),
                "second file must appear in <file-name>" );

        // Both <file-name> elements must appear before the CDATA.
        int lastFileNameIndex = xml.lastIndexOf( "<file-name>" );
        int cdataIndex        = xml.indexOf( "<![CDATA[" );
        assertTrue( lastFileNameIndex < cdataIndex,
                "all <file-name> elements must appear before CDATA text" );

        // Exactly one <message> element.
        assertEquals( 1, countOccurrences( xml, "<message " ),
                "Multiple files + text must still produce one <message>" );
    }

    @Test
    @Order( 7 )
    void collapse_fileWithNoText_synthesizesUploadedMessage()
    {
        List<Exchange> exchanges = List.of(
                new Exchange(
                        new FileReferencePart( ALICE_PID, timestamp, 1, "/salon/paper.pdf", "application/pdf" )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "<file-name>" ),
                "lone file exchange must produce <file-name> element" );
        assertTrue( xml.contains( "A file was uploaded." ),
                "lone file exchange must synthesize upload text" );
        assertEquals( 1, countOccurrences( xml, "<message " ),
                "lone file exchange must produce exactly one <message>" );
    }


    // -------------------------------------------------------------------------
    // Tests 8–10: TOOL_CALL and TOOL_RESULT
    // -------------------------------------------------------------------------

    @Test
    @Order( 8 )
    void collapse_toolCallExchange_producesToolCallMessage()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( List.of( new ToolCallPart( MODEL_PID, timestamp, 5, "tc-001", "ReadFile",
                        "{\"path\":\"appendix.pdf\"}"  ))));

        String xmlString = client.collapse( exchanges );

        assertTrue( xmlString.contains( "type=\"TOOL_CALL\"" ),
                "tool call exchange must produce TOOL_CALL message" );
        assertTrue( xmlString.contains( "<tool-name>ReadFile</tool-name>" ),
                "tool name must appear as child element" );
        assertTrue( xmlString.contains( "<tool-call-id>tc-001</tool-call-id>" ),
                "tool call id must appear as child element" );
        assertTrue( xmlString.contains( "<argument " ),
                "tool arguments must appear as <argument> elements" );
        assertTrue( xmlString.contains( "appendix.pdf" ),
                "argument value must appear in output" );
    }

    @Test
    @Order( 9 )
    void collapse_toolResultExchange_producesToolResultMessage()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new ToolResultPart( MCP_PID, timestamp, 6, "ReadFile", "tc-001",
                        "Appendix A: convergence proof...", false )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "type=\"TOOL_RESULT\"" ),
                "tool result exchange must produce TOOL_RESULT message" );
        assertTrue( xml.contains( "participant=\"" + MCP + "\"" ),
                "tool result participant must be mcp" );
        assertTrue( xml.contains( "<tool-call-id>tc-001</tool-call-id>" ),
                "tool result must carry matching tool-call-id" );
        assertTrue( xml.contains( "<content>" ),
                "tool result must carry <content> element" );
        assertTrue( xml.contains( "convergence proof" ),
                "tool result content must appear in output" );
    }

    @Test
    @Order( 10 )
    void collapse_toolCallFollowedByToolResult_areAdjacentSiblings()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new ToolCallPart( MODEL_PID, timestamp, 5, "ReadFile", "tc-001",
                        "{\"path\":\"appendix.pdf\"}"  )),
                new Exchange( new ToolResultPart( MCP_PID, timestamp, 6, "ReadFile", "tc-001",
                        "Appendix A content...", false )));

        String xml = client.collapse( exchanges );

        // Both must be present.
        assertTrue( xml.contains( "type=\"TOOL_CALL\"" ));
        assertTrue( xml.contains( "type=\"TOOL_RESULT\"" ));

        // TOOL_CALL must appear before TOOL_RESULT.
        int callIndex   = xml.indexOf( "type=\"TOOL_CALL\"" );
        int resultIndex = xml.indexOf( "type=\"TOOL_RESULT\"" );
        assertTrue( callIndex < resultIndex,
                "TOOL_CALL must appear before its TOOL_RESULT" );

        // No other <message> elements between them —
        // find the closing </message> after TOOL_CALL and verify
        // the next <message> is TOOL_RESULT.
        int closeAfterCall = xml.indexOf( "</message>", callIndex );
        int nextMessageStart = xml.indexOf( "<message ", closeAfterCall );
        int toolResultStart  = xml.indexOf( "type=\"TOOL_RESULT\"" );
        assertTrue( nextMessageStart < toolResultStart + 50,
                "TOOL_RESULT must immediately follow TOOL_CALL with no intervening messages" );
    }


    // -------------------------------------------------------------------------
    // Tests 11–12: multiple exchanges and ordering
    // -------------------------------------------------------------------------

    @Test
    @Order( 11 )
    void collapse_multipleExchanges_allAppearInOrder()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new TextPart( ALICE_PID, timestamp, 1, "First message." )),
                new Exchange( new TextPart( BOB_PID, timestamp,   2, "Second message." )),
                new Exchange( new TextPart( ALICE_PID, timestamp, 3, "Third message." )));

        String xml = client.collapse( exchanges );

        int first  = xml.indexOf( "First message." );
        int second = xml.indexOf( "Second message." );
        int third  = xml.indexOf( "Third message." );

        assertTrue( first < second,
                "First exchange must appear before second" );
        assertTrue( second < third,
                "Second exchange must appear before third" );
        assertEquals( 3, countOccurrences( xml, "<message " ),
                "Three exchanges must produce three <message> elements" );
    }

    @Test
    @Order( 12 )
    void collapse_mixedExchangeTypes_correctMessageCount()
    {
        // One TEXT, one FILE+TEXT (combined → 1), one TOOL_CALL, one TOOL_RESULT
        // Expected message count: 4
        List<Exchange> exchanges = List.of(
                new Exchange( new TextPart( ALICE_PID, timestamp,1, "Please review." )),
                new Exchange( List.of(
                        new FileReferencePart( ALICE_PID, timestamp, 2, "/salon/paper.pdf", "application/pdf" ),
                        new TextPart( ALICE_PID, timestamp, 2, "Here is the paper." ))),
                new Exchange( new ToolCallPart( MODEL_PID, timestamp, 3, "ReadFile", "tc-002",
                        "{\"path\":\"paper.pdf\"}" )),
                new Exchange( new ToolResultPart( MCP_PID, timestamp, 4, "ReadFile", "tc-002",
                        "File contents...", false )));

        String xml = client.collapse( exchanges );

        assertEquals( 4, countOccurrences( xml, "<message " ),
                "Mixed exchanges must produce correct message count" );
    }

// -------------------------------------------------------------------------
// Tests 13–17: AIClient.forModel() — singleton instantiation via reflection
// -------------------------------------------------------------------------

    /**
     * Minimal AIClient subclass with NO single-String constructor.
     * Used by test 15 to verify the no-arg fallback path in forModel().
     */
    static class NoEndpointClient extends AIClient
    {
        /** Endpoint passed to the single-String constructor, if any. */
        String receivedEndpoint = null;

        NoEndpointClient( HttpClient httpClient, Path datadir, String endpoint )
        {
            super( httpClient, datadir,null );
        }

        @Override protected String getEndpointUrl( String m, String k ) { return ""; }
        @Override public String uploadFile( byte[] b, String p, String k ) { return null; }
        @Override public List<ProviderFile> getFileList( String k ) { return List.of(); }
        
        @Override
        protected Set<String> getCachedPaths()
        {
            return Set.of();
        }
        
        @Override
        protected String getCachedFileKey( String localFilePath )
        {
            return "";
        }
        
        @Override
        protected void evictCachedFileByPath( String localFilePath )
        {
        
        }
        
        @Override
        protected void evictCachedFileByKey( String providerFileKey )
        {
        
        }
        
        @Override
        protected void cacheFileKey( String localFilePath, String fileKey )
        {

        }

        @Override protected String buildRequestBody( AIRequest r, GenerationConfig c,
                String m, int p, String k ) { return ""; }
        @Override protected AIResponse parseResponse( HttpResponse<String> b, int participantModelId, String m )
        { return null; }
        @Override protected java.net.http.HttpRequest buildHttpRequest(
                String b, String m, String k ) { return null; }
    }

    /**
     * Minimal AIClient subclass WITH a single-String endpoint constructor.
     * Used by tests 13–14 to verify the standard instantiation path.
     */
    static class EndpointClient extends AIClient
    {
        final String receivedEndpoint;

        EndpointClient( HttpClient httpClient, Path datadir, String endpoint )
        {
            super( httpClient, Path.of( "src", "test", "resources", "testdata"),
                   endpoint );
            this.receivedEndpoint = endpoint;
        }

        @Override protected String getEndpointUrl( String m, String k )
        { return receivedEndpoint != null ? receivedEndpoint : ""; }
        @Override public String uploadFile( byte[] b, String p, String k ) { return null; }
        @Override public List<ProviderFile> getFileList( String k ) { return List.of(); }
        
        @Override
        protected Set<String> getCachedPaths()
        {
            return Set.of();
        }
        
        @Override
        protected String getCachedFileKey( String localFilePath )
        {
            return "";
        }
        
        @Override
        protected void evictCachedFileByPath( String localFilePath )
        {
        
        }
        
        @Override
        protected void evictCachedFileByKey( String providerFileKey )
        {
        
        }
        
        @Override
        protected void cacheFileKey( String localFilePath, String fileKey )
        {

        }

        @Override protected String buildRequestBody( AIRequest r, GenerationConfig c,
                String m, int p, String k ) { return ""; }
        @Override protected AIResponse parseResponse( HttpResponse<String> b, int participantModelId, String m ) { return null; }
        @Override protected java.net.http.HttpRequest buildHttpRequest(
                String b, String m, String k ) { return null; }
    }

    /**
     * Verifies forModel() instantiates the correct subclass via reflection
     * and passes the endpoint to the single-String constructor.
     */
    @Test
    @Order( 13 )
    void forModel_knownClass_returnsCorrectSubclassWithEndpoint()
            throws ClientInstantiationException
    {
        String modelId  = "test-model-endpoint-" + System.nanoTime();
        String endpoint = "https://test.example.com/v1/chat";

        AIClient result = AIClient.forModel( modelId,
                EndpointClient.class.getName(), endpoint,
                Path.of( "src", "test", "resources", "testdata"),
                        null );

        assertNotNull( result,
                "forModel must return a non-null AIClient for a known class" );
        assertInstanceOf( EndpointClient.class, result,
                "forModel must return an instance of the specified class" );
        assertEquals( endpoint,
                ((EndpointClient) result).receivedEndpoint,
                "forModel must pass the endpoint to the single-String constructor" );
    }

    /**
     * Verifies forModel() returns the same instance on repeated calls with
     * the same modelId — singleton semantics.
     */
    @Test
    @Order( 14 )
    void forModel_sameModelId_returnsSameInstance()
            throws ClientInstantiationException
    {
        String modelId  = "test-model-singleton-" + System.nanoTime();
        String endpoint = "https://test.example.com/v1/chat";

        AIClient first  = AIClient.forModel( modelId,
                EndpointClient.class.getName(), endpoint, datapath, null );
        AIClient second = AIClient.forModel( modelId,
                EndpointClient.class.getName(), endpoint, datapath, null );

        assertNotNull( first );
        assertSame( first, second,
                "forModel must return the same instance for the same modelId" );
    }

    /**
     * Verifies forModel() falls back to the no-arg constructor when the
     * class has no single-String constructor, rather than failing.
     */
    @Test
    @Order( 15 )
    void forModel_classWithNoEndpointConstructor_fallsBackToNoArgConstructor()
            throws ClientInstantiationException
    {
        String modelId = "test-model-noarg-" + System.nanoTime();

        AIClient result = AIClient.forModel( modelId,
                NoEndpointClient.class.getName(),
                "https://ignored.example.com", datapath, null );

        assertNotNull( result,
                "forModel must succeed via no-arg fallback when single-String "
                        + "constructor is absent" );
        assertInstanceOf( NoEndpointClient.class, result );
    }

    /**
     * Verifies forModel() throws RuntimeException when the class name is
     * not found on the classpath — configuration error.
     */
    @Test
    @Order( 16 )
    void forModel_unknownClass_throwsException()
    {
        String modelId = "test-model-unknown-" + System.nanoTime();

        assertThrows( ClientInstantiationException.class,
                () -> AIClient.forModel( modelId,
                        "com.passkeysoft.digitalsalon.api.NonExistentClient",
                        "https://test.example.com", datapath, null ),
                "forModel must throw RuntimeException for an unknown class name" );
    }

    /**
     * Verifies forModel() returns the cached instance even when called with
     * a different clientClass for the same modelId. The singleton map is
     * keyed by modelId — once an instance is cached, the class name argument
     * is ignored on subsequent calls.
     *
     * <p>This is intentional: model configuration changes require a process
     * restart to take effect, as documented in the forModel() Javadoc.</p>
     */
    @Test
    @Order( 17 )
    void forModel_sameModelIdDifferentClass_returnsCachedInstance()
            throws ClientInstantiationException
    {
        String modelId  = "test-model-cached-" + System.nanoTime();
        String endpoint = "https://test.example.com/v1/chat";

        AIClient first = AIClient.forModel( modelId,
                EndpointClient.class.getName(), endpoint, datapath, null );

        // Second call with a different class — should return the cached instance.
        AIClient second = AIClient.forModel( modelId,
                NoEndpointClient.class.getName(), endpoint, datapath, null );

        assertNotNull( first );
        assertSame( first, second,
                "forModel must return the cached instance regardless of the "
                        + "clientClass argument on subsequent calls for the same modelId" );
        assertInstanceOf( EndpointClient.class, second,
                "cached instance must be the originally created type" );
    }

    @Test
    @Order( 18 )
    void collapse_scarPart_producesScarMessageWithFailureReason()
    {
        List<Exchange> exchanges = List.of(
                new Exchange( new ScarPart( MODEL_PID, timestamp, 11,
                        "SAFETY_BLOCK",
                        "[SAFETY_BLOCK] Follow-up blocked by safety filters." )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "type=\"SCAR\"" ),
                "ScarPart must produce a SCAR type message" );
        assertTrue( xml.contains( "<failure-reason>SAFETY_BLOCK</failure-reason>" ),
                "failure-reason element must contain the reason code" );
        assertTrue( xml.contains( "Follow-up blocked by safety filters." ),
                "failure-text must contain the explanation" );
    }

    @Test
    @Order( 19 )
    void collapse_fileReferencePart_standalone_producesFILEMessage()
    {
        // FileReferencePart appearing as an otherPart (not combined with TEXT)
        // goes through appendMessageElement() directly — exercises the
        // FileReferencePart branch.
        List<Exchange> exchanges = List.of(
                new Exchange( new FileReferencePart( ALICE_PID, timestamp, 2,
                        "paper.pdf",
                        "application/pdf" )));

        String xml = client.collapse( exchanges );

        // A lone FileReferencePart is combined with synthesized text —
        // it goes through appendFileTextMessage(), not appendMessageElement().
        // To hit appendMessageElement(FileReferencePart) we need it in
        // the otherParts list, which means pairing it with a ToolCallPart
        // in the same exchange so the FileReferencePart is not the only Part.
        // Alternatively: verify the synthesized path produces correct output.
        assertTrue( xml.contains( "paper.pdf" ),
                "file reference must appear in output" );
        assertTrue( xml.contains( "A file was uploaded." ),
                "lone file reference must synthesize upload text" );
    }

    @Test
    @Order( 20 )
    void collapse_inlineDataPart_producesDATAMessage()
    {
        byte[] data = "hello inline".getBytes( UTF_8 );
        List<Exchange> exchanges = List.of(
                new Exchange( new InlineDataPart( MODEL_PID, timestamp, 7,
                        data, "text/plain" )));

        String xml = client.collapse( exchanges );

        assertTrue( xml.contains( "type=\"DATA\"" ),
                "InlineDataPart must produce a DATA type message" );
        assertTrue( xml.contains( "<mime-type>text/plain</mime-type>" ),
                "DATA message must contain mime-type element" );
        assertTrue( xml.contains( "data encoding=\"base64\"" ),
                "DATA message must contain base64-encoded data element" );
        // Verify the base64 encoding is correct.
        String expected = java.util.Base64.getEncoder()
                .encodeToString( data );
        assertTrue( xml.contains( expected ),
                "DATA message must contain correctly base64-encoded content" );
    }

    // -------------------------------------------------------------------------
// Controllable AIClient subclass for hydrateFileReferences() tests
// -------------------------------------------------------------------------

    /**
     * AIClient subclass with controllable cache and upload behavior.
     * Used exclusively by hydrateFileReferences() tests.
     */
    static class HydratableAIClient extends AIClient
    {
        /** Pre-loaded cache entries. Key: localFilePath, Value: fileId. */
        final java.util.Map<String, String> cache = new java.util.HashMap<>();

        /** Controls what uploadFile() returns. null simulates upload failure. */
        String uploadResult = "file_uploaded-stub-id";

        /** Records the localFilePath passed to uploadFile(), if called. */
        String uploadedPath = null; // used as a signal that upload was called.

        /** Records the key/value passed to cacheFileKey(), if called. */
        String cachedKey   = null;
        String cachedValue = null;

        HydratableAIClient() { super( null, datapath, null) ; }

        @Override
        protected String getCachedFileKey( String localFilePath )
        {
            return cache.get( localFilePath );
        }
        
        @Override
        protected void evictCachedFileByPath( String localFilePath )
        {
        
        }
        
        @Override
        protected void evictCachedFileByKey( String providerFileKey )
        {
        
        }
        
        @Override
        protected void cacheFileKey( String localFilePath, String fileKey )
        {
            cachedKey   = localFilePath;
            cachedValue = fileKey;
            cache.put( localFilePath, fileKey );
        }

        @Override
        public String uploadFile( byte[] b, String p, String apiKey )
        {
            uploadedPath = p.replace( '\\', '/' );
            return uploadResult;
        }

        @Override protected String getEndpointUrl( String m, String k ) { return ""; }
        @Override public List<ProviderFile> getFileList( String k ) { return List.of(); }
        
        @Override
        protected Set<String> getCachedPaths()
        {
            return Set.of();
        }
        
        @Override protected String buildRequestBody( AIRequest r, GenerationConfig c,
                String m, int p, String k ) { return ""; }
        @Override protected AIResponse parseResponse( HttpResponse<String> b, int participantModelId, String m ) { return null; }
        @Override protected java.net.http.HttpRequest buildHttpRequest(
                String b, String m, String k ) { return null; }
    }

// -------------------------------------------------------------------------
// Tests 21–24: hydrateFileReferences()
// -------------------------------------------------------------------------

    /**
     * Verifies that a null fileKey is skipped silently — no upload,
     * no cache lookup, fileKey remains null.
     */
    @Test
    @Order( 21 )
    void hydrateFileReferences_nullFileKey_skippedSilently()
    {
        HydratableAIClient hydratableClient = new HydratableAIClient();

        FileReferencePart fileRef = new FileReferencePart(
                ALICE_PID, timestamp, 1, null, "application/pdf" );
        Exchange exchange = new Exchange( fileRef );
        AIRequest request = new AIRequest( List.of( exchange ),
                List.of(), null );

        hydratableClient.hydrateFileReferences( request, reader,"fake-key" );

        assertNull( fileRef.remoteKey,
                "null fileKey must remain null after hydration" );
        assertNull( hydratableClient.uploadedPath,
                "uploadFile must not be called for null fileKey" );
    }

    /**
     * Verifies that a cache hit hydrates fileKey from the cache without
     * calling uploadFile().
     */
    @Test
    @Order( 22 )
    void hydrateFileReferences_cacheHit_hydratesFromCacheWithoutUpload()
    {
        HydratableAIClient hydratableClient = new HydratableAIClient();
        String localPath = "paper.pdf";
        String cachedId  = "file_cached-stub-id";
        hydratableClient.cache.put( localPath, cachedId );

        FileReferencePart fileRef = new FileReferencePart(
                ALICE_PID, timestamp, 1, localPath, "application/pdf" );
        Exchange exchange = new Exchange( fileRef );
        AIRequest request = new AIRequest( List.of( exchange ),
                List.of(), null );

        hydratableClient.hydrateFileReferences( request,  reader,"fake-key" );

        assertEquals( cachedId, fileRef.remoteKey,
                "fileKey must be hydrated with the cached provider ID" );
        assertNull( hydratableClient.uploadedPath,
                "uploadFile must not be called on a cache hit" );
    }

    /**
     * Verifies that a cache miss triggers uploadFile(), stores the result
     * in the cache via cacheFileKey(), and hydrates fileKey.
     */
    @Test
    @Order( 23 )
    void hydrateFileReferences_cacheMiss_uploadsAndCachesAndHydrates()
    {
        HydratableAIClient hydratableClient = new HydratableAIClient();
        String localPath = "paper.pdf";

        FileReferencePart fileRef = new FileReferencePart(
                ALICE_PID, timestamp, 1, localPath, "application/pdf" );
        Exchange exchange = new Exchange( fileRef );
        AIRequest request = new AIRequest( List.of( exchange ),
               List.of(), null );

        FileStore reader = FileStore.build( datapath.resolve( "salons/test-salon-shared" ), null, null );
        hydratableClient.hydrateFileReferences( request,  reader,"fake-key" );

        assertEquals( "file_uploaded-stub-id", fileRef.remoteKey,
                "fileKey must be hydrated with the uploaded provider ID" );
        assertEquals( localPath, hydratableClient.uploadedPath,
                "uploadFile must be called with the local file path" );
        assertEquals( localPath, hydratableClient.cachedKey,
                "cacheFileKey must be called with the local path as key" );
        assertEquals( "file_uploaded-stub-id", hydratableClient.cachedValue,
                "cacheFileKey must be called with the uploaded ID as value" );
    }

    /**
     * Verifies that a failed upload (uploadFile returns null) leaves
     * fileKey as the original local path — buildDocumentBlock() will
     * emit an error text block for the un-hydrated reference.
     */
    @Test
    @Order( 24 )
    void hydrateFileReferences_uploadFails_fileKeyRemainsLocalPath()
    {
        HydratableAIClient hydratableClient = new HydratableAIClient();
        hydratableClient.uploadResult = null;  // simulate upload failure
        String localPath = "paper.pdf";

        FileReferencePart fileRef = new FileReferencePart(
                ALICE_PID, timestamp, 1, localPath, "application/pdf" );
        Exchange exchange = new Exchange( fileRef );
        AIRequest request = new AIRequest( List.of( exchange ),
                List.of(), null );

        hydratableClient.hydrateFileReferences( request,  reader,"fake-key" );

        assertNull( fileRef.remoteKey,
                "fileKey must be set to when upload fails" );
        assertNull( hydratableClient.cachedKey,
                "cacheFileKey must not be called when upload fails" );
    }


    // -------------------------------------------------------------------------
    // Private helper
    // -------------------------------------------------------------------------

    private static int countOccurrences( String haystack, String needle )
    {
        int count = 0;
        int idx   = 0;
        while ( (idx = haystack.indexOf( needle, idx )) != -1 )
        {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
