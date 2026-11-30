// 샘플 게임 상점 클라이언트 (바닐라 JS, 빌드 도구 없음)
// 이 코드는 "게임 클라이언트" 역할이다. recommend-api 를 직접 부르지 않고 항상 게임 서버(/api/*)만 부른다.
'use strict';

const $app = document.getElementById('app');
const state = {
  userId: readStore('shop.userId'),
  debug: readStore('shop.debug') !== 'off', // 학습용이라 기본으로 켜 둔다
};

function readStore(k) { try { return localStorage.getItem(k); } catch { return null; } }
function writeStore(k, v) { try { v == null ? localStorage.removeItem(k) : localStorage.setItem(k, v); } catch { /* 무시 */ } }

const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const won = n => Number(n).toLocaleString('ko-KR');
const pct = v => v == null ? '-' : (v * 100).toFixed(2) + '%';
const CATEGORY_KO = { COSTUME: '코스튬', WEAPON_ENHANCE: '무기강화석', PACKAGE: '패키지', CONSUMABLE: '소모품', PET: '펫', MOUNT: '탈것' };

async function api(path, opts = {}) {
  const headers = { 'Content-Type': 'application/json', ...(opts.headers || {}) };
  if (state.userId) headers['X-User-Id'] = state.userId; // 로그인 흉내 (실무: 세션 토큰)
  const res = await fetch('/api' + path, { ...opts, headers });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw Object.assign(new Error(body.message || res.statusText), { code: body.code, status: res.status });
  return body;
}

function toast(msg) {
  const t = document.getElementById('toast');
  t.textContent = msg;
  t.classList.remove('hidden');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => t.classList.add('hidden'), 2500);
}

function banner(meta) {
  const b = document.getElementById('banner');
  if (meta && meta.bffFallback) {
    b.textContent = '⚠ ' + (meta.message || '추천 서버 응답 없음') + ` (${meta.bffFallbackReason})`;
    b.className = 'banner';
  } else if (meta && meta.recFallbackReason === 'SLOT_DISABLED') {
    b.textContent = 'ℹ ' + (meta.message || '운영 설정으로 꺼진 영역입니다');
    b.className = 'banner warn';
  } else if (meta && meta.recFallback) {
    b.textContent = `ℹ 추천 서버 내부 fallback: ${meta.recFallbackReason} (인기도 등으로 대체됨)`;
    b.className = 'banner warn';
  } else {
    b.className = 'banner hidden';
  }
}

// ───────────────── 이벤트 추적 ─────────────────
// impression: 카드가 화면에 50% 이상 보이면 1번. 모아서(배치) 2초마다 또는 10건 쌓이면 보낸다.
// click: 바로 보낸다 (페이지 이동 전에). 구매는 서버가 /api/purchase 처리 중에 직접 기록한다.
// 전송 실패해도 화면 동작은 계속된다 (await 하지 않음).
const tracker = {
  queue: [],
  seen: new Set(), // 같은 응답(requestId)의 같은 상품은 1번만 (서버도 한 번 더 중복 제거한다)
  observer: null,
  push(ev) {
    const key = `${ev.eventType}|${ev.requestId}|${ev.itemId}`;
    if (this.seen.has(key)) return;
    this.seen.add(key);
    this.queue.push(ev);
    if (this.queue.length >= 10) this.flush();
  },
  flush(keepalive = false) {
    if (!this.queue.length || !state.userId) return;
    const events = this.queue.splice(0, this.queue.length);
    fetch('/api/events', {
      method: 'POST', keepalive, // keepalive: 페이지를 떠나는 중에도 전송 완료
      headers: { 'Content-Type': 'application/json', 'X-User-Id': state.userId },
      body: JSON.stringify({ events }),
    }).catch(() => { /* 유실 허용: 화면을 막지 않는다 */ });
  },
  observe(el, ev) {
    if (!this.observer) {
      this.observer = new IntersectionObserver(entries => {
        for (const e of entries) {
          if (!e.isIntersecting) continue;
          this.observer.unobserve(e.target);
          this.push(JSON.parse(e.target.dataset.imp));
        }
      }, { threshold: 0.5 });
    }
    el.dataset.imp = JSON.stringify(ev);
    this.observer.observe(el);
  },
};
setInterval(() => tracker.flush(), 2000);
addEventListener('pagehide', () => tracker.flush(true));

