package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.api.AIClient;
import java.util.List;

/**
 * Provider-neutral generation parameters for an LLM invocation.
 *
 * <p>GenerationConfig is the complement to {@link AIRequest}: AIRequest carries
 * conversation semantics (what the model sees), GenerationConfig carries
 * execution policy (how the model should behave). Together they constitute
 * the complete input to {@link AIClient#send}.</p>
 *
 * <p>GenerationConfig is provider-neutral. Each {@link AIClient} subclass
 * maps its fields to the provider's wire-format parameter names and ignores
 * fields the provider does not support. All fields are nullable — null means
 * "use the provider default" for that parameter.</p>
 *
 * <p>GenerationConfig is constructed by MasterControlProgram. Each
 * {@link AIClient} subclass carries hardcoded defaults that apply when
 * MasterControlProgram does not supply an override. Overridden configurations
 * are versioned and timestamped in {@code generation_config.db} (deferred to
 * phase 2) so that any response can be correlated with the configuration that
 * produced it.</p>
 *
 * <h2>Field groupings</h2>
 * <ul>
 *   <li><strong>Output length:</strong> {@code maxOutputTokens} — required
 *       by Anthropic, strongly recommended for all providers.</li>
 *   <li><strong>Sampling:</strong> {@code temperature}, {@code topP},
 *       {@code topK}, {@code stopSequences}, {@code seed}.</li>
 *   <li><strong>OpenAI-specific sampling:</strong> {@code presencePenalty},
 *       {@code frequencyPenalty} — ignored by Gemini and Anthropic.</li>
 *   <li><strong>Reasoning:</strong> {@code reasoningConfig} — maps to
 *       Anthropic {@code thinking}, Gemini {@code thinkingConfig}, OpenAI
 *       {@code reasoning_effort}.</li>
 *   <li><strong>Tool policy:</strong> {@code toolChoice} — controls whether
 *       the model must use a tool, may use a tool, or must not use tools.</li>
 * </ul>
 *
 * <p>Prompt caching configuration (Anthropic {@code cache_control}, Gemini
 * {@code cachedContent}, OpenAI {@code prompt_cache_key}) is deferred to
 * phase 2.</p>
 */
public class GenerationConfig
{
    // -------------------------------------------------------------------------
    // Tool choice policy
    // -------------------------------------------------------------------------

    /**
     * Provider-neutral tool invocation policy. Maps to:
     * <ul>
     *   <li>Anthropic: {@code tool_choice.type}</li>
     *   <li>Gemini: {@code toolConfig.functionCallingConfig.mode}</li>
     *   <li>OpenAI: {@code tool_choice}</li>
     * </ul>
     */
    public enum ToolChoice
    {
        /**
         * The model decides whether to use a tool. Provider default.
         * All providers support this.
         */
        AUTO,

        /**
         * The model must use at least one tool. Maps to Anthropic
         * {@code any}, Gemini {@code ANY}, OpenAI {@code required}.
         */
        ANY,

        /**
         * The model must not use tools. All providers support this.
         */
        NONE,

        /**
         * The model must use the specific tool named in
         * {@link GenerationConfig#toolChoiceName}. Not supported by all
         * providers — AIClient subclasses degrade to AUTO if unsupported.
         */
        SPECIFIC
    }

    /**
     * Reasoning effort levels. Maps to:
     * <ul>
     *   <li>Anthropic {@code thinking.budget_tokens} / {@code output_config.effort}</li>
     *   <li>Gemini {@code thinkingConfig.thinkingBudget} /
     *       {@code thinkingConfig.thinkingLevel}</li>
     *   <li>OpenAI {@code reasoning_effort}</li>
     * </ul>
     */
    public enum ReasoningEffort
    {
        /** Minimal reasoning. Fastest and cheapest. */
        MINIMAL,
        /** Low reasoning. */
        LOW,
        /** Medium reasoning. A balanced default. */
        MEDIUM,
        /** High reasoning. */
        HIGH,
        /** Maximum reasoning. Slowest and most expensive. */
        MAX
    }


