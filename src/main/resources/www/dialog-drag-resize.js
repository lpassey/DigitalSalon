// Wires one dialog's titlebar for drag (mouse, and single-finger touch)
// and the dialog itself for two-finger pinch-resize. touch-action:none
// on the dialog (see CSS) is what stops the browser from treating these
// touches as page pan/zoom, so no preventDefault() is needed here.
//
// Shared by salons.html (new-salon-dialog) and contribution.html
// (contribute-dialog, edit-instruction-dialog) — pulled out of
// contribution.html's inline script so both templates get the same
// drag/resize behavior from one place instead of duplicating it.
function wireDialogDragAndResize( dialogId, titlebarId )
{
    const dlg = document.getElementById( dialogId );
    const handle = document.getElementById( titlebarId );
    let dragging = false, startX, startY, origX, origY;
    let resizing = false, startDeltaX = 0, startDeltaY = 0, origWidth = 0, origHeight = 0;

    handle.addEventListener( 'mousedown', function( e )
    {
        dragging = true;
        startX = e.clientX;
        startY = e.clientY;
        const rect = dlg.getBoundingClientRect();
        origX = rect.left;
        origY = rect.top;
        e.preventDefault();
    } );

    document.addEventListener( 'mousemove', function( e )
    {
        if ( !dragging ) return;
        dlg.style.left = (origX + e.clientX - startX) + 'px';
        dlg.style.top  = (origY + e.clientY - startY) + 'px';
        dlg.style.margin = '0';
    } );

    document.addEventListener( 'mouseup', function() { dragging = false; } );

    // ---- Touch drag: one finger on the titlebar moves the dialog ----
    handle.addEventListener( 'touchstart', function( e )
    {
        if ( 1 !== e.touches.length ) return;   // a second finger starts a pinch instead
        dragging = true;
        startX = e.touches[0].clientX;
        startY = e.touches[0].clientY;
        const rect = dlg.getBoundingClientRect();
        origX = rect.left;
        origY = rect.top;
    }, { passive: true } );

    document.addEventListener( 'touchmove', function( e )
    {
        if ( !dragging || 1 !== e.touches.length ) return;
        dlg.style.left = (origX + e.touches[0].clientX - startX) + 'px';
        dlg.style.top  = (origY + e.touches[0].clientY - startY) + 'px';
        dlg.style.margin = '0';
    }, { passive: true } );

    document.addEventListener( 'touchend', function( e )
    {
        if ( e.touches.length < 1 ) dragging = false;
    } );

    // ---- Touch resize: two-finger pinch anywhere on the dialog ----
    // Each axis resizes independently by how far that axis's finger
    // separation has changed since the pinch started — a vertical pinch
    // (deltaY grows, deltaX doesn't) changes height only, a horizontal
    // pinch changes width only, and a corner-to-corner pinch changes
    // both, matching the old uniform behavior. Additive per-axis delta
    // is used instead of a per-axis ratio to avoid dividing by a
    // near-zero start distance when a pinch begins nearly aligned to
    // one axis.
    dlg.addEventListener( 'touchstart', function( e )
    {
        if ( 2 !== e.touches.length ) return;
        resizing = true;
        startDeltaX = Math.abs( e.touches[0].clientX - e.touches[1].clientX );
        startDeltaY = Math.abs( e.touches[0].clientY - e.touches[1].clientY );
        const rect = dlg.getBoundingClientRect();
        origWidth = rect.width;
        origHeight = rect.height;
    }, { passive: true } );

    dlg.addEventListener( 'touchmove', function( e )
    {
        if ( !resizing || 2 !== e.touches.length ) return;
        const deltaX = Math.abs( e.touches[0].clientX - e.touches[1].clientX );
        const deltaY = Math.abs( e.touches[0].clientY - e.touches[1].clientY );
        // Floor prevents pinching the dialog down to nothing.
        dlg.style.width  = Math.max( 200, origWidth  + (deltaX - startDeltaX) ) + 'px';
        dlg.style.height = Math.max( 150, origHeight + (deltaY - startDeltaY) ) + 'px';
    }, { passive: true } );

    dlg.addEventListener( 'touchend', function( e )
    {
        if ( e.touches.length < 2 ) resizing = false;
    } );
}