// ───────────────── 화면 ─────────────────
function cardHtml(c) {
  const isDefault = c.source === 'bff_default';
  // 운영 캠페인 고정 노출(PIN) 카드는 디버그와 상관없이 표시한다 (실제 게임에서도 "추천" 대신 "기획전" 같은 라벨을 다는 자리)
  const isPin = c.source === 'campaign_pin';
  return `<div class="card ${isPin ? 'pinned' : ''}" data-item="${c.itemId}" data-pos="${c.position}">
    <span class="pos">#${c.position}${c.oneTime ? ' · 1회성' : ''}${isPin ? ' <span class="badge pin">📌 기획전 고정</span>' : ''}</span>
    <span class="name">${esc(c.name)}</span>
    <span class="cat">${esc(CATEGORY_KO[c.category] || c.category)}</span>
    <span class="price">${won(c.price)} G</span>
    ${state.debug ? `<span class="dbg ${isDefault ? 'default' : ''}">${esc(c.source)}${c.score != null ? ' · ' + c.score.toFixed(4) : ''}</span>` : ''}
  </div>`;
}

function debugHtml(meta, title) {
  if (!state.debug) return '';
  const status = meta.bffFallback ? '<span class="badge bad">2차 fallback (게임 서버 기본 진열)</span>'
    : meta.recFallback ? '<span class="badge warn">1차 fallback (추천 서버 내부)</span>'
    : '<span class="badge ok">정상 추천</span>';
  const rows = [
    ['상태', status],
    ['requestId', esc(meta.requestId)],
    ['modelVersion', esc(meta.modelVersion ?? '-')],
    ['실험', esc(meta.experiment ? `${meta.experiment} / ${meta.experimentGroup} (${meta.algorithm})` : (meta.algorithm || '-'))],
    ['추천 서버 fallback', meta.recFallback ? esc(meta.recFallbackReason) : '아니오'],
    ['게임 서버 fallback', meta.bffFallback ? esc(meta.bffFallbackReason) : '아니오'],
    ['호출 결과', esc(meta.callOutcome) + (meta.callError ? ` <span class="muted">${esc(meta.callError)}</span>` : '')],
    ['추천 API 응답 시간', meta.latencyMs + ' ms'],
    ['기본 진열로 채움', meta.paddedFromDefault + '개'],
    ['보유라서 제외', meta.filteredOwned + '개'],
  ];
  // recommend-api 2단계 필드 (similar 응답이나 구버전 서버에는 없다)
  if (meta.rerankApplied != null) {
    rows.push(['실시간 재랭킹', meta.rerankApplied
      ? `<span class="badge ok">적용</span> <span class="muted">model-server ${esc(meta.modelServerVersion ?? '-')}</span>`
      : `<span class="badge warn">미적용</span> <span class="muted">${esc(meta.rerankReason ?? '-')}</span>`]);
  }
  if (meta.matchedCampaigns) rows.push(['적용 캠페인', meta.matchedCampaigns.length ? esc(meta.matchedCampaigns.join(', ')) : '없음']);
  if (meta.configVersion) rows.push(['운영 설정 버전', esc(meta.configVersion)]);
  return `<div class="panel debug"><h4>🔧 디버그 — ${esc(title)}</h4><div class="kv">
    ${rows.map(([k, v]) => `<span class="k">${k}</span><span>${v}</span>`).join('')}</div></div>`;
}

function bindCards(root, cards, meta, slot) {
  root.querySelectorAll('.card').forEach(el => {
    const c = cards.find(x => String(x.itemId) === el.dataset.item);
    const ctx = { itemId: c.itemId, requestId: meta.requestId, slot, position: c.position };
    tracker.observe(el, { eventType: 'impression', ...ctx });
    el.addEventListener('click', () => {
      tracker.push({ eventType: 'click', ...ctx });
      tracker.flush(true);
      location.hash = `#/item/${c.itemId}?rid=${encodeURIComponent(meta.requestId)}&slot=${slot}&pos=${c.position}`;
    });
  });
}