    // -------------------------------------------------------------------------
    // Fields — all nullable (null = use provider default)
    // -------------------------------------------------------------------------

    /**
     * Maximum number of output tokens the model may generate. Required by
     * Anthropic (requests will be rejected without it). Strongly recommended
     * for all providers to avoid runaway costs.
     *
     * <p>Maps to: Anthropic {@code max_tokens}, Gemini
     * {@code generationConfig.maxOutputTokens}, OpenAI
     * {@code max_completion_tokens}.</p>
     */
    public final Integer maxOutputTokens;

    /**
     * Sampling temperature. Higher values produce more varied output;
     * lower values produce more deterministic output. Typically 0.0–1.0,
     * though some providers allow up to 2.0.
     *
     * <p>Maps to: all providers' {@code temperature} field.</p>
     */
    public final Double temperature;

    /**
     * Nucleus sampling parameter. The model considers only the top tokens
     * whose cumulative probability mass exceeds this value. Null uses the
     * provider default.
     *
     * <p>Maps to: all providers' {@code top_p} / {@code topP} field.</p>
     */
    public final Double topP;

    /**
     * Top-K sampling parameter. The model considers only the top K tokens
     * at each step. Supported by Anthropic and Gemini; not available on
     * OpenAI Chat Completions. OpenAiClient ignores this field.
     *
     * <p>Maps to: Anthropic {@code top_k}, Gemini
     * {@code generationConfig.topK}.</p>
     */
    public final Integer topK;

    /**
     * Stop sequences. The model stops generating when it produces any of
     * these strings. Null or empty uses the provider default (no explicit
     * stop sequences).
     *
     * <p>Maps to: Anthropic {@code stop_sequences}, Gemini
     * {@code generationConfig.stopSequences}, OpenAI {@code stop}.</p>
     */
    public final List<String> stopSequences;

    /**
     * Random seed for reproducible sampling. Supported by Gemini and
     * OpenAI; not supported by Anthropic (AnthropicClient ignores this
     * field).
     *
     * <p>Maps to: Gemini {@code generationConfig.seed}, OpenAI
     * {@code seed}.</p>
     */
    public final Integer seed;

    /**
     * Presence penalty. Discourages the model from repeating topics it
     * has already covered. OpenAI-specific. GeminiClient and
     * AnthropicClient ignore this field.
     *
     * <p>Maps to: OpenAI {@code presence_penalty}.</p>
     */
    public final Double presencePenalty;

    /**
     * Frequency penalty. Discourages repetition of tokens that have
     * already appeared frequently in the output. OpenAI-specific.
     * GeminiClient and AnthropicClient ignore this field.
     *
     * <p>Maps to: OpenAI {@code frequency_penalty}.</p>
     */
    public final Double frequencyPenalty;

    /**
     * Reasoning effort level. Controls how much extended thinking the
     * model applies. Null disables extended thinking (uses provider
     * default inference mode).
     *
     * <p>Maps to: Anthropic {@code thinking.budget_tokens} /
     * {@code output_config.effort}, Gemini
     * {@code thinkingConfig.thinkingBudget} /
     * {@code thinkingConfig.thinkingLevel}, OpenAI
     * {@code reasoning_effort}.</p>
     */
    public final ReasoningEffort reasoningEffort;

    /**
     * Optional reasoning token budget. When non-null, overrides the
     * token allocation implied by {@link #reasoningEffort}. Supported
     * by Anthropic ({@code thinking.budget_tokens}) and Gemini
     * ({@code thinkingConfig.thinkingBudget}). OpenAiClient maps effort
     * levels to named strings and ignores this field.
     */
    public final Integer reasoningBudgetTokens;

    /**
     * Tool invocation policy. Null defaults to {@link ToolChoice#AUTO}.
     */
    public final ToolChoice toolChoice;

