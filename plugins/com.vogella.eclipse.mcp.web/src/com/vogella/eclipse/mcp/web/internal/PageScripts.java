package com.vogella.eclipse.mcp.web.internal;

import com.vogella.eclipse.mcp.core.json.Json;

/**
 * The JavaScript the web tools run in the page.
 * <p>
 * The snapshot keeps every element it listed in {@code window.__mcpRefs}, a map from ref to element, and gives an
 * element the same ref in every snapshot of a document through the weak map {@code window.__mcpIds}. Numbering
 * starts at a number {@link WebBrowser#reserveRefs} set aside for the snapshot before it ran, enough for every element
 * of the page and 200 more, so a ref is not reused for another element, not even after a navigation or a snapshot
 * that failed half way, unless the page grew by more than those 200 elements before that snapshot: an old ref either
 * still names its element or is refused. The page's DOM
 * is never changed.
 */
final class PageScripts {

	private PageScripts() {
	}

	/** What a role, a name and a hidden element are, shared so that an element is found by exactly what the snapshot prints. */
	private static final String ELEMENTS = """
			  const clean = s => (s || '').replace(/\\s+/g, ' ').trim();
			  const cut = s => s.length > 120 ? s.slice(0, 117) + '...' : s;
			  const quote = s => JSON.stringify(cut(s));
			  const NAME_FROM_CONTENT = new Set(['button', 'link', 'heading', 'tab', 'menuitem', 'option', 'cell',
			      'columnheader', 'rowheader', 'checkbox', 'radio', 'switch', 'treeitem', 'listitem', 'label', 'summary',
			      'menuitemcheckbox', 'menuitemradio']);
			  const LEAF = new Set(['button', 'link', 'textbox', 'searchbox', 'combobox', 'checkbox', 'radio', 'switch',
			      'slider', 'spinbutton', 'option', 'img', 'heading', 'menuitem', 'menuitemcheckbox', 'menuitemradio', 'tab']);
			  // what a person can act on inside a button or tab that holds more than its label, as a pane header does
			  const CONTROLS = ['input', 'button', 'select', 'textarea', 'a[href]', ...['button', 'link', 'menu', 'menuitem',
			      'menuitemcheckbox', 'menuitemradio', 'toolbar', 'tab', 'checkbox', 'radio', 'switch', 'textbox', 'combobox',
			      'listbox', 'tree', 'dialog'].map(r => '[role="' + r + '"]')].join(',');
			  const holdsControls = root => !!root.querySelector(CONTROLS)
			      || [...root.querySelectorAll('*')].some(e => e.shadowRoot && holdsControls(e.shadowRoot));
			  // the matches in the document, then those in its open shadow roots, each tree matched on its own as CSS does
			  const queryAll = selector => {
			    const all = [];
			    const collect = root => {
			      all.push(...root.querySelectorAll(selector));
			      for (const el of root.querySelectorAll('*')) if (el.shadowRoot) collect(el.shadowRoot);
			    };
			    collect(document);
			    return all;
			  };
			  const TAGS = {A: 'link', BUTTON: 'button', SELECT: 'combobox', TEXTAREA: 'textbox', OPTION: 'option',
			      IMG: 'img', NAV: 'navigation', MAIN: 'main', HEADER: 'banner', FOOTER: 'contentinfo', ASIDE: 'complementary',
			      FORM: 'form', TABLE: 'table', TR: 'row', TH: 'columnheader', TD: 'cell', UL: 'list', OL: 'list',
			      LI: 'listitem', DIALOG: 'dialog', SUMMARY: 'button', DETAILS: 'group', P: 'paragraph', LABEL: 'label',
			      H1: 'heading', H2: 'heading', H3: 'heading', H4: 'heading', H5: 'heading', H6: 'heading',
			      FIELDSET: 'group', LEGEND: 'legend', IFRAME: 'iframe', PROGRESS: 'progressbar', SECTION: 'region',
			      ARTICLE: 'article', HR: 'separator', CODE: 'code', PRE: 'code'};
			  const INPUTS = {button: 'button', submit: 'button', reset: 'button', image: 'button', checkbox: 'checkbox',
			      radio: 'radio', range: 'slider', number: 'spinbutton', search: 'searchbox', file: 'button', hidden: null};
			  const roleOf = el => {
			    const explicit = el.getAttribute('role');
			    if (explicit) return explicit.split(' ')[0];
			    if (el.tagName === 'A') return el.hasAttribute('href') ? 'link' : null;
			    if (el.tagName === 'INPUT') {
			      const type = (el.getAttribute('type') || 'text').toLowerCase();
			      return type in INPUTS ? INPUTS[type] : 'textbox';
			    }
			    if (el.tagName === 'SELECT' && (el.multiple || el.size > 1)) return 'listbox';
			    if (el.tagName === 'IMG' && el.getAttribute('alt') === '') return null;
			    if (el.isContentEditable && (!el.parentElement || !el.parentElement.isContentEditable)) return 'textbox';
			    return TAGS[el.tagName] || null;
			  };
			  const hidden = el => {
			    if (el.hidden || el.getAttribute('aria-hidden') === 'true') return true;
			    const style = getComputedStyle(el);
			    if (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse') return true;
			    // also what is not rendered for a reason of an ancestor, such as the content of a closed <details>
			    // or of content-visibility: hidden, which the element's own style does not show
			    return typeof el.checkVisibility === 'function' && !el.checkVisibility() && style.display !== 'contents';
			  };
			  const textOf = el => clean(el.innerText !== undefined ? el.innerText : el.textContent);
			  const nameOf = (el, role) => {
			    const label = el.getAttribute('aria-label');
			    if (label && clean(label)) return clean(label);
			    const by = el.getAttribute('aria-labelledby');
			    if (by) {
			      const text = by.split(/\\s+/).map(id => el.getRootNode().getElementById?.(id)).filter(Boolean)
			          .map(textOf).join(' ');
			      if (clean(text)) return clean(text);
			    }
			    if (el.labels && el.labels.length) {
			      const text = Array.from(el.labels).map(textOf).join(' ');
			      if (clean(text)) return clean(text);
			    }
			    if (el.tagName === 'IMG' || (el.tagName === 'INPUT' && el.type === 'image')) return clean(el.getAttribute('alt'));
			    if (el.tagName === 'INPUT' && ['button', 'submit', 'reset'].includes(el.type))
			      return clean(el.value) || (el.type === 'submit' ? 'Submit' : el.type === 'reset' ? 'Reset' : '');
			    if (NAME_FROM_CONTENT.has(role)) {
			      const text = textOf(el);
			      if (text) return text;
			    }
			    return clean(el.getAttribute('placeholder')) || clean(el.getAttribute('title'));
			  };
			""";

