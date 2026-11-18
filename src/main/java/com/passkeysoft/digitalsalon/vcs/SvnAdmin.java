package com.passkeysoft.digitalsalon.vcs;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.tmatesoft.svn.core.SVNCommitInfo;
import org.tmatesoft.svn.core.SVNDepth;
import org.tmatesoft.svn.core.SVNErrorCode;
import org.tmatesoft.svn.core.SVNErrorMessage;
import org.tmatesoft.svn.core.SVNException;
import org.tmatesoft.svn.core.SVNURL;
import org.tmatesoft.svn.core.auth.ISVNAuthenticationManager;
import org.tmatesoft.svn.core.internal.io.fs.FSRepositoryFactory;
import org.tmatesoft.svn.core.io.SVNRepository;
import org.tmatesoft.svn.core.io.SVNRepositoryFactory;
import org.tmatesoft.svn.core.wc.ISVNOptions;
import org.tmatesoft.svn.core.wc.SVNClientManager;
import org.tmatesoft.svn.core.wc.SVNRevision;
import org.tmatesoft.svn.core.wc.SVNUpdateClient;
import org.tmatesoft.svn.core.wc.SVNWCUtil;

public class SvnAdmin
{
    /**
     * Returns the storageUri of the Subversion repository for one Salon, creating the
     * repository if it does not exist and adopting it if it does. The repository
     * is a directory named after the Salon inside repositoriesParentDirectory, reached
     * through the file:/// protocol. One repository per Salon is required so that each
     * Salon has its own conf/passwd file and therefore its own credentials
     * for each participant. conf/authz is ignored. Adoption exists in case someone
     * prepopulates the repository before Digital Salon first sees it.
     *
     * @param repositoryDirectory the directory which will hold the eventual repository
     * @param realm A unique identifier for this repository.
     *
     * @return the Salon's storageUri: the URI-encoded file:/// URL of the repository root
     * @throws SVNException if creation failed and nothing usable is there, or if the
     *         existing directory cannot be opened as a repository
     */
    public static synchronized SVNURL createSvnRepository( File repositoryDirectory, String realm )
            throws SVNException
    {
        FSRepositoryFactory.setup();    // enables file:///; harmless if already done
        SVNException creationFailure = null;
        SVNURL repositoryUrl;
        if (!repositoryDirectory.exists())
        {
            try
            {
                SVNRepositoryFactory.createLocalRepository( repositoryDirectory, false, true );
            }
            catch (SVNException exception)
            {
                // Another thread may have created it since the exists() check. Fall
                // through: the open below adopts it if it is now a repository, and
                // otherwise the creation failure, the real cause, is rethrown.
                creationFailure = exception;
            }
        }
        repositoryUrl = SVNURL.fromFile( repositoryDirectory );
        SVNRepository repository = SVNRepositoryFactory.create( repositoryUrl );
        try
        {
            // Adopt: opening the repository and asking for its latest revision proves that
            // the directory really is one, without modifying anything in it.
            repository.getLatestRevision();
        }
        catch (SVNException notARepository)
        {
            throw (null != creationFailure) ? creationFailure : notARepository;
        }
        finally
        {
            repository.closeSession();
        }
        File svnserveConf = new File( new File( repositoryDirectory, "conf" ), "svnserve.conf" );
        try
        {
            addLineToSection( svnserveConf, "[general]", "password-db", "passwd" );
            addLineToSection( svnserveConf, "[general]", "realm", realm );
        }
        catch (IOException ioe)
        {
            throw new SVNException( SVNErrorMessage.create( SVNErrorCode.IO_ERROR, ioe.getMessage(), null, ioe, 0 ));
        }
        return repositoryUrl;
    }

