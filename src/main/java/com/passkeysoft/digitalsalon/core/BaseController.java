package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.ContributionEvent;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import io.javalin.http.Context;
import io.javalin.http.sse.SseClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Shared state and behavior for the Digital Salon's request handlers
 * ({@link Tron}, {@link AuthController}, {@link SalonController}).
 *
 * <p>All three classes handle Javalin routes against the same
 * {@link ParticipantManager}, need the same SMTP configuration to send
 * mail, and resolve the calling participant's identity from the session
 * (falling back to a cookie) the same way. This class exists to hold
 * that shared state once instead of once per subclass, and to construct
 * a single {@link Mailer} per controller instead of one per call site.</p>
 *
 * <p>{@link #log} is bound to the concrete subclass's name via
 * {@code getClass()} in the constructor, so each subclass logs under its
 * own category without having to declare its own {@code Logger} field.</p>
 */
abstract class BaseController
{
    // -------------------------------------------------------------------------
    // Presentation helpers
    // -------------------------------------------------------------------------

    private static final MutableDataSet mdOptions =
            new MutableDataSet()
                    .set( Parser.EXTENSIONS,
                            java.util.List.of(
                                    TablesExtension.create()
                            ) );

    protected static final Parser mdParser =
            Parser.builder( mdOptions ).build();

    protected static final HtmlRenderer mdRenderer =
            HtmlRenderer.builder( mdOptions ).build();


    public final ParticipantManager participantManager;

    /**
     * Manages contribution persistence and AIRequest compilation for all
     * Salons. Routes each operation to the correct Salon subdirectory by
     * Salon ID.
     */
    final ContributionManager contributionManager;

    protected final Properties smtpConfig;
    protected final Properties tronConfig;

    protected final Mailer mailer;

    protected static final Logger log = Logger.getLogger( BaseController.class.getName() );

    protected final ObjectMapper objectMapper = new ObjectMapper();

    protected final Path programDataDirectory;
    protected QueueDeQueue queuer;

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
    protected final static Map<String, Map<Integer, Set<SseClient>>> sseClients = new ConcurrentHashMap<>();

    /**
     * Indexes every live SSE connection by a random per-connection ID,
     * minted in {@code Tron#handleSseConnect} and handed to the browser as the
     * first event on that connection. {@link #sseClients} answers "every
     * connection for this participant in this Salon" (used for fan-out —
     * {@link Tron#broadcast} and {@link Tron#sendError}); this map answers "the one
     * specific connection identified by this ID" (used by
     * {@link SalonController#handleGetHistory}, whose paginated results belong to a
     * single browser tab's scroll position, not to every tab a participant
     * happens to have open). Populated and pruned alongside
     * {@link #sseClients} for the same connection.
     */
    protected final static Map<String, SseClient> connectionsById = new ConcurrentHashMap<>();

    protected BaseController( Path programDataDirectory, Properties tronConfig, Properties smtpConfig )
            throws SQLException
    {
        this.participantManager = new ParticipantManager( programDataDirectory );
        this.contributionManager = new ContributionManager( participantManager,
                programDataDirectory.resolve( "salons" ));

        this.programDataDirectory = programDataDirectory;
        this.smtpConfig = smtpConfig;
        this.tronConfig = tronConfig;
        this.mailer = new Mailer( smtpConfig );
    }

    /**
     * Resolves the calling participant's identity for a request.
     *
     * <p>Checks the {@code participantId} session attribute first, then
     * falls back to the {@code participantId} cookie. Returns null if
     * neither is present — callers are responsible for deciding what an
     * unauthenticated request means for their own endpoint.</p>
     *
     * @param ctx the Javalin request/response context
     * @return the calling participant's ID, or null if not authenticated
     */
    protected Integer resolveParticipantId( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if ( null == participantId && null != ctx.cookie( "participantId" ) )
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        return participantId;
    }

    protected SalonParticipantRecord getCaller( Context ctx )
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        Integer participantId = resolveParticipantId( ctx );
        try
        {
            return (  null == participantId)
                    ? null
                    : participantManager.getSalonParticipant( salonId, participantId );
        }
        catch (SQLException e)
        {
            return null;
        }
    }

    /**
     * Converts a Markdown string to an HTML string for inclusion in SSE
     * events and history responses.
     *
     * <p>When Markdown conversion is needed, replace the body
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

    protected String getModelName( int modelParticipantId )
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
     * <p>Called both from {@code Tron#handleSseConnect} for initial page load
     * and from {@link Tron#broadcast} for live updates.</p>
     *
     * @param client the SSE client to push to
     * @param acks   the acknowledgements to serialize and send
     */
    protected void send( SseClient client, List<Acknowledgement> acks )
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
                    files, ack.failureReason ));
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
     * Writes {@code content} to {@code target}, creating any missing parent
     * directories first. Shared by every handler that persists text content
     * under the salons directory tree.
     *
     * @param target  the file to write
     * @param content the text to write
     * @throws IOException if the write fails
     */
    private void saveFile( Path target, String content ) throws IOException
    {
        Files.createDirectories( target.getParent() );
        Files.writeString( target, content );
    }
}