	/**
	 * Finds elements the way every tool addresses them: a ref, a CSS selector, or the role and name the snapshot prints,
	 * of visible elements only and with open shadow roots searched too, where a selector then names the part to search.
	 */
	private static final String FIND = ELEMENTS + """
			  const findAll = (selector, role, name) => {
			    let all = null;
			    if (selector) {
			      try { all = queryAll(selector); }
			      catch (e) { return {error: JSON.stringify(selector) + ' is not a valid CSS selector.', invalid: true}; }
			      if (!role) return {all, error: all.length ? null : 'No element matches ' + selector};
			      if (!all.length) return {all, error: 'No element matches ' + selector};
			    }
			    const wanted = role.toLowerCase(), wantedName = name ? clean(name) : null;
			    const found = new Set(), names = new Set();
			    const collect = root => {
			      for (const el of root.querySelectorAll('*')) {
			        if ((roleOf(el) || '').toLowerCase() === wanted && !hidden(el) && !el.closest('[aria-hidden="true"]')) {
			          const own = wantedName === null ? '' : nameOf(el, roleOf(el));
			          if (wantedName === null || own === wantedName || cut(own) === wantedName) found.add(el);
			          else if (own) names.add(cut(own));
			        }
			        if (el.shadowRoot) collect(el.shadowRoot);
			      }
			    };
			    for (const root of all || [document]) {
			      if (root.shadowRoot) collect(root.shadowRoot);
			      collect(root);
			    }
			    const what = role + (wantedName === null ? '' : ' ' + JSON.stringify(wantedName));
			    const listed = [...names].slice(0, 10);
			    return {all: [...found], what, error: found.size ? null : 'No visible ' + what + (selector ? ' in ' + selector : '')
			        + (listed.length ? '. Others with that role: ' + JSON.stringify(listed) + (names.size > 10 ? ' and ' + (names.size - 10) + ' more' : '') : '')};
			  };
			  const find = (ref, selector, role, name) => {
			    if (ref) {
			      const el = window.__mcpRefs && window.__mcpRefs.get(ref);
			      if (!el) return {error: 'No element ' + ref + ' in the last eclipse_web_snapshot of this page: it is gone, hidden, or the page navigated since. Take a new snapshot.'};
			      if (!el.isConnected) return {error: 'Element ' + ref + ' was removed from the page since the snapshot; take a new snapshot.'};
			      return {el, matches: 1};
			    }
			    const {all, what, error} = findAll(selector, role, name);
			    if (error) return {error};
			    if (role && all.length > 1) return {error: all.length + ' visible elements are a ' + what
			        + (selector ? ' in ' + selector : '') + '. Pass the ref of the one you mean, or a selector for the part of the page it is in.'};
			    return {el: all[0], matches: all.length};
			  };
			""";

