package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.ContributionEvent;
import com.passkeysoft.digitalsalon.dto.Submission;

import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.sse.SseClient;
import io.javalin.http.staticfiles.Location;
import io.javalin.community.ssl.SslPlugin;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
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
public class Tron implements TronFacade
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

    private final Properties smtpConfig;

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
     * Maps each salonId to the map of SSE clients currently watching that
     * Salon, keyed by participantId. A participant may have more than one
     * live connection at a time (multiple tabs, multiple devices), so each
     * participantId maps to a set of connections rather than a single one —
     * registering a second connection no longer silently evicts the first.
     * Populated when a browser connects to /salon/{salonId}/events, pruned
     * (per-connection, not per-participant) when that connection closes.
     * Read by broadcast() on the MCP thread.
     */
    private final Map<String, Map<Integer, Set<SseClient>>> sseClients = new ConcurrentHashMap<>();

    /**
     * Indexes every live SSE connection by a random per-connection ID,
     * minted in {@link #handleSseConnect} and handed to the browser as the
     * first event on that connection. {@link #sseClients} answers "every
     * connection for this participant in this Salon" (used for fan-out —
     * {@link #broadcast} and {@link #sendError}); this map answers "the one
     * specific connection identified by this ID" (used by
     * {@link #handleGetHistory}, whose paginated results belong to a
     * single browser tab's scroll position, not to every tab a participant
     * happens to have open). Populated and pruned alongside
     * {@link #sseClients} for the same connection.
     */
    private final Map<String, SseClient> connectionsById = new ConcurrentHashMap<>();

    /** Serializes SSE wire-format objects to JSON. Thread-safe; constructed once. */
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String wwwRoot;
    private final SalonController salons;
    private QueueDeQueue queuer;

    private AuthController auth;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    // keytool -genkeypair -alias tron -keyalg RSA -keysize 2048 -validity 365 -keystore tron.p12 -storetype PKCS12 -storepass changeit -dname "CN=com.passkeysoft.digitalsalon"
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
     * @param programDataDirectory root directory for all runtime data:
     *                           participant.db and the salons/ subdirectory.
     * @param sessionSecret secret key for signing session cookies; may be
     *                      null for development (Javalin will use a default)
     * @param smtpConfig    TODO: document me.
     * @throws SQLException if ParticipantManager or ContributionManager
     *                      initialization fails
     */
    public Tron( int port, String wwwRoot, Path programDataDirectory, String sessionSecret,
                 Properties smtpConfig )
            throws SQLException
    {
        this.port = port;

        SslPlugin plugin = new SslPlugin( conf ->
        {
            conf.keystoreFromPath( wwwRoot + "/tron.p12", "changeit" );
            conf.insecurePort = 8080;
            conf.securePort   = 8443;
            conf.redirect     = false;  // redirect HTTP to HTTPS
            conf.sniHostCheck = false;   // disable SNI hostname validation
        } );

        app = Javalin.create( config ->
        {
            // Serve static files from the external filesystem directory.
            // Location.EXTERNAL means the path is resolved on the filesystem,
            // not the classpath, which allows the operator to update HTML/CSS
            // without restarting the server.
            config.staticFiles.add( wwwRoot, Location.EXTERNAL );
            config.registerPlugin( plugin );

            // Request logging for development visibility.
            // TODO: replace with a structured access log when moving to production.
            config.requestLogger.http( ( ctx, ms ) ->
                    log.fine( ctx.method() + " " + ctx.path() + " -> "
                            + ctx.status() + " (" + ms + " ms)" )
            );
        } );

        this.wwwRoot = wwwRoot;
        this.smtpConfig = smtpConfig;
        try
        {
            this.participantManager = new ParticipantManager( programDataDirectory );
            this.contributionManager = new ContributionManager( participantManager, programDataDirectory.resolve( "salons" ) );
            this.programDataDirectory = programDataDirectory;
            this.auth = new AuthController( participantManager, smtpConfig );
            this.salons = new SalonController( participantManager, programDataDirectory, wwwRoot, smtpConfig );
            registerRoutes();
        }
        catch (SQLException exception)
        {
            throw new RuntimeException( exception );
        }
    }

    public void setQueue( QueueDeQueue qdq )
    {
        queuer = qdq;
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
     * <p>This method is the single place where all endpoint registrations
     * appear, in the order defined in Part 10.</p>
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
        app.post(  "/login", auth::handlePostLogin )
            .get(  "/logout", auth::handleLogout )
            .post( "/register", auth::handlePostRegister )
            .post( "/confirm", auth::handlePostConfirm )

            .get(  "/salons", salons::handleGetSalons )
            .post( "/salon/new", salons::handlePostNewSalon )  // In registerRoutes()
            .get(  "/participant/models", salons::handleGetParticipantModels)
            .post( "/participant/model/add", salons::handlePostAddParticipantModel)
            .post( "/admin/model", salons::handlePostAddModel)

            .get(  "/salon/{salonId}",         this::getConversation )
            .post( "/salon/{salonId}/join",    this::handlePostJoin )
            .post( "/salon/{salonId}/approve",       salons::handlePostApproveParticipant )
            .post( "/salon/{salonId}/remove",        salons::handlePostRemoveParticipant )
            .post( "/salon/{salonId}/transcript",   this::handlePostGenerateTranscript )
            .get(  "/salon/{salonId}/participants", this::handleGetSalonParticipants )
            .sse(  "/salon/{salonId}/events",  this::handleSseConnect )
            .get(  "/salon/{salonId}/history", this::handleGetHistory )
            .get(  "/salon/{salonId}/models",  this::handleGetModels )
            .get(  "/salon/{salonId}/files",   this::handleGetFiles )
            .post( "/salon/{salonId}/contribute", this::handlePostContribute );
    }

    // -------------------------------------------------------------------------
    // Presentation helpers
    // -------------------------------------------------------------------------

    private static final com.vladsch.flexmark.util.data.MutableDataSet mdOptions =
            new com.vladsch.flexmark.util.data.MutableDataSet()
                    .set( com.vladsch.flexmark.parser.Parser.EXTENSIONS,
                            java.util.List.of(
                                    com.vladsch.flexmark.ext.tables.TablesExtension.create()
                            ) );
    private static final com.vladsch.flexmark.parser.Parser mdParser =
            com.vladsch.flexmark.parser.Parser.builder( mdOptions ).build();
    private static final com.vladsch.flexmark.html.HtmlRenderer mdRenderer =
            com.vladsch.flexmark.html.HtmlRenderer.builder( mdOptions ).build();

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
        if ( null == markdown ) return null;
        return mdRenderer.render( mdParser.parse( markdown ) );
    }

    @Override
    public void broadcast( List<Acknowledgement> acks )
    {
        if ( null == acks || acks.isEmpty() )
            return;

        // Group by salonId and send to every connection of every watching participant.
        for ( Acknowledgement ack : acks )
        {
            Map<Integer, Set<SseClient>> clients = sseClients.get( ack.salonId );
            if ( null != clients )
                for ( Set<SseClient> connections : clients.values() )
                    for ( SseClient client : connections )
                        send( client, acks );
        }
    }

    /**
     * Sends a {@code processing-error} SSE event to the single connection
     * identified by {@code connectionId}. Called by the MasterControlProgram
     * when a pre-persistence error occurs so that only the connection that
     * made the failing submission is notified — not the participant's other
     * connections, and not other salon watchers.
     *
     * <p>{@code connectionId} is looked up in {@link #connectionsById} and
     * confirmed to actually belong to {@code participantId} in {@code salonId}
     * (via {@link #sseClients}) before being honored, mirroring
     * {@link #handleGetHistory}. If {@code connectionId} is null or blank, or
     * doesn't resolve to a connection owned by this participant (e.g. the
     * originating tab already disconnected), the call is a no-op — there is
     * no safe fallback connection to notify instead.</p>
     *
     * @param salonId       the salon in which the error occurred
     * @param participantId the participant whose submission failed
     * @param connectionId  the connection that made the failing submission
     * @param message       a human-readable description of the error
     */
    public void sendError( String salonId, int participantId, String connectionId, String message )
    {
        if ( null == connectionId || connectionId.isBlank() )
            return;

        SseClient target = connectionsById.get( connectionId );
        Map<Integer, Set<SseClient>> clients = (null != target)
                ? sseClients.get( salonId )
                : null;
        Set<SseClient> ownConnections = (null != clients)
                ? clients.get( participantId )
                : null;

        if ( null == target || null == ownConnections || !ownConnections.contains( target ) )
            return;

        target.sendEvent( "processing-error", "{\"message\":\""
                + message.replace( "\"", "\\\"" ) + "\"}" );
    }

    @Override
    public void setDone( String connectionId )
    {
        if ( null == connectionId || connectionId.isBlank() )
            return;

        SseClient target = connectionsById.get( connectionId );
        if ( null == target )
            return;

        target.sendEvent( "done", "{}" );
    }

    // -------------------------------------------------------------------------
    // Salon conversation page
    // -------------------------------------------------------------------------

    /**
     * Handles GET /salon/{salonId}.
     *
     * <p>Serves the Salon conversation page. The page is a skeleton: an empty
     * conversation panel, a header, and a script that opens an SSE connection
     * to {@code /salon/{salonId}/events}. All conversation content arrives via
     * that stream — the page itself carries no contributions.</p>
     *
     * <p>The page also carries the Edit User Profile dialog's markup and
     * behavior, so a Salon admin can open it for another participant from
     * the Salon Administration dialog. Rather than duplicate that dialog's
     * logic, the same {@code salons.js} served to the Salons list page is
     * read here and inlined via {@code %PROFILE_SCRIPTS%} — the two pages
     * share one script, not two copies of it.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void getConversation( Context ctx )
            throws SQLException, IOException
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
        boolean isParticipant = null != membership
                && ParticipantManager.SalonParticipantRecord.ROLE_PARTICIPANT.equals( membership.role );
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

        // Build header buttons based on role. Admin/Join are mutually
        // exclusive, and +Contribute is shown only for an admin or a full
        // participant — a non-member (or any other role, e.g. "pending")
        // gets Join and no +Contribute at all, not merely a disabled one.
        String adminButton;
        String contributeButton;
        if ( isAdmin )
        {
            adminButton = "<button onclick=\"window.location.href='/admin/" + salonId + "'\">Admin</button>";
            contributeButton = "<button onclick='openContributeDialog(true)'>+ Contribute</button>";
        }
        else if ( isParticipant )
        {
            adminButton = "";
            contributeButton = "<button onclick='openContributeDialog(true)'>+ Contribute</button>";
        }
        else
        {
            adminButton = "<button onclick=\"requestJoin()\">Join</button>";
            contributeButton = "";
        }
        String fullContribButton = isMember
                                   ? "<button type='button' onclick='openContributeDialog(false, document.getElementById(\"full-contribution-dialog\").dataset.modelId || null)'>+ Respond</button>"
                                   : "";
        String memberButton = "<button onclick=\"window.location.href='/salons'\">Leave</button>";
        String page = Files.readString(
                Path.of( wwwRoot ).resolve( ".templates" ).resolve( "contribution.html" ) );
        String scripts = Files.readString(
                Path.of( wwwRoot ).resolve( ".templates" ).resolve( "salons.js" ) );
        String userProfile = Files.readString( Path.of( wwwRoot , ".templates", "apiKeyDialog.html" ));
        String classes = """
    <div><label>Client class<br/>
        <select name="client_class" oninput="updateAddModelButton()">
            <option value="">-- Select --</option>
            <option>ChatCompletionsClient</option>
            <option>ClaudeClient</option>
            <option>DeepSeekClient</option>
            <option>GeminiClient</option>
            <option>OpenAIClient</option>
            <option>OpenAIChatClient</option>
        </select>
        </label>
    </div>
    """;

        page = page.replace( "%SALON%", salonId )
                .replace( "%SALON_ENC%", salonId.replace( " ", "%20" ) )
                .replace( "%DESC%", shortDesc )
                .replace( "%OWNER%", adminDisplayName )
                .replace( "%ADMIN_BTN%", adminButton )
                .replace( "%MEMBER_BTN%", memberButton )
                .replace( "%CONTRIBUTE_BTN%", contributeButton )
                .replace( "%FULL_CONTRIB_BTN%", fullContribButton )
                .replace( "%USER_PROFILE%", userProfile.replace( "%CLIENT_CLASSES%", classes ) )
                .replace( "%SALON_SCRIPTS%", scripts );
        ctx.header( "Cache-Control", "no-store" );
        ctx.html( page );
    }

    // -------------------------------------------------------------------------
    // SSE and history handlers
    // -------------------------------------------------------------------------

    private String getModelName( int modelParticipantId )
    {
        try
        {
            ModelRecord model = participantManager.findModel( modelParticipantId );
            if (null != model)
                return model.modelName;
        }
        catch (SQLException ignore)
        { }
        return null;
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
                    ParticipantRecord p =
                            participantManager.findParticipant( ack.participantId );
                    displayName = ( null != p ) ? p.displayName : ack.displayName;
                }
                catch ( SQLException e )
                {
                    displayName = ack.displayName;
                }
            }
            String files = ack.originalFileName;
            events.add( new ContributionEvent(
                    ack.contributionRecordId,
                    displayName,
                    ack.timestamp,
                    md2html( ack.fullContent ),
                    getModelName( ack.modelParticipantId ),
                    files ));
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
     * Handles POST /salon/{salonId}/join.
     *
     * <p>Records a pending {@code salon_participants} row for the
     * requesting participant and emails every Salon admin. The request
     * sits in {@link SalonParticipantRecord#ROLE_PENDING} until an admin
     * approves it via {@link SalonController#handlePostApproveParticipant} or rejects it
     * via {@link SalonController#handlePostRemoveParticipant} from the Salon
     * Administration dialog.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handlePostJoin( Context ctx )
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        if (null == participantId)
            return;
        try
        {
            ParticipantRecord participant = participantManager.findParticipant( participantId );
            if (null == participant)
                return;

            log.info( "handlePostJoin: participant " + participantId
                    + " asked to join salon '" + salonId + "'" );
            participantManager.addSalonParticipant( salonId, participantId, null, null,
                    "pending" );

            List<SalonParticipantRecord> admins = participantManager.getSalonAdmins(
                    salonId );
            if (!admins.isEmpty())
            {
                Mailer mailer = new Mailer( smtpConfig );
                for (SalonParticipantRecord admin : admins)
                {
                    participant = participantManager.findParticipant(
                            admins.getFirst().participantId );
                    try
                    {
                        mailer.sendEmail( participant.email, "New join request for " + salonId,
                                "Participant " + participantId + " has requested to join " + salonId + "." );
                    }
                    catch (MessagingException e)
                    {
                        // Our SMTP configuration or network is at fault, not the
                        // registrant. Keep the registration; make the failure loud
                        // for the operator since the participant has no way to know
                        // their code never arrived.
                        log.log( Level.SEVERE, "handlePostJoin: failed to notify admin "
                                + participant.displayName + " could not be sent due to a mail "
                                +  " of join request from participant "
                                + participantId, e );
                    }
                }
            }
        }
        catch (SQLException ignore) {}
        ctx.result( "Thank you for your interest, we'll get back to you shortly." );
    }

    /**
     * Handles GET /salon/{salonId}/participants.
     *
     * <p>Returns the Salon's full membership roster — every
     * {@code salon_participants} row, whatever the role — as JSON, for the
     * Salon Administration dialog. Admin-only: the caller's own
     * membership on this Salon must have {@code role = 'admin'}, or the
     * request is rejected without querying the roster.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetSalonParticipants( Context ctx ) throws SQLException, JsonProcessingException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        SalonParticipantRecord caller = (null == participantId)
                ? null
                : participantManager.getSalonParticipant( salonId, participantId );
        if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
        {
            ctx.status( HttpStatus.FORBIDDEN );
            return;
        }

        List<ParticipantManager.SalonRosterEntry> roster =
                participantManager.getSalonRoster( salonId );
        ctx.json( objectMapper.writeValueAsString( roster ) );
    }

    /**
     * Handles the SSE connection at GET /salon/{salonId}/events.
     *
     * <p>Registers the connecting client in {@link #sseClients} under its
     * salonId and participantId — added to that participant's set of
     * connections rather than replacing any connection already registered
     * for them, since a participant may hold more than one live connection
     * at a time (multiple tabs, multiple devices). Also mints a random
     * connection ID, indexes it in {@link #connectionsById}, and sends it
     * to the browser as the very first event on this connection so that
     * requests needing to target this specific connection (see
     * {@link #handleGetHistory}) can identify it. Finally pushes the 10
     * most recent contributions for initial page population.</p>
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

        String connectionId = UUID.randomUUID().toString();

        sseClients.computeIfAbsent( salonId, key -> new ConcurrentHashMap<>() )
                .computeIfAbsent( participantId, key -> ConcurrentHashMap.newKeySet() )
                .add( client );
        connectionsById.put( connectionId, client );

        final Integer finalParticipantId = participantId;
        client.onClose( () -> {
            Map<Integer, Set<SseClient>> clients = sseClients.get( salonId );
            if (null != clients)
            {
                Set<SseClient> connections = clients.get( finalParticipantId );
                if (null != connections)
                    connections.remove( client );
            }
            connectionsById.remove( connectionId );
        } );

        client.sendEvent( "connected", "{\"connectionId\":\"" + connectionId + "\"}" );
/*
        try
        {
            List<Acknowledgement> acks = contributionManager.acknowledge( salonId, -1, 10 );
            send( client, acks );
        }
        catch (SQLException | IOException e)
        {
            log.log( java.util.logging.Level.WARNING,
                    "handleSseConnect: failed to load contributions for salon '" + salonId + "'", e );
        }
 */
    }

    /**
     * Handles GET /salon/{salonId}/history?before={recordId}.
     *
     * <p>Loads up to 10 contributions older than {@code beforeRecordId} and
     * pushes them to exactly the one SSE connection identified by
     * {@code connectionId} — this is a single browser tab's "Load earlier"
     * click, tied to that tab's own scroll position and pagination cursor,
     * so it must not fan out to every connection the requesting participant
     * happens to have open (contrast with {@link #broadcast}, which is
     * always meant to reach every connection). If no older contributions
     * exist, pushes a {@code load-state} event to disable the
     * "Load earlier" button.</p>
     *
     * <p>{@code connectionId} is looked up in {@link #connectionsById} and
     * then confirmed to actually belong to the requesting session's own
     * participantId in this Salon (via {@link #sseClients}) before being
     * honored — this prevents one participant from targeting another
     * participant's connection even if a connection ID were somehow
     * guessed or leaked.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetHistory( Context ctx ) throws SQLException, IOException
    {
        String salonId     = ctx.pathParam( "salonId" );
        String beforeParam = ctx.queryParam( "before" );
        String connectionId = ctx.queryParam( "connectionId" );

        if (null == connectionId || connectionId.isBlank())
        {
            ctx.status( HttpStatus.BAD_REQUEST );
            return;
        }

        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        int beforeRecordId = (null == beforeParam || beforeParam.isBlank())
                ? -1
                : Integer.parseInt( beforeParam );

        SseClient target = connectionsById.get( connectionId );
        Map<Integer, Set<SseClient>> clients = (null != target)
                ? sseClients.get( salonId )
                : null;
        Set<SseClient> ownConnections = (null != clients) ? clients.get( participantId ) : null;

        if (null == target || null == ownConnections || !ownConnections.contains( target ))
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

    // -------------------------------------------------------------------------
    // Contribution dialog support endpoints
    // -------------------------------------------------------------------------

    /**
     * Handles GET /salon/{salonId}/models.
     *
     * <p>Returns a JSON array of model IDs available to the authenticated
     * participant, for populating the model selector in the contribution
     * dialog.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetModels( Context ctx ) throws SQLException, JsonProcessingException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        List<String> models = participantManager.getModelsForParticipant(
                Objects.requireNonNull( participantId ) );
        ctx.json( objectMapper.writeValueAsString( models ) );
    }

    /**
     * Handles GET /salon/{salonId}/files.
     *
     * <p>Returns a JSON array of filenames available in the Salon's file
     * store, for populating the file selector in the contribution dialog.
     * Files in hidden directories ({@code .salon/}, {@code .system/}) are
     * excluded by {@link FileStore#listFiles()}.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handleGetFiles( Context ctx ) throws IOException, JsonProcessingException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        Path   salonDir = programDataDirectory.resolve( "salons" ).resolve( salonId );

        try (FileStore store = FileStore.build( salonDir, null, null ))
        {
            List<String> files = store.listFiles();
            ctx.json( objectMapper.writeValueAsString( files ) );
        }
    }

    /**
     * Handles POST /salon/{salonId}/contribute.
     *
     * <p>Enqueues the submission to the MCP for processing. Returns the
     * current queue depth so the client can display a position indicator.
     * The actual contribution broadcast arrives via SSE when the MCP
     * processes the submission.</p>
     *
     * <p>TODO: construct Submission and call mcp.submit() when the MCP
     * service thread is implemented. Currently returns a stub response.</p>
     *
     * @param ctx the Javalin request/response context
     */
    private void handlePostContribute( Context ctx ) throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        String connectionId = ctx.queryParam( "connectionId" );

        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        if (null == participantId)
        {
            ctx.json( "{\"redirect\": \"/?login=required&next=/salon/"
                    + salonId.replace( " ", "%20" ) + "\"}" );
            return;
        }

        String       utterance = ctx.formParam( "utterance" );
        String       modelId   = ctx.formParam( "model_id" );
        List<String> fileNames = ctx.formParams( "file_names" );
        boolean useWebSearch = "true".equals( ctx.formParam( "use_web_search" ) );

        // Empty string from the "None" option should be treated as null.
        if (null != modelId && modelId.isBlank())
            modelId = null;

        Submission submission = new Submission(
                salonId,
                participantId,
                connectionId,
                utterance,
                modelId,
                fileNames.isEmpty() ? null : fileNames,
                useWebSearch,
                null );   // customInstruction — TODO: wire up instruction dialog

        int queueDepth = queuer.submit( submission );
        ctx.json( "{\"queue_depth\": " + queueDepth + "}" );
    }

    /**
     * Handles POST /salon/{salonId}/transcript. In this file instead of SalonController.java
     * for convenience only so we can have access to contributionManager.
     *
     * <p>Compiles every current (non-superseded) contribution in the Salon
     * into a plain-text transcript and returns it as a file download.
     * Tool calls and tool results are omitted as internal plumbing; a
     * failed contribution (one carrying a {@code failureReason}) is
     * rendered via {@code ContributionRecord#getScarDescription()} instead
     * of its utterance. Admin-only, mirroring the check in
     * {@code Tron#handleGetSalonParticipants}.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostGenerateTranscript( Context ctx ) throws SQLException
    {
    }


}
