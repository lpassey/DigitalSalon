package com.passkeysoft.digitalsalon.dto;

/**
 * Specifies the desired output format for an AIRequest.
 *
 * <p>OutputConstraint instructs the LLM to produce output in a specific
 * format. For structured output, a JSON Schema is provided that the
 * response must conform to.</p>
 */
public class OutputConstraint
{
    /**
     * The desired output format.
     */
    public enum Format
    {
        /** Plain text response. No structural constraints. */
        TEXT,

        /** Response must be valid JSON, structure unconstrained. */
        JSON,

        /**
         * Response must conform to the JSON Schema provided in
         * {@link #schemaJson}.
         */
        STRUCTURED
    }

    /** The desired output format. */
    public final Format format;

    /**
     * The JSON Schema that the response must conform to.
     * Non-null only when {@code format} is {@link Format#STRUCTURED}.
     */
    public final String schemaJson;

    /**
     * Constructs an OutputConstraint for plain text or unstructured JSON.
     *
     * @param format the desired output format; must not be
     *               {@link Format#STRUCTURED}
     */
    public OutputConstraint( Format format )
    {
        if ( format == Format.STRUCTURED )
        {
            throw new IllegalArgumentException(
                    "Use OutputConstraint(Format.STRUCTURED, schemaJson) "
                    + "for structured output." );
        }
        this.format     = format;
        this.schemaJson = null;
    }

    /**
     * Constructs an OutputConstraint for structured output conforming to
     * the given JSON Schema.
     *
     * @param schemaJson the JSON Schema the response must conform to;
     *                   must not be null or blank
     */
    public OutputConstraint( String schemaJson )
    {
        if ( schemaJson == null || schemaJson.isBlank() )
        {
            throw new IllegalArgumentException(
                    "schemaJson must not be null or blank for "
                    + "structured output." );
        }
        this.format     = Format.STRUCTURED;
        this.schemaJson = schemaJson;
    }
}
