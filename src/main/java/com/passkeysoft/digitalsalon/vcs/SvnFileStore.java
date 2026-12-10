package com.passkeysoft.digitalsalon.vcs;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import com.passkeysoft.digitalsalon.ui.Tron;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Date;
import org.tmatesoft.svn.core.*;
import org.tmatesoft.svn.core.internal.io.fs.FSRepositoryFactory;
import org.tmatesoft.svn.core.io.SVNRepository;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import java.util.logging.Logger;
import org.tmatesoft.svn.core.wc.SVNClientManager;
import org.tmatesoft.svn.core.wc.SVNInfo;
import org.tmatesoft.svn.core.wc.SVNRevision;
import org.tmatesoft.svn.core.wc.SVNStatusType;
import org.tmatesoft.svn.core.wc.SVNWCUtil;

/**
 * SVNKit implementation of {@link IFileStore}.
 *
 * <p>A single {@link SVNRepository} instance is created at construction
 * time and reused across all {@link #read} and {@link #readBytes} calls.
 *
 * <p>Authentication is optional. If both {@code svnUsername} and
 * {@code svnPassword} are non-null and non-blank, SVNKit's basic
 * authentication manager is used. If either is null or blank, anonymous
 * access is attempted — suitable for {@code file:///} repositories and
 * publicly readable {@code svnserve} configurations.</p>
 *
 * <p>Returns {@code null} (rather than throwing) when the requested path
 * does not exist in the repository or is not a file node. All
 * {@link SVNException} instances are caught and logged to stderr so that
 * missing instruction files degrade gracefully rather than aborting the
 * MCP's request processing loop.</p>
 *
 * <p>Implements {@link AutoCloseable} — {@link #close()} calls
 * {@code SVNRepository.closeSession()} to release the repository connection.
 * Use try-with-resources at the call site.</p>
 */
public class SvnFileStore extends FilesystemFileStore
{
    // =========================================================================
    // Static initializer — register all supported SVN protocol factories
    // =========================================================================

    static
    {
        // file:/// protocol — local repository, no network required.
        // Used for development and test repositories.
        FSRepositoryFactory.setup();
    }

    record UncommittedVersion(Path file, byte[] bytes, FileTime lastModified, boolean added ) {}

    // =========================================================================
    // Constructor — package-private; callers use FileReader.build()
    // =========================================================================

    /**
     * Opens a connection to the SVN repository at the given root URL.
     *
     * <p>The {@code salonFileStore} must be an absolute URL in one of
     * the supported SVN protocols: {@code file:///}, {@code svn://},
     * {@code http://}, or {@code https://}.</p>
     *
     * <p>If {@code svnUsername} and {@code svnPassword} are both non-null
     * and non-blank, SVNKit's basic authentication manager is configured.
     * Otherwise, anonymous access is used.</p>
     *
     *
     * @param salonFileStore a path to the Salon working directory, not the ./files subdirectory
     * @throws SVNException if the repository URL is malformed or the
     *                      connection cannot be established
     */
    public SvnFileStore( Path salonFileStore,
            List<VcsUser> vcsUsers )
            throws SVNException, IOException
    {
        super( salonFileStore.resolve( "files" ), vcsUsers );    // This will create "files" if it does not yet exist.
        String salonId = salonFileStore.getFileName().toString();
        Path salonDir = salonFileStore.toAbsolutePath().getParent().getParent();
        Path svnPath = salonFileStore.resolve( "files" ).resolve( ".svn" );
        salonLock.lock();
        try
        {
            if (Files.exists( svnPath ) && !Files.isDirectory( svnPath ))
            {
                // if svnPath is not a directory, delete it. If someone put it there, too bad, so sad
                Files.deleteIfExists( svnPath );
            }
            if (!Files.exists( svnPath ))
            {
                // the working directory does not yet exist, so must be created.
                SVNURL storageUri = SvnAdmin.createSvnRepository(
                        salonDir.resolve( "svn" ).resolve( salonId ).toFile(), salonId );
                SvnAdmin.checkout( salonFileStore.resolve( "files" ), storageUri );
                // add and commit existing files.
                SvnAdmin.addAndCommitAllFiles( salonFileStore.resolve( "files" ), "MCP",
                        "commit existing files" );
                // set username and password for remote access
                for (VcsUser user : vcsUsers)
                {
                    SvnAdmin.addSvnUser( salonDir.resolve( "svn" ).resolve( salonId )
                            .toFile(), user.username(), user.password(), "rw" );
                }
            }
        } finally { salonLock.unlock(); }
    }

    // Takes the repository lock on a file already in HEAD; if another client holds it,
    // retries once a second and steals it on the last attempt. Returns true if the lock is held.
    private boolean lockFile( SVNClientManager clientManager, Path target )
    {
        boolean fileLocked = false;
        // Lock the file if it is already in HEAD; new files and folders cannot be locked.
        boolean lockable = false;
        if (Files.isRegularFile( target ))
        {
            try
            {
                SVNInfo info = clientManager.getWCClient().doInfo( target.toFile(), SVNRevision.WORKING );
                lockable = !SVNProperty.SCHEDULE_ADD.equals( info.getSchedule() );
                fileLocked = null != info.getLock();    // a token left in the working copy by an earlier write
            }
            catch (SVNException e)
            {
                log.warning( "SvnFileStore.write: info for " + target + " failed: " + e.getMessage() );
            }
        }
        // If another client holds the lock, retry once a second; the last attempt steals it.
        int secondsBeforeSteal = 30;
        for (int attempt = 0; lockable && !fileLocked && attempt <= secondsBeforeSteal; attempt++)
        {
            try
            {
                clientManager.getWCClient().doLock( new File[] { target.toFile() },
                        attempt == secondsBeforeSteal, null );
                fileLocked = null != clientManager.getWCClient()
                        .doInfo( target.toFile(), SVNRevision.WORKING ).getLock();
            }
            catch (SVNException e)
            {
                if (!SVNErrorCode.FS_PATH_ALREADY_LOCKED.equals( e.getErrorMessage().getErrorCode() ))
                {
                    log.warning( "SvnFileStore.write: lock of " + target + " failed: " + e.getMessage() );
                    break;
                }
            }
            if (!fileLocked && attempt < secondsBeforeSteal)
            {
                try
                {
                    Thread.sleep( 1000 );
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return fileLocked;
    }

    // Moves a saved copy back over the file and commits it.
    private boolean restoreAndCommit( SVNClientManager clientManager, File file,
            String suffix )
    {
        try
        {
            Files.move( Path.of( file.getPath() + suffix ), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING );
            clientManager.getCommitClient().doCommit( new File[] { file },
                    false, "", null, null, false, false, SVNDepth.EMPTY );
            return true;
        }
        catch (IOException | SVNException e)
        {
            log.warning( "SvnFileStore: recommit of " + file + " failed: " + e.getMessage() );
            return false;
        }
    }

    private void updateWorkingDir()
    {
        SVNClientManager clientManager = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( vcsUser.displayName(),
                        new char[0] ) );
        salonLock.lock();
        try
        {
            // 1. Find files with uncommitted local changes: modified, added or replaced.
            List<File> uncommittedFiles = new ArrayList<>();
            List<File> newFiles = new ArrayList<>();
            try
            {
                clientManager.getStatusClient().doStatus( root.toFile(), SVNRevision.WORKING,
                        SVNDepth.INFINITY, false, false, true, false,
                        status ->
                        {
                            SVNStatusType nodeStatus = status.getNodeStatus();
                            if (   SVNNodeKind.FILE == status.getKind()
                                && (   SVNStatusType.STATUS_MODIFIED == nodeStatus
                                    || SVNStatusType.STATUS_ADDED == nodeStatus
                                    || SVNStatusType.STATUS_REPLACED == nodeStatus))
                            {
                                uncommittedFiles.add( status.getFile() );
                            }
                            else if (SVNStatusType.STATUS_UNVERSIONED == nodeStatus)
                            {
                                String name = status.getFile().getName();
                                if (!name.endsWith( ".save" ) && !name.endsWith( ".new" ))
                                {
                                    newFiles.add( status.getFile() );
                                }
                            }
                        }, null );
                for (File yetAnotherUnnecessaryVariable : newFiles)
                {
                    try
                    {
                        clientManager.getWCClient().doAdd( yetAnotherUnnecessaryVariable, true, false, true,
                                SVNDepth.INFINITY, true, true );
                        uncommittedFiles.add( yetAnotherUnnecessaryVariable );
                    }
                    catch (SVNException e )
                    {
                        log.warning( "SvnFileStore: couldn't add an unversioned file: " + e.getMessage() );
                    }
                }
            }
            catch (SVNException e)
            {
                log.warning( "SvnFileStore: status before update failed: " + e.getMessage() );
            }

            ArrayList<File> outOfDateFiles = new ArrayList<>();

            // 2. Commit each one, with its folders; keep those that are out of date.
            for (File uncommittedFile : uncommittedFiles)
            {
                List<File> commitTargets = new ArrayList<>();
                Path current = root.relativize(
                        uncommittedFile.toPath().toAbsolutePath().normalize() );
                while (null != current)
                {
                    commitTargets.add( root.resolve( current ).toFile() );
                    current = current.getParent();
                }
                try
                {
                    clientManager.getCommitClient().doCommit(
                            commitTargets.toArray( File[]::new ),
                            false, "", null, null, false, false, SVNDepth.EMPTY );
                }
                catch (SVNException e)
                {
                    boolean outOfDate = false;
                    SVNErrorMessage error = e.getErrorMessage();
                    while (null != error)
                    {
                        SVNErrorCode code = error.getErrorCode();
                        if (SVNErrorCode.WC_NOT_UP_TO_DATE.equals( code )
                                || SVNErrorCode.FS_TXN_OUT_OF_DATE.equals( code )
                                || SVNErrorCode.FS_CONFLICT.equals( code ))
                        {
                            outOfDate = true;
                            break;
                        }
                        error = error.getChildErrorMessage();
                    }
                    if (outOfDate)
                    {
                        outOfDateFiles.add( uncommittedFile );
                    }
                    else
                    {
                        log.warning(
                                "SvnFileStore: commit of " + uncommittedFile + " failed: " + e.getMessage() );
                    }
                }
            }

            // 3. Move each out-of-date file aside, so the update replaces it instead of merging into it.
            List<File> movedAside = new ArrayList<>();
            for (File uncommitted : outOfDateFiles)
            {
                try
                {
                    Files.move( uncommitted.toPath(),
                            Path.of( uncommitted.getPath() + ".save" ) );
                    movedAside.add( uncommitted );
                }
                catch (IOException e)
                {
                    log.warning(
                            "SvnFileStore: could not move aside " + uncommitted + ": " + e.getMessage() );
                }
            }

            // 4. Update the working copy.
            try
            {
                clientManager.getUpdateClient().doUpdate( root.toFile(),
                        SVNRevision.HEAD,
                        SVNDepth.INFINITY, true, false );
            }
            catch (SVNException e)
            {
                log.warning( "SvnFileStore: update failed: " + e.getMessage() );
            }

            // 5. When the repository's version is newer than ours, move it aside as well.
            List<File> newerInRepository = new ArrayList<>();
            for (File savedFile : movedAside)
            {
                try
                {
                    Date lastCommitted = clientManager.getStatusClient()
                            .doStatus( savedFile, false ).getCommittedDate();
                    FileTime ourLastModified = Files.getLastModifiedTime(
                            Path.of( savedFile.getPath() + ".save" ));
                    if (null != lastCommitted
                            && lastCommitted.toInstant().isAfter( ourLastModified.toInstant() ))
                    {
                        Files.move( savedFile.toPath(), Path.of( savedFile.getPath() + ".new" ));
                        newerInRepository.add( savedFile );
                    }
                }
                catch (SVNException | IOException e)
                {
                    log.warning( "SvnFileStore: could not compare versions of "
                            + savedFile + ": " + e.getMessage() );
                }
            }

            // 5. Put our versions back over the updated files and commit them.
            for (File savedFile : movedAside)
            {
                boolean oursCommitted = restoreAndCommit( clientManager, savedFile, ".save" );
                if (newerInRepository.contains( savedFile ))
                {
                    // If theirs is newer, replace ours with theirs
                    if (oursCommitted)
                    {
                        restoreAndCommit( clientManager, savedFile, ".new" );
                    }
                    else
                    {
                        // Theirs is already in the repository; ours stays uncommitted for the next pass.
                        try
                        {
                            Files.deleteIfExists( Path.of( savedFile.getPath() + ".new" ));
                        }
                        catch (IOException e)
                        {
                            log.warning( "SvnFileStore: could not delete " + savedFile + ".new: " + e.getMessage() );
                        }
                    }
                }
            }
        }
        finally
        {
            clientManager.dispose();
            salonLock.unlock();
        }
    }

    // =========================================================================
    // FileStore implementation
    // =========================================================================
    @Override
    public List<FileEntry> listFiles()
            throws IOException // throws IOException
    {
        // 1. update the working directory, resolve conflicts
        salonLock.lock();
        List<FileEntry> entries = List.of();
        try
        {
            updateWorkingDir();
            // 2. Get the files from the working directory
            entries = super.listFiles();
        }
        finally
        {
            salonLock.unlock();
        }
        return entries;
    }

    /**
     * Reads the UTF-8 content of the file at the given repository-relative
     * path, at HEAD revision.
     *
     * <p>The path is relative to the repository root URL supplied at
     * construction time. For example, if the root is
     * {@code svn://localhost/digitalsalon/levin-salon}, then:</p>
     * <ul>
     *   <li>{@code "ClaudeClient.md"} reads
     *       {@code svn://localhost/digitalsalon/levin-salon/ClaudeClient.md}</li>
     * </ul>
     *
     * <p>Returns {@code null} if:</p>
     * <ul>
     *   <li>The path does not exist in the repository</li>
     *   <li>The path exists but is a directory, not a file</li>
     *   <li>An {@link SVNException} occurs during the read</li>
     * </ul>
     *
     * @param path repository-relative path to the file
     * @return the file content as a UTF-8 string, or {@code null} if not found
     */
    @Override
    public String read( String path )
    {
        salonLock.lock();
        try
        {
            updateWorkingDir();
            return super.read( path );
        }
        finally
        {
            salonLock.unlock();
        }
    }

    /**
     * Reads the raw bytes of the file at the given repository-relative
     * path, at HEAD revision.
     *
     * <p>Suitable for binary files such as PDFs that will be uploaded to a
     * provider's file storage API. The bytes are returned exactly as stored
     * in the repository — no encoding conversion is performed.</p>
     *
     * <p>Returns {@code null} under the same conditions as {@link #read}.</p>
     *
     * @param path repository-relative path to the file
     * @return the raw file bytes, or {@code null} if not found
     */
    @Override
    public byte[] readBytes( String path )
    {
        salonLock.lock();
        try
        {
            updateWorkingDir();
            return super.readBytes( path );
        }
        finally
        {
            salonLock.unlock();
        }
    }

    // =========================================================================
    // AutoCloseable
    // =========================================================================

    /**
     * Closes the SVNKit repository session, releasing any network or file
     * resources held by this instance. Called automatically when used in a
     * try-with-resources block.
     */
    @Override
    public void close()
    {
        while (salonLock.isHeldByCurrentThread())
        {
            salonLock.unlock();
        }
    }

    /**
     * Writes the given raw bytes to the file at the given repository-relative
     * path, committing directly to the repository without a working copy.
     *
     * <p>If the file already exists at HEAD revision it is updated in place.
     * If it does not exist it is added. Intermediate directories that do not
     * exist in the repository are created automatically.</p>
     *
     * <p>The commit message is fixed: {@code "Digital Salon automated commit"}.
     * This is intentional — writes from Tron are system-level operations,
     * not human-authored commits.</p>
     *
     * <p>If the commit fails, logs to stderr and returns without throwing,
     * consistent with the fault-tolerant contract of {@link IFileStore}.</p>
     *
     * @param path  repository-relative path to the file
     * @param bytes the raw bytes to write
     */
    @Override
    public void write( String path, byte[] bytes )
    {
        Path target = resolveWithinRoot( path );

        if ( null == target )
        {
            return;
        }
        for (Path level : root.relativize( target ) )
        {
            if (level.toString().startsWith( "." ))
            {
                log.warning( "invalid file: " + path );
                return;
            }
        }
        SVNClientManager clientManager = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),     // a meaningless value
                SVNWCUtil.createDefaultAuthenticationManager( vcsUser.displayName(), new char[0] ) );
        boolean fileLocked = false;     // true while this write holds the repository lock on target
        salonLock.lock();
        try
        {
            updateWorkingDir();
            fileLocked = lockFile( clientManager, target );

            super.write( path, bytes );     // Save the file to the file system
            try
            {
                // add the file to subversion, even if already added.
                clientManager.getWCClient().doAdd( target.toFile(), true, false, true,
                        SVNDepth.INFINITY, true, true );

                List<File> commitTargets = new ArrayList<>();
                Path current = root.relativize( target );
                while (null != current)
                {
                    Path newpath = resolveWithinRoot( current );
                    if (null != newpath)
                        commitTargets.add( resolveWithinRoot( current ).toFile() );
                    else
                        log.severe( "There is an unrecognized bug here! Panic!" );
                    current = current.getParent();
                }
                SVNCommitInfo commitInfo = clientManager.getCommitClient().doCommit(
                        commitTargets.toArray( File[]::new ), false, "",
                        null, null, false, false, SVNDepth.EMPTY );
            }
            catch (SVNException e)
            {
                log.severe( "The sky is falling, the sky is falling!" );
                log.severe( "SvnFileStore.write: commit of " + path + " failed: " + e.getMessage() );
            }
        }
        finally
        {
            // The commit releases the lock; it is still held if the commit failed or had nothing to commit.
            if (fileLocked)
            {
                try
                {
                    if (null != clientManager.getWCClient().doInfo( target.toFile(), SVNRevision.WORKING ).getLock())
                    {
                        clientManager.getWCClient().doUnlock( new File[] { target.toFile() }, false );
                    }
                }
                catch (SVNException e)
                {
                    log.warning( "SvnFileStore.write: unlock of " + path + " failed: " + e.getMessage() );
                }
            }
            salonLock.unlock();
            clientManager.dispose();
        }
    }