async function renderUsers() {
  banner(null);
  const users = await api('/users');
  $app.innerHTML = `<h2>유저 선택 (로그인 흉내)</h2>
    <p class="muted">유저마다 실험군(control/treatment)이 recommend-api 의 해시로 정해진다. "신규 유저"는 학습 데이터에 없어서 cold start 로 동작한다.</p>
    <div class="users">${users.map(u => `
      <div class="panel">
        <div><b>${esc(u.nickname)}</b> <span class="muted">#${u.userId}</span></div>
        <div class="muted">${esc(u.description)}</div>
        <div>보유 골드 ${won(u.gold)} G · 보유 상품 ${u.ownedCount}개</div>
        <p><button class="btn" data-login="${u.userId}">이 유저로 입장</button>
           <button class="btn secondary" data-reset="${u.userId}">상태 초기화</button></p>
      </div>`).join('')}</div>`;
  $app.querySelectorAll('[data-login]').forEach(b => b.onclick = () => {
    state.userId = b.dataset.login;
    writeStore('shop.userId', state.userId);
    location.hash = '#/shop/shop_main';
  });
  $app.querySelectorAll('[data-reset]').forEach(b => b.onclick = async () => {
    await api(`/users/${b.dataset.reset}/reset`, { method: 'POST' });
    toast('재화·보유 상품을 초기화했습니다');
    renderUsers();
  });
}

async function renderShop(slot) {
  if (!state.userId) return (location.hash = '#/');
  const v = await api(`/shop?slot=${slot}`);
  banner(v.meta);
  $app.innerHTML = `<h2>${slot === 'shop_main' ? '상점 메인' : '소모품 상점'} <span class="muted">slot=${slot}</span></h2>
    ${debugHtml(v.meta, '추천 응답')}
    <div class="grid">${v.cards.map(cardHtml).join('')}</div>
    ${v.cards.length === 0 ? '<p class="muted">보여줄 상품이 없습니다.</p>' : ''}`;
  bindCards($app, v.cards, v.meta, slot);
}

async function renderItem(itemId, params) {
  if (!state.userId) return (location.hash = '#/');
  const v = await api(`/items/${itemId}`);
  banner(v.meta.bffFallback ? v.meta : null);
  const it = v.item;
  const ctx = { requestId: params.get('rid'), slot: params.get('slot'), position: params.get('pos') ? Number(params.get('pos')) : null };
  const canBuy = it.onSale && !(it.oneTime && it.owned);
  $app.innerHTML = `<p><a href="#/shop/${ctx.slot === 'consumable_shop' ? 'consumable_shop' : 'shop_main'}">← 상점으로</a></p>
    <div class="panel detail">
      <div>
        <h2>${esc(it.name)}</h2>
        <div><span class="badge ok">${esc(CATEGORY_KO[it.category] || it.category)}</span> ${it.oneTime ? '<span class="badge warn">1회성</span>' : ''}
          ${it.owned ? `<span class="badge ok">보유 중 ×${it.ownedCount}</span>` : ''}</div>
        <p class="muted">귀속 정보: requestId=${esc(ctx.requestId || '-')} · slot=${esc(ctx.slot || '-')} · position=${esc(ctx.position ?? '-')}</p>
      </div>
      <div>
        <div style="font-size:22px;font-weight:700">${won(it.price)} G</div>
        <div class="muted">내 골드 ${won(v.user.gold)} G</div>
        <p><button class="btn" id="buy" ${canBuy ? '' : 'disabled'}>${it.oneTime && it.owned ? '이미 보유' : '구매'}</button></p>
      </div>
    </div>
    <h3>연관 상품 <span class="muted">/v1/items/${it.itemId}/similar</span></h3>
    ${debugHtml(v.meta, '연관 상품 응답')}
    <div class="grid" id="similar">${v.similar.map(cardHtml).join('')}</div>`;
  bindCards(document.getElementById('similar'), v.similar, v.meta, v.similarSlot);
  document.getElementById('buy').onclick = async () => {
    try {
      const r = await api('/purchase', { method: 'POST', body: JSON.stringify({ itemId: it.itemId, ...ctx }) });
      toast(`구매 완료: ${r.itemName} (남은 골드 ${won(r.goldAfter)} G)`);
      renderItem(itemId, params);
      updateWho();
    } catch (e) {
      toast(`구매 실패: ${e.message}`);
    }
  };
}

