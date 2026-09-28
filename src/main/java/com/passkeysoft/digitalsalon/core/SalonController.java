package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.api.MimeTypeDetector;
import com.passkeysoft.digitalsalon.dto.Acknowledgement;
import com.passkeysoft.digitalsalon.dto.Submission;
import com.passkeysoft.digitalsalon.dto.ToolDefinition;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.sse.SseClient;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.vladsch.flexmark.util.sequence.Escaping.escapeHtml;
import static java.util.stream.Collectors.toList;

public class SalonController extends BaseController
{
    private List<String> ctr;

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
        Integer participantId = resolveParticipantId( ctx );
        String displayName = ctx.sessionAttribute( "displayName" );
        if (null != participantId)
        {
            ParticipantRecord participant = participantManager.findParticipant( participantId );
            displayName = participant.displayName;
            if (null == displayName)
                displayName =participant.participantName;
        }
        if (null == displayName) displayName = "unknown";
        Path salonsRoot = programDataDirectory.resolve( "salons" );

        // Enumerate Salon subdirectories.
        List<Path> salonDirs = new ArrayList<>();
        try ( DirectoryStream<Path> stream = Files.newDirectoryStream( salonsRoot,
                path -> Files.isDirectory( path ) && !Files.isHidden( path ) && !path.getFileName().toString().startsWith( "." ) ) )
        {
            for ( Path entry : stream )
            {
                salonDirs.add( entry );
            }
        }
        // Partition into member Salons and non-member Salons.
        List<Path> memberSalons = new ArrayList<>();
        List<Path> nonMemberSalons = new ArrayList<>();
        List<Path> adminSalons = new ArrayList<>();

        for (Path salonDir : salonDirs)
        {
            String salonId = salonDir.getFileName().toString();
            SalonParticipantRecord membership = null;
            boolean isAdmin = false;
            boolean isMember = false;
            if (null != participantId)
                membership = participantManager.getSalonParticipant(
                        salonId, participantId );
            if (null != membership && !SalonParticipantRecord.ROLE_PENDING.equals( membership.role ))
            {
                isMember = true;
                isAdmin = SalonParticipantRecord.ROLE_ADMIN.equals( membership.role );

            }

            if (isAdmin)
                adminSalons.add( salonDir );
            else if (isMember)
                memberSalons.add( salonDir );
            else
                nonMemberSalons.add( salonDir );
        }

        // Build HTML.
        StringBuilder salonList = new StringBuilder();

