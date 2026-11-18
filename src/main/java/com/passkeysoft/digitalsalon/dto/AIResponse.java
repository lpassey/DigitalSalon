package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.api.AIClient;
import java.util.List;

/**
 * Canonical provider-neutral response from an LLM invocation.
 *
 * <p>AIResponse is the return type of {@link AIClient#send}. It captures
 * everything the coordination layer (MasterControlProgram) needs to persist
 * the result as one or more {@link com.passkeysoft.digitalsalon.persistence.ContributionRecord}s
 * and to determine next steps in the conversation flow.</p>
 *
 * <p>AIResponse is ephemeral — it is never persisted directly. Its fields
 * are extracted by MasterControlProgram and written to ContributionRecord
 * via the appropriate factory methods.</p>
 *
 * <p>Three response shapes are distinguished by field content:</p>
 * <ul>
 *   <li><strong>Text response:</strong> {@code responseText} is non-null,
 *       {@code toolCalls} is empty, {@code failureReason} is null.</li>
 *   <li><strong>Tool call response:</strong> {@code toolCalls} is non-empty,
 *       {@code responseText} may be null or contain a preamble.</li>
 *   <li><strong>Failure:</strong> {@code failureReason} is non-null.
 *       Use {@link #isFailure()} to check. MasterControlProgram must write
 *       a scar ContributionRecord for failure responses.</li>
 * </ul>
 *
 * <p>Provider reasoning state fields ({@code thoughtSignature},
 * {@code previousResponseId}) are populated when the provider returns them
 * and must be stored in ContributionRecord for round-tripping on the next
 * request to the same model.</p>
 *
 * <p>This is a deliberately minimal first implementation. Fields will be
 * added as empirical API testing reveals what providers actually return.
 * Do not over-specify before seeing real responses.</p>
 */
public class AIResponse
{
    // -------------------------------------------------------------------------
    // Response content
    // -------------------------------------------------------------------------

    /**
     * The model's natural language text response. Non-null for text responses.
     * May be null or a preamble for tool call responses.
     */
    public final String responseText;

    /*
     * A provider-neutral tool call requested by the model.
     * MasterControlProgram persists this as a ContributionRecord via
     * {@link com.passkeysoft.digitalsalon.persistence.ContributionManager#forToolCall}.
     */
    /** Provider-assigned unique ID for this tool call. */
    public final String toolCallId;

    /** The tool name the model wants to invoke. */
    public final String toolName;

    /** The invocation arguments as a JSON string. */
    public final String argumentsJson;

    // -------------------------------------------------------------------------
    // Provider reasoning state — round-tripped on next request
    // -------------------------------------------------------------------------

    /**
     * Opaque Gemini reasoning state blob. Null for non-Gemini providers
     * and for Gemini models that do not support extended thinking.
     * Must be stored in ContributionRecord and round-tripped to the
     * next request directed at the same Gemini model.
     */
    public final String thoughtSignature;

    /**
     * OpenAI Responses API chain pointer. Equivalent to Gemini responseId.
     * Must be stored in ContributionRecord and supplied to the next
     * OpenAI Responses API request in the same chain.
     */
    public final String responseId;

    // -------------------------------------------------------------------------
    // Token usage
    // -------------------------------------------------------------------------

    /** Number of input tokens consumed by this invocation. */
    public final int inputTokens;

    /** Number of output tokens produced by this invocation. */
    public final int outputTokens;

    /**
     * Number of tokens served from the provider's prompt cache.
     * Zero for providers that do not support prompt caching, or when
     * no tokens were cached.
     */
    public final int cachedTokens;

    // -------------------------------------------------------------------------
    // Failure fields
    // -------------------------------------------------------------------------

    /**
     * Failure reason code. Non-null only for failure responses.
     * Values mirror ContributionRecord failure reason codes:
     * NETWORK_ERROR, SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     * TOOL_FAILURE, STALE_FILE_ID, HTTP_ERROR_{statusCode}.
     *
     * <p>Use {@link #isFailure()} rather than null-checking this field
     * directly.</p>
     */
    public String failureReason;

    public void setToolFailure()
    {
        failureReason = "TOOL_" + failureReason;
    }

    /**
     * Provider's explanation of the failure. Non-null when
     * {@code failureReason} is non-null. Contains the raw provider
     * error body or a synthesized message.
     */
    public final String failureExplanation;

