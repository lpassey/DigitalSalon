package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.Submission;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.sse.SseClient;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Level;
import java.util.stream.Collectors;

public class SalonController extends BaseController
{
    static class SavePayload
    {
        public Integer            participantId;
        public String             salonId;
        public String             defaultModelId;
        public List<NewModelEntry>  newModels;
        public List<ModelKeyEntry>  additions;
        public List<ModelKeyEntry>  modifications;
        public List<String>         removals;
    }

    static class NewModelEntry
    {
        public String modelId;
        public String clientClass;
        public String endpoint;
        public String filesEndpoint;
        public String nickname = "";
    }

    static class ModelKeyEntry
    {
        public String modelId;
        public String apiKey;
    }

    // ==================================
    // Constructor
    //===================================

    public SalonController(  Path programDataDirectory,
            String wwwRoot, Properties smtpConfig  )
            throws SQLException
    {
        super( programDataDirectory, wwwRoot, smtpConfig );
    }

    // -------------------------------------------------------------------------
    // Salon list handlers
    // -------------------------------------------------------------------------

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
    void handleGetSalons( Context ctx )
            throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String displayName = ctx.sessionAttribute( "displayName" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
        {
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
            ParticipantRecord participant = participantManager.findParticipant( participantId );
            displayName = participant.displayName;
            if (null == displayName) displayName =participant.participantName;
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
        StringBuilder salonList = new StringBuilder();

        List<Path> ordered = new ArrayList<>( memberSalons );
        ordered.addAll( nonMemberSalons );

        for (Path salonDir : ordered)
        {
            String salonId = salonDir.getFileName().toString();
            if (!salonId.startsWith( "." )) // exclude hidden files, if any.
            {
                String shortDesc = "";
                String longDesc = "";

                try // (FileStore reader = FileStore.build( salonDir, null, null ))
                {
                    shortDesc = Files.readString(
                            salonDir.resolve( ".salon/short-description.html" ) );
                } catch (IOException ignore) {}    // couldn't read the file, just move on
                try
                {
                    longDesc = Files.readString(
                            salonDir.resolve( ".salon/description.html" ) );
                } catch (IOException ignore) {}    // couldn't read the file, just move on

                if ( shortDesc.isBlank())
                    shortDesc = "<span>" + salonId + "</span>";

                salonList.append( "\n  <details>\n" )
                        .append( "    <summary><a href='/salon/" )
                        .append( salonId.replace( " ", "%20" ) )
                        .append( "'><strong style='font-size:large'>" )
                        .append( salonId ).append( "</strong></a>:\n" )
                        .append( shortDesc )
                        .append( "</summary>\n" )
                        .append( "    <div class='long'>" ).append( longDesc )
                        .append( "</div>\n" )
                        .append( "  </details><br />\n" );
            }
        }
        // Read the template
        String template = Files.readString(
                Path.of(wwwRoot, ".templates", "salons.html"));
        String scripts = Files.readString( Path.of(wwwRoot, ".templates", "salons.js") );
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

        // Hydrate placeholders
        String html = template
                .replace( "%DISPLAY_NAME%", displayName )
                .replace( "%SALON_LIST%", salonList.toString() )
                .replace( "%USER_PROFILE%", userProfile.replace( "%CLIENT_CLASSES%", classes ))
                .replace( "%SALON_SCRIPTS%", scripts );

       ctx.html( html );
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
    void handlePostNewSalon( Context ctx )
            throws IOException, SQLException
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
        {
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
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
        if (Files.exists( salonDir ))
        {
            ctx.html( "<script>alert('A Salon with that name already exists.');</script>" );
            return;
        }

        // Create directory structure.
        Path dotSalon = salonDir.resolve( ".salon" );
        Files.createDirectories( dotSalon );

        // Write storageUri file if a VCS URI was supplied (bare parent URI, used
        // for initial SVN setup only; overwritten with Salon-scoped URI after commit).
        if (null != vcsUri && !vcsUri.isBlank())
        {
            Files.writeString( salonDir.resolve( "storageUri" ), vcsUri.strip() );
        }
        else
        {
            Files.createDirectories( salonDir.resolve( "files" ) );
        }

        // Write short description file.
        if (null != shortDesc && !shortDesc.isBlank())
        {
            Files.writeString( dotSalon.resolve( "short-description.html" ),
                    shortDesc );
        }

        // Insert salon_participants record for the creator as admin.
        participantManager.addSalonParticipant(
                salonId,
                participantId,
                (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                SalonParticipantRecord.ROLE_ADMIN );
        ctx.json( "{\"redirect\": \"/salon/" + salonId.replace( " ", "%20" ) + "\"}" );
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
    void handlePostJoin( Context ctx )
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
    void getConversation( Context ctx )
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
            adminButton = "<button onclick=\"openAdminDialog()\">Admin</button>";
            contributeButton = "<button onclick='openContributeDialog(true)'>+ Contribute</button>";
        }
        else if ( isParticipant )
        {
            adminButton = "<button onclick=\"requestTranscript()\">Transcript</button>";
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

    /**
     * Handles GET /salon/{salonId}/history?before={recordId}.
     *
     * <p>Loads up to 10 contributions older than {@code beforeRecordId} and
     * pushes them to exactly the one SSE connection identified by
     * {@code connectionId} — this is a single browser tab's "Load earlier"
     * click, tied to that tab's own scroll position and pagination cursor,
     * so it must not fan out to every connection the requesting participant
     * happens to have open (contrast with {@link Tron#broadcast}, which is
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
    void handleGetHistory( Context ctx ) throws SQLException, IOException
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
    void handleGetModels( Context ctx ) throws SQLException, JsonProcessingException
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
    void handleGetFiles( Context ctx ) throws IOException, JsonProcessingException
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
    void handlePostContribute( Context ctx )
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

    //===================================
    // Salon administration
    //=======================================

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
    void handleGetSalonParticipants( Context ctx ) throws SQLException,
            JsonProcessingException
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
     * Handles POST /salon/{salonId}/approve.
     *
     * <p>Flips a pending join request to
     * {@link SalonParticipantRecord#ROLE_PARTICIPANT}. Admin-only,
     * mirroring the check in {@code Tron#handleGetSalonParticipants}. The
     * target's existing SVN credentials, if any, are preserved — only the
     * role changes.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostApproveParticipant( Context ctx ) throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        Integer callerId = ctx.sessionAttribute( "participantId" );
        if (null == callerId && null != ctx.cookie( "participantId" ))
            callerId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        SalonParticipantRecord caller = (null == callerId)
                ? null
                : participantManager.getSalonParticipant( salonId, callerId );
        if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
        {
            ctx.json( "{\"success\":false,\"message\":\"You are not an administrator of this Salon\"}" );
            return;
        }

        String targetParam = ctx.formParam( "participantId" );
        if (null == targetParam || targetParam.isBlank())
        {
            ctx.json( "{\"success\":false,\"message\":\"No participant was specified\"}" );
            return;
        }
        int targetId = Integer.parseInt( targetParam );

        SalonParticipantRecord target = participantManager.getSalonParticipant( salonId, targetId );
        if (null == target)
        {
            ctx.json( "{\"success\":false,\"message\":\"That participant is not a member of "
                    + "this Salon\"}" );
            return;
        }

        participantManager.updateSalonParticipant( salonId, targetId,
                target.vcsUsername, target.vcsPassword, SalonParticipantRecord.ROLE_PARTICIPANT );
        try
        {
            ParticipantRecord requester = participantManager.findParticipant( targetId );
            mailer.sendEmail( requester.email,
                    "You've been approved to join " + salonId,
                    "Your request to join the " + salonId + " Salon has been approved! Welcome!" );
        }
        catch (MessagingException e)
        {
            // Infrastructure/SMTP fault, not the requester's — approval already
            // succeeded, so log loudly rather than fail the request.
            log.log( Level.SEVERE, "handlePostApproveParticipant: failed to notify "
                    + targetId + " of approval", e );
        }

        ctx.json( "{\"success\":true}" );
    }

    /**
     * Handles POST /salon/{salonId}/remove.
     *
     * <p>Deletes the target's {@code salon_participants} row outright —
     * used both to reject a pending join request and to remove an
     * existing participant. Admin-only, mirroring the check in
     * {@code Tron#handleGetSalonParticipants}.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostRemoveParticipant( Context ctx ) throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        Integer callerId = ctx.sessionAttribute( "participantId" );
        if (null == callerId && null != ctx.cookie( "participantId" ))
            callerId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );

        SalonParticipantRecord caller = (null == callerId)
                ? null
                : participantManager.getSalonParticipant( salonId, callerId );
        if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
        {
            ctx.json( "{\"success\":false,\"message\":\"You are not an admin of this Salon\"}" );
            return;
        }

        String targetParam = ctx.formParam( "participantId" );
        if (null == targetParam || targetParam.isBlank())
        {
            ctx.json( "{\"success\":false,\"message\":\"No participant was specified\"}" );
            return;
        }

        int targetId = Integer.parseInt( targetParam );
        SalonParticipantRecord target = participantManager.getSalonParticipant( salonId, targetId );
        target.role = "removed";
        participantManager.updateSalonParticipant( target );
        ctx.json( "{\"success\":true}" );
    }

    void handlePostRequestTranscript( Context ctx ) throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        Integer participantId = ctx.sessionAttribute( "participantId" );
        if (null == participantId && null != ctx.cookie( "participantId" ))
            participantId = Integer.parseInt(
                    Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        ParticipantRecord recipient = participantManager.findParticipant( participantId );
        ParticipantRecord admin = participantManager.findParticipant(
                participantManager.getSalonAdmins( salonId ).getFirst().participantId );
        try
        {
            mailer.sendEmail( admin.email, "New transcript request for " + salonId,
                    recipient.displayName + " has requested a transcript of the " + salonId + " Salon." );
            ctx.json( "{\"success\":true}" );
        }
        catch (MessagingException e)
        {
            // Our SMTP configuration or network is at fault, not the
            // registrant. Keep the registration; make the failure loud
            // for the operator since the participant has no way to know
            // their code never arrived.
            log.log( Level.SEVERE, "handlePostJoin: failed to notify admin "
                    + recipient.displayName + " could not be sent due to a mail "
                    +  " of join request from participant "
                    + participantId, e );
            ctx.json( "{\"success\":false,\"message\":\"Unable to notify " + admin.displayName
                    + " of the transcript request \"}" );
        }
    }


    /**
     * Handles POST /salon/{salonId}/transcript.
     *
     * <p>Compiles every current (non-superseded) contribution in the Salon
     * into a plain-text transcript. Tool calls and tool results are omitted
     * as internal plumbing;
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostExportTranscript( Context ctx ) throws SQLException
    {
        String salonName =   ctx.formParam( "salon_name" ).replace( '+', ' ' );
        String destination = ctx.formParam( "destination" );
        String destType =    ctx.formParam( "destination_type" );

        List<ContributionRecord> contributions = contributionManager.findAll( salonName );
        Map<Integer, ContributionRecord> byRecordId = contributions
                .stream()
                .collect( Collectors
                        .toMap( c -> c.getRecordId(), c -> c ) );

        StringBuilder html = new StringBuilder( "<dl>\n" );
        for ( ContributionRecord contribution : contributions )
        {
            if (contribution.supersededById == 0)
                continue;
            while (contribution.supersededById > 0 )
                contribution = byRecordId.get( contribution.supersededById );
            try
            {
                String displayName = participantManager.findParticipant(contribution.participantId ).displayName;
                String utterance = contribution.getUtterance()
                        .replaceFirst( "^\\[\\d+.*?UTC]\\s*", "" )
                        .replace( "<<<", "" )
                        .replace( ">>", "")
                        .replace( "```", "\n")
                        ;
                html.append( "<dt><h3>" ).append( displayName ).append( "</h3></dt>\n" );
                html.append( "<dd>" ).append( utterance ).append( "</dd>\n" );
            }
            catch (IOException ignore)
            {}
        }
        html.append( "</dl>\n" );

        SalonParticipantRecord admins = participantManager.getSalonAdmins( salonName ).getFirst();
        String username = null == admins ? null : admins.vcsUsername;
        String password = null == admins ? null : admins.vcsPassword;
        Path   salonDir = programDataDirectory.resolve( "salons" ).resolve( salonName );

        try (FileStore fileReader = FileStore.build( salonDir, username, password ))
        {
            String fileName = "email".equals( destType )
                    ? "transcript_" + destination + "_" + Instant.now().toEpochMilli() + ".md"  // Instant.ofEpochMilli( )
                    : destination;
            fileReader.write( Path.of (fileName ), html.toString() );
            if ("email".equals( destType ))
            {
                ParticipantRecord recipient = participantManager.findParticipant( Integer.parseInt( destination ) );
                if (null == recipient || null == recipient.email || recipient.email.isBlank())
                {
                    ctx.json( "{ \"success\":false,\"message\":\"The selected participant has no "
                            + "email address on file. The file was saved as " + fileName + "\"}" );
                    return;
                }
                try
                {
                    mailer.sendEmailWithAttachment( recipient.email, "Salon Transcript: " + salonName,
                            "Attached is the requested transcript for " + salonName + ".",
                            fileReader.readBytes( fileName ), fileName );
                }
                catch (MessagingException e)
                {
                    log.log( Level.SEVERE, "handlePostExportTranscript: failed to email transcript to "
                            + destination, e );
                    ctx.json( "{\"success\":false,\"message\":\"Failed to email the transcript. "
                            + "The file was saved as " + fileName + "\"}" );
                    return;
                }
            }
        }
        ctx.json( "{\"success\":true}" );
    }
}
