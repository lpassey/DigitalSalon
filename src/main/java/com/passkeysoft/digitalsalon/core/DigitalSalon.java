package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.ui.Tron;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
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

    private static QueueDeQueue queueThread;
    static Properties mcpConfig;

    /**
     * Schedules the nightly activity alert: the first run at the next 2 a.m.
     * server local time, then every 24 hours. The alert thread is a daemon,
     * like the MCP thread, so it never keeps the JVM alive.
     *
     * <p>Nothing is scheduled when {@code smtp.host} is not configured.
     * {@link Mailer} would silently skip every send, and the alerter would
     * still advance every watermark, so alerts would be consumed without
     * anyone being told.</p>
     *
     * @param tron           supplies the shared managers, the mailer and tron.properties
     * @param programDataDir the program data directory
     * @param smtpConfig     the loaded smtp.properties, possibly empty
     */
    private static void startActivityAlerts( Tron tron, Path programDataDir, Properties smtpConfig )
    {
        String smtpHost = smtpConfig.getProperty( "smtp.host" );
        if (null == smtpHost || smtpHost.isBlank())
        {
            log.warning( "smtp.host is not configured; activity alert emails are disabled." );
            return;
        }
        String publicUrl = tron.tronConfig.getProperty( "tron.public.url",
                "http://localhost:8080/" );
        if (!publicUrl.endsWith( "/" ))
            publicUrl += "/";

        ActivityAlerter alerter = new ActivityAlerter( programDataDir, tron.participantManager,
                tron.contributionManager, tron.mailer, publicUrl + "salons" );

        ZonedDateTime now = ZonedDateTime.now();
        ZonedDateTime nextRun = now.toLocalDate().atTime( 2, 0 ).atZone( now.getZone() );
        if (!nextRun.isAfter( now ))
            nextRun = nextRun.plusDays( 1 );

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor( task ->
        {
            Thread alertThread = new Thread( task, "activity-alerter" );
            alertThread.setDaemon( true );
            return alertThread;
        } );
        scheduler.scheduleAtFixedRate( () ->
                {
                    try
                    {
                        alerter.alert();
                    }
                    catch (Throwable unexpected)
                    {
                        // Claude thinks humans look at logs...
                        log.log( Level.SEVERE, "Activity alert run failed", unexpected );
                    }
                },
                Duration.between( now, nextRun ).toMillis(), // initial delay: wait for the next 2 a.m.
                TimeUnit.DAYS.toMillis( 1 ),        // period: every 24 hours after that
                TimeUnit.MILLISECONDS );
        log.info( "Activity alerts scheduled; first run at " + nextRun + "." );
    }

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

        String dir = System.getProperty( CONFIG_DIR_PROPERTY );
        if (null == dir || dir.isBlank())
            dir = ".";
        Path configPath = Path.of( dir );
        mcpConfig = loadRequiredProperties( configPath.resolve( "mcp.properties" ));
        Properties smtpConfig = loadOptionalProperties( configPath.resolve("smtp.properties" ));

        int queueCapacity  = parseInt(
                mcpConfig.getProperty( "mcp.queue.capacity", "50" ),
                "mcp.queue.capacity", 50 );
        int threadCount    = parseInt(
                mcpConfig.getProperty( "mcp.thread.count", "1" ),
                "mcp.thread.count", 1 );
        dir = System.getProperty( "data.dir" );
        if (null == dir || dir.isBlank() )
            dir = ".";
        Path programDataDir = Path.of( dir );

        try ( DirectoryStream<Path> salons = Files.newDirectoryStream(programDataDir.resolve( "salons" )))
        {
            for (Path child : salons)
            {
                try
                {
                    if (   Files.isDirectory( child )
                        && !Files.isHidden( child )
                        && !child.getFileName().toString().startsWith( "." ))
                    {
                        try (IFileStore store = IFileStore.build( child, null ))
                        { store.cleanup(); }
                    }
                }
                catch (IOException ignore ) {}
            }
        }
        catch (IOException ignore)
        { }

        Tron tron = new Tron(  programDataDir, configPath, smtpConfig );

        MasterControlProgram mcp = new MasterControlProgram(
                programDataDir,"salons", null, null );

        queueThread = new QueueDeQueue( queueCapacity, tron, mcp );

        // Start the MCP service thread. Marked daemon so it does not prevent
        // JVM shutdown when Tron stops accepting connections.
        Thread mcpThread = new Thread( mcp, "mcp-service" );
        mcpThread.setDaemon( true );
        mcpThread.start();
        log.info( "MCP service thread started." );

        tron.start();
        try
        {
            startActivityAlerts( tron, programDataDir, smtpConfig );
        }
        catch (Exception ex)
        {
            // Inability to start alerting is a non-fatal error.
            // Log an error to keep Claude happy, even though it will
            // never be looked at.
            log.warning( "Unable to start scheduler: " + ex.getMessage() );
        }
        log.info( "Digital Salon is running." );
    }

    // -------------------------------------------------------------------------
    // Configuration loading
    // -------------------------------------------------------------------------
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
    public static InputStream openPropertiesStream( Path filename ) throws IOException
    {
        // 1. Current working directory
        if (Files.exists( filename ))
            return Files.newInputStream( filename );

        // 2. Classpath (development / test fallback)
        InputStream is = DigitalSalon.class.getClassLoader().getResourceAsStream( filename.toString() );
        //noinspection RedundantIfStatement
        if (null != is)
            return is;

        // 3. Explicit config directory via system property
//        String configDirValue = System.getProperty( CONFIG_DIR_PROPERTY );
//        if (null != configDirValue)
//        {
//            Path explicit = Paths.get( configDirValue, filename );
//            if (Files.exists( explicit ))
//                return Files.newInputStream( explicit );
//        }
        return null;
    }

    /**
     * Loads a required properties file. Terminates the application with a
     * descriptive message if the file cannot be found or read, since
     * continuing without required configuration is not meaningful.
     *
     * @param filename  the properties filename to locate and load
     * @return          the loaded {@link Properties} object
     */
    private static Properties loadRequiredProperties( Path filename )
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
    public static Properties loadOptionalProperties( Path filename )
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

    // -------------------------------------------------------------------------
    // Configuration parsing helpers
    // -------------------------------------------------------------------------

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
