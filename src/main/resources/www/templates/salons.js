
// Edit User Profile dialog state.
//
// Everything that used to be a bare module-level global (pendingAdditions,
// pendingRemovals, pendingDefaultIndex, currentExistingKeys,
// currentAvailableModels, pendingNewModels, justAdded, hasKeyModifications)
// now lives on a single object, editProfileState, created fresh each time
// the dialog is opened via loadApiKeys(). This makes the dialog's subject
// explicit rather than implicit: editProfileState.participantId is the
// participant whose models are being edited, and editProfileState.salonId
// is the Salon establishing the caller's admin authority when that
// participant isn't the caller. Every function below reads and writes
// this one object instead of assuming "whoever the server decides."
let editProfileState = null;

// NOTE on identifier convention in this file:
// The backend (ParticipantManager) keys models virtually exclusively by the
// integer ModelRecord.modelId internally, but every client-facing boundary
// (addParticipantModel(), findModelByName(), the save payload) accepts and
// reconciles a modelName String instead, because the model name is what is
// meaningful to a human participant. To keep that reconciliation in one
// place (Tron/ParticipantManager) instead of leaking the integer id into
// the UI, every "working" record in this file — currentExistingKeys items,
// pendingAdditions items, and the save payload — uses a field literally
// named `modelId` whose value is actually the model's `modelName` string.
// currentAvailableModels holds raw ModelRecord objects from the server and
// is the only place with a genuine numeric `modelId`; anywhere this file
// reads from currentAvailableModels, it must use `.modelName`, never
// `.modelId`, to stay consistent with that convention.

/**
 * Opens the Edit User Profile dialog for a participant.
 *
 * @param {number|null} targetParticipantId the participant whose models to
 *   edit; omit (or pass null/undefined) to edit the caller's own models,
 *   which is what the Salons list page's "Edit User Profile" button does.
 * @param {string|null} salonId the Salon establishing the caller's admin
 *   authority; required by the server only when targetParticipantId is
 *   supplied and differs from the caller.
 */
function loadApiKeys(targetParticipantId, salonId)
{
  editProfileState =
  {
    participantId: targetParticipantId || null,
    salonId: salonId || null,
    pendingAdditions: [],
    pendingRemovals: [], // These are indices into currentExistingKeys
    pendingDefaultIndex: -1,
    currentExistingKeys: [],
    currentAvailableModels: [],
    pendingNewModels: [], // New model definitions to insert into the models table on save
    justAdded: false,
    hasKeyModifications: false
  };

  const params = new URLSearchParams();
  if (editProfileState.participantId) params.set('participantId', editProfileState.participantId);
  if (editProfileState.salonId) params.set('salonId', editProfileState.salonId);
  const query = params.toString();

  fetch('/participant/models' + (query ? '?' + query : ''))
    .then(r => r.json())
    .then(data =>
    {
      // Store current state for cancel
      editProfileState.currentExistingKeys = data.existing || [];
      editProfileState.currentAvailableModels = data.available || [];
      renderApiKeys();
    });
}

function renderAvailableModels()
{
  const nicknames = Array.from(document.querySelectorAll('#api-key-list input[id^="nick_"]'))
      .map(input => input.value.trim());
  let availHtml = '<h3>Add a Model Key</h3>';
  const filteredAvailable = editProfileState.currentAvailableModels.filter(m =>
    !nicknames.includes(m.modelName)
  );

  // Render available
  if (filteredAvailable.length > 0)
  {
    availHtml += '<ul style="list-style:none; padding:0; margin:0;">';
    filteredAvailable.forEach(function (model)
    {
      availHtml += '<li style="display:flex; gap:0.5rem; align-items:center; padding:0.25rem 0; justify-content:flex-start;">'
        + '<button onclick="addModelKey(\'' + model.modelName + '\')">+</button>'
        + '<span style="min-width:150px;">' + model.modelName + '</span>'
        + '</li>';
    });
    availHtml += '</ul>';
  }
  else
  {
    availHtml += '<p>All available models are already linked to your account.</p>';
  }
  document.getElementById('available-models').innerHTML = availHtml;
}

