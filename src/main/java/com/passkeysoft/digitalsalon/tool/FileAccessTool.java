package com.passkeysoft.digitalsalon.tool;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.dto.ToolDefinition;
import com.passkeysoft.digitalsalon.svn.FileStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.List;

public class FileAccessTool extends McpToolInstance
{
    @Override
    public String getDisplayName()
    {
        return "File Access";
    }
    
    @Override
    public String getDescription()
    {
        return "Reads, writes, and inspects files inside a repository.";
    }
    
    public static String readInputSchema = """
            {
              "type": "object",
              "properties": {
                "filename": {
                  "type": "string",
                  "description": "Relative name of the file to read."
                }
              },
              "required": [ "filename" ]
            }
            """;
    
    public static String writeInputSchema = """
            {
              "type": "object",
              "properties": {
                "filename": {
                  "type": "string",
                  "description": "Name of the file to write, without path"
                },
                "content": {
                  "type": "string",
                  "description": "Text content to write to the file. Overwrites any existing content."
                }
              },
              "required": [ "filename", "content" ]
            }
            """;
    
    public static String metadataInputSchema = """
            {
              "type": "object",
              "properties": {
                "filename": {
                  "type": "string",
                  "description": "Name of the file to inspect, relative to the sandbox directory."
                }
              },
              "required": [ "filename" ]
            }
            """;
    
    
    @Override
    public List<ToolDefinition> getTools()
    {
        // classRecord is left null here; the registration process assigns
        // it after this class's row has been inserted into tool_classes.
        ToolDefinition readFile = new ToolDefinition(
                null,
                "read_file",
                "Read the text content of a file.",
                readInputSchema, null
        );
        
        ToolDefinition writeFile = new ToolDefinition(
                null,
                "write_file",
                "Write text content to a file, creating or overwriting it.",
                writeInputSchema, null
        );
        
        ToolDefinition getFileMetadata = new ToolDefinition(
                null,
                "get_file_metadata",
                "Check whether a file exists and get its size in bytes.",
                metadataInputSchema, null
        );
        
        return List.of( readFile, writeFile, getFileMetadata );
    }
    
    @Override
    public String execute( String toolName, String arguments, String sandbox )
    {
        JsonNode root;
        
        try
        {
            root = JSON.readTree( arguments );
        }
        catch (JsonProcessingException e)
        {
            return toErrorResult( "Unable to parse the parameter string:\n: " + arguments );
        }
        
        Path sandboxPath = Path.of( sandbox );
        
        // FileAccessTool's sandbox is always a plain filesystem directory,
        // never an SVN-backed Salon root, so no storage credentials apply.
        try (FileStore fileStore = FileStore.build( sandboxPath, null, null ))
        {
            if (null == fileStore)
            {
                throw new UncheckedIOException(
                        new IOException( "Unable to open file store for sandbox: " + sandbox ) );
            }
            
            return switch (toolName)
            {
                case "read_file" -> readFile( root, sandboxPath, fileStore );
                case "write_file" -> writeFile( root, sandboxPath, fileStore );
                case "get_file_metadata" -> getFileMetadata( root, sandboxPath, fileStore );
                default -> toErrorResult( toolName + " is not a valid tool." );
            };
        }
    }
    
    private String readFile( JsonNode arguments, Path sandbox, FileStore fileStore )
    {
        try
        {
            String filename = extractStringProperty( arguments, "filename" );
            String content = fileStore.read( filename );
            
            if (null == content)
            {
                return toErrorResult( "No such file, or failed to read: " + filename );
            }
            
            return toJsonResult( content, false );
        }
        catch (ParseException e)
        {
            return toErrorResult( "Unable to find the parameter \"filename\"");
        }
    }
    
    private String writeFile( JsonNode arguments, Path sandbox, FileStore fileStore )
    {
        try
        {
            String filename = extractStringProperty( arguments, "filename" );
            String content = extractStringProperty( arguments, "content" );
            
            Path target = sandbox.resolve( filename );
            
            fileStore.write( Path.of( filename ), content );
            
            // FileStore.write() returns void and swallows I/O failures internally
            // (logged to stderr), so success is reported optimistically here —
            // there is currently no way for this method to detect a failed write.
            return toJsonResult( "Wrote " + content.length() + " characters to " + filename, false );
        }
        catch (ParseException e)
        {
            return toErrorResult( "Unable to find the parameter \"filename\" or \"contents.\"");
        }
    }
    
    private String getFileMetadata( JsonNode arguments, Path sandbox, FileStore fileStore )
    {
        try
        {
            String filename = extractStringProperty( arguments, "filename" );
            try
            {
                byte[] bytes = fileStore.readBytes( filename );
                
                ObjectNode result = JSON.createObjectNode();
                result.put( "filename", filename );
                result.put( "exists", null != bytes );
                
                if (null != bytes)
                {
                    result.put( "sizeBytes", bytes.length );
                }
                return JSON.writeValueAsString( result );
            }
            catch (JsonProcessingException ignore)
            {
               // Impossible to happen, here to satisfy the compiler.
                return "";
            }
        }
        catch (ParseException e)
        {
            return toErrorResult( "Unable to find the parameter \"filename\"");
        }
    }
}