package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.Exchange;
import com.passkeysoft.digitalsalon.dto.Part;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/**
 * DeepSeek-specific AIClient that uses Markdown for collapsed history.
 *
 * <p>DeepSeek prefers Markdown over the "barred" plain-text format used by
 * ChatGPT. This class overrides {@link #collapseAndBridge(List)} and
 * {@link #formatAsMessage(Part)} to delegate to {@link MarkdownMessageCreator}.</p>
 *
 * <p>All other behavior (wire format, error handling, file operations) is
 * inherited from {@link ChatCompletionsClient}.</p>
 */
public class DeepSeekClient extends ChatCompletionsClient
{
    // =========================================================================
    // Constructor
    // =========================================================================
    
    public DeepSeekClient( HttpClient httpClient, Path programDataDirectory,
            String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );
    }
    
    // =========================================================================
    // Overrides: collapseAndBridge() and formatAsMessage()
    // =========================================================================
    
    /**
     * Produces a Markdown transcript of non-target Exchanges using
     * {@link MarkdownMessageCreator}.
     *
     * <p>DeepSeek prefers Markdown over the barred plain-text format used by
     * ChatGPT. This override provides that preference.</p>
     *
     * @param exchanges the accumulated non-target Exchanges
     * @return a Markdown-formatted transcript string
     */
    @Override
    protected String collapseAndBridge( List<Exchange> exchanges )
    {
        try
        {
            return MarkdownMessageCreator.collapseAndBridge( exchanges,
                    new ParticipantManager( programDataDirectory ) );
        }
        catch ( SQLException e )
        {
            return "";
        }
    }
    
    /**
     * Formats a single Part as a Markdown block using
     * {@link MarkdownMessageCreator}.
     *
     * @param part the Part to format
     * @return a Markdown-formatted string
     */
    @Override
    protected String formatAsMessage( Part part )
    {
        try
        {
            return MarkdownMessageCreator.formatAsMessage( part,
                    new ParticipantManager( programDataDirectory ) );
        }
        catch ( SQLException e )
        {
            return "";
        }
    }
}