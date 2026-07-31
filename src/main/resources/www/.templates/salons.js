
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

function renderApiKeys()
{
  // Build the existing list: start with currentExistingKeys, apply pending changes
  let existing = [];
  let available = [...editProfileState.currentAvailableModels];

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
      default: false
    });
    available = available.filter(m => m.modelName !== add.modelId);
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
    existing.forEach(function (row, index)
    {
      const isDefault = (index === defaultIdx);
      const fieldId = 'key_' + index;
      html += '<li style="display:flex; gap:0.15rem; align-items:center; padding:0.15rem 0 ">'
        + '<button onclick="removeModelKey(' + index + ')">−</button>'
        + '<input style="width:1.2rem; flex-shrink:0; flex-grow: 0" type="radio" name="default_key" value="' + index
        + '" ' + (isDefault ? 'checked' : '') + ' onchange="setDefault(' + index + ')">'
        + '<span style="min-width:15ch; font-weight:bold;">' + row.modelId + '</span>'
        + '<span><input type="text" id="' + fieldId + '" data-original="' + (row.apiKey || '')
        + '" value="' + (row.apiKey || '') + '" style="width:50ch;"></span>'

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

  // Render available
  let availHtml = '<h3>Add a Model</h3>';
  const filteredAvailable = available.filter(m =>
    !existing.some(e => e.modelId === m.modelName)
  );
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
  updateSaveButton();
}

function removeModelKey(index)
{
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
      editProfileState.pendingAdditions = editProfileState.pendingAdditions.filter(a => a.modelId !== item.modelId);

      // Return it to available models
      const model = editProfileState.currentAvailableModels.find(m => m.modelName === item.modelId);
      if (!model)
      {
        editProfileState.currentAvailableModels.push({ modelName: item.modelId });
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
    // Remove from available
    editProfileState.currentAvailableModels = editProfileState.currentAvailableModels.filter(m => m.modelName !== modelName);
    // Add to pending additions
    editProfileState.pendingAdditions.push({ modelId: modelName, apiKey: '' });
    editProfileState.justAdded = true;
    renderApiKeys();
  }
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
  renderApiKeys();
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
    || editProfileState.pendingNewModels.length > 0
    || editProfileState.pendingDefaultIndex !== -1
    || editProfileState.hasKeyModifications;
  document.getElementById('save-btn').disabled = !hasChanges || anyKeyFieldBlank();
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
  const defaultRadio = document.querySelector('input[name="default_key"]:checked');
  const defaultIndex = defaultRadio ? parseInt(defaultRadio.value) : -1;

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
    const field = document.getElementById('key_' + index);
    if (field)
      item.apiKey = field.value;
  });

  const defaultItem = existing[defaultIndex];
  const payload =
  {
    participantId: editProfileState.participantId,
    salonId: editProfileState.salonId,
    defaultModelId: defaultItem ? defaultItem.modelId : null,
    newModels: editProfileState.pendingNewModels,
    additions: existing
      .filter(item => item.isNew)
      .map(item => ({ modelId: item.modelId, apiKey: item.apiKey })),
    modifications: existing
      .filter(item => !item.isNew && item.apiKey !== (editProfileState.currentExistingKeys[item.originalIndex]?.apiKey || ''))
      .map(item => ({ modelId: item.modelId, apiKey: item.apiKey })),
    removals: editProfileState.pendingRemovals.map(idx => editProfileState.currentExistingKeys[idx].modelId),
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
        document.getElementById('api-key-dialog').close();
      }
      else
      {
        alert('Failed to save: ' + (result.message || 'unknown error'));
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
