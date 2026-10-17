package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.Record;
import com.passkeysoft.digitalsalon.svn.FileStore;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import jakarta.mail.MessagingException;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.tmatesoft.svn.core.SVNException;

import static com.passkeysoft.digitalsalon.svn.SvnAdmin.addSvnUser;
import static com.passkeysoft.digitalsalon.svn.SvnAdmin.createSvnRepository;
import static com.vladsch.flexmark.util.sequence.Escaping.escapeHtml;
import static java.util.stream.Collectors.toList;

public class SalonAdminController extends BaseController
{
    private volatile boolean webdavAvailable = false;

    boolean isWebdavAvailable()
    {
        return webdavAvailable;
    }

    private OcisAdminClient ocisAdminClient = null;

    // ==================================
    // Constructor
    //===================================

    public SalonAdminController(  Path programDataDirectory,
            Properties tronConfig, Properties smtpConfig  )
            throws SQLException
    {
        super( programDataDirectory, tronConfig, smtpConfig );
        String ocisUri = tronConfig.getProperty( "ocis.uri", "" ).strip();
        if (!ocisUri.isBlank())
        {
            try
            {
                ocisAdminClient = new OcisAdminClient( ocisUri,
                        tronConfig.getProperty( "ocis.admin", "" ),
                        tronConfig.getProperty( "ocis.password", "" ) );
            }
            catch (URISyntaxException | GeneralSecurityException ignore)
            {
                return;
            }
            long webdavLastCheckedMillis = System.currentTimeMillis();
            long waitTime = 5000;
            try
            {
                webdavAvailable = ocisAdminClient.credentialsAreAccepted();
                while (!webdavAvailable
                        && System.currentTimeMillis() - webdavLastCheckedMillis < 60000)
                {
                    try
                    {
                        Thread.sleep( waitTime );
                        waitTime = (long) Math.max( waitTime / 1.5, 500 );
                    }
                    catch (InterruptedException ignore)
                    {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    webdavAvailable = ocisAdminClient.credentialsAreAccepted();
                }
            }
            catch (GeneralSecurityException ignore)
            {
            }
        }
    }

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
        String fileStoreType = ctx.formParam( "file_store_type" );
        ParticipantRecord creator = participantManager.findParticipant( participantId );

        if ("webdav".equals( fileStoreType ) && null != vcsPassword && !vcsPassword.isBlank())
        {
            vcsUsername = ocisAdminClient.sanitizeUser( salonId + "-" + creator.participantName );
            try
            {
                String clientId = ocisAdminClient.createUser( vcsUsername,
                        creator.displayName, creator.email, vcsPassword );
                String spaceId = ocisAdminClient.createSpace( salonId );
                String storageUri = (ocisAdminClient.parsedOcisUri.getScheme().endsWith( "s" )
                        ? "davs://"
                        : "dav://")
                        + ocisAdminClient.parsedOcisUri.getHost() + ":"
                        + ocisAdminClient.parsedOcisUri.getPort()
                        + "/dav/spaces/"
                        + spaceId;
                ocisAdminClient.addSpaceUser( spaceId, clientId, "admin" );
                Files.writeString( salonDir.resolve( "storageUri" ), storageUri );
            }
            catch( IOException ex )
            {
                vcsUsername = null;
                vcsPassword = null;
                Files.createDirectories( salonDir.resolve( "files" ) );
            }
        }
        else if ("subversion".equals( fileStoreType ))
        {
            try
            {
                vcsUri = createSvnRepository( salonDir.resolve( "svn" ).toFile(), salonId );
                Files.writeString( salonDir.resolve( "storageUri" ), vcsUri.strip() );
                vcsUsername = creator.participantName;
                addSvnUser( salonDir.resolve( "svn").toFile(), vcsUsername, vcsPassword, "rw" );
            }
            catch (SVNException ignore )
            {
                Files.createDirectories( salonDir.resolve( "files" ));
            }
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
        if (!participantManager.addSalonParticipant(
                salonId,
                participantId,
                (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                ParticipantManager.SalonParticipantRecord.ROLE_ADMIN ))
        {
            participantManager.updateSalonParticipant( salonId, participantId,
                    (null == vcsUsername || vcsUsername.isBlank()) ? null : vcsUsername,
                    (null == vcsPassword || vcsPassword.isBlank()) ? null : vcsPassword,
                    ParticipantManager.SalonParticipantRecord.ROLE_ADMIN );
        }
        participantManager.updateLastAlerted( salonId, participantId,
                Instant.now().toEpochMilli() + 900000, true );
        ctx.json( "{\"redirect\": \"/salon/" + salonId.replace( " ", "%20" ) + "/conversations\"}" );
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
        ParticipantManager.SalonParticipantRecord caller = getCaller( ctx );
        if (null == caller || !ParticipantManager.SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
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
     * {@link ParticipantManager.SalonParticipantRecord#ROLE_PARTICIPANT}. Admin-only,
     * mirroring the check in {@code Tron#handleGetSalonParticipants}. The
     * target's existing SVN credentials, if any, are preserved — only the
     * role changes.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostApproveParticipant( Context ctx ) throws SQLException
    {
        String salonId = ctx.pathParam( "salonId" ).replace( '+', ' ' );

        ParticipantManager.SalonParticipantRecord caller = getCaller( ctx );
        if (null == caller || !ParticipantManager.SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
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

        ParticipantManager.SalonParticipantRecord target = participantManager.getSalonParticipant( salonId, targetId );
        if (null == target)
        {
            ctx.json( "{\"success\":false,\"message\":\"That participant is not a member of "
                    + "this Salon\"}" );
            return;
        }

        Path salonDir = programDataDirectory.resolve( "salons" )
                .resolve( salonId );
        Path storageUriFile = salonDir
                .resolve( "storageUri" );
        ParticipantRecord requester = participantManager.findParticipant( targetId );
        String welcome = "";
        if (Files.exists( storageUriFile )) try
        {
            String storageUri = Files.readString( storageUriFile ).strip();
            List<ParticipantManager.SalonParticipantRecord> admins = participantManager.getSalonAdmins( salonId );
            if (storageUri.startsWith( "dav://" ) || storageUri.startsWith( "davs://" ))
            {
                target.vcsUsername = ocisAdminClient.sanitizeUser(
                        salonId + "-" + requester.participantName );
                target.vcsPassword = admins.getFirst().vcsPassword;
                String clientId = ocisAdminClient.createUser( target.vcsUsername,
                        requester.displayName, requester.email, target.vcsPassword );
                int idIndex = storageUri.indexOf( "/dav/spaces/" ) + 12;
                String spaceId = storageUri.substring( idIndex, idIndex + 73 );
                ocisAdminClient.addSpaceUser( spaceId, clientId, "admin" );
                welcome += "\n\nYou may access the Salon's WebDAV file repository using the username: "
                        + target.vcsUsername
                        + ((null == target.vcsPassword || target.vcsPassword.isBlank())
                        ? "." : " and the password: " + target.vcsPassword + ".");
            }
            else if (storageUri.startsWith( "svn://" ) || storageUri.startsWith( "file:///" ))
            {
                target.vcsUsername = requester.participantName;
                target.vcsPassword = admins.getFirst().vcsPassword;
                addSvnUser( new File( salonDir.toFile(), "svn" ),
                        target.vcsUsername, target.vcsPassword, "rw" );
                welcome += "\n\nYou may access the Salon's Subversion file repository using the username: "
                        + target.vcsUsername
                        + ((null == target.vcsPassword || target.vcsPassword.isBlank())
                        ? "." : " and the password: " + target.vcsPassword + ".");
            }
        }
        catch (IOException ignore)
        {
            ctx.json( "{\"success\":false,\"message\":\"The repository's user files could not be "
                    + "updated; please try again later\"}" );
            return;
        }

        participantManager.updateSalonParticipant( salonId, targetId,
                target.vcsUsername, target.vcsPassword, ParticipantManager.SalonParticipantRecord.ROLE_PARTICIPANT );
        try
        {
            mailer.sendEmail( requester.email,
                    "You've been approved to join " + salonId,
                    "Your request to join the " + salonId + " Salon has been approved! Welcome!"
                            + welcome );
        }
        catch (MessagingException e)
        {
            // Infrastructure/SMTP fault, not the requester's — approval already
            // succeeded
            ctx.json( "{\"success\":false,\"message\":\"handlePostApproveParticipant: failed to notify "
                    + targetId + " of approval. Manual notification is required.\"}" );
            return;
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

        ParticipantManager.SalonParticipantRecord caller = getCaller( ctx );
        if (null == caller || !ParticipantManager.SalonParticipantRecord.ROLE_ADMIN.equals( caller.role ))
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
        ParticipantManager.SalonParticipantRecord target;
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
                        .toMap( Record::getRecordId, c -> c ) );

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

        ParticipantManager.SalonParticipantRecord admins = participantManager.getSalonAdmins( salonName ).getFirst();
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
