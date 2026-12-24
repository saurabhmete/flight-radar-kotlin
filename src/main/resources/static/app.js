const POLL_MS = 15000;

const radarCanvas = document.getElementById('radar');
const statusEl    = document.getElementById('status');
const flightsEl   = document.getElementById('flights');

let lastFlights    = [];
let flightsAt      = 0;    // when lastFlights arrived (ms)
let lastIdleHtml   = '';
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
  // Between updates, planes keep moving along their track.
  const age = Math.min((Date.now() - flightsAt) / 1000, 60);
  flights.forEach((f, i) => {
    const b     = f.bearing_deg * Math.PI / 180;
    const track = (f.true_track ?? 0) * Math.PI / 180;
    const moved = f.true_track == null ? 0 : (f.velocity || 0) * age / 1000;
    const east  = f.distance_km * Math.sin(b) + moved * Math.sin(track);
    const north = f.distance_km * Math.cos(b) + moved * Math.cos(track);
    const dist  = Math.hypot(east, north) || 1e-6;
    const fr    = Math.min((dist / radarMaxKm) * r, r - 9);
    drawPlane(ctx, cx + fr * east / dist, cy - fr * north / dist,
              f.true_track ?? f.bearing_deg, s * 0.055, i === 0);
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

const MOONS = ['🌑','🌒','🌓','🌔','🌕','🌖','🌗','🌘'];

function weatherKind(code) {
  if (code <= 1) return 'clear';
  if (code === 2) return 'partly';
  if (code === 3) return 'cloudy';
  if (code === 45 || code === 48) return 'fog';
  if (code >= 51 && code <= 57) return 'drizzle';
  if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) return 'rain';
  if ((code >= 71 && code <= 77) || code === 85 || code === 86) return 'snow';
  if (code >= 95) return 'storm';
  return 'cloudy';
}

// n particles spread evenly sideways, with fixed pseudo-random height, speed and phase (the same on every render).
function particles(cls, n, minS, maxS) {
  const rnd = (i, k) => { const v = Math.sin(i * 127.1 + k * 311.7) * 43758.5453; return v - Math.floor(v); };
  return Array.from({ length: n }, (_, i) => {
    const dur = (minS + rnd(i, 2) * (maxS - minS)).toFixed(2);
    return `<i class="${cls}" style="left:${(((i + 0.5) * 0.618) % 1 * 100).toFixed(1)}%;top:${(rnd(i, 4) * 90).toFixed(1)}%;` +
           `animation-duration:${dur}s;animation-delay:-${(rnd(i, 3) * dur).toFixed(2)}s"></i>`;
  }).join('');
}

const CLOUD = '<svg class="cloud" viewBox="0 0 120 70"><path d="M30 66a22 22 0 0 1-3-43.8A32 32 0 0 1 87 25a21 21 0 0 1 4 41z"/></svg>';
const SUN = '<svg class="sun" viewBox="-50 -50 100 100"><circle r="21"/>' +
  Array.from({ length: 8 }, (_, i) => `<path d="M0-29V-43" transform="rotate(${i * 45})"/>`).join('') + '</svg>';

// Animated picture; all motion is CSS, see style.css.
function weatherScene(w) {
  const kind  = weatherKind(w.code);
  const sky   = w.is_day ? SUN : `<span class="moon">${MOONS[Math.round(w.moon_phase * 8) % 8]}</span>`;
  const stars = w.is_day ? '' : `<div class="stars">${particles('star', 18, 2, 5)}</div>`;
  const inner = {
    clear:   stars + sky,
    partly:  stars + sky + CLOUD,
    cloudy:  CLOUD + CLOUD,
    fog:     '<b class="mist"></b>'.repeat(5),
    drizzle: `<div class="fall">${particles('drop', 9, 1.1, 1.7)}</div>${CLOUD}`,
    rain:    `<div class="fall">${particles('drop', 20, 0.6, 1)}</div>${CLOUD}`,
    snow:    `<div class="fall">${particles('flake', 14, 3, 6)}</div>${CLOUD}`,
    storm:   `<div class="fall">${particles('drop', 18, 0.5, 0.9)}</div>` +
             `<svg class="bolt" viewBox="0 0 30 50"><path d="M17 0 2 28h11L9 50l18-31H15z"/></svg>${CLOUD}`,
  }[kind];
  return `<div class="scene scene--${kind}" aria-hidden="true">${inner}</div>`;
}

// How likely you'd actually see a plane right now.
function skyHint(w) {
  if (w.cloud_cover >= 85) return 'Clouded over, planes will be hidden';
  if (w.cloud_cover >= 50) return 'Patchy cloud, planes may be hidden';
  return 'Clear view of the sky';
}

const HOUR_ICONS = { clear: '☀️', partly: '⛅', cloudy: '☁️', fog: '🌫️', drizzle: '🌦️', rain: '🌧️', snow: '🌨️', storm: '⛈️' };
const WET = ['drizzle', 'rain', 'snow', 'storm'];

function hourIcon(h) {
  const kind = weatherKind(h.code);
  if (!h.is_day && kind === 'clear') return '🌙';
  if (!h.is_day && kind === 'partly') return '☁️';
  if (!h.is_day && kind === 'drizzle') return '🌧️';
  return HOUR_ICONS[kind];
}

// The one change worth knowing: when it starts, or when it stops.
function rainHint(w) {
  const isWet  = x => WET.includes(weatherKind(x.code));
  const wetNow = isWet(w);
  for (const h of w.hourly) {
    const pct = h.rain_pct ?? 0;
    if (!wetNow && isWet(h) && pct >= 50) {
      return `${weatherKind(h.code) === 'snow' ? 'Snow' : 'Rain'} likely around ${h.time}`;
    }
    if (wetNow && !isWet(h) && pct < 50) return `Dry from around ${h.time}`;
  }
  return wetNow ? 'Staying wet for the next hours' : '';
}

function forecastHtml(w) {
  if (!w.hourly || !w.hourly.length) return '';
  const hint = rainHint(w);
  return `<div class="forecast">
    ${hint ? `<div class="forecast-hint">${esc(hint)}</div>` : ''}
    <div class="hours">${w.hourly.map(h => `<div class="hour">
      <span class="hour-time">${esc(h.time)}</span>
      <span class="hour-icon" aria-hidden="true">${hourIcon(h)}</span>
      <span class="hour-temp">${Math.round(h.temperature_c)}°</span>
      <span class="hour-rain${(h.rain_pct ?? 0) >= 30 ? ' hour-rain--likely' : ''}">${h.rain_pct == null ? '' : h.rain_pct + '%'}</span>
    </div>`).join('')}</div>
  </div>`;
}

function weatherHtml(w) {
  const sun = w.sunrise && w.sunset ? `Sun ${w.sunrise} – ${w.sunset}` : '';
  return `<section class="weather">
    ${weatherScene(w)}
    <div class="weather-temp">${Math.round(w.temperature_c)}°</div>
    <div class="weather-cond">${esc(w.condition)}</div>
    <div class="weather-meta">Feels like ${Math.round(w.feels_like_c)}° · Wind ${Math.round(w.wind_kmh)} km/h · Humidity ${w.humidity}%</div>
    <div class="weather-meta">${esc([skyHint(w), sun].filter(Boolean).join(' · '))}</div>
    ${forecastHtml(w)}
  </section>`;
}

function renderEmpty(status) {
  const msg = status === 'unavailable' ? 'Live flight data unavailable, retrying' : 'No flights overhead';
  const html = `<div class="idle"><div class="empty">${msg}</div>${weather ? weatherHtml(weather) : ''}</div>`;
  // Leave the page alone when nothing changed, so that the animation doesn't restart.
  if (html === lastIdleHtml && flightsEl.querySelector('.idle')) return;
  lastIdleHtml = html;
  flightsEl.innerHTML = html;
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
    flightsAt   = Date.now();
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
setInterval(() => { if (!document.hidden && lastFlights.length) drawRadar(lastFlights); }, 1000);
// Don't poll from background tabs; catch up as soon as the page is visible again.
setInterval(() => { if (!document.hidden) load(); }, POLL_MS);
document.addEventListener('visibilitychange', () => { if (!document.hidden) load(); });
