'use strict';
const $ = id => document.getElementById(id);
const state = {
  view: 'overview', instances: [], id: '', duration: 300000, live: true, range: null, history: [],
  filters: {}, tab: 'sql', response: null, pending: null, loading: false, legends: {}
};
const groups = {
  sql: 'Top SQL', sessions: 'Top Sessions', waits: 'Top Wait Events',
  databases: 'Top Databases', users: 'Top Users', applications: 'Top Applications'
};
const colors = {
  'CPU / Runnable': '#38b783', IO: '#438df3', Lock: '#ef6363', LWLock: '#e99344',
  IPC: '#a17bf0', Client: '#8593a7', Activity: '#43b8ac', Extension: '#da77b0',
  Timeout: '#d8bb51', BufferPin: '#6bcb8f', InjectionPoint: '#9a90d8'
};
const columns = { sql: 'SQL', sessions: 'Session', waits: 'Wait event', databases: 'Database', users: 'User', applications: 'Application' };
const chartElement = $('chart');
let chart = null, zoomFrame = null, drag = null, noticeTimer, searchTimer, refreshTimer;

function node(tag, value, className) {
  const element = document.createElement(tag);
  if (value != null) element.textContent = value;
  if (className) element.className = className;
  return element;
}
function color(key) {
  const category = key.startsWith('CPU / Runnable') ? 'CPU / Runnable' : key.split(' / ')[0];
  if (Object.hasOwn(colors, category)) {
    if (key === category || category === 'CPU / Runnable') return colors[category];
    // Events keep a family hue, with a deterministic luminance and saturation variation.
    const hue = {IO: 214, Lock: 1, LWLock: 29, IPC: 263, Client: 217, Activity: 174,
      Extension: 325, Timeout: 48, BufferPin: 137, InjectionPoint: 248}[category];
    return 'hsl(' + hue + ',' + (category === 'Client' ? 17 : 66 + hash(key) % 23) + '%,' + (43 + hash(key) % 29) + '%)';
  }
  return 'hsl(' + hash(category) % 360 + ',55%,' + (46 + hash(key) % 22) + '%)';
}
function hash(value) {
  let result = 0;
  for (const character of value) result = (Math.imul(result, 31) + character.codePointAt(0)) >>> 0;
  return result;
}
function format(value) { return value == null ? '—' : fmt.format(value); }
function seconds(ms) { return ms == null ? '—' : format(ms / 1000) + t(' s'); }
function percent(value) { return value == null ? '—' : format(value * 100) + '%'; }
function stamp(ms) { return ms ? dateTime.format(ms) : '—'; }
function timeInput(ms) {
  const parts = Object.fromEntries(wallClock.formatToParts(ms).map(part => [part.type, part.value]));
  return parts.year + '-' + parts.month + '-' + parts.day + ' ' + parts.hour + ':' + parts.minute;
}
function notify(message) {
  clearTimeout(noticeTimer);
  $('notice').hidden = !message;
  $('notice').textContent = message ? translatedMessage(message) : '';
  if (message) noticeTimer = setTimeout(() => { $('notice').hidden = true; }, 8500);
}
async function request(url, signal) {
  const response = await fetch(url, { signal, cache: 'no-store' });
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || 'Request failed');
  return data;
}
function bar(waits, total) {
  const band = node('div', null, 'bar');
  for (const [name, value] of Object.entries(waits || {})) {
    const segment = node('i');
    segment.style.width = 100 * value / (total || 1) + '%';
    segment.style.backgroundColor = color(name);
    segment.title = waitLabel(name) + ' · ' + seconds(value);
    band.append(segment);
  }
  return band;
}
function definitionList(values) {
  const list = node('dl');
  for (const [label, value] of values) list.append(node('dt', label), node('dd', value));
  return list;
}
function show(view) {
  if (state.view !== view && state.pending) state.pending.abort();
  state.view = view;
  $('overview').hidden = view !== 'overview';
  $('activity').hidden = view !== 'activity';
  $('navOverview').classList.toggle('selected', view === 'overview');
  $('navActivity').classList.toggle('selected', view === 'activity');
  if (view === 'overview') overview();
  else refresh();
}
async function overview() {
  try {
    const rows = await request('/api/instances');
    state.instances = rows;
    $('navActivity').disabled = !rows.length;
    $('instance').replaceChildren(...rows.map(row => new Option(row.name, row.id)));
    if (!rows.some(row => row.id === state.id)) state.id = rows.length ? rows[0].id : '';
    $('instance').value = state.id;
    if (rows[0]?.demoEnd && !state.demoEnd) {
      state.demoEnd = rows[0].demoEnd;
      $('demoHint').hidden = false;
      $('auto').disabled = true;
      $('live').hidden = true;
      show('activity');
    }
    const cards = rows.map(row => {
      const card = node('article', null, 'instance-card');
      const heading = node('div', null, 'heading');
      const name = node('h2', row.name);
      name.title = row.name;
      heading.append(name, node('span', t(row.status), 'status ' + row.status));
      card.append(heading, definitionList([
        ['PostgreSQL', row.version || '—'], [t('Avg. active sessions · 15 s'), format(row.aas)],
        [t('Sampling coverage · last hour'), percent(row.hourCoverage)], [t('Last successful sample'), stamp(row.lastSnapshot)],
        [t('Last collection'), row.lastSnapshot ? format(row.lastCollectionMs) + t(' ms') : '—'],
        [t('History retained since'), stamp(row.firstSnapshot)]
      ]));
      card.querySelectorAll('dt')[1].title = t('Average number of sessions running SQL or waiting during execution over the last 15 seconds.');
      card.querySelectorAll('dt')[2].title = t('Successful sampling time over the last hour, starting with the first sampling attempt.');
      if (row.error) card.append(node('p', translatedMessage(row.error), 'error'));
      const open = node('button', t('Open Top Activity'));
      open.onclick = () => { selectInstance(row.id); show('activity'); };
      card.append(open);
      return card;
    });
    $('instances').replaceChildren(...(cards.length ? cards : [node('p', t('No instances configured.'), 'empty')]));
  } catch (error) { notify(error.message); }
}
function selectInstance(id) {
  if (id === state.id) return;
  state.id = id;
  $('instance').value = id;
  $('waitClass').replaceChildren(new Option(t('All classes'), ''));
  state.filters = {};
  state.tabBeforeDrill = null;
  state.legends = {};
  state.response = null;
}
function selectedRange() {
  const now = state.demoEnd || Date.now();
  return state.live || !state.range ? [now - state.duration, now] : state.range;
}
function editingRange() {
  return state.rangeDraft || $('custom').contains(document.activeElement);
}
function rangeCaption(range) {
  const start = timeInput(range[0]), end = timeInput(range[1]);
  const preset = Array.from($('preset').options).find(option => Number(option.value) === state.duration);
  $('rangeLabel').textContent = state.live && preset ? t(preset.dataset.i18n) :
    start + ' – ' + (start.slice(0, 10) === end.slice(0, 10) ? end.slice(11) : end);
  $('rangeSummary').title = stamp(range[0]) + ' – ' + stamp(range[1]) + ' · ' + zoneName();
}
function updateControls(range, replaceDraft = false) {
  $('live').setAttribute('aria-pressed', String(state.live));
  $('previous').disabled = !state.history.length;
  rangeCaption(range);
  if (replaceDraft || !editingRange()) {
    $('from').value = timeInput(range[0]);
    $('to').value = timeInput(Math.max(range[0], range[1] - 1));
    state.rangeDraft = false;
  }
}
function remember() {
  state.history.push({ range: selectedRange(), duration: state.duration, preset: $('preset').value });
  if (state.history.length > 50) state.history.shift();
}
function selectRange(from, to) {
  if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to || from < 0 || from >= Date.now()) {
    notify(t('Choose a valid time range.')); return;
  }
  remember();
  state.live = false;
  state.range = [Math.floor(from), Math.min(Date.now(), Math.ceil(to))];
  $('preset').value = 'custom';
  updateControls(state.range, true);
  refresh();
}
function query(range) {
  const params = new URLSearchParams({
    id: state.id, from: range[0], to: range[1], kind: $('kind').value, worker: $('worker').value,
    breakdown: $('breakdown').value, sort: $('sort').value, search: $('search').value,
    points: Math.min(600, Math.max(70, Math.round(chartElement.clientWidth / 4)))
  });
  for (const [key, value] of Object.entries(state.filters)) if (value) params.set(key, value);
  if ($('waitClass').value) params.set('waitClass', $('waitClass').value);
  return params;
}
function updateExport(params) {
  const exportParams = new URLSearchParams(params);
  exportParams.set('table', state.tab);
  $('export').href = '/api/export?' + exportParams;
}
async function refresh(automatic = false) {
  if (state.view !== 'activity' || !state.id || (automatic && (state.loading || drag || zoomFrame || editingRange() || document.querySelector('.sql-reader')))) return;
  if (state.pending) state.pending.abort();
  const controller = new AbortController();
  state.pending = controller;
  state.loading = true;
  $('loading').hidden = automatic;
  $('activity').setAttribute('aria-busy', String(!automatic));
  renderFilterBar();
  const range = selectedRange(), params = query(range);
  try {
    const candidates = new URLSearchParams(params);
    candidates.delete('sqlSet');
    const candidateKey = candidates.toString();
    let choices = state.candidateKey === candidateKey ? state.candidateRows : null;
    if (params.has('sqlSet') && !choices) {
      choices = (await request('/api/activity?' + candidates, controller.signal)).tables.sql;
    }
    const response = await request('/api/activity?' + params, controller.signal);
    if (state.pending !== controller) return;
    state.candidateRows = params.has('sqlSet') ? choices : response.tables.sql;
    state.candidateKey = candidateKey;
    state.response = response;
    state.params = params;
    updateControls([response.from, response.to]);
    renderMetrics(response);
    renderChart(response.chart);
    renderFilterBar();
    renderDetails(response);
    renderTable(response);
    updateWaitOptions(response.waitClasses);
    updateExport(params);
    if (!automatic) notify('');
  } catch (error) {
    if (error.name !== 'AbortError') notify(error.message);
  } finally {
    if (state.pending === controller) {
      state.loading = false;
      state.pending = null;
      $('loading').hidden = true;
      $('activity').setAttribute('aria-busy', 'false');
    }
  }
}
function updateWaitOptions(values) {
  if ($('waitClass').value || Object.keys(state.filters).length) return;
  $('waitClass').replaceChildren(new Option(t('All classes'), ''),
    ...Object.keys(values).sort().map(name => new Option(waitLabel(name), name)));
}
function renderMetrics(data) {
  const active = $('kind').value === 'active';
  const list = [
    [active ? t('Average Active Sessions') : t('Average sessions'), format(data.aas), t('Average sessions help')],
    [active ? t('Estimated DB Time') : t('Observed session time'), seconds(data.dbTimeMs), t(active ? 'DB time help' : 'Session time help')],
    [t('Sampling coverage'), percent(data.coverage), t('Coverage help', { observed: seconds(data.coveredMs), missing: seconds(data.to - data.from - data.coveredMs) })],
    [t('Snapshots'), t('Successful: {count}', { count: format(data.successful) }), t('Snapshots help', { count: format(data.failed) })],
    [t('Mean collection time'), data.meanCollectionMs == null ? '—' : format(data.meanCollectionMs) + t(' ms'), t('Collection time help')]
  ];
  if (data.idleTransactionsMs != null) list.push([t('Idle in transaction'), seconds(data.idleTransactionsMs), t('Idle transaction help')]);
  if (data.backgroundMs != null) list.push([t('Background service time'), seconds(data.backgroundMs), t('Background time help')]);
  const metrics = $('metrics');
  while (metrics.children.length > list.length) metrics.lastElementChild.remove();
  list.forEach(([title, value, tip], index) => {
    let card = metrics.children[index];
    if (!card) {
      card = node('div', null, 'metric');
      const heading = node('div', null, 'metric-heading');
      const help = node('span', '?', 'metric-help');
      const popup = node('span', null, 'metric-popup');
      popup.id = 'metric-tip-' + index;
      popup.setAttribute('role', 'tooltip');
      help.tabIndex = 0;
      help.setAttribute('aria-describedby', popup.id);
      help.setAttribute('role', 'img');
      help.append(popup);
      heading.append(node('span'), help);
      card.append(heading, node('strong'));
      metrics.append(card);
    }
    const [label, help] = card.firstElementChild.children;
    label.textContent = title;
    help.setAttribute('aria-label', title);
    help.firstElementChild.textContent = tip;
    card.lastElementChild.textContent = value;
  });
}
function renderChart(data) {
  if (!window.echarts) { notify(t('ECharts is unavailable. Verify local resources.')); return; }
  if (!chart) {
    chart = echarts.init(chartElement, null, { renderer: 'canvas' });
    chart.on('legendselectchanged', event => {
      state.legends = { ...state.legends, ...event.selected };
      renderFilterBar();
    });
    chart.on('datazoom', event => {
      const zoom = event.batch ? event.batch[0] : event;
      const current = state.response && state.response.chart;
      if (!current || !Number.isFinite(zoom.start) || !Number.isFinite(zoom.end)) return;
      clearTimeout(zoomFrame);
      zoomFrame = setTimeout(() => {
        zoomFrame = null;
        const last = current.start.length - 1;
        const lo = Math.max(0, Math.min(last, Math.round(last * zoom.start / 100)));
        const hi = Math.max(lo, Math.min(last, Math.round(last * zoom.end / 100)));
        if (lo !== 0 || hi !== last) selectRange(current.start[lo], current.end[hi]);
      }, 650);
    });
    new ResizeObserver(() => { if (state.view === 'activity') chart.resize(); }).observe(chartElement);
  }
  const style = getComputedStyle(document.documentElement);
  const muted = style.getPropertyValue('--muted').trim();
  const grid = style.getPropertyValue('--grid').trim();
  const values = Object.entries(data.series);
  const unit = $('kind').value === 'active' ? 'AAS' : t('Avg. sessions');
  const showDay = data.end[data.end.length - 1] - data.start[0] > 3 * 3600000;
  // ECharts passes category values to the formatter as strings.
  const axisText = ms => showDay ? new Date(Number(ms)).toLocaleString(language, { timeZone: zoneName(),
    month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit'
  }) : hour.format(Number(ms));
  $('chartHint').textContent = data.coverage.some(value => value > 0) ?
    t('Drag to select a time range. Use the slider to zoom.') :
    t('No successful samples in this interval. Select a different time range.');
  chart.setOption({
    animation: false, textStyle: { color: muted, fontFamily: 'Segoe UI, sans-serif' },
    grid: { left: 66, right: 20, top: 45, bottom: 85 },
    legend: { type: 'scroll', left: 62, right: 20, top: 8, textStyle: { color: muted },
      pageTextStyle: { color: muted }, selected: state.legends, formatter: waitLabel },
    xAxis: { type: 'category', data: data.start, axisLabel: { color: muted, formatter: axisText, hideOverlap: true },
      axisLine: { lineStyle: { color: grid } }, axisTick: { show: false } },
    yAxis: { type: 'value', min: 0, minInterval: 0.01, name: unit, nameLocation: 'middle', nameGap: 48,
      nameTextStyle: { color: muted }, axisLabel: { color: muted, formatter: format }, splitLine: { lineStyle: { color: grid } } },
    dataZoom: [
      { type: 'slider', start: 0, end: 100, height: 20, bottom: 19, showDetail: false, brushSelect: false,
        textStyle: { color: muted }, borderColor: grid }
    ],
    tooltip: { trigger: 'axis', confine: true, renderMode: 'richText', axisPointer: { type: 'shadow' },
      formatter(items) {
        if (!items.length) return '';
        const i = items[0].dataIndex;
        const lines = [stamp(data.start[i]) + ' – ' + hour.format(data.end[i]), t('Coverage') + ' ' + percent(data.coverage[i])];
        for (const item of items) if (item.value > 0) lines.push(waitLabel(item.seriesName) + '  ' + format(item.value) + ' ' + unit);
        return lines.join('\n');
      }
    },
    series: values.length ? values.map(([name, data]) => ({
      name, data, type: 'bar', cursor: 'crosshair', stack: 'activity', barMaxWidth: 64, itemStyle: { color: color(name) }
    })) : [{ name: t('Activity'), type: 'bar', data: data.coverage.map(value => value ? 0 : null), silent: true }]
  }, { notMerge: true });
  chart.resize();
}
function chartPoint(event) {
  const box = chartElement.getBoundingClientRect();
  return [event.clientX - box.left, event.clientY - box.top];
}
chartElement.addEventListener('pointerdown', event => {
  if (!chart || !state.response || event.button !== 0 || zoomFrame) return;
  const point = chartPoint(event);
  if (!chart.containPixel({ gridIndex: 0 }, point)) return;
  drag = { pointer: event.pointerId, x: point[0] };
  chartElement.setPointerCapture(event.pointerId);
});
chartElement.addEventListener('pointermove', event => {
  if (chart && chart.containPixel({ gridIndex: 0 }, chartPoint(event))) chart.getZr().setCursorStyle('crosshair');
  if (!drag || drag.pointer !== event.pointerId) return;
  const x = Math.min(chartElement.clientWidth - 20, Math.max(66, chartPoint(event)[0]));
  const rect = $('selection');
  rect.hidden = false;
  rect.style.left = Math.min(drag.x, x) + 'px';
  rect.style.width = Math.abs(drag.x - x) + 'px';
  rect.style.top = '45px';
  rect.style.bottom = '85px';
});
chartElement.addEventListener('lostpointercapture', () => { drag = null; $('selection').hidden = true; });
chartElement.addEventListener('pointerup', event => {
  if (!drag || drag.pointer !== event.pointerId) return;
  const startX = drag.x, endX = chartPoint(event)[0];
  drag = null;
  $('selection').hidden = true;
  if (Math.abs(endX - startX) < 5) return;
  const data = state.response.chart;
  const cursorTime = x => {
    const pos = Math.min(data.start.length, Math.max(0, (x - 66) / (chartElement.clientWidth - 86) * data.start.length));
    const i = Math.min(data.start.length - 1, Math.floor(pos));
    return data.start[i] + (pos - i) * (data.end[i] - data.start[i]);
  };
  selectRange(cursorTime(Math.min(startX, endX)), cursorTime(Math.max(startX, endX)));
});

function displayKey(key) {
  if (key.startsWith('pg:')) return t('Query ID') + ' ' + key.slice(3);
  if (key.startsWith('text:')) return t('Text SHA-256') + ' ' + key.slice(5, 17) + '…';
  if (key === 'unavailable') return t('SQL unavailable');
  return key;
}
function drill(type, key, tab = state.tab, variant = null) {
  state.live = false;
  state.range = state.response ? [state.response.from, state.response.to] : selectedRange();
  if (!Object.keys(state.filters).length) state.tabBeforeDrill = state.tab;
  state.filters = { ...state.filters, [type]: key };
  $('search').value = '';
  if (type === 'sql') {
    delete state.filters.sqlSet;
    delete state.filters.textHash;
    if (variant) {
      state.filters.textHash = variant.textHash;
      state.textLabel = variant.text;
    }
  }
  state.tab = tab;
  refresh();
}
function checkbox(label, checked, onChange) {
  const box = node('input');
  box.type = 'checkbox';
  box.title = label;
  box.setAttribute('aria-label', label);
  box.checked = checked;
  box.onchange = onChange;
  return box;
}
function sqlSelection() {
  const value = state.filters.sqlSet || 'except:';
  const start = value.indexOf(':') + 1;
  return { except: value.startsWith('except:'), keys: new Set(value.slice(start).split(',').filter(Boolean)) };
}
function setSqlSelection(value) {
  if (value && encodeURIComponent(value).length > 6800) {
    notify(t('Too many SQL keys')); renderTable(state.response); return;
  }
  state.live = false;
  state.range = [state.response.from, state.response.to];
  if (value) state.filters.sqlSet = value;
  else delete state.filters.sqlSet;
  renderTable(state.response);
  refresh();
}
function renderTable(data) {
  const heading = document.querySelector('.analysis .panel-header');
  heading.querySelector('.mode-notice')?.remove();
  if (state.tab !== 'sql') {
    const banner = node('div', null, 'mode-notice');
    const scope = state.filters.sql ? displayKey(state.filters.sql) : t('Selected period');
    banner.append(node('strong', t(groups[state.tab])), node('span', scope));
    const back = node('button', t('Return to Top SQL'));
    back.onclick = () => { state.tab = 'sql'; renderTable(data); if (state.params) updateExport(state.params); };
    banner.append(back);
    heading.append(banner);
  }
  const buttons = Object.entries(groups).map(([id, label]) => {
    const control = node('button', t(label), id === state.tab ? 'selected' : '');
    control.setAttribute('aria-pressed', String(id === state.tab));
    control.onclick = () => {
      state.tab = id;
      renderTable(data);
      if (state.params) updateExport(state.params);
    };
    return control;
  });
  $('tabs').replaceChildren(...buttons);
  const rows = state.tab === 'sql' && state.filters.sqlSet
    ? state.candidateRows || [] : data.tables[state.tab] || [];
  const table = node('table');
  const header = table.createTHead().insertRow();
  const sql = state.tab === 'sql';
  const active = $('kind').value === 'active';
  for (const [index, label] of [t(columns[state.tab]), active ? t('Est. DB Time') : t('Session time'),
    active ? 'AAS' : t('Avg. sessions'), t('% of activity'), ...(sql ? [t('Wait profile')] : [])].entries()) {
    const th = node('th', label, index > 0 && index < 4 ? 'num' : '');
    th.scope = 'col';
    header.append(th);
  }
  const selection = sqlSelection();
  if (sql) {
    const th = node('th', null, 'sql-choice');
    const all = checkbox(t('Select or clear all SQL'), !state.filters.sqlSet, () => {
      setSqlSelection(state.filters.sqlSet ? null : 'only:');
    });
    all.indeterminate = !!state.filters.sqlSet && (selection.keys.size > 0);
    th.append(all);
    header.append(th);
  }
  const body = table.createTBody();
  for (const row of rows) {
    const tr = body.insertRow(), cell = tr.insertCell();
    const type = { sql: 'sql', sessions: 'session', waits: 'event' }[state.tab];
    if (type) {
      const action = node('button', null, 'row-action');
      action.append(node('span', type === 'event' ? waitLabel(row.key) : displayKey(row.key), 'id'));
      if (row.text || row.label) action.append(node('span', row.text || row.label, 'preview'));
      action.title = row.key;
      action.onclick = () => sql ? openSqlReader(tr, row, false) : drill(type, row.key);
      cell.append(action);
      if (sql && row.variantCount > 1) {
        const list = node('button', '☰ ' + t('SQL texts ({n})', {n:row.variantCount}) + ' ▾', 'variant-list-button');
        list.onclick = () => openSqlReader(tr, row, true);
        const help = node('details', null, 'variant-help');
        const summary = node('summary', '?');
        summary.setAttribute('aria-label', t('Why several texts?'));
        help.append(summary, node('p', t('Variant explanation')));
        cell.append(list, help);
      }
      tr.classList.toggle('chosen', state.filters[type] === row.key);
    } else cell.textContent = row.key === '(none)' ? t('(none)') : row.key;
    for (const text of [seconds(row.dbTimeMs), format(row.aas), percent(row.percent / 100)]) {
      const td = tr.insertCell();
      td.textContent = text;
      td.className = 'num';
    }
    if (sql) {
      tr.insertCell().append(bar(row.waitClasses, row.dbTimeMs));
      const td = tr.insertCell();
      td.className = 'sql-choice';
      const included = selection.except !== selection.keys.has(row.key);
      td.append(checkbox(t('Include SQL') + ' ' + displayKey(row.key), included, () => {
        const current = sqlSelection();
        if (current.keys.has(row.key)) current.keys.delete(row.key);
        else current.keys.add(row.key);
        setSqlSelection(current.except && !current.keys.size ? null :
          (current.except ? 'except:' : 'only:') + [...current.keys].join(','));
      }));
      tr.classList.toggle('excluded', !included);
    }
  }
  if (sql && state.filters.sqlSet) table.createCaption().textContent = t('SQL selection caption');
  $('tables').replaceChildren(rows.length || (sql && state.filters.sqlSet) ? table : node('p', t('No matching activity in the selected range.'), 'empty'));
}
function openSqlReader(tr, row, listOpen) {
  if (state.pending && $('loading').hidden) state.pending.abort();
  document.querySelector('.sql-reader')?.remove();
  const reader = node('tr', null, 'sql-reader');
  tr.after(reader);
  const cell = reader.insertCell();
  cell.colSpan = tr.cells.length;
  const header = node('div', null, 'reader-actions');
  function control(parent, label, click) {
    const button = node('button', label);
    button.onclick = click;
    parent.append(button);
    return button;
  }
  header.append(node('strong', displayKey(row.key) + ' · ' + t('ID total') + ' ' + seconds(row.dbTimeMs)));
  control(header, t('Activity for whole ID'), () => drill('sql', row.key, 'sql'));
  control(header, t('Sessions for ID'), () => drill('sql', row.key, 'sessions'));
  control(header, t('Close'), () => { reader.remove(); tr.querySelector('button').focus(); });
  const variants = node('div', null, 'reader-variants');
  const content = node('div');
  cell.append(header, variants, content);
  if (Number($('auto').value) && state.live) header.append(node('span', t('Live refresh resumes when the text is closed.')));
  if (row.unknownTextMs) header.append(node('span', t('SQL text is unavailable.') + ' · ' + seconds(row.unknownTextMs)));
  const params = new URLSearchParams(state.params);
  params.set('sql', row.key);
  params.delete('sqlSet');
  async function read(variant) {
    const body = node('pre', t('Loading activity…'));
    const actions = node('div', null, 'reader-actions');
    actions.append(node('strong', t('Time for this text') + ' · ' + seconds(variant.variantMs)));
    content.replaceChildren(actions, body);
    if (!variant.textHash) { body.textContent = t('SQL text is unavailable.'); return; }
    control(actions, t('Activity for this text only'), () => drill('sql', row.key, 'sql', variant));
    const requestParams = new URLSearchParams({id:params.get('id'), sql:row.key, textHash:variant.textHash});
    try {
      const full = await request('/api/sql-text?' + requestParams);
      body.textContent = full.text || t('SQL text is unavailable.');
      if (full.textStatus === 'possibly truncated') actions.append(node('span', t('Possibly truncated')));
    } catch (error) { body.textContent = translatedMessage(error.message); }
  }
  let offset = 0;
  async function loadVariants(button) {
    button.disabled = true;
    params.set('offset', offset);
    try {
      const page = await request('/api/sql-variants?' + params);
      for (const variant of page) {
        const label = seconds(variant.variantMs) + ' · ' + (variant.text || t('SQL text is unavailable.'));
        const option = node('button', label);
        option.onclick = () => read(variant);
        button.before(option);
      }
      offset += page.length;
      if (page.length < 50 || offset >= row.variantCount + (row.unknownTextMs ? 1 : 0)) button.remove();
      else button.disabled = false;
    } catch (error) { button.disabled = false; notify(error.message); }
  }
  if (listOpen) {
    const more = control(variants, t('More texts'), () => loadVariants(more));
    loadVariants(more);
  }
  read(row);
}
function distribution(title, values) {
  const group = node('div');
  group.append(node('h2', title));
  const list = node('div', null, 'distribution');
  for (const [key, value] of Object.entries(values)) {
    const row = node('div');
    row.append(node('span', waitLabel(key)), node('strong', seconds(value)));
    list.append(row);
  }
  if (!list.childElementCount) list.append(node('p', t('No sampled activity.')));
  group.append(list);
  return group;
}
function clearActivityFilters(type) {
  if (type === 'sql') delete state.filters.textHash;
  if (!type || type === 'worker') $('worker').value = 'all';
  if (!type || type === 'kind') $('kind').value = 'active';
  if (!type || type === 'search') { clearTimeout(searchTimer); $('search').value = ''; }
  if (!type) {
    state.legends = {};
    if (state.response) renderChart(state.response.chart);
  }
  if (!type || type === 'waitClass') $('waitClass').value = '';
  if (!type) state.filters = {};
  else delete state.filters[type];
  if (!Object.keys(state.filters).length && state.tabBeforeDrill) {
    state.tab = state.tabBeforeDrill;
    state.tabBeforeDrill = null;
  }
  if (!Object.keys(state.filters).length && !$('waitClass').value) $('detail').hidden = true;
  refresh();
}
function renderFilterBar() {
  const filters = Object.entries(state.filters);
  for (const [id, baseline, label] of [['worker', 'all', 'Backend'], ['kind', 'active', 'Profile']]) {
    if ($(id).value !== baseline) filters.push([id, t(label) + ': ' + $(id).selectedOptions[0].textContent]);
  }
  if ($('search').value) filters.push(['search', t('Table search') + ': ' + $('search').value]);
  if ($('waitClass').value) filters.push(['waitClass', $('waitClass').value]);
  const series = state.response?.chart.series || {};
  const hiddenSeries = Object.keys(state.legends).filter(key => state.legends[key] === false &&
    (Object.hasOwn(series, key) || (!Object.keys(series).length && key === t('Activity'))));
  $('activeFilters').hidden = !filters.length && !hiddenSeries.length;
  $('filterChips').replaceChildren(...filters.map(([type, value]) => {
    const label = type === 'sqlSet' ? t(sqlSelection().except ? 'Excluded SQL: {n}' : 'Included SQL: {n}', {n: sqlSelection().keys.size}) : type === 'event' || type === 'waitClass' ? waitLabel(value) : displayKey(value);
    const caption = type === 'textHash' ? t('SQL text') + ': ' + (state.textLabel || value).slice(0, 70) : label;
    const chip = node('button', caption + ' ×', 'filter-chip');
    chip.title = t('Remove filter: {filter}', { filter: label });
    chip.onclick = () => clearActivityFilters(type);
    return chip;
  }));
  for (const key of hiddenSeries) {
    const chip = node('button', t('Hidden on chart') + ': ' + waitLabel(key) + ' ×', 'filter-chip');
    chip.title = t('Show series');
    chip.onclick = () => {
      delete state.legends[key];
      if (state.response) renderChart(state.response.chart);
      renderFilterBar();
    };
    $('filterChips').append(chip);
  }
}
function renderDetails(data) {
  const target = $('detail');
  target.hidden = !Object.keys(state.filters).length && !$('waitClass').value;
  if (target.hidden) return;
  let panel = target.firstElementChild;
  if (!panel) {
    panel = node('details');
    panel.open = true;
    const header = node('summary', null, 'detail-toggle');
    header.append(node('h2'));
    panel.append(header, node('div', null, 'detail-body'));
    target.append(panel);
  }
  const groupOnly = state.filters.sql && !state.filters.textHash && !state.filters.session;
  panel.querySelector('summary h2').textContent = t('Selected activity') +
    (groupOnly ? ' · ' + t('ID total') + ' · ' + displayKey(state.filters.sql) : '');
  const body = panel.lastElementChild;
  body.replaceChildren();
  const sample = data.detail || {};
  if (sample.qk && (!state.filters.sql || state.filters.textHash || state.filters.session)) {
    const text = node('div');
    text.append(node('h2', displayKey(sample.qk)), node('pre', sample.text || t('SQL text is unavailable.')));
    const info = [];
    if (sample.textStatus === 'possibly truncated') info.push([t('SQL text'), t('Possibly truncated')]);
    if (state.filters.session) info.push(
      ['PID', sample.pid], [t('Backend start'), stamp(sample.backend_start / 1000)], [t('Backend'), t(sample.backend_type || '(none)')],
      [t('User'), sample.usr], [t('Application'), sample.app], [t('Database'), sample.db], [t('Client'), sample.client],
      [t('State'), t(sample.state || '(none)')], [t('Leader PID'), sample.leader || '—'],
      [t('Query start'), stamp(sample.query_start / 1000)], [t('Transaction start'), stamp(sample.transaction_start / 1000)]
    );
    if (info.length) text.append(definitionList(info));
    body.append(text);
  }
  body.append(distribution(t('Wait classes'), data.waitClasses), distribution(t('Wait events'), data.waitEvents));
}
function theme(value) {
  document.documentElement.dataset.theme = value;
  $('theme').textContent = t(value === 'dark' ? 'Light theme' : 'Dark theme');
  try { localStorage.setItem('pgav-theme', value); } catch (_) { /* Storage can be disabled. */ }
  if (state.view === 'activity' && state.response) renderChart(state.response.chart);
}
function scheduleRefresh() {
  clearInterval(refreshTimer);
  const interval = Number($('auto').value);
  if (interval) refreshTimer = setInterval(() => {
    if (state.view === 'activity' && state.live && !document.hidden) refresh(true);
  }, interval);
}
function changeLanguage(value) {
  setLocale(value);
  $('language').value = language;
  for (const element of document.querySelectorAll('[data-i18n]')) element.textContent = t(element.dataset.i18n);
  for (const attribute of ['aria-label', 'title', 'placeholder']) {
    const dataAttribute = 'data-i18n-' + attribute;
    for (const element of document.querySelectorAll('[' + dataAttribute + ']')) {
      element.setAttribute(attribute, t(element.getAttribute(dataAttribute)));
    }
  }
  updateControlHelp();
  $('theme').textContent = t(document.documentElement.dataset.theme === 'dark' ? 'Light theme' : 'Dark theme');
  for (const option of $('waitClass').options) option.textContent = option.value ? waitLabel(option.value) : t('All classes');
  renderFilterBar();
  if (state.view === 'activity' && state.response) {
    const data = state.response;
    rangeCaption([data.from, data.to]);
    renderMetrics(data);
    renderChart(data.chart);
    renderDetails(data);
    renderTable(data);
  }
}
$('language').onchange = () => {
  changeLanguage($('language').value);
  try { localStorage.setItem('pgav-language', language); } catch (_) { /* Storage can be disabled. */ }
  if (state.view === 'overview') overview();
  notify('');
};
$('clearFilters').onclick = () => clearActivityFilters();
$('theme').onclick = () => theme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark');
$('navOverview').onclick = () => show('overview');
$('navActivity').onclick = () => show('activity');
$('refreshOverview').onclick = overview;
$('reload').onclick = () => refresh();
$('instance').onchange = () => { selectInstance($('instance').value); refresh(); };
$('auto').onchange = scheduleRefresh;
$('live').onclick = () => {
  if (state.live) state.range = state.response ? [state.response.from, state.response.to] : selectedRange();
  else $('preset').value = String(state.duration);
  state.live = !state.live;
  updateControls(selectedRange(), true);
  refresh();
};
$('preset').onchange = () => {
  const value = $('preset').value;
  if (value === 'custom') {
    state.range = state.response ? [state.response.from, state.response.to] : selectedRange();
    state.live = false;
    if (state.pending) state.pending.abort();
    updateControls(state.range, true);
    $('from').focus();
    return;
  }
  remember();
  state.duration = Number(value);
  state.live = true;
  const now = state.demoEnd || Date.now();
  state.range = [now - state.duration, now];
  updateControls(state.range, true);
  $('rangePicker').open = false;
  refresh();
};
$('previous').onclick = () => {
  const previous = state.history.pop();
  if (!previous) return;
  state.live = false;
  state.range = previous.range;
  state.duration = previous.duration;
  $('preset').value = 'custom';
  updateControls(state.range, true);
  refresh();
};
$('apply').onclick = () => {
  const from = parseWallTime($('from').value);
  const to = parseWallTime($('to').value, true);
  if (!Number.isFinite(from) || !Number.isFinite(to) || from > to || from >= Date.now()) { notify(t('Choose a valid time range.')); return; }
  closeCalendar();
  selectRange(from, to + 60000);
  $('rangePicker').open = false;
};
for (const id of ['from', 'to']) {
  $(id).oninput = () => { state.rangeDraft = true; };
  $(id).onkeydown = event => {
    if (event.key === 'Enter') { event.preventDefault(); $('apply').click(); }
  };
}
for (const id of ['kind', 'worker', 'breakdown', 'sort', 'waitClass']) {
  $(id).onchange = () => {
    if (id === 'kind' || id === 'worker') {
      state.filters = {};
      state.tabBeforeDrill = null;
      $('waitClass').replaceChildren(new Option(t('All classes'), ''));
    }
    refresh();
  };
}
$('search').oninput = () => { clearTimeout(searchTimer); searchTimer = setTimeout(() => refresh(), 280); };
// Resolve a wall-clock minute in the selected zone, including gaps and repeated hours.
function parseWallTime(text, latest = false) {
  if (!/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/.test(text)) return NaN;
  const nominal = Date.parse(text.replace(' ', 'T') + ':00Z');
  if (!Number.isFinite(nominal)) return NaN;
  const candidates = [];
  for (const probe of [nominal - 86400000, nominal, nominal + 86400000]) {
    const wall = Date.parse(timeInput(probe).replace(' ', 'T') + ':00Z');
    const candidate = nominal - (wall - probe);
    if (timeInput(candidate) === text) candidates.push(candidate);
  }
  return candidates.length ? (latest ? Math.max(...candidates) : Math.min(...candidates)) : NaN;
}

const zones = new Set(['UTC', ...(Intl.supportedValuesOf?.('timeZone') ||
  ['Europe/Moscow', 'Europe/London', 'America/New_York', 'Asia/Colombo'])]);
try {
  const saved = localStorage.getItem('pgav-zone');
  if (saved) { new Intl.DateTimeFormat('en', {timeZone: saved}); selectedZone = saved; zones.add(saved); }
} catch (_) { /* Fall back to the browser zone. */ }
$('zone').append(new Option('', ''), ...[...zones].sort().map(zone => new Option(zone, zone)));
$('zone').value = selectedZone;
$('rangeZone').replaceChildren(...Array.from($('zone').options, option => option.cloneNode(true)));
$('rangeZone').value = selectedZone;
$('rangeZone').onchange = () => {
  $('zone').value = $('rangeZone').value;
  $('zone').onchange();
};
$('zone').onchange = () => {
  const draft = state.rangeDraft ? [parseWallTime($('from').value), parseWallTime($('to').value, true)] : null;
  selectedZone = $('zone').value;
  $('rangeZone').value = selectedZone;
  try { localStorage.setItem('pgav-zone', selectedZone); } catch (_) {}
  closeCalendar();
  changeLanguage(language);
  if (draft && draft.every(Number.isFinite)) {
    $('from').value = timeInput(draft[0]); $('to').value = timeInput(draft[1]);
  } else updateControls(state.response ? [state.response.from, state.response.to] : selectedRange(), true);
  if (state.view === 'overview') overview();
};

let calendarSide = '', calendarMonth;
function closeCalendar() {
  if (calendarSide) $(calendarSide + 'Calendar').setAttribute('aria-expanded', 'false');
  $('calendar').hidden = true;
  calendarSide = '';
}
function openCalendar(side) {
  if (calendarSide === side) { closeCalendar(); return; }
  closeCalendar();
  calendarSide = side;
  const date = $(side).value.slice(0, 10);
  calendarMonth = new Date(date.slice(0, 7) + '-01T00:00:00Z');
  if (!Number.isFinite(+calendarMonth)) calendarMonth = new Date(timeInput(Date.now()).slice(0, 7) + '-01T00:00:00Z');
  $(side + 'Calendar').setAttribute('aria-expanded', 'true');
  $('calendar').hidden = false;
  renderCalendar();
}
function renderCalendar() {
  const panel = $('calendar'), side = calendarSide;
  const nav = node('div', null, 'calendar-nav');
  const previous = node('button', '‹'), next = node('button', '›');
  previous.setAttribute('aria-label', t('Previous month')); next.setAttribute('aria-label', t('Next month'));
  for (const [button, direction] of [[previous,-1],[next,1]]) button.onclick = () => {
    calendarMonth.setUTCMonth(calendarMonth.getUTCMonth() + direction); renderCalendar();
  };
  nav.append(previous, node('strong', calendarMonth.toLocaleString(language, {month:'long',year:'numeric',timeZone:'UTC'})), next);
  const grid = node('div', null, 'calendar-grid');
  const weekday = new Intl.DateTimeFormat(language, {weekday:'short',timeZone:'UTC'});
  for (let i = 0; i < 7; i++) grid.append(node('small', weekday.format(Date.UTC(2024,0,1+i))));
  for (let i = 0; i < (calendarMonth.getUTCDay()+6)%7; i++) grid.append(node('span'));
  const day = new Date(calendarMonth);
  while (day.getUTCMonth() === calendarMonth.getUTCMonth()) {
    const iso = day.toISOString().slice(0,10), button = node('button', day.getUTCDate());
    button.dataset.date = iso;
    button.setAttribute('aria-label', iso);
    button.setAttribute('aria-pressed', String(iso === $(side).value.slice(0,10)));
    button.onclick = () => {
      $(side).value = iso + ' ' + ($(side).value.slice(11) || (side === 'from' ? '00:00' : '23:59'));
      state.rangeDraft = true;
      for (const control of grid.querySelectorAll('button')) control.setAttribute('aria-pressed', String(control === button));
    };
    button.ondblclick = () => {
      $('from').value = iso + ' 00:00'; $('to').value = iso + ' 23:59';
      state.rangeDraft = true;
      closeCalendar(); $('apply').focus();
    };
    grid.append(button); day.setUTCDate(day.getUTCDate()+1);
  }
  panel.replaceChildren(nav, grid, node('small', t('Double-click a date to select the entire day.')));
}
for (const side of ['from','to']) $(side + 'Calendar').onclick = () => openCalendar(side);
document.addEventListener('pointerdown', e => {
  if (!e.target.closest('#calendar, .calendar-button')) closeCalendar();
});
document.addEventListener('keydown', e => {
  if (calendarSide && e.key === 'Escape') { e.preventDefault(); $(calendarSide + 'Calendar').focus(); closeCalendar(); }
});

