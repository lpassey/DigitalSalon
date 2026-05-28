package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.staticfiles.Location;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Random;
import java.util.logging.Logger;

/**
 * Tron — the Digital Salon HTTP server.
 *
 * <p>Tron owns the Javalin instance and is responsible for:
 * <ul>
 *     <li>Binding and serving all HTTP endpoints.</li>
 *     <li>Serving static files (HTML, CSS, JS) from the configured directory.</li>
 *     <li>Managing SSE client registrations for broadcast.</li>
 *     <li>Converting Markdown to HTML at SSE serialization time via
 *         {@link #md2html(String)}.</li>
 *     <li>Session management.</li>
 * </ul>
 *
 * <p>Tron is instantiated by {@link DigitalSalon} after configuration is loaded
 * and dependencies are initialized. It does not hold {@code main()}.</p>
 *
 * <p>For MVP, Tron serves {@code index.html} from the static root directory and
 * handles no other endpoints. Endpoints are added incrementally as the
 * corresponding backend components are implemented.</p>
 */
public class Tron implements Broadcaster
{
    private static final Logger log = Logger.getLogger( Tron.class.getName() );

    /** The Javalin application instance. */
    private final Javalin app;

    /** TCP port this server listens on. */
    private final int port;
    
    /**
     * Manages participant and model registry operations. Shared across
     * all Salons. Owns {@code participant.db} in the program data directory.
     */
    private final ParticipantManager participantManager;
    
