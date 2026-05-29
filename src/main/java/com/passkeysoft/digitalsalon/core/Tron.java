package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.svn.FileReader;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.staticfiles.Location;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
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
    private final Path programDataDirectory;
    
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
        this.programDataDirectory = programDataDirectory;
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
        app.get( "/salons", this::handleGetSalons );
        app.post( "/salon/new", this::handlePostNewSalon );
    }
    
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
                ctx.html( "<script>"
                        + "document.getElementById('login-error').textContent='Invalid username or password.';"
                        + "document.getElementById('login-error').style.display='block';"
                        + "</script>" );
                return;
            }
            ctx.sessionAttribute( "participantId", participant.participantId );
            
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
            ctx.json( "{\"redirect\": \"/salons\"}" );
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
                    || !participant.participantType.equals( submittedCode ))
            {
                ctx.html( "<p class='error'>Invalid confirmation code. Please try again.</p>" );
                return;
            }
            participant.executeUpdate(
                    "UPDATE participants SET participant_type = ? WHERE record_id = ?",
                    ParticipantManager.TYPE_HUMAN, participant.participantId );

            ctx.sessionAttribute( "participantId", participant.participantId );
            ctx.sessionAttribute( "displayName",   participant.displayName );
            ctx.json( "{\"redirect\": \"/salons\"}" );
        }
        catch (SQLException e)
        {
            log.warning( "handlePostConfirm: " + e.getMessage() );
            ctx.status( HttpStatus.INTERNAL_SERVER_ERROR )
                    .html( "<p class='error'>A server error occurred. Please try again.</p>" );
        }
    }
    
    /**
     * Handles GET /salons.
     *
     * <p>Builds the Salon list page dynamically by enumerating subdirectories
     * of the salons root directory. For each Salon, reads
     * {@code .salon/short-description.html} and
     * {@code .salon/description.html} via {@link FileReader}. Salons in
     * which the authenticated participant is a member are listed first.</p>
     *
     * @param ctx  the Javalin request/response context
     */
    private void handleGetSalons( Context ctx ) throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String displayName    = ctx.sessionAttribute( "displayName" );
        
        Path salonsRoot = programDataDirectory.resolve( "salons" );
        
        // Enumerate Salon subdirectories.
        List<Path> salonDirs;
        try ( var stream = Files.list( salonsRoot ) )
        {
            salonDirs = stream
                    .filter( Files::isDirectory )
                    .toList();
        }
        
        // Partition into member Salons and non-member Salons.
        List<Path> memberSalons    = new ArrayList<>();
        List<Path> nonMemberSalons = new ArrayList<>();
        
        for ( Path salonDir : salonDirs )
        {
            String salonId = salonDir.getFileName().toString();
            boolean isMember = participantId != null
                    && participantManager.getSalonParticipant( salonId,
                    String.valueOf( participantId ) ) != null;
            if ( isMember )
                memberSalons.add( salonDir );
            else
                nonMemberSalons.add( salonDir );
        }
        
        // Build HTML.
        StringBuilder html = new StringBuilder();
        html.append( "<!DOCTYPE html><html lang='en'><head>" )
                .append( "<meta charset='UTF-8'>" )
                .append( "<meta name='viewport' content='width=device-width, initial-scale=1.0'>" )
                .append( "<title>Digital Salon &mdash; Salons</title>" )
                .append( """
                        <style>
                          dialog div {
                            margin-bottom: 0.75rem;
                          }
                          
                          dialog input, dialog textarea {
                            width: 100%;
                            box-sizing: border-box;
                            margin-top: 0.25rem;
                          }
                          
                          dialog label {
                            font-weight: bold;
                          }
                          
                          dialog {
                            width: min(90vw, 480px);
                            padding: 1.5rem;
                          }
                        </style>
 
                        <script type="text/javascript">
                            function submitForm( formId, url )
                            {
                              const form = document.getElementById( formId );
                              const data = new FormData( form );
                              fetch( url, { method: 'POST', body: new URLSearchParams( data ) } )
                                  .then( r => r.text() )
                                  .then( html => {
                                      console.log( "submitForm response: " + html );
                                      try {
                                          const json = JSON.parse( html );
                                          if (json.redirect) {
                                              document.querySelectorAll( 'dialog[open]' ).forEach( d => d.close() );
                                              window.location.href = json.redirect;
                                              return;
                                          }
                                      }
                                      catch (e) { /* not JSON, handle as HTML */ }
                                      const temp = document.createElement( 'div' );
                                      temp.innerHTML = html;
                                      const scripts = temp.querySelectorAll( 'script' );
                                      scripts.forEach( s => eval( s.textContent ) );
                                  } );
                              return false;
                            }
                          </script>
                        """ )
                .append( "</head><body>" )
                .append( "<h1>Digital Salon</h1>" )
                .append( "<h3>Welcome, " ).append( displayName ).append( "</h3>" );
        
        List<Path> ordered = new ArrayList<>( memberSalons );
        ordered.addAll( nonMemberSalons );
        
        for ( Path salonDir : ordered )
        {
            String salonId = salonDir.getFileName().toString();
            Path dotSalon  = salonDir.resolve( ".salon" );
            
            try ( FileReader reader = FileReader.build( dotSalon, null, null ) )
            {
                String shortDesc = reader.read( "short-description.html" );
                String longDesc  = reader.read( "description.html" );
                
                if ( null == shortDesc ) shortDesc = "<span>" + salonId + "</span>";
                if ( null == longDesc  ) longDesc  = "";
                
                html.append( "<details>" )
                        .append( "<summary><a href='/salon/" ).append( salonId ).append( "'>" )
                        .append( shortDesc )
                        .append( "</a></summary>" )
                        .append( "<div>" ).append( longDesc ).append( "</div>" )
                        .append( "</details><br /><br />" );
            }
        }
        
        html.append( "<p><button onclick=\"document.getElementById('new-salon-dialog').showModal()\">"
                + "Create a new Salon</button></p>" )
        .append( """
        <dialog id="new-salon-dialog">
          <h2>Create a New Salon</h2>
          <form id="new-salon-form" onsubmit="return submitForm('new-salon-form', '/salon/new')">
            <div>
              <label for="salon-name">Salon name</label>
              <input id="salon-name" name="salon_name" type="text">
            </div>
            <div>
              <label for="salon-short-desc">Short description</label><br />
              <textarea id="salon-short-desc" name="short_description" rows="3"
              style="width: 100%; box-sizing: border-box"></textarea>
            </div>
            <div>
              <label for="salon-vcs-uri">VCS URI <span>(optional)</span></label>
              <input id="salon-vcs-uri" name="vcs_uri" type="text"
                     placeholder="svn://localhost/repo/salon-name or file:///path/to/repo">
            </div>
            <div>
              <label for="salon-vcs-username">SVN username <span>(optional)</span></label>
              <input id="salon-vcs-username" name="vcs_username" type="text">
            </div>
            <div>
              <label for="salon-vcs-password">SVN password <span>(optional)</span></label>
              <input id="salon-vcs-password" name="vcs_password" type="password">
            </div>
            <div>
              <button type="submit">Create</button>
              <button type="button"
                      onclick="document.getElementById('new-salon-dialog').close()">Cancel</button>
            </div>
          </form>
        </dialog>
        """ )
                .append( "</body></html>" );
        
        ctx.html( html.toString() );
    }
    
    /**
     * Handles POST /salon/new.
     *
     * <p>Creates a new Salon directory structure under the salons root,
     * writes the short description and optional storageUri files, and
     * inserts a {@code salon_participants} record for the creator as admin.
     * On success, redirects the client to the new Salon page.</p>
     *
     * <p>The {@code salonId} is derived from the display name by stripping
     * characters that are invalid in filesystem paths. Spaces and mixed
     * case are preserved. If the derived directory already exists, an
     * inline error is returned.</p>
     *
     * @param ctx  the Javalin request/response context
     */
    private void handlePostNewSalon( Context ctx ) throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        
        String salonName      = ctx.formParam( "salon_name" );
        String shortDesc      = ctx.formParam( "short_description" );
        String vcsUri         = ctx.formParam( "vcs_uri" );
        String vcsUsername    = ctx.formParam( "vcs_username" );
        String vcsPassword    = ctx.formParam( "vcs_password" );
        
        if (null == salonName || salonName.isBlank())
        {
            ctx.html( "<script>alert('Salon name is required.');</script>" );
            return;
        }
        
        // Derive salonId: strip filesystem-unsafe characters only.
        String salonId = salonName.replaceAll( "[/\\\\:*?\"<>|\\x00]", "" ).strip();
        
        Path salonDir  = programDataDirectory.resolve( "salons" ).resolve( salonId );
        Path dotSalon  = salonDir.resolve( ".salon" );
        
        if (Files.exists( salonDir ))
        {
            ctx.html( "<script>alert('A Salon with that name already exists.');</script>" );
            return;
        }
        
        // Create directory structure.
        Files.createDirectories( dotSalon );
        
        // Write short description file.
        if (null != shortDesc && !shortDesc.isBlank())
        {
            Files.writeString( dotSalon.resolve( "short-description.html" ),
                    "<p>" + shortDesc + "</p>" );
        }
        
        // Write storageUri file if a VCS URI was supplied.
        if (null != vcsUri && !vcsUri.isBlank())
        {
            Files.writeString( salonDir.resolve( "storageUri" ), vcsUri.strip() );
        }
        
        // Insert salon_participants record for the creator as admin.
        participantManager.addSalonParticipant(
                salonId,
                participantId,
                (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                ParticipantManager.SalonParticipantRecord.ROLE_ADMIN );
        
        ctx.json( "{\"redirect\": \"/salon/" + salonId + "\"}" );
    }
}