	private static final String SNAPSHOT = """
			(rootSelector, maxNodes, firstRef) => {
			  const refs = window.__mcpRefs || (window.__mcpRefs = new Map());
			  window.__mcpNext = Math.max(window.__mcpNext || 0, firstRef - 1);
			  for (const [ref, el] of refs) if (!el.isConnected) refs.delete(ref);
			  const ids = window.__mcpIds || (window.__mcpIds = new WeakMap());
			  const lines = [];
			  let total = 0;
			""" + ELEMENTS + """
			  const describe = (el, role, depth) => {
			    let ref = ids.get(el);
			    if (!ref) {
			      window.__mcpNext++;
			      ref = 'e' + window.__mcpNext;
			      ids.set(el, ref);
			    }
			    refs.set(ref, el);
			    let line = '  '.repeat(depth) + '- ' + role;
			    const name = nameOf(el, role);
			    if (name) line += ' ' + quote(name);
			    if (role === 'heading') {
			      const level = el.getAttribute('aria-level') || (/^H[1-6]$/.test(el.tagName) ? el.tagName[1] : null);
			      if (level) line += ' [level=' + level + ']';
			    }
			    if (el.disabled || el.getAttribute('aria-disabled') === 'true') line += ' [disabled]';
			    if (el.type === 'checkbox' || el.type === 'radio') { if (el.checked) line += ' [checked]'; }
			    else if (el.getAttribute('aria-checked') === 'true') line += ' [checked]';
			    const expanded = el.getAttribute('aria-expanded');
			    if (expanded) line += ' [expanded=' + expanded + ']';
			    if (el.tagName === 'DETAILS') line += ' [expanded=' + el.open + ']';
			    if (el.selected || el.getAttribute('aria-selected') === 'true') line += ' [selected]';
			    if (el.required) line += ' [required]';
			    line += ' [ref=' + ref + ']';
			    if (role === 'link' && el.getAttribute('href')) line += ' -> ' + cut(el.getAttribute('href'));
			    if ((role === 'textbox' || role === 'searchbox' || role === 'spinbutton' || role === 'slider')) {
			      const value = el.isContentEditable ? textOf(el) : el.value;
			      if (value) line += ': ' + quote(el.type === 'password' ? '*'.repeat(value.length) : value);
			    }
			    if (role === 'combobox' && el.tagName === 'SELECT') {
			      const chosen = el.selectedOptions && el.selectedOptions[0];
			      if (chosen) line += ': ' + quote(clean(chosen.textContent));
			    }
			    return line;
			  };
			  const emit = line => { total++; if (lines.length < maxNodes) lines.push(line); };
			  // past maxResults an element is only counted: no line, and no ref, which costs the most
			  const emitElement = (el, role, depth) => { if (lines.length < maxNodes) emit(describe(el, role, depth)); else total++; };
			  const walk = (node, depth) => {
			    let text = '';
			    const flush = () => {
			      const t = clean(text);
			      if (t) emit('  '.repeat(depth) + '- text: ' + quote(t));
			      text = '';
			    };
			    const children = node.shadowRoot ? [...node.shadowRoot.childNodes, ...node.childNodes] : node.childNodes;
			    for (const child of children) {
			      if (child.nodeType === Node.TEXT_NODE) { text += ' ' + child.textContent; continue; }
			      if (child.nodeType !== Node.ELEMENT_NODE) continue;
			      if (['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'svg'].includes(child.tagName) || hidden(child)) continue;
			      if (child.tagName === 'BR') { text += ' '; continue; }
			      const role = roleOf(child);
			      if (role === 'presentation' || role === 'none' || role === null) {
			        const inline = getComputedStyle(child).display.startsWith('inline');
			        if (inline && !child.children.length && !child.shadowRoot) { text += ' ' + child.textContent; continue; }
			        flush();
			        walk(child, depth);
			        continue;
			      }
			      flush();
			      emitElement(child, role, depth);
			      if (role === 'combobox' && child.tagName === 'SELECT') continue;
			      if (!LEAF.has(role) || holdsControls(child)) {
			        if (NAME_FROM_CONTENT.has(role)) walkElements(child, depth + 1);
			        else walk(child, depth + 1);
			      }
			    }
			    flush();
			  };
			  const walkElements = (node, depth) => {
			    // a web component inside a button, cell or list item renders its shadow tree, not its light children
			    // and a slot renders the light children assigned to it
			    const children = node.shadowRoot ? node.shadowRoot.children
			        : node.tagName === 'SLOT' ? node.assignedElements({flatten: true}) : node.children;
			    for (const child of children) {
			      if (hidden(child)) continue;
			      const role = roleOf(child);
			      if (role && role !== 'presentation' && role !== 'none' && role !== 'label') {
			        emitElement(child, role, depth);
			        if (!LEAF.has(role) || holdsControls(child)) walkElements(child, depth + 1);
			      } else {
			        walkElements(child, depth);
			      }
			    }
			  };
			  const root = rootSelector ? queryAll(rootSelector)[0] : document.body;
			  if (!root) throw new Error('No element matches ' + rootSelector);
			  if (root !== document.body && hidden(root)) throw new Error(rootSelector + ' is hidden, so a user sees nothing of it.');
			  walk(root, 0);
			  return JSON.stringify({snapshot: lines.join('\\n'), total, truncated: total > lines.length,
			      nextRef: window.__mcpNext + 1});
			}""";

