package com.passkeysoft.digitalsalon.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Entry point for the Digital Salon application.
 *
 * <p>Responsibilities:
 * <ol>
 *     <li>Load {@code tron.properties} from the program directory.</li>
 *     <li>Validate required configuration values.</li>
 *     <li>Instantiate the {@link MasterControlProgram} and {@link Tron}.</li>
 *     <li>Start the MCP service thread.</li>
 *     <li>Start the Tron HTTP listener and hand off control.</li>
 * </ol>
 *
 * <p>SMTP configuration is loaded separately from {@code smtp.properties}
 * so that file permissions can be set more restrictively than the main
 * configuration file. SMTP is not required for MVP startup; {@link Mailer}
 * degrades to a disabled, logging-only state if {@code smtp.properties} is
 * absent or has no {@code smtp.host}, and registration continues to
 * succeed without sending a confirmation email.</p>
 *
 * <p>Configuration files are resolved in the following order:
 * <ol>
 *     <li>Path specified by the system property {@code digitalsalon.config}
 *         (e.g. {@code -Ddigitalsalon.config=/etc/digitalsalon}).</li>
 *     <li>The current working directory.</li>
 *     <li>The classpath (for development/testing).</li>
 * </ol>
 * </p>
 */
@SuppressWarnings("SameParameterValue")
public class DigitalSalon
{
    private static final Logger log = Logger.getLogger( DigitalSalon.class.getName() );

    /** System property that overrides the configuration directory. */
    private static final String CONFIG_DIR_PROPERTY = "digitalsalon.config";

    /** Primary configuration filename. */
    private static final String TRON_PROPERTIES_FILE = "tron.properties";

    /** SMTP configuration filename. Absence is non-fatal for MVP. */
    private static final String SMTP_PROPERTIES_FILE = "smtp.properties";

    private static QueueDeQueue queueThread;

    /**
     * Application entry point.
     *
     * @param args  Command-line arguments. Currently unused; configuration
     *              is read from properties files, not the command line.
     */
    public static void main( String[] args )
            throws SQLException
    {
        log.info( "Digital Salon starting up." );

        Properties tronConfig = loadRequiredProperties( TRON_PROPERTIES_FILE );
        Properties smtpConfig = loadOptionalProperties( SMTP_PROPERTIES_FILE );

        int port = parsePort( tronConfig.getProperty( "tron.port", "8080" ) );
//        String salonsRoot  = tronConfig.getProperty( "tron.salons.root",  "salons" );
        String programDataDir = tronConfig.getProperty( "data.path",      "resources/testdata" );
        String staticRoot  = tronConfig.getProperty( "tron.static.root",  "www" );
        String sessionSecret  = tronConfig.getProperty( "tron.session.secret" );
        String svnUsername = tronConfig.getProperty( "svn.username" );
        String svnPassword = tronConfig.getProperty( "svn.password" );
        int    sessionTimeout = parseInt(
                tronConfig.getProperty( "tron.session.timeout.minutes", "60" ),
                "tron.session.timeout.minutes", 60 );
        int    queueCapacity  = parseInt(
                tronConfig.getProperty( "mcp.queue.capacity", "50" ),
                "mcp.queue.capacity", 50 );
        int    threadCount    = parseInt(
                tronConfig.getProperty( "mcp.thread.count", "1" ),
                "mcp.thread.count", 1 );

        if (   sessionSecret == null || sessionSecret.isBlank()
            || "change-me-before-deployment".equals( sessionSecret ))
        {
            log.warning( "tron.session.secret is not set or is the default value. "
                    + "Sessions will not survive a restart and may be insecure." );
        }

        Tron tron = new Tron( port, staticRoot, Path.of( programDataDir ), sessionSecret, smtpConfig );

        MasterControlProgram mcp = new MasterControlProgram(
                Path.of( programDataDir ),
                "salons", svnUsername, svnPassword );

        queueThread = new QueueDeQueue( queueCapacity, tron, mcp );

        // Start the MCP service thread. Marked daemon so it does not prevent
        // JVM shutdown when Tron stops accepting connections.
        Thread mcpThread = new Thread( mcp, "mcp-service" );
        mcpThread.setDaemon( true );
        mcpThread.start();
        log.info( "MCP service thread started." );

        tron.start();

        log.info( "Digital Salon is running on port " + port + "." );
    }