const helpTexts = {
  language: ['Язык подписей, подсказок и дат в интерфейсе.', 'Language of labels, tips and dates.'],
  zone: ['Часовой пояс календаря, графика и снимков. Сохраняется в этом браузере.', 'Time zone for the calendar, chart and samples. Saved in this browser.'],
  instance: ['Выберите сервер PostgreSQL, историю которого хотите посмотреть.', 'Choose the PostgreSQL instance whose history you want to inspect.'],
  preset: ['Выберите готовый интервал или задайте его границы вручную.', 'Choose a preset or enter the interval manually.'],
  auto: ['Как часто обновлять график в режиме реального времени.', 'How often to reload the chart in live mode.'],
  kind: ['Активные SQL, сессии с открытой транзакцией и фоновые процессы анализируются отдельно.', 'Analyze active SQL, idle transactions or background activity separately.'],
  worker: ['Ограничивает выборку клиентскими, параллельными или фоновыми процессами PostgreSQL.', 'Limit samples to client backends, parallel workers or background processes.'],
  breakdown: ['Цвета графика обозначают классы ожиданий или отдельные события внутри классов.', 'Color the chart by wait class or by individual wait event.'],
  waitClass: ['Оставляет на графике и в рейтингах только выбранный класс ожидания.', 'Restrict the chart and rankings to one wait class.'],
  search: ['Ищет по строкам таблиц, включая текст SQL. Границы графика сохраняются.', 'Search table rows, including SQL text. The chart range stays the same.'],
  sort: ['Меняет порядок строк в рейтингах.', 'Change the ranking order.'],
  custom: ['Введите дату и время до минуты. Двойной щелчок по дню календаря выбирает сутки. Нажмите «Применить период».', 'Enter dates and times to the minute. Double-click a calendar day for a full day, then apply the range.'],
  settings: ['Здесь можно изменить язык интерфейса и часовой пояс.', 'Change the interface language and time zone.'],
  tables: ['Нажмите SQL, сессию или ожидание для детализации. Флажки SQL задают общий фильтр графика и рейтингов.', 'Open SQL, session or wait details by clicking a row label. SQL checkboxes filter the chart and rankings.']
};
const tipBox = node('div', null, 'control-tooltip');
tipBox.id = 'control-tip'; tipBox.hidden = true; tipBox.setAttribute('role','tooltip');
document.body.append(tipBox);
let tipOwner;
function hideTip() {
  tipBox.hidden = true;
  if (tipOwner) tipOwner.removeAttribute('aria-describedby');
  tipOwner = null;
}
function attachHelp(id, target) {
  const button = node('button', '?', 'control-help');
  button.type = 'button'; button.dataset.help = id;
  target.after(button);
  const showTip = () => {
    hideTip(); tipOwner = button;
    tipBox.textContent = helpTexts[id][language === 'ru' ? 0 : 1];
    tipBox.hidden = false;
    button.setAttribute('aria-describedby', tipBox.id);
    const r = button.getBoundingClientRect();
    tipBox.style.left = Math.max(6, Math.min(r.left, innerWidth-tipBox.offsetWidth-6)) + 'px';
    tipBox.style.top = (r.bottom+tipBox.offsetHeight+8 < innerHeight ? r.bottom+4 : Math.max(4,r.top-tipBox.offsetHeight-4)) + 'px';
  };
  button.onmouseenter = button.onfocus = button.onclick = showTip;
  button.onmouseleave = button.onblur = hideTip;
  button.onkeydown = e => { if (e.key === 'Escape') hideTip(); };
}
for (const id of Object.keys(helpTexts)) {
  const target = id === 'settings' ? document.querySelector('.settings') :
    id === 'custom' ? $('apply') : id === 'tables' ? document.querySelector('.analysis h2') : $(id).closest('label');
  attachHelp(id, target);
}
function updateControlHelp() {
  hideTip();
  updateZoneLabels();
  for (const button of document.querySelectorAll('[data-help]'))
    button.setAttribute('aria-label', helpTexts[button.dataset.help][language === 'ru' ? 0 : 1]);
}
window.addEventListener('scroll', hideTip, true);
// Calculate offsets at the start of the selected period, including historical DST.
let zoneLabelKey = '';
function updateZoneLabels() {
  const minute = Math.floor(selectedRange()[0] / 60000);
  const key = language + ':' + minute;
  if (zoneLabelKey === key) return;
  zoneLabelKey = key;
  const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  for (const option of $('zone').options) {
    const zone = option.value || browserZone;
    const parts = new Intl.DateTimeFormat('en', {timeZone: zone, timeZoneName: 'longOffset'}).formatToParts(minute * 60000);
    const value = parts.find(part => part.type === 'timeZoneName').value;
    const offset = value === 'GMT' ? 'UTC+00:00' : value.replace('GMT', 'UTC');
    const label = offset + ' · ' + (option.value || t('Browser time zone') + ' (' + browserZone + ')');
    option.textContent = label;
    $('rangeZone').options[option.index].textContent = label;
  }
}
$('zone').addEventListener('focus', updateZoneLabels);
$('rangeZone').addEventListener('focus', updateZoneLabels);
for (const option of $('preset').options) {
  if (option.value === 'custom') continue;
  const button = node('button', option.textContent);
  button.dataset.i18n = option.dataset.i18n;
  button.onclick = () => { $('preset').value = option.value; $('preset').onchange(); };
  $('quickRanges').append(button);
}
$('rangePicker').ontoggle = () => {
  if ($('rangePicker').open) updateZoneLabels();
  else {
    closeCalendar();
    state.rangeDraft = false;
    updateControls(selectedRange(), true);
  }
};
document.addEventListener('pointerdown', event => {
  if ($('rangePicker').open && !$('rangePicker').contains(event.target)) $('rangePicker').open = false;
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && $('rangePicker').open && !event.defaultPrevented) {
    $('rangePicker').open = false;
    $('rangeSummary').focus();
  }
});

try {
  changeLanguage(localStorage.getItem('pgav-language') || (navigator.language.startsWith('ru') ? 'ru' : 'en'));
  const saved = localStorage.getItem('pgav-theme');
  if (saved === 'light' || saved === 'dark') theme(saved);
} catch (_) { changeLanguage('ru'); }
scheduleRefresh();
overview();