	/** Where the centre of an element is now, and what a press there would hit instead of it. */
	private static final String HIT = """
			  const describe = e => e ? e.tagName.toLowerCase() + (e.id ? '#' + e.id : '') +
			      (e.className && typeof e.className === 'string' ? '.' + e.className.trim().split(/\\s+/).join('.') : '') : null;
			  const hit = el => {
			    const box = el.getBoundingClientRect();
			    const x = box.left + box.width / 2, y = box.top + box.height / 2;
			    // inside a shadow root the document only reports the host, which would read as covering its own content
			    const root = el.getRootNode();
			    const top = (root.elementFromPoint ? root : document).elementFromPoint(x, y);
			    // an ancestor there covers it too: the target is not hit there (pointer-events: none, clipped), so the
			    // ancestor's handlers would run instead; only the target, its content and its labels take the click
			    let cover = top && top !== el && !el.contains(top) &&
			        !(el.labels && Array.from(el.labels).some(l => l.contains(top))) ? top : null;
			    if (!cover && root !== document) {
			      // the shadow root hit-tests only its own tree; an overlay of the document above it shows in the
			      // document's hit test as something other than the host the target lives in
			      let host = el;
			      while (host.getRootNode() !== document && host.getRootNode().host) host = host.getRootNode().host;
			      const outer = document.elementFromPoint(x, y);
			      if (outer && outer !== host && !host.contains(outer)) cover = outer;
			    }
			    let outside = x < 0 || y < 0 || x >= innerWidth || y >= innerHeight;
			    // not covered but cut off, by a container it lies outside of
			    for (let e = el; cover && !outside && (e = e.assignedSlot || e.parentElement || e.getRootNode().host); ) {
			      if (e === document.body || e === document.documentElement) break;
			      const edge = e.getBoundingClientRect(), style = getComputedStyle(e);
			      outside = style.overflowX !== 'visible' && (x < edge.left || x > edge.right)
			          || style.overflowY !== 'visible' && (y < edge.top || y > edge.bottom);
			    }
			    return {x, y, box, cover: describe(cover), outside};
			  };
			""";