function renderApiKeys()
{
  // Build the existing list: start with currentExistingKeys, apply pending changes
  let existing = [];

  // Apply pending removals: skip indices in pendingRemovals
  editProfileState.currentExistingKeys.forEach(function (item, index)
  {
    if (!editProfileState.pendingRemovals.includes(index))
    {
      existing.push({ ...item, originalIndex: index });
    }
  });

  // Apply pending additions: add to existing, remove from available
  editProfileState.pendingAdditions.forEach(function (add)
  {
    existing.push({
      modelId: add.modelId,
      apiKey: add.apiKey || '',
      isNew: true,
      editedApiKey: add.editedApiKey,
      editedNickname: add.editedNickname,
      default: false
    });
  });

  // Determine default index
  let defaultIdx = -1;
  if (editProfileState.pendingDefaultIndex !== -1)
  {
    defaultIdx = editProfileState.pendingDefaultIndex;
  }
  else
  {
    defaultIdx = existing.findIndex(m => m.default);
    if (defaultIdx === -1 && existing.length > 0) defaultIdx = 0;
  }

  // Render existing
  let html = '<h3>Your API Keys</h3>';
  if (existing.length > 0)
  {
    html += '<ul style="list-style:none; padding:0; margin:0;">';
    // Label row: same cells as the rows below, so the labels line up with them.
    html += '<li style="display:flex; gap:0.15rem; align-items:center; padding:0.15rem 0 ">'
        + '<button style="visibility:hidden">−</button>&nbsp;'
        + ' <span style="width:18ch; flex-shrink:0; padding:0 4px;"><b>Nickname</b></span>&nbsp;'
        + '<span style="min-width:15ch;"><b>Model ID</b></span>'
        + '<span style="margin-left:auto;"><span style="display:inline-block; min-width:25ch; padding:0 4px; text-align:center;"><b>API Key</b></span></span>'
        + '</li>';
    existing.forEach(function (row, index)
    {
        const nickname = row.isNew ? row.modelId : row.nickname;
        const isDefault = (index === defaultIdx);
        const fieldId = 'key_' + index;
        html += '<li style="display:flex; gap:0.15rem; align-items:center; padding:0.15rem 0 ">'
            + '<button onclick="removeModelKey(' + index + ')">−</button>&nbsp;'
//            + '<input style="width:1.2rem; flex-shrink:0; flex-grow: 0" type="radio" name="default_key" value="' + index
//            + '" ' + (isDefault ? 'checked' : '') + ' onchange="setDefault(' + index + ')">'
            + ' <input type="text" id="nick_' + index + '" style="width:18ch; flex-shrink:0; margin:0;"'
            + ' data-original="' + nickname + '" value="' + (row.editedNickname ?? nickname) + '">&nbsp;'
            + '<span style="min-width:15ch; font-size:0.80em; ">(' + row.modelId + ')</span>'
            + '<span style="margin-left:auto;"><input type="text" id="' + fieldId + '" data-original="' + (row.apiKey || '')
            + '" value="' + (row.editedApiKey ?? (row.apiKey || '')) + '" style="min-width:30ch;"></span>'
            + (row.isNew ? ' <span style="color:#888; font-size:0.85em;">(new)</span>' : '')
            + '</li>';
    });
    html += '</ul>';
  }
  else
  {
    html += '<p>No API keys configured.</p>';
  }
  document.getElementById('api-key-list').innerHTML = html;

  const keyInputs = document.querySelectorAll('#api-key-list input[data-original]');
  keyInputs.forEach(function (input)
  {
    input.addEventListener('blur', function ()
    {
      if (input.value.trim() === '')
      {
        input.value = input.dataset.original;
        editProfileState.hasKeyModifications = keyFieldsAreDirty();
        updateSaveButton();
      }
      renderAvailableModels();
    });
    input.addEventListener('input', function ()
    {
      editProfileState.hasKeyModifications = keyFieldsAreDirty();
      updateSaveButton();
    });
  });

  // If we added a new key, focus and select the input
  if (editProfileState.justAdded)
  {
    editProfileState.justAdded = false;
    const lastIdx = existing.length - 1;
    const field = document.getElementById('key_' + lastIdx);
    if (field)
    {
      setTimeout(function ()
      {
        field.focus();
        field.select();
      }, 50);
    }
  }

  // document.getElementById('available-models').innerHTML = availHtml;
  renderAvailableModels();
  editProfileState.hasKeyModifications = keyFieldsAreDirty();
  updateSaveButton();
}

