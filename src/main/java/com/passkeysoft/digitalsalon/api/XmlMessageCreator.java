package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Static helper class for producing provider-neutral XML representations of
 * conversation Exchanges.
 *
 * <p>These methods were extracted from {@link AIClient} to allow the same XML
 * serialization logic to be used by any class that needs to collapse a list of
 * Exchanges into a single narrative string — without requiring an AIClient
 * instance. All methods are static and purely functional: they take data in
 * and return strings out, with no instance state.</p>
 *
 * <p>The {@link ParticipantManager} parameter on methods that require participant
 * name resolution is a deliberate dependency: callers already hold a
 * ParticipantManager and passing it here avoids a redundant database
 * connection. A future refactor may replace this parameter with a narrower
 * name-resolution abstraction.</p>
 */
public class XmlMessageCreator
{
    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Produces a provider-neutral XML representation of a sequence of
     * Exchanges that cannot be passed directly to the target model as
     * native turns.
     *
     * <p>Called by {@code buildRequestBody()} implementations when a run
     * of non-target-model Exchanges has accumulated in the cache. The
     * returned string is injected as the text content of a single
     * user-role turn in the provider's native wire format.</p>
     *
     * <p>FILE and TEXT parts within the same Exchange are combined into a
     * single {@code <message type="TEXT">} element. Each file reference
     * appears as a {@code <file-name>} child element, followed by the
     * CDATA text body. If an Exchange has file references but no text,
     * a synthetic "A file was uploaded." text is used. File references
     * without an accompanying text part still produce a combined message
     * rather than a standalone FILE message.</p>
     *
     * <p>Subclasses of {@link AIClient} may bypass this method entirely and
     * produce a non-XML structure appropriate for their provider — see
     * {@code ChatCompletionsClient} for an example.</p>
     *
     * @param exchanges          the accumulated non-target Exchanges to collapse;
     *                           never null, never empty
     * @param participantManager used to resolve participantId to display name;
     *                           never null
     * @return a string containing the collapsed XML representation; never null
     */
    public static String collapseAndBridge( List<Exchange> exchanges,
            ParticipantManager participantManager )
    {
        StringBuilder xml = new StringBuilder();
        xml.append( "<conversation>\n" );

        for ( Exchange exchange : exchanges )
        {
            // --- Collect parts by type within this Exchange ---
            List<FileReferencePart> fileRefs   = new ArrayList<>();
            List<TextPart>          textParts   = new ArrayList<>();
            List<Part>              otherParts = new ArrayList<>();

            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart frp )
                    fileRefs.add( frp );
                else if (part instanceof AiResponsePart rp && rp.failureReason != null)
                {
                    otherParts.add( rp );
                }
                else if ( part instanceof TextPart tp )
                    textParts.add( tp );
                else
                    otherParts.add( part );
            }

            // --- Emit non FILE+TEXT parts ---
            for ( Part part : otherParts ) try
            {
                appendMessageElement( xml, part, participantManager );
            }
            catch ( SQLException ignore ) {}