	/** Where the located element is once the pointer is over it, since a page can move or cover it on hover. */
	static final String AIM = """
			(() => {
			""" + HIT + """
			  const el = window.__mcpTarget;
			  if (!el || !el.isConnected) return JSON.stringify({gone: true});
			  const {x, y, cover, outside} = hit(el);
			  return JSON.stringify({x, y, coveredBy: cover, outside});
			})()""";

	/** Notes which elements the next press and click arrive at, before any listener of the page can change it. */
	static final String WATCH_PRESS = """
			(() => {
			""" + HIT + """
			  const el = window.__mcpTarget, seen = {};
			  const mine = e => e.composedPath().includes(el) || !!(el.labels && Array.from(el.labels).some(l => e.composedPath().includes(l)));
			  const note = e => { if (!(e.type in seen)) { seen[e.type] = mine(e); if (!seen[e.type]) seen.other = describe(e.composedPath()[0]); } };
			  for (const type of ['mousedown', 'mouseup', 'click']) window.addEventListener(type, note, true);
			  window.__mcpPress = () => {
			    for (const type of ['mousedown', 'mouseup', 'click']) window.removeEventListener(type, note, true);
			    window.__mcpPress = null;
			    return JSON.stringify(seen);
			  };
			})()""";

	/** What {@link #WATCH_PRESS} noted, or an empty object when the page changed since. */
	static final String PRESS_SEEN = "window.__mcpPress ? window.__mcpPress() : '{}'";

	/**
	 * Finds the element a tool addresses, scrolls it into view and answers where its centre is and what is on top of
	 * it there, so a click lands on what the snapshot showed or is refused.
	 */
	private static final String LOCATE = """
			(ref, selector, role, name, attached) => {
			""" + FIND + HIT + """
			  const reveal = (el, centre) => {
			    // only what a person can scroll: scrollIntoView also moves containers with overflow hidden, which an
			    // application such as VS Code either never puts back or resets at once, away from the point just found
			    const shift = (start, end, from, to) => {
			      const inside = start >= from && end <= to;
			      const middle = (start + end) / 2;
			      if (!centre && (inside || end - start > to - from && middle > from && middle < to)) return 0;
			      return middle - (from + to) / 2;
			    };
			    const page = document.scrollingElement || document.documentElement;
			    for (let e = el; e; ) {
			      e = e.assignedSlot || e.parentElement || (e.getRootNode().host ?? null);
			      if (!e || e === page || e === document.body) break;
			      const style = getComputedStyle(e);
			      const scrolls = v => v === 'auto' || v === 'scroll';
			      const down = scrolls(style.overflowY) && e.scrollHeight > e.clientHeight;
			      const across = scrolls(style.overflowX) && e.scrollWidth > e.clientWidth;
			      if (!down && !across) continue;
			      const outer = e.getBoundingClientRect(), box = el.getBoundingClientRect();
			      const top = outer.top + e.clientTop, left = outer.left + e.clientLeft;
			      e.scrollBy({top: down ? shift(box.top, box.bottom, top, top + e.clientHeight) : 0,
			          left: across ? shift(box.left, box.right, left, left + e.clientWidth) : 0, behavior: 'instant'});
			    }
			    const clipped = [document.documentElement, document.body].some(e => e && ['hidden', 'clip'].includes(getComputedStyle(e).overflowY));
			    if (clipped) return;
			    const box = el.getBoundingClientRect();
			    window.scrollBy({top: shift(box.top, box.bottom, 0, innerHeight), left: shift(box.left, box.right, 0, innerWidth), behavior: 'instant'});
			  };
			  const {el, matches, error} = find(ref, selector, role, name);
			  if (error) return JSON.stringify({error});
			  const show = centre => { reveal(el, centre); return hit(el); };
			  let at = show(false);
			  // what is in view can still lie under a sticky header, which the middle of its scroller avoids
			  if (at.cover || at.outside) at = show(true);
			  if (at.outside && !attached) { el.scrollIntoView({block: 'nearest', inline: 'nearest', behavior: 'instant'}); at = hit(el); }
			  const {x, y, box, cover, outside} = at;
			  window.__mcpTarget = el;
			  return JSON.stringify({x, y, width: box.width, height: box.height, scrollX: window.scrollX,
			      scrollY: window.scrollY, tag: el.tagName.toLowerCase(),
			      disabled: !!el.disabled || (el.matches && el.matches(':disabled')), coveredBy: cover, outside,
			      inert: !!(el.closest && el.closest('[inert]')),
			      // also a label for one, the usual styled upload button, since a click on it opens the chooser too
			      fileInput: (el.tagName === 'INPUT' && el.type === 'file') || (() => {
			        const label = el.tagName === 'LABEL' ? el : el.closest && el.closest('label');
			        const control = label && label.control;
			        return !!(control && control.tagName === 'INPUT' && control.type === 'file');
			      })(),
			      newTab: (() => {
			        const link = el.closest && el.closest('a[href]');
			        const target = link ? (link.getAttribute('target') || '').toLowerCase() : '';
			        return link && target && !['_self', '_parent', '_top'].includes(target) ? link.href : null;
			      })(),
			      matches});
			}""";

