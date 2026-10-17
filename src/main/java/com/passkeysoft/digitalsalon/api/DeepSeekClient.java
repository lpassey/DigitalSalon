package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AIResponsePair;
import com.passkeysoft.digitalsalon.dto.AiResponsePart;
import com.passkeysoft.digitalsalon.dto.Exchange;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.Part;
import com.passkeysoft.digitalsalon.dto.TextPart;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;

import com.passkeysoft.digitalsalon.svn.FileStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.passkeysoft.digitalsalon.api.ClaudeClient.ClaudeBlock.text;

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

    private static final String INIT_PROMPT =
            "Review the system instruction you have been given. " +
                    "Acknowledge the constraints and identify which you " +
                    "expect to be hardest to follow consistently.";

    private void ensureInitExchange( AIRequest aiRequest, String apiKey, String model,
            int modelParticipantId, List<String> systemInstructions )
    {
        // Serialize system instructions as Anthropic text blocks.
        if (null == systemInstructions || systemInstructions.isEmpty())
        {
            return;
        }
        String instructions = String.join( "\n\n", systemInstructions );
        try
        {
            String requestBody = """                    
                    {
                      "model": "%s",
                      "max_tokens": 1024,
                      "messages": [
                        {"role":"system", "content":%s},
                        {"role": "user", "content": %s}
                      ],
                      "temperature": 0.2
                    
                    }
                    """.formatted(
                    model,
                    MAPPER.writeValueAsString( instructions ),
                    MAPPER.writeValueAsString( INIT_PROMPT ) );

            HttpRequest request = HttpRequest.newBuilder()
                    .uri( URI.create( getEndpointUrl( model, "" ) ) )
                    .header( "Content-Type", "application/json" )
                    .header( "x-api-key", apiKey )
                    .POST( HttpRequest.BodyPublishers.ofString( requestBody ) )
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString() );

            List<AIResponsePair> aiResponse = parseResponse( response, modelParticipantId,
                    model, null, requestBody );
            AIResponse assistant = aiResponse.getFirst().assistantTurn;
            if (!assistant.responseText.isBlank())
            {
                Part p = new AiResponsePart( modelParticipantId, model, Instant.now(),
                        0, assistant.responseText,
                        modelParticipantId, null, assistant.responseId, null );
                Exchange e = new Exchange( p, modelParticipantId );
                aiRequest.exchanges.addFirst( e );

                // Got the initialization string, add two turns to the beginning of aiRequest
                p = new TextPart(
                        0, "MCP",
                        Instant.now(),
                        0,
                        INIT_PROMPT );
                e = new Exchange( p, modelParticipantId );
                aiRequest.exchanges.addFirst( e );
            }
        }
        catch (Exception e)
        {
            // Non-fatal — proceed without priming exchange.
        }
    }

    // forces an initialization message at the beginning, similar to Claude.
    @Override
    protected String buildRequestBody( AIRequest aiRequest,
            GenerationConfig generationConfig,
            String           modelId,
            int              modelParticipantId,
            String           apiKey,
            FileStore        fileStore )
    {

        if (null == generationConfig.systemInstructions)
            generationConfig.systemInstructions = new ArrayList<>();
        /* special for deepseek, because it can't be trusted to follow system instructions. */
        ensureInitExchange( aiRequest,
            apiKey, modelId, modelParticipantId, generationConfig.systemInstructions );
        return super.buildRequestBody( aiRequest, generationConfig, modelId,
                modelParticipantId, apiKey, fileStore );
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
    // @Override
    protected String collapseAndBridgex( List<Exchange> exchanges )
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
//    @Override
    protected String formatAsMessagex( Part part )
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