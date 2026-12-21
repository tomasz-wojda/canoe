/*
 * File: src/main/resources/public/canoe.js
 * Purpose: Provides CSP-compliant, zero-dependency client ergonomics for Canoe: global
 *          keyboard shortcuts (Alt+1/2/3 tabs, / search, n new quick chat, Escape stop/close),
 *          IME-safe Enter-to-send in the chat composer, code-block clipboard copy,
 *          quick-add suggested model chips, and smart bottom-pinned transcript auto-scroll.
 */
(function () {
  'use strict';

  /**
   * Checks whether a keyboard event target is an interactive form control.
   * Inputs: target (Element).
   * Output: boolean true if typing inside INPUT, TEXTAREA, or SELECT.
   */
  function isFormInput(target) {
    var tag = target && target.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';
  }

  /**
   * Checks whether #chat-transcript is currently scrolled within 80 pixels of the bottom.
   * Inputs: el (HTMLElement transcript container).
   * Output: boolean.
   */
  function isNearBottom(el) {
    if (!el) { return true; }
    return (el.scrollHeight - el.scrollTop - el.clientHeight) <= 80;
  }

  /**
   * Scrolls #chat-transcript to its bottom edge.
   * Inputs: force (boolean scroll unconditionally when true, else only when near bottom).
   * Output: void.
   */
  function syncTranscriptScroll(force) {
    var transcript = document.getElementById('chat-transcript');
    if (!transcript) { return; }
    if (force || transcript.getAttribute('data-pinned-bottom') !== '0') {
      transcript.scrollTop = transcript.scrollHeight;
      transcript.setAttribute('data-pinned-bottom', '1');
    }
    var pill = document.getElementById('jump-bottom-pill');
    if (pill) {
      if (isNearBottom(transcript)) {
        pill.classList.add('is-hidden-el');
      } else {
        pill.classList.remove('is-hidden-el');
      }
    }
  }

  /**
   * Updates active visual state across top navigation tabs based on current pathname.
   * Inputs: none.
   * Output: void.
   */
  function syncActiveTopTab() {
    var path = window.location.pathname || '/';
    var active = 'chat';
    if (path.indexOf('/dashboard') === 0) { active = 'dashboard'; }
    else if (path.indexOf('/models') === 0) { active = 'models'; }
    var tabs = document.querySelectorAll('[data-top-tab]');
    for (var i = 0; i < tabs.length; i++) {
      var tabName = tabs[i].getAttribute('data-top-tab');
      if (tabName === active) {
        tabs[i].classList.add('is-active');
        tabs[i].setAttribute('aria-current', 'page');
      } else {
        tabs[i].classList.remove('is-active');
        tabs[i].removeAttribute('aria-current');
      }
    }
  }

  document.addEventListener('scroll', function (event) {
    if (event.target && event.target.id === 'chat-transcript') {
      var pinned = isNearBottom(event.target) ? '1' : '0';
      event.target.setAttribute('data-pinned-bottom', pinned);
      var pill = document.getElementById('jump-bottom-pill');
      if (pill) {
        if (pinned === '1') { pill.classList.add('is-hidden-el'); }
        else { pill.classList.remove('is-hidden-el'); }
      }
    }
  }, true);

  document.addEventListener('click', function (event) {
    var target = event.target;
    if (!target || !target.closest) { return; }

    var copyBtn = target.closest('[data-copy-code]');
    if (copyBtn) {
      var card = copyBtn.closest('.code-card');
      var codeEl = card && card.querySelector('code');
      if (codeEl && navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(codeEl.textContent || '').then(function () {
          copyBtn.textContent = 'Copied';
          setTimeout(function () { copyBtn.textContent = 'Copy'; }, 1500);
        });
      }
      return;
    }

    var closeModalBtn = target.closest('[data-close-modal]');
    if (closeModalBtn) {
      var slot = document.getElementById('modal-slot');
      if (slot) { slot.innerHTML = ''; }
      return;
    }

    var jumpBtn = target.closest('#jump-bottom-pill');
    if (jumpBtn) {
      syncTranscriptScroll(true);
      return;
    }

    var chipBtn = target.closest('[data-quick-model-id]');
    if (chipBtn) {
      var mid = chipBtn.getAttribute('data-quick-model-id') || '';
      var mname = chipBtn.getAttribute('data-quick-model-name') || mid;
      var idInput = document.getElementById('manual-model-id');
      var nameInput = document.getElementById('manual-model-name');
      if (idInput) { idInput.value = mid; }
      if (nameInput) { nameInput.value = mname; }
    }
  });

  document.addEventListener('keydown', function (event) {
    if (event.isComposing) { return; }

    // Alt+1 / Alt+2 / Alt+3 global top-tab shortcuts
    if (event.altKey && !event.ctrlKey && !event.metaKey) {
      var tabLink = null;
      if (event.key === '1') { tabLink = document.getElementById('tab-link-chat'); }
      else if (event.key === '2') { tabLink = document.getElementById('tab-link-dashboard'); }
      else if (event.key === '3') { tabLink = document.getElementById('tab-link-models'); }
      if (tabLink) {
        event.preventDefault();
        tabLink.click();
        return;
      }
    }

    // Composer Enter-to-send (Shift+Enter inserts newline)
    if (event.key === 'Enter' && !event.shiftKey && !event.altKey && !event.metaKey) {
      if (event.target && event.target.id === 'chat-composer-input') {
        var val = (event.target.value || '').trim();
        var form = document.getElementById('chat-composer-form');
        if (val && form && window.htmx) {
          event.preventDefault();
          form.requestSubmit();
        }
        return;
      }
    }

    if (event.key === 'Escape') {
      var slot = document.getElementById('modal-slot');
      if (slot && slot.innerHTML.trim() !== '') {
        slot.innerHTML = '';
        return;
      }
      if (isFormInput(event.target) && event.target.id !== 'chat-composer-input') {
        event.target.blur();
        return;
      }
      var stopBtn = document.getElementById('btn-stop-stream');
      if (stopBtn) {
        stopBtn.click();
        return;
      }
    }

    if (event.ctrlKey || event.metaKey || event.altKey || isFormInput(event.target)) {
      return;
    }

    if (event.key === '/') {
      var search = document.getElementById('chat-search');
      if (search) {
        event.preventDefault();
        search.focus();
      }
    } else if (event.key === 'n') {
      var quickBtn = document.getElementById('btn-new-quick-chat');
      if (quickBtn) {
        event.preventDefault();
        quickBtn.click();
      }
    }
  });

  document.body.addEventListener('htmx:afterRequest', function (event) {
    if (event.detail && event.detail.elt && event.detail.elt.id === 'chat-composer-form' && event.detail.successful) {
      var input = document.getElementById('chat-composer-input');
      if (input && input.form === event.detail.elt) {
        input.value = '';
        var hint = document.querySelector('#chat-transcript [data-empty-chat]');
        if (hint) { hint.remove(); }
      }
      syncTranscriptScroll(true);
    }
  });

  document.body.addEventListener('htmx:afterSettle', function (event) {
    syncActiveTopTab();
    // On stacked layouts the sidebar can push a newly opened chat below the fold.
    if (event.detail.target?.id === 'chat-stage' && window.matchMedia('(max-width: 60rem)').matches) {
      document.querySelector('.chat-composer')?.scrollIntoView({block: 'nearest'});
    }
  });

  document.body.addEventListener('htmx:sseMessage', function (event) {
    var type = event.detail && event.detail.type;
    if (type && type.indexOf('msg-') === 0) {
      syncTranscriptScroll(false);
    }
  });

  syncActiveTopTab();
  syncTranscriptScroll(true);
})();