	/**
	 * Where the element a tool addresses sits in the document, without scrolling to it, so a capture can mark
	 * several elements that are not all in view. Answers the box in document coordinates, or the reason there is none.
	 */
	private static final String BOUNDS = """
			(ref, selector, role, name) => {
			""" + FIND + """
			  const {el, matches, error} = find(ref, selector, role, name);
			  if (error) return JSON.stringify({error});
			  const box = el.getBoundingClientRect();
			  if (box.width === 0 && box.height === 0) return JSON.stringify({error: 'The ' + el.tagName.toLowerCase() + ' has no size on the page.'});
			  return JSON.stringify({left: box.left + window.scrollX, top: box.top + window.scrollY, width: box.width,
			      height: box.height, tag: el.tagName.toLowerCase(), matches});
			}""";

	/**
	 * Counts the visible elements that are addressed and show the text, or, without an element, whether the page shows
	 * the text; for a wait that asks again and again, so an element that is not there is an answer and not an error.
	 */
	private static final String OBSERVE = """
			(selector, role, name, text) => {
			""" + FIND + """
			  const wanted = text ? clean(text) : null;
			  // a selector may name what the snapshot leaves out, such as an icon hidden from screen readers
			  const rendered = el => typeof el.checkVisibility === 'function'
			      ? el.checkVisibility({visibilityProperty: true, checkVisibilityCSS: true}) : !hidden(el);
			  // innerText leaves out shadow roots, and answers the source text of what is not rendered
			  const allText = el => {
			    const texts = [textOf(el)];
			    const add = root => { for (const child of root.children) if (rendered(child)) texts.push(allText(child)); };
			    if (el.shadowRoot) add(el.shadowRoot);
			    for (const inner of el.querySelectorAll('*')) if (inner.shadowRoot) add(inner.shadowRoot);
			    return texts.join(' ');
			  };
			  if (!selector && !role) {
			    return JSON.stringify({matches: document.body && clean(allText(document.body)).includes(wanted) ? 1 : 0});
			  }
			  const {all, error, invalid} = findAll(selector, role, name);
			  if (invalid) return JSON.stringify({error});
			  const shown = role ? all : all.filter(rendered);
			  const shows = el => clean([allText(el), el.type === 'password' ? '' : el.value, el.getAttribute('aria-label')]
			      .filter(v => typeof v === 'string').join(' '));
			  const fitting = wanted ? shown.filter(el => shows(el).includes(wanted)) : shown;
			  return JSON.stringify({matches: fitting.length, seen: error || (!shown.length ? 'Only hidden elements match ' + selector
			      : fitting.length ? null : shown.length + ' without the text; the first shows ' + JSON.stringify(cut(shows(shown[0]))))});
			}""";

