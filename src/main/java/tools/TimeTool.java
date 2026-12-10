package tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.passkeysoft.digitalsalon.dto.ToolDefinition;

import com.passkeysoft.digitalsalon.tool.McpToolInstance;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Ported from the official MCP reference "time" server
 * (modelcontextprotocol/servers, src/time) to the {@link McpToolInstance}
 * contract. Two tools, both pure computation over {@code java.time} — no
 * filesystem, network, or persistent state, so {@code sandbox} is unused
 * and the class trivially satisfies the statelessness requirement on
 * {@link McpToolInstance}.
 */
public class TimeTool extends McpToolInstance
{
    @Override
    public String getDisplayName()
    {
        return "Time";
    }

    @Override
    public String getDescription()
    {
        return "Gets the current time in a timezone and converts a clock time between timezones.";
    }

    private static final DateTimeFormatter TIME_ONLY = DateTimeFormatter.ofPattern( "HH:mm" );

    public static String getCurrentTimeInputSchema = """
            {
              "type": "object",
              "properties": {
                "timezone": {
                  "type": "string",
                  "description": "IANA timezone name (e.g. 'America/New_York', 'Europe/London', 'UTC')."
                }
              },
              "required": [ "timezone" ]
            }
            """;

    public static String convertTimeInputSchema = """
            {
              "type": "object",
              "properties": {
                "source_timezone": {
                  "type": "string",
                  "description": "IANA timezone name the given time is expressed in."
                },
                "time": {
                  "type": "string",
                  "description": "Time to convert, in 24-hour HH:MM format (e.g. '14:30')."
                },
                "target_timezone": {
                  "type": "string",
                  "description": "IANA timezone name to convert the time into."
                }
              },
              "required": [ "source_timezone", "time", "target_timezone" ]
            }
            """;

    @Override
    public List<ToolDefinition> getTools()
    {
        // classRecord is left null here; the registration process assigns
        // it after this class's row has been inserted into tool_classes.

        // isJit=true: "the current time" is only meaningful for the turn
        // that asked for it — carrying a stale value forward would mislead
        // rather than help, the same reasoning FileAccessTool applies to
        // read_file.
        ToolDefinition getCurrentTime = new ToolDefinition(
                null, -1,
                "get_current_time", "Get current time",
                "Get the current date and time in a specific IANA timezone.",
                getCurrentTimeInputSchema, null, 0, false
        );

        // isJit=false: a conversion result depends only on its own
        // arguments, not on when it's read back, so there's nothing stale
        // about it surviving into later turns.
        ToolDefinition convertTime = new ToolDefinition(
                null, -1,
                "convert_time", "Convert from TZ",
                "Convert a clock time from one IANA timezone to another.",
                convertTimeInputSchema, null, 0, false
        );

        return List.of( getCurrentTime, convertTime );
    }

    @Override
    public String execute( String toolName, String arguments, Path salonPath, String sandbox )
    {
        JsonNode root;

        try
        {
            root = JSON.readTree( arguments );
        }
        catch (JsonProcessingException e)
        {
            return toErrorResult( "Unable to parse the parameter string:\n: " + arguments );
        }

        return switch (toolName)
        {
            case "get_current_time" -> getCurrentTime( root );
            case "convert_time" -> convertTime( root );
            default -> toErrorResult( toolName + " is not a valid tool." );
        };
    }

    private String getCurrentTime( JsonNode arguments )
    {
        String timezone;
        try
        {
            timezone = extractStringProperty( arguments, "timezone" );
        }
        catch (ParseException e)
        {
            return toErrorResult( "Unable to find the parameter \"timezone\"" );
        }

        ZoneId zone;
        try
        {
            zone = ZoneId.of( timezone );
        }
        catch (DateTimeException e)
        {
            return toErrorResult( "Unknown timezone: " + timezone );
        }

        ZonedDateTime now = ZonedDateTime.now( zone );
        boolean isDst = zone.getRules().isDaylightSavings( now.toInstant() );

        ObjectNode result = JSON.createObjectNode();
        result.put( "timezone", timezone );
        result.put( "datetime", now.format( DateTimeFormatter.ISO_OFFSET_DATE_TIME ) );
        result.put( "is_dst", isDst );
        return toJsonResult( false, result );
//        return serialize( result );
    }

