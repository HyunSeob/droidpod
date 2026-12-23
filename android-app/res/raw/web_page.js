(function (a) {
  // Runs inside a page of phone_web (WebPages.java) and answers with a JSON string.
  // a.op: size | read | results | tap {text, confirm} | type {field, text}
  var PRESS = {link: 1, button: 1, box: 1};
  // Words are all a page gives to go by. English and the languages of the app, and Hebrew.
  var SECRET = /passw(or)?d|\bcv[vc]2?\b|card.?num|\botp\b|one.?time.?(code|pass)|verification.?code|\bpin\b|contrase[ñn]a|n[úu]mero de (la )?tarjeta|c[óo]digo de verificaci[óo]n|비밀번호|카드 ?번호|인증 ?(번호|코드)|密码|卡号|验证码|安全码|סיסמ|מספר כרטיס|אשראי|קוד אימות/i;
  var RISK = new RegExp('\\b(send|submit|buy|pay|purchase|order|checkout|delete|remove|post|publish|confirm|subscribe|sign ?up|book|reserve|transfer|donate|add to (cart|bag|basket)' +
    '|enviar|comprar|pagar|pedir|pedido|eliminar|borrar|publicar|confirmar|suscribir(se|me)?|reservar|transferir|donar|registrarse|a[ñn]adir al carrito|agregar al carrito)\\b' +
    '|보내기|전송|구매|결제|주문|삭제|게시|구독|예약|이체|송금|장바구니|가입|发送|提交|购买|支付|付款|下单|订购|删除|发布|订阅|预订|预约|转账|购物车|注册' +
    '|שלח|שליחה|קנה|קני|רכוש|רכיש|שלם|תשלום|הזמנ|הזמן עכשיו|לסל|מחק|הרשמ', 'i');
  var SEARCH = /search|query|^q$|buscar|b[úu]squeda|검색|搜索|搜尋|חיפוש|חפש/i;
  function sq(s) { return String(s == null ? '' : s).replace(/[\u200b-\u200f\u202a-\u202e\u2066-\u2069\u00ad\ufeff]/g, '').replace(/\s+/g, ' ').trim(); }
  function norm(s) { return sq(s).toLowerCase().replace(/[\u0591-\u05c7"'״׳`’“”.,:;!?()\[\]{}|·•–—_\-\/\\▸✎▾‹›*]+/g, ' ').replace(/\s+/g, ' ').trim(); }
  function words(n) {
    var img = n.querySelector && n.querySelector('img[alt]');
    return sq(n.innerText || n.getAttribute('aria-label') || n.title || n.value || (img && img.alt) || '');
  }
  function named(n) { return sq((n.labels && n.labels[0] ? words(n.labels[0]) : '') || n.getAttribute('aria-label') || n.placeholder || n.name || n.id || '').slice(0, 90); }
  function secret(n) { return n.type === 'password' || /password|cc-|one-time/.test(n.autocomplete || '') || SECRET.test([named(n), n.name, n.id].join(' ')); }

  // The page as lines of text. ▸ can be tapped, ✎ takes text, ▾ is a list to choose from,
  // ‹words› is a link inside a sentence. Menus and the footer are kept apart.
  function scan() {
    var items = [], main = [], menu = [], line = '', solid = false, inMenu = 0;
    function flush() {
      var t = sq(line), to = inMenu ? menu : main;
      if (t && !solid) t = '▸ ' + t.replace(/›\s*‹/g, ' ▸ ').replace(/[‹›]/g, '');
      if (t && t !== to[to.length - 1]) to.push(t.slice(0, 600));
      line = ''; solid = false;
    }
    function put(s) { if (/[^\s|·•,\-–]/.test(s)) solid = true; line += s; }
    function own(s) { flush(); solid = true; line = s; flush(); }
    function walk(n, win) {
      if (n.nodeType === 3) { put(n.data.replace(/[‹›]/g, '')); return; }
      if (n.nodeType !== 1 || /^(SCRIPT|STYLE|NOSCRIPT|SVG|TEMPLATE|HEAD|OBJECT|VIDEO|AUDIO|CANVAS)$/i.test(n.tagName)) return;
      var st = win.getComputedStyle(n);
      if (st.display === 'none' || st.visibility === 'hidden') return;
      if (n.tagName === 'IFRAME') {
        try { if (n.contentDocument && n.contentDocument.body && n.offsetHeight > 40) { flush(); walk(n.contentDocument.body, n.contentWindow); flush(); } } catch (e) { }
        return;
      }
      var apart = n.matches('nav,footer,[role=navigation],[role=contentinfo]');
      if (apart) { flush(); inMenu++; }
      visit(n, win, st);
      if (apart) { flush(); inMenu--; }
    }
    function visit(n, win, st) {
      var block = /^(block|flex|grid|table|list-item|table-row)/.test(st.display);
      if (block) flush();
      if (n.tagName === 'SELECT') {
        items.push({e: n, t: named(n), k: 'select'});
        own('▾ ' + named(n) + ': ' + [].slice.call(n.options, 0, 40).map(function (o) { return (o.selected ? '*' : '') + sq(o.text); }).join(' / '));
        return;
      }
      if ((n.tagName === 'INPUT' && !/^(hidden|submit|button|checkbox|radio|image|reset|file)$/.test(n.type)) || n.tagName === 'TEXTAREA' || (n.isContentEditable && n.getAttribute('role') === 'textbox')) {
        items.push({e: n, t: named(n), k: 'field', secret: secret(n)});
        own('✎ ' + named(n) + (n.value && !secret(n) ? ' = ' + sq(n.value).slice(0, 80) : ''));
        return;
      }
      var box = n.tagName === 'INPUT' && /^(checkbox|radio)$/.test(n.type);
      var press = box || n.matches('a[href],button,input,summary,[onclick],[role=button],[role=tab],[role=option],[role=link],[role=menuitem],[role=checkbox],[role=switch],[role=radio]')
        || (st.cursor === 'pointer' && n.parentElement && win.getComputedStyle(n.parentElement).cursor !== 'pointer');
      if (press) {
        var t = box ? named(n) : words(n);
        if (t && t.length < 260 && !n.querySelector('input:not([type=hidden]),select,textarea')) {
          items.push({e: n, t: t, k: n.matches('a[href]') && /^https?:/.test(n.href) && !/^#/.test(n.getAttribute('href')) ? 'link' : box ? 'box' : 'button'});
          var on = box ? (n.checked ? ' [ON]' : ' [OFF]') : /^(true|page|date)$/.test(n.getAttribute('aria-selected') || n.getAttribute('aria-current') || n.getAttribute('aria-pressed') || '') ? ' [selected]' : '';
          line += '‹' + t + on + '›';
          if (block) flush();
          return;
        }
      }
      var kids = n.shadowRoot ? n.shadowRoot.childNodes : n.childNodes;
      for (var i = 0; i < kids.length; i++) walk(kids[i], win);
      if (n.tagName === 'BR' || block) flush(); else if (/^(TD|TH)$/.test(n.tagName)) line += ' | ';
    }
    if (document.body) walk(document.body, window);
    flush();
    var text = main.join('\n'), left = 0;
    if (text.length < 1500) text = main.concat(menu).join('\n'); else left = menu.length;
    return {items: items, text: text, left: left};
  }

  // What the site itself states for search engines (schema.org): prices, hours, ingredients, dates.
  function facts() {
    var out = [], size = 0;
    function one(v) { return Array.isArray(v) ? v[0] : v; }
    function str(v) { v = one(v); return sq(v && typeof v === 'object' ? v.name || v['@id'] || '' : v); }
    function plain(s) { var d = new DOMParser().parseFromString(s.replace(/</g, '&lt;'), 'text/html'); return sq(d.documentElement.textContent); }
    function add(parts) { var l = plain(parts.filter(Boolean).join(' | ')).slice(0, 700); if (l && size < 1500 && out.indexOf(l) < 0) { out.push(l); size += l.length; } }
    function place(x) { x = one(x) || {}; var p = one(x.address) || x; return typeof p === 'string' ? sq(p) : [str(x.name), str(p.streetAddress), str(p.addressLocality)].filter(function (v) { return v && v !== 'null'; }).join(', '); }
    function hours(x) {
      var h = x.openingHoursSpecification;
      if (h) return [].concat(h).slice(0, 8).map(function (o) { return [].concat(o.dayOfWeek || []).map(function (d) { return String(d && d['@id'] || d).replace(/.*\//, '').slice(0, 3); }).join(',') + ' ' + sq(o.opens) + '-' + sq(o.closes); }).join('; ');
      return [].concat(x.openingHours || []).join('; ');
    }
    function visit(x, depth) {
      if (!x || typeof x !== 'object' || depth > 5) return;
      if (Array.isArray(x)) { x.slice(0, 40).forEach(function (y) { visit(y, depth + 1); }); return; }
      var t = [].concat(x['@type'] || []).join(' '), o = one(x.offers);
      if (/Product/.test(t)) {
        o = o || {}; var ps = one(o.priceSpecification) || {}, p = o.price || o.lowPrice || ps.price;
        if (p) add(['product: ' + str(x.name), 'price ' + p + ' ' + sq(o.priceCurrency || ps.priceCurrency), String(o.availability || '').replace(/.*\//, ''), x.aggregateRating && 'rating ' + x.aggregateRating.ratingValue]);
      } else if (/Recipe/.test(t)) {
        add(['recipe: ' + str(x.name), x.recipeYield && 'serves ' + str(x.recipeYield), x.totalTime && 'time ' + sq(x.totalTime).replace(/^PT?/, '').toLowerCase()]);
        if (x.recipeIngredient) add(['ingredients: ' + [].concat(x.recipeIngredient).map(sq).join('; ')]);
      } else if (/Event/.test(t)) add(['event: ' + str(x.name), sq(x.startDate), place(x.location), o && o.price && 'price ' + o.price + ' ' + sq(o.priceCurrency)]);
      else if (/Article|NewsArticle|BlogPosting/.test(t)) add(['article: ' + sq(x.headline), sq(x.datePublished).slice(0, 16), str(x.author)]);
      else if (x.address && (x.telephone || x.openingHours || x.openingHoursSpecification)) add(['place: ' + str(x.name), place(x), sq(x.telephone), hours(x)]);
      ['@graph', 'mainEntity', 'itemListElement', 'item', 'subEvent'].forEach(function (k) { if (x[k]) visit(x[k], depth + 1); });
    }
    [].forEach.call(document.querySelectorAll('script[type="application/ld+json"]'), function (s) { try { visit(JSON.parse(s.textContent), 0); } catch (e) { } });
    return out.join('\n');
  }

  function best(items, text, kinds) {
    var w = norm(text), c = [];
    items.forEach(function (x, i) {
      if (!kinds[x.k]) return;
      var l = norm(x.t), s = -1;
      if (!w) return;
      if (l === w) s = 0;
      else if (l.indexOf(w) === 0) s = 100 + l.length / 100;
      else if ((' ' + l + ' ').indexOf(' ' + w) >= 0 && (w.length > 11 || w.length * 3 > l.length)) s = 200 + l.length / 100;
      else if (l.length > 8 && l.length * 2 > w.length && w.indexOf(l) >= 0) s = 300 - l.length / 100;
      if (s >= 0) c.push([s, i]);
    });
    c.sort(function (p, q) { return p[0] - q[0] || p[1] - q[1]; });
    return c.length ? items[c[0][1]] : null;
  }
  function fire(e, names) { names.forEach(function (n) { e.dispatchEvent(new Event(n, {bubbles: true})); }); }
  function done(o) { return JSON.stringify(o); }

  if (a.op === 'size') {
    var b = document.body, short = b && b.innerText.length < 400;
    var loading = !b || document.readyState !== 'complete';
    return done({n: !b || document.readyState === 'loading' ? -1 : scan().text.length, loading: loading, checking: /^just a moment/i.test(document.title) || !!(short && /_cf_chl_opt/.test(document.documentElement.innerHTML))});
  }
  if (a.op === 'results') { // a search engine's page as a short list
    var seen = {}, R = [];
    [].forEach.call(document.querySelectorAll('a[href] h2, a[href] h3, a[href] [role=heading], li.b_algo h2 a'), function (h) {
      var l = h.closest('a[href]');
      if (!l || !/^https?:/.test(l.href) || seen[l.href] || (/(^|\.)google\./.test(l.hostname) && !/^\/(url|goto)/.test(l.pathname))) return;
      seen[l.href] = 1;
      var u = l.href, box = l;
      if (/^\/url/.test(l.pathname)) try { u = new URL(u).searchParams.get('q') || new URL(u).searchParams.get('url') || u; } catch (e) { }
      for (var i = 0; i < 7 && box.parentElement && box.parentElement.querySelectorAll('h2,h3,[role=heading]').length <= 1; i++) box = box.parentElement;
      R.push({title: words(h).slice(0, 140), url: u, text: sq(box.innerText).slice(0, 320)});
    });
    return done({results: R.slice(0, 8), text: scan().text.slice(0, 1200)});
  }
  var s = scan();
  if (a.op === 'read') return done({url: location.href, title: sq(document.title), text: s.text, facts: facts(), left: s.left, login: s.items.some(function (x) { return x.secret && x.e.type === 'password' && x.e.offsetHeight > 0; })});
  if (a.op === 'tap') {
    var x = best(s.items, a.text, PRESS);
    if (!x) return done({error: 'no_match'});
    var paying = s.items.some(function (q) { return q.k === 'field' && q.secret && q.e.type !== 'password'; });
    if (!a.confirm && (paying || (x.k !== 'link' && RISK.test(x.t.split(' ').slice(0, 6).join(' '))))) return done({error: 'confirm_required', what: x.t.slice(0, 120)});
    if (x.k === 'link') x.e.target = '_self';
    x.e.scrollIntoView({block: 'center'}); x.e.click();
    return done({ok: true, tapped: x.t.slice(0, 120)});
  }
  if (a.op === 'type') {
    var fields = s.items.filter(function (q) { return q.k === 'field' || q.k === 'select'; });
    var f = best(fields, a.field || '', {field: 1, select: 1});
    if (!f && !a.field && fields.length === 1) f = fields[0];
    if (!f) return done({error: 'no_match', fields: fields.slice(0, 12).map(function (q) { return q.t; })});
    if (f.secret) return done({error: 'owner_only'});
    // Enter in a search box searches; anywhere else it can send a message or an order.
    var finds = f.e.type === 'search' || f.e.getAttribute('role') === 'searchbox' || [f.t, f.e.name, f.e.id, f.e.form && f.e.form.getAttribute('role')].some(function (v) { return SEARCH.test(v || ''); });
    if (a.submit && !a.confirm && !finds) return done({error: 'confirm_required', what: f.t});
    var e = f.e;
    if (f.k === 'select') {
      var w = norm(a.text), os = [].slice.call(e.options);
      var p = os.filter(function (o) { return norm(o.text) === w; })[0] || os.filter(function (o) { return w && norm(o.text).indexOf(w) >= 0; })[0];
      if (!p) return done({error: 'no_match', fields: os.slice(0, 40).map(function (o) { return sq(o.text); })});
      e.value = p.value; fire(e, ['input', 'change']);
      return done({ok: true, field: f.t});
    }
    e.scrollIntoView({block: 'center'}); e.focus();
    if (e.isContentEditable) { document.execCommand('selectAll'); document.execCommand('insertText', false, a.text); }
    else {
      var d = Object.getOwnPropertyDescriptor(e.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value');
      d.set.call(e, a.text);
      e.dispatchEvent(new InputEvent('input', {bubbles: true, data: a.text, inputType: 'insertText'})); fire(e, ['change']);
    }
    return done({ok: true, field: f.t});
  }
  return done({error: 'invalid_args'});
})
