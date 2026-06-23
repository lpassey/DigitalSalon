package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.ParticipantRecord;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Static helper class for producing provider-neutral Markdown representations of
 * conversation Exchanges, intended for OpenAI‑compatible models (ChatGPT, DeepSeek, OpenRouter).
 *
 * <p>These methods are the Markdown counterpart to {@link XmlMessageCreator}.
 * All logic is identical, but the output format is Markdown instead of XML.
 * The Markdown format is more token‑efficient and more naturally readable
 * by the model, which improves comprehension and reduces verbosity.</p>
 *
 * <p>Each Exchange is rendered as a sequence of Markdown elements:
 * <ul>
 *   <li>A header with the participant name, timestamp, and any model/files metadata</li>
 *   <li>The message content (plain text, with Markdown preserved)</li>
 *   <li>Tool calls and results are shown as code blocks with labels</li>
 *   <li>File references are listed as inline links or references</li>
 * </ul>
 * </p>
 *
 * <p>All methods are static and purely functional. The {@link ParticipantManager}
 * is passed explicitly to resolve participant names without additional database
 * connections.</p>
 *
 * @see XmlMessageCreator
 */
public class MarkdownMessageCreator
{
    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    
    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------
    
    /**
     * Produces a Markdown representation of a sequence of Exchanges that cannot
     * be passed directly to the target model as native turns.
     *
     * <p>Called by {@code buildRequestBody()} implementations when a run of
     * non-target Exchanges has accumulated. The returned string is injected as
     * the text content of a single user‑role turn.</p>
     *
     * <p>FILE and TEXT parts within the same Exchange are combined into a
     * single block. File references are listed as a bullet list or inline,
     * followed by the text.</p>
     *
     * @param exchanges          the accumulated non-target Exchanges to collapse;
     *                           never null, never empty
     * @param participantManager used to resolve participantId to display name;
     *                           never null
     * @return a string containing the collapsed Markdown representation; never null
     */
    public static String collapseAndBridge( List<Exchange> exchanges,
            ParticipantManager participantManager )
    {
        StringBuilder md = new StringBuilder();
        md.append( "## Conversation Transcript\n\n" );
        
        for ( Exchange exchange : exchanges )
        {
            // --- Collect parts by type within this Exchange ---
            List<FileReferencePart> fileRefs = new ArrayList<>();
            TextPart textPart = null;
            List<Part> otherParts = new ArrayList<>();
            
            for ( Part part : exchange.parts )
            {
                if ( part instanceof FileReferencePart frp )
                    fileRefs.add( frp );
                else if ( part instanceof AiResponsePart rp && rp.failureReason != null )
                    otherParts.add( rp );
                else if ( part instanceof TextPart tp )
                    textPart = tp;
                else
                    otherParts.add( part );
            }
            
            // --- Emit non FILE+TEXT parts ---
            for ( Part part : otherParts )
            {
                try
                {
                    appendMessageElement( md, part, participantManager );
                }
                catch ( SQLException ignore ) {}
            }
            
            // --- Emit combined FILE+TEXT block if any file refs present ---
            if ( !fileRefs.isEmpty() )
            {
                String text = (textPart != null) ? textPart.text : "A file was uploaded.";
                Part attribution = (textPart != null) ? textPart : fileRefs.getFirst();
                try
                {
                    appendFileTextMessage( md, fileRefs, text, attribution, participantManager );
                }
                catch ( SQLException ignore ) {}
            }
            else if ( textPart != null )
            {
                try
                {
                    appendMessageElement( md, textPart, participantManager );
                }
                catch ( SQLException ignore ) {}
            }
        }
        return md.toString();
    }
    
    /**
     * Formats a single Part as a complete Markdown block.
     *
     * <p>This is the canonical attribution format for all non-target exchanges.
     * The returned string is a self‑contained Markdown block consistent with
     * the format produced by {@link #collapseAndBridge(List, ParticipantManager)}.</p>
     *
     * @param part               the Part to format; must not be null
     * @param participantManager used to resolve participantId to display name;
     *                           never null
     * @return a complete Markdown block string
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
     * Returns {@code "System"} for participantId {@code 0} or if the participant
     * record is not found.
     */
    private static String getParticipantName( Part part,
            ParticipantManager participantManager )
            throws SQLException
    {
        String displayName = "System";
        if ( part.participantId > 0 )
        {
            ParticipantRecord participant = participantManager.findParticipant( part.participantId );
            if ( participant != null )
                displayName = participant.displayName;
        }
        return displayName;
    }
    
    /**
     * Formats a timestamp as HH:MM:SS.
     */
    private static String formatTimestamp( Instant timestamp )
    {
        return TIME_FORMATTER.format( timestamp );
    }
    
