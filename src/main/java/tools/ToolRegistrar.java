package tools;

import com.passkeysoft.digitalsalon.dto.ToolDefinition;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolClassRecord;

import com.passkeysoft.digitalsalon.tool.McpToolInstance;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Command-line entry point that registers (or re-registers) one
 * {@link McpToolInstance} subclass's tools into {@code tool.db}.
 *
 * <p>Usage:</p>
 * <pre>
 *     java -cp DigitalSalon.jar:. tools.ToolRegistrar \
 *         &lt;fully.qualified.ClassName&gt; --data-dir=&lt;dir&gt; [--params=&lt;classparams&gt;]
 * </pre>
 *
 * <p>{@code className} is a required positional argument: it is the
 * fully qualified name of an {@link McpToolInstance} subclass with a
 * public no-arg constructor, typically residing in the {@code tools}
 * subdirectory. {@code --data-dir} is a required argument and identifies
 * where {@code tool.db} lives; it will be in same subdirectory identified by
 * the data-dir system property for the digitalsalon service. {@code --params}
 * is optional and defaults to {@code null}.</p>
 *
 */
public final class ToolRegistrar
{
    private ToolRegistrar()
    {
    }

    /**
     * Loads a class {@code forName(className)} extending {@link McpToolInstance}
     * via its no-arg constructor and registers its class metadata and every tool it
     * declares into the tools database.
     *
     * <p>This method first adds a row in the {@code tool_classes} table for the
     * class being registered, replacing any identically named tool, and deleting
     * any previously registered  {@link ToolDefinition}s</p>
     *
     * <p>{@link McpToolInstance#getTools()} returns a list of {@link ToolDefinition}s
     * for tools supported by the tool being registered. This method iterated the
     * list of {@link ToolDefinition}s using the {@link ToolDefinitionManager} to
     * persist a new row in the {@code tool_definitions} table. The {@code tool_definitions}
     * table has a unique constraint of the class record ID and the tool name,
     * meaning two classes can share a common tool name, but a single tool class
     * cannot have two tool definitions having the same name.</p>
     *
     * @param tdm       the {@link ToolDefinitionManager} used manage the tool definitions database
     * @param className the fully qualified name of the {@link McpToolInstance} subclass
     *                  to register
     * @param params    arbitrary parameters to assign to this class; examples may be
     *                  an apiKey, or a docker container. May be {@code null}
     *
     * @return the number of tools registered
     * @throws ReflectiveOperationException if the class cannot be loaded,
     *         has no no-arg constructor, or cannot be instantiated
     * @throws ClassCastException if the loaded class does not extend
     *         {@link McpToolInstance}
     * @throws SQLException if any database operation fails
     */
    static int register( ToolDefinitionManager tdm, String className, String params )
            throws ReflectiveOperationException, SQLException
    {
        Class<?> clazz = Class.forName( className );
        Object instance = clazz.getDeclaredConstructor().newInstance();
        McpToolInstance toolInstance = (McpToolInstance) instance;
        Connection connection = tdm.beginTransaction();

        try
        {
            ToolClassRecord classRecord = tdm.addToolClass( connection,
                    className,
                    toolInstance.getDisplayName(),
                    toolInstance.getDescription(),
                    params );

            tdm.removeToolsForClass( connection, classRecord.getRecordId() );

            List<ToolDefinition> tools = toolInstance.getTools();
            int registrations = 0;
            for (ToolDefinition tool : tools)
            {
                tool.classRecord = classRecord;
                int inserted = tdm.addToolDefinition( connection, tool );
                if (0 == inserted)
                {
                    // A duplicate declaration is a bug in the tool class: warn, keep the first.
                    System.out.println( className + " declares the tool name '"
                            + tool.toolName + "' more than once" );
                }
                else
                    registrations++;
            }
            connection.commit();
            return registrations;
        }
        catch ( SQLException | RuntimeException e )
        {
            System.out.println( "Registration rolled back: " + e.getMessage()
                    + ". No changes were written to the tools database" );
            connection.rollback();
            throw e;
        }
        finally
        {
            connection.close();
        }
    }


    private static void fail( String message )
    {
        System.out.println( "FATAL: " + message );
        System.exit( 1 );
    }

    public static void main( String[] args )
    {
//        String className = "tools.HitlTool";
//        String params = "src/main/resources/testdata";
//        String dataPathOverride = "src/main/resources/testdata";

        String className = null;
        String params = null;
        String dataPathOverride = null;

        for (String arg : args)
        {
            if (arg.startsWith( "--params=" ))          // optional
                params = arg.substring( "--params=".length() );
            else if (arg.startsWith( "--data-dir=" ))   // required
                dataPathOverride = arg.substring( "--data-dir=".length() );
            else if (arg.startsWith( "--" ))
                fail( "Unrecognized flag: " + arg );
            else if ( null == className )
                className = arg;
            else
                fail( "Unexpected extra positional argument: " + arg );
        }

        if (   null == className || className.isBlank()
            || null == dataPathOverride || dataPathOverride.isBlank())
        {
            fail( "Usage: java -cp DigitalSalon.jar tools.ToolRegistrar"
                    + " <fully.qualified.ClassName> --data-dir=<dir> [--params=<optional parameters>]" );
            return; // unreachable — fail() exits the JVM
        }

        Path programDataDirectory = Path.of( dataPathOverride );

        if (!Files.exists( programDataDirectory ))
        {
            fail( "Error while registering tools: unable to resolve data directory.");
        }
        else try
        {
            ToolDefinitionManager tdm = new ToolDefinitionManager(
                    programDataDirectory.toAbsolutePath() );
            int toolCount = register( tdm, className, params );
            System.out.println( "Registered " + className + " (" + toolCount + " tool"
                    + (1 == toolCount ? "" : "s") + ")" );
        }
        catch (ReflectiveOperationException e)
        {
            fail( "Could not load or instantiate " + className + ": " + e );
        }
        catch (ClassCastException e)
        {
            fail( className + " does not extend " + McpToolInstance.class.getName() );
        }
        catch (SQLException e)
        {
            fail( "Database error while registering " + className + ": " + e.getMessage() );
        }
        catch (Exception e)
        {
            fail( "Error while registering tools: " + e.getMessage() );
        }
    }
}
