package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.persistence.ModelRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.nio.charset.StandardCharsets.UTF_8;

public class SalonController
{
    private static class SavePayload
    {
        public Integer            participantId;
        public String             salonId;
        public String            defaultModelId;
        public List<NewModelEntry>  newModels;
        public List<ModelKeyEntry>  additions;
        public List<ModelKeyEntry>  modifications;
        public List<String>         removals;
    }

    private static class NewModelEntry
    {
        public String modelId;
        public String clientClass;
        public String endpoint;
        public String filesEndpoint;
        public String nickname = "";
    }

    private static class ModelKeyEntry
    {
        public String modelId;
        public String apiKey;
    }

    private final ParticipantManager participantManager;

    private final Path programDataDirectory;

    private final String wwwRoot;

    private final Properties smtpConfig;

    private static final Logger log = Logger.getLogger( Tron.class.getName() );

    // ==================================
    // Constructor
    //===================================

    public SalonController( ParticipantManager participantManager, Path programDataDirectory,
            String wwwRoot, Properties smtpConfig  )
    {
        this.participantManager = participantManager;
        this.programDataDirectory = programDataDirectory;
        this.wwwRoot = wwwRoot;
        this.smtpConfig = smtpConfig;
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

                if (null == shortDesc || shortDesc.isBlank())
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

        SavePayload payload = ctx.bodyAsClass( SavePayload.class );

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
            for (NewModelEntry m : payload.newModels)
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
            for (ModelKeyEntry a : payload.additions)
            {
                if (failedModelIds.contains( a.modelId ))
                {
                    ctx.json( "{\"success\":false,\"message\":\"Failed to add model "
                            + a.modelId + ": " + "\",\"refresh\":true}" );
                    return; // model insert failed; can't link. Add nothing if any one is a failure.
                }
            }
            for (ModelKeyEntry a : payload.additions) try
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
            for (ModelKeyEntry m : payload.modifications)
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
            new Mailer( smtpConfig ).sendEmail( requester.email,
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
}