    /**
     * Appends a combined file‑and‑text message block.
     * File references are shown as a bullet list, followed by the text.
     */
    private static void appendFileTextMessage( StringBuilder          md,
            List<FileReferencePart> fileRefs,
            String                 text,
            Part                   attribution,
            ParticipantManager     participantManager )
            throws SQLException
    {
        String name = getParticipantName( attribution, participantManager );
        String time = formatTimestamp( attribution.timestamp );
        
        md.append( "### " ).append( name ).append( " — " ).append( time ).append( "\n\n" );
        
        // File references
        if ( !fileRefs.isEmpty() )
        {
            md.append( "**Referenced files:**\n" );
            for ( FileReferencePart fileRef : fileRefs )
            {
                md.append( "- `" ).append( fileRef.localFilePath ).append( "`" );
                if ( fileRef.mimeType != null && !fileRef.mimeType.isBlank() )
                    md.append( " (*" ).append( fileRef.mimeType ).append( "*)" );
                md.append( "\n" );
            }
            md.append( "\n" );
        }
        
        // Text body
        md.append( text ).append( "\n\n" );
    }
    
    /**
     * Appends a single message block to the Markdown buffer for the given Part.
     * The block structure depends on the runtime type of the Part.
     */
    private static void appendMessageElement( StringBuilder      md,
            Part               part,
            ParticipantManager participantManager )
            throws SQLException
    {
        String name = getParticipantName( part, participantManager );
        String time = formatTimestamp( part.timestamp );
        
        md.append( "### " ).append( name ).append( " — " ).append( time ).append( "\n\n" );
        
        switch ( part )
        {
        case FileReferencePart fp ->
        {
            md.append( "**Uploaded file:** `" )
                    .append( fp.localFilePath ).append( "`" );
            if ( fp.mimeType != null && !fp.mimeType.isBlank() )
                md.append( " (*" ).append( fp.mimeType ).append( "*)" );
            md.append( "\n\n" );
        }
        
        case InlineDataPart dp ->
        {
            md.append( "**Inline data:** *" ).append( dp.mimeType ).append( "* " )
                    .append( "(base64‑encoded, " ).append( dp.data.length ).append( " bytes)\n\n" );
            // Optionally, show a truncated preview
            String preview = java.util.Base64.getEncoder().encodeToString( dp.data );
            if ( preview.length() > 120 )
                preview = preview.substring( 0, 120 ) + "…";
            md.append( "```\n" ).append( preview ).append( "\n```\n\n" );
        }
        
        case ToolCallPart tc ->
        {
            md.append( "**Tool call:** `" ).append( tc.toolName ).append( "`" );
            if ( tc.toolCallId != null && !tc.toolCallId.isBlank() )
                md.append( " (ID: `" ).append( tc.toolCallId ).append( "`)" );
            md.append( "\n\n" );
            appendToolArguments( md, tc.argumentsJson );
        }
        
        case ToolResultPart tr ->
        {
            md.append( "**Tool result:** `" ).append( tr.toolName ).append( "`" );
            if ( tr.toolCallId != null && !tr.toolCallId.isBlank() )
                md.append( " (ID: `" ).append( tr.toolCallId ).append( "`)" );
            md.append( "\n\n" );
            md.append( "```json\n" )
                    .append( tr.resultJson )
                    .append( "\n```\n\n" );
        }
        
        case AiResponsePart rp ->
        {
            if ( rp.failureReason == null || rp.failureReason.isBlank() )
            {
                // Normal AI response
                md.append( rp.text != null ? rp.text : "" ).append( "\n\n" );
            }
            else
            {
                // Failure message
                md.append( "**⚠️ Failure:** `" ).append( rp.failureReason ).append( "`\n\n" );
                if ( rp.text != null && !rp.text.isBlank() )
                    md.append( rp.text ).append( "\n\n" );
            }
        }
        
        case TextPart tp ->
        {
            md.append( tp.text != null ? tp.text : "" ).append( "\n\n" );
        }
        
        default -> {}
        }
    }
    
    /**
     * Appends tool arguments as a Markdown code block (JSON).
     * Unwraps the common {@code {"args":{...}}} wrapper if present.
     */
    @SuppressWarnings( "unchecked" )
    private static void appendToolArguments( StringBuilder md, String argumentsJson )
    {
        if ( argumentsJson == null || argumentsJson.isBlank() )
        {
            md.append( "_(no arguments)_\n\n" );
            return;
        }
        
        try
        {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> args = mapper.readValue( argumentsJson, Map.class );
            // Unwrap {"args":{...}} wrapper if present
            Object inner = args.get( "args" );
            if ( inner instanceof Map )
                args = (Map<String, Object>) inner;
            
            // Pretty‑print the unwrapped arguments
            String pretty = mapper.writerWithDefaultPrettyPrinter().writeValueAsString( args );
            md.append( "```json\n" ).append( pretty ).append( "\n```\n\n" );
        }
        catch ( Exception e )
        {
            // Fallback: just show the raw JSON
            md.append( "```json\n" ).append( argumentsJson ).append( "\n```\n\n" );
        }
    }
}