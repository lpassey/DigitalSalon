package com.passkeysoft.digitalsalon.api;


import com.passkeysoft.digitalsalon.dto.*;

import com.passkeysoft.digitalsalon.svn.FileStore;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;

import static com.passkeysoft.digitalsalon.core.MasterControlProgramTest.MODEL_ID;

public class MockAIClient extends ClaudeClient
{
    static public boolean returnFailure = false;
    static public GenerationConfig lastConfig = null;
    static public String lastRequest;
    
    public MockAIClient( HttpClient httpClient, Path datadir, String endpoint, String filesEndpoint )
    {
        super( httpClient, datadir, endpoint, filesEndpoint );
    }

    @Override
    public List<AIResponsePair> send( AIRequest request, GenerationConfig config,
            String modelName, String credentials, FileStore fileStore )
    {
        lastConfig = config;
        lastRequest = buildRequestBody( request, config, modelName, 0, "API Key", fileStore );
        if (returnFailure)
            return List.of( new AIResponsePair( AIResponse.forFailure( MODEL_ID, modelName,
                    "HTTP_ERROR_500", "Internal server error",
                    "976eb5e7-4021-4a36-9d77-e7070694c7a4" ),
                    null ) );
        if (!config.tools.isEmpty())
        {
            Exchange last = request.exchanges.getLast();
            if (last.parts.getFirst() instanceof TextPart foo)
            {
                if (foo.text.contains( "read appendix-a" ))
                {
                    return List.of( new AIResponsePair( AIResponse.forToolCalls(
                            MODEL_ID, modelName, "A_tool_call_id", config.tools.getLast().name,
                            "{\"filename\":\"appendix-a.pdf\"}",
                            "", null,   // thoughtSignature is required for Gemini
                            "976eb5e7-4021-4a36-9d77-e7070694c7a4", 10, 10, 0 ),
                            null ) );
                }
            }
        }
        return List.of( new AIResponsePair( AIResponse.forText(MODEL_ID, modelName,
                "This is a stub LLM response.", null,
                "976eb5e7-4021-4a36-9d77-e7070694c7a4", 10, 20, 0 ),
                 null ));
    }

    @Override protected String getEndpointUrl( String m, String k ) { return ""; }
    @Override public String uploadFile( byte[] b, String p, String k ) { return null; }
    @Override public List<ProviderFile> getFileList( String k ) { return List.of(); }

    @Override
    public void deleteFile( String fileReference, String apiKey )
    {

    }

//    @Override
//    protected String buildRequestBody( AIRequest r, GenerationConfig c,
//            String m, int p, String k, FileStore f ) { return ""; }
    
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> b, int i, String m, FileStore f )
    {
        return null;
    }
}
