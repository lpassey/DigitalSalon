package com.passkeysoft.digitalsalon.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public class Pdf2Text
{
    public static String convertPdfToMd( byte[] fileContent )
    {
        Properties props = new Properties();
        Path tempFile = null;
        String content = "";
        String transformer = null;
        try
        {
            if (null != DigitalSalon.mcpConfig)
                transformer = DigitalSalon.mcpConfig.getProperty( "tools.kreuzberg" );
            if (null == transformer)
            {
                props.load( Pdf2Text.class.getClassLoader()
                        .getResourceAsStream( "mcp.properties" ) );
                transformer = props.getProperty( "tools.kreuzberg" );
            }
            tempFile = Files.createTempFile( "kreuzberg-", ".pdf" );
            Files.write( tempFile, fileContent );
            Process process = new ProcessBuilder(
                    transformer, "extract",
                    tempFile.toString(),
                    "--include-structure", "true",
                    "--content-format", "markdown"
//                    "--quality", "true"
            )
                    .start();

            byte[][] stderrHolder = new byte[1][];

            Thread stderrDrain = new Thread( () -> {
                try { stderrHolder[0] = process.getErrorStream().readAllBytes(); }
                catch (IOException ignore) {}
            } );
            stderrDrain.start();

            content = new String(
                    process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8 ).replace( "\u200B", " " );
            stderrDrain.join();
            String stderrText = (null != stderrHolder[0])
                    ? new String( stderrHolder[0], StandardCharsets.UTF_8 )
                    : "";
            int retval = process.waitFor();
            if (0 != retval)
                System.out.println( retval );
        }
        catch (IOException | InterruptedException iox)
        {
            System.out.println( iox.getMessage());
            return null;
        }
        finally
        {
            try
            {
                if (null != tempFile)
                    Files.deleteIfExists( tempFile );
            }
            catch (IOException ignore ) {}
        }
        return content;
//        return  new StringBuilder()
//                .append( "<html>\n<head>\n<meta name=\"transformer\" content=\"")
//                .append( transformer )
//                .append( "\" />\n</head>\n<body>\n" )
//                .append( content )
//                .append( "</body>\n</html>")
//                .toString();
    }
}
