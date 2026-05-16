package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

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
        TestableAIClient() { super(); }

        @Override
        protected String getEndpointUrl( String modelId, String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        public String uploadFile( Path localFilePath, String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        public List<ProviderFile> getFileList( String apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        protected String buildRequestBody( AIRequest        aiRequest,
                                           GenerationConfig generationConfig,
                                           String           modelId,
                                           String           apiKey )
        {
            throw new UnsupportedOperationException( "stub" );
        }

        @Override
        protected AIResponse parseResponse( String rawResponseBody,
                                            String modelId )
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
    static final String BOB   = "bob-bergman";
    static final String MCP   = "mcp";
    static final String MODEL = "gemini-2.5-flash";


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
                 new Exchange( new TextPart( ALICE, timestamp, 1, "Hello." )));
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
                new Exchange( new TextPart( ALICE, timestamp, 42, "Does section 3 hold?" )));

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
                new Exchange( new TextPart( ALICE, timestamp, 1, "Does section 3 hold?" )));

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
                        new FileReferencePart( ALICE, timestamp, 1, "/salon/paper.pdf", "application/pdf" , "paper.pdf" ),
                        new TextPart( ALICE, timestamp, 1, "Please review section 4." ))));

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
                        new FileReferencePart( ALICE, timestamp, 1, "/salon/paper.pdf", "application/pdf" , "paper.pdf" ),
                        new TextPart( ALICE, timestamp, 1, "Please review section 4." ))));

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
                        new FileReferencePart( ALICE, timestamp, 1, "/salon/paper.pdf","application/pdf", "paper.pdf" ),
                        new FileReferencePart( ALICE, timestamp, 1, "/salon/appendix.pdf", "application/pdf", "appendix.pdf" ),
                        new TextPart( ALICE, timestamp, 1, "Compare these two documents." ))));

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
                        new FileReferencePart( ALICE, timestamp, 1, "/salon/paper.pdf", "application/pdf" , "paper.pdf" )));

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
                new Exchange( List.of( new ToolCallPart( MODEL, timestamp, 5, "tc-001", "ReadFile",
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
                new Exchange( new ToolResultPart( MCP, timestamp, 6, "ReadFile", "tc-001",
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
                new Exchange( new ToolCallPart( MODEL, timestamp, 5, "ReadFile", "tc-001",
                        "{\"path\":\"appendix.pdf\"}"  )),
                new Exchange( new ToolResultPart( MCP, timestamp, 6, "ReadFile", "tc-001",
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
                new Exchange( new TextPart( ALICE, timestamp, 1, "First message." )),
                new Exchange( new TextPart( BOB, timestamp,   2, "Second message." )),
                new Exchange( new TextPart( ALICE, timestamp, 3, "Third message." )));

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
                new Exchange( new TextPart( ALICE, timestamp,1, "Please review." )),
                new Exchange( List.of(
                        new FileReferencePart( ALICE, timestamp, 2, "/salon/paper.pdf", "application/pdf" , "paper.pdf" ),
                        new TextPart( ALICE, timestamp, 2, "Here is the paper." ))),
                new Exchange( new ToolCallPart( MODEL, timestamp, 3, "ReadFile", "tc-002",
                        "{\"path\":\"paper.pdf\"}" )),
                new Exchange( new ToolResultPart( MCP, timestamp, 4, "ReadFile", "tc-002",
                        "File contents...", false )));

        String xml = client.collapse( exchanges );

        assertEquals( 4, countOccurrences( xml, "<message " ),
                "Mixed exchanges must produce correct message count" );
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
