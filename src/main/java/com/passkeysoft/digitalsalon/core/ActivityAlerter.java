package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import jakarta.mail.MessagingException;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Sends each participant one email per run listing the Salons that have
 * contributions the participant has not yet been alerted about. Intended to
 * be scheduled once every 24 hours, close to 2 a.m., at startup:
 * {@code scheduler.scheduleAtFixedRate( alerter::alert, ... )}.
 *
 * <p>Alert state is {@code salon_participants.last_alerted}, one value per
 * participant per Salon:</p>
 * <ul>
 *   <li>Zero: the participant opted out. Never alerted, never modified here.</li>
 *   <li>Non-zero: epoch milliseconds up to which contributions have been
 *       alerted, seen, or deliberately skipped. A Salon whose most recent
 *       contribution is newer than this value is included in the
 *       participant's next email.</li>
 * </ul>
 *
 * <p>Only admin and participant memberships are considered, and only active
 * human accounts with an email address receive mail. A participant's
 * watermark is advanced only after the email for that participant was handed
 * to the mailer without error, so a failed send is retried at the next run.
 * If SMTP is not configured the mailer skips silently and the watermarks
 * advance anyway, so no backlog accumulates.</p>
 *
 * <p>No exception escapes {@link #alert()}: an escaped exception would
 * silently cancel every future scheduled run.</p>
 */
public class ActivityAlerter
{
    private static final Logger log = Logger.getLogger( ActivityAlerter.class.getName() );

    /** Root of all Salon directories: programDataDirectory/salons. */
    private final Path salonsRootDirectory;

    private final ParticipantManager participantManager;

    private final ContributionManager contributionManager;

    private final Mailer mailer;

    /** Address of the Digital Salon web site, included in every alert. */
    private final String siteUrl;

    /**
     * @param programDataDirectory the program data directory; Salons are
     *                             located in its salons subdirectory
     * @param participantManager   source of memberships and accounts
     * @param contributionManager  source of each Salon's latest contribution
     * @param mailer               sends the alert emails
     * @param siteUrl              the web address placed in each email
     */
    public ActivityAlerter( Path programDataDirectory, ParticipantManager participantManager,
            ContributionManager contributionManager, Mailer mailer, String siteUrl )
    {
        this.salonsRootDirectory = programDataDirectory.resolve( "salons" );
        this.participantManager = participantManager;
        this.contributionManager = contributionManager;
        this.mailer = mailer;
        this.siteUrl = siteUrl;
    }

    /**
     * Runs one alert pass: finds every Salon with contributions newer than a
     * member's watermark, sends each affected participant a single email
     * listing those Salons, and advances the watermarks of the Salons that
     * were listed.
     */
    public void alert()
    {
        Map<Integer, List<String>> salonIdsWithNewContributionsByParticipantId = new LinkedHashMap<>();
        // Fixed once so every watermark written by this run uses the same moment.
        long runStartMillis = Instant.now().toEpochMilli();

        try
        {
            // Enumerate Salon subdirectories.
            List<Path> salonDirs = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream( salonsRootDirectory,
                    path -> Files.isDirectory( path )
//                            && !Files.isHidden( path )
//                            && !path.getFileName().toString().startsWith( "." )
            ))
            {
                for (Path entry : stream)
                {
                    salonDirs.add( entry );
                }
            }
            catch (IOException e)
            {
                log.log( Level.SEVERE, "alert: could not read a Salon directory"
                        + "; the next scheduled run will try again.", e );
            }
            for (Path salonDir : salonDirs)
            {
                String salonId = salonDir.getFileName().toString();
                SalonParticipantRecord membership = null;
                try
                {
                    List<SalonParticipantRecord> members =
                            participantManager.getActiveSalonParticipants( salonId );
                    if (members.isEmpty())
                        continue;
                    ContributionRecord last = contributionManager.findLast( salonId );
                    if (null != last)
                    {
                        Date date = new Date( last.timestamp );
                        for (SalonParticipantRecord member : members)
                        {
                            if (0 < member.lastAlerted && member.lastAlerted < last.timestamp)
                            {
                                // There is a new contribution since the last time this member saw the salon.
                                salonIdsWithNewContributionsByParticipantId
                                        .computeIfAbsent( member.participantId,
                                                key -> new ArrayList<>() )
                                        .add( member.salonId );
                            }
                        }
                    }
                }
                catch (Exception e)
                {
                    log.log( Level.SEVERE, "alert: could not read Salon memberships for "
                            + salonId
                            + "; the next scheduled run will try again.", e );
                }
            }
        }
        catch (Throwable unexpected)
        {
            // Last line of defense: an exception escaping a scheduled task
            // cancels every later run without any notice.
            log.log( Level.SEVERE, "alert: run aborted unexpectedly; "
                    + "the next scheduled run will try again.", unexpected );
            return;
        }
        for (Map.Entry<Integer, List<String>> entry
                : salonIdsWithNewContributionsByParticipantId.entrySet())
        {
            alertParticipant( entry.getKey(), entry.getValue(), runStartMillis );
        }
        System.out.println( "\n" + salonIdsWithNewContributionsByParticipantId.size()
                + " alerts sent at "
                + DateTimeFormatter.ofPattern( "dd-MMM-yyy HH:mm:ss" )
                                   .withZone( ZoneId.systemDefault() )
                                   .format( Instant.ofEpochMilli( runStartMillis)));

    }


    /**
     * Sends one email to a participant covering all of the given Salons, then
     * advances the participant's watermark in each of those Salons. If the
     * send fails, the watermarks are left unchanged and the participant is
     * included again at the next run. A failure here never stops the
     * remaining participants from being alerted.
     *
     * @param participantId                    the participant to alert
     * @param salonIds                         Salons with contributions newer than this participant's watermark
     * @param runStartMillis                   the moment this run began
     */
    private void alertParticipant( int participantId, List<String> salonIds, long runStartMillis  )
    {
        try
        {
            ParticipantRecord participant = participantManager.findParticipant( participantId );
            if (   null == participant
                || !ParticipantRecord.TYPE_HUMAN.equals( participant.participantType )
                || !participant.isActive
                || null == participant.email
                || participant.email.isBlank())
                return;

            StringBuilder body = new StringBuilder( "Hello " ).append( participant.displayName )
                .append( "\n\nThere are new contributions in the following Salons:\n\n" );
            for (String salonId : salonIds)
                body.append( "    " ).append( salonId ).append( "\n" );
            body.append( "\nVisit " ).append( siteUrl ).append( " to read them.\n\n" );
            body.append( "You are receiving this message because you are a member of these Salons.\n" )
                .append( "To stop these messages, log in, open Salon Preferences, "
                    + "and turn off alerts for the Salon.\n" );

            mailer.sendEmail( participant.email, "New contributions in your Salons", body.toString() );

            for (String salonId : salonIds)
                participantManager.updateLastAlerted( salonId, participantId, runStartMillis,false );
        }
        catch (MessagingException e)
        {
            log.log( Level.WARNING, "alertParticipant: could not send the alert for participant "
                    + participantId + "; watermarks unchanged, will retry at the next run.", e );
        }
        catch (SQLException e)
        {
            log.log( Level.WARNING, "alertParticipant: database failure while alerting participant "
                    + participantId + ".", e );
        }
        catch (Throwable unexpected)
        {
            // Last line of defense: an exception escaping a scheduled task
            // cancels every later run without any notice.
            log.log( Level.SEVERE, "alert: run aborted unexpectedly; "
                    + "the next scheduled run will try again.", unexpected );
        }
    }
}