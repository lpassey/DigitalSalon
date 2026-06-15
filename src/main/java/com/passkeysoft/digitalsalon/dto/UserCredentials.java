package com.passkeysoft.digitalsalon.dto;

/**
 * Transient credential carrier resolved by MCP and passed to
 * {@link com.passkeysoft.digitalsalon.api.AIClient#send}.
 *
 * <p>Instances of this class are constructed on demand for a single
 * invocation and discarded immediately afterward. They are never stored
 * or logged.</p>
 */
public class UserCredentials
{
    /** The provider API key. */
    public final String apiKey;

    /** The VCS (version control system) username. */
    public final String vcsUsername;

    /** The VCS (version control system) password. */
    public final String vcsPassword;

    /**
     * Constructs a UserCredentials instance with the given credential values.
     *
     * @param apiKey      the provider API key
     * @param vcsUsername the VCS username
     * @param vcsPassword the VCS password
     */
    public UserCredentials( String apiKey, String vcsUsername, String vcsPassword )
    {
        this.apiKey      = apiKey;
        this.vcsUsername = vcsUsername;
        this.vcsPassword = vcsPassword;
    }
}