    private String convertTime( JsonNode arguments )
    {
        String sourceTz, timeText, targetTz;
        try
        {
            sourceTz = extractStringProperty( arguments, "source_timezone" );
            timeText = extractStringProperty( arguments, "time" );
            targetTz = extractStringProperty( arguments, "target_timezone" );
        }
        catch (ParseException e)
        {
            return toErrorResult( "Unable to find the parameters \"source_timezone\", \"time\", "
                    + "and \"target_timezone\"" );
        }

        ZoneId sourceZone;
        ZoneId targetZone;
        try
        {
            sourceZone = ZoneId.of( sourceTz );
            targetZone = ZoneId.of( targetTz );
        }
        catch (DateTimeException e)
        {
            return toErrorResult( "Unknown timezone: " + e.getMessage() );
        }

        LocalTime time;
        try
        {
            time = LocalTime.parse( timeText, TIME_ONLY );
        }
        catch (DateTimeParseException e)
        {
            return toErrorResult( "\"time\" must be in 24-hour HH:MM format, e.g. \"14:30\": " + timeText );
        }

        // "Today" in the source zone is the only sensible reference date for
        // a bare time-of-day conversion — the reference server makes the
        // same assumption.
        ZonedDateTime sourceDateTime = LocalDate.now( sourceZone ).atTime( time ).atZone( sourceZone );
        ZonedDateTime targetDateTime = sourceDateTime.withZoneSameInstant( targetZone );

        int offsetDiffSeconds =
                targetZone.getRules().getOffset( sourceDateTime.toInstant() ).getTotalSeconds()
              - sourceZone.getRules().getOffset( sourceDateTime.toInstant() ).getTotalSeconds();
        String diffSign = offsetDiffSeconds < 0 ? "-" : "+";
        int absDiffSeconds = Math.abs( offsetDiffSeconds );
        String timeDifference = String.format( "%s%d:%02d",
                diffSign, absDiffSeconds / 3600, (absDiffSeconds % 3600) / 60 );

        ObjectNode source = JSON.createObjectNode();
        source.put( "timezone", sourceTz );
        source.put( "datetime", sourceDateTime.format( DateTimeFormatter.ISO_OFFSET_DATE_TIME ) );

        ObjectNode target = JSON.createObjectNode();
        target.put( "timezone", targetTz );
        target.put( "datetime", targetDateTime.format( DateTimeFormatter.ISO_OFFSET_DATE_TIME ) );

        ObjectNode result = JSON.createObjectNode();
        result.set( "source", source );
        result.set( "target", target );
        result.put( "time_difference", timeDifference );
        return toJsonResult( false, result );
//        return serialize( result );
    }

    /* *
     * Serializes a result {@link ObjectNode} to a JSON string and wraps it
     * as the text of a single MCP content block, matching how
     * {@code FileAccessTool.readFile}/{@code writeFile} report their
     * results — not the raw, unwrapped JSON that
     * {@code FileAccessTool.getFileMetadata} returns, which is an
     * inconsistency in that class rather than a second valid convention.
     *
     * @param result the object to serialize
     * @return the wrapped JSON result string
     */
//    private String serialize( ObjectNode result )
//    {
//        try
//        {
//            return toJsonResult( JSON.writeValueAsString( result ), false );
//        }
//        catch (JsonProcessingException e)
//        {
//            // result contains only strings and booleans; serialization
//            // cannot actually fail here. Kept as a safety net rather than
//            // an unchecked wrapper so execute()'s return type stays String
//            // in every path.
//            return toErrorResult( "Failed to serialize result." );
//        }
//    }
}
