package com.passkeysoft.digitalsalon.api;


import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.ProviderFile;
import com.passkeysoft.digitalsalon.dto.UserCredentials;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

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
    public AIResponse send( AIRequest request, GenerationConfig config,
            String modelName, UserCredentials credentials )
    {
        lastConfig = config;
        if ( returnFailure )
            return AIResponse.forFailure( MODEL_ID, modelName, "HTTP_ERROR_500",
                    "Internal server error", "976eb5e7-4021-4a36-9d77-e7070694c7a4" );

        return AIResponse.forText(MODEL_ID, modelName,
                "This is a stub LLM response.", null,
                "976eb5e7-4021-4a36-9d77-e7070694c7a4", 10, 20, 0 );
    }

    @Override protected String getEndpointUrl( String m, String k ) { return ""; }
    @Override public String uploadFile( byte[] b, String p, String k ) { return null; }
    @Override public List<ProviderFile> getFileList( String k ) { return List.of(); }
    
    @Override
    public void deleteFile( String fileReference, String apiKey )
    {
    
    }
    
    @Override protected String buildRequestBody( AIRequest r, GenerationConfig c,
            String m, int p, UserCredentials k ) { return ""; }
    @Override protected AIResponse parseResponse( HttpResponse<String> b, int i, String m )
    {
        return null;
    }
}
