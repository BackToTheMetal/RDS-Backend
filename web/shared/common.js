export const $ = selector => document.querySelector(selector);

export function element(tag, attributes = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attributes)) {
    if (value == null || value === false) continue;
    if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
    else if (key === 'class') node.className = value;
    else node.setAttribute(key, value === true ? '' : value);
  }
  node.append(...children.flat().filter(value => value != null));
  return node;
}

export const option = (value, label) => element('option', { value }, label);
export const encode = value => encodeURIComponent(value);
export const short = value => value?.slice(0, 8) ?? '—';
export const time = value => value ? new Date(value).toLocaleString() : '—';
export const number = value => new Intl.NumberFormat().format(value);

export async function api(path, { method = 'GET', body } = {}) {
  const response = await fetch(`/api${path}`, {
    method,
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    const payload = await response.json().catch(() => ({}));
    throw Object.assign(new Error(payload.error ?? `Request failed (${response.status})`), { status: response.status, report: payload.report });
  }
  return response.json();
}

export const post = (path, body = {}) => api(path, { method: 'POST', body });

export async function experimentSelector(surface, onSwitch = navigate => navigate()) {
  const catalog = await api('/experiments');
  const select = $('#experiment');
  const url = surface === 'inspector' ? 'inspectorUrl' : 'editorUrl';
  select.replaceChildren(...catalog.items.map(item => option(item.id, item.name)));
  select.value = catalog.current.id;
  select.disabled = catalog.items.length < 2;
  const peer = $('#experiment-peer');
  peer.href = surface === 'inspector' ? catalog.current.editorUrl : catalog.current.inspectorUrl;
  peer.hidden = false;
  select.addEventListener('change', () => {
    const next = catalog.items.find(item => item.id === select.value);
    select.value = catalog.current.id;
    if (next && next.id !== catalog.current.id) {
      const destination = surface === 'merge' ? new URL('/merge.html', next[url]) : next[url];
      onSwitch(() => location.assign(destination), next);
    }
  });
  return catalog;
}

export function pager(container, page, onPage) {
  container.replaceChildren();
  if (!page) return;
  const from = page.items.length ? page.offset + 1 : 0;
  const to = page.offset + page.items.length;
  container.append(
    element('button', { disabled: !page.offset, onclick: () => onPage(Math.max(0, page.offset - page.limit)) }, 'Previous'),
    element('span', {}, from === to ? number(to) : `${number(from)}–${number(to)}`),
    element('button', { disabled: !page.more, onclick: () => onPage(page.offset + page.limit) }, 'Next'),
  );
}

export function field(label, input) {
  return element('label', { class: 'field' }, element('span', {}, label), input);
}

export function feedback(message, error = false) {
  const status = $('#feedback');
  status.textContent = message;
  status.classList.toggle('error', error);
}
