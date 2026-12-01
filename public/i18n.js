// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
/* EN / FA switch for the join screen. Language: ?lang=, then saved choice (shared with /download), then browser. */
(() => {
  'use strict';
  const root = document.documentElement;
  const style = document.createElement('style');
  document.head.appendChild(style);

  function setLang(lang) {
    const fa = lang === 'fa';
    root.lang = fa ? 'fa' : 'en';
    const landing = document.getElementById('landing');
    if (landing) landing.dir = fa ? 'rtl' : 'ltr'; // the room screen stays LTR
    root.classList.toggle('lang-fa', fa);
    style.textContent = `[data-l]:not([data-l="${lang}"]){display:none!important}`;
    document.querySelectorAll('[data-ph-en]').forEach((el) => {
      el.placeholder = el.getAttribute(fa ? 'data-ph-fa' : 'data-ph-en');
    });
    document.querySelectorAll('[data-set-lang]').forEach((b) => {
      const on = b.dataset.setLang === lang;
      b.classList.toggle('active', on);
      b.setAttribute('aria-pressed', String(on));
    });
    try { localStorage.setItem('wewe:lang', lang); } catch {}
  }

  const q = new URLSearchParams(location.search).get('lang');
  let saved = null;
  try { saved = localStorage.getItem('wewe:lang'); } catch {}
  const nav = (navigator.languages && navigator.languages[0]) || navigator.language || '';
  setLang(q === 'fa' || q === 'en' ? q : saved || (/^fa\b/i.test(nav) ? 'fa' : 'en'));

  document.querySelectorAll('[data-set-lang]').forEach((b) =>
    b.addEventListener('click', () => setLang(b.dataset.setLang)),
  );
})();
