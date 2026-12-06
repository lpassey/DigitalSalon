    // ---- Contribute dialog ----

    // Ticks every preselected tool that is enabled (a model is chosen) and that the
    // user has not unticked since the dialog was last opened fresh.
    function applyPreselection()
    {
        document.querySelectorAll( '#tool-list input[data-preselected="true"]' ).forEach( function( cb )
        {
            if ('true' !== cb.dataset.declined )
                cb.checked = true;
        } );
    }

    function openContributeDialog( modal )
    {
        // A fresh open forgets earlier refusals; a reopen after Pause or an error keeps them.
        if ( !preserveFormOnClose )
            document.querySelectorAll( '#tool-list input[data-preselected="true"]' )
                    .forEach( cb => delete cb.dataset.declined );

        applyPreselection();
        /* Snapshot form state before rebuilding, so it can be restored after an error. */
        const savedModelId = preserveFormOnClose
                ? document.getElementById( 'model-select' ).value
                : null;
        const savedFileNames = preserveFormOnClose
                ? Array.from( document.querySelectorAll( 'input[name="file_names"]:checked' ) )
                        .map( cb => cb.value )
                : [];

        fetch( '/salon/' + SALON_ENC + '/models' )
            .then( r => r.json() )
            .then( models => {
                const select = document.getElementById( 'model-select' );
                select.innerHTML = '<option value="">None</option>';
                models.forEach( modelId => {
                    const option = document.createElement( 'option' );
                    option.value = modelId;
                    option.textContent = modelId;
                    select.appendChild( option );
                } );
                if ( null !== savedModelId )
                    select.value = savedModelId;
            } )
            .catch( err => console.warn( 'Failed to load models:', err ) );

        fetch( '/salon/' + SALON_ENC + '/files' )
            .then( r => r.json() )
            .then( files => {
                const container = document.getElementById( 'file-list' );
                container.innerHTML = '';
                if ( files.length === 0 ) {
                    container.innerHTML = '<em>No files</em>';
                    return;
                }
                files.forEach( fileName => {
                    const label = document.createElement( 'label' );
                    const input = document.createElement( 'input' );
                    input.type = 'checkbox';
                    input.name = 'file_names';
                    input.value = fileName.name;
                    input.addEventListener( 'change', updateFileSelectionLabel );
                    label.appendChild( input );
                    label.appendChild( document.createTextNode( ' ' + fileName.name ) );
                    label.title = fileName.lastModified + ', ' + fileName.sizeBytes + ' bytes';

                    container.appendChild( label );
                } );
                if ( savedFileNames.length > 0 )
                {
                    document.querySelectorAll( 'input[name="file_names"]' ).forEach( cb => {
                        if ( savedFileNames.includes( cb.value ) )
                            cb.checked = true;
                    } );
                    updateFileSelectionLabel();
                }
            } )
            .catch( err => console.warn( 'Failed to load files:', err ) );

        // Superseding is text only: no model, tools, files or Branch.
        document.querySelector( '#contribute-dialog .selector-panel' ).style.display =
                null === supersededIds ? '' : 'none';
        document.getElementById( 'contrib-branch' ).style.display =
                null === supersededIds ? '' : 'none';
        document.getElementById( 'contrib-title' ).textContent = null === supersededIds
                ? 'Contribute'
                : 'Supersede ' + supersededIds.map( id => '[' + id + ']' ).join( ' ' );
        const dlg = document.getElementById( 'contribute-dialog' );

        // A prior drag leaves left/top/margin set on the element itself,
        // which would otherwise carry over and could open partly off-screen.
        // Clearing them restores the UA's native centering each time.
        dlg.style.left = dlg.style.top = dlg.style.margin = '';
        if ( modal )
            dlg.showModal();
        else
            dlg.show();
    }

    document.getElementById( 'model-select' )
            .addEventListener( 'change', function()
            {
                const enabled = !!this.value;
                document.querySelectorAll( '#tool-list input[type="checkbox"]' )
                        .forEach( function( cb )
                        {
                            cb.disabled = !enabled;
                            if ( !enabled ) cb.checked = false;
                        } );
               applyPreselection();
            } );

    // Record an explicit untick so that a later model change does not re-tick the box.
    document.querySelectorAll( '#tool-list input[data-preselected="true"]' ).forEach( function( cb )
    {
        cb.addEventListener( 'change', function() { this.dataset.declined = this.checked ? 'false' : 'true'; } );
    } );

    function submitContribution( strBranch )
    {
        submissionErrored = false;
        const form = document.getElementById( 'contribute-form' );

//        const modelId = document.getElementById( 'model-select' ).value;
//        const data = new FormData( form );
        // A superseding contribution carries only its text and the superseded ids.
        const modelId = null === supersededIds ? document.getElementById( 'model-select' ).value : '';
        const data = null === supersededIds ? new FormData( form ) : new FormData();
        if ( null !== supersededIds )
        {
           // Empty text cancels.
           if ( '' === document.getElementById( 'contrib-utterance' ).value.trim() )
           {
               document.getElementById( 'contribute-dialog' ).close();
               return;
           }
           data.append( 'utterance', document.getElementById( 'contrib-utterance' ).value );
           supersededIds.forEach( id => data.append( 'supersede', id ) );
        }
        if (strBranch != null && '' !== strBranch.trim())
            data.append( 'branch', strBranch.trim() )

        // If a model response is expected, set wait cursor before closing the
        // dialog so the class survives the modal backdrop repaint.
        if ( modelId )
        {
            waitingForModel = true;
        }
        preserveFormOnClose = true;
        document.getElementById( 'wait-overlay' ).style.display = 'block';
        document.getElementById( 'contribute-dialog' ).close();

        fetch( '/salon/' + SALON_ENC + '/contribute'
               + ( connectionId ? '?connectionId=' + encodeURIComponent( connectionId ) : '' ),
             {
                   method: 'POST',
                   body: new URLSearchParams( data )
             } )
        .then( r => r.json() )
        .then( json =>
        {
            if (!submissionErrored)
            {
               preserveFormOnClose = false;
               cancelSupersession();
               conversation.querySelectorAll( '.contribution.selected' )
                       .forEach( row => row.classList.remove( 'selected' ) );
            }
            if ( json.redirect )
            {
                document.querySelectorAll( 'dialog[open]' ).forEach( d => d.close() );
                window.location.href = json.redirect;
            }
        } )
       .catch( err => {
            document.getElementById( 'wait-overlay' ).style.display = 'none';
            waitingForModel = false;
            console.warn( 'Submit error:', err );
       } );
    }

    // Clear contribution text whenever the dialog is closed
    document.getElementById( 'contribute-dialog' ).addEventListener( 'close', function()
    {
        if ( !preserveFormOnClose )
        {
            cancelSupersession();
            clearFiles();
            document.getElementById( 'contrib-utterance' ).value = '';
            document.querySelectorAll( '#tool-list input[type="checkbox"]' ).forEach( function( cb )
            {
                cb.disabled = true;
                cb.checked = false;
            } );
            document.getElementById( 'selected-tools' ).innerHTML = '';
            document.getElementById( 'tool-details' ).open = false;
            updateFileSelectionLabel();
        }
    } );

    // wireDialogDragAndResize is defined in the shared /dialog-drag-resize.js
    // (loaded above), not here — contribute-dialog and edit-instruction-dialog
    // shared one copy of this function inline; new-salon-dialog in salons.html
    // needed it too, so it now lives in one file both templates load.

    // ---- Dialog drag ----
    wireDialogDragAndResize( 'contribute-dialog', 'contrib-titlebar' );

    // ---- Edit Instruction dialog drag ----
    wireDialogDragAndResize( 'edit-instruction-dialog', 'instruction-titlebar' );

    function clearFiles()
    {
        document.querySelectorAll( 'input[name="file_names"]:checked' ).forEach( cb => cb.checked = false );
        updateFileSelectionLabel();
    }

    document.getElementById( 'tool-details' ).addEventListener( 'toggle', function()
    {
        const span = document.getElementById( 'selected-tools' );
        if ( this.open )
        {
            span.innerHTML = '';
        }
        else
        {
            const checked = Array.from( document.querySelectorAll( '#tool-list input[type="checkbox"]:checked' ) )
                    .map( cb => cb.dataset.displayName );
            span.innerHTML = checked.map( name => '<br>&nbsp;-&nbsp;' + name ).join( '' );
        }
    } );

    // Ctrl+Enter (Cmd+Enter on Mac) submits the Contribute dialog; Escape
    // cancels it. Attached to the dialog itself so the shortcut fires
    // regardless of which control inside it currently has focus. Escape is
    // handled explicitly rather than relied on natively because the dialog
    // can be shown non-modally (dlg.show(), see openContributeDialog()),
    // and native Escape-closes-dialog behavior only applies to the modal
    // case (dlg.showModal()) -- this listener supplies it for both, and
    // preventDefault() on the Escape branch stops the browser's own
    // close-via-'cancel'-event from also firing, avoiding a double close.
    document.getElementById( 'contribute-dialog' ).addEventListener( 'keydown', function( e )
    {
        if ( 'Enter' === e.key && (e.ctrlKey || e.metaKey) )
        {
            e.preventDefault();
            submitContribution();
        }
        else if ( 'Escape' === e.key )
        {
            e.preventDefault();
            cancelSupersession();
            document.getElementById( 'contribute-dialog' ).close();
        }
    } );

    function updateFileSelectionLabel()
    {
        const checked = Array.from(
            document.querySelectorAll( '#file-list input[type=checkbox]:checked' )
        ).map( cb => cb.value );
        const label = document.getElementById( 'file-selection-label' );
        label.textContent = checked.length > 0 ? '(' + checked.join( ', ' ) + ')' : '(optional)';


        if ( checked.length === 0 )
            document.getElementById( 'file-details' ).open = false;
    }

   function branchContribution()
    {
        const input = document.getElementById( 'branch-name' );
        input.value = 'branch';
        document.getElementById( 'branch-dialog' ).showModal();
        input.select();
    }

    function confirmBranch()
    {
        const strBranch = document.getElementById( 'branch-name' ).value;
        document.getElementById( 'branch-dialog' ).close();
        if ( null != strBranch && '' !== strBranch.trim() )
            submitContribution( strBranch );
    }

    document.getElementById( 'branch-name' ).addEventListener( 'keydown', function( e )
    {
        if ( 'Enter' === e.key )
        {
            e.preventDefault();
            confirmBranch();
        }
    } );

   function pauseContribution()
    {
        preserveFormOnClose = true;
        document.getElementById( 'contribute-dialog' ).close();
    }