	/**
	 * Hides the fixed and sticky elements outside the located element, such as a site header, which would otherwise be
	 * painted over an element capture that reaches under them; answers how many it hid.
	 */
	static final String HIDE_OVERLAYS = """
			(() => {
			  const el = window.__mcpTarget, hidden = [];
			  for (const other of document.body.querySelectorAll('*')) {
			    if (other.contains(el) || el.contains(other)) continue;
			    const position = getComputedStyle(other).position;
			    if ((position === 'fixed' || position === 'sticky') && getComputedStyle(other).visibility !== 'hidden') {
			      hidden.push([other, other.style.getPropertyValue('visibility'), other.style.getPropertyPriority('visibility')]);
			      other.style.setProperty('visibility', 'hidden', 'important');
			    }
			  }
			  window.__mcpHidden = hidden;
			  return hidden.length;
			})()""";

	/**
	 * Waits until the running CSS animations and transitions that end by themselves have ended and no inline style
	 * changed for 200 milliseconds, which is how a script animation such as jQuery's fadeIn moves, or %d milliseconds
	 * passed; answers whether the page came to rest. Infinite CSS animations, such as a spinner, are not waited for.
	 */
	static final String FINISH_ANIMATIONS = """
			(() => {
			  const until = Date.now() + %d;
			  const finite = document.getAnimations().filter(a => a.playState === 'running'
			      && Number.isFinite(a.effect?.getComputedTiming().endTime));
			  const css = Promise.all(finite.map(a => a.finished.catch(() => null)));
			  return new Promise(done => {
			    let last = Date.now();
			    const observer = new MutationObserver(() => last = Date.now());
			    observer.observe(document.documentElement, {attributes: true, attributeFilter: ['style'], subtree: true});
			    const finish = rested => { observer.disconnect(); done(rested); };
			    css.then(() => {
			      const check = () => {
			        if (Date.now() - last >= 200) finish(true);
			        else if (Date.now() >= until) finish(false);
			        else setTimeout(check, 50);
			      };
			      check();
			    });
			    setTimeout(() => finish(false), Math.max(0, until - Date.now()));
			  });
			})()""";

	/** Puts back what {@link #HIDE_OVERLAYS} hid. */
	static final String RESTORE_OVERLAYS = """
			(() => {
			  for (const [el, value, priority] of window.__mcpHidden || []) {
			    if (value) el.style.setProperty('visibility', value, priority); else el.style.removeProperty('visibility');
			  }
			  window.__mcpHidden = null;
			})()""";

