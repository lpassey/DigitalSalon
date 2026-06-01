package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.ContributionEvent;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.sse.SseClient;
import io.javalin.http.staticfiles.Location;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import static java.nio.charset.StandardCharsets.UTF_8;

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
    
    /**
     * The Javalin application instance.
     */
    private final Javalin app;
    
    /**
     * TCP port this server listens on.
     */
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
    private final ContributionManager contributionManager;
    
    /**
     * Maps each salonId to the list of SSE clients currently watching that
     * Salon. Populated when a browser connects to /salon/{salonId}/events,
     * pruned when the connection closes. Read by broadcast() on the MCP thread.
     */
    private final Map<String, Map<Integer, SseClient>> sseClients = new ConcurrentHashMap<>();
    
    /** Serializes SSE wire-format objects to JSON. Thread-safe; constructed once. */
    private final ObjectMapper objectMapper = new ObjectMapper();
    
    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------
    
    /**
     * Constructs and configures a Tron instance.
     *
     * <p>The Javalin application is configured here but not started.
     * Call {@link #start()} to begin accepting connections.</p>
     *
     * @param port          TCP port to listen on
     * @param wwwRoot       filesystem path to the directory containing
     *                      static files (index.html, CSS, JS). May be
     *                      absolute or relative to the working directory.
     * @param sessionSecret secret key for signing session cookies; may be
     *                      null for development (Javalin will use a default)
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
        this.participantManager = new ParticipantManager( programDataDirectory );
        this.contributionManager = new ContributionManager( programDataDirectory.resolve( "salons" ) );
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
        // Endpoints will be added here as the corresponding backend components
        // are implemented
        app.before( ctx -> {
            String path = ctx.path();
            boolean isProtected = path.startsWith( "/salon" )
                    || path.equals( "/salons" );
            if (isProtected)
            {
                Integer pid = ctx.sessionAttribute( "participantId" );
                if (null == pid && null != ctx.cookie( "participantId" ))
                    pid = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
                if (null == pid)
                {
                    ctx.redirect( "/?login=required&next=" + path, HttpStatus.SEE_OTHER );
                    ctx.skipRemainingHandlers();
                }
            }
        } );
        app.post( "/login", this::handlePostLogin )
                .post( "/register", this::handlePostRegister )
                .post( "/confirm", this::handlePostConfirm )
                .get( "/salons", this::handleGetSalons )
                .post( "/salon/new", this::handlePostNewSalon )
                .get( "/salon/{salonId}", this::getConversation )
                .sse( "/salon/{salonId}/events", this::handleSseConnect )
                .get( "/salon/{salonId}/history", this::handleGetHistory );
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
     * @param markdown the raw Markdown text, may be null
     * @return HTML string, or null if the input is null
     */
    String md2html( String markdown )
    {
        // TODO: replace with flexmark-java or equivalent Markdown-to-HTML conversion.
        return markdown;
    }
    
    @Override
    public void broadcast( List<Acknowledgement> acks )
    {
        if ( null == acks || acks.isEmpty() )
            return;
        
        // Group by salonId and send to each watching client.
        for ( Acknowledgement ack : acks )
        {
            Map<Integer, SseClient> clients = sseClients.get( ack.salonId );
            if ( null != clients )
                for ( SseClient client : clients.values() )
                    send( client, acks );
        }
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
     * @param ctx the Javalin request/response context
     */
    private void handlePostLogin( Context ctx )
    {
        String loginInput = ctx.formParam( "login" );
        String password = ctx.formParam( "password" );
        
        try
        {
            assert loginInput != null;
            ParticipantManager.ParticipantRecord participant =
                    participantManager.findByLoginId( loginInput );
            
            if (null == participant || !Objects.equals( password, participant.password ))
            {
                ctx.html( "<script>"
                        + "document.getElementById('login-error').textContent='Invalid username or password.';"
                        + "document.getElementById('login-error').style.display='block';"
                        + "</script>" );
                return;
            }
            ctx.sessionAttribute( "participantId", participant.participantId );
            
            if (!ParticipantManager.TYPE_HUMAN.equals( participant.participantType ))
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
            ctx.sessionAttribute( "displayName", participant.displayName );
            ctx.cookie( "participantId", String.valueOf( participant.participantId ) );
            String next = ctx.formParam( "next" );
            String redirectTo = (null != next && !next.isBlank()) ? next : "/salons";
            ctx.json( "{\"redirect\": \"" + redirectTo + "\"}" );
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
     * @param ctx the Javalin request/response context
     */
    private void handlePostRegister( Context ctx )
    {
        String fullName = ctx.formParam( "full_name" );
        String participantName = ctx.formParam( "username" );
        String password = ctx.formParam( "password" );
        String email = ctx.formParam( "email" );
        String background = ctx.formParam( "background" );
        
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
            ctx.sessionAttribute( "displayName", fullName );
            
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
     * @param ctx the Javalin request/response context
     */
    private void handlePostConfirm( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String submittedCode = ctx.formParam( "login_code" );
        
        try
        {
            ParticipantManager.ParticipantRecord participant =
                    participantManager.findParticipant( Objects.requireNonNull( participantId ));
            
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
            ctx.sessionAttribute( "displayName", participant.displayName );
            ctx.cookie( "participantId", String.valueOf( participant.participantId ) );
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
     * {@code .salon/description.html} via {@link FileStore}. Salons in
     * which the authenticated participant is a member are listed first.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetSalons( Context ctx )
            throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String displayName = ctx.sessionAttribute( "displayName" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
        {
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
            displayName = participantManager.findParticipant( participantId ).displayName;
        }
        Path salonsRoot = programDataDirectory.resolve( "salons" );
        
        // Enumerate Salon subdirectories.
        List<Path> salonDirs;
        try (var stream = Files.list( salonsRoot ))
        {
            salonDirs = stream
                    .filter( Files::isDirectory )
                    .toList();
        }
        
        // Partition into member Salons and non-member Salons.
        List<Path> memberSalons = new ArrayList<>();
        List<Path> nonMemberSalons = new ArrayList<>();
        
        for (Path salonDir : salonDirs)
        {
            String salonId = salonDir.getFileName().toString();
            boolean isMember = participantId != null
                    && participantManager.getSalonParticipant( salonId,
                    participantId ) != null;
            if (isMember)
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
                                      scripts.forEach( s => eval( s.textContent ));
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
        
        for (Path salonDir : ordered)
        {
            String salonId = salonDir.getFileName().toString();
            try (FileStore reader = FileStore.build( salonDir, null, null ))
            {
                String shortDesc = reader.read( ".salon/short-description.html" );
                String longDesc = reader.read( ".salon/description.html" );
                
                if (null == shortDesc) shortDesc = "<span>" + salonId + "</span>";
                if (null == longDesc) longDesc = "";
                
                html.append( "\n  <details>\n" )
                        .append( "    <summary><a href='/salon/" )
                        .append( salonId.replace( " ", "%20" ) )
                        .append( "'><strong style='font-size:large'>" )
                        .append( salonId ).append( "</strong></a>:\n" )
                        .append( shortDesc )
                        .append( "</summary>\n" )
                        .append( "    <div class='long'>" ).append( longDesc ).append( "</div>\n" )
                        .append( "  </details><br />\n" );
            }
        }
        
        html.append( "\n<div><button onclick=\"document.getElementById('new-salon-dialog').showModal()\">"
                        + "Create a new Salon</button></div>\n" )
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
     * @param ctx the Javalin request/response context
     */
    private void handlePostNewSalon( Context ctx )
            throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
        {
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        }
        if (null == participantId)
        {
            ctx.json( "{\"redirect\": \"/?login=required&next=/salons\"}" );
            return;
        }
        String salonName = ctx.formParam( "salon_name" );
        String shortDesc = ctx.formParam( "short_description" );
        String vcsUri = ctx.formParam( "vcs_uri" );
        String vcsUsername = ctx.formParam( "vcs_username" );
        String vcsPassword = ctx.formParam( "vcs_password" );
        
        if (null == salonName || salonName.isBlank())
        {
            ctx.html( "<script>alert('Salon name is required.');</script>" );
            return;
        }
        
        // Derive salonId: strip filesystem-unsafe characters only.
        String salonId = salonName.replaceAll( "[/\\\\:*?\"<>|\\x00]", "" ).strip();
        
        Path salonDir = programDataDirectory.resolve( "salons" ).resolve( salonId );
        Path dotSalon = salonDir.resolve( ".salon" );
        
        if (Files.exists( salonDir ))
        {
            ctx.html( "<script>alert('A Salon with that name already exists.');</script>" );
            return;
        }
        
        // Create directory structure.
        Files.createDirectories( dotSalon );
        
        // Write storageUri file if a VCS URI was supplied.
        if (null != vcsUri && !vcsUri.isBlank())
        {
            Files.writeString( salonDir.resolve( "storageUri" ), vcsUri.strip() );
        }
        
        try (FileStore storage = FileStore.build( salonDir, vcsUsername, vcsPassword ))
        {
            // Write short description file.
            if (null != shortDesc && !shortDesc.isBlank())
            {
                storage.write( Path.of( salonId ).resolve( ".salon/short-description.html" ),
                        shortDesc.getBytes( UTF_8 ) );
            }
            
            // Insert salon_participants record for the creator as admin.
            participantManager.addSalonParticipant(
                    salonId,
                    participantId,
                    (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                    (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                    ParticipantManager.SalonParticipantRecord.ROLE_ADMIN );
            
            if (null != vcsUri && !vcsUri.isBlank())
            {
                Files.writeString( salonDir.resolve( "storageUri" ), vcsUri.strip() + "/" + salonId );
            }
            ctx.json( "{\"redirect\": \"/salon/" + salonId.replace( " ", "%20" ) + "\"}" );
        }
    }
    
    /**
     * Handles GET /salon/{salonId}.
     *
     * <p>Serves the Salon conversation page. The page is a skeleton: an empty
     * conversation panel, a header, and a script that opens an SSE connection
     * to {@code /salon/{salonId}/events}. All conversation content arrives via
     * that stream — the page itself carries no contributions.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void getConversation( Context ctx )
            throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        
        // Resolve the authenticated participant from session or cookie.
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        
        // Look up this participant's Salon membership, if any.
        ParticipantManager.SalonParticipantRecord membership = null;
        if (null != participantId)
            membership = participantManager.getSalonParticipant(
                    salonId, participantId );
        
        boolean isAdmin = null != membership
                && ParticipantManager.SalonParticipantRecord.ROLE_ADMIN.equals( membership.role );
        boolean isMember = null != membership;
        
        // Read short description from .salon/short-description.html via FileStore.
        String shortDesc = "";
        try (FileStore store =
                     FileStore.build( programDataDirectory.resolve( "salons" ).resolve( salonId ),
                             null, null ))
        {
            String sd = store.read( ".salon/short-description.html" );
            if (null != sd)
                shortDesc = sd.trim();
        }
        String adminDisplayName = participantManager.getSalonAdminDisplayName( salonId );
        if (null == adminDisplayName)
            adminDisplayName = "";
        else
            adminDisplayName = "(" + adminDisplayName + ")";
        
        // Build header buttons based on role.
        String adminButton = isAdmin
                             ? "<button onclick=\"window.location.href='/admin/" + salonId + "'\">Admin</button>"
                             : "<button onclick=\"alert('Join request sent.')\">Join</button>";
        String memberButton = isMember
                              ? "<button onclick=\"window.location.href='/salons'\">Leave</button>"
                              : "<button onclick=\"window.location.href='/salons'\">Close</button>";
        String contributeButton = isMember
                                  ? "<button id='contribute-btn'>+ Contribute</button>"
                                  : "<button id='contribute-btn' disabled>+ Contribute</button>";
        
        String page = """
                <!DOCTYPE html><html lang="en"><head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>Digital Salon &mdash; %SALON%</title>
                <style>
                  body { font-family: Georgia, serif; margin: 0; display: flex;
                         flex-direction: column; height: 100vh; }
                  header { display: flex; align-items: baseline; gap: 1rem;
                           padding: 0.6rem 1rem; border-bottom: 2px solid #333;
                           flex-shrink: 0; }
                  .salon-name { font-weight: bold; font-size: 1.1em; }
                  .salon-desc { color: #666; font-style: italic; font-size: 0.9em; }
                  .header-buttons { margin-left: auto; display: flex; gap: 0.5rem; }
                  #conversation { flex: 1; overflow-y: auto; padding: 1rem; }
                  #load-more-bar { text-align: center; padding: 0.5rem; }
                  #load-more-btn { font-size: 1rem; padding: 0.4rem 1.5rem; }
                  .contribution { border: 1px solid #ddd; border-radius: 4px;
                          padding: 0.6rem 0.8rem; margin-bottom: 0.6rem; }
                  .contrib-title { display: flex; align-items: baseline; gap: 0.4rem; }
                  .contrib-who { font-weight: bold; }
                  .contrib-time { color: #888; font-size: 0.85em; }
                  .contrib-body { margin-top: 0.3rem; line-height: 1.6; }
                  .contrib-model { color: #888; font-size: 0.85em; font-style: italic; }
                </style>
                </head><body>
                  <header>
                    <span class="salon-name">%SALON%</span>
                    <span class="salon-desc">%DESC%</span>
                    <span class="salon-owner">%OWNER%</span>
                    <div class="header-buttons">
                      %ADMIN_BTN%
                      %MEMBER_BTN%
                      %CONTRIBUTE_BTN%
                    </div>
                  </header>
                  <div id="load-more-bar">
                    <button id="load-more-btn" onclick="loadMore()">↑ Load earlier contributions</button>
                  </div>
                  <div id="conversation"></div>
                <script type="text/javascript">
                  const conversation = document.getElementById( 'conversation' );
                  const rendered = new Map();
                
                  function renderContribution( ack )
                  {
                    if ( rendered.has( ack.contribution_record_id )) return;
                
                    const card = document.createElement( 'div' );
                    card.className = 'contribution';
                    card.dataset.recordId = ack.contribution_record_id;
                
                    const title = document.createElement( 'div' );
                    title.className = 'contrib-title';
                
                    const who = document.createElement( 'span' );
                    who.className = 'contrib-who';
                    who.textContent = ack.display_name;
                    title.appendChild( who );
                
                    if ( ack.model_id )
                    {
                       const modelSpan = document.createElement( 'span' );
                       modelSpan.className = 'contrib-model';
                       modelSpan.textContent = '(including ' + ack.model_id + ')';
                       title.appendChild( modelSpan );
                    }
                
                    const time = document.createElement( 'span' );
                    time.className = 'contrib-time';
                    time.textContent = new Date( ack.timestamp ).toLocaleTimeString();
                    title.appendChild( time );
                
                    const body = document.createElement( 'div' );
                    body.className = 'contrib-body';
                    body.innerHTML = ack.full_content;
                
                    card.appendChild( title );
                    card.appendChild( body );
                
                    insertInOrder( card, ack.contribution_record_id );
                    rendered.set( ack.contribution_record_id, card );
                  }
                
                  function insertInOrder( card, recordId )
                  {
                    const cards = conversation.children;
                    for ( let i = 0; i < cards.length; i++ )
                    {
                      if ( Number( cards[i].dataset.recordId ) > recordId )
                      {
                        conversation.insertBefore( card, cards[i] );
                        return;
                      }
                    }
                    conversation.appendChild( card );
                  }
                
                  const source = new EventSource( '/salon/%SALON_ENC%/events' );
                  source.addEventListener( 'contribution', function( e ) {
                    const acks = JSON.parse( e.data );
                    acks.forEach( renderContribution );
                  } );
                
                  source.addEventListener( 'load-state', function( e ) {
                      const state = JSON.parse( e.data );
                      document.getElementById( 'load-more-btn' ).disabled = !state.has_more;
                  } );
                
                  function loadMore()
                  {
                    const cards = conversation.children;
                    if ( cards.length === 0 ) return;
                    const oldestId = cards[0].dataset.recordId;
                    fetch( '/salon/%SALON_ENC%/history?before=' + oldestId )
                        .then( r => r.text() )
                        .then( data => {
                            const acks = JSON.parse( data );
                            acks.forEach( renderContribution );
                        } );
                  }
                </script>
                </body></html>
                """
                .replace( "%SALON%", salonId )
                .replace( "%SALON_ENC%", salonId.replace( " ", "%20" ) )
                .replace( "%DESC%", shortDesc )
                .replace( "%OWNER%", adminDisplayName )
                .replace( "%ADMIN_BTN%", adminButton )
                .replace( "%MEMBER_BTN%", memberButton )
                .replace( "%CONTRIBUTE_BTN%", contributeButton );
        
        ctx.html( page );
    }
    
    /**
     * Serializes a list of {@link Acknowledgement} objects to
     * {@link ContributionEvent} wire format and pushes them to a single
     * SSE client as a JSON array on a {@code contribution} event.
     *
     * <p>For each Acknowledgement, the display name is resolved via
     * {@link ParticipantManager#findByLoginId(String)} if not already
     * present. Falls back to {@code participantId} if no record is found.
     * {@link #md2html(String)} is applied to {@code fullContent} at this
     * point — the stub returns the input unchanged for MVP.</p>
     *
     * <p>Called both from {@link #handleSseConnect} for initial page load
     * and from {@link #broadcast} for live updates.</p>
     *
     * @param client the SSE client to push to
     * @param acks   the acknowledgements to serialize and send
     */
    private void send( SseClient client, List<Acknowledgement> acks )
    {
        if ( null == acks || acks.isEmpty() )
            return;
        
        List<ContributionEvent> events = new ArrayList<>( acks.size() );
        for ( Acknowledgement ack : acks )
        {
            // Resolve display name — acknowledge() leaves it null when
            // built from ContributionRecords rather than a live interaction.
            String displayName = ack.displayName;
            if ( null == displayName || displayName.isBlank() )
            {
                try
                {
                    ParticipantManager.ParticipantRecord p =
                            participantManager.findParticipant( ack.participantId );
                    displayName = ( null != p ) ? p.displayName : ack.displayName;
                }
                catch ( SQLException e )
                {
                    displayName = ack.displayName;
                }
            }
            
            events.add( new ContributionEvent(
                    ack.contributionRecordId,
                    displayName,
                    ack.timestamp,
                    md2html( ack.fullContent ),
                    null != ack.modelId && !ack.isAiGenerated ? ack.modelId : null ));
        }
        
        try
        {
            String json = objectMapper.writeValueAsString( events );
            client.sendEvent( "contribution", json );
        }
        catch ( JsonProcessingException e )
        {
            log.warning( "send: failed to serialize ContributionEvents: " + e.getMessage() );
        }
    }
    /**
     * Handles the SSE connection at GET /salon/{salonId}/events.
     *
     * <p>Registers the connecting client in {@link #sseClients} under its
     * salonId, then immediately pushes a single hardcoded test contribution
     * so the end-to-end plumbing can be verified. Real contributions from the
     * database replace the hardcoded one in a later iteration.</p>
     *
     * @param client the Javalin SSE client handle
     */
    private void handleSseConnect( SseClient client )
    {
        String salonId = client.ctx().pathParam( "salonId" );
        client.keepAlive();
        
        Integer participantId = client.ctx().sessionAttribute( "participantId" );
        if (null == participantId && null != client.ctx().cookie( "participantId" ))
            participantId = Integer.parseInt( Objects.requireNonNull( client.ctx().cookie( "participantId" ) ) );
        
        sseClients.computeIfAbsent( salonId, key -> new ConcurrentHashMap<>() )
                .put( participantId, client );
        
        final Integer finalParticipantId = participantId;
        client.onClose( () -> {
            Map<Integer, SseClient> clients = sseClients.get( salonId );
            if (null != clients)
            {
                clients.remove( finalParticipantId );
            }
        } );
        
        try
        {
            List<Acknowledgement> acks = contributionManager.acknowledge( salonId, -1, 10 );
            send( client, acks );
        }
        catch (SQLException | IOException e)
        {
            log.warning( "handleSseConnect: failed to load contributions for salon '"
                    + salonId + "': " + e.getMessage() );
        }
    }
    
    /**
     * Handles GET /salon/{salonId}/history?before={recordId}.
     *
     * <p>Loads up to 10 contributions older than {@code beforeRecordId} and
     * pushes them to the requesting participant's SSE stream. If no older
     * contributions exist, pushes a {@code load-state} event to disable the
     * "Load earlier" button.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetHistory( Context ctx ) throws SQLException, IOException
    {
        String salonId     = ctx.pathParam( "salonId" );
        String beforeParam = ctx.queryParam( "before" );
        
        if (null == beforeParam || beforeParam.isBlank())
        {
            ctx.status( HttpStatus.BAD_REQUEST );
            return;
        }
        
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        
        int beforeRecordId = Integer.parseInt( beforeParam );
        
        Map<Integer, SseClient> clients = sseClients.get( salonId );
        SseClient target = (null != clients) ? clients.get( participantId ) : null;
        
        if (null == target)
        {
            ctx.status( HttpStatus.NOT_FOUND );
            return;
        }
        
        List<Acknowledgement> acks =
                contributionManager.acknowledge( salonId, beforeRecordId, 10 );
        
        if (acks.isEmpty())
            target.sendEvent( "load-state", "{\"has_more\": false}" );
        else
            send( target, acks );
        
        ctx.status( HttpStatus.OK );
    }
}
