package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.api.AIClient;

import java.util.ArrayList;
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
     * The provider-neutral system prompt. Sets the LLM's role and
     * behavioral constraints for this invocation. Applied to all
     * providers; AIClient subclasses map it to the appropriate
     * wire-format field (system parameter for Anthropic, system message
     * for OpenAI, systemInstruction for Gemini).
     */
    public List<String> systemInstructions;
    
    public final List<ToolDefinition> tools;
    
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
     *
     * Structural delimiters — useful when the model is generating formatted output and you want to
     * stop at a section boundary:
     *
     * "\n\n" — stop at a blank line; useful for single-paragraph responses
     * "###" — stop at a markdown header; useful for structured documents
     *
     * Role markers — useful in few-shot prompting where the prompt alternates between labeled roles
     * and you don't want the model to generate the next turn:
     *
     * "Human:", "User:", "Assistant:" — classic chat format markers
     *
     * Custom sentinels — useful when the system prompt instructs the model to use a specific
     * terminator to signal completion:
     *
     * "</response>", "[END]", "[DONE]" — explicit end markers
     *
     * Code generation:
     *
     * "```" — stop after a code block closes
     *
     * For the Digital Salon specifically the most plausible use case is the terminator field
     * already present on ModelEndpointConfig in the reference Gemini app — a per-model configured
     * stop sequence that signals the model has finished its contribution to the conversation.
     * That suggests stop sequences in the Salon context are model-configuration concerns rather
     * than per-invocation concerns, and the MCP should populate stopSequences from the model's
     * configuration rather than hardcoding them in GenerationConfig defaults.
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
    
    public final boolean useWebSearch;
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
                               boolean         useWebSearch,
                               ToolChoice      toolChoice,
                               String          toolChoiceName,
                               List<String> systemInstructions,
                               List<ToolDefinition> tools
    )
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
        this.useWebSearch         = useWebSearch;
        this.toolChoice           = toolChoice;
        this.toolChoiceName       = toolChoiceName;
        this.systemInstructions   = systemInstructions;
        this.tools = ( null != tools && !tools.isEmpty() )
                     ? List.copyOf( tools ) : null;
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
        private Integer         maxOutputTokens = 8192;

        /**
         * Mutually exclusive with topP and topK on Anthropic
         */
        private Double          temperature = 1.0;

        /**
         *  At each token generation step the model ranks all possible next tokens by probability.
         *  topP sets a cumulative probability threshold — the model only considers the smallest
         *  set of tokens whose probabilities sum to at least that value. So topP=0.95 means the
         *  model considers only the tokens that together account for 95% of the probability mass,
         *  ignoring the long tail of unlikely tokens. Lower values make output more focused and
         *  deterministic; higher values allow more variety.
         **/
        private Double          topP = null;

        /**
         *  at each step the model only considers the top K most probable tokens, regardless of
         *  their actual probability values. topK=40 means never consider more than 40 candidates at
         *  any step. It's a hard cutoff where topP is a soft one. The two are often used together
         *  -- topK first narrows the candidates, then topP further filters from those.
         */
        private Integer         topK = null;

        private List<String>    stopSequences = null;
        private Integer         seed = null;    // Sets the starting point for the random number generator used during sampling.

        /**
         * OpenAI - Applies a flat penalty to any token that has appeared at least once in the
         * output so far, regardless of how many times. Encourages the model to introduce new topics
         * and vocabulary. Range is typically -2.0 to 2.0. Positive values discourage repetition;
         * negative values encourage it. 0.0 means no effect.
         */
        private Double          presencePenalty = null;

        /**
         * OpenAI - Applies a penalty proportional to how many times a token has already appeared.
         * The more a token has been used, the harder it is to use again. Same range as presence
         * penalty. More aggressive than presence penalty for genuinely repetitive output.
         *
         * In practice for conversational use both are left at 0.0 — the model's training already
         * handles reasonable variety. They become useful when generating long-form content where
         * the model tends to circle back to the same phrases.
         */
        private Double          frequencyPenalty = null;

        /**
         * Our ReasoningEffort enum has MINIMAL, LOW, MEDIUM, HIGH, MAX. Mapping to provider concepts:
         *
         * Anthropic: maps to thinking.budget_tokens. Plausible token budgets: MINIMAL=1024,
         * LOW=2048, MEDIUM=8192, HIGH=16384, MAX=32000. Anthropic's minimum is 1024.
         * Gemini: maps to thinkingConfig.thinkingBudget. Same rough scale applies.
         * OpenAI reasoning models: maps to named strings — LOW="low", MEDIUM="medium", HIGH="high".
         * MINIMAL degrades to LOW, MAX degrades to HIGH since OpenAI only has three levels.
         */
        private ReasoningEffort reasoningEffort = null;

        /**
         * reasoningBudgetTokens is the explicit token count override that supersedes what
         * reasoningEffort implies. It's only meaningful when reasoningEffort is non-null.
         *
         * Plausible values are bounded by:
         *
         * Lower bound: Anthropic's minimum is 1024. Below that the API rejects the request. Gemini
         * has a similar floor around 1024. So 1024 is the practical minimum for any provider.
         *
         * Upper bound: Bounded by maxOutputTokens — reasoning tokens count against the output token
         * budget. For Claude Sonnet 4 the thinking budget can go up to 32000. For Gemini 2.5 Flash
         * the documented maximum thinking budget is 24576. So 32000 is a reasonable upper bound
         * that works across providers.
         *
         * Practical values:
         *
         * Light reasoning tasks: 1024 — 4096
         * Standard reasoning tasks: 4096 — 10000
         * Complex multi-step reasoning: 10000 — 20000
         * Maximum effort: 20000 — 32000
         *
         * One important constraint for Anthropic: reasoningBudgetTokens must be less than
         * maxOutputTokens. So if maxOutputTokens is 8192, the reasoning budget should be no more
         * than around 7000 to leave room for the actual response text. ClaudeClient should enforce
         * this and reduce the budget if necessary rather than letting the API reject the request.
         */
        private Integer         reasoningBudgetTokens;
        private boolean         useWebSearch = false;
        private ToolChoice      toolChoice = ToolChoice.NONE;
        private String          toolChoiceName = null;
        List<String> systemInstructions = new ArrayList<>();
        List<ToolDefinition> tools = new ArrayList<>();
        
        private Builder() {}
        
        public Builder instruction( String instruction )
        {
            if (null != instruction && !instruction.isBlank())
                systemInstructions.add( instruction );
            return this;
        }
        
        public Builder tool( ToolDefinition tool )
        {
            if (null != tool )
            {
                tools.add( tool );
                toolChoice = ToolChoice.AUTO;
            }
            return this;
        }
        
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

        public Builder useWebSearch( boolean useIt )
        {
            useWebSearch = useIt;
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
                    reasoningEffort, reasoningBudgetTokens, useWebSearch,
                    toolChoice, toolChoiceName, systemInstructions, tools );
        }
    }
}
