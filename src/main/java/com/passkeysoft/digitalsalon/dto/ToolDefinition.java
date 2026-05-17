package com.passkeysoft.digitalsalon.dto;

import java.util.List;
import java.util.Map;

/**
 * Defines a tool available to the LLM during a request.
 *
 * <p>ToolDefinition describes a callable function that the LLM may invoke.
 * The schema is expressed as a JSON string conforming to the JSON Schema
 * specification, which all three providers (Anthropic, OpenAI, Gemini)
 * accept in compatible but not identical forms. AIClient subclasses are
 * responsible for translating the schemaJson into their provider's
 * required format.</p>
 */
public class ToolDefinition
{
    /**
     * Provider-neutral schema for a tool's input parameters. Maps directly to
     * Gemini's {@code parameters} and Anthropic's {@code input_schema} wire
     * format fields. AIClient subclasses serialize this to their provider's
     * required field name.
     *
     * <p>The top-level {@code InputSchema} always has {@code type = "object"}
     * and a non-null {@code properties} map. Leaf parameter descriptors have
     * a scalar {@code type} (e.g. {@code "string"}), a {@code description},
     * and null {@code properties} and {@code required}.</p>
     */
    public static class InputSchema
    {
        public static class ParameterDescriptor
        {
            public final String type;
            public final String description;
            
            public ParameterDescriptor( String type, String description )
            {
                this.type        = type;
                this.description = description;
            }
        }
        /** The JSON Schema type. {@code "object"} at the top level;
         *  {@code "string"}, {@code "integer"}, etc. for leaf parameters. */
        public final String type;
        
        /** Descriptions of each accepted parameter. Null for leaf parameters. */
        public final Map<String, ParameterDescriptor> parameters;
        
        /** Names of required parameters. can contain only keys from the parameters map (non-exclusive) */
        public final List<String> required;
        
        /**  parameters has the name of the parameter and the type and description **/
        public InputSchema( String                   type,
                Map<String, ParameterDescriptor> parameters,
                List<String>             required
        )
        {
            this.type        = type;
            this.parameters  = parameters;
            this.required    = required;
        }
    }
    /** The name of the tool as the LLM will refer to it. */
    public final String name;

    /**
     * A human-readable description of what the tool does and when to
     * use it. Quality of this description directly affects the LLM's
     * ability to invoke the tool correctly.
     */
    public final String description;

    /**
     * The input schema for this tool as a JSON Schema string. Describes
     * the parameters the tool accepts, their types, and which are required.
     */
    public final InputSchema arguments;

    /**
     * Constructs a ToolDefinition with the given name, description,
     * and input schema.
     *
     * @param name        the tool name
     * @param description a description of the tool's purpose and usage
     * @param arguments An object containing a map of all the parameters associated with this tool
     */
    public ToolDefinition( String name,
                           String description,
                           InputSchema arguments )
    {
        this.name        = name;
        this.description = description;
        this.arguments  = arguments;
    }
}
