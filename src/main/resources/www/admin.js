    // ---- Admin dialog ----
    // The Admin button's markup (and its onclick="window.location.href=...")
    // is built server-side in Tron.java, pointed at a route that was never
    // registered. Rather than changing that string (which would require
    // recompiling and restarting the server), this overrides the button's
    // onclick from here once the page has loaded, so iterating on the admin
    // flow only ever touches this file.
    // Splits the roster into Requests (pending, "+" approves) and
    // Participants ("−" removes) — admins are excluded from both, since
    // this dialog has no action to offer for them yet.
    let currentRoster = [];
    let editingInstructionName = null;
    // The personal-instructions panel also lives in the Admin dialog.
    const adminInstructions = document.getElementById( 'admin-my-instructions' );
    buildMyInstructionsPanel( adminInstructions );

   // Opens the Edit User Profile dialog (markup above, behavior in
    // salons.js via %PROFILE_SCRIPTS%) targeted at the clicked roster
    // entry. loadApiKeys() fetches that participant's models under the
    // caller's admin authority for this Salon — see
    // SalonController#handleGetParticipantModels.
    function openEditUserProfileDialog( participantId, displayName )
    {
        document.getElementById( 'api-key-dialog' ).showModal();
        // Raw %SALON%, not %SALON_ENC% — loadApiKeys() hands this to
        // URLSearchParams, which encodes it itself; passing the
        // already-percent-encoded form would double-encode it.
        loadApiKeys( participantId, SALON );
    }

    function openAdminDialog()
    {
        document.getElementById( 'admin-dialog' ).showModal();
        loadSalonInstructions();
        refreshAdminRoster();
        refreshMyInstructionsPanel( adminInstructions );
    }

    function renderAdminRoster( roster )
    {
        const container = document.getElementById( 'admin-roster' );
        container.textContent = '';

        const requests = roster.filter( entry => entry.role === 'pending' );
        const participants = roster.filter( entry => entry.role === 'participant' );

        container.appendChild(
                buildRosterSection( 'Requests', requests, '+', approveParticipant ) );
        container.appendChild(
                buildRosterSection( 'Members', participants, '−', removeParticipant ) );
    }

    // Builds one labeled section of the roster split — a heading, then
    // either "None" or a list of rows, each prefixed with a button (styled
    // like the Edit User Profile dialog's "−" button) that performs the
    // section's action on that entry.
    function buildRosterSection( heading, entries, buttonLabel, buttonHandler )
    {
        const section = document.createElement( 'div' );
        section.style.flex = '1';
        const h3 = document.createElement( 'h4' );
        h3.style.margin = '0.5rem 0 0.25rem 0';
        h3.textContent = heading;
        section.appendChild( h3 );

        if ( 0 === entries.length )
        {
            const empty = document.createElement( 'p' );
            empty.style.color = '#888';
            empty.style.fontStyle = 'italic';
            empty.style.margin = '0';
            empty.textContent = 'None';
            section.appendChild( empty );
            return section;
        }

        const list = document.createElement( 'ul' );
        list.style.listStyle = 'none';
        list.style.padding = '0';
        entries.forEach( entry => {
            const row = document.createElement( 'li' );
            row.style.display = 'flex';
            row.style.gap = '0.35rem';
            row.style.alignItems = 'center';
            row.style.padding = '0.1rem 0';

            const button = document.createElement( 'button' );
            button.textContent = buttonLabel;
            button.onclick = function() { buttonHandler( entry.participantId ); };
            row.appendChild( button );

            const name = document.createElement( 'a' );
            name.href = 'javascript:void(0)';
            name.textContent = entry.displayName;
            name.onclick = function() { openEditUserProfileDialog( entry.participantId, entry.displayName ); };
            row.appendChild( name );

            list.appendChild( row );
        } );
        section.appendChild( list );
        return section;
    }

    // Re-fetches and re-renders the roster without re-opening the dialog —
    // used both by openAdminDialog() and after approve/remove, since
    // calling showModal() on an already-open dialog throws.
    function refreshAdminRoster()
    {
        fetch( '/salon/' + SALON_ENC + '/participants' )
            .then( r => {
                if ( !r.ok )
                    throw new Error( 'status ' + r.status );
                return r.json();
            } )
            .then( roster => {
                currentRoster = roster;
                renderAdminRoster( roster ); })
            .catch( () => {
                const container = document.getElementById( 'admin-roster' );
                container.innerHTML = '<p><em>Could not load participants.</em></p>';
            } );
    }

    // Requests the transcript as a POST (per the endpoint's semantics —
    // it's an action, not an idempotent fetch) and saves the response
    // blob as a file, reading the suggested filename from the server's
    // Content-Disposition header when present.
    function populateExportDestinationSelect()
    {
        const select = document.getElementById( 'export-destination-select' );
        select.innerHTML = '';
        currentRoster
                .filter( entry => entry.role !== 'pending' )
                .forEach( entry => {
                    const option = document.createElement( 'option' );
                    option.value = entry.participantId;
                    option.textContent = entry.displayName;
                    select.appendChild( option );
                } );
    }

    function updateExportDestinationField()
    {
        const destinationType = document.querySelector( 'input[name="export-destination-type"]:checked' ).value;
        const select = document.getElementById( 'export-destination-select' );
        const text = document.getElementById( 'export-destination-text' );
        if ( 'email' === destinationType )
        {
            populateExportDestinationSelect();
            select.style.display = '';
            text.style.display = 'none';
        }
        else
        {
            select.style.display = 'none';
            text.style.display = '';
        }
    }

    function openExportDialog()
    {
        updateExportDestinationField();
        document.getElementById( 'export-dialog' ).showModal();
    }

    function generateTranscript()
    {
        const destinationType = document.querySelector( 'input[name="export-destination-type"]:checked' ).value;
        const destination = ( 'email' === destinationType )
                ? document.getElementById( 'export-destination-select' ).value
                : document.getElementById( 'export-destination-text' ).value;

        fetch( '/salon/' + SALON_ENC + '/export', {
            method: 'POST',
            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'salon_name=' + encodeURIComponent( SALON )
                    + '&destination=' + encodeURIComponent( destination )
                    + '&destination_type=' + encodeURIComponent( destinationType )
        } )
            .then( r => r.json() )
            .then( result => {
                if ( result.success )
                    document.getElementById( 'export-dialog' ).close();
                else
                {
                    document.getElementById( 'error-message' ).textContent =
                            result.message || 'Failed to export transcript.';
                    document.getElementById( 'error-dialog' ).showModal();
                }
            } )
            .catch( err => {
                console.warn( 'Export failed:', err );
                document.getElementById( 'error-message' ).textContent = 'Failed to export transcript.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
    }

// this is Claude's old code
//    function approveParticipant( participantId )
//    {
//        fetch( '/salon/%SALON_ENC%/approve', {
//            method: 'POST',
//            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
//            body: 'participantId=' + encodeURIComponent( participantId )
//        } )
//            .then( r => { if ( !r.ok ) throw new Error( 'status ' + r.status ); } )
//            .then( refreshAdminRoster )
//            .catch( err => console.warn( 'Approve failed:', err ) );
//    }

    // This is the alleged improvement.
    function approveParticipant( participantId )
    {
        fetch( '/salon/' + SALON_ENC + '/approve', {
            method: 'POST',
            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'participantId=' + encodeURIComponent( participantId )
        } )
        .then( r => r.json() )
        .then( result => {
            if ( result.success )
                refreshAdminRoster();
            else
            {
                document.getElementById( 'error-message' ).textContent =
                        result.message || 'Failed to approve participant.';
                document.getElementById( 'error-dialog' ).showModal();
            }
        } )
        .catch( err => {
            console.warn( 'Approve failed:', err );
            document.getElementById( 'error-message' ).textContent = 'Failed to approve participant.';
            document.getElementById( 'error-dialog' ).showModal();
        } );
    }

//    function removeParticipant( participantId )
//    {
//        fetch( '/salon/%SALON_ENC%/remove', {
//            method: 'POST',
//            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
//            body: 'participantId=' + encodeURIComponent( participantId )
//        } )
//            .then( r => { if ( !r.ok ) throw new Error( 'status ' + r.status ); } )
//            .then( refreshAdminRoster )
//            .catch( err => console.warn( 'Remove failed:', err ) );
//    }

    function removeParticipant( participantId )
    {
        fetch( '/salon/' + SALON_ENC + '/remove', {
            method: 'POST',
            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'participantId=' + encodeURIComponent( participantId )
        } )
        .then( r => r.json() )
        .then( result => {
            if ( result.success )
                refreshAdminRoster();
            else
            {
                document.getElementById( 'error-message' ).textContent =
                        result.message || 'Failed to remove participant.';
                document.getElementById( 'error-dialog' ).showModal();
            }
        } )
        .catch( err => {
            console.warn( 'Remove failed:', err );
            document.getElementById( 'error-message' ).textContent = 'Failed to remove participant.';
            document.getElementById( 'error-dialog' ).showModal();
        } );
    }

    function loadSalonInstructions()
    {
        fetch( '/salon/instructions?salonId=' + SALON_ENC )
            .then( r => r.json() )
            .then( fileNames => {
                const container = document.getElementById( 'instructions-list' );
                container.innerHTML = '';
                fileNames.forEach( fileName => {
                    const link = document.createElement( 'a' );
                    link.href = 'javascript:void(0)';
                    link.textContent = fileName;
                    link.style.display = 'block';
                    link.onclick = function() { openEditInstructionDialog( fileName ); };
                    container.appendChild( link );
                } );
            } )
            .catch( err => console.warn( 'Failed to load salon instructions:', err ) );
    }

    function openEditInstructionDialog( fileName )
    {
        editingInstructionName = fileName;
        document.getElementById( 'instruction-dialog-title' ).textContent = fileName;
        document.getElementById( 'instruction-name-select' ).style.display = 'none';
        const textarea = document.getElementById( 'instruction-content' );
        textarea.value = '';
        textarea.style.display = '';

        fetch( '/salon/instructions/' + encodeURIComponent( fileName ) + '?salonId=' + SALON_ENC )
                .then( r =>
                {
                    if ( !r.ok ) throw new Error( 'status ' + r.status );
                    return r.text();
                } )

            .then( text => { textarea.value = text; } )
            .catch( err =>
            {
                console.warn( 'Failed to load instruction file:', err );
                document.getElementById( 'edit-instruction-dialog' ).close();
                document.getElementById( 'error-message' ).textContent = 'Failed to load instruction file.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
        const dlg = document.getElementById( 'edit-instruction-dialog' );
        dlg.style.left = dlg.style.top = dlg.style.margin = '';
        dlg.showModal();
    }

    // New-file case: ask Tron for the acceptable names, show the select,
    // and hide the textarea until one is chosen. Content starts empty —
    // there's nothing to load for a file that doesn't exist yet.
    function createNewInstruction()
    {
        editingInstructionName = null;
        document.getElementById( 'instruction-dialog-title' ).textContent = 'New Instruction';
        const select = document.getElementById( 'instruction-name-select' );
        const textarea = document.getElementById( 'instruction-content' );
        textarea.value = '';
        textarea.style.display = 'none';

        fetch( '/salon/' + SALON_ENC + '/instructions/names' )
            .then( r =>
            {
                if ( !r.ok ) throw new Error( 'status ' + r.status );
                return r.json();
            } )
            .then( names => {
                select.innerHTML = '<option value="">Choose a name…</option>';
                names.forEach( name => {
                    const option = document.createElement( 'option' );
                    option.value = name;
                    option.textContent = name;
                    select.appendChild( option );
                } );
                select.style.display = '';
            } )
//            .catch( err => console.warn( 'Failed to load available instruction names:', err ) );
            .catch( err =>
            {
//               console.warn( 'Failed to load available provider names:', err );
                document.getElementById( 'edit-instruction-dialog' ).close();
                document.getElementById( 'error-message' ).textContent = 'Failed to load available provider names.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
        const dlg = document.getElementById( 'edit-instruction-dialog' );
        dlg.style.left = dlg.style.top = dlg.style.margin = '';
        dlg.showModal();
    }

    // Picking a name is what advances past the "select one before
    // continuing" step — the select disappears and the (empty) textarea
    // for the new file takes its place.
    document.getElementById( 'instruction-name-select' ).addEventListener( 'change', function()
    {
        if ( this.value )
        {
            editingInstructionName = this.value;
            document.getElementById( 'instruction-dialog-title' ).textContent = this.value;
            this.style.display = 'none';
        const textarea = document.getElementById( 'instruction-content' );
        textarea.style.display = '';
        textarea.value = '';

        fetch( '/salon/instructions/default.md?salonId=' + SALON_ENC )
            .then( r => r.ok ? r.text() : '' )
            .then( text => { textarea.value = text; } )
            .catch( () => {} );
        }
    } );

    function saveInstructionEdit()
    {
        const content = document.getElementById( 'instruction-content' ).value;
        fetch( '/salon/' + SALON_ENC + '/instructions/' + encodeURIComponent( editingInstructionName ), {
            method: 'POST',
            body: content
        } )
        .then( r =>
        {
            if ( !r.ok ) throw new Error( 'status ' + r.status );
            document.getElementById( 'edit-instruction-dialog' ).close();
            loadSalonInstructions();
        } )
        .catch( err =>
        {
            console.warn( 'Failed to save instruction file:', err );
            document.getElementById( 'error-message' ).textContent = 'Failed to save instruction file.';
            document.getElementById( 'error-dialog' ).showModal();
        } );
    }

    // ---- Admin selection of contributions for supersession ----
    // The selection is a run of rows adjacent as presented. A click inside
    // the selection is ignored; a click on the row just before the first or
    // just after the last extends it; any other click starts a new selection.
    function selectContribution( row )
    {
        if ( row.classList.contains( 'selected' ) )
            return;
        const selected = conversation.querySelectorAll( '.contribution.selected' );
        if (    0 < selected.length
             && row !== selected[0].previousElementSibling
             && row !== selected[selected.length - 1].nextElementSibling )
            selected.forEach( r => r.classList.remove( 'selected' ) );
        row.classList.add( 'selected' );
    }

    // Right-click on a selected contribution offers Supersede.
    conversation.addEventListener( 'contextmenu', function( e )
    {
        if ( null === e.target.closest( '.contribution.selected' ) )
            return;
        e.preventDefault();
        const menu = document.getElementById( 'supersede-menu' );
        menu.style.left = e.clientX + 'px';
        menu.style.top = e.clientY + 'px';
        menu.style.display = 'block';
    } );

    function openSupersedeDialog()
    {
        supersededIds = Array.from( conversation.querySelectorAll( '.contribution.selected' ) )
                .map( row => Number( row.dataset.recordId ) );
        openContributeDialog( true );
    }

    // Any click closes the menu, including the click on Supersede itself.
    document.addEventListener( 'click', function()
    {
        document.getElementById( 'supersede-menu' ).style.display = 'none';
    } );