    /**
     * The specific tool name the model must use when {@link #toolChoice}
     * is {@link ToolChoice#SPECIFIC}. Ignored for all other tool choice
     * values.
     */
    public final String toolChoiceName;


    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Full constructor. Use the {@link Builder} for readable construction.
     */
    private GenerationConfig( Integer         maxOutputTokens,
                               Double          temperature,
                               Double          topP,
                               Integer         topK,
                               List<String>    stopSequences,
                               Integer         seed,
                               Double          presencePenalty,
                               Double          frequencyPenalty,
                               ReasoningEffort reasoningEffort,
                               Integer         reasoningBudgetTokens,
                               ToolChoice      toolChoice,
                               String          toolChoiceName )
    {
        this.maxOutputTokens      = maxOutputTokens;
        this.temperature          = temperature;
        this.topP                 = topP;
        this.topK                 = topK;
        this.stopSequences        = stopSequences != null
                                    ? List.copyOf( stopSequences )
                                    : null;
        this.seed                 = seed;
        this.presencePenalty      = presencePenalty;
        this.frequencyPenalty     = frequencyPenalty;
        this.reasoningEffort      = reasoningEffort;
        this.reasoningBudgetTokens = reasoningBudgetTokens;
        this.toolChoice           = toolChoice;
        this.toolChoiceName       = toolChoiceName;
    }


    // -------------------------------------------------------------------------
    // Builder
    // -------------------------------------------------------------------------

    /**
     * Returns a new Builder for constructing a GenerationConfig.
     *
     * @return a new Builder
     */
    public static Builder builder()
    {
        return new Builder();
    }

    /**
     * Builder for {@link GenerationConfig}. All fields default to null
     * (use provider defaults).
     */
    public static class Builder
    {
        private Integer         maxOutputTokens;
        private Double          temperature;
        private Double          topP;
        private Integer         topK;
        private List<String>    stopSequences;
        private Integer         seed;
        private Double          presencePenalty;
        private Double          frequencyPenalty;
        private ReasoningEffort reasoningEffort;
        private Integer         reasoningBudgetTokens;
        private ToolChoice      toolChoice;
        private String          toolChoiceName;

        private Builder() {}

        public Builder maxOutputTokens( int value )
        {
            this.maxOutputTokens = value;
            return this;
        }

        public Builder temperature( double value )
        {
            this.temperature = value;
            return this;
        }

        public Builder topP( double value )
        {
            this.topP = value;
            return this;
        }

        public Builder topK( int value )
        {
            this.topK = value;
            return this;
        }

        public Builder stopSequences( List<String> sequences )
        {
            this.stopSequences = sequences;
            return this;
        }

        public Builder seed( int value )
        {
            this.seed = value;
            return this;
        }

        public Builder presencePenalty( double value )
        {
            this.presencePenalty = value;
            return this;
        }

        public Builder frequencyPenalty( double value )
        {
            this.frequencyPenalty = value;
            return this;
        }

        public Builder reasoningEffort( ReasoningEffort effort )
        {
            this.reasoningEffort = effort;
            return this;
        }

        public Builder reasoningBudgetTokens( int tokens )
        {
            this.reasoningBudgetTokens = tokens;
            return this;
        }

        public Builder toolChoice( ToolChoice choice )
        {
            this.toolChoice = choice;
            return this;
        }

        public Builder toolChoiceName( String name )
        {
            this.toolChoiceName = name;
            return this;
        }

        public GenerationConfig build()
        {
            return new GenerationConfig(
                    maxOutputTokens, temperature, topP, topK,
                    stopSequences, seed, presencePenalty, frequencyPenalty,
                    reasoningEffort, reasoningBudgetTokens,
                    toolChoice, toolChoiceName );
        }
    }


    // -------------------------------------------------------------------------
    // Sensible default configs
    // -------------------------------------------------------------------------

    /**
     * Returns a minimal GenerationConfig with only maxOutputTokens set.
     * Suitable as a phase 1 default for any provider.
     *
     * @param maxOutputTokens the token limit
     * @return a GenerationConfig with maxOutputTokens set and all other
     *         fields null (provider defaults)
     */
    public static GenerationConfig withMaxTokens( int maxOutputTokens )
    {
        return builder().maxOutputTokens( maxOutputTokens ).build();
    }
}