function statsTable(rows, keyTitle) {
  if (!rows.length) return '<p class="muted">아직 이벤트가 없습니다.</p>';
  return `<div class="table-wrap"><table><thead><tr><th>${keyTitle}</th><th>노출</th><th>클릭</th><th>구매</th><th>CTR</th><th>CVR</th></tr></thead>
    <tbody>${rows.map(r => `<tr><td>${esc(r.key)}</td><td>${won(r.impressions)}</td><td>${won(r.clicks)}</td><td>${won(r.purchases)}</td>
      <td>${pct(r.ctr)}</td><td>${pct(r.cvr)}</td></tr>`).join('')}</tbody></table></div>`;
}

let simTimer = null;
async function renderAb() {
  banner(null);
  const traffic = readStore('shop.abTraffic') || 'all';
  const [rep, ops, sim] = await Promise.all([api(`/ab-stats?traffic=${traffic}`), api('/ops'), api('/simulate/status')]);
  const cmp = rep.controlVsTreatment;
  const f = ops.forwarder;
  $app.innerHTML = `<h2>A/B 결과</h2>
    <p class="muted">sample-shop 이 기록한 이벤트 기준. CTR = 클릭/노출, CVR = 구매/클릭. "(none)" = 실험군을 모르는 이벤트 (주로 추천 서버 응답 없음 → 기본 진열).</p>
    <div class="form">
      <label>트래픽<select id="traffic">
        <option value="all">전체</option><option value="real">직접 조작만</option><option value="simulated">시뮬레이터만</option>
      </select></label>
      <button class="btn secondary" id="refresh">새로고침</button>
      <button class="btn secondary" id="resetStats">이벤트 기록 초기화</button>
    </div>
    <div class="panel"><h3>실험군별</h3>${statsTable(rep.byGroup, '실험군')}
      ${cmp ? `<p>treatment vs control CTR lift: <b>${cmp.ctrLift == null ? '-' : (cmp.ctrLift * 100).toFixed(1) + '%'}</b>,
        z = <b>${cmp.ctrZ == null ? '-' : cmp.ctrZ.toFixed(2)}</b> <span class="muted">(|z| &gt; 1.96 이면 대략 95% 수준에서 유의)</span></p>` : ''}
    </div>
    <div class="panel"><h3>실험군 × 슬롯</h3>${statsTable(rep.byGroupAndSlot, '실험군 / 슬롯')}</div>
    <div class="panel"><h3>카드 source 별</h3>${statsTable(rep.bySource, 'source')}</div>
    <h2>트래픽 시뮬레이터</h2>
    <div class="panel">
      <p class="muted">가상 유저가 상점을 열고(실제 추천 API 호출) 선호 카테고리 상품을 더 잘 누른다. 이벤트는 recommend-api 로도 전달되어 다음 학습에 들어간다.</p>
      <div class="form">
        <label>가상 유저 수<input id="simUsers" type="number" value="200" min="1" max="5000"></label>
        <label>유저당 세션<input id="simSessions" type="number" value="3" min="1" max="20"></label>
        <label>소모품 상점 비율<input id="simConsumable" type="number" value="0.2" step="0.1" min="0" max="1"></label>
        <label>신규 유저 비율<input id="simNewUsers" type="number" value="0.1" step="0.05" min="0" max="1"></label>
        <label>seed (선택)<input id="simSeed" type="number" placeholder="랜덤"></label>
        <button class="btn" id="simStart" ${sim.running ? 'disabled' : ''}>시뮬레이션 시작</button>
        <button class="btn secondary" id="simStop" ${sim.running ? '' : 'disabled'}>중지</button>
      </div>
      <div class="kv" style="margin-top:12px" id="simStatus"></div>
    </div>
    <div class="panel debug"><h4>이벤트 전달 (sample-shop → recommend-api ${esc(ops.recommendApi)}/v1/events)</h4><div class="kv">
      <span class="k">로컬 기록</span><span>${won(ops.localEvents)}건</span>
      <span class="k">전달 성공</span><span>${won(f.sent)}</span>
      <span class="k">대기 중</span><span>${won(f.queued)}</span>
      <span class="k">실패 시도 / 버림</span><span>${won(f.failedAttempts)} / ${won(f.dropped)}</span>
      <span class="k">마지막 오류</span><span>${esc(f.lastError || '-')}</span>
    </div></div>`;
  document.getElementById('traffic').value = traffic;
  document.getElementById('traffic').onchange = e => { writeStore('shop.abTraffic', e.target.value); renderAb(); };
  document.getElementById('refresh').onclick = renderAb;
  document.getElementById('resetStats').onclick = async () => {
    if (!confirm('sample-shop 이 기록한 이벤트를 모두 지울까요? (recommend-api 쪽 기록은 그대로)')) return;
    await api('/ab-stats/reset', { method: 'POST' });
    renderAb();
  };
  document.getElementById('simStart').onclick = async () => {
    const num = id => { const v = document.getElementById(id).value; return v === '' ? null : Number(v); };
    try {
      await api('/simulate', { method: 'POST', body: JSON.stringify({ users: num('simUsers'), sessionsPerUser: num('simSessions'), consumableShare: num('simConsumable'), seed: num('simSeed'), newUserShare: num('simNewUsers') }) });
      showSim({ running: true, sessions: 0, plannedSessions: 0, impressions: 0, clicks: 0, purchases: 0, bffFallbackSessions: 0 });
      pollSim();
    } catch (e) { toast(e.message); }
  };
  document.getElementById('simStop').onclick = () => api('/simulate/stop', { method: 'POST' });
  showSim(sim);
  if (sim.running) pollSim();
}

