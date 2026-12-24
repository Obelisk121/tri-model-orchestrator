/* ==========================================================================
   Tri-Model AI Studio — Client Application (Vanilla ES2022)
   ========================================================================== */
(() => {
  'use strict';

  const urlParams = new URLSearchParams(window.location.search);
  const hashParams = new URLSearchParams(window.location.hash.startsWith('#') ? window.location.hash.slice(1) : '');
  const csrfMeta = document.querySelector('meta[name="trimodel-csrf"]');
  const CSRF_TOKEN = (urlParams.get('token') || hashParams.get('token') || (csrfMeta ? csrfMeta.getAttribute('content') : '') || '').trim();
  if (urlParams.has('token') && window.history && typeof window.history.replaceState === 'function') {
    urlParams.delete('token');
    const cleanQuery = urlParams.toString();
    window.history.replaceState(null, '', window.location.pathname + (cleanQuery ? `?${cleanQuery}` : '') + window.location.hash);
  }

  const state = {
    bootstrap: null,
    activeTab: 'final',
    activeModalProvider: 'GEMINI',
    draftModalConnMode: 'LOCAL_CLI',
    clearStoredApiKeyOnSave: false,
    attachedFiles: [],
    inlineSnippets: [],
    workspaceCatalogFiles: [],
    selectedPickerFiles: new Set(),
    browseParentPath: '',
    liveStages: new Map(),
    stageOrder: [],
    finalMarkdown: '',
    providerMarkdown: { CLAUDE: '', CHATGPT: '', GEMINI: '' },
    proposedChanges: [],
    selectedChangeIdx: 0,
    changeViewMode: 'diff', // 'diff' | 'code'
    isRunning: false,
    activeRunId: '',
    eventSource: null,
    runStartMs: 0,
    elapsedTimerId: null,
    activeBannerBase: '',
  };

  const TEMPLATES = {
    pipeline: {
      mode: 'PIPELINE',
      prompt: 'Design and implement a production-ready module with complete error handling, boundary checks, and unit tests for:\n\n',
    },
    audit: {
      mode: 'DEEP_ANALYSIS',
      prompt: 'Perform a deep 3-lens code audit (Logic/Types, Security/Concurrency, Architecture/Performance) of this workspace. Cite exact file paths, symbols, concrete failure scenarios, and proposed fixes.',
    },
    bugfix: {
      mode: 'ITERATIVE_LOOP',
      prompt: 'Diagnose the root cause, implement a surgical fix, and add regression tests for the following bug:\n\n',
    },
    council: {
      mode: 'PARALLEL_COUNCIL',
      prompt: 'Propose, cross-critique, and synthesize the strongest engineering design and implementation for:\n\n',
    },
    compare: {
      mode: 'SIDE_BY_SIDE',
      prompt: 'Compare approaches, trade-offs, and concrete implementations across Claude, ChatGPT, and Gemini for:\n\n',
    },
  };

  const $ = (id) => document.getElementById(id);

  async function apiFetch(path, options = {}) {
    const sep = path.includes('?') ? '&' : '?';
    const authedPath = `${path}${sep}token=${encodeURIComponent(CSRF_TOKEN)}`;
    const headers = Object.assign(
      { 'X-TriModel-Token': CSRF_TOKEN },
      options.body ? { 'Content-Type': 'application/json' } : {},
      options.headers || {}
    );
    const resp = await fetch(authedPath, Object.assign({}, options, { headers }));
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw new Error(data.error || `HTTP ${resp.status}`);
    }
    return data;
  }

  function showToast(message, kind = 'info') {
    const wrap = $('toast-container');
    if (!wrap) return;
    const el = document.createElement('div');
    el.className = `toast ${kind}`;
    el.textContent = message;
    wrap.appendChild(el);
    setTimeout(() => {
      el.remove();
    }, 4200);
  }

  /* ------------------------------------------------------------------------
     Safe Markdown Renderer
     ------------------------------------------------------------------------ */
  function escapeHtml(raw) {
    return String(raw ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function formatInlineMarkdown(escapedLine) {
    const codeSlots = [];
    let s = escapedLine.replace(/`([^`]+)`/g, (_, code) => {
      const idx = codeSlots.length;
      codeSlots.push(`<code>${code}</code>`);
      return `\u0000CODE${idx}\u0000`;
    });

    s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    s = s.replace(/(?<!\*)\*([^*]+)\*(?!\*)/g, '<em>$1</em>');

    s = s
      .replace(/\[(CRITICAL|BLOCKER|HIGH|DISPUTED)\]/g, '<span class="md-tag crit">[$1]</span>')
      .replace(/\[(MAJOR|MEDIUM|WARNING|MISSING|UNPROVEN)\]/g, '<span class="md-tag warn">[$1]</span>')
      .replace(/\[(VERIFIED|APPROVED|PASS|LOW|MINOR)\]/g, '<span class="md-tag ok">[$1]</span>')
      .replace(/\bVERDICT:\s*APPROVE\b/gi, '<span class="md-tag ok">VERDICT: APPROVE</span>')
      .replace(/\bVERDICT:\s*REVISE\b/gi, '<span class="md-tag warn">VERDICT: REVISE</span>');

    return s.replace(/\u0000CODE(\d+)\u0000/g, (_, i) => codeSlots[Number(i)] || '');
  }

  let codeSnippetCounter = 0;
  const codeBlockRegistry = new Map();

  function renderMarkdown(md) {
    const text = String(md ?? '').replace(/\r\n/g, '\n');
    if (!text.trim()) {
      return '<p style="color:var(--text-muted);">No output yet.</p>';
    }
    const lines = text.split('\n');
    const out = [];
    let inCode = false;
    let codeLang = '';
    let codeLines = [];
    let inUl = false;
    let inOl = false;
    let tableRows = [];

    const closeLists = () => {
      if (inUl) { out.push('</ul>'); inUl = false; }
      if (inOl) { out.push('</ol>'); inOl = false; }
    };

    const flushTable = () => {
      if (!tableRows.length) return;
      out.push('<table>');
      let headerDone = false;
      for (let r = 0; r < tableRows.length; r++) {
        const row = tableRows[r].trim();
        const inner = row.replace(/^\|/, '').replace(/\|$/, '');
        if (/^[\s|:-]+$/.test(inner) && inner.includes('-')) {
          continue;
        }
        const cells = inner.split('|').map((c) => c.trim());
        const tag = !headerDone ? 'th' : 'td';
        if (!headerDone) out.push('<thead>');
        else if (r === 2 || (r === 1 && headerDone)) {
          if (!out[out.length - 1].includes('<tbody>') && tag === 'td' && out.filter((x) => x === '<tbody>').length === 0) {
            // ensure tbody opened once per table
          }
        }
        out.push('<tr>' + cells.map((c) => `<${tag}>${formatInlineMarkdown(escapeHtml(c))}</${tag}>`).join('') + '</tr>');
        if (!headerDone) {
          out.push('</thead><tbody>');
          headerDone = true;
        }
      }
      if (headerDone) out.push('</tbody>');
      out.push('</table>');
      tableRows = [];
    };

    for (let i = 0; i < lines.length; i++) {
      const raw = lines[i];
      const trimmed = raw.trim();

      if (trimmed.startsWith('```')) {
        closeLists();
        flushTable();
        if (!inCode) {
          inCode = true;
          codeLang = trimmed.slice(3).trim();
          codeLines = [];
        } else {
          const rawCode = codeLines.join('\n');
          const id = `cb_${++codeSnippetCounter}`;
          codeBlockRegistry.set(id, rawCode);
          out.push(
            `<div class="code-block-wrap">` +
            `<div class="code-block-header"><span>${escapeHtml(codeLang || 'code')}</span>` +
            `<button type="button" class="btn btn-sm btn-ghost" data-copy-code="${id}">Copy</button></div>` +
            `<pre><code>${escapeHtml(rawCode)}</code></pre></div>`
          );
          inCode = false;
          codeLang = '';
          codeLines = [];
        }
        continue;
      }

      if (inCode) {
        codeLines.push(raw);
        continue;
      }

      if (trimmed.startsWith('|') && trimmed.endsWith('|') && trimmed.length > 2) {
        closeLists();
        tableRows.push(trimmed);
        continue;
      } else if (tableRows.length) {
        flushTable();
      }

      if (!trimmed) {
        closeLists();
        continue;
      }

      if (/^[-*_]{3,}$/.test(trimmed)) {
        closeLists();
        out.push('<hr style="border:0;border-top:1px solid var(--border-subtle);margin:14px 0;">');
        continue;
      }

      const hMatch = trimmed.match(/^(#{1,4})\s+(.*)$/);
      if (hMatch) {
        closeLists();
        const lvl = hMatch[1].length;
        out.push(`<h${lvl}>${formatInlineMarkdown(escapeHtml(hMatch[2]))}</h${lvl}>`);
        continue;
      }

      if (trimmed.startsWith('>')) {
        closeLists();
        const q = trimmed.replace(/^>\s?/, '');
        out.push(`<blockquote>${formatInlineMarkdown(escapeHtml(q))}</blockquote>`);
        continue;
      }

      const ulMatch = trimmed.match(/^[-*+]\s+(.*)$/);
      if (ulMatch) {
        if (inOl) { out.push('</ol>'); inOl = false; }
        if (!inUl) { out.push('<ul>'); inUl = true; }
        out.push(`<li>${formatInlineMarkdown(escapeHtml(ulMatch[1]))}</li>`);
        continue;
      }

      const olMatch = trimmed.match(/^\d+\.\s+(.*)$/);
      if (olMatch) {
        if (inUl) { out.push('</ul>'); inUl = false; }
        if (!inOl) { out.push('<ol>'); inOl = true; }
        out.push(`<li>${formatInlineMarkdown(escapeHtml(olMatch[1]))}</li>`);
        continue;
      }

      closeLists();
      out.push(`<p>${formatInlineMarkdown(escapeHtml(trimmed))}</p>`);
    }

    if (inCode) {
      const rawCode = codeLines.join('\n');
      const id = `cb_${++codeSnippetCounter}`;
      codeBlockRegistry.set(id, rawCode);
      out.push(
        `<div class="code-block-wrap"><div class="code-block-header"><span>${escapeHtml(codeLang || 'code')}</span>` +
        `<button type="button" class="btn btn-sm btn-ghost" data-copy-code="${id}">Copy</button></div>` +
        `<pre><code>${escapeHtml(rawCode)}</code></pre></div>`
      );
    }
    closeLists();
    flushTable();
    return out.join('\n');
  }

  /* ------------------------------------------------------------------------
     Bootstrap & Header UI Hydration
     ------------------------------------------------------------------------ */
  async function loadBootstrap() {
    const data = await apiFetch('/api/bootstrap');
    applyBootstrap(data);
  }

  function applyBootstrap(data) {
    state.bootstrap = data;

    // Workspace pill
    const wsLabel = $('workspace-pill-label');
    wsLabel.textContent = data.workspaceRoot ? data.workspaceName : 'Select Workspace...';
    $('btn-open-workspace').title = data.workspaceRoot || 'Click to select a local repository folder';
    $('check-authorize-workspace').checked = Boolean(data.authorizeWorkspaceByDefault);

    // Undo button & session turns
    $('undo-count-label').textContent = String(data.undoDepth || 0);
    $('btn-undo-last').disabled = !data.undoDepth;
    $('session-turns-label').textContent = `Session: ${data.sessionTurns || 0} turn${data.sessionTurns === 1 ? '' : 's'}`;

    // Provider pills
    for (const pid of ['CLAUDE', 'CHATGPT', 'GEMINI']) {
      const p = data.providers[pid];
      if (!p) continue;
      const dot = $(`dot-${pid}`);
      const meta = $(`meta-${pid}`);
      dot.className = 'provider-dot ' + (!p.enabled ? 'disabled' : (p.ready ? 'ready' : 'warn'));
      if (!p.enabled) {
        meta.textContent = 'Disabled';
      } else if (p.ready) {
        const modeShort = p.connectionMode === 'LOCAL_CLI'
          ? `CLI:${p.cliExecutable}`
          : (p.connectionMode === 'OAUTH_BROWSER' ? 'OAuth' : 'API');
        meta.textContent = p.modelId ? p.modelId : modeShort;
      } else {
        meta.textContent = 'Sign in required';
      }
      $(`pill-${pid}`).title = `${p.fullName} — ${p.readinessLabel}${p.modelId ? ' [' + p.modelId + ']' : ''}`;
    }

    // Populate Workflow Modes
    const modeSel = $('select-mode');
    if (!modeSel.options.length) {
      for (const m of data.modes) {
        const opt = document.createElement('option');
        opt.value = m.id;
        opt.textContent = m.displayName;
        opt.title = m.description;
        modeSel.appendChild(opt);
      }
    }
    modeSel.value = data.settings.defaultMode;
    updateRoleVisibilityForMode(modeSel.value);

    // Populate Skill Presets
    const presetSel = $('select-skill-preset');
    if (!presetSel.options.length) {
      for (const sp of data.skillPresets) {
        const opt = document.createElement('option');
        opt.value = sp.id;
        opt.textContent = sp.displayName;
        opt.title = sp.description;
        presetSel.appendChild(opt);
      }
    }
    presetSel.value = data.settings.skillPreset;

    // Role combos
    $('select-role-architect').value = data.settings.architectRole;
    $('select-role-coder').value = data.settings.coderRole;
    $('select-role-reviewer').value = data.settings.reviewerRole;
    $('select-role-chair').value = data.settings.synthesizerRole;

    // Reconnect active SSE run if page reloaded mid-orchestration
    if (data.isRunning && data.activeRunId && !state.eventSource) {
      connectRunSse(data.activeRunId);
    }
  }

  function updateRoleVisibilityForMode(mode) {
    const showArch = mode === 'PIPELINE';
    const showCoder = mode === 'PIPELINE' || mode === 'ITERATIVE_LOOP';
    const showRev = mode === 'PIPELINE';
    const showChair = mode === 'PIPELINE' || mode === 'PARALLEL_COUNCIL' || mode === 'DEEP_ANALYSIS';

    $('role-wrap-architect').style.display = showArch ? 'inline-flex' : 'none';
    $('role-wrap-coder').style.display = showCoder ? 'inline-flex' : 'none';
    $('role-wrap-reviewer').style.display = showRev ? 'inline-flex' : 'none';
    $('role-wrap-chair').style.display = showChair ? 'inline-flex' : 'none';
  }

  async function persistQuickControls() {
    if (!state.bootstrap) return;
    try {
      const updated = await apiFetch('/api/settings', {
        method: 'POST',
        body: JSON.stringify({
          authorizeWorkspaceByDefault: $('check-authorize-workspace').checked,
          settings: {
            defaultMode: $('select-mode').value,
            skillPreset: $('select-skill-preset').value,
            architectRole: $('select-role-architect').value,
            coderRole: $('select-role-coder').value,
            reviewerRole: $('select-role-reviewer').value,
            synthesizerRole: $('select-role-chair').value,
          },
        }),
      });
      applyBootstrap(updated);
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  /* ------------------------------------------------------------------------
     Tabs & Attachments
     ------------------------------------------------------------------------ */
  function switchTab(tabId) {
    state.activeTab = tabId;
    document.querySelectorAll('.tab-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.tab === tabId);
    });
    document.querySelectorAll('.tab-panel').forEach((panel) => {
      panel.classList.toggle('active', panel.id === `panel-${tabId}`);
    });
  }

  function renderAttachmentChips() {
    const box = $('attachment-chips');
    box.innerHTML = '';

    state.attachedFiles.forEach((rel, idx) => {
      const chip = document.createElement('span');
      chip.className = 'attachment-chip';
      chip.innerHTML = `<span>📄 ${escapeHtml(rel)}</span>`;
      const rm = document.createElement('button');
      rm.type = 'button';
      rm.className = 'attachment-remove';
      rm.textContent = '×';
      rm.title = 'Remove attachment';
      rm.addEventListener('click', () => {
        state.attachedFiles.splice(idx, 1);
        renderAttachmentChips();
      });
      chip.appendChild(rm);
      box.appendChild(chip);
    });

    state.inlineSnippets.forEach((sn, idx) => {
      const chip = document.createElement('span');
      chip.className = 'attachment-chip';
      chip.innerHTML = `<span>📋 ${escapeHtml(sn.name)}</span>`;
      const rm = document.createElement('button');
      rm.type = 'button';
      rm.className = 'attachment-remove';
      rm.textContent = '×';
      rm.addEventListener('click', () => {
        state.inlineSnippets.splice(idx, 1);
        renderAttachmentChips();
      });
      chip.appendChild(rm);
      box.appendChild(chip);
    });
  }

  /* ------------------------------------------------------------------------
     Live Orchestration Execution & SSE Stream
     ------------------------------------------------------------------------ */
  function setRunningUi(running, bannerText) {
    state.isRunning = running;
    $('run-spinner').style.display = running ? 'inline-block' : 'none';
    $('btn-stop-run').style.display = running ? 'inline-flex' : 'none';
    $('btn-run-orchestration').disabled = running;
    if (bannerText) {
      state.activeBannerBase = bannerText;
      $('status-banner-text').textContent = bannerText;
    }
    if (running) {
      if (!state.runStartMs) state.runStartMs = Date.now();
      clearInterval(state.elapsedTimerId);
      state.elapsedTimerId = setInterval(() => {
        if (!state.isRunning) return;
        const secs = Math.max(1, Math.floor((Date.now() - state.runStartMs) / 1000));
        $('status-banner-text').textContent = `${state.activeBannerBase} (${secs}s elapsed)`;
      }, 1000);
    } else {
      clearInterval(state.elapsedTimerId);
      state.elapsedTimerId = null;
      state.runStartMs = 0;
    }
  }

  async function startOrchestration() {
    const prompt = $('prompt-input').value.trim();
    if (!prompt) {
      showToast('Enter a task description or prompt first.', 'error');
      $('prompt-input').focus();
      return;
    }

    // Reset live views
    state.liveStages.clear();
    state.stageOrder = [];
    state.finalMarkdown = '';
    state.providerMarkdown = { CLAUDE: '', CHATGPT: '', GEMINI: '' };
    state.proposedChanges = [];
    $('timeline-cards').innerHTML = '';
    $('badge-stage-count').textContent = '0';
    $('badge-changes-count').textContent = '0';
    $('telemetry-summary').textContent = '';
    ['CLAUDE', 'CHATGPT', 'GEMINI'].forEach((p) => {
      $(`provider-md-${p}`).innerHTML = '';
    });
    renderChangesInspector();

    try {
      state.runStartMs = Date.now();
      setRunningUi(true, 'Starting multi-model orchestration...');
      const res = await apiFetch('/api/orchestrate/start', {
        method: 'POST',
        body: JSON.stringify({
          prompt,
          mode: $('select-mode').value,
          skillPreset: $('select-skill-preset').value,
          architectRole: $('select-role-architect').value,
          coderRole: $('select-role-coder').value,
          reviewerRole: $('select-role-reviewer').value,
          synthesizerRole: $('select-role-chair').value,
          authorizeWorkspace: $('check-authorize-workspace').checked,
          attachedFiles: state.attachedFiles,
          inlineSnippets: state.inlineSnippets,
        }),
      });
      switchTab('timeline');
      connectRunSse(res.runId);
    } catch (err) {
      setRunningUi(false, `Cannot start run: ${err.message}`);
      showToast(err.message, 'error');
    }
  }

  function connectRunSse(runId) {
    if (state.eventSource) {
      state.eventSource.close();
      state.eventSource = null;
    }
    state.activeRunId = runId;
    setRunningUi(true, 'Orchestrating active models...');

    const url = `/api/orchestrate/events?runId=${encodeURIComponent(runId)}&token=${encodeURIComponent(CSRF_TOKEN)}`;
    const es = new EventSource(url);
    state.eventSource = es;

    const handleEnvelope = (ev) => {
      try {
        const env = JSON.parse(ev.data);
        const d = env.data || {};
        switch (env.type) {
          case 'run_started':
            state.activeBannerBase = `Running ${d.modeDisplayName || d.mode}`;
            $('status-banner-text').textContent = state.activeBannerBase;
            break;

          case 'stage_started':
            upsertStageCard({
              stageId: d.stageId,
              stageName: d.stageName,
              provider: d.provider,
              providerShortName: d.providerShortName,
              modelId: d.modelId,
              status: 'RUNNING',
              verdict: '',
              thinking: '',
              content: '',
              inputTokens: 0,
              outputTokens: 0,
              latencyMs: 0,
            });
            state.activeBannerBase = `${d.stageName} — ${d.providerShortName}${d.modelId ? ' (' + d.modelId + ')' : ''}`;
            $('status-banner-text').textContent = state.activeBannerBase;
            break;

          case 'stage_completed':
            upsertStageCard(d);
            rebuildLiveProviderTab(d.provider);
            break;

          case 'log':
            if (d.message) {
              state.activeBannerBase = d.message;
              $('status-banner-text').textContent = d.message;
            }
            break;

          case 'run_completed':
            es.close();
            state.eventSource = null;
            handleRunCompleted(d);
            break;

          case 'run_failed':
            es.close();
            state.eventSource = null;
            setRunningUi(false, `Orchestration failed: ${d.errorMessage || 'Unknown error'}`);
            showToast(d.errorMessage || 'Orchestration failed', 'error');
            break;
        }
      } catch (parseErr) {
        console.error('SSE parse error', parseErr);
      }
    };

    ['run_started', 'stage_started', 'stage_completed', 'log', 'log_error', 'run_completed', 'run_failed'].forEach((evt) => {
      es.addEventListener(evt, handleEnvelope);
    });

    es.onerror = () => {
      if (!state.isRunning) {
        es.close();
      }
    };
  }

  function upsertStageCard(stage) {
    if (!state.liveStages.has(stage.stageId)) {
      state.stageOrder.push(stage.stageId);
    }
    state.liveStages.set(stage.stageId, stage);
    $('badge-stage-count').textContent = String(state.stageOrder.length);

    let card = document.getElementById(`stage-card-${stage.stageId}`);
    if (!card) {
      card = document.createElement('article');
      card.id = `stage-card-${stage.stageId}`;
      card.className = 'stage-card';
      $('timeline-cards').appendChild(card);
    }

    const status = stage.status || 'RUNNING';
    const latencyStr = stage.latencyMs ? `${(stage.latencyMs / 1000).toFixed(1)}s` : '';
    const tokStr = (stage.inputTokens || stage.outputTokens)
      ? `${stage.inputTokens || 0} in / ${stage.outputTokens || 0} out tok`
      : '';

    const verdictHtml = stage.verdict
      ? `<span class="verdict-badge ${escapeHtml(stage.verdict)}">${escapeHtml(stage.verdict)}</span>`
      : '';

    const thinkingHtml = stage.thinking && stage.thinking.trim()
      ? `<details class="stage-thinking"><summary>Internal Reasoning / Thought Trace</summary><pre>${escapeHtml(stage.thinking)}</pre></details>`
      : '';

    let bodyHtml = '';
    if (status === 'RUNNING') {
      bodyHtml = `<p style="color:var(--text-muted);margin:0;">Waiting for ${escapeHtml(stage.providerShortName || stage.provider)} response...</p>`;
    } else if (stage.success === false || status === 'FAILED') {
      bodyHtml = `<p style="color:var(--status-err);margin:0;"><strong>Error:</strong> ${escapeHtml(stage.errorMessage || 'Stage failed')}</p>`;
    } else {
      bodyHtml = `<div class="markdown-body">${renderMarkdown(stage.content)}</div>`;
    }

    card.innerHTML = `
      <div class="stage-card-header">
        <div class="stage-title-group">
          <span class="provider-tag ${escapeHtml(stage.provider)}">${escapeHtml(stage.providerShortName || stage.provider)}</span>
          <span class="stage-name">${escapeHtml(stage.stageName)}</span>
          ${stage.modelId ? `<span class="stage-model">${escapeHtml(stage.modelId)}</span>` : ''}
        </div>
        <div class="stage-meta-group">
          ${verdictHtml}
          <span class="status-chip ${escapeHtml(status)}">${escapeHtml(status)}</span>
          ${latencyStr ? `<span>${escapeHtml(latencyStr)}</span>` : ''}
          ${tokStr ? `<span>${escapeHtml(tokStr)}</span>` : ''}
        </div>
      </div>
      ${thinkingHtml}
      <div class="stage-card-body">${bodyHtml}</div>
    `;
  }

  function rebuildLiveProviderTab(providerId) {
    if (!providerId || !$(`provider-md-${providerId}`)) return;
    const chunks = [];
    for (const sid of state.stageOrder) {
      const st = state.liveStages.get(sid);
      if (st && st.provider === providerId && st.status !== 'RUNNING') {
        const hdr = `### ${st.stageName}${st.modelId ? ' (`' + st.modelId + '`)' : ''}`;
        const body = st.success === false ? `> **Error:** ${st.errorMessage}` : (st.content || '');
        chunks.push(`${hdr}\n\n${body}`);
      }
    }
    const combined = chunks.join('\n\n---\n\n');
    state.providerMarkdown[providerId] = combined;
    $(`provider-md-${providerId}`).innerHTML = renderMarkdown(combined);
  }

  function handleRunCompleted(data) {
    const secs = ((data.totalLatencyMs || 0) / 1000).toFixed(1);
    const banner = data.cancelled
      ? 'Orchestration stopped by user.'
      : (data.errorSummary && !data.finalOutput
          ? `Completed with errors: ${data.errorSummary}`
          : `Completed ${data.stages ? data.stages.length : 0} stage(s) in ${secs}s`);
    setRunningUi(false, banner);

    const cachedSuffix = data.totalCachedInputTokens > 0 ? ` (${data.totalCachedInputTokens} cached)` : '';
    const costSuffix = data.formattedCost && data.estimatedCostUsd > 0 ? ` • ${data.formattedCost}` : '';
    $('telemetry-summary').textContent =
      `${secs}s • ${data.totalInputTokens || 0} in${cachedSuffix} / ${data.totalOutputTokens || 0} out tokens${costSuffix}`;
    if (typeof data.sessionTurns === 'number') {
      $('session-turns-label').textContent = `Session: ${data.sessionTurns} turn${data.sessionTurns === 1 ? '' : 's'}`;
    }

    if (Array.isArray(data.stages)) {
      data.stages.forEach((st) => upsertStageCard(st));
    }

    if (data.providerOutputs) {
      for (const pid of ['CLAUDE', 'CHATGPT', 'GEMINI']) {
        const md = data.providerOutputs[pid] || '';
        state.providerMarkdown[pid] = md;
        $(`provider-md-${pid}`).innerHTML = renderMarkdown(md);
      }
    }

    state.finalMarkdown = data.finalOutput || '';
    if (state.finalMarkdown.trim()) {
      $('final-empty-state').style.display = 'none';
      $('final-markdown-container').style.display = 'block';
      $('final-markdown-container').innerHTML = renderMarkdown(state.finalMarkdown);
    }

    state.proposedChanges = Array.isArray(data.proposedChanges) ? data.proposedChanges : [];
    state.selectedChangeIdx = 0;
    $('badge-changes-count').textContent = String(state.proposedChanges.length);
    renderChangesInspector();

    if (state.finalMarkdown.trim()) {
      switchTab('final');
    }
  }

  /* ------------------------------------------------------------------------
     Proposed Code Changes & Unified Diff Viewer
     ------------------------------------------------------------------------ */
  function renderChangesInspector() {
    const listEl = $('changes-file-list');
    const viewEl = $('diff-viewer-container');
    listEl.innerHTML = '';

    const explicitChanges = state.proposedChanges.filter((c) => c.hasExplicitPath && c.filePath);
    $('btn-apply-all-changes').disabled = explicitChanges.length === 0;

    if (!state.proposedChanges.length) {
      $('active-change-title').textContent = 'No code blocks extracted yet';
      $('active-change-source').textContent = '';
      $('btn-copy-change-code').disabled = true;
      $('btn-apply-single-change').disabled = true;
      viewEl.innerHTML = '<div style="padding:28px;color:var(--text-muted);font-size:13px;">Extracted file blocks (<code>### FILE: path/to/file</code>) from orchestration runs will appear here with live workspace diffs.</div>';
      return;
    }

    state.proposedChanges.forEach((ch, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'change-file-item' + (idx === state.selectedChangeIdx ? ' active' : '');
      const d = ch.diff;
      let statHtml = '';
      if (!ch.hasExplicitPath) {
        statHtml = '<span>Snippet</span>';
      } else if (d && d.identical) {
        statHtml = '<span>Identical</span>';
      } else if (d) {
        const badge = d.existsOnDisk ? 'MODIFIED' : 'NEW FILE';
        statHtml = `<span>${badge}</span><span class="stat-add">+${d.addedLines || 0}</span><span class="stat-del">-${d.removedLines || 0}</span>`;
      }
      btn.innerHTML = `
        <span class="change-file-path">${escapeHtml(ch.displayName || ch.filePath)}</span>
        <div class="change-file-stats">${statHtml}</div>
      `;
      btn.addEventListener('click', () => {
        state.selectedChangeIdx = idx;
        renderChangesInspector();
      });
      listEl.appendChild(btn);
    });

    const active = state.proposedChanges[state.selectedChangeIdx] || state.proposedChanges[0];
    $('active-change-title').textContent = active.displayName || active.filePath;
    $('active-change-source').textContent = active.sourceLabel ? `via ${active.sourceLabel}` : '';
    $('btn-copy-change-code').disabled = false;
    $('btn-apply-single-change').disabled = !active.hasExplicitPath || !active.filePath;

    $('btn-view-mode-diff').classList.toggle('btn-ghost', state.changeViewMode !== 'diff');
    $('btn-view-mode-code').classList.toggle('btn-ghost', state.changeViewMode !== 'code');

    if (state.changeViewMode === 'code' || !active.diff) {
      viewEl.innerHTML = `<pre style="margin:0;padding:14px 16px;font-size:12.2px;line-height:1.55;"><code>${escapeHtml(active.code)}</code></pre>`;
      return;
    }

    const d = active.diff;
    if (d.error) {
      viewEl.innerHTML = `<div style="padding:18px;color:var(--status-err);">${escapeHtml(d.error)}</div>`;
      return;
    }
    if (d.identical) {
      viewEl.innerHTML = `<div style="padding:22px;color:var(--status-ok);font-family:var(--font-mono);font-size:12.5px;">✓ Workspace file <strong>${escapeHtml(active.filePath)}</strong> matches proposed content (0 diff lines).</div>`;
      return;
    }

    const rows = (d.lines || []).map((ln) => {
      if (ln.type === 'hunk') {
        return `<tr class="diff-row-hunk"><td class="diff-ln">...</td><td class="diff-ln">...</td><td>${escapeHtml(ln.text)}</td></tr>`;
      }
      const cls = ln.type === 'add' ? 'diff-row-add' : (ln.type === 'del' ? 'diff-row-del' : '');
      const prefix = ln.type === 'add' ? '+ ' : (ln.type === 'del' ? '- ' : '  ');
      return `<tr class="${cls}"><td class="diff-ln">${ln.oldLine || ''}</td><td class="diff-ln">${ln.newLine || ''}</td><td>${prefix}${escapeHtml(ln.text)}</td></tr>`;
    }).join('');

    viewEl.innerHTML = `<table class="diff-table"><tbody>${rows}</tbody></table>`;
  }

  async function refreshAllChangeDiffs() {
    for (const ch of state.proposedChanges) {
      if (ch.hasExplicitPath && ch.filePath) {
        try {
          ch.diff = await apiFetch('/api/changes/diff', {
            method: 'POST',
            body: JSON.stringify({ filePath: ch.filePath, code: ch.code }),
          });
        } catch (_) {}
      }
    }
    renderChangesInspector();
  }

  async function applyFilesToWorkspace(files) {
    try {
      const res = await apiFetch('/api/changes/apply', {
        method: 'POST',
        body: JSON.stringify({ files }),
      });
      $('undo-count-label').textContent = String(res.undoDepth || 0);
      $('btn-undo-last').disabled = !res.undoDepth;
      showToast(`Applied ${res.appliedFiles.length} file(s) to workspace.`, 'success');
      await refreshAllChangeDiffs();
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  async function undoLastWorkspaceApply() {
    try {
      const res = await apiFetch('/api/changes/undo', { method: 'POST', body: '{}' });
      $('undo-count-label').textContent = String(res.remainingUndoDepth || 0);
      $('btn-undo-last').disabled = !res.remainingUndoDepth;
      showToast(`Undid last apply: ${res.restoredFiles.join(', ')}`, 'success');
      await refreshAllChangeDiffs();
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  /* ------------------------------------------------------------------------
     Provider Sign-In & Model Discovery Modal
     ------------------------------------------------------------------------ */
  function openModal(id) {
    $(id).classList.add('open');
  }

  function closeModal(id) {
    $(id).classList.remove('open');
  }

  function openProviderModal(providerId) {
    state.activeModalProvider = providerId || 'GEMINI';
    state.clearStoredApiKeyOnSave = false;
    populateProviderModal(state.activeModalProvider);
    openModal('modal-provider');
  }

  function populateProviderModal(pid) {
    state.activeModalProvider = pid;
    state.clearStoredApiKeyOnSave = false;
    const p = state.bootstrap?.providers?.[pid];
    if (!p) return;

    ['CLAUDE', 'CHATGPT', 'GEMINI'].forEach((id) => {
      const btn = $(`prov-tab-${id}`);
      btn.classList.toggle('btn-primary', id === pid);
    });

    $('prov-enabled-check').checked = Boolean(p.enabled);
    $('prov-enabled-label').textContent = `Enable ${p.fullName} for orchestration`;

    setModalConnMode(p.connectionMode || 'LOCAL_CLI');

    // CLI fields
    $('prov-cli-exe').value = p.cliExecutable || '';
    $('prov-cli-args').value = p.cliArgs || '';
    $('prov-cli-status-box').innerHTML = p.cliInstalled
      ? `<span style="color:var(--status-ok);">✓ ${escapeHtml(p.cliExecutable)} CLI detected</span> — ${escapeHtml(p.readinessLabel)}`
      : `<span style="color:var(--status-warn);">CLI '${escapeHtml(p.cliExecutable)}' not found.</span> Install via: <code>${escapeHtml(p.cliInstallHint)}</code>`;
    $('btn-cli-signout').style.display = p.supportsCliLogout ? 'inline-flex' : 'none';

    // REST API fields
    $('prov-api-key').value = '';
    $('prov-api-key').placeholder = p.hasStoredApiKey
      ? `Saved key: ${p.maskedApiKey} (enter new key to replace)`
      : `Paste ${p.shortName} API key (or set ${p.envVarName})`;
    $('prov-api-key-hint').textContent = p.hasStoredApiKey
      ? `Stored locally (${p.maskedApiKey}).`
      : (p.hasEnvApiKey ? `Detected ${p.envVarName} in environment.` : `No stored key; ${p.envVarName} not detected.`);
    $('link-get-api-key').href = p.apiKeyConsoleUrl || '#';
    $('prov-base-url').value = p.baseUrl || '';
    $('row-openai-style').style.display = pid === 'CHATGPT' ? 'flex' : 'none';
    $('row-gemini-style').style.display = pid === 'GEMINI' ? 'flex' : 'none';
    $('prov-openai-style').value = p.openAiApiStyle || 'RESPONSES';
    $('prov-gemini-style').value = p.geminiApiStyle || 'INTERACTIONS';

    // OAuth fields
    $('prov-oauth-client-id').value = p.oauthClientId || '';
    $('prov-oauth-secret').value = '';
    $('prov-oauth-status').textContent = p.oauthStatus || 'Not authorized';

    // Model selector
    const sel = $('prov-model-select');
    sel.innerHTML = '';
    const optAuto = document.createElement('option');
    optAuto.value = '';
    optAuto.textContent = '(Auto — discover live default)';
    sel.appendChild(optAuto);
    if (p.modelId) {
      const optCur = document.createElement('option');
      optCur.value = p.modelId;
      optCur.textContent = p.modelId;
      sel.appendChild(optCur);
      sel.value = p.modelId;
    }
    $('prov-model-custom').value = p.modelId || '';
    $('prov-model-source').textContent = 'Click Refresh Models to load live models from your CLI or API account.';
    $('prov-test-feedback').textContent = '';
  }

  function setModalConnMode(mode) {
    state.draftModalConnMode = mode;
    ['LOCAL_CLI', 'REST_API', 'OAUTH_BROWSER'].forEach((m) => {
      $(`conn-card-${m}`).classList.toggle('selected', m === mode);
      $(`conn-section-${m}`).style.display = m === mode ? 'grid' : 'none';
    });
  }

  function buildDraftProviderConfig() {
    const customModel = $('prov-model-custom').value.trim();
    const comboModel = $('prov-model-select').value.trim();
    return {
      enabled: $('prov-enabled-check').checked,
      connectionMode: state.draftModalConnMode,
      modelId: customModel || comboModel,
      cliExecutable: $('prov-cli-exe').value.trim(),
      cliArgs: $('prov-cli-args').value.trim(),
      baseUrl: $('prov-base-url').value.trim(),
      openAiApiStyle: $('prov-openai-style').value,
      geminiApiStyle: $('prov-gemini-style').value,
      oauthClientId: $('prov-oauth-client-id').value.trim(),
    };
  }

  async function refreshProviderModels() {
    const pid = state.activeModalProvider;
    const srcEl = $('prov-model-source');
    srcEl.textContent = 'Fetching live models...';
    try {
      const res = await apiFetch('/api/providers/models', {
        method: 'POST',
        body: JSON.stringify({
          provider: pid,
          config: buildDraftProviderConfig(),
          apiKey: $('prov-api-key').value.trim(),
          forceRefresh: true,
        }),
      });
      if (!res.success) {
        srcEl.innerHTML = `<span style="color:var(--status-err);">${escapeHtml(res.errorMessage || 'Could not fetch models')}</span>`;
        return;
      }
      const sel = $('prov-model-select');
      const prev = $('prov-model-custom').value.trim() || sel.value;
      sel.innerHTML = '';
      for (const m of res.models || []) {
        const opt = document.createElement('option');
        opt.value = m.id;
        opt.textContent = m.displayName && m.displayName !== m.id ? `${m.id} — ${m.displayName}` : m.id;
        sel.appendChild(opt);
      }
      if (prev && Array.from(sel.options).some((o) => o.value === prev)) {
        sel.value = prev;
      } else if (sel.options.length > 0) {
        sel.selectedIndex = 0;
        $('prov-model-custom').value = sel.value === 'auto' ? '' : sel.value;
      }
      srcEl.innerHTML = `<span style="color:var(--status-ok);">Loaded ${(res.models || []).length} model(s) via ${escapeHtml(res.sourceLabel || pid)}</span>`;
    } catch (err) {
      srcEl.innerHTML = `<span style="color:var(--status-err);">${escapeHtml(err.message)}</span>`;
    }
  }

  async function testDraftProvider() {
    const pid = state.activeModalProvider;
    const fb = $('prov-test-feedback');
    fb.textContent = 'Testing live connection...';
    $('btn-test-provider').disabled = true;
    try {
      const res = await apiFetch('/api/providers/test', {
        method: 'POST',
        body: JSON.stringify({
          provider: pid,
          config: buildDraftProviderConfig(),
          apiKey: $('prov-api-key').value.trim(),
        }),
      });
      if (res.success) {
        fb.innerHTML = `<span style="color:var(--status-ok);">✓ Connected to ${escapeHtml(res.modelId || pid)} in ${res.latencyMs} ms — "${escapeHtml((res.content || '').slice(0, 60))}"</span>`;
      } else {
        fb.innerHTML = `<span style="color:var(--status-err);">✕ ${escapeHtml(res.errorMessage || 'Connection failed')}</span>`;
      }
    } catch (err) {
      fb.innerHTML = `<span style="color:var(--status-err);">✕ ${escapeHtml(err.message)}</span>`;
    } finally {
      $('btn-test-provider').disabled = false;
    }
  }

  async function saveDraftProvider() {
    const pid = state.activeModalProvider;
    const cfg = buildDraftProviderConfig();
    const rawKey = $('prov-api-key').value.trim();
    if (state.clearStoredApiKeyOnSave && !rawKey) {
      cfg.apiKey = '__CLEAR__';
    } else if (rawKey) {
      cfg.apiKey = rawKey;
    }
    const oauthSec = $('prov-oauth-secret').value.trim();
    if (oauthSec) {
      cfg.oauthClientSecret = oauthSec;
    }

    try {
      const updated = await apiFetch('/api/settings', {
        method: 'POST',
        body: JSON.stringify({ providers: { [pid]: cfg } }),
      });
      applyBootstrap(updated);
      closeModal('modal-provider');
      showToast(`Saved ${pid} configuration.`, 'success');
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  /* ------------------------------------------------------------------------
     Workspace Folder & File Attachment Modals
     ------------------------------------------------------------------------ */
  async function openWorkspaceBrowser() {
    const cur = state.bootstrap?.workspaceRoot || '';
    $('workspace-path-input').value = cur;
    openModal('modal-workspace');
    await browseWorkspaceDir(cur);
  }

  async function browseWorkspaceDir(targetPath) {
    const list = $('workspace-dir-list');
    list.innerHTML = '<div style="padding:12px;color:var(--text-muted);">Loading directories...</div>';
    try {
      const res = await apiFetch(`/api/workspace/browse?path=${encodeURIComponent(targetPath || '')}`);
      if (res.currentPath) {
        $('workspace-path-input').value = res.currentPath;
      }
      state.browseParentPath = res.parentPath || '';
      if (res.error) {
        list.innerHTML = `<div style="padding:12px;color:var(--status-err);">${escapeHtml(res.error)}</div>`;
        return;
      }
      const dirs = res.directories || [];
      if (!dirs.length) {
        list.innerHTML = '<div style="padding:12px;color:var(--text-muted);">No subdirectories inside this folder.</div>';
        return;
      }
      list.innerHTML = '';
      dirs.forEach((d) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'picker-item';
        btn.innerHTML = `
          <span>📁 ${escapeHtml(d.name)}</span>
          ${d.isRepoRoot ? '<span class="md-tag info">repo</span>' : ''}
        `;
        btn.addEventListener('click', () => browseWorkspaceDir(d.path));
        list.appendChild(btn);
      });
    } catch (err) {
      list.innerHTML = `<div style="padding:12px;color:var(--status-err);">${escapeHtml(err.message)}</div>`;
    }
  }

  async function openAttachFilesModal() {
    if (!state.bootstrap?.workspaceRoot) {
      showToast('Select a workspace folder first to attach project files.', 'error');
      openWorkspaceBrowser();
      return;
    }
    state.selectedPickerFiles = new Set(state.attachedFiles);
    $('file-filter-input').value = '';
    openModal('modal-files');
    const box = $('workspace-files-checklist');
    box.innerHTML = '<div style="padding:12px;color:var(--text-muted);">Scanning workspace files...</div>';
    try {
      const res = await apiFetch('/api/workspace/files');
      state.workspaceCatalogFiles = res.files || [];
      renderFilesChecklist('');
    } catch (err) {
      box.innerHTML = `<div style="padding:12px;color:var(--status-err);">${escapeHtml(err.message)}</div>`;
    }
  }

  function renderFilesChecklist(filterText) {
    const q = (filterText || '').trim().toLowerCase();
    const box = $('workspace-files-checklist');
    box.innerHTML = '';
    const filtered = state.workspaceCatalogFiles.filter((f) => !q || f.relativePath.toLowerCase().includes(q));
    if (!filtered.length) {
      box.innerHTML = '<div style="padding:12px;color:var(--text-muted);">No matching workspace files.</div>';
      updateSelectedFilesCount();
      return;
    }
    filtered.forEach((f) => {
      const row = document.createElement('label');
      row.className = 'picker-item';
      const checked = state.selectedPickerFiles.has(f.relativePath) ? 'checked' : '';
      const kb = Math.max(0.1, f.sizeBytes / 1024).toFixed(1);
      row.innerHTML = `
        <span style="display:flex;align-items:center;gap:8px;">
          <input type="checkbox" data-file-rel="${escapeHtml(f.relativePath)}" ${checked}>
          <span>${escapeHtml(f.relativePath)}</span>
        </span>
        <span style="color:var(--text-muted);font-size:11px;">${kb} KB</span>
      `;
      row.querySelector('input').addEventListener('change', (ev) => {
        if (ev.target.checked) state.selectedPickerFiles.add(f.relativePath);
        else state.selectedPickerFiles.delete(f.relativePath);
        updateSelectedFilesCount();
      });
      box.appendChild(row);
    });
    updateSelectedFilesCount();
  }

  function updateSelectedFilesCount() {
    $('files-selected-count').textContent = `${state.selectedPickerFiles.size} file(s) selected`;
  }

  /* ------------------------------------------------------------------------
     Orchestration & Agent Skills Settings Modal
     ------------------------------------------------------------------------ */
  function openSettingsModal() {
    const s = state.bootstrap?.settings;
    if (!s) return;
    $('set-max-rounds').value = s.maxReviewRounds || 2;
    $('set-timeout-sec').value = s.requestTimeoutSeconds || 300;
    $('set-max-tokens').value = s.maxOutputTokens || 8192;
    $('set-cross-critique').checked = Boolean(s.councilCrossCritique);
    $('set-custom-system').value = s.customSystemInstructions || '';

    const list = $('settings-skills-list');
    list.innerHTML = '';
    for (const sk of state.bootstrap.skillCatalog || []) {
      const checked = s.agentSkills?.[sk.field] ? 'checked' : '';
      const item = document.createElement('label');
      item.className = 'skill-check-item';
      item.innerHTML = `
        <input type="checkbox" data-skill-field="${escapeHtml(sk.field)}" ${checked} style="margin-top:3px;">
        <div>
          <div class="skill-check-title">${escapeHtml(sk.displayName)}</div>
          <div class="skill-check-desc">${escapeHtml(sk.description)}</div>
        </div>
      `;
      list.appendChild(item);
    }
    openModal('modal-settings');
  }

  async function saveGlobalSettings() {
    const skills = {};
    document.querySelectorAll('[data-skill-field]').forEach((cb) => {
      skills[cb.dataset.skillField] = cb.checked;
    });
    try {
      const updated = await apiFetch('/api/settings', {
        method: 'POST',
        body: JSON.stringify({
          settings: {
            maxReviewRounds: Number($('set-max-rounds').value) || 2,
            requestTimeoutSeconds: Number($('set-timeout-sec').value) || 300,
            maxOutputTokens: Number($('set-max-tokens').value) || 8192,
            councilCrossCritique: $('set-cross-critique').checked,
            customSystemInstructions: $('set-custom-system').value,
            agentSkills: skills,
          },
        }),
      });
      applyBootstrap(updated);
      closeModal('modal-settings');
      showToast('Saved orchestration & verification skill settings.', 'success');
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  /* ------------------------------------------------------------------------
     Event Wiring & Initialization
     ------------------------------------------------------------------------ */
  function initEvents() {
    // Theme
    const savedTheme = localStorage.getItem('trimodel_theme') || 'dark';
    document.documentElement.setAttribute('data-theme', savedTheme);
    $('btn-toggle-theme').addEventListener('click', () => {
      const cur = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
      document.documentElement.setAttribute('data-theme', cur);
      localStorage.setItem('trimodel_theme', cur);
    });

    // Header actions
    ['CLAUDE', 'CHATGPT', 'GEMINI'].forEach((pid) => {
      $(`pill-${pid}`).addEventListener('click', () => openProviderModal(pid));
      $(`prov-tab-${pid}`).addEventListener('click', () => populateProviderModal(pid));
    });
    $('btn-open-signin').addEventListener('click', () => openProviderModal('GEMINI'));
    $('btn-open-settings').addEventListener('click', openSettingsModal);
    $('btn-open-workspace').addEventListener('click', openWorkspaceBrowser);
    $('btn-undo-last').addEventListener('click', undoLastWorkspaceApply);

    // Modal close buttons & Escape key
    document.querySelectorAll('[data-close-modal]').forEach((btn) => {
      btn.addEventListener('click', () => closeModal(btn.dataset.closeModal));
    });
    document.querySelectorAll('.modal-backdrop').forEach((bd) => {
      bd.addEventListener('click', (ev) => {
        if (ev.target === bd) bd.classList.remove('open');
      });
    });
    document.addEventListener('keydown', (ev) => {
      if (ev.key === 'Escape') {
        document.querySelectorAll('.modal-backdrop.open').forEach((m) => m.classList.remove('open'));
      }
    });

    // Workflow & role controls
    $('select-mode').addEventListener('change', () => {
      updateRoleVisibilityForMode($('select-mode').value);
      persistQuickControls();
    });
    ['select-skill-preset', 'select-role-architect', 'select-role-coder', 'select-role-reviewer', 'select-role-chair', 'check-authorize-workspace']
      .forEach((id) => $(id).addEventListener('change', persistQuickControls));

    // Quick task templates
    document.querySelectorAll('[data-template]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const tpl = TEMPLATES[btn.dataset.template];
        if (!tpl) return;
        $('select-mode').value = tpl.mode;
        updateRoleVisibilityForMode(tpl.mode);
        const ta = $('prompt-input');
        if (!ta.value.trim() || Object.values(TEMPLATES).some((t) => t.prompt.trim() === ta.value.trim())) {
          ta.value = tpl.prompt;
        }
        ta.focus();
        persistQuickControls();
      });
    });

    // Prompt shortcuts & Run/Stop
    $('prompt-input').addEventListener('keydown', (ev) => {
      if ((ev.metaKey || ev.ctrlKey) && ev.key === 'Enter') {
        ev.preventDefault();
        if (!state.isRunning) startOrchestration();
      }
    });
    $('btn-run-orchestration').addEventListener('click', startOrchestration);
    $('btn-stop-run').addEventListener('click', async () => {
      try {
        await apiFetch('/api/orchestrate/cancel', { method: 'POST', body: '{}' });
        showToast('Stopping active orchestration...', 'info');
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    $('btn-clear-session').addEventListener('click', async () => {
      const res = await apiFetch('/api/session/clear', { method: 'POST', body: '{}' });
      $('session-turns-label').textContent = `Session: ${res.sessionTurns || 0} turns`;
      showToast('Cleared conversation history.', 'info');
    });

    // Output tabs & Copy buttons
    document.querySelectorAll('.tab-btn').forEach((btn) => {
      btn.addEventListener('click', () => switchTab(btn.dataset.tab));
    });
    $('btn-copy-active-output').addEventListener('click', async () => {
      let text = state.finalMarkdown;
      if (['CLAUDE', 'CHATGPT', 'GEMINI'].includes(state.activeTab)) {
        text = state.providerMarkdown[state.activeTab] || '';
      }
      if (!text) {
        showToast('Nothing to copy on this tab yet.', 'info');
        return;
      }
      await navigator.clipboard.writeText(text);
      showToast('Copied Markdown to clipboard.', 'success');
    });

    // Delegated copy for fenced code blocks
    document.addEventListener('click', async (ev) => {
      const copyBtn = ev.target.closest('[data-copy-code]');
      if (!copyBtn) return;
      const code = codeBlockRegistry.get(copyBtn.dataset.copyCode) || '';
      await navigator.clipboard.writeText(code);
      copyBtn.textContent = 'Copied ✓';
      setTimeout(() => { copyBtn.textContent = 'Copy'; }, 1400);
    });

    // Changes & Diff actions
    $('btn-view-mode-diff').addEventListener('click', () => {
      state.changeViewMode = 'diff';
      renderChangesInspector();
    });
    $('btn-view-mode-code').addEventListener('click', () => {
      state.changeViewMode = 'code';
      renderChangesInspector();
    });
    $('btn-copy-change-code').addEventListener('click', async () => {
      const active = state.proposedChanges[state.selectedChangeIdx];
      if (!active) return;
      await navigator.clipboard.writeText(active.code || '');
      showToast(`Copied ${active.displayName || active.filePath}`, 'success');
    });
    $('btn-apply-single-change').addEventListener('click', () => {
      const active = state.proposedChanges[state.selectedChangeIdx];
      if (active && active.hasExplicitPath) {
        applyFilesToWorkspace([{ filePath: active.filePath, code: active.code }]);
      }
    });
    $('btn-apply-all-changes').addEventListener('click', () => {
      const all = state.proposedChanges
        .filter((c) => c.hasExplicitPath && c.filePath)
        .map((c) => ({ filePath: c.filePath, code: c.code }));
      if (all.length) applyFilesToWorkspace(all);
    });

    // Provider Modal events
    ['LOCAL_CLI', 'REST_API', 'OAUTH_BROWSER'].forEach((m) => {
      $(`conn-card-${m}`).addEventListener('click', () => setModalConnMode(m));
    });
    $('prov-model-select').addEventListener('change', () => {
      const v = $('prov-model-select').value;
      $('prov-model-custom').value = v === 'auto' ? '' : v;
    });
    $('btn-refresh-models').addEventListener('click', refreshProviderModels);
    $('btn-test-provider').addEventListener('click', testDraftProvider);
    $('btn-save-provider').addEventListener('click', saveDraftProvider);
    $('btn-clear-api-key').addEventListener('click', () => {
      state.clearStoredApiKeyOnSave = true;
      $('prov-api-key').value = '';
      $('prov-api-key').placeholder = 'Key will be cleared when you click Save Provider';
      $('prov-api-key-hint').textContent = 'Marked stored key for removal.';
    });
    $('btn-auto-detect-all').addEventListener('click', async () => {
      $('prov-test-feedback').textContent = 'Scanning installed CLIs and environment keys...';
      try {
        const res = await apiFetch('/api/providers/auto-detect', {
          method: 'POST',
          body: JSON.stringify({ applyAll: true }),
        });
        applyBootstrap(res);
        populateProviderModal(state.activeModalProvider);
        $('prov-test-feedback').textContent = res.detectionSummary || 'Auto-detection complete.';
        showToast(res.detectionSummary || 'Auto-detection complete.', 'success');
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    $('btn-cli-signin').addEventListener('click', async () => {
      $('prov-test-feedback').textContent = 'Launching official CLI browser sign-in...';
      try {
        const res = await apiFetch('/api/providers/cli-login', {
          method: 'POST',
          body: JSON.stringify({
            provider: state.activeModalProvider,
            cliExecutable: $('prov-cli-exe').value.trim(),
          }),
        });
        if (res.bootstrap) applyBootstrap(res.bootstrap);
        $('prov-test-feedback').textContent = res.message || '';
      } catch (err) {
        $('prov-test-feedback').textContent = err.message;
      }
    });
    $('btn-cli-signout').addEventListener('click', async () => {
      try {
        const res = await apiFetch('/api/providers/cli-logout', {
          method: 'POST',
          body: JSON.stringify({
            provider: state.activeModalProvider,
            cliExecutable: $('prov-cli-exe').value.trim(),
          }),
        });
        if (res.bootstrap) applyBootstrap(res.bootstrap);
        $('prov-test-feedback').textContent = res.message || '';
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    $('btn-oauth-authorize').addEventListener('click', async () => {
      $('prov-oauth-status').textContent = 'Opening browser for OAuth 2.0 PKCE...';
      try {
        const res = await apiFetch('/api/providers/oauth-login', {
          method: 'POST',
          body: JSON.stringify({
            provider: state.activeModalProvider,
            config: buildDraftProviderConfig(),
            oauthClientSecret: $('prov-oauth-secret').value.trim(),
          }),
        });
        if (res.bootstrap) applyBootstrap(res.bootstrap);
        $('prov-oauth-status').textContent = res.success ? 'Authorized ✓' : (res.errorMessage || 'Failed');
      } catch (err) {
        $('prov-oauth-status').textContent = err.message;
      }
    });
    $('btn-oauth-clear').addEventListener('click', async () => {
      const res = await apiFetch('/api/providers/oauth-logout', {
        method: 'POST',
        body: JSON.stringify({ provider: state.activeModalProvider }),
      });
      if (res.bootstrap) applyBootstrap(res.bootstrap);
      $('prov-oauth-status').textContent = 'Not authorized';
    });

    // Workspace browser modal
    $('btn-browse-go').addEventListener('click', () => browseWorkspaceDir($('workspace-path-input').value.trim()));
    $('btn-browse-up').addEventListener('click', () => {
      if (state.browseParentPath) browseWorkspaceDir(state.browseParentPath);
    });
    $('btn-confirm-workspace').addEventListener('click', async () => {
      try {
        const updated = await apiFetch('/api/workspace/select', {
          method: 'POST',
          body: JSON.stringify({ path: $('workspace-path-input').value.trim() }),
        });
        state.attachedFiles = [];
        renderAttachmentChips();
        applyBootstrap(updated);
        closeModal('modal-workspace');
        showToast(`Workspace set to ${updated.workspaceName}`, 'success');
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    $('btn-clear-workspace').addEventListener('click', async () => {
      const updated = await apiFetch('/api/workspace/select', {
        method: 'POST',
        body: JSON.stringify({ path: '' }),
      });
      state.attachedFiles = [];
      renderAttachmentChips();
      applyBootstrap(updated);
      closeModal('modal-workspace');
    });

    // Attach files & snippets modals
    $('btn-attach-files').addEventListener('click', openAttachFilesModal);
    $('file-filter-input').addEventListener('input', (ev) => renderFilesChecklist(ev.target.value));
    $('btn-confirm-files').addEventListener('click', () => {
      state.attachedFiles = Array.from(state.selectedPickerFiles);
      renderAttachmentChips();
      closeModal('modal-files');
    });
    $('btn-paste-snippet').addEventListener('click', () => {
      $('snippet-name-input').value = '';
      $('snippet-code-input').value = '';
      openModal('modal-snippet');
    });
    $('btn-confirm-snippet').addEventListener('click', () => {
      const code = $('snippet-code-input').value.trim();
      if (!code) {
        showToast('Paste snippet content first.', 'error');
        return;
      }
      const name = $('snippet-name-input').value.trim() || `snippet-${state.inlineSnippets.length + 1}.txt`;
      state.inlineSnippets.push({ name, content: code });
      renderAttachmentChips();
      closeModal('modal-snippet');
    });

    // Global settings modal
    $('btn-save-settings').addEventListener('click', saveGlobalSettings);
  }

  initEvents();
  loadBootstrap().catch((err) => {
    $('status-banner-text').textContent = `Could not connect to local Studio server: ${err.message}`;
  });
})();
