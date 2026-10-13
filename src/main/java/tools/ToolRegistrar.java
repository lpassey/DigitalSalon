package tools;

import com.passkeysoft.digitalsalon.dto.ToolDefinition;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolClassRecord;

import com.passkeysoft.digitalsalon.tool.McpToolInstance;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;

import static com.passkeysoft.digitalsalon.core.DigitalSalon.openPropertiesStream;

/**
 * Command-line entry point that registers (or re-registers) one
 * {@link McpToolInstance} subclass's tools into {@code tool.db}.
 *
 * <p>Usage:</p>
 * <pre>
 *     java -cp DigitalSalon.jar com.passkeysoft.digitalsalon.tool.ToolRegistrar \
 *         &lt;fully.qualified.ClassName&gt; [--sandbox=&lt;template&gt;] [--data-path=&lt;dir&gt;]
 * </pre>
 *
 * <p>{@code className} is the only required, positional argument — the
 * fully qualified name of an {@link McpToolInstance} subclass with a
 * public no-arg constructor. {@code --sandbox} is optional and defaults to
 * {@code null}; most tool classes don't need one, but a class like
 * {@code FileAccessTool} that resolves a sandbox-relative path at execute
 * time does. {@code --data-path} is optional and overrides where
 * {@code tool.db} lives; when omitted, it's resolved the same way
 * {@link com.passkeysoft.digitalsalon.core.DigitalSalon DigitalSalon}
 * resolves {@code data.path} from {@code tron.properties} — the
 * {@code digitalsalon.config} system property, then the working directory,
 * then the classpath — so a registration run with no override writes to
 * the same {@code tool.db} the running server reads from.</p>
 *
 * <p>The registration logic itself ({@link #register}) mirrors
 * {@code ToolDefinitionManagerTest.register()} — the reflective,
 * upsert-at-both-levels process already exercised by that test class —
 * with one change: the stale-tool sweep uses
 * {@link ToolDefinitionManager#removeToolsForClass(Connection, int)} instead of a
 * per-tool fetch-then-delete loop, since that method exists in production
 * specifically to support this operation.</p>
 */
public final class ToolRegistrar
{
    /**
     * Primary configuration filename, mirroring DigitalSalon.
     */
//    private static final String TRON_PROPERTIES_FILE = "tron.properties";

    private ToolRegistrar()
    {
    }

    /**
     * Loads {@code className} via its no-arg constructor and registers its
     * class metadata and every tool it declares into {@code tdm}.
     *
     * <p>{@code getTools()} always returns {@link ToolDefinition}s with a
     * {@code null} classRecord — the class has no way to know its own
     * database row until after {@code addToolClass()} has written it. This
     * method persists the class row first, sweeps any tool definitions
     * already on file for that class (so a tool renamed or dropped from
     * {@code getTools()} doesn't survive as an orphan), then rebuilds each
     * currently-declared ToolDefinition with the real classRecord before
     * persisting it.</p>
     *
     * <p>If a tool name collides with one still owned by a <em>different</em>
     * class after the sweep — the only way {@code addToolDefinition} can
     * return {@code 0} here — that tool is reassigned to this class via
     * {@code updateTool()} rather than rejected, consistent with the
     * overwrite-on-reregistration behavior {@code addToolClass()} already
     * has at the class level.</p>
     *
     * @param tdm       the manager to register into
     * @param className the fully qualified {@link McpToolInstance} subclass
     *                  name to register
     * @param sandbox   the sandbox template to assign to this class; may be
     *                  {@code null}
     * @return the number of tools registered
     * @throws ReflectiveOperationException if the class cannot be loaded,
     *         has no no-arg constructor, or cannot be instantiated
     * @throws ClassCastException if the loaded class does not extend
     *         {@link McpToolInstance}
     * @throws SQLException if any database operation fails
     */
    static int register( ToolDefinitionManager tdm, String className, String sandbox )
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
                    sandbox );

            tdm.removeToolsForClass( connection, classRecord.getRecordId() );

            List<ToolDefinition> tools = toolInstance.getTools();
            for (ToolDefinition tool : tools)
            {
                tool.classRecord = classRecord;
                int inserted = tdm.addToolDefinition( connection, tool );
                if (0 == inserted)
                {
                    System.out.println( className + " declares the tool name '"
                            + tool.toolName + "' more than once" );
                    throw new RuntimeException();
                }
            }
            connection.commit();
            return tools.size();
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

    /* *
     * Resolves the program data directory the same way
     * {@link com.passkeysoft.digitalsalon.core.DigitalSalon DigitalSalon}
     * resolves {@code data.path}, so an unqualified registration run writes
     * to the same {@code tool.db} the running server reads from.
     *
     * @param override an explicit {@code --data-path} value, or {@code null}
     * @return the resolved program data directory
     */
//    private static Path resolveProgramDataDirectory( String override )
//    {
//        if ( null != override && !override.isBlank() )
//            return Path.of( override );
//
//        Properties tronConfig = new Properties();
//        try ( InputStream stream = openPropertiesStream( Path.of( TRON_PROPERTIES_FILE )))
//        {
//            if ( null != stream )
//            {
//                tronConfig.load( stream );
//                String dataPath = tronConfig.getProperty( "data.path", null );
//                if (null != dataPath) return Path.of( dataPath );
//            }
//            else
//                System.out.println( TRON_PROPERTIES_FILE + " not found; falling back to the default data path. "
//                        + "Pass --data-path explicitly to target a specific tool.db." );
//        }
//        catch ( IOException e )
//        {
//            System.out.println( "Could not read " + TRON_PROPERTIES_FILE + ": " + e.getMessage() );
//        }
//        return null;
//    }

    private static void fail( String message )
    {
        System.out.println( "FATAL: " + message );
        System.exit( 1 );
    }

    public static void main( String[] args )
    {
        String className = "com.passkeysoft.digitalsalon.tool.FileAccessTool";
        String sandbox = "${data-dir}/salons/${salonId}";
        String dataPathOverride = null;

        for (String arg : args)
        {
            if (arg.startsWith( "--sandbox=" ))
                sandbox = arg.substring( "--sandbox=".length() );
            else if (arg.startsWith( "--data-dir=" ))
                dataPathOverride = arg.substring( "--data-dir=".length() );
            else if (arg.startsWith( "--" ))
                fail( "Unrecognized flag: " + arg );
            else if (!arg.startsWith( "--" ))
                className = arg;
            else
                fail( "Unexpected extra positional argument: " + arg );
        }

        if (   null == className || className.isBlank()
            || null == dataPathOverride || dataPathOverride.isBlank())
        {
            fail( "Usage: java -cp DigitalSalon.jar " + ToolRegistrar.class.getName()
                    + " <fully.qualified.ClassName> --data-dir=<dir> [--sandbox=<template>]" );
            return; // unreachable — fail() exits the JVM
        }

        Path programDataDirectory = Path.of( dataPathOverride );

        if (null == programDataDirectory)
        {
            fail( "Error while registering tools: unable to resolve data directory.");
        }
        else try
        {
            ToolDefinitionManager tdm = new ToolDefinitionManager(
                    programDataDirectory.toAbsolutePath() );
            int toolCount = register( tdm, className, sandbox );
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