    /**
     * Manages contribution persistence and AIRequest compilation for all
     * Salons. Routes each operation to the correct Salon subdirectory by
     * Salon ID.
     */
//    private final ContributionManager contributionManager;
    
    
    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs and configures a Tron instance.
     *
     * <p>The Javalin application is configured here but not started.
     * Call {@link #start()} to begin accepting connections.</p>
     *
     * @param port            TCP port to listen on
     * @param wwwRoot      filesystem path to the directory containing
     *                        static files (index.html, CSS, JS). May be
     *                        absolute or relative to the working directory.
     * @param sessionSecret   secret key for signing session cookies; may be
     *                        null for development (Javalin will use a default)
     */
    public Tron( int port, String wwwRoot, Path programDataDirectory, String sessionSecret )
            throws SQLException
    {
        this.port = port;

        app = Javalin.create( config ->
        {
            // Serve static files from the external filesystem directory.
            // Location.EXTERNAL means the path is resolved on the filesystem,
            // not the classpath, which allows the operator to update HTML/CSS
            // without restarting the server.
            config.staticFiles.add( wwwRoot, Location.EXTERNAL );

            // Request logging for development visibility.
            // TODO: replace with a structured access log when moving to production.
            config.requestLogger.http( ( ctx, ms ) ->
                log.fine( ctx.method() + " " + ctx.path() + " -> "
                        + ctx.status() + " (" + ms + " ms)" )
            );
        } );
        this.participantManager  = new ParticipantManager( programDataDirectory );

        registerRoutes();
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Starts the HTTP listener. Blocks until Javalin is fully bound and
     * ready to accept connections, then returns. The server continues
     * running on Javalin's internal thread pool.
     */
    public void start()
    {
        app.start( port );
        log.info( "Tron listening on port " + port + "." );
    }

    /**
     * Stops the HTTP listener and releases all resources. Intended for
     * orderly shutdown and for use in tests.
     */
    public void stop()
    {
        app.stop();
        log.info( "Tron stopped." );
    }

    // -------------------------------------------------------------------------
    // Route registration
    // -------------------------------------------------------------------------

    /**
     * Registers all HTTP routes with the Javalin application.
     *
     * <p>For MVP, only the root path is handled explicitly. Javalin serves
     * {@code index.html} automatically for {@code GET /} via the static files
     * configuration, so no explicit route is required for that case. This
     * method is the single place where all future endpoint registrations
     * will be added.</p>
     */
    private void registerRoutes()
    {
        // MVP: no application endpoints yet. Static file serving handles GET /.
        // Endpoints will be added here as the corresponding backend components
        // are implemented, in the order defined in Part 10.
        
        app.post( "/login", this::handlePostLogin );
        app.post( "/register", this::handlePostRegister );
        app.post( "/confirm", this::handlePostConfirm );
        app.get(  "/salons",  this::handleGetSalons );    }

    // -------------------------------------------------------------------------
    // Presentation helpers
    // -------------------------------------------------------------------------

    /**
     * Converts a Markdown string to an HTML string for inclusion in SSE
     * events and history responses.
     *
     * <p>This method is a stub for MVP. It returns the input unchanged,
     * allowing the end-to-end flow to be tested before a Markdown library
     * is integrated. When Markdown conversion is needed, replace the body
     * of this method with a call to flexmark-java or an equivalent library.
     * No other layer needs to change.</p>
     *
     * @param markdown  the raw Markdown text, may be null
     * @return          HTML string, or null if the input is null
     */
    String md2html( String markdown )
    {
        // TODO: replace with flexmark-java or equivalent Markdown-to-HTML conversion.
        return markdown;
    }
    
    @Override
    public void broadcast( List<Acknowledgement> acknowledgements )
    {
    
    }
    
    /**
     * Handles POST /login.
     *
     * <p>Resolves the submitted {@code login} field against the participant
     * database using an email heuristic: if the value contains '@', the
     * {@code email} column is checked first, then {@code participant_id}.
     * Otherwise {@code participant_id} is checked first, then {@code email}.
     * Resolution is delegated to
     * {@link ParticipantManager#findByLoginId(String)}.</p>
     *
     * <p>If the matched participant has a non-null {@code loginCode}, the
     * session is not established. Instead, a confirmation prompt is returned
     * for the client to display inline.</p>
     *
     * <p>On success, a session cookie is set and the response redirects
     * to {@code GET /salons}.</p>
     *
     * @param ctx  the Javalin request/response context
     */
    private void handlePostLogin( Context ctx )
    {
        String loginInput = ctx.formParam( "login" );
        String password   = ctx.formParam( "password" );
        
        try
        {
            ParticipantManager.ParticipantRecord participant =
                    participantManager.findByLoginId( loginInput );
            
            if (null == participant || !password.equals( participant.password ))
            {
                ctx.html( "<p class='error'>Invalid username or password.</p>" );
                return;
            }
            
            if ( !participant.participantType.equals( ParticipantManager.TYPE_HUMAN ))
            {
                // Email not yet confirmed. Return a prompt for the code.
                ctx.html( "<script>"
                        + "document.getElementById('confirm-username').value='"
                        + participant.participantName + "';"
                        + "document.getElementById('confirm-dialog').showModal();"
                        + "</script>" );
                return;
            }
            
            // Establish session and redirect to salon list.
            ctx.sessionAttribute( "participantId", participant.participantId );
            ctx.sessionAttribute( "displayName",   participant.displayName );
            ctx.redirect( "/salons", HttpStatus.SEE_OTHER );
        }
        catch (SQLException e)
        {
            log.warning( "handlePostLogin: database error: " + e.getMessage() );
            ctx.status( HttpStatus.INTERNAL_SERVER_ERROR )
                    .html( "<p class='error'>A server error occurred. Please try again.</p>" );
        }
    }
    
    /**
     * Handles POST /register.
     *
     * <p>Creates a new participant account in pending state. A confirmation
     * code is generated, stored in the participant record, and emailed to
     * the supplied address. The participant must present the code on their
     * next login attempt before a session is established.</p>
     *
     * <p>Validation is minimal: only {@code email} is checked for syntactic
     * validity (presence of '@'). No password complexity requirements are
     * enforced. Duplicate {@code participantName} or {@code email} result
     * in an inline error response.</p>
     *
     * @param ctx  the Javalin request/response context
     */
    private void handlePostRegister( Context ctx )
    {
        String fullName       = ctx.formParam( "full_name" );
        String participantName = ctx.formParam( "username" );
        String password       = ctx.formParam( "password" );
        String email          = ctx.formParam( "email" );
        String background     = ctx.formParam( "background" );
        
        if (null == email || !email.contains( "@" ))
        {
            ctx.html( "<p class='error'>Please enter a valid email address.</p>" );
            return;
        }
        
        String loginCode = generateLoginCode();
        try
        {
            int recordId = participantManager.registerParticipant(
                    participantName, password, fullName, email,
                    background, loginCode );
            
            ctx.sessionAttribute( "participantId", recordId );
            ctx.sessionAttribute( "displayName",   fullName );
            
            ctx.html( "<script>"
                    + "document.getElementById('registration-success-dialog').showModal();"
                    + "</script>" );
        }
        catch (SQLException e)
        {
            // Most likely cause: duplicate participantName or email (UNIQUE constraint).
            log.warning( "handlePostRegister: " + e.getMessage() );
            ctx.html( "<p class='error'>That username or email address is already registered.</p>" );
        }
    }
    
    /**
     * Generates a random six-character confirmation code consisting of
     * uppercase ASCII letters. Used for email verification on registration
     * and as a one-time login gate until the code is cleared.
     *
     * @return a six-character uppercase alphabetic confirmation code
     */
    private static String generateLoginCode()
    {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        final int codeLength = 6;
        Random random = new Random();
        StringBuilder code = new StringBuilder( codeLength );
        for (int i = 0; i < codeLength; i++)
        {
            code.append( alphabet.charAt( random.nextInt( alphabet.length() ) ) );
        }
        return code.toString();
    }
    
    /**
     * Handles POST /confirm.
     *
     * <p>Verifies the confirmation code submitted by the participant.
     * On success, clears {@code login_code} on the participant record
     * and redirects to {@code GET /salons}. On failure, returns an
     * inline error for display within the confirmation dialog.</p>
     *
     * @param ctx  the Javalin request/response context
     */
    private void handlePostConfirm( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String submittedCode   = ctx.formParam( "login_code" );
        
        try
        {
            ParticipantManager.ParticipantRecord participant =
                    participantManager.findParticipant( participantId );
            
            if (null == participant
                    || null == participant.participantType
                    || !participant.participantType.equalsIgnoreCase( submittedCode ))
            {
                ctx.html( "<p class='error'>Invalid confirmation code. Please try again.</p>" );
                return;
            }
            participant.participantType = ParticipantManager.TYPE_HUMAN;
            participant.executeUpdate(
                    "UPDATE participants SET participant_type = ? WHERE participant_id = ?",
                    ParticipantManager.TYPE_HUMAN, participant.participantId );

            ctx.sessionAttribute( "participantId", participant.participantId );
            ctx.sessionAttribute( "displayName",   participant.displayName );
            ctx.redirect( "/salons", HttpStatus.SEE_OTHER );
        }
        catch (SQLException e)
        {
            log.warning( "handlePostConfirm: " + e.getMessage() );
            ctx.status( HttpStatus.INTERNAL_SERVER_ERROR )
                    .html( "<p class='error'>A server error occurred. Please try again.</p>" );
        }
    }
    
    private void handleGetSalons( Context ctx )
    {
        // TODO: render Salon list dynamically.
        // For now, serve the prototype HTML directly.
        ctx.redirect( "/salons.html", HttpStatus.SEE_OTHER );
    }
}