    // -------------------------------------------------------------------------
    // Configuration loading
    // -------------------------------------------------------------------------

    /**
     * Loads a required properties file. Terminates the application with a
     * descriptive message if the file cannot be found or read, since
     * continuing without required configuration is not meaningful.
     *
     * @param filename  the properties filename to locate and load
     * @return          the loaded {@link Properties} object
     */
    private static Properties loadRequiredProperties( String filename )
    {
        Properties props = new Properties();
        try (InputStream stream = openPropertiesStream( filename ))
        {
            if (null == stream)
            {
                System.err.println( "FATAL: Required configuration file not found: " + filename
                        + ". Place it in the working directory or set -D"
                        + CONFIG_DIR_PROPERTY + "=/path/to/config." );
                System.exit( 1 );
            }
            props.load( stream );
        }
        catch (IOException e)
        {
            System.err.println( "FATAL: Could not read configuration file: "
                    + filename + " — " + e.getMessage() );
            System.exit( 1 );
        }
        return props;
    }

    /**
     * Loads an optional properties file. Returns an empty {@link Properties}
     * object if the file is absent; logs a warning but does not terminate.
     *
     * @param filename  the properties filename to locate and load
     * @return          the loaded {@link Properties} object, possibly empty
     */
    private static Properties loadOptionalProperties( String filename )
    {
        Properties props = new Properties();
        try (InputStream stream = openPropertiesStream( filename ))
        {
            if (null == stream)
            {
                log.warning( "Optional configuration file not found: " + filename
                        + ". Related features will be unavailable." );
                return props;
            }
            props.load( stream );
        }
        catch (IOException e)
        {
            log.warning( "Could not read optional configuration file: "
                    + filename + " — " + e.getMessage() );
        }
        return props;
    }

    /**
     * Resolves and opens an {@link InputStream} for the named properties file.
     *
     * <p>Resolution order:
     * <ol>
     *     <li>Directory named by system property {@code digitalsalon.config}.</li>
     *     <li>Current working directory.</li>
     *     <li>Classpath root (for development and testing).</li>
     * </ol>
     * </p>
     *
     * @param filename  properties filename (no path component)
     * @return          an open {@link InputStream}, or {@code null} if not found
     * @throws IOException  if the file exists but cannot be opened
     */
    private static InputStream openPropertiesStream( String filename ) throws IOException
    {
        // 1. Explicit config directory via system property
        String configDirValue = System.getProperty( CONFIG_DIR_PROPERTY );
        if (null != configDirValue)
        {
            Path explicit = Paths.get( configDirValue, filename );
            if (Files.exists( explicit ))
                return Files.newInputStream( explicit );
        }

        // 2. Current working directory
        Path cwd = Paths.get( filename );
        if (Files.exists( cwd ))
            return Files.newInputStream( cwd );

        // 3. Classpath (development / test fallback)
        return DigitalSalon.class.getClassLoader().getResourceAsStream( filename );
    }

    // -------------------------------------------------------------------------
    // Configuration parsing helpers
    // -------------------------------------------------------------------------

    /**
     * Parses the TCP port number from configuration.
     * Terminates the application if the value is not a valid port number.
     *
     * @param value  the raw string value from properties
     * @return       the parsed port number
     */
    private static int parsePort( String value )
    {
        try
        {
            int port = Integer.parseInt( value.trim() );
            if (port < 1 || port > 65535)
                throw new NumberFormatException( "out of range" );
            return port;
        }
        catch (NumberFormatException e)
        {
            System.err.println( "FATAL: tron.port is not a valid port number: " + value );
            System.exit( 1 );
            return -1; // unreachable; satisfies compiler
        }
    }

    /**
     * Parses an integer configuration value, returning a default if the value
     * is absent, blank, or not a valid integer. Logs a warning on fallback.
     *
     * @param value        the raw string value from properties, may be null
     * @param propertyName the property name, used in the warning message
     * @param defaultValue the value to return if parsing fails
     * @return             the parsed integer or {@code defaultValue}
     */
    private static int parseInt( String value, String propertyName, int defaultValue )
    {
        if (null == value || value.isBlank())
            return defaultValue;
        try
        {
            return Integer.parseInt( value.trim() );
        }
        catch (NumberFormatException e)
        {
            log.warning( "Configuration value for " + propertyName
                    + " is not a valid integer: '" + value
                    + "'. Using default: " + defaultValue );
            return defaultValue;
        }
    }
}