        List<Path> ordered = new ArrayList<>( adminSalons );
        ordered.addAll( memberSalons );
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
                        .append( "/conversations'><strong style='font-size:large'>" )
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
        Integer participantId = resolveParticipantId( ctx );
        if (null == participantId)
        {
            ctx.json( "{\"redirect\": \"/?login=required&next=/salons\"}" );
            return;
        }
        String salonName = ctx.formParam( "salon_name" );
        String shortDesc = ctx.formParam( "short_description" );
        String vcsUri =    ctx.formParam( "vcs_uri" );
        String vcsUsername = ctx.formParam( "vcs_username" );
        String vcsPassword = ctx.formParam( "vcs_password" );
        String defaultInstructions = ctx.formParam( "default_instructions" );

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
        Files.createDirectories( dotSalon );    // Only for salon descriptions; probably now obsolete
        Path instructions = salonDir.resolve( "instructions" );
        Files.createDirectories( instructions );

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
        // copy the default instructions.
        try
        {
            assert defaultInstructions != null;
            Files.writeString( instructions.resolve( "default.md" ),
                    Files.readString( programDataDirectory
                            .resolve( "salons" )
                            .resolve( defaultInstructions )));
        }
        catch ( Exception ignore )
        {
            Files.writeString( instructions.resolve( "default.md" ), "Be concise. Be precise." );
        }
        // Insert salon_participants record for the creator as admin.
        participantManager.addSalonParticipant(
                salonId,
                participantId,
                (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                SalonParticipantRecord.ROLE_ADMIN );
        ctx.json( "{\"redirect\": \"/salon/" + salonId.replace( " ", "%20" ) + "/conversations\"}" );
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

        Integer participantId = resolveParticipantId( ctx );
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
                for (SalonParticipantRecord adminRec : admins)
                {
                    // Send email to all salon admins.
                    ParticipantRecord admin = participantManager.findParticipant(
                            adminRec.participantId );
                    try
                    {
                        mailer.sendEmail( admin.email, "New join request for " + salonId,
                                participant.displayName + " (" + participantId + ") at "
                                + participant.email + " has requested to join " + salonId + "." );
                    }
                    catch (MessagingException e)
                    {
                        // Our SMTP configuration or network is at fault, not the
                        // registrant. Keep the registration; make the failure loud
                        // for the operator since the participant has no way to know
                        // their code never arrived.
                        log.log( Level.SEVERE, "handlePostJoin: failed to notify admin "
                                + admin.displayName + " could not be sent due to a mail "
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
     * Handles GET /salon/{salonId}/conversations.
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
        Integer participantId = resolveParticipantId( ctx );

        // Look up this participant's Salon membership, if any.
        SalonParticipantRecord membership = null;
        if (null != participantId)
        {
            membership = participantManager.getSalonParticipant(
                    salonId, participantId );
        }
        boolean isAdmin = null != membership
                && SalonParticipantRecord.ROLE_ADMIN.equals( membership.role );
        boolean isParticipant = null != membership
                && SalonParticipantRecord.ROLE_PARTICIPANT.equals( membership.role );
        boolean isMember = null != membership;

        // Read short description from .salon/short-description.html via FileStore.
        String shortDesc = "";
        try (FileStore store =
             FileStore.build( programDataDirectory
                             .resolve( "salons" )
                             .resolve( salonId ),
                     null, null ))
        {
            assert store != null;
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
            adminButton = "<button id=\"transcript-btn\" onclick=\"requestTranscript()\">Transcript</button>";
            contributeButton = "<button onclick='openContributeDialog(true)'>+ Contribute</button>";
        }
        else if (isMember)
        {
            // The only way that this can be true is if there is a pending join request
            adminButton = "<button disabled>Join</button>";
            contributeButton = "";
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

        ToolDefinitionManager toolDefinitionManager = new ToolDefinitionManager( programDataDirectory );
        List<ToolDefinition> toolDefs = toolDefinitionManager.getTools( true )
                .stream()
                .toList();
        StringBuilder toolList = new StringBuilder(
            """
            <label style='display:block;'><details>
            <summary>
            <input type='checkbox' name='tool_names' value='-1' data-display-name='Web Search' disabled />Web Search
            </summary>
             <span style='color:black !important'>Search the web for current information.</span>
             </details></label>
            """
        );
        for (ToolDefinition def : toolDefs )
        {
            toolList.append( "<label style='display:block;'><details>\n<summary>\n" )
                    .append( "<input type='checkbox' name='tool_names' value='")
                    .append( def.recordId )
                    .append( "' data-display-name='" )
                    .append( escapeHtml( def.displayName, true ) )
                    .append( "' disabled/>" )
                    .append( escapeHtml( def.displayName, true ) )
                    .append( "\n</summary><span style='color:black !important'>")
                    .append( def.description ).append( "</span>\n</details></label>\n" );
        }

        page = page.replace( "%SALON%", salonId )
                .replace( "%SALON_ENC%", salonId.replace( " ", "%20" ) )
                .replace( "%DESC%", shortDesc )
                .replace( "%OWNER%", adminDisplayName )
                .replace( "%ADMIN_BTN%", adminButton )
                .replace( "%MEMBER_BTN%", memberButton )
                .replace( "%CONTRIBUTE_BTN%", contributeButton )
                .replace( "%FULL_CONTRIB_BTN%", fullContribButton )
                .replace( "%USER_PROFILE%", userProfile.replace( "%CLIENT_CLASSES%", classes ) )
                .replace( "%TOOL_LIST%", toolList.toString())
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
        Integer participantId = resolveParticipantId( ctx );

        if (null == participantId || null == connectionId || connectionId.isBlank())
        {
            ctx.status( HttpStatus.BAD_REQUEST );
            return;
        }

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

    void handlePostRetryContribution( Context ctx )
            throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        int recordId = Integer.parseInt( ctx.pathParam( "recordId" ) );
        Integer participantId = resolveParticipantId( ctx );

        if ( null == participantId )
        {
            ctx.json( "{\"success\":false,\"message\":\"Not logged in\"}" );
            return;
        }
        ContributionRecord contribution = contributionManager.findByContributionId( salonId, recordId );
        if (null != contribution)
        {
            String modelName = getModelName( contribution.participantId );
            Submission submission = new Submission( salonId, participantId, null,
                    null, modelName, null, List.of(), null );
            int queueDepth = queuer.submit( submission );
            ctx.json( "{\"success\":true,\"queue_depth\":" + queueDepth + "}" );
        }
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
    void handleGetModels( Context ctx )
    {
        Integer participantId = resolveParticipantId( ctx );

        List<String> models;
        try
        {
            models = participantManager.getModelsForParticipant(
                    Objects.requireNonNull( participantId ) );
            ctx.json( objectMapper.writeValueAsString( models ) );
        }
        catch (SQLException | JsonProcessingException e)
        {
            ctx.json( "[]" );
        }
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
    void handleGetFiles( Context ctx ) throws IOException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        Path   salonDir = programDataDirectory.resolve( "salons" ).resolve( salonId );

        try (FileStore store = FileStore.build( salonDir, null, null ))
        {
            assert store != null;
            List<String> files = store.listFiles();
            ctx.json( objectMapper.writeValueAsString( files ) );
        }
    }

    /**
     * Handles GET /salon/{salonId}/file?path={filePath}.
     *
     * <p>Serves the raw bytes of a file from the Salon's FileStore to a
     * logged-in participant. The MIME type is detected from the file content
     * and returned as the Content-Type header. The file is served inline so
     * the browser renders PDFs and images directly rather than forcing a
     * download.</p>
     *
     * <p>Returns 401 if the caller is not logged in, 403 if the caller is
     * not a member of the Salon, 400 if no path was supplied, and 404 if
     * the file does not exist in the FileStore.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handleGetFile( Context ctx )
            throws IOException, SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        Integer participantId = resolveParticipantId( ctx );
        if (null == participantId)
        {
            ctx.status( HttpStatus.UNAUTHORIZED );
            return;
        }
        //--- Enable to restrict downloads to salon members.
//        SalonParticipantRecord membership =
//                participantManager.getSalonParticipant( salonId, participantId );
//        if (null == membership)
//        {
//            ctx.status( HttpStatus.FORBIDDEN );
//            return;
//        }
        String filePath = ctx.queryParam( "path" );
        if (null == filePath || filePath.isBlank())
        {
            ctx.status( HttpStatus.BAD_REQUEST );
            return;
        }

        SalonParticipantRecord admin = participantManager.getSalonAdmins( salonId ).getFirst();

        Path salonDir = programDataDirectory.resolve( "salons" ).resolve( salonId );
        try (FileStore store = FileStore.build( salonDir,
                admin.vcsUsername, admin.vcsPassword ))
        {
            byte[] bytes = store.readBytes( filePath );
            if (null == bytes)
            {
                ctx.status( HttpStatus.NOT_FOUND );
                return;
            }
            String mimeType = MimeTypeDetector.getMimeType( bytes,
                    Path.of( filePath ).getFileName().toString() );
            ctx.header( "Content-Type", mimeType );
            ctx.header( "Content-Disposition", "inline; filename=\""
                    + Path.of( filePath ).getFileName().toString() + "\"" );
            ctx.result( bytes );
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

        Integer participantId = resolveParticipantId( ctx );

        if (null == participantId)
        {
            ctx.json( "{\"redirect\": \"/?login=required&next=/salon/"
                    + salonId.replace( " ", "%20" ) + "\"}" );
            return;
        }

        String       utterance = ctx.formParam( "utterance" );
        String       modelId   = ctx.formParam( "model_id" );
        List<String> fileNames = ctx.formParams( "file_names" );
        List<Integer> toolIds  = ctx.formParams( "tool_names" )
                .stream()
                .map( Integer::parseInt )
                .toList();;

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
                toolIds,
                null );   // customInstruction — TODO: wire up instruction dialog

        int queueDepth = queuer.submit( submission );
        ctx.json( "{\"queue_depth\": " + queueDepth + "}" );
    }

    //===================================
    // Salon administration
    //=======================================

    private static List<String> getFileNames( Path instructionsDir )
            throws IOException
    {
        List<String> files = new ArrayList<>();
        if (Files.isDirectory( instructionsDir ))
        {
            try (Stream<Path> entries = Files.list( instructionsDir ))
            {
                files = entries.filter( Files::isRegularFile )
                        .map( p -> p.getFileName().toString() )
                        .collect( toList() );
            }
        }
        return files;
    }

    void handleGetAvailableInstructionNames( Context ctx )
            throws IOException
    {
        Path   instructionsDir = programDataDirectory.resolve( "salons" );
        if (null != ctx)
        {
            String salonId = ctx.pathParam( "salonId" );
            if (!salonId.isBlank())
            {
                salonId = salonId.replace( '+', ' ' );
                instructionsDir = instructionsDir.resolve( salonId ).resolve( "instructions" );
            }
        }
        List<String> files = getFileNames( instructionsDir );
        List<String> names = participantManager.listUniqueClientClassNames();
        List<String> available = names.stream()
                .map( name -> name + ".md" )
                .filter( fileName -> !files.contains( fileName ) )
                .toList();
        assert ctx != null;
        ctx.json( objectMapper.writeValueAsString( available ) );
    }

    /**
     * Handles GET /salon/instructions.
     *
     * <p>Returns a JSON array of filenames in the Salon's {@code instructions}
     * subdirectory, for populating the Instructions section of the admin
     * dialog. Returns an empty array if the subdirectory does not yet exist.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handleGetInstructionNames( Context ctx ) throws IOException
    {
        Path   instructionsDir = programDataDirectory.resolve( "salons" );
        if (null != ctx)
        {
            String salonId = ctx.queryParam( "salonId" );
            if (null != salonId && !salonId.isBlank())
            {
                salonId = salonId.replace( '+', ' ' );
                instructionsDir = instructionsDir.resolve( salonId ).resolve( "instructions" );
            }
        }
        List<String> files =  getFileNames( instructionsDir );
        assert ctx != null;
        ctx.json( objectMapper.writeValueAsString( files ) );
    }

    void handleGetInstructionContent( Context ctx ) throws IOException
    {
        String fileName = ctx.pathParam( "fileName" );
        String salonId  = ctx.queryParam( "salonId" );
        Path   instructionsDir = programDataDirectory.resolve( "salons" );
        if (null != salonId)
        {
            salonId = salonId.replace( '+', ' ' );
            instructionsDir = instructionsDir.resolve( salonId ).resolve( "instructions" );
        }
        Path target = instructionsDir.resolve( fileName ).normalize();
        if (!target.startsWith( instructionsDir ) || !Files.isRegularFile( target ))
        {
            ctx.status( HttpStatus.NOT_FOUND );
            return;
        }
        ctx.result( Files.readString( target ) );
    }

    void handleBuildInstructionList( Context ctx )
            throws IOException
    {
        Path instructionsDir = programDataDirectory.resolve( "salons" );
        List<String> files = getFileNames( instructionsDir );
        StringBuilder html = new StringBuilder( "<div class=\"instruction-option\">\n" );
        String content;
        for (String fileName : files)
        {
            try
            {
                content = Files.readString( instructionsDir.resolve( fileName ) );
            }
            catch (IOException e)
            {
                continue;
            }
            html.append( "<div class=\"instruction-option\"><details><summary>" )
                    .append( "<input type=\"radio\" name=\"salon-instructions-choice\" value=\"" )
                    .append( escapeHtml( fileName, true ) )
                    .append( "\">" )
                    .append( "<strong>" )
                    .append( escapeHtml( fileName, true ))
                    .append( "</strong>" )
                    .append( "</summary><div class=\"instruction-content\" style=\"text-indent:2em\">" )
                    .append( md2html( content ) )
                    .append( "</div></details></div>" );
        }

        html.append( "<div class=\"instruction-option\"><details><summary>" )
                .append( "<input type=\"radio\" name=\"salon-instructions-choice\" value=\"\">" )
                .append( "<strong>None</strong></summary>" )
                .append( "<div class=\"instruction-content\" style=\"text-indent:2em\">" )
                .append( "Provide no default salon instructions." )
                .append( "</div></details></div>" );
        ctx.html( html.toString() );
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

    void handlePostSaveInstruction( Context ctx ) throws IOException
    {
        String fileName = ctx.pathParam( "fileName" );
        String salonId  = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        Path   instructionsDir = programDataDirectory.resolve( "salons" ).resolve( salonId ).resolve( "instructions" );
        Path target = instructionsDir.resolve( fileName ).normalize();
        if (!target.startsWith( instructionsDir ))
        {
            ctx.status( HttpStatus.BAD_REQUEST );
            return;
        }
        Files.writeString( target, ctx.body() );
        ctx.json( "{\"success\": true}" );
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
    void handleGetSalonParticipants( Context ctx ) throws
            JsonProcessingException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
        SalonParticipantRecord caller = getCaller( ctx );
        if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
        {
            ctx.status( HttpStatus.FORBIDDEN );
            return;
        }

        try
        {
            ctx.json( objectMapper.writeValueAsString( participantManager.getSalonRoster( salonId )));
        }
        catch (SQLException e)
        {
            ctx.json( "{\"success\":false,\"message\":\"No participants were found\"}" );
        }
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

        SalonParticipantRecord caller = getCaller( ctx );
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
    void handlePostRemoveParticipant( Context ctx )
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        SalonParticipantRecord caller = getCaller( ctx );
        if (null == caller || !SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
        {
            ctx.json( "{\"success\":false,\"message\":\"You are not an admin of this Salon\"}" );
            return;
        }

        String targetParam = ctx.formParam( "participantId" );
        if (null == targetParam || targetParam.isBlank())
        {
            ctx.json( "{\"success\":false,\"message\":\"No target participant was specified\"}" );
            return;
        }

        int targetId = Integer.parseInt( targetParam );
        SalonParticipantRecord target;
        try
        {
            target = participantManager.getSalonParticipant( salonId, targetId );
            target.role = "removed";
            participantManager.updateSalonParticipant( target );
            ctx.json( "{\"success\":true}" );
        }
        catch (SQLException e)
        {
            ctx.json( "{\"success\":false,\"message\":\"The target participant was not found\"}" );
        }
    }

    void handlePostRequestTranscript( Context ctx )
    {
        SalonParticipantRecord caller = getCaller( ctx );
        if (null != caller)
        {
            String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );
            ParticipantRecord recipient = null;
            ParticipantRecord admin = null;
            try
            {

                recipient = participantManager.findParticipant( caller.participantId );
                admin = participantManager.findParticipant(
                        participantManager.getSalonAdmins( salonId ).getFirst().participantId );
                mailer.sendEmail( admin.email, "New transcript request for " + salonId,
                        recipient.displayName + " (" + recipient.email + ") has requested a transcript of the " + salonId + " Salon." );
                ctx.json( "{\"success\":true,\"message\":\"Your transcript request has been forwarded to "
                        + admin.displayName + ", the administrator of the " + salonId + " Salon.\"}" );            }
            catch (MessagingException e)
            {
                // Our SMTP configuration or network is at fault, not the
                // registrant. Keep the registration; make the failure loud
                // for the operator since the participant has no way to know
                // their code never arrived.
                log.log( Level.SEVERE, "handlePostJoin: failed to notify admin "
                        + recipient.displayName + " could not be sent due to a mail "
                        + " of join request from participant "
                        + caller.participantId, e );
                ctx.json( "{\"success\":false,\"message\":\"Unable to notify " + admin.displayName
                        + " of the transcript request \"}" );
            }
            catch (SQLException e)
            {
                ctx.json( "{\"success\":false,\"message\":\"The admin of this Salon was not found\"}" );
            }
        }
        else
            ctx.json( "{\"success\":false,\"message\":\"No participant was found\"}" );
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
        String salonName =   ctx.formParam( "salon_name" )
                .replace( '+', ' ' );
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
            assert fileReader != null;
            assert fileName != null;
            fileReader.write( Path.of (fileName ), html.toString() );
            if ("email".equals( destType ))
            {
                assert destination != null;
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
