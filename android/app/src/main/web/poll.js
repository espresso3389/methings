  /* Android hardware/gesture Back handler (called by MainActivity onBackPressedDispatcher) */
  window.__handleAndroidBack = function () {
    const ov = $('appOverlay');
    if (ov && ov.style.display === 'block') {
      closeHtmlAppOverlay(true);
      return true;
    }
    const lb = $('lightbox');
    if (lb && lb.classList.contains('open')) {
      lb.classList.remove('open');
      return true;
    }
    const mw = $('modalWrap');
    if (mw && mw.classList.contains('open')) {
      closeModal();
      return true;
    }
    const sw = $('setupWizardWrap');
    if (sw && sw.classList.contains('open')) {
      closeSetupWizard();
      return true;
    }
    const dtPop = $('deviceToolsPopover');
    if (dtPop && dtPop.classList.contains('expanded')) {
      if (typeof closeDeviceToolsPopover === 'function') closeDeviceToolsPopover();
      return true;
    }
    const stPop = $('drawerStatusCard');
    if (stPop && stPop.classList.contains('expanded')) {
      if (typeof closeStatusPopover === 'function') closeStatusPopover();
      return true;
    }
    const dw = $('drawerOverlay');
    if (dw && !isWideViewport() && dw.classList.contains('open')) {
      closeDrawerIfOverlay();
      return true;
    }
    if (typeof mapOpen !== 'undefined' && mapOpen) {
      if (typeof activeWsTab !== 'undefined' && typeof wsTabs !== 'undefined') {
        const curTab = wsTabs.find((t) => t.id === activeWsTab);
        if (curTab && !curTab.pinned) {
          closeWorkspaceTab(curTab.id);
        }
      }
      setMapOpen(false);
      return true;
    }
    if (typeof activeTab !== 'undefined' && activeTab !== 'agent') {
      switchTab('agent');
      return true;
    }
    if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
      exitRemotePeerChat();
      return true;
    }
    return false;
  };

  /* Main Polling Loop (fast loopback 750ms; adaptive/visibility-aware on E2EE remote) */
  function isE2eeRemote() {
    try {
      return !!(window.__mtE2eeRemote || (window.parent && window.parent !== window && window.parent.__mtE2eeFetch));
    } catch (_) {
      return false;
    }
  }
  let pollSequence = 0, appliedPoll = 0;
  let pollInFlight = false;
  let pollConsecutiveErrors = 0;
  let lastFetchedEntriesRev = null;
  let lastCachedLocalEntries = null;
  let lastCachedLocalSessionId = '';
  let remotePollTimer = null;

  async function pollOnce() {
    const sequence = ++pollSequence;
    const remote = isE2eeRemote();
    const epoch = chatEpoch;
    const chatChanged = () => !!openingChat || epoch !== chatEpoch;
    try {
      let st, ent;
      const isViewingPeer = !!(typeof activeRemotePeer !== 'undefined' && activeRemotePeer);
      if (remote) {
        st = await api('/ui/state');
        if (!isViewingPeer) {
          const rev = st?.status?.entries_rev || '';
          const curSid = st?.status?.active_session_id || '';
          const haveCached = !!(lastCachedLocalEntries && lastCachedLocalSessionId === curSid);
          const needEntries = activeTab === 'agent' && (!rev || rev !== lastFetchedEntriesRev || !haveCached);
          ent = needEntries ? await api('/entries?last=120') : null;
        }
      } else {
        [st, ent] = await Promise.all([
          api('/ui/state'),
          (!isViewingPeer && activeTab === 'agent') ? api('/entries?last=120') : Promise.resolve(null),
        ]);
      }
      pollConsecutiveErrors = 0;
      if (sequence < appliedPoll || !st.status || chatChanged()) return;
      appliedPoll = sequence;
      if (st.adb?.ready && !uiState?.adb?.ready) {
        adbTestOutput = '';
        delete actionBadgeErrors.wireless_adb;
      }
      uiState = st;
      checkInstallBlocker(st);
      if (!activeRemotePeer) {
        switchDraft(st.status.active_session_id);
        observeModels?.(st.termux);
      }
      if (st.ui_prefs) applyUiPrefs(st.ui_prefs, true);

      // Auto-reload remote web UI when the Android app updates to a new version
      const curVerCode = Number(st.status?.app_version_code || 0);
      if (curVerCode > 0) {
        if (!window.__mtInitialVerCode) {
          window.__mtInitialVerCode = curVerCode;
        } else if (!bridge() && curVerCode !== window.__mtInitialVerCode && !window.__mtReloading) {
          window.__mtReloading = true;
          const toast = $('otaReloadToast');
          if (toast) {
            toast.textContent = currentLang() === 'ja'
              ? `🔄 v${st.status.app_version || curVerCode} に更新されました — 再読み込み中...`
              : `🔄 Updated to v${st.status.app_version || curVerCode} — Reloading...`;
            toast.style.display = 'block';
          }
          setTimeout(() => {
            try {
              if (window.parent && window.parent !== window && window.parent.__mtE2eeFetch) {
                window.parent.location.reload();
              } else {
                window.location.reload();
              }
            } catch (_) {
              window.location.reload();
            }
          }, 700);
          return;
        }
      }

      // Sync fullscreen interactive HTML app overlay with server state (skip if currently displaying a remote peer's HTML app)
      if (!activePeerAppContext) {
        if (st.active_app && st.active_app.id && st.active_app.url) {
          openHtmlAppOverlay(st.active_app);
        } else if (activeAppSig) {
          closeHtmlAppOverlay(false);
        }
      }

      // TopBar status + active agent icon + prominent Thinking bar + Setup Gate
      const running = !!st.status.running;
      const agentReady = isAgentReady(st);
      syncVoiceUi(st);
      syncDeviceCards(st);
      syncTopUpdateUi(st);
      if (typeof syncPeerPairingModals === 'function') syncPeerPairingModals(st);
      syncPeerUpdate(st);
      syncDrawerInfo(st);
      if (typeof syncRunningSessionIndicators === 'function') syncRunningSessionIndicators(st);
      // Keep sidebar remote peer groups synced whenever paired peer list or presence changes
      const peersList = Array.isArray(st.peers?.peers) ? st.peers.peers : [];
      const peersSig = JSON.stringify(peersList.map((p) => [p.id, p.name, p.handle, p.online, p.via, p.scope, p.lan_available]));
      if (peersSig !== lastDrawerPeersSig) {
        lastDrawerPeersSig = peersSig;
        syncAppsHubDevices();
        if (activeRemotePeer) {
          const upd = peersList.find((p) => p.id === activeRemotePeer.id);
          if (!upd) {
            exitRemotePeerChat({ skipPoll: true });
          } else {
            activeRemotePeer.name = upd.name || upd.handle || upd.id;
            activeRemotePeer.handle = upd.handle || upd.id;
            activeRemotePeer.scope = upd.scope || 'safe';
            activeRemotePeer.via = upd.via || (upd.lan_available ? 'lan' : 'relay');
            activeRemotePeer.online = upd.online !== false;
            syncRemoteChromeUi();
          }
        }
        if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
          renderSidebarFromCache();
          for (const p of peersList) {
            const on = p.online === true;
            const col = collapsedDeviceGroups[p.id] !== undefined ? !!collapsedDeviceGroups[p.id] : !on;
            if (on && !col) fetchPeerSessions(p.id, false);
          }
        }
      }
      if (st.status.active_session_id && st.status.active_session_id !== lastDrawerSessionId) {
        const prevSid = lastDrawerSessionId;
        lastDrawerSessionId = st.status.active_session_id;
        runStartedAt = 0;
        if (prevSid && isDrawerVisible()) {
          renderDrawerSessions($('sessionSearchInput')?.value || '');
        } else if (prevSid && !activeRemotePeer) {
          refreshActiveSessionMeta();
        }
      }
      const dot = $('statusDot');
      if (dot) {
        dot.classList.toggle('busy', running);
        dot.style.background = (!running && !agentReady) ? 'var(--amber)' : '';
        dot.style.boxShadow = (!running && !agentReady) ? '0 0 8px rgba(245, 158, 11, 0.7)' : '';
      }
      const statusLbl = $('statusLabel');
      if (statusLbl) {
        statusLbl.textContent = running
          ? (st.status.status_text || tr('running_dots'))
          : (agentReady ? tr('ready_label') : tr('setup_needed'));
      }
      const devName = (st.status?.device_name || st.ui_prefs?.device_name || '').trim();
      if (devName) {
        const chip = $('deviceNameChip');
        if (chip) {
          chip.textContent = devName;
          chip.style.display = !bridge() ? 'inline-block' : 'none';
        }
        const wantTitle = `${devName} · me.things`;
        if (document.title !== wantTitle) document.title = wantTitle;
        try {
          if (window.parent && window.parent !== window && window.parent.document.title !== wantTitle) {
            window.parent.document.title = wantTitle;
          }
        } catch (_) {}
      }
      const rpActive = !!(typeof activeRemotePeer !== 'undefined' && activeRemotePeer);
      if (!rpActive) {
        const authedList = st.termux.authenticated_clis || [];
        const effCliId = st.termux.selected_cli;
        const cliObj = CLIS.find((c) => c.id === effCliId) || CLIS[0];
        const model = st.termux.selected_models?.[effCliId] || tr('default_model');
        const label = $('composerModel');
        const fullTitle = cliObj.short + ' · ' + model + (authedList.includes(effCliId) ? '' : ' · ' + tr('not_signed_in_pill'));
        label.textContent = model + (authedList.includes(effCliId) ? '' : ' · ' + tr('not_signed_in_pill'));
        label.title = fullTitle;
        $('btnAgentPicker').title = fullTitle;
        label.hidden = !agentReady;
        $('activeAgentIcon').src = cliObj.icon;
        $('btnAgentPicker').style.display = agentReady ? '' : 'none';

        // Gate composer when no External CLI harness / built-in LLM (or paired me.me peer) is ready
        const composerOk = typeof canUseComposer === 'function' ? canUseComposer(st) : agentReady;
        const ci = $('chatInput');
        const wantPh = composerOk ? tr('chat_placeholder') : tr('setup_required_ph');
        ci.disabled = !composerOk;
        if (ci.placeholder !== wantPh) ci.placeholder = wantPh;
        $('btnSend').disabled = !composerOk || sending;
        $('btnAttach').disabled = !composerOk;
        $('btnMentionAt').disabled = !composerOk;

        if (running) {
          const activeSid = st.status.active_session_id || '';
          const srvStarted = Number(st.status.running_sessions?.[activeSid]?.started_at_ms || 0);
          if (srvStarted > 0 && srvStarted <= Date.now()) {
            runStartedAt = srvStarted;
          } else if (!runStartedAt) {
            runStartedAt = Date.now();
          }
          const elapsed = Math.max(0, Math.floor((Date.now() - runStartedAt) / 1000));
          $('thinkingBar').classList.add('visible');
          $('thinkingIcon').src = cliObj.icon;
          $('thinkingText').textContent = st.status.status_text || tr('cli_thinking', { cli: cliObj.short });
          $('thinkingElapsed').textContent = `${elapsed}s`;
        } else {
          runStartedAt = 0;
          $('thinkingBar').classList.remove('visible');
        }

        // Separate Stop button when running, keeping Send usable for instant mid-run interrupt!
        $('btnStop').classList.toggle('visible', running);
        const sendBtn = $('btnSend');
        sendBtn.classList.remove('stop');
        sendBtn.title = running ? tr('send_interrupt_title') : tr('send_title');
      }

      // Settings badge
      const p = st.permissions;
      const missing = [p.accessibility, p.notifications, p.camera, p.location, p.battery, p.post_notifications, p.overlay, (st.termux.base_ubuntu_ready && (st.termux.authenticated_clis || []).length > 0)].filter(x => !x).length;
      const badge = $('settingsBadge');
      if (badge) {
        badge.textContent = String(missing);
        badge.classList.toggle('visible', missing > 0);
      }

      // Unified SLAM Map status & live refresh (uses remote peer SLAM state when connected to a peer!)
      const slam = (activeRemotePeer && remotePeerState?.slam) ? remotePeerState.slam : (st.slam || {});
      $('btnSnapNow').style.display = (!activeRemotePeer && slam.running) ? 'inline-flex' : 'none';
      if (slam.running) {
        const pose = slam.pose || {};
        const clr = slam.clearance || {};
        $('slamHudText').textContent = `SLAM (${pose.x ?? 0}, ${pose.y ?? 0}) ${pose.yaw_deg ?? 0}° | C:${clr.center_m ?? '-'}m${slam.tipped_over ? ' ⚠TIP' : ''}${slam.localization_lost ? tr('slam_lost_tag') : ''}`;
        if (mapOpen && activeWsTab === 'map' && Date.now() - lastSlamMapFetch > 1000) {
          lastSlamMapFetch = Date.now();
          fetchAndDrawSlamMap();
        }
      } else {
        $('slamHudText').textContent = tr('slam_idle_hud');
        if (mapOpen && activeWsTab === 'map' && Date.now() - lastSlamMapFetch > 2500) {
          lastSlamMapFetch = Date.now();
          fetchAndDrawSlamMap();
        }
      }

      // If connected to a remote me.me peer, poll its chat_state (always, across all tabs) & entries (on Chat tab)
      const rp = activeRemotePeer;
      if (rp) {
        if (activeTab === 'agent') {
          const ci = $('chatInput');
          const wantRemotePh = tr('peer_chat_ph', { name: rp.name, handle: rp.handle || rp.id });
          ci.disabled = false;
          if (ci.placeholder !== wantRemotePh) ci.placeholder = wantRemotePh;
          $('btnSend').disabled = sending;
          $('btnAttach').disabled = false;
          $('btnMentionAt').disabled = false;
        }
        const pBase = `/peer/${encodeURIComponent(rp.id)}`;
        try {
          const rState = await api(`${pBase}/peer/chat_state`);
          if (activeRemotePeer?.id !== rp.id || chatChanged()) return;
          if (rState && rState.ok) {
            remotePeerState = rState;
            observeModels?.(rState);
            if (activeTab === 'agent') {
              const rAuthed = Array.isArray(rState.authenticated_clis)
                ? rState.authenticated_clis
                : (rState.selected_cli ? [rState.selected_cli] : []);
              const rCliId = rState.selected_cli || 'agy';
              const rCliMeta = CLIS.find((c) => c.id === rCliId) || CLIS[0];
              const rModel = rState.selected_model || rState.selected_models?.[rCliId] || tr('default_model');
              const rReady = rState.agent_ready !== false;
              const rLabel = $('composerModel');
              const rFullTitle = rCliMeta.short + ' · ' + rModel + (rAuthed.includes(rCliId) ? '' : ' · ' + tr('not_signed_in_pill'));
              if (rLabel) {
                rLabel.textContent = rModel + (rAuthed.includes(rCliId) ? '' : ' · ' + tr('not_signed_in_pill'));
                rLabel.title = rFullTitle;
                rLabel.hidden = !rReady;
              }
              if ($('btnAgentPicker')) {
                $('btnAgentPicker').title = rFullTitle;
                $('btnAgentPicker').style.display = rReady ? '' : 'none';
              }
              if ($('activeAgentIcon')) $('activeAgentIcon').src = rCliMeta.icon;
            }
            if (rState.active_session_id) {
              rp.sessionId = rState.active_session_id;
              switchDraft(`peer:${rp.id}:${rState.active_session_id}`);
              syncActiveChatTitle({ id: rState.active_session_id, title: rState.active_session_title || tr('new_chat_title') });
            } else {
              syncRemoteChromeUi();
            }
            if (activeTab === 'agent') {
              const rRev = rState.entries_rev || '';
              const needRemoteEnt = !rRev || rRev !== lastRemoteEntriesRev || lastEntriesSig === null;
              if (needRemoteEnt) {
                const rEnt = await api(`${pBase}/entries?last=120`);
                if (activeRemotePeer?.id !== rp.id || chatChanged()) return;
                if (rEnt && Array.isArray(rEnt.entries)) {
                  if (rRev) lastRemoteEntriesRev = rRev;
                  renderChatEntries(rEnt.entries);
                }
              }
              const rRunning = !!rState.running;
              const rCliObj = CLIS.find((c) => c.id === rState.selected_cli) || CLIS[0];
              if (rRunning) {
                if (!runStartedAt) runStartedAt = Date.now();
                const elapsed = Math.floor((Date.now() - runStartedAt) / 1000);
                $('thinkingBar').classList.add('visible');
                $('thinkingIcon').src = rCliObj.icon;
                $('thinkingText').textContent = rState.status_text || tr('cli_thinking', { cli: rCliObj.short });
                $('thinkingElapsed').textContent = `${elapsed}s`;
              } else {
                runStartedAt = 0;
                $('thinkingBar').classList.remove('visible');
              }
              $('btnStop').classList.toggle('visible', rRunning);
            }
          }
        } catch (_) {
          if (activeRemotePeer?.id === rp.id && !chatChanged() && activeTab === 'agent') {
            $('chatNotice').textContent = tr('peer_unreachable_err', { name: rp.name });
          }
        }
      } else if (ent && (!ent.session_id || ent.session_id === st.status.active_session_id)) {
        lastFetchedEntriesRev = st.status.entries_rev || null;
        lastCachedLocalEntries = ent.entries || [];
        lastCachedLocalSessionId = st.status.active_session_id || '';
        renderChatEntries(lastCachedLocalEntries);
      } else if (!ent && activeTab === 'agent' && lastCachedLocalEntries && lastCachedLocalSessionId === (st.status.active_session_id || '')) {
        // Re-evaluate inline settings cards / action badges when uiState changes even if entries_rev is unchanged.
        renderChatEntries(lastCachedLocalEntries);
      }
      if (activeTab === 'settings' || (mapOpen && activeWsTab === 'settings')) renderSettings(st, false);
      if ((activeTab === 'brain' || (mapOpen && activeWsTab === 'brain')) && typeof loadBrain === 'function') loadBrain(false);
      if (wizOpen) renderSetupWizard(st, false);
    } catch (e) {
      if (remote) pollConsecutiveErrors = Math.min(pollConsecutiveErrors + 1, 6);
      // Loopback server warming up or relay temporarily unavailable
    }
  }

  function nextRemotePollDelayMs() {
    if (pollConsecutiveErrors > 0) {
      return Math.min(5000 * Math.pow(2, pollConsecutiveErrors - 1), 30000);
    }
    const st = uiState?.status;
    const termux = uiState?.termux;
    const refreshing = termux?.model_refresh && Object.values(termux.model_refresh).some((v) => String(v || '').endsWith(':pending'));
    const active = !!(st?.running || st?.any_running || remotePeerState?.running || st?.voice_chat_active || termux?.installing_cli || termux?.checking_cli || termux?.checking_updates || termux?.github?.installing || termux?.github?.authenticating || refreshing);
    return active ? 1500 : 4000;
  }

  function startPollLoop() {
    if (!isE2eeRemote()) {
      pollOnce();
      setInterval(pollOnce, 750);
      return;
    }
    const tick = async () => {
      remotePollTimer = null;
      if (document.hidden) return;
      if (!pollInFlight) {
        pollInFlight = true;
        try { await pollOnce(); } finally { pollInFlight = false; }
      }
      if (!document.hidden) {
        remotePollTimer = setTimeout(tick, nextRemotePollDelayMs());
      }
    };
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) {
        if (remotePollTimer) { clearTimeout(remotePollTimer); remotePollTimer = null; }
      } else {
        if (remotePollTimer) { clearTimeout(remotePollTimer); remotePollTimer = null; }
        tick();
      }
    });
    tick();
  }
