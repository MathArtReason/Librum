(function () {
  'use strict';
  const HOST = 'z-library.biz', COVER = 's3proxy-alp2-covers.cdn-zlib.sk';
  const path = location.pathname;
  if (location.protocol !== 'https:' || location.hostname !== HOST) return 'fallback';
  function safe(raw, image) {
    if (!raw) return null;
    try {
      const u = new URL(raw, location.href);
      if (u.protocol !== 'https:' || u.username || u.password || (u.port && u.port !== '443')) return null;
      if (image ? (u.hostname !== COVER && u.hostname !== HOST) : (u.hostname !== HOST || !u.pathname.startsWith('/book/'))) return null;
      return u.href;
    } catch (_) { return null; }
  }
  function text(el) { return el ? el.textContent.trim() : ''; }
  function cover(root) {
    // z-cover moves the real image URL to its open shadow root after intersection.
    function fromImage(i) {
      if (!i || i.classList.contains('no-cover')) return null;
      for (const raw of [i.getAttribute('data-src'), i.getAttribute('src')]) {
        if (!raw || raw === 'null' || raw === 'undefined') continue;
        const url = safe(raw, true);
        if (url && !new URL(url).pathname.startsWith('/img/')) return url;
      }
      return null;
    }
    const component = root.matches('z-cover') ? root : root.querySelector('z-cover');
    if (component) {
      const light = fromImage(component.querySelector('img'));
      if (light) return light;
      const shadow = component.shadowRoot;
      if (shadow) {
        for (const i of shadow.querySelectorAll('img')) {
          const url = fromImage(i);
          if (url) return url;
        }
      }
      return null;
    }
    return fromImage(root.querySelector('img'));
  }
  // One selected thumbnail per WebView tab, never persist a history or credentials.
  const selectedKey = '__bb_selected_cover_v04';
  function bookPath(href) { return new URL(href).pathname.replace(/\/+$/, ''); }
  function rememberCover(href, src) {
    try {
      sessionStorage.removeItem(selectedKey);
      if (src) sessionStorage.setItem(selectedKey, JSON.stringify({path:bookPath(href), src, time:Date.now()}));
    } catch (_) { /* storage may be disabled; detail page still works */ }
  }
  function selectedCover() {
    try {
      const item = JSON.parse(sessionStorage.getItem(selectedKey) || 'null');
      if (!item || item.path !== bookPath(location.href) || !Number.isFinite(item.time) || Date.now() - item.time > 900000 || Date.now() < item.time) return null;
      return safe(item.src, true);
    } catch (_) { return null; }
  }
  function el(tag, value) { const e = document.createElement(tag); if (value) e.textContent = value; return e; }
  function card(title, author, src, click, href) {
    const item = el('article'), pic = el(src ? 'img' : 'span');
    if (src) {
      pic.alt = 'Обложка: ' + title; pic.loading = 'lazy'; pic.decoding = 'async';
      pic.addEventListener('error', () => { const missing = el('span', 'Обложка недоступна'); missing.className = 'bb-no-cover'; pic.replaceWith(missing); }, {once:true});
      pic.src = src;
    } else { pic.className = 'bb-no-cover'; pic.textContent = 'Нет обложки'; }
    const info = el('div'), t = el('h2', title), a = el('p', author);
    const b = el(href ? 'a' : 'button', 'Скачать');
    if (href) { b.href = href; b.addEventListener('click', () => rememberCover(href, src)); } else { b.type = 'button'; b.addEventListener('click', click); }
    b.className = 'bb-download'; info.append(t, a, b); item.append(pic, info); return item;
  }
  let observer;
  const viewport = document.querySelector('meta[name="viewport"]');
  const previousViewport = viewport && viewport.getAttribute('content');
  let addedViewport = null;
  function restore() {
    if (observer) observer.disconnect();
    document.documentElement.classList.remove('bb-active');
    if (addedViewport) addedViewport.remove();
    if (viewport) { if (previousViewport === null) viewport.removeAttribute('content'); else viewport.setAttribute('content', previousViewport); }
    document.getElementById('bb-list')?.remove();
    document.getElementById('bb-style')?.remove();
  }
  if (document.getElementById('bb-list')) return 'compact';
  window.__bbRestore = restore;
  // Never suppress a page which has a visible authorization or other modal.
  if (Array.from(document.querySelectorAll('.modal')).some(x => getComputedStyle(x).display !== 'none' && x.getBoundingClientRect().height > 0)) return 'fallback:modal';
  const list = el('main'); list.id = 'bb-list'; list.setAttribute('aria-label', 'Книги');
  if (path.startsWith('/s/')) {
    // Search response captured 2026-12-01: light-DOM cards in #searchResultBox.
    const results = document.querySelector('#searchResultBox');
    if (!results) return 'fallback:search_layout';
    const cards = Array.from(results.querySelectorAll('z-bookcard'));
    if (!cards.length) return 'fallback:no_cards';
    let skipped = 0;
    for (const z of cards) {
      const title = text(z.querySelector('[slot="title"]'));
      const author = text(z.querySelector('[slot="author"]'));
      const src = cover(z), href = safe(z.getAttribute('href'), false);
      if (!title || !href) { skipped++; continue; }
      // Never use the captured download attribute; go to the real book page.
      const item = card(title, author || 'Автор не указан', src, null, href);
      if (z.getAttribute('deleted') !== '0') item.querySelector('.bb-download').textContent = 'Открыть';
      list.append(item);
    }
    if (!list.children.length) return 'fallback:no_valid_cards';
    if (skipped) list.append(el('p', 'Некоторые карточки не распознаны. Они доступны в обычном виде сайта.'));
    // Preserve site navigation for more results; keep only same-origin search links.
    const next = Array.from(document.querySelectorAll('a[href]')).find(a => {
      try { const u = new URL(a.href, location.href); return u.origin === location.origin && u.pathname === path && u.searchParams.has('page') && (a.textContent.trim().toLowerCase() === 'next page' || a.rel === 'next'); } catch (_) { return false; }
    });
    if (next) { const link = el('a', 'Следующая страница'); link.className = 'bb-download'; link.href = next.href; list.append(link); }
  } else if (path.startsWith('/book/')) {
    const info = document.querySelector('.details-book-info-container');
    const pic = document.querySelector('.details-book-cover-container');
    if (!info || !pic) return 'fallback:book_layout';
    const title = text(info.querySelector('.book-title')), author = text(info.querySelector('.authors'));
    const src = cover(pic) || selectedCover(), dl = info.querySelector('a.addDownloadedBook[href]');
    if (!title) return 'fallback:book_layout';
    if (!dl || dl.classList.contains('disabled') || dl.getAttribute('aria-disabled') === 'true') return 'fallback:download_unavailable';
    // Keep site handlers and notices intact: restore its layout before activating its actual link.
    list.append(card(title, author || 'Автор не указан', src, () => { restore(); dl.click(); }, null));
  } else return 'fallback';
  const style = el('style'); style.id = 'bb-style';
  style.textContent = `html.bb-active,html.bb-active body{background:#fff!important;color:#000!important;margin:0!important;padding:0!important;min-width:0!important;overflow-x:hidden!important;font-family:system-ui,sans-serif!important}
  html.bb-active body>:not(#bb-list){display:none!important} #bb-list{display:block!important;background:white!important;color:black!important;padding:8px!important;margin:0!important;width:auto!important}
  #bb-list *,#bb-list *::before,#bb-list *::after{box-sizing:border-box!important;animation:none!important;transition:none!important;text-shadow:none!important;box-shadow:none!important;background-image:none!important;font-family:system-ui,sans-serif!important;color:#000!important}
  #bb-list article{display:flex!important;align-items:flex-start!important;gap:12px!important;padding:14px 0!important;border-bottom:1px solid #000!important;margin:0!important;min-height:145px!important}
  #bb-list article>img,#bb-list .bb-no-cover{width:clamp(85px,31vw,150px)!important;height:auto!important;aspect-ratio:2/3;object-fit:contain!important;flex-shrink:0!important;background:white!important;border:1px solid #bbb!important}
  #bb-list .bb-no-cover{display:flex!important;align-items:center!important;justify-content:center!important;text-align:center!important;font-size:14px!important;padding:4px!important}\n  #bb-list article>div{flex:1!important;min-width:0!important} #bb-list h2{font-size:20px!important;font-weight:700!important;line-height:1.28!important;margin:0 0 8px!important;overflow-wrap:anywhere!important}
  #bb-list p{font-size:18px!important;line-height:1.25!important;margin:0 0 10px!important;overflow-wrap:anywhere!important} #bb-list .bb-download{display:flex!important;align-items:center!important;justify-content:center!important;min-height:48px!important;padding:8px!important;width:100%!important;border:2px solid #000!important;border-radius:0!important;background:#fff!important;text-decoration:none!important;font-size:19px!important;font-weight:700!important;cursor:pointer!important}`;
  if (viewport) viewport.setAttribute('content','width=device-width, initial-scale=1');
  else { addedViewport = el('meta'); addedViewport.name='viewport'; addedViewport.content='width=device-width, initial-scale=1'; document.head.append(addedViewport); }
  document.head.append(style); document.body.append(list); document.documentElement.classList.add('bb-active');
  // A later site dialog may carry a quota/login notice. Restore the ordinary page on change.
  observer = new MutationObserver(records => {
    if (records.some(r => r.target.classList.contains('show') || r.target.classList.contains('in') || r.target.style.display === 'block')) restore();
  });
  document.querySelectorAll('.modal').forEach(m => observer.observe(m, {attributes:true,attributeFilter:['class','style']}));
  window.scrollTo(0,0); return 'compact';
})();
