package com.passkeysoft.digitalsalon.dto;

/**
 * A provider safety setting for an AIRequest.
 *
 * <p>SafetySetting controls how a provider's content safety filters are
 * applied to a request. The category and threshold values are expressed
 * as strings to accommodate the differing taxonomies across providers.
 * AIClient subclasses map these strings to their provider's specific
 * safety category and threshold enumerations.</p>
 *
 * <p>Anthropic and OpenAI have limited direct equivalents to Gemini's
 * explicit safety settings. AIClient subclasses approximate or degrade
 * these settings as appropriate for their provider.</p>
 */
public class SafetySetting
{
    /**
     * The safety category to configure, e.g. {@code "HARM_CATEGORY_HARASSMENT"},
     * {@code "HARM_CATEGORY_HATE_SPEECH"}.
     */
    public final String category;

    /**
     * The blocking threshold for the category, e.g.
     * {@code "BLOCK_MEDIUM_AND_ABOVE"}, {@code "BLOCK_ONLY_HIGH"},
     * {@code "BLOCK_NONE"}.
     */
    public final String threshold;

    /**
     * Constructs a SafetySetting with the given category and threshold.
     *
     * @param category  the safety category to configure
     * @param threshold the blocking threshold for the category
     */
    public SafetySetting( String category, String threshold )
    {
        this.category  = category;
        this.threshold = threshold;
    }
}
