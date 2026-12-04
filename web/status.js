// Live service health on the project page. Labels come from the string tables; data-state keeps the raw state for styling.
import {t, locale} from './app/i18n/index.js';

export function initStatus() {
  const refresh = document.querySelector('#refresh');
  const summary = document.querySelector('#health-summary');
  const readings = document.querySelectorAll('[data-service]');
  const results = new Map();     // service -> raw state
  let summaryKey = null, checkedAt = null;
  refresh.hidden = false;

  function paint() {
    for (const reading of readings) {
      const state = results.get(reading.dataset.service) || 'Unknown';
      reading.textContent = t(`about.state.${state}`);
      reading.dataset.state = state;
    }
    if (summaryKey) summary.textContent = t(summaryKey) + (checkedAt ? ' ' + t('about.health.checked', {time: new Date(checkedAt).toLocaleTimeString(locale())}) : '');
  }

  function show(service, state) { results.set(service, state); }

  async function checkHealth() {
    refresh.disabled = true;
    refresh.textContent = '…';
    summaryKey = 'about.health.checking'; checkedAt = null;
    readings.forEach(reading => show(reading.dataset.service, 'Unknown'));
    paint();
    try {
      const response = await fetch('/api/v1/health', {cache: 'no-store', signal: AbortSignal.timeout(4000)});
      if (!response.ok) throw new Error('Health endpoint unavailable');
      const health = await response.json();
      const names = ['user', 'listing', 'trade'];
      if (!names.every(name => ['UP', 'DOWN'].includes(health.services?.[name]?.status))) throw new Error('Incomplete health response');
      show('gateway', 'UP');
      names.forEach(name => show(name, health.services[name].status));
      summaryKey = names.every(name => health.services[name].status === 'UP') ? 'about.health.allUp' : 'about.health.someDown';
      checkedAt = Date.now();
    } catch {
      show('gateway', 'Unreachable');
      summaryKey = 'about.health.unavailable';
    } finally {
      refresh.disabled = false;
      refresh.textContent = t('about.health.refresh');
      paint();
    }
  }

  refresh.addEventListener('click', checkHealth);
  checkHealth();
  setInterval(() => { if (!document.hidden && !refresh.disabled) checkHealth(); }, 30000);
  return {redraw() { refresh.textContent = t('about.health.refresh'); paint(); }};
}