function showSim(s) {
  // 버튼 상태도 상태에 맞춘다 (4단계 리뷰 #11: 시작 후에도 "중지" 가 비활성으로 남아 있었다)
  const startBtn = document.getElementById('simStart'), stopBtn = document.getElementById('simStop');
  if (startBtn) startBtn.disabled = !!s.running;
  if (stopBtn) stopBtn.disabled = !s.running;
  const el = document.getElementById('simStatus');
  if (!el) return;
  el.innerHTML = [
    ['상태', s.running ? '실행 중…' : (s.finishedAt ? '완료' : '대기')],
    ['세션', `${won(s.sessions)} / ${won(s.plannedSessions)}`],
    ['노출 / 클릭 / 구매', `${won(s.impressions)} / ${won(s.clicks)} / ${won(s.purchases)}`],
    ['기본 진열로 본 세션', won(s.bffFallbackSessions)],
    ['신규 유저(학습 데이터에 없음)', won(s.newUsers ?? 0) + '명'],
    ['선호 카테고리 출처', esc(s.preferenceSource)],
    ['오류', esc(s.error || '-')],
  ].map(([k, v]) => `<span class="k">${k}</span><span>${v}</span>`).join('');
}

function pollSim() {
  clearInterval(simTimer);
  simTimer = setInterval(async () => {
    if (!location.hash.startsWith('#/ab')) return clearInterval(simTimer);
    const s = await api('/simulate/status').catch(() => null);
    if (!s) return;
    showSim(s);
    if (!s.running) { clearInterval(simTimer); renderAb(); }
  }, 1000);
}

async function updateWho() {
  const el = document.getElementById('who');
  if (!state.userId) { el.textContent = '로그인 안 함'; return; }
  try {
    const me = await api('/me');
    el.innerHTML = `${esc(me.user.nickname)} #${me.user.userId} · ${won(me.user.gold)} G · 보유 ${me.user.ownedCount} · <a href="#/" id="logout">유저 변경</a>`;
  } catch {
    state.userId = null;
    writeStore('shop.userId', null);
    el.textContent = '로그인 안 함';
  }
}

async function route() {
  tracker.flush();
  const [path, query] = (location.hash.slice(1) || '/').split('?');
  const params = new URLSearchParams(query || '');
  const parts = path.split('/').filter(Boolean);
  document.querySelectorAll('[data-nav]').forEach(a => a.classList.toggle('active',
    a.dataset.nav === (parts[0] === 'shop' ? parts[1] : parts[0])));
  try {
    if (parts[0] === 'shop') await renderShop(parts[1] || 'shop_main');
    else if (parts[0] === 'item') await renderItem(parts[1], params);
    else if (parts[0] === 'ab') await renderAb();
    else await renderUsers();
  } catch (e) {
    $app.innerHTML = `<div class="panel"><b>오류</b>: ${esc(e.message)}</div>`;
  }
  updateWho();
}

const toggle = document.getElementById('debugToggle');
toggle.checked = state.debug;
toggle.onchange = () => { state.debug = toggle.checked; writeStore('shop.debug', state.debug ? 'on' : 'off'); route(); };
addEventListener('hashchange', route);
route();
