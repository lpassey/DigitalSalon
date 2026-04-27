package com.passkeysoft.digitalsalon.dto;

import java.util.Collections;
import java.util.List;

/**
 * The complete semantic request body passed from
 * {@link com.passkeysoft.digitalsalon.core.ContributionManager} to an
 * {@link com.passkeysoft.digitalsalon.api.AIClient} subclass.
 *
 * <p>AIRequest is the contract between the coordination layer (core) and
 * the execution layer (api). It contains everything an LLM needs to generate
 * a response — no more, no less. It is provider-neutral: it contains no
 * model identifier, provider name, API key, endpoint, or transport metadata.
 * Those concerns belong to AIClient.</p>
 *
 * <p>AIRequest is ephemeral. It is constructed fresh for every LLM invocation
 * by {@code ContributionManager.buildRequest()} and discarded after the
 * AIClient returns its response. It is never persisted.</p>
 *
 * <p>Structure:</p>
 * <ul>
 *   <li>{@code systemInstruction} — the provider-neutral system prompt
 *       describing the LLM's role and behavioral constraints</li>
 *   <li>{@code exchanges} — the ordered conversation history as a list of
 *       {@link Exchange} objects, each containing one or more {@link Part}s
 *       with full attribution and timestamps</li>
 *   <li>{@code tools} — tool definitions available to the LLM</li>
 *   <li>{@code safetySettings} — provider safety filter configuration</li>
 *   <li>{@code outputConstraint} — desired response format</li>
 * </ul>
 *
 * <p>Note: GenerationConfig (temperature, topP, maxTokens) is deferred to
 * phase 2. Phase 1 uses provider defaults.</p>
 */
public class AIRequest
{
    /**
     * The provider-neutral system prompt. Sets the LLM's role and
     * behavioral constraints for this invocation. Applied to all
     * providers; AIClient subclasses map it to the appropriate
     * wire-format field (system parameter for Anthropic, system message
     * for OpenAI, systemInstruction for Gemini).
     */
    public final String systemInstruction;

    /**
     * The ordered conversation history for this request. Each Exchange
     * represents one participant's contribution, containing one or more
     * Parts with full attribution and timestamps. Order is strictly
     * chronological — the position in the list is the sequence.
     *
     * <p>Unmodifiable after construction.</p>
     */
    public final List<Exchange> exchanges;

    /**
     * Tool definitions available to the LLM for this request. Empty
     * list if no tools are available.
     *
     * <p>Unmodifiable after construction.</p>
     */
    public final List<ToolDefinition> tools;

    /**
     * Provider safety filter settings. Empty list uses provider defaults.
     * AIClient subclasses approximate or degrade settings as appropriate
     * for their provider.
     *
     * <p>Unmodifiable after construction.</p>
     */
    public final List<SafetySetting> safetySettings;

    /**
     * The desired output format for the response. Null uses the provider
     * default (plain text).
     */
    public final OutputConstraint outputConstraint;

    /**
     * Constructs a complete AIRequest.
     *
     * @param systemInstruction the system prompt
     * @param exchanges         the ordered conversation history
     * @param tools             available tool definitions
     * @param safetySettings    provider safety settings
     * @param outputConstraint  desired output format, or null for default
     */
    public AIRequest( String systemInstruction,
                      List<Exchange> exchanges,
                      List<ToolDefinition> tools,
                      List<SafetySetting> safetySettings,
                      OutputConstraint outputConstraint )
    {
        this.systemInstruction = systemInstruction;
        this.exchanges         = Collections.unmodifiableList( exchanges );
        this.tools             = Collections.unmodifiableList( tools );
        this.safetySettings    = Collections.unmodifiableList( safetySettings );
        this.outputConstraint  = outputConstraint;
    }

    /**
     * Validates the structural integrity of this AIRequest.
     *
     * <p>Checks that:</p>
     * <ul>
     *   <li>exchanges is non-null and non-empty</li>
     *   <li>the final Exchange contains at least one Part</li>
     *   <li>all ToolCallPart instances have a matching ToolResultPart
     *       in a subsequent Exchange (basic pair validation)</li>
     * </ul>
     *
     * @throws IllegalStateException if the AIRequest is structurally invalid
     */
    public void validate()
    {
        if ( exchanges == null || exchanges.isEmpty() )
        {
            throw new IllegalStateException(
                    "AIRequest must contain at least one Exchange." );
        }

        for ( Exchange exchange : exchanges )
        {
            if ( exchange.parts == null || exchange.parts.isEmpty() )
            {
                throw new IllegalStateException(
                        "Every Exchange must contain at least one Part." );
            }
        }

        // Verify that every ToolCallPart has a matching ToolResultPart
        java.util.Set<String> pendingToolCallIds = new java.util.HashSet<>();

        for ( Exchange exchange : exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof ToolCallPart toolCall )
                {
                    pendingToolCallIds.add( toolCall.toolCallId );
                }
                else if ( part instanceof ToolResultPart toolResult )
                {
                    pendingToolCallIds.remove( toolResult.toolCallId );
                }
            }
        }

        if ( !pendingToolCallIds.isEmpty() )
        {
            throw new IllegalStateException(
                    "AIRequest contains ToolCallPart(s) with no matching "
                    + "ToolResultPart: " + pendingToolCallIds );
        }
    }

    /**
     * Returns a rough estimate of the token count for this AIRequest.
     * Uses a simple heuristic of 4 characters per token for text content.
     * This is an approximation — actual token counts depend on the
     * provider's tokenizer.
     *
     * <p>Used for context window budget checks before sending the request.</p>
     *
     * @return estimated token count
     */
    public int estimateTokenCount()
    {
        int charCount = 0;

        if ( systemInstruction != null )
            charCount += systemInstruction.length();

        for ( Exchange exchange : exchanges )
        {
            for ( Part part : exchange.parts )
            {
                if ( part instanceof TextPart textPart )
                    charCount += textPart.text.length();
                else if ( part instanceof ToolCallPart toolCallPart )
                    charCount += toolCallPart.argumentsJson != null
                            ? toolCallPart.argumentsJson.length() : 0;
                else if ( part instanceof ToolResultPart toolResultPart )
                    charCount += toolResultPart.resultJson != null
                            ? toolResultPart.resultJson.length() : 0;
                else if ( part instanceof InlineDataPart inlineDataPart )
                    charCount += inlineDataPart.data != null
                            ? inlineDataPart.data.length : 0;
            }
        }

        // Rough heuristic: 4 characters per token
        return charCount / 4;
    }
}
