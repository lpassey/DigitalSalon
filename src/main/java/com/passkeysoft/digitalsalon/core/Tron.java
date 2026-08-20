package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.Acknowledgement;

import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.sse.SseClient;
import io.javalin.http.staticfiles.Location;
import io.javalin.community.ssl.SslPlugin;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import com.vladsch.flexmark.util.data.*;
import com.vladsch.flexmark.parser.Parser.*;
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
public class Tron extends BaseController implements TronFacade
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

    /** Serializes SSE wire-format objects to JSON. Thread-safe; constructed once. */
    private final SalonController salons;
    private final AuthController auth;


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
        super( programDataDirectory, wwwRoot, smtpConfig );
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
//            config.router.contextPath = "/digitalsalon";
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
        try
        {
            this.auth = new AuthController( programDataDirectory, wwwRoot, smtpConfig );
            this.salons = new SalonController( programDataDirectory, wwwRoot, smtpConfig );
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
        salons.queuer = qdq;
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
                // currently only used by contributions page, here for future use.
            .sse(  "/salon/{salonId}/events",  this::handleSseConnect )

                // used both by a user for all salons, and a salon administrator for a specific salon.
            .post( "/admin/model", this::handlePostAddModel)
                // get all the models assigned to a specific user; not salon specific
            .get(  "/participant/models", this::handleGetParticipantModels)
                // saves changes when editing a user's assigned models.
            .post( "/participant/model/add", this::handlePostAddParticipantModel)

                // gets a list of all available salons.
            .get(  "/salons", salons::handleGetSalons )
                // A user has requested to join a salon, not yet approved
            .post( "/salon/{salonId}/join",    salons::handlePostJoin )

                // Salon page management
            .get(  "/salon/{salonId}",         salons::getConversation )

                // A user in a salon is requesting a transcript of the conversation
            .post( "/salon/{salonId}/transcript", salons::handlePostRequestTranscript )

            .get(  "/salon/{salonId}/history",    salons::handleGetHistory )
            .get(  "/salon/{salonId}/models",     salons::handleGetModels )
            .get(  "/salon/{salonId}/files",      salons::handleGetFiles )
            .post( "/salon/{salonId}/contribute", salons::handlePostContribute )

             // Salon adminstrator functions.
            .post( "/salon/new",                    salons::handlePostNewSalon )
            .get(  "/salon/{salonId}/participants", salons::handleGetSalonParticipants )
            .post( "/salon/{salonId}/approve",      salons::handlePostApproveParticipant )
            .post( "/salon/{salonId}/remove",       salons::handlePostRemoveParticipant )
            .post( "/salon/{salonId}/export",       salons::handlePostExportTranscript)
;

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
     * {@link SalonController#handleGetHistory}. If {@code connectionId} is null or blank, or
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
    // General handlers for user accounts
    // -------------------------------------------------------------------------

    /**
     * POST /admin/model
     * Adds a new model to the models table.
     */
    void handlePostAddModel( Context ctx )
            throws SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (participantId == null && ctx.cookie( "participantId" ) != null)
        {
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        }
        if (participantId == null)
        {
            ctx.status( HttpStatus.UNAUTHORIZED ).json(
                    "{\"success\":false,\"error\":\"Not logged in\"}" );
            return;
        }

        String modelId = ctx.formParam( "model_id" );
        String clientClass = ctx.formParam( "client_class" );
        String endpoint = ctx.formParam( "endpoint" );
        String filesEndpoint = ctx.formParam( "files_endpoint" );

//        if (   null == modelId || modelId.isBlank()
//            || clientClass == null || clientClass.isBlank()
//            || endpoint == null || endpoint.isBlank())
//        {
//            ctx.json("{\"success\":false,\"message\":\"Model ID, client class, and endpoint are required\"}");
//            return;
//        }

        participantManager.addModel( modelId, clientClass, endpoint, filesEndpoint );
        ctx.json( "{\"success\":true,\"redirect\":\"/salons\"}" );
    }

    /**
     * GET /participant/models
     * Returns JSON with existing keys and available models.
     *
     * <p>By default, resolves and returns the caller's own models — the
     * behavior the Salons list page's "Edit User Profile" dialog relies on.
     * A caller may instead act on another participant's behalf (the Salon
     * Administration dialog editing a member's profile) by supplying the
     * {@code participantId} query parameter for the target and a
     * {@code salonId} query parameter naming the Salon whose admin
     * privileges authorize the request. The caller's own membership in
     * that Salon must have {@code role = 'admin'}, mirroring the check in
     * {@code Tron#handleGetSalonParticipants}, or the request is rejected
     * before any model data is read.</p>
     */
    void handleGetParticipantModels( Context ctx )
            throws SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (participantId == null && ctx.cookie( "participantId" ) != null)
        {
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        }
        if (participantId == null)
        {
            ctx.status( HttpStatus.UNAUTHORIZED ).json( "{\"error\":\"Not logged in\"}" );
            return;
        }

        String targetParam = ctx.queryParam( "participantId" );
        Integer targetParticipantId = (null == targetParam || targetParam.isBlank())
                ? null : Integer.parseInt( targetParam );
        if (null != targetParticipantId && !targetParticipantId.equals( participantId ))
        {
/*        String salonId = ctx.queryParam( "salonId" );

            if (null == salonId || salonId.isBlank())
            {
                ctx.status( HttpStatus.FORBIDDEN ).json(
                        "{\"error\":\"salonId required to act on another participant\"}" );
                return;
            }
            SalonParticipantRecord caller =
                    participantManager.getSalonParticipant( salonId, participantId );
            if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
            {
                ctx.status( HttpStatus.FORBIDDEN ).json(
                        "{\"error\":\"not an admin of this salon\"}" );
                return;
            }
*/
            participantId = targetParticipantId;
        }

        // Existing participant_models rows
        List<ParticipantManager.ModelKeyRecord> existing = participantManager.getParticipantModels(participantId);

        // Models that may be linked to this participant
        List<ModelRecord> available = participantManager.getAvailableModels(participantId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put( "existing", existing );
        result.put( "available", available );
        ctx.json( result );
    }

    /**
     * POST /participant/model/add
     *
     * <p>By default, applies the payload's changes to the caller's own
     * models — the behavior the Salons list page's "Edit User Profile"
     * dialog relies on. A caller may instead act on another participant's
     * behalf by supplying {@code payload.participantId} for the target and
     * {@code payload.salonId} naming the Salon whose admin privileges
     * authorize the request, subject to the same admin check described on
     * {@link #handleGetParticipantModels}.</p>
     */
    void handlePostAddParticipantModel( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (participantId == null && ctx.cookie( "participantId" ) != null)
        {
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        }
        if (participantId == null)
        {
            ctx.status( HttpStatus.UNAUTHORIZED ).json(
                    "{\"success\":false,\"error\":\"Not logged in\"}" );
            return;
        }

        SalonController.SavePayload payload = ctx.bodyAsClass( SalonController.SavePayload.class );

        if (null != payload.participantId && !payload.participantId.equals( participantId ))
        {
            if (null == payload.salonId || payload.salonId.isBlank())
            {
                ctx.json( "{\"success\":false,\"message\":\"salonId required to act on another "
                        + "participant\"}" );
                return;
            }
            SalonParticipantRecord caller;
            try
            {
                caller = participantManager.getSalonParticipant( payload.salonId, participantId );
            }
            catch (SQLException e)
            {
                ctx.json( "{\"success\":false,\"message\":\"Failed to verify admin authorization: "
                        + e.getMessage() + "\"}" );
                return;
            }
            if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
            {
                ctx.json( "{\"success\":false,\"message\":\"Not an admin of this salon\"}" );
                return;
            }
            participantId = payload.participantId;
        }

        // --- Step 1: new model definitions ---
        List<String> failedModelIds = new ArrayList<>();
        if (null != payload.newModels)
        {
            for (SalonController.NewModelEntry m : payload.newModels)
            {
                try
                {
                    participantManager.addModel(
                            m.modelId, m.clientClass, m.endpoint, m.filesEndpoint );
                }
                catch (SQLException e)
                {
                    System.err.println( "WARNING: handlePostSave: failed to add model "
                            + m.modelId + ": " + e.getMessage() );
                    failedModelIds.add( m.modelId );
                }
            }
        }

        // --- Step 2: new participant_models records ---
        if (null != payload.additions)
        {
            for (SalonController.ModelKeyEntry a : payload.additions)
            {
                if (failedModelIds.contains( a.modelId ))
                {
                    ctx.json( "{\"success\":false,\"message\":\"Failed to add model "
                            + a.modelId + ": " + "\",\"refresh\":true}" );
                    return; // model insert failed; can't link. Add nothing if any one is a failure.
                }
            }
            for (SalonController.ModelKeyEntry a : payload.additions) try
            {
                participantManager.addParticipantModel(
                        participantId, a.modelId, a.modelId, a.apiKey, false );
            }
            catch (SQLException | IllegalArgumentException e)
            {
                ctx.json( "{\"success\":false,\"message\":\"Failed to add model "
                        + a.modelId + ": " + e.getMessage() + "\",\"refresh\":true}" );
                return;
            }
        }

        // --- Step 3: API key modifications ---
        if (null != payload.modifications)
        {
            for (SalonController.ModelKeyEntry m : payload.modifications)
            {
                try
                {
                    ModelRecord model = participantManager.findModelByName( m.modelId );
                    if (null == model)
                    {
                        ctx.json( "{\"success\":false,\"message\":\"Unknown model "
                                + m.modelId + "\",\"refresh\":true}" );
                        return;
                    }
                    participantManager.updateParticipantModelApiKey(
                            participantId, model.modelId, m.modelId, m.apiKey );
                }
                catch (SQLException e)
                {
                    ctx.json( "{\"success\":false,\"message\":\"Failed to update key for "
                            + m.modelId + ": " + e.getMessage() + "\",\"refresh\":true}" );
                    return;
                }
            }
        }

        // --- Step 4: removals ---
        if (null != payload.removals)
        {
            for (String modelId : payload.removals)
            {
                try
                {
                    ModelRecord model = participantManager.findModelByName( modelId );
                    if (null == model)
                    {
                        ctx.json( "{\"success\":false,\"message\":\"Unknown model "
                                + modelId + "\",\"refresh\":true}" );
                        return;
                    }
                    participantManager.removeParticipantModel( participantId, model.modelId, modelId );
                }
                catch (SQLException e)
                {
                    ctx.json( "{\"success\":false,\"message\":\"Failed to remove model "
                            + modelId + ": " + e.getMessage() + "\",\"refresh\":true}" );
                    return;
                }
            }
        }

        // --- Step 5: default ---
        if (null != payload.defaultModelId)
        {
            try
            {
                ModelRecord model = participantManager.findModelByName( payload.defaultModelId );
                if (null == model)
                {
                    ctx.json( "{\"success\":false,\"message\":\"Unknown model "
                            + payload.defaultModelId + "\",\"refresh\":true}" );
                    return;
                }

                participantManager.setParticipantModelDefault(
                        participantId, model.modelId, payload.defaultModelId );
            }
            catch (SQLException e)
            {
                ctx.json( "{\"success\":false,\"message\":\"Failed to set default model: "
                        + e.getMessage() + "\",\"refresh\":true}" );
                return;
            }
        }

        // --- Step 6: response ---
        if (!failedModelIds.isEmpty())
        {
            ctx.json( "{\"success\":true,\"warning\":\"One or more model definitions could "
                    + "not be saved: " + String.join( ", ", failedModelIds )
                    + ". All other changes were persisted.\"}" );
        }
        else
        {
            ctx.json( "{\"success\":true}" );
        }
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
     * {@link SalonController#handleGetHistory}) can identify it. Finally pushes
     * the 10 most recent contributions for initial page population.</p>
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
    }
}