function removeModelKey(index)
{
  captureTypedValues();
  // Build the current list (excluding pending removals)
  let existing = [];
  let originalIndices = [];

  editProfileState.currentExistingKeys.forEach(function (item, idx)
  {
    if (!editProfileState.pendingRemovals.includes(idx))
    {
      existing.push({ ...item, originalIndex: idx });
      originalIndices.push(idx);
    }
  });

  // Add pending additions to the list
  editProfileState.pendingAdditions.forEach(function (add)
  {
    existing.push({ modelId: add.modelId, apiKey: add.apiKey || '', isNew: true });
  });

  if (index < existing.length)
  {
    const item = existing[index];
    if (item.isNew)
    {
      // It's a pending addition — remove from pendingAdditions
      // Remove this one row by position
      const additionIndex = index - (existing.length - editProfileState.pendingAdditions.length);
      const discarded = editProfileState.pendingAdditions.splice(additionIndex, 1)[0];

      // Return it to available models
      const model = editProfileState.currentAvailableModels.find(m => m.modelName === item.modelId);
      if (!model)
      {
        editProfileState.currentAvailableModels.push({ modelName: item.modelId });
      }
      else
      {
        // Keep what was typed, so adding this model again restores it
        model.editedApiKey   = discarded.editedApiKey;
        model.editedNickname = discarded.editedNickname;
      }
    }
    else
    {
      // It's an existing key — mark for removal
      const originalIndex = item.originalIndex;
      if (!editProfileState.pendingRemovals.includes(originalIndex))
      {
        editProfileState.pendingRemovals.push(originalIndex);
        // Add back to available models (for UI display)
        const modelId = item.modelId;
        const model = editProfileState.currentAvailableModels.find(m => m.modelName === modelId);
        if (!model)
        {
          editProfileState.currentAvailableModels.push({ modelName: modelId });
        }
      }
    }

    // If this was the default, clear pending default
    if (editProfileState.pendingDefaultIndex === index)
    {
      editProfileState.pendingDefaultIndex = -1;
    }
    renderApiKeys();
  }
}

function addModelKey(modelName)
{
  // Find if this model is in the available list
  const model = editProfileState.currentAvailableModels.find(m => m.modelName === modelName);
  if (model)
  {
    captureTypedValues();
    // Add to pending additions
    // A saved row pending removal is restored rather than added again
    const removedIndex = editProfileState.pendingRemovals.findIndex(
        idx => editProfileState.currentExistingKeys[idx].modelId === modelName );
    if (-1 !== removedIndex)
      editProfileState.pendingRemovals.splice( removedIndex, 1 );
    else
    {
       editProfileState.pendingAdditions.push({ modelId: modelName, apiKey: '',
           editedApiKey: model.editedApiKey, editedNickname: model.editedNickname });
       delete model.editedApiKey;
       delete model.editedNickname;
       editProfileState.justAdded = true;
    }
    renderApiKeys();
  }
}