    /**
     * Adds one "key = value" line to a section of an svnserve-style configuration file,
     * unless the section already has a line for that key. Creates the section at the end
     * of the file, or the file itself, if missing. Every other line is written back
     * exactly as it was read. The file is rewritten in place rather than replaced by a
     * temporary file, so its owner and permissions survive; passwd holds clear-text
     * passwords and an administrator may have restricted it.
     *
     * @param key   must be a non-blank string
     * @param value must be a non-blank string
     */
    private static void addLineToSection( File file, String sectionHeader,
            String key, String value ) throws IOException
    {
        if (null == key || key.isBlank() || null == value || value.isBlank())
            return;
        List<String> lines = file.exists()
                ? new ArrayList<>( Files.readAllLines( file.toPath() ) )
                : new ArrayList<>();
        int insertionIndex = -1;    // just after the section's header; -1 if no section
        int deletionIndex = -1;
        boolean inSection = false;
        for (int index = 0; index < lines.size(); index++)
        {
            String line = lines.get( index ).strip();
            if (line.startsWith( "[" ))
            {
                if (inSection)
                {
                    // still in the section but a new one is starting.
                    break;
                }
                inSection = line.equals( sectionHeader );
                if (inSection)
                    insertionIndex = index + 1;
            }
            else if (inSection && !line.isEmpty() && !line.startsWith( "#" ))
            {
                String[] pair = line.split( "=", 2 );
                if (key.equals( pair[0].strip() ))
                {
                    if (null != value && 1 < pair.length && value.equals( pair[1].strip() ))
                        return;
                    // we're replacing this value;
                    deletionIndex = index;
                }
            }
        }
        if (-1 == insertionIndex)   // A line is to be added at the end
        {
            if (!inSection)
            {
                // The section ended without finding the next header. build it instead.
                if (!lines.isEmpty() && !lines.getLast().isBlank())
                {
                    lines.add( "" );
                }
                lines.add( sectionHeader );
            }
            insertionIndex = lines.size();
        }
        if (deletionIndex >= 0)
        {
            lines.remove( deletionIndex );
        }
        lines.add( insertionIndex, key + " = " + value );
        Files.write( file.toPath(), lines );
    }

    /**
     * Adds a user to the passwd file in a repository's conf directory, so that
     * the user can authenticate through svnserve and has the given access to the whole
     * repository. Existing content, including comments and other users, is preserved, and
     * an existing entry for the same name is never modified, in either file. Each file is
     * handled independently. If password is null or empty, only authz is touched: the
     * user is authorized but cannot log in until a passwd entry exists. Synchronized,
     * because two threads rewriting the same file would lose one of the updates.
     * Passwords are stored in clear text, as svnserve's passwd format requires.
     *
     * @param repositoryDirectory the repository file root, the directory that contains conf
     * @param authzAccessLevel    "r" or "rw", written to authz for the whole repository
     */
    public static synchronized String addSvnUser( File repositoryDirectory,
            String username, String password, String authzAccessLevel ) throws IOException
    {
        if (null == password || password.isBlank())
            return username;

        // Names must not contain whitespace or '=' or start with '#' or '['; passwords
        // must survive the parser's trimming of values and fit on one line.
        File confDirectory = new File( repositoryDirectory, "conf" );
        addLineToSection( new File( confDirectory, "passwd" ),
                "[users]", username, password );
//        addLineToSection( new File( confDirectory, "authz" ),
//                "[/]", username, authzAccessLevel );
        return username;
    }

    public static synchronized void checkout( Path workingDir, SVNURL repositoryUrl )
            throws SVNException
    {
         ISVNOptions options = SVNWCUtil.createDefaultOptions(true);

        // Create an SVN client manager.
        SVNClientManager clientManager =
                SVNClientManager.newInstance(options, (ISVNAuthenticationManager) null );
        try
        {
            // Check out the repository.
            SVNUpdateClient updateClient =
                    clientManager.getUpdateClient();

            long checkoutRevision = updateClient.doCheckout(
                    repositoryUrl,
                    workingDir.toFile(),
                    SVNRevision.HEAD,
                    SVNRevision.HEAD,
                    SVNDepth.INFINITY,
                    true );
        }
        finally
        {
            clientManager.dispose();
        }
    }

    static synchronized long addAndCommitAllFiles( Path workingCopyDirectory,
            String authorName, String commitMessage )
    {
        SVNClientManager clientManager = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( authorName, new char[0] ));
        try
        {
            File workingCopyRoot = workingCopyDirectory.toFile();
            // Like "svn add --force.": schedules every unversioned file and
            // directory below the root, and skips anything already versioned.
            clientManager.getWCClient().doAdd( workingCopyRoot, true, false, false,
                    SVNDepth.INFINITY, false, true );
            SVNCommitInfo commitInfo = clientManager.getCommitClient().doCommit(
                    new File[] { workingCopyRoot }, false, commitMessage,
                    null, null, false, false, SVNDepth.INFINITY );
            return commitInfo.getNewRevision();     // -1 when there was nothing to commit
        }
        catch( SVNException ex )
        {
            System.out.println( ex.getMessage());
            return -1;
        }
        finally
        {
            clientManager.dispose();
        }
    }
}