            // --- Emit combined FILE+TEXT message if any file refs present ---
            if ( !fileRefs.isEmpty() )
            {
                // Use existing text if present; synthesize if not.
                String text = (!textParts.isEmpty() )
                              ? textParts.getFirst().text
                              : "A file was uploaded.";

                // Attribution comes from the text part if present,
                // otherwise from the first file ref part.
                Part attribution = (!textParts.isEmpty())
                                   ? textParts.getFirst()
                                   : fileRefs.getFirst();
                try
                {
                    appendFileTextMessage( xml, fileRefs, text, attribution, participantManager );
                }
                catch ( SQLException ignore ) {}
            }
            else if ( !textParts.isEmpty()) try
            {
                for (TextPart textPart : textParts )
                    // Plain text message — no file references in this Exchange.
                    appendMessageElement( xml, textPart, participantManager );
            }
            catch ( SQLException ignore ) {}
        }
        xml.append( "</conversation>" );
        return xml.toString();
    }

    /**
     * Formats a Part as a complete XML {@code <message>} element.
     *
     * <p>This is the canonical attribution format for all non-target
     * exchanges passed to a provider. The returned string is a complete
     * self-contained {@code <message>} element consistent with the
     * {@code <conversation>} schema produced by
     * {@link #collapseAndBridge(List, ParticipantManager)}.</p>
     *
     * <p>{@code ChatCompletionsClient} does not use this method — it overrides
     * the formatting entirely to produce the {@code [EV | timestamp | participant]}
     * prefix format instead of XML.</p>
     *
     * @param part               the Part to format; must not be null
     * @param participantManager used to resolve participantId to display name;
     *                           never null
     * @return a complete {@code <message>} element string
     */
    public static String formatAsMessage( Part part, ParticipantManager participantManager )
    {
        StringBuilder sb = new StringBuilder();
        try
        {
            appendMessageElement( sb, part, participantManager );
        }
        catch ( SQLException ignore ) {}
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Resolves a participantId to a display name via the ParticipantManager.
     * Returns {@code "mcp"} for participantId <= 0 or if the participant
     * record is not found.
     */
    private static String getParticipantName( Part part,
            ParticipantManager participantManager )
            throws SQLException
    {
        String displayName = "mcp";
        if ( part.participantId > 0 )
        {
            ParticipantRecord participant = participantManager.findParticipant( part.participantId );
            if ( null != participant )
                displayName = participant.participantName;
            else
                displayName = "unknown";
        }
        return displayName;
    }

    /**
     * Appends a combined file-and-text {@code <message>} element.
     * {@code <file-name>} children appear first (in encounter order),
     * followed by the CDATA text body.
     *
     * @param xml                the buffer to append to
     * @param fileRefs           the file reference parts to emit as {@code <file-name>} children
     * @param text               the text content for the CDATA body
     * @param attribution        the Part whose contributionId, participantId, and
     *                           timestamp are used for the message attributes
     * @param participantManager used to resolve participantId to display name
     */
    private static void appendFileTextMessage( StringBuilder          xml,
            List<FileReferencePart> fileRefs,
            String                  text,
            Part                    attribution,
            ParticipantManager      participantManager )
            throws SQLException
    {
        xml.append( "<message" )
                .append( " contribution=\"" ).append( attribution.contributionId ).append( "\"" )
                .append( " type=\"TEXT\"" )
                .append( " participant=\"" ).append( getParticipantName( attribution, participantManager ) ).append( "\"" )
                .append( " timestamp=\"" ).append( attribution.timestamp ).append( "\"" )
                .append( ">\n" );

        // File references first, text last.
        for ( FileReferencePart fileRef : fileRefs )
        {
            xml.append( "<file-reference>The following text references: ")
                    .append("<file-name>" )
                    .append( fileRef.localFilePath )
                    .append( "</file-name></file-reference>\n" );
        }

        xml.append( "<![CDATA[" ).append( text ).append( "]]>\n" );
        xml.append( "</message>\n" );
    }

    /**
     * Appends a single {@code <message>} element to the XML buffer for the
     * given Part. The element type and child elements are determined by the
     * runtime type of the Part.
     *
     * @param xml                the buffer to append to
     * @param part               the Part to render as a {@code <message>} element
     * @param participantManager used to resolve participantId to display name
     */
    private static void appendMessageElement( StringBuilder      xml,
            Part               part,
            ParticipantManager participantManager )
            throws SQLException
    {
        String type = messageType( part );
        xml.append( "<message" )
                .append( " contribution=\"" ).append( part.contributionId ).append( "\"" )
                .append( " type=\"" ).append( type ).append( "\"" )
                .append( " participant=\"" )
                .append( null == part.participantName || part.participantName.isBlank()
                        ? getParticipantName( part, participantManager )
                        : part.participantName )
                .append( "\"" )
                .append( " timestamp=\"" ).append( part.timestamp.toString() )
                .append( "\"" )
                .append( ">\n" );

        switch ( part )
        {
        case FileReferencePart fp ->
        {
            xml.append( "<filename>" )
                    .append( fp.localFilePath )
                    .append( "</filename>\n" );
            xml.append( " <mime-type>" ).append( fp.mimeType ).append( "</mime-type>\n" );
        }
        case InlineDataPart dp ->
        {
            xml.append( "<mime-type>" ).append( dp.mimeType ).append( "</mime-type>\n" );
            xml.append( "<data encoding=\"base64\"><![CDATA[" )
                    .append( java.util.Base64.getEncoder().encodeToString( dp.data ) )
                    .append( "]]></data>\n" );
        }
        case ToolCallPart tc ->
        {
            xml.append( "<tool-name>" ).append( tc.toolName ).append( "</tool-name>\n" );
            xml.append( "<tool-call-id>" ).append( tc.toolCallId ).append( "</tool-call-id>\n" );
            appendToolArguments( xml, tc.argumentsJson );
        }
        case ToolResultPart tr ->
        {
            xml.append( "<tool-name>" ).append( tr.toolName ).append( "</tool-name>\n" );
            xml.append( "<tool-call-id>" ).append( tr.toolCallId ).append( "</tool-call-id>\n" );
            xml.append( "<content><![CDATA[" ).append( tr.resultJson ).append( "]]></content>\n" );
        }
        case AiResponsePart rp ->
        {
            if (null == rp.failureReason || rp.failureReason.isBlank())
            {
                // not a failure message, treat it just like a text part
                xml.append( "<![CDATA[" ).append( rp.text ).append( "]]>\n" );
            }
            else
            {
                xml.append( "<failure-reason>" )
                        .append( rp.failureReason )
                        .append( "</failure-reason>\n" );
                if (rp.text != null)
                {
                    xml.append( "<failure-text><![CDATA[" )
                            .append( rp.text )
                            .append( "]]></failure-text>\n" );
                }
            }
        }
        case TextPart tp ->
                xml.append( "<![CDATA[" ).append( tp.text ).append( "]]>\n" );
        default -> {}
        }
        xml.append( "</message>\n" );
    }

    /**
     * Returns the XML message type string for the given Part.
     */
    private static String messageType( Part part )
    {
        if ( part instanceof FileReferencePart ) return "FILE";
        if ( part instanceof InlineDataPart )    return "DATA";
        if ( part instanceof ToolCallPart )      return "TOOL_CALL";
        if ( part instanceof ToolResultPart )    return "TOOL_RESULT";
        if ( part instanceof AiResponsePart tp )
        {
            if (tp.isGrounding())
                return "SEARCH_GROUNDING";
            return "AI_RESPONSE";
        }
        if ( part instanceof TextPart tp && tp.isGrounding()) return "SEARCH_GROUNDING";
        // default
        return "TEXT";
    }

    /**
     * Parses {@code argumentsJson} and appends individual
     * {@code <argument name="...">value</argument>} elements.
     * Falls back to a single {@code <argument>} element if parsing fails.
     */
    @SuppressWarnings( "unchecked" )
    private static void appendToolArguments( StringBuilder xml, String argumentsJson )
    {
        if ( argumentsJson == null || argumentsJson.isBlank() )
            return;
        try
        {
            Map<String, Object> args =
                    new ObjectMapper().readValue( argumentsJson, Map.class );
            // unwrap {"args":{...}} wrapper if present
            Object inner = args.get( "args" );
            if ( inner instanceof Map )
                args = (Map<String, Object>) inner;
            for ( Map.Entry<String, Object> entry : args.entrySet() )
            {
                xml.append( "<argument name=\"" )
                        .append( entry.getKey() )
                        .append( "\">" )
                        .append( entry.getValue() )
                        .append( "</argument>\n" );
            }
        }
        catch ( Exception e )
        {
            xml.append( "        <argument>" ).append( argumentsJson )
                    .append( "</argument>\n" );
        }
    }

    /**
     * Parses {@code argumentsJson} and appends individual
     * {@code <argument name="...">value</argument>} elements.
     * Falls back to a single {@code <argument>} element if parsing fails.
     * /
     @SuppressWarnings( "unchecked" )
     private void appendToolArguments( StringBuilder xml, String argumentsJson )
     {
     if ( argumentsJson == null || argumentsJson.isBlank() )
     return;
     try
     {
     java.util.Map<String, Object> args =
     MAPPER.readValue( argumentsJson, java.util.Map.class );
     // unwrap {"args":{...}} wrapper if present
     Object inner = args.get( "args" );
     if ( inner instanceof java.util.Map )
     args = (java.util.Map<String, Object>) inner;
     for ( java.util.Map.Entry<String, Object> entry : args.entrySet() )
     {
     xml.append( "        <argument name=\"" )
     .append( entry.getKey() )
     .append( "\">" )
     .append( entry.getValue() )
     .append( "</argument>\n" );
     }
     }
     catch ( Exception e )
     {
     xml.append( "        <argument>" ).append( argumentsJson )
     .append( "</argument>\n" );
     }
     }
     */

}