// Copies what is on screen into the state, so a re-render keeps it.
// The saved apiKey/nickname are left alone: they are data-original.
function captureTypedValues()
{
  let rowIndex = 0;
  editProfileState.currentExistingKeys.forEach(function (item, index)
  {
    if (!editProfileState.pendingRemovals.includes(index))
    {
      item.editedApiKey   = document.getElementById('key_' + rowIndex).value;
      item.editedNickname = document.getElementById('nick_' + rowIndex).value;
      rowIndex++;
    }
  });
  editProfileState.pendingAdditions.forEach(function (add)
  {
    add.editedApiKey   = document.getElementById('key_' + rowIndex).value;
    add.editedNickname = document.getElementById('nick_' + rowIndex).value;
    rowIndex++;
  });
}

function addModelToAvailable()
{
  const form = document.getElementById('add-model-form');
  const modelId = form.querySelector('[name="model_id"]').value.trim();
  const clientClass = form.querySelector('[name="client_class"]').value.trim();
  const endpoint = form.querySelector('[name="endpoint"]').value.trim();
  const filesEndpoint = form.querySelector('[name="files_endpoint"]').value.trim();

  if (!modelId)
  {
    alert('Model ID is required.');
    return false;
  }

  // Prevent duplicates
  if (editProfileState.currentAvailableModels.find(m => m.modelName === modelId)
    || editProfileState.currentExistingKeys.find(m => m.modelId === modelId))
  {
    alert('A model with that ID already exists.');
    return false;
  }

  // Stage the new model definition for save
  editProfileState.pendingNewModels.push({ modelId, clientClass, endpoint, filesEndpoint });

  // Add to available list so the user can move it to existing via [+]
  editProfileState.currentAvailableModels.push({ modelName: modelId });

  form.reset();
  form.closest('details').open = false;
  renderAvailableModels();
  return false;
}

function setDefault(index)
{
  editProfileState.pendingDefaultIndex = index;
  updateSaveButton();
}

function clearModelForm(button)
{
  const form = button.closest('form');
  form.querySelectorAll('input').forEach(function (input)
  {
    input.value = '';
  });
  updateAddModelButton();
}

function updateSaveButton()
{
  const hasChanges = editProfileState.pendingAdditions.length > 0
    || editProfileState.pendingRemovals.length > 0
//    || editProfileState.pendingNewModels.length > 0
//    || editProfileState.pendingDefaultIndex !== -1
    || editProfileState.hasKeyModifications;
  document.getElementById('save-btn').disabled = !hasChanges || anyKeyFieldBlank() || nicknamesCollide();
}

function nicknamesCollide()
{
  const nicknames = Array.from(document.querySelectorAll('#api-key-list input[id^="nick_"]'))
      .map(input => input.value.trim());
  return new Set(nicknames).size !== nicknames.length;
}


function keyFieldsAreDirty()
{
  return Array.from(document.querySelectorAll('#api-key-list input[data-original]'))
      .some(input => input.value !== input.dataset.original);
}

function anyKeyFieldBlank()
{
  return Array.from(document.querySelectorAll('#api-key-list input[data-original]'))
      .some(input => input.value.trim() === '');
}

function updateAddModelButton()
{
  const form = document.getElementById('add-model-form');
  const modelId = form.querySelector('[name="model_id"]').value.trim();
  const clientClass = form.querySelector('[name="client_class"]').value.trim();
  const endpoint = form.querySelector('[name="endpoint"]').value.trim();
  document.getElementById('add-model-btn').disabled = !modelId || !clientClass || !endpoint;
}

function saveApiKeys()
{
//  const defaultRadio = document.querySelector('input[name="default_key"]:checked');
//  const defaultIndex = defaultRadio ? parseInt(defaultRadio.value) : -1;

  // Warn if the "Add new model" form has unsaved data
  const addForm = document.getElementById('add-model-form');
  const formHasData = Array.from(addForm.querySelectorAll('input'))
    .some(input => input.value.trim() !== '');
  if (formHasData && !confirm('New model data has not been added. Continue?'))
    return;

  // Refuse to save if any model in the existing list is missing an API key
  const missingKey = Array.from(
    document.querySelectorAll('#api-key-list input[type="password"], #api-key-list input[type="text"]'))
    .some(input => input.value.trim() === '');
  if (missingKey)
  {
    alert('All models must have an API key.');
    return;
  }

  // Rebuild the displayed existing list to match DOM indices, then capture
  // the current API key value from each input field.
  let existing = [];
  editProfileState.currentExistingKeys.forEach(function (item, index)
  {
    if (!editProfileState.pendingRemovals.includes(index))
    {
      existing.push({ ...item, originalIndex: index });
    }
  });
  editProfileState.pendingAdditions.forEach(function (add)
  {
    existing.push({ modelId: add.modelId, apiKey: add.apiKey || '', isNew: true });
  });
  existing.forEach(function (item, index)
  {
    const keyField = document.getElementById('key_' + index);
    const nickField = document.getElementById('nick_' + index);

     item.apiKey      = keyField.value === keyField.dataset.original ? null : keyField.value;
     item.newNickname = nickField.value.trim();
  });

//  const defaultItem = existing[defaultIndex];
  const payload =
  {
    participantId: editProfileState.participantId,
    salonId: editProfileState.salonId,
//    defaultNickname: defaultItem ? defaultItem.newNickname : null,
//    newModels: editProfileState.pendingNewModels,
    newModels: editProfileState.pendingNewModels
      .filter(m => existing.some(item => item.isNew && item.modelId === m.modelId)),
    additions: existing
      .filter(item => item.isNew)
      .map(item => ({ modelName: item.modelId, nickname:item.newNickname, apiKey: item.apiKey })),
    modifications: existing
      .filter(item => !item.isNew && (null !== item.apiKey || item.newNickname !== item.nickname))
      .map(item => ({ nickname: item.nickname, newNickname: item.newNickname, apiKey: item.apiKey })),
    removals: editProfileState.pendingRemovals.map(idx => editProfileState.currentExistingKeys[idx].nickname),
  };
  fetch('/participant/model/add',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    })
    .then(r => r.json())
    .then(function (result)
    {
      if (result.success)
      {
        editProfileState.pendingAdditions = [];
        editProfileState.pendingRemovals = [];
        editProfileState.pendingNewModels = [];
        editProfileState.pendingDefaultIndex = -1;
        editProfileState.hasKeyModifications = false;
        loadApiKeys(editProfileState.participantId, editProfileState.salonId);
  //      document.getElementById('api-key-dialog').close();
      }
      else
      {
        alert('Errors: ' + (result.message || 'unknown error'));
        if (result.refresh)
          loadApiKeys(editProfileState.participantId, editProfileState.salonId);

      }
    })
    .catch(function (err)
    {
      alert('Unexpected error during save: ' + err);
    });
}

function cancelApiKeys()
{
  editProfileState.pendingAdditions = [];
  editProfileState.pendingRemovals = [];
  editProfileState.pendingNewModels = [];
  editProfileState.pendingDefaultIndex = -1;
  editProfileState.hasKeyModifications = false;
  document.getElementById('api-key-dialog').close();
}

// ---- New Salon dialog ----
//
// Salon Instructions <select> uses /instructions (no salonId — there is no
// Salon yet) to list the template files available at the top of the salons
// folder. "None" is a real, selectable option, but it sits at the *end* of
// the list, after every template name — the placeholder ahead of it is what
// occupies the default/first slot, so an admin has to make a deliberate
// choice to end up at "None" rather than landing there by inertia.

let salonInstructionsChosen = false;
let instructionsPickerFragmentLoaded = false;

/**
 * Opens the New Salon dialog: resets any leftover drag position from a
 * prior open, resets the form to its untouched state (Create disabled,
 * instructions <select> back on its placeholder), then loads the current
 * instruction file names before showing the dialog.
 */
function openNewSalonDialog()
{
  const dlg = document.getElementById('new-salon-dialog');
  dlg.style.left = dlg.style.top = dlg.style.margin = '';
  document.getElementById('new-salon-form').reset();
  updateFileStoreFields();

    salonInstructionsChosen = false;
    document.getElementById('salon-instructions-value').value = '';
    document.getElementById('salon-instructions-btn-label').textContent = '(None selected)';

  updateCreateButtonState();
  dlg.showModal();
}

/**
 * @returns {string} the value of the checked File Store radio button:
 *   'filesystem', 'subversion'
 */
function selectedFileStoreType()
{
  const checked = document.querySelector('input[name="file_store_type"]:checked');
  return checked ? checked.value : 'filesystem';
}

/**
 * Shows the panel for the chosen file store type, and enables exactly the
 * inputs that apply to it. Call after any change of radio button or URI,
 * and after the form is reset.
 */
function updateFileStoreFields()
{
  const fileStoreType = selectedFileStoreType();
  const subversionSelected = 'subversion' === fileStoreType;

  const passwordApplies = subversionSelected; // just noise?

  document.getElementById('file-store-password-panel').hidden = !passwordApplies;

  const passwordInput = document.getElementById('salon-vcs-password');

  // Disabled text left in place looks as if it still applies, so clear it.
  {
    passwordInput.value = '';
    passwordInput.disabled = !passwordApplies
  }
  updateCreateButtonState();
}

function openInstructionsPickerDialog()
{
  const list = document.getElementById('instructions-picker-list');
  const picker = document.getElementById('instructions-picker-dialog');
  picker.style.left = picker.style.top = picker.style.margin = '';
  if ( instructionsPickerFragmentLoaded )
  {
    reapplyInstructionsPickerSelection();
    picker.showModal();
    return;
  }
  fetch('/salon/templates')
      .then(r => { if ( !r.ok ) throw new Error( 'status ' + r.status ); return r.text(); })
      .then(function (html)
      {
        list.innerHTML = html;
        instructionsPickerFragmentLoaded = true;
        reapplyInstructionsPickerSelection();
        picker.showModal();
      })
      .catch(function (err)
      {
        console.warn('Failed to load Salon Instructions list:', err);
        list.textContent = 'Failed to load the instructions list.';
        picker.showModal();
      });
}

function reapplyInstructionsPickerSelection()
{
  if ( !salonInstructionsChosen ) return;
  const value = document.getElementById('salon-instructions-value').value;
  const radio = document.querySelector(
      'input[name="salon-instructions-choice"][value="' + CSS.escape(value) + '"]');
  if ( radio ) radio.checked = true;
}

function closeInstructionsPickerDialog()
{
  const checked = document.querySelector('input[name="salon-instructions-choice"]:checked');
  if ( checked )
  {
    salonInstructionsChosen = true;
    document.getElementById('salon-instructions-value').value = checked.value;
    document.getElementById('salon-instructions-btn-label').textContent =
        '' === checked.value ? 'None' : checked.value;
  }
  document.getElementById('instructions-picker-dialog').close();
  updateCreateButtonState();
}

// loadSalonInstructionOptions();
// ---- New Salon dialog: File Store section ----
//
// Exactly one file store type is chosen by the radio buttons, and each
// choice shows only its own inputs. Every input that does not apply is
// *disabled*, not merely hidden: submitForm() posts a FormData built from
// the form, and a disabled input is left out of it, so text typed under an
// earlier choice never reaches the server.
//
//   File System: no inputs.
//   Subversion: password .



/**
 * Populates the Salon Instructions <select> from /instructions (global —
 * no salonId query param, since a new Salon has no instructions/ folder
 * yet). Inserted before the trailing "None" option, which stays last.
 */
function loadSalonInstructionOptions()
{
  fetch('/salon/instructions')
      .then(r => r.json())
      .then(function (fileNames)
      {
        const select = document.getElementById('salon-instructions-select');
        // Drop any previously loaded file-name options, keeping only the
        // leading placeholder (disabled) and the trailing "None" (the last
        // option) — reloading is safe to call more than once (e.g. dialog
        // reopened later in the page's life) without accumulating
        // duplicates.
        Array.from(select.options).forEach(function (option)
        {
          if (!option.disabled && option !== select.lastElementChild)
            select.removeChild(option);
        });
        fileNames.forEach(function (fileName)
        {
          const option = document.createElement('option');
          option.value = fileName;
          option.textContent = fileName;
          select.insertBefore(option, select.lastElementChild);
        });
      })
      .catch(err => console.warn('Failed to load instruction file names:', err));
}

/**
 * Create stays disabled until the admin has supplied a name, a short
 * description, and made a deliberate choice (including "None") in the
 * Salon Instructions select — selectedIndex, not value, is what detects
 * "still on the placeholder," since the placeholder and "None" both use
 * value="".
 */
function updateCreateButtonState()
{
  const name = document.getElementById('salon-name').value.trim();
  const desc = document.getElementById('salon-short-desc').value.trim();

  document.getElementById('new-salon-create-btn').disabled =
      !name || !desc || !salonInstructionsChosen;
}

if ( document.getElementById( 'new-salon-dialog' ) )
{
    document.getElementById( 'salon-name' ).addEventListener( 'input', updateCreateButtonState );
    document.getElementById( 'salon-short-desc' ).addEventListener( 'input', updateCreateButtonState );
    document.getElementById( 'salon-vcs-password' ).addEventListener( 'input', updateCreateButtonState );
//    document.getElementById( 'salon-instructions-select' ).addEventListener( 'change', updateCreateButtonState );
    wireDialogDragAndResize( 'new-salon-dialog', 'new-salon-titlebar' );

    document.querySelectorAll( 'input[name="file_store_type"]' ).forEach( function( radio )
    {
        radio.addEventListener( 'change', updateFileStoreFields );
    } );

    updateFileStoreFields();
}

if ( document.getElementById( 'instructions-picker-dialog' ) )
{
    wireDialogDragAndResize( 'instructions-picker-dialog', 'instructions-picker-titlebar' );
}

// ---- Salon Preferences dialog ----
//
// The rows are rendered by the server (handleGetSalons), one checkbox per
// Salon membership. data-original holds the saved state as "true"/"false";
// the dialog is dirty when any checkbox differs from it. Every way of
// closing the dialog (Cancel, Escape, or a successful save) fires the
// dialog's close event, which resets unsaved changes, so a successful save
// must update data-original *before* closing.

function changedPreferenceBoxes()
{
  return Array.from( document.querySelectorAll( '#salon-prefs-list input[data-salon-id]' ) )
      .filter( box => String( box.checked ) !== box.dataset.original );
}

function updatePreferencesSaveButton()
{
  document.getElementById( 'salon-prefs-save-btn' ).disabled = 0 === changedPreferenceBoxes().length;
}

function resetSalonPreferences()
{
  document.querySelectorAll( '#salon-prefs-list input[data-salon-id]' ).forEach( function( box )
  {
    box.checked = 'true' === box.dataset.original;
  } );
  updatePreferencesSaveButton();
}

function savePreferences()
{
  const changed = changedPreferenceBoxes();
  const payload =
  {
    alerts: changed.map( box => ( { salonId: box.dataset.salonId, enabled: box.checked } ) )
  };
  fetch( '/salons/preferences',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify( payload )
    } )
    .then( r => r.json() )
    .then( function( result )
    {
      if ( result.success )
      {
        changed.forEach( box => { box.dataset.original = String( box.checked ); } );
        document.getElementById( 'salon-prefs-dialog' ).close();
      }
      else
      {
        alert( 'Errors: ' + ( result.message || 'unknown error' ) );
      }
    } )
    .catch( function( err )
    {
      alert( 'Unexpected error during save: ' + err );
    } );
}

if ( document.getElementById( 'salon-prefs-dialog' ) )
{
    document.getElementById( 'salon-prefs-list' ).addEventListener( 'change', updatePreferencesSaveButton );
    document.getElementById( 'salon-prefs-dialog' ).addEventListener( 'close', resetSalonPreferences );
}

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
