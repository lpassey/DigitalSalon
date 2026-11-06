package com.passkeysoft.digitalsalon.vcs;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Filesystem implementation of {@link FileStore}.
 *
 * <p>Reads files from the local filesystem relative to a configured root
 * directory. Used when no {@code storageUri} file is present in the Salon
 * directory, or when SVNKit fails to connect to the configured repository.
 * In both cases the root directory is the Salon directory itself.</p>
 *
 * <p>Returns {@code null} (rather than throwing) when the requested file
 * does not exist, consistent with the {@link FileStore} contract.</p>
 *
 * <p>Every path is resolved against {@code root} and normalized before use;
 * a path that would resolve outside {@code root} — whether via a relative
 * {@code ../} traversal or by being absolute to begin with — is rejected
 * and treated the same as a missing file, exactly like any other
 * unavailable path under this store's fault-tolerant contract.</p>
 *
 * <p>Holds no external resources. {@link #close()} is a no-op.</p>
 */
public class FilesystemFileStore extends FileStore
{
    /** Root directory for all relative path reads. */
    private final Path root;

    /**
     * Constructs a FilesystemFileReader rooted at the given directory.
     *
     * @param root the root directory for all reads; typically the Salon directory
     *             as resolved by {@link FileStore#build(Path, String, String )}
     */
    FilesystemFileStore( Path root )
            throws IOException
    {
        Files.createDirectories( root );
        this.root = root;
    }

    /**
     * Resolves {@code path} against {@code root} and normalizes it, then
     * verifies the result is still inside {@code root}.
     *
     * <p>Handles both known escape routes with the same check: a relative
     * path containing {@code ../} segments is caught by normalization no
     * longer starting with {@code root}; an absolute path is caught the
     * same way, since {@link Path#resolve} returns an absolute argument
     * unchanged, ignoring {@code root} — the resulting path then also
     * fails the {@code startsWith( root )} check.</p>
     *
     * @param path the path to resolve, relative or absolute
     * @return the resolved, normalized path if it is inside {@code root},
     *         or {@code null} if it is not
     */
    private Path resolveWithinRoot( Path path )
    {
        Path normalizedRoot = root.normalize();
        Path target = root.resolve( path ).normalize();

        if ( !target.startsWith( normalizedRoot ) )
        {
            System.err.println( "FilesystemFileReader: rejected path outside root: " + path );
            return null;
        }
        return target;
    }

    private Path resolveWithinRoot( String path )
    {
        return resolveWithinRoot( Path.of( path ) );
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
            System.err.println( "Could not find " + target );
            return null;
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
     * @param path  path relative to the root directory
     * @param bytes the raw bytes to write
     */
    @Override
    public void write( Path path, byte[] bytes )
    {
        Path target = resolveWithinRoot( path );

        if ( null == target )
        {
            return;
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
     * Consistent with the fault-tolerant contract of {@link FileStore}
     * read methods.</p>
     *
     * @param path    path relative to the root directory
     * @param content the UTF-8 text content to write
     */
    @Override
    public void write( Path path, String content )
    {
        write( path, content.getBytes( UTF_8 ));
    }
}