	/** Focuses the located element and, when asked, selects what it holds so the typed text replaces it. */
	static final String FOCUS_TARGET = """
			((clear) => {
			  const el = window.__mcpTarget;
			  // a shadow root has a selection of its own in Chromium, which the document's does not reach into
			  const selectionOf = e => { const r = e.getRootNode(); return r.getSelection ? r.getSelection() : window.getSelection(); };
			  // the value before this call, so change is raised only for an edit that happened
			  window.__mcpBefore = el.value;
			  if (el.tagName === 'SELECT') {
			    if (el.disabled || el.matches(':disabled')) return JSON.stringify({error: 'The select is disabled, so a user cannot pick an option in it.'});
			    return JSON.stringify({select: true});
			  }
			  // located, so in view already; focus() would scroll containers a person cannot
			  el.focus({preventScroll: true});
			  const NOT_TEXT = ['button', 'submit', 'reset', 'image', 'checkbox', 'radio', 'file', 'range', 'color', 'hidden'];
			  if (el.tagName === 'INPUT' && NOT_TEXT.includes(el.type))
			    return JSON.stringify({error: 'The element is an input of type ' + el.type + ', which does not take typed text; use eclipse_web_click for it.'});
			  const editable = el.isContentEditable || el.tagName === 'INPUT' || el.tagName === 'TEXTAREA';
			  if (!editable) return JSON.stringify({error: 'The element is a ' + el.tagName.toLowerCase() + ', which does not take text.'});
			  if (el.disabled || el.matches(':disabled')) return JSON.stringify({error: 'The field is disabled, so a user cannot type into it.'});
			  if (el.readOnly) return JSON.stringify({error: 'The field is read-only, so a user cannot type into it.'});
			  // inside a shadow root the document's active element is the host, so ask the root the field lives in
			  const active = el.getRootNode().activeElement;
			  if (active !== el && !(el.contains && el.contains(active)))
			    return JSON.stringify({error: 'The field did not take the focus, so typed text would go elsewhere.'});
			  if (clear) {
			    if (el.isContentEditable) { selectionOf(el).selectAllChildren(el); }
			    else if (el.selectionStart === null) {
			      // number, date and similar inputs have no text selection, and select() quietly does nothing for them;
			      // empty them as a user selecting all and deleting would
			      // through the native setter, which a framework tracking the value (React) sees as a real edit
			      Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value').set.call(el, '');
			      el.dispatchEvent(new Event('input', {bubbles: true}));
			    } else {
			      el.select();
			    }
			  } else if (el.isContentEditable) {
			    // the caret after the content, so the text is appended
			    const range = document.createRange();
			    range.selectNodeContents(el);
			    range.collapse(false);
			    const selection = selectionOf(el);
			    selection.removeAllRanges();
			    selection.addRange(range);
			  } else if (el.selectionStart !== null) {
			    el.setSelectionRange(el.value.length, el.value.length);
			  } else if (el.value) {
			    // without a text selection the caret cannot be put after the value, so the text would land before it
			    return JSON.stringify({error: 'A ' + el.type + ' field cannot be appended to; pass clear true (the default) with the whole value.'});
			  }
			  return JSON.stringify({focused: el.getRootNode().activeElement === el, hadValue: !!(el.value || el.textContent)});
			})""";

	/** Chooses the option of the located select whose label or value is the text, as a user picking it would. */
	static final String CHOOSE_OPTION = """
			((text) => {
			  const el = window.__mcpTarget;
			  const wanted = text.trim();
			  if (!wanted) return JSON.stringify({error: 'Pass the label or value of the option to pick; a select cannot be emptied by typing.'});
			  let option = Array.from(el.options).find(o => o.label.trim() === wanted || o.value === wanted)
			      || Array.from(el.options).find(o => o.label.trim().toLowerCase() === wanted.toLowerCase());
			  if (!option) {
			    const partial = Array.from(el.options).filter(o => o.label.trim().toLowerCase().includes(wanted.toLowerCase()));
			    if (partial.length > 1) return JSON.stringify({error: JSON.stringify(wanted) + ' is part of several options, ' +
			        JSON.stringify(partial.map(o => o.label.trim())) + '; pass the whole label or the value of one.'});
			    option = partial[0];
			  }
			  if (!option) return JSON.stringify({error: 'No option ' + JSON.stringify(wanted) + '; the options are ' +
			      JSON.stringify(Array.from(el.options).map(o => o.label.trim()))});
			  el.focus({preventScroll: true});
			  Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(el, option.value);
			  el.dispatchEvent(new Event('input', {bubbles: true}));
			  el.dispatchEvent(new Event('change', {bubbles: true}));
			  return JSON.stringify({chosen: option.label.trim(), value: option.value});
			})""";

	static String snapshot(String rootSelector, int maxNodes, long firstRef) {
		return call(SNAPSHOT, Json.write(rootSelector), String.valueOf(maxNodes), String.valueOf(firstRef));
	}

	/** On an {@code attached} page, what only a hidden overflow clips stays where it is. */
	static String locate(String ref, String selector, String role, String name, boolean attached) {
		return call(LOCATE, Json.write(ref), Json.write(selector), Json.write(role), Json.write(name), String.valueOf(attached));
	}

	static String bounds(String ref, String selector) {
		return call(BOUNDS, Json.write(ref), Json.write(selector), "null", "null");
	}

	static String observe(String selector, String role, String name, String text) {
		return call(OBSERVE, Json.write(selector), Json.write(role), Json.write(name), Json.write(text));
	}

	static String call(String function, String... arguments) {
		return "(" + function + ")(" + String.join(", ", arguments) + ")";
	}
}
