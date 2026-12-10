package com.passkeysoft.digitalsalon.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Minimal JSON Schema conformance checker, hand-rolled against Jackson's
 * JsonNode rather than pulling in a full JSON Schema library. Covers type,
 * required, enum, properties/items (recursive), and the common numeric/
 * string/array constraints.
 *
 * <p>Deliberately does NOT support $ref/$defs, oneOf/allOf/anyOf/not, or
 * if/then/else — full JSON Schema resolution is real complexity this
 * project doesn't need, since Anthropic already forbids oneOf/allOf/anyOf
 * at the top level and Gemini can't reliably handle $ref or anyOf either.
 * A tool schema relying on any of those constructs will not be validated
 * correctly here; author schemas without them.</p>
 */
public class SchemaValidator
{
    private SchemaValidator() {}   // static utility, never instantiated

    public static List<String> validate( JsonNode schema, JsonNode instance )
    {
        List<String> violations = new ArrayList<>();
        validateNode( schema, instance, "$", violations );
        return violations;
    }

    private static void validateNode( JsonNode schema, JsonNode instance,
            String path, List<String> violations )
    {
        if ( null == schema || schema.isMissingNode() )
            return;

        JsonNode typeNode = schema.get( "type" );
        if ( null != typeNode && !matchesType( instance, typeNode.asText() ) )
        {
            violations.add( path + ": expected type " + typeNode.asText()
                    + " but got " + instance.getNodeType() );
            return;   // further checks assume the type already matched
        }

        JsonNode enumNode = schema.get( "enum" );
        if ( null != enumNode && enumNode.isArray() )
        {
            boolean matched = false;
            for ( JsonNode allowed : enumNode )
                if (allowed.equals( instance ))
                {
                    matched = true;
                    break;
                }
            if ( !matched )
                violations.add( path + ": value not in enum " + enumNode );
        }

        if ( instance.isObject() )
            validateObject( schema, instance, path, violations );

        if ( instance.isArray() )
            validateArray( schema, instance, path, violations );

        if ( instance.isTextual() )
            validateString( schema, instance, path, violations );

        if ( instance.isNumber() )
            validateNumber( schema, instance, path, violations );
    }

    private static void validateObject( JsonNode schema, JsonNode instance,
            String path, List<String> violations )
    {
        JsonNode requiredNode = schema.get( "required" );
        if ( null != requiredNode && requiredNode.isArray() )
            for ( JsonNode requiredField : requiredNode )
                if ( !instance.has( requiredField.asText() ) )
                    violations.add( path + ": missing required property \""
                            + requiredField.asText() + "\"" );

        JsonNode propertiesNode = schema.get( "properties" );
        if ( null != propertiesNode && propertiesNode.isObject() )
        {
            Iterator<String> fieldNames = instance.fieldNames();
            while ( fieldNames.hasNext() )
            {
                String   fieldName   = fieldNames.next();
                JsonNode fieldSchema = propertiesNode.get( fieldName );
                if ( null != fieldSchema )
                    validateNode( fieldSchema, instance.get( fieldName ),
                            path + "." + fieldName, violations );
            }
        }
    }

    private static void validateArray( JsonNode schema, JsonNode instance,
            String path, List<String> violations )
    {
        JsonNode itemsSchema = schema.get( "items" );
        if ( null != itemsSchema )
            for ( int i = 0; i < instance.size(); i++ )
                validateNode( itemsSchema, instance.get( i ),
                        path + "[" + i + "]", violations );

        JsonNode minItems = schema.get( "minItems" );
        if ( null != minItems && instance.size() < minItems.asInt() )
            violations.add( path + ": has " + instance.size()
                    + " items, minItems is " + minItems.asInt() );

        JsonNode maxItems = schema.get( "maxItems" );
        if ( null != maxItems && instance.size() > maxItems.asInt() )
            violations.add( path + ": has " + instance.size()
                    + " items, maxItems is " + maxItems.asInt() );

        JsonNode uniqueItems = schema.get( "uniqueItems" );
        if ( null != uniqueItems && uniqueItems.asBoolean() )
        {
            Set<JsonNode> seen = new HashSet<>();
            for ( JsonNode item : instance )
                if ( !seen.add( item ) )
                    violations.add( path + ": duplicate item " + item
                            + " but uniqueItems is true" );
        }
    }

    private static void validateString( JsonNode schema, JsonNode instance,
            String path, List<String> violations )
    {
        String text = instance.asText();

        JsonNode minLength = schema.get( "minLength" );
        if ( null != minLength && text.length() < minLength.asInt() )
            violations.add( path + ": length " + text.length()
                    + " below minLength " + minLength.asInt() );

        JsonNode maxLength = schema.get( "maxLength" );
        if ( null != maxLength && text.length() > maxLength.asInt() )
            violations.add( path + ": length " + text.length()
                    + " above maxLength " + maxLength.asInt() );

        JsonNode patternNode = schema.get( "pattern" );
        if ( null != patternNode
                && !Pattern.matches( patternNode.asText(), text ) )
            violations.add( path + ": value \"" + text
                    + "\" does not match pattern " + patternNode.asText() );
    }

    private static void validateNumber( JsonNode schema, JsonNode instance,
            String path, List<String> violations )
    {
        double value = instance.asDouble();

        JsonNode minimum = schema.get( "minimum" );
        if ( null != minimum && value < minimum.asDouble() )
            violations.add( path + ": " + value + " below minimum "
                    + minimum.asDouble() );

        JsonNode maximum = schema.get( "maximum" );
        if ( null != maximum && value > maximum.asDouble() )
            violations.add( path + ": " + value + " above maximum "
                    + maximum.asDouble() );

        JsonNode exclusiveMinimum = schema.get( "exclusiveMinimum" );
        if ( null != exclusiveMinimum && value <= exclusiveMinimum.asDouble() )
            violations.add( path + ": " + value
                    + " not above exclusiveMinimum "
                    + exclusiveMinimum.asDouble() );

        JsonNode exclusiveMaximum = schema.get( "exclusiveMaximum" );
        if ( null != exclusiveMaximum && value >= exclusiveMaximum.asDouble() )
            violations.add( path + ": " + value
                    + " not below exclusiveMaximum "
                    + exclusiveMaximum.asDouble() );
    }

    private static boolean matchesType( JsonNode instance, String type )
    {
        return switch ( type )
        {
            case "string"  -> instance.isTextual();
            case "number"  -> instance.isNumber();
            case "integer" -> instance.isIntegralNumber();
            case "boolean" -> instance.isBoolean();
            case "array"   -> instance.isArray();
            case "object"  -> instance.isObject();
            case "null"    -> instance.isNull();
            default        -> true;   // unknown type keyword — don't reject
        };
    }
}