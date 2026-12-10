package com.passkeysoft.digitalsalon.vcs;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Filesystem implementation of {@link IFileStore}.
 *
 * <p>Reads files from the local filesystem relative to a configured root
 * directory.</p>
 *
 * <p>Every path is resolved against {@code root} and normalized before use;
 * a path that would resolve outside {@code root} — whether via a relative
 * {@code ../} traversal or by being absolute to begin with — is rejected
 * and treated the same as a missing file</p>
 *
 * <p>Holds no external resources. {@link #close()} is a no-op.</p>
 */
public class FilesystemFileStore extends IFileStore
{
    /**
     * Constructs a FilesystemFileReader rooted at the given directory.
     *
     * @param root the root directory for all reads; typically the Salon directory
     *             as resolved by {@link IFileStore#build(Path, List )}
     */
    FilesystemFileStore( Path root, List<VcsUser> vcsUsers )
            throws IOException
    {
        super( root, vcsUsers );
        Files.createDirectories( root );
    }

    /**
     * Returns the regular files directly under {@code root}, excluding hidden files, with
     * each file's size and last-modified time. A file that cannot be read after being
     * listed is reported without size or time.
     */
    @Override
    public List<FileEntry> listFiles() throws IOException
    {
        List<FileEntry> names = new ArrayList<>();
        try ( var stream = Files.walk( root ) )
        {
            stream
                .filter( Files::isRegularFile )
                .filter( path ->
                {
                    for (Path level : root.relativize( path ))
                    {
                        if (level.toString().startsWith( "." ))
                        {
                            return false;
                        }
                    }
                    return true;
                } )
                .forEach( path ->
                {
                    try
                    {
                        if (!Files.isHidden( path ))
                        {
                            BasicFileAttributes attributes = Files.readAttributes( path, BasicFileAttributes.class );
                            names.add( new FileEntry( root.relativize(path).toString()
                                 .replace( File.separatorChar, '/' ),
                                attributes.size(), attributes.lastModifiedTime().toInstant() ));
                        }
                    }
                    catch (IOException ignore)
                    {
                        names.add( new FileEntry( root.relativize(path).toString(), -1, null ) );
                    }
                } );
        }
        return names;
    }

    /**
     * Reads the file at {@code root/path} as a UTF-8 string.
     *
     * @param path path relative to the root directory
     * @return file content as a UTF-8 string, or {@code null} if not found
     *         or if {@code path} resolves outside the root directory
     */
    @Override
    public String read( String path )
    {
        Path target = resolveWithinRoot( path );

        if ( null == target || !Files.exists( target ) || !Files.isRegularFile( target ) )
        {
            log.warning( "Could not find " + target );
            return null;
        }
        for (Path level : root.relativize( target ) )
        {
            if (level.toString().startsWith( "." ))
            {
                log.warning( "invalid file: " + path );
                return null;
            }
        }

        try
        {
            return Files.readString( target );
        }
        catch ( IOException e )
        {
            System.err.println( "FilesystemFileReader.read: failed to read "
                    + target + ": " + e.getMessage() );
            return null;
        }
    }

    /**
     * Reads the raw bytes of the file at {@code root/path}.
     *
     * <p>Suitable for binary files such as PDFs that will be uploaded to a
     * provider's file storage API.</p>
     *
     * @param path path relative to the root directory
     * @return the raw file bytes, or {@code null} if not found or if
     *         {@code path} resolves outside the root directory
     */
    @Override
    public byte[] readBytes( String path )
    {
        Path target = resolveWithinRoot( path );

        if ( null == target || !Files.exists( target ) || !Files.isRegularFile( target ) )
            return null;
        for (Path level : root.relativize( target ) )
        {
            if (level.toString().startsWith( "." ))
            {
                log.warning( "invalid file: " + path );
                return null;
            }
        }

        try
        {
            return Files.readAllBytes( target );
        }
        catch ( IOException e )
        {
            System.err.println( "FilesystemFileReader.readBytes: failed to read "
                    + target + ": " + e.getMessage() );
            return null;
        }
    }

    /**
     * Writes the given raw bytes to {@code root/path},
     * creating parent directories if they do not already exist.
     *
     * <p>Suitable for binary files such as PDFs and images that have been
     * received from a provider's file storage API or uploaded by a
     * participant. If the write fails, or if {@code path} resolves outside
     * the root directory, logs to stderr and returns without throwing.</p>
     *
     * @param pathName  path relative to the root directory
     * @param bytes the raw bytes to write
     */
    @Override
    public void write( String pathName, byte[] bytes )
    {
        Path target = resolveWithinRoot( pathName );

        if ( null == target )
        {
            return;
        }
        for (Path level : root.relativize( target ) )
        {
            if (level.toString().startsWith( "." ))
            {
                log.warning( "invalid file: " + pathName );
                return;
            }
        }
        try
        {
            Files.createDirectories( target.getParent() );
            Files.write( target, bytes );
        }
        catch ( IOException e )
        {
            System.err.println( "FilesystemFileReader.write: failed to write "
                    + target + ": " + e.getMessage() );
        }
    }

    /**
     * Writes the given text content to {@code root/path} as a UTF-8 string,
     * creating parent directories if they do not already exist.
     *
     * <p>If the write fails, logs to stderr and returns without throwing.
     * Consistent with the fault-tolerant contract of {@link IFileStore}
     * read methods.</p>
     *
     * @param path    path relative to the root directory
     * @param content the UTF-8 text content to write
     */
    @Override
    public void write( String path, String content )
    {
        write( path, content.getBytes( UTF_8 ));
    }

    @Override
    public void close()
    {

    }

    @Override
    public void cleanup()
    {

    }
    /*     // ---- support for future WebDAV interface

    @Override
    public FileEntry getFileEntry( String path )
    {
        try
        {
            Path target = resolveWithinRoot( path );
            if (null != target)
            {
                BasicFileAttributes attributes = Files.readAttributes( target,
                        BasicFileAttributes.class );
                Path other = root.relativize( target );
                FileEntry answer = new FileEntry( other.toString()
                        .replace( File.separatorChar, '/' ),
                        attributes.size(), attributes.lastModifiedTime().toInstant() );
                return answer;
            }
        }
        catch (IOException ignore) {}

        return null;
    }

    @Override
    public void delete( String path )
            throws IOException
    {
        Path notnull = resolveWithinRoot( path );
        if (null != notnull)
            Files.deleteIfExists( notnull );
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
        List<FileEntry> names = new ArrayList<>();
        Path notnull = resolveWithinRoot( folder );
        if (null != notnull) try ( var stream = Files.list( notnull ))
        {
            stream
                    .filter( path ->
                    {
                        for (Path level : root.relativize( path ))
                        {
                            if (level.toString().startsWith( "." ))
                            {
                                return false;
                            }
                        }
                        return true;
                    } )
                    .forEach( path ->
                    {
                        try
                        {
                            if (!Files.isHidden( path ))
                            {
                                BasicFileAttributes attributes = Files.readAttributes( path, BasicFileAttributes.class );
                                names.add( new FileEntry( root.relativize(path).toString()
                                        .replace( File.separatorChar, '/' ),
                                        attributes.size(), attributes.lastModifiedTime().toInstant() ));
                            }
                        }
                        catch (IOException ignore)
                        {
                            names.add( new FileEntry( root.relativize(path).toString(), -1, null ) );
                        }
                    } );
        }
        return names;
    }
*/
}
