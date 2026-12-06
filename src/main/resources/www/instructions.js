    // ---- Personal instructions: a panel for any dialog, and the editor it opens ----
    //
    // buildMyInstructionsPanel() copies the my-instructions-template into a
    // container inside some dialog. refreshMyInstructionsPanel() fills that copy's
    // nickname list, and is called whenever the dialog holding the panel opens.

    // Nickname whose instruction is open in the editor; null for the one covering every model.
    let editingNickname = null;

    function buildMyInstructionsPanel( container )
    {
        container.appendChild( document.getElementById( 'my-instructions-template' ).content.cloneNode( true ) );
    }

    // Lists the participant's model nicknames in the panel inside container,
    // each opening that model's instruction.
    function refreshMyInstructionsPanel( container )
    {
        const list = container.querySelector( '.my-model-instructions' );
        fetch( '/salon/' + SALON_ENC + '/models' )
            .then( r =>
            {
                if ( !r.ok ) throw new Error( 'status ' + r.status );
                return r.json();
            } )
            .then( nicknames =>
            {
                list.textContent = '';
                const allModels = document.createElement( 'a' );
                allModels.href = 'javascript:void(0)';
                allModels.textContent = 'All models';
                allModels.style.display = 'block';
                allModels.onclick = function() { openMyInstructionDialog( null ); };
                list.appendChild( allModels );
                for ( const nickname of nicknames )
                {
                    const link = document.createElement( 'a' );
                    link.href = 'javascript:void(0)';
                    link.textContent = nickname;
                    link.style.display = 'block';
                    link.onclick = function() { openMyInstructionDialog( nickname ); };
                    list.appendChild( link );
                }
            } )
            .catch( err =>
            {
                console.warn( 'Failed to load model nicknames:', err );
                list.textContent = 'Could not load your models.';
            } );
    }

    function openMyInstructionDialog( nickname )
    {
        editingNickname = nickname;
        document.getElementById( 'my-instruction-title' ).textContent = null === nickname
                ? 'My instruction for every model in this Salon'
                : 'My instruction for ' + nickname;
        const textarea = document.getElementById( 'my-instruction-content' );
        textarea.value = '';
        updateMyInstructionSaveButton();
        document.getElementById( 'my-instruction-remove' ).disabled = true;

        fetch( '/salon/' + SALON_ENC + '/my-instruction'
                + ( null === nickname ? '' : '/' + encodeURIComponent( nickname ) ) )
            .then( r =>
            {
                // No instruction yet (or no endpoint yet): start empty.
                if ( 404 === r.status ) return '';
                if ( !r.ok ) throw new Error( 'status ' + r.status );
                return r.text();
            } )
            .then( text =>
            {
                textarea.value = text;
                updateMyInstructionSaveButton();
                document.getElementById( 'my-instruction-remove' ).disabled = 0 === text.length;
            } )
            .catch( err =>
            {
                console.warn( 'Failed to load my instruction:', err );
                document.getElementById( 'my-instruction-dialog' ).close();
                document.getElementById( 'error-message' ).textContent = 'Failed to load your instruction.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
        const dlg = document.getElementById( 'my-instruction-dialog' );
        dlg.style.left = dlg.style.top = dlg.style.margin = '';
        dlg.showModal();
    }

    function saveMyInstruction()
    {
        fetch( '/salon/' + SALON_ENC + '/my-instruction'
                + ( null === editingNickname ? '' : '/' + encodeURIComponent( editingNickname ) ),
             {
                 method: 'POST',
                 body: document.getElementById( 'my-instruction-content' ).value
             } )
            .then( r =>
            {
                if ( !r.ok ) throw new Error( 'status ' + r.status );
                document.getElementById( 'my-instruction-dialog' ).close();
            } )
            .catch( err =>
            {
                console.warn( 'Failed to save my instruction:', err );
                document.getElementById( 'error-message' ).textContent = 'Failed to save your instruction.';
                document.getElementById( 'error-dialog' ).showModal();
            } );
    }

    // Save is enabled only once the instruction has at least 10 characters,
    // not counting leading and trailing white space.
    function updateMyInstructionSaveButton()
    {
        document.getElementById( 'my-instruction-save' ).disabled =
                document.getElementById( 'my-instruction-content' ).value.trim().length < 10;
    }

    function removeMyInstruction()
    {
        fetch( '/salon/' + SALON_ENC + '/my-instruction'
                + ( null === editingNickname ? '' : '/' + encodeURIComponent( editingNickname ) ),
             { method: 'DELETE' } )
            .then( r =>
            {
                if ( !r.ok ) throw new Error( 'status ' + r.status );
                document.getElementById( 'my-instruction-dialog' ).close();
            } )
            .catch( err => console.warn( 'Failed to remove my instruction:', err ) );
    }

    document.getElementById( 'my-instruction-content' ).addEventListener( 'input', updateMyInstructionSaveButton );
    // ---- Personal instruction editor drag ----
    wireDialogDragAndResize( 'my-instruction-dialog', 'my-instruction-titlebar' );