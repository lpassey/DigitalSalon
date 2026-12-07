package com.passkeysoft.digitalsalon.dto;

/**
 * Token usage statistics for an LLM invocation.
 *
 * <p>TokenUsage is populated from the provider's response and persisted
 * as provenance fields on the resulting Contribution. It is used for
 * cost tracking and context window management.</p>
 */
public class TokenUsage
{
    /** Number of input tokens consumed in the request. */
    public final int inputTokens;

    /** Number of output tokens produced in the response. */
    public final int outputTokens;

    /**
     * Number of input tokens served from the provider's prompt cache.
     * Non-zero only when prompt caching is active (Anthropic).
     */
    public final int cachedTokens;

    /**
     * Constructs a TokenUsage record with the given token counts.
     *
     * @param inputTokens  number of input tokens consumed
     * @param outputTokens number of output tokens produced
     * @param cachedTokens number of tokens served from cache
     */
    public TokenUsage( int inputTokens,
                       int outputTokens,
                       int cachedTokens )
    {
        this.inputTokens  = inputTokens;
        this.outputTokens = outputTokens;
        this.cachedTokens = cachedTokens;
    }

    /**
     * Returns the total tokens consumed by this invocation, excluding
     * cached tokens (which are billed at a reduced rate).
     *
     * @return inputTokens + outputTokens
     */
    public int totalTokens()
    {
        return inputTokens + outputTokens;
    }
}
