    // ---- Settings dialog (participants) ----

    // The personal-instructions panel lives in the Settings dialog.
    const settingsInstructions = document.getElementById( 'settings-my-instructions' );
    buildMyInstructionsPanel( settingsInstructions );

    function openSettingsDialog()
    {
        document.getElementById( 'settings-dialog' ).showModal();
        refreshMyInstructionsPanel( settingsInstructions );
    }

    function requestTranscript()
    {
        fetch( '/salon/' + SALON_ENC + '/transcript', { method: 'POST' } )
            .then( r => r.json() )
            .then( result =>
            {
                document.getElementById( 'error-message' ).textContent =
                        result.message || 'Failed to send transcript request.';
                document.getElementById( 'error-dialog' ).showModal();
                if ( result.success )
                    document.getElementById( 'transcript-btn' ).disabled = true;
            } )
            .catch( err => {
                console.warn( 'Transcript request error:', err );
                document.getElementById( 'error-message' ).textContent = 'Failed to request transcript.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
    }

        // ---- Join ----
        function requestJoin()
        {
            fetch( '/salon/' + SALON_ENC + '/join', { method: 'POST' } )
                .then( r => {
                    if ( !r.ok ) throw new Error( 'Join request failed' );
                    return r.text();
                    })
                .then( message => {
                    document.getElementById( 'error-message' ).textContent = message;
                    document.getElementById( 'error-dialog' ).showModal();
                } )
                .catch( err => {
                    console.warn( 'Join request error:', err );
                    document.getElementById( 'error-message' ).textContent = 'Failed to send join request.';
                    document.getElementById( 'error-dialog' ).showModal();
                } );
        }