    /**
     * The participantId of the model that produced (or was targeted by)
     * this response. 0 is reserved for the Master Control Program
     */
    public final int modelParticipantId;

    public final String modelId;

    /**
     * Raw grounding metadata JSON string returned by the provider when
     * search grounding was active. Null when no grounding was performed.
     * Stored as a blob file by ContributionRecord — never persisted inline.
     */
    public String groundingMetadata = null;

    // -------------------------------------------------------------------------
    // Private constructor — use factory methods
    // -------------------------------------------------------------------------

    private AIResponse(
            int     modelParticipantId,
            String           modelId,
            String           responseText,
            String           thoughtSignature,
            String           responseId,
            int              inputTokens,
            int              outputTokens,
            int              cachedTokens,
            String           failureReason,
            String           failureExplanation,
            String toolCallId,
            String toolName,
            String argumentsJson
)
    {
        this.modelParticipantId = modelParticipantId;
        this.modelId            = modelId;
        this.responseText       = responseText;
        this.toolCallId         = toolCallId;
        this.toolName           = toolName;
        this.argumentsJson      = argumentsJson;
        this.thoughtSignature   = thoughtSignature;
        this.responseId         = responseId;
        this.inputTokens        = inputTokens;
        this.outputTokens       = outputTokens;
        this.cachedTokens       = cachedTokens;
        this.failureReason      = failureReason;
        this.failureExplanation = failureExplanation;
    }


    // -------------------------------------------------------------------------
    // Factory methods
    // -------------------------------------------------------------------------

    /**
     * Creates a successful text response.
     *
     * @param modelId           the participantId of the model that produced this response
     * @param responseText      the model's text output
     * @param thoughtSignature  Gemini reasoning state, or null
     * @param responseId OpenAI chain pointer, or null
     * @param inputTokens       input tokens consumed
     * @param outputTokens      output tokens produced
     * @param cachedTokens      tokens served from cache
     * @return a successful AIResponse
     */
    public static AIResponse forText(
          int modelParticipantId,
          String modelId,
          String responseText,
          String thoughtSignature,
          String responseId,
          int    inputTokens,
          int    outputTokens,
          int    cachedTokens )
    {
        return new AIResponse( modelParticipantId, modelId, responseText,
                thoughtSignature, responseId,
                inputTokens, outputTokens, cachedTokens,
                null, null, null, null, null );
    }

    /**
     * Creates a tool call response.
     *
     * @param modelId           the participantId of the model that produced this response
     * @param responseText      optional preamble text, or null
     * @param thoughtSignature  Gemini reasoning state, or null
     * @param responseId OpenAI chain pointer, or null
     * @param inputTokens       input tokens consumed
     * @param outputTokens      output tokens produced
     * @param cachedTokens      tokens served from cache
     * @return a tool call AIResponse
     */
    public static AIResponse forToolCalls(
            int modelParticipantId,
            String modelId,
            String toolCallId,
            String toolName,
            String argumentsJson,
            String responseText,
            String thoughtSignature,
            String responseId,
            int inputTokens,
            int outputTokens,
            int cachedTokens )
    {
        return new AIResponse( modelParticipantId, modelId, responseText,
                thoughtSignature, responseId,
                inputTokens, outputTokens, cachedTokens,
                null, null, toolCallId, toolName, argumentsJson );
    }

    /**
     * Creates a failure response. MasterControlProgram must persist a
     * scar ContributionRecord when it receives a failure AIResponse.
     *
     * @param modelId           the participantId of the model that was targeted
     * @param failureReason     the failure reason code
     * @param failureExplanation the provider's error explanation
     * @return a failure AIResponse
     */
    public static AIResponse forFailure(
            int modelParticipantId,
            String modelId,
            String failureReason,
            String failureExplanation,
            String responseId
    )
    {
        return new AIResponse( modelParticipantId, modelId, null, null,
                responseId,
                0, 0, 0,
                failureReason, failureExplanation, null, null, null );
    }


    // -------------------------------------------------------------------------
    // Convenience predicates
    // -------------------------------------------------------------------------

    /**
     * Returns true if this response represents a failure.
     * MasterControlProgram must write a scar for failure responses.
     *
     * @return true if failureReason is non-null
     */
    public boolean isFailure()
    {
        return failureReason != null;
    }

    /**
     * Returns true if this response contains one or more tool calls.
     *
     * @return true if toolCalls is non-empty
     */
    public boolean isToolCall()
    {
        return toolName != null && !toolName.isEmpty();
    }
 }
