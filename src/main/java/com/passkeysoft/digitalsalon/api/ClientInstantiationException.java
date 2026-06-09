package com.passkeysoft.digitalsalon.api;

/**
 * Thrown by {@link AIClient#forModel} when the specified AIClient
 * subclass cannot be instantiated.
 *
 * <p>Common causes:</p>
 * <ul>
 *   <li>The {@code client_class} value in the {@code models} table does
 *       not name a class on the classpath.</li>
 *   <li>The named class does not provide the canonical constructor
 *       {@code (HttpClient, Path, String)}.</li>
 *   <li>The constructor threw an exception during instantiation.</li>
 * </ul>
 *
 * <p>This is a checked exception so that every call site is forced to
 * handle the failure explicitly. The MCP must not allow an
 * uninstantiable client class to crash the process — the correct
 * response is to log the error, mark the affected model as unavailable
 * for this session, and continue serving other participants.</p>
 */
public class ClientInstantiationException extends Exception
{
    /** The modelId for which instantiation failed. */
    public final String modelId;
    
    /** The clientClass string that could not be loaded or instantiated. */
    public final String clientClass;
    
    ClientInstantiationException( String modelId, String clientClass,
            String message, Throwable cause )
    {
        super( message, cause );
        this.modelId     = modelId;
        this.clientClass = clientClass;
    }
}