const POLL_MS = 15000;

const radarCanvas = document.getElementById('radar');
const statusEl    = document.getElementById('status');
const flightsEl   = document.getElementById('flights');

let lastFlights    = [];
let currentRdrSize = 0;
let radarMaxKm     = 20;   // sent by the backend
let expandedId     = null; // icao24 of the card the user opened (mobile/tablet); null = closest
let weather        = null;
let lastStatus     = 'ok';

// ── Utils ───────────────────────────────────────────

const mono = "'SF Mono','Fira Code','Consolas',monospace";

function ftStr(m)  { return m == null ? null : Math.round(m * 3.28084).toLocaleString() + ' ft'; }
function kmhStr(v) { return v == null ? null : Math.round(v * 3.6) + ' km/h'; }
function kmStr(k)  { return k == null ? '' : k.toFixed(1) + ' km'; }

function code(iata, icao) {
  return (iata && iata.trim()) || (icao && icao.trim()) || null;
}

const COMPASS = ['N','NNE','NE','ENE','E','ESE','SE','SSE','S','SSW','SW','WSW','W','WNW','NW','NNW'];
function compass(deg) { return COMPASS[Math.round(deg / 22.5) % 16]; }

// "Look NE · 32° up"
function lookStr(f) {
  return `Look ${compass(f.bearing_deg)} · ${Math.round(f.elevation_deg)}° up`;
}

// Below ~1.5 m/s (300 ft/min) counts as level flight.
function climbStr(v) {
  if (v == null || Math.abs(v) < 1.5) return '';
  return v > 0 ? ' ↑' : ' ↓';
}

function esc(s) {
  return String(s ?? '')
    .replace(/&/g,'&amp;').replace(/</g,'&lt;')
    .replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}

function isDesktop() { return window.innerWidth >= 1024; }

function radarSize() {
  const w = window.innerWidth;
  if (w >= 1440) return 160;
  if (w >= 1024) return 130;
  if (w >= 640)  return 110;
  return 88;
}

// ── Radar ───────────────────────────────────────────

function initRadar() {
  const size = radarSize();
  if (size === currentRdrSize) return;
  currentRdrSize = size;
  const dpr = window.devicePixelRatio || 1;
  radarCanvas.width  = size * dpr;
  radarCanvas.height = size * dpr;
  radarCanvas.style.width  = size + 'px';
  radarCanvas.style.height = size + 'px';
  radarCanvas.getContext('2d').scale(dpr, dpr);
}

function drawRadar(flights) {
  const ctx = radarCanvas.getContext('2d');
  const s   = currentRdrSize;
  const cx  = s / 2, cy = s / 2, r = cx - 6;

  ctx.clearRect(0, 0, s, s);

  // Clipped background + rings
  ctx.save();
  ctx.beginPath(); ctx.arc(cx, cy, r, 0, Math.PI * 2); ctx.clip();

  ctx.fillStyle = '#080808';
  ctx.fillRect(0, 0, s, s);

  // Range rings
  [0.25, 0.5, 0.75, 1].forEach(frac => {
    ctx.beginPath();
    ctx.arc(cx, cy, frac * r, 0, Math.PI * 2);
    ctx.strokeStyle = 'rgba(255,255,255,0.06)';
    ctx.setLineDash([2, 4]); ctx.lineWidth = 0.6; ctx.stroke();
    ctx.setLineDash([]);
  });

  // Crosshairs
  ctx.strokeStyle = 'rgba(255,255,255,0.04)'; ctx.lineWidth = 0.5;
  for (let d = 0; d < 360; d += 45) {
    const rad = d * Math.PI / 180;
    ctx.beginPath(); ctx.moveTo(cx, cy);
    ctx.lineTo(cx + r * Math.sin(rad), cy - r * Math.cos(rad));
    ctx.stroke();
  }
  ctx.restore();

  // Outer ring
  ctx.beginPath(); ctx.arc(cx, cy, r, 0, Math.PI * 2);
  ctx.strokeStyle = 'rgba(255,255,255,0.1)'; ctx.lineWidth = 1; ctx.stroke();

  // N label
  ctx.fillStyle = 'rgba(255,255,255,0.2)';
  ctx.font = `${Math.max(8, Math.round(s * 0.09))}px system-ui`;
  ctx.textAlign = 'center'; ctx.textBaseline = 'bottom';
  ctx.fillText('N', cx, cy - r + 2);

  // Observer
  ctx.beginPath(); ctx.arc(cx, cy, 2.5, 0, Math.PI * 2);
  ctx.fillStyle = '#f0a020'; ctx.fill();

  // Flights
  flights.forEach((f, i) => {
    const b   = f.bearing_deg;
    const fr  = Math.min((f.distance_km / radarMaxKm) * r, r - 9);
    const rad = b * Math.PI / 180;
    const fx  = cx + fr * Math.sin(rad);
    const fy  = cy - fr * Math.cos(rad);
    drawPlane(ctx, fx, fy, f.true_track ?? b, s * 0.055, i === 0);
  });
}

function drawPlane(ctx, x, y, deg, sz, primary) {
  ctx.save(); ctx.translate(x, y); ctx.rotate(deg * Math.PI / 180);
  ctx.fillStyle = primary ? '#f0a020' : 'rgba(200,200,200,0.75)';

  ctx.beginPath(); // fuselage
  ctx.moveTo(0, -sz); ctx.lineTo(sz*.18, sz*.25); ctx.lineTo(0, 0);
  ctx.lineTo(-sz*.18, sz*.25); ctx.closePath(); ctx.fill();

  ctx.beginPath(); // wings
  ctx.moveTo(0, -sz*.1); ctx.lineTo(-sz*.9, sz*.35);
  ctx.lineTo(-sz*.12, sz*.2); ctx.lineTo(sz*.12, sz*.2);
  ctx.lineTo(sz*.9, sz*.35); ctx.closePath(); ctx.fill();

  ctx.beginPath(); // tail
  ctx.moveTo(0, sz*.35); ctx.lineTo(-sz*.42, sz*.9);
  ctx.lineTo(sz*.42, sz*.9); ctx.closePath(); ctx.fill();

  ctx.restore();
}

// ── Card templates ──────────────────────────────────

function imgAttrs(f) {
  const isPhoto = f.aircraft_image_type === 'EXACT';
  const src = esc(f.aircraft_image_url || '/static/aircraft/plane.svg');
  const cls = isPhoto ? 'photo' : 'silhouette';
  const rot = (!isPhoto && f.true_track != null)
    ? ` style="transform:rotate(${Math.round(f.true_track)}deg)"` : '';
  return { src, cls, rot };
}

function statsHtml(f) {
  const parts = [f.altitude == null ? null : ftStr(f.altitude) + climbStr(f.vertical_rate), kmhStr(f.velocity), kmStr(f.distance_km)].filter(Boolean);
  return parts.map((p, i) =>
    `<span class="stat">${esc(p)}</span>${i < parts.length - 1 ? '<span class="stat-sep">·</span>' : ''}`
  ).join('');
}

// Full card (primary on all screens, all cards on desktop)
function fullCard(f) {
  const { src, cls, rot } = imgAttrs(f);
  const cs   = esc((f.callsign || '').trim() || (f.icao24 || '').trim());
  const icao = esc((f.icao24 || '').trim());
  const op  = (f.operator_name || '').trim();
  const ac  = (f.aircraft_name_short || f.aircraft_name_full || f.aircraft_type_icao || '').trim();
  const dep = code(f.departure_iata, f.departure);
  const arr = code(f.arrival_iata,   f.arrival);
  const dn  = (f.departure_name || '').trim();
  const an  = (f.arrival_name   || '').trim();
  const st  = statsHtml(f);

  return `<div class="card">
    <div class="card-img"><img class="${cls}" src="${src}" alt=""${rot}/></div>
    <div class="card-body">
      <div class="card-head">
        <div class="cs-row">
          <span class="callsign">${cs}</span>
          ${icao ? `<span class="icao24">${icao}</span>` : ''}
        </div>
        ${ac ? `<span class="aircraft-type">${esc(ac)}</span>` : ''}
      </div>
      ${op ? `<div class="operator-name">${esc(op)}</div>` : ''}
      ${dep && arr ? `
        <div class="route">
          <span class="route-code">${esc(dep)}</span>
          <div class="route-line"></div>
          <div class="route-arrow"></div>
          <span class="route-code">${esc(arr)}</span>
        </div>
        ${(dn || an) ? `<div class="route-names">
          <span>${esc(dn || dep)}</span>
          <span>${esc(an || arr)}</span>
        </div>` : ''}
      ` : ''}
      ${st ? `<div class="stats">${st}</div>` : ''}
      <div class="look">${esc(lookStr(f))}</div>
    </div>
  </div>`;
}

// Compact card (secondary on mobile/tablet)
function compactCard(f) {
  const { src, cls, rot } = imgAttrs(f);
  const cs   = esc((f.callsign || '').trim() || (f.icao24 || '').trim());
  const icao = esc((f.icao24 || '').trim());
  const dep  = code(f.departure_iata, f.departure);
  const arr  = code(f.arrival_iata,   f.arrival);
  const op   = (f.operator_name || '').trim();
  const ac   = (f.aircraft_name_short || f.aircraft_name_full || f.aircraft_type_icao || '').trim();
  const meta = [op, ac].filter(Boolean).join(' · ');

  return `<div class="card card--compact">
    <div class="thumb"><img class="${cls}" src="${src}" alt=""${rot}/></div>
    <div class="info">
      <div class="compact-top">
        <span class="cs-sm">${cs}</span>
        ${icao ? `<span class="icao24-sm">${icao}</span>` : ''}
        ${dep && arr ? `<span class="route-compact">${esc(dep)} → ${esc(arr)}</span>` : ''}
        <span class="km">${esc(kmStr(f.distance_km))}</span>
      </div>
      <div class="compact-bot">
        ${meta ? `<span class="compact-meta">${esc(meta)}</span>` : '<span></span>'}
        ${ftStr(f.altitude) ? `<span class="compact-alt">${esc(ftStr(f.altitude) + climbStr(f.vertical_rate))}</span>` : ''}
      </div>
    </div>
  </div>`;
}

const WEATHER_ICONS = [
  [[0, 1], '☀️', '🌙'], [[2], '⛅', '☁️'], [[3], '☁️', '☁️'], [[45, 48], '🌫️', '🌫️'],
  [[51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82], '🌧️', '🌧️'],
  [[71, 73, 75, 77, 85, 86], '🌨️', '🌨️'], [[95, 96, 99], '⛈️', '⛈️'],
];
const MOONS = ['🌑','🌒','🌓','🌔','🌕','🌖','🌗','🌘'];

function weatherIcon(w) {
  const hit = WEATHER_ICONS.find(([codes]) => codes.includes(w.code));
  if (!hit) return '';
  // On a clear night show the actual moon phase.
  if (!w.is_day && hit[2] === '🌙') return MOONS[Math.round(w.moon_phase * 8) % 8];
  return w.is_day ? hit[1] : hit[2];
}

// How likely you'd actually see a plane right now.
function skyHint(w) {
  if (w.cloud_cover >= 85) return 'Clouded over, planes will be hidden';
  if (w.cloud_cover >= 50) return 'Patchy cloud, planes may be hidden';
  return 'Clear view of the sky';
}

function weatherHtml(w) {
  const sun = w.sunrise && w.sunset ? `Sun ${w.sunrise} – ${w.sunset}` : '';
  return `<section class="weather">
    <div class="weather-icon" aria-hidden="true">${weatherIcon(w)}</div>
    <div class="weather-temp">${Math.round(w.temperature_c)}°</div>
    <div class="weather-cond">${esc(w.condition)}</div>
    <div class="weather-meta">Feels like ${Math.round(w.feels_like_c)}° · Wind ${Math.round(w.wind_kmh)} km/h · Humidity ${w.humidity}%</div>
    <div class="weather-meta">${esc([skyHint(w), sun].filter(Boolean).join(' · '))}</div>
  </section>`;
}

function renderEmpty(status) {
  const msg = status === 'unavailable' ? 'Live flight data unavailable, retrying' : 'No flights overhead';
  flightsEl.innerHTML = `<div class="idle"><div class="empty">${msg}</div>${weather ? weatherHtml(weather) : ''}</div>`;
}

function renderFlights(flights, status) {
  if (!flights.length) {
    renderEmpty(status);
    return;
  }

  if (isDesktop()) {
    flightsEl.innerHTML = flights.map(fullCard).join('');
  } else {
    // Follow the opened aircraft even when the order changes; fall back to the closest.
    const expandedIdx = Math.max(0, flights.findIndex(f => f.icao24 === expandedId));

    flightsEl.innerHTML = flights.map((f, i) => {
      if (i === expandedIdx) {
        return `<div class="card-slot" data-idx="${i}">${fullCard(f)}</div>`;
      } else {
        return `<div class="card-slot card-slot--tap" data-idx="${i}">${compactCard(f)}</div>`;
      }
    }).join('');

    // Click any non-expanded card to expand it
    flightsEl.querySelectorAll('.card-slot').forEach(slot => {
      slot.addEventListener('click', () => {
        const idx = parseInt(slot.dataset.idx);
        if (idx !== expandedIdx) {
          expandedId = flights[idx].icao24;
          renderFlights(lastFlights, lastStatus);
          flightsEl.children[idx]?.classList.add('card-slot--opened');
        }
      });
    });
  }

  flightsEl.querySelectorAll('img').forEach(img => {
    img.onerror = function() {
      this.onerror = null;
      this.src = '/static/aircraft/plane.svg';
      this.className = 'silhouette';
      this.style.transform = '';
    };
  });
}

// ── Load & poll ─────────────────────────────────────

async function loadWeather() {
  try {
    const res = await fetch('/api/weather');
    weather = res.ok ? await res.json() : null;
  } catch { weather = null; }
}

let loading = false;

async function load() {
  if (loading) return; // a slow response must not pile up requests
  loading = true;
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 12000);
  try {
    const res = await fetch('/api/flights/nearby?limit=3', { signal: abort.signal });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const data = await res.json();
    lastFlights = data.flights || [];
    lastStatus  = data.status || 'ok';
    radarMaxKm  = data.radar_range_km || radarMaxKm;

    if (!lastFlights.length) await loadWeather();

    drawRadar(lastFlights);
    renderFlights(lastFlights, lastStatus);

    const t = new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    statusEl.textContent =
      lastStatus === 'unavailable' ? `no live data · ${t}` :
      lastStatus === 'stale'       ? `${lastFlights.length} overhead · delayed · ${t}` :
                                     `${lastFlights.length} overhead · ${t}`;
  } catch (e) {
    statusEl.textContent = `connection problem: ${e.message}`;
  } finally {
    clearTimeout(timer);
    loading = false;
  }
}

// ── Resize ──────────────────────────────────────────

let resizeTimer;
window.addEventListener('resize', () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    initRadar();
    drawRadar(lastFlights);
    renderFlights(lastFlights, lastStatus);
  }, 120);
});

// ── Boot ────────────────────────────────────────────

initRadar();
drawRadar([]);
load();
// Don't poll from background tabs; catch up as soon as the page is visible again.
setInterval(() => { if (!document.hidden) load(); }, POLL_MS);
document.addEventListener('visibilitychange', () => { if (!document.hidden) load(); });
