const refresh = document.querySelector('#refresh');
const summary = document.querySelector('#health-summary');
const readings = document.querySelectorAll('[data-service]');
refresh.hidden = false;

function show(service, status) {
  const reading = document.querySelector(`[data-service="${service}"]`);
  reading.textContent = status;
  reading.dataset.state = status;
}

async function checkHealth() {
  refresh.disabled = true;
  refresh.textContent = 'Checking…';
  summary.textContent = 'Checking backend services…';
  readings.forEach(reading => show(reading.dataset.service, 'Unknown'));
  try {
    const response = await fetch('/api/v1/health', {
      cache: 'no-store', signal: AbortSignal.timeout(4000)
    });
    if (!response.ok) throw new Error('Health endpoint unavailable');
    const health = await response.json();
    const names = ['user', 'listing', 'trade'];
    if (!names.every(name => ['UP', 'DOWN'].includes(health.services?.[name]?.status))) {
      throw new Error('Incomplete health response');
    }
    show('gateway', 'UP');
    names.forEach(name => show(name, health.services[name].status));
    const allUp = names.every(name => health.services[name].status === 'UP');
    summary.textContent = `${allUp ? 'All demo services are reachable.' : 'Some demo services are down.'} Checked ${new Date().toLocaleTimeString()}.`;
  } catch {
    show('gateway', 'Unreachable');
    summary.textContent = 'Health endpoint unavailable. Backend status is unknown; try refreshing.';
  } finally {
    refresh.disabled = false;
    refresh.textContent = 'Refresh status';
  }
}

refresh.addEventListener('click', checkHealth);
checkHealth();
setInterval(() => {
  if (!document.hidden && !refresh.disabled) checkHealth();
}, 30000);