    /**
     * Writes the given text content to the file at the given
     * repository-relative path. Delegates to {@link #write(String, byte[])}.
     *
     * @param path    repository-relative path to the file
     * @param content the UTF-8 text content to write
     */
    @Override
    public void write( String path, String content )
    {
        this.write( path, content.getBytes( StandardCharsets.UTF_8 ) );
    }

    @Override
    public void cleanup()
    {
        SVNClientManager clientManager = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( vcsUser.displayName(), new char[0] ));
        salonLock.lock();
        try
        {
            // 1. Clear working-copy locks and finish operations interrupted by a crash.
            try
            {
                clientManager.getWCClient().doCleanup( root.toFile() );
            }
            catch (SVNException e)
            {
                log.severe( "SvnFileStore.cleanup: svn cleanup of " + root + " failed: " + e.getMessage() );
                return;     // nothing else can work on a working copy that is still locked
            }

            // 2. Survey the working copy: copies left by an interrupted updateWorkingDir(),
            //    lock tokens left by an interrupted write, and conflicts.
            List<File> savedCopies = new ArrayList<>();
            List<File> newCopies = new ArrayList<>();
            List<File> lockedFiles = new ArrayList<>();
            try
            {
                clientManager.getStatusClient().doStatus( root.toFile(), SVNRevision.WORKING,
                        SVNDepth.INFINITY, false, true, false, false,
                        status ->
                        {
                            String name = status.getFile().getName();
                            if (SVNStatusType.STATUS_UNVERSIONED == status.getNodeStatus())
                            {
                                if (name.endsWith( ".save" ))
                                {
                                    savedCopies.add( status.getFile() );
                                }
                                else if (name.endsWith( ".new" ))
                                {
                                    newCopies.add( status.getFile() );
                                }
                            }
                            if (null != status.getLocalLock())
                            {
                                lockedFiles.add( status.getFile() );
                            }
                            if (status.isConflicted())
                            {
                                log.severe( "SvnFileStore.cleanup: " + status.getFile()
                                        + " is in conflict; commits of it will fail until it is resolved" );
                            }
                        }, null );
            }
            catch (SVNException e)
            {
                log.warning( "SvnFileStore.cleanup: status of " + root + " failed: " + e.getMessage() );
            }

            // 3. Finish what the interrupted updateWorkingDir() was doing: ours first, then theirs on top.
            for (File savedCopy : savedCopies)
            {
                String savedPath = savedCopy.getPath();
                File original = new File( savedPath.substring( 0, savedPath.length() - ".save".length() ));
                boolean oursCommitted = restoreAndCommit( clientManager, original, ".save" );
                File newCopy = new File( original.getPath() + ".new" );
                if (!oursCommitted && newCopies.remove( newCopy ))
                {
                    // Theirs is already in the repository; ours stays uncommitted for updateWorkingDir().
                    try
                    {
                        Files.deleteIfExists( newCopy.toPath() );
                    }
                    catch (IOException e)
                    {
                        log.warning( "SvnFileStore.cleanup: could not delete " + newCopy + ": " + e.getMessage() );
                    }
                }
            }
            for (File newCopy : newCopies)
            {
                String newPath = newCopy.getPath();
                restoreAndCommit( clientManager,
                        new File( newPath.substring( 0, newPath.length() - ".new".length() )), ".new" );
            }

            // 4. Release lock tokens left by an interrupted write.
            if (!lockedFiles.isEmpty())
            {
                try
                {
                    clientManager.getWCClient().doUnlock( lockedFiles.toArray( File[]::new ), true );
                }
                catch (SVNException e)
                {
                    log.warning( "SvnFileStore.cleanup: unlock failed: " + e.getMessage() );
                }
            }

            // 5. Commit whatever is still pending and bring the working copy up to date.
            updateWorkingDir();
        }
        finally
        {
            clientManager.dispose();
            salonLock.unlock();
        }
    }

    /*
     // ---- support for future WebDAV interface

    @Override
    public FileEntry getFileEntry( String path )
    {
        salonLock.lock();
        try
        {
            updateWorkingDir();
            return super.getFileEntry( path );
        }
        finally
        {
            salonLock.unlock();
        }
    }

    @Override
    public FileEntry getFileEntry( String path )
    {
        return null;
    }


    @Override
    public void delete( String path )
            throws IOException
    {
        Path target = resolveWithinRoot( path );
        if (null == target || target.equals( root ))    // never delete files/ itself
        {
            return;
        }
        salonLock.lock();
        SVNClientManager clientManager = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( vcsUser.displayName(), new char[0] ));
        try
        {
            updateWorkingDir();
            if (!Files.exists( target ))
            {
                return;
            }
            // Folders cannot be locked; a file locked by another client cannot be deleted without its lock.
            boolean fileLocked = Files.isRegularFile( target ) && lockFile( clientManager, target );
            try
            {
                clientManager.getWCClient().doDelete( target.toFile(), true, true, false );
                clientManager.getCommitClient().doCommit( new File[] { target.toFile() },
                        false, "", null, null, false, false, SVNDepth.INFINITY );
            }
            catch (SVNException e)
            {
                log.warning( "SvnFileStore.delete: delete of " + path + " failed: " + e.getMessage() );
                try
                {
                    // Undo the scheduled delete, so the working copy holds no half-finished change.
                    clientManager.getWCClient().doRevert( new File[] { target.toFile() },
                            SVNDepth.INFINITY, null );
                    if (fileLocked)
                    {
                        clientManager.getWCClient().doUnlock( new File[] { target.toFile() }, false );
                    }
                }
                catch (SVNException undoFailure)
                {
                    log.warning( "SvnFileStore.delete: undo of " + path + " failed: " + undoFailure.getMessage() );
                }
            }
        }
        finally
        {
            salonLock.unlock();
            clientManager.dispose();
        }
    }

    @Override
    public boolean createFolder( String path )
    {
        try
        {
            Path newpath = resolveWithinRoot( path );
            Files.createDirectories( newpath );
            return true;
        }
        catch (IOException | InvalidPathException ignore)
        {}
        return false;
    }

    @Override
    public List<FileEntry> listChildren( String folder )
            throws IOException
    {
        salonLock.lock();
        try
        {
            updateWorkingDir();
            return super.listChildren( folder );
        }
        finally
        {
            salonLock.unlock();
        }
    }
*/

}
