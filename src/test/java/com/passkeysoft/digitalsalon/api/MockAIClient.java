package com.passkeysoft.digitalsalon.api;


import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.AIResponsePair;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.ProviderFile;

import com.passkeysoft.digitalsalon.svn.FileStore;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;

import static com.passkeysoft.digitalsalon.core.MasterControlProgramTest.MODEL_ID;

public class MockAIClient extends AIClient
{
    static public boolean returnFailure = false;
    static public GenerationConfig lastConfig = null;

    MockAIClient( HttpClient httpClient, Path datadir, String endpoint, String filesEndpoint )
    {
        super( httpClient, datadir, endpoint, filesEndpoint );
    }

    @Override
    public List<AIResponsePair> send( AIRequest request, GenerationConfig config,
            String modelName, String credentials, FileStore fileStore )
    {
        lastConfig = config;
        if ( returnFailure )
            return List.of( new AIResponsePair( AIResponse.forFailure( MODEL_ID, modelName,
                    "HTTP_ERROR_500","Internal server error",
                    "976eb5e7-4021-4a36-9d77-e7070694c7a4" ),
                    null ));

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

    @Override
    protected String buildRequestBody( AIRequest r, GenerationConfig c,
            String m, int p, String k, FileStore f ) { return ""; }
    @Override
    protected List<AIResponsePair> parseResponse( HttpResponse<String> b, int i, String m, FileStore f )
    {
        return null;
    }
}
