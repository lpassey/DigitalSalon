package com.passkeysoft.digitalsalon.vcs;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public class NullFileStore extends IFileStore
{
    protected NullFileStore( Path root, List<VcsUser> vcsUsers )
    {
        super( root, vcsUsers );
    }

    @Override
    public List<FileEntry> listFiles()
            throws IOException
    {
        return List.of();
    }

    @Override
    public String read( String path )
    {
        return "";
    }

    @Override
    public byte[] readBytes( String path )
    {
        return new byte[0];
    }

    /*     // ---- support for future WebDAV interface

    @Override
    public void delete( String path )
    {

    }

    @Override
    public boolean createFolder( String path )
    {

        return false;
    }

    @Override
    public List<FileEntry> listChildren( String folder )
    {
        return List.of();
    }

        @Override
    public FileEntry getFileEntry( String path )
    {
        return null;
    }

*/

    @Override
    public void write( String path, String content )
    {

    }

    @Override
    public void write( String path, byte[] bytes )
    {

    }

    @Override
    public void close()
    {

    }

    @Override
    public void cleanup()
    {

    }
}
