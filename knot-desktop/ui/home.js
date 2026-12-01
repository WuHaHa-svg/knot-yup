// KnotYup 桌面端首页：局域网发现列表、PIN 弹窗、创建/加入动作。

// ── 局域网发现 ────────────────────────────

// 已渲染项的 DOM 缓存：key = 群 id（群主设备 id）。扫描每 3s 推一次全量列表，
// 已存在的群只原地更新内容、不重建 DOM —— 避免挂载动画(animation:memberIn)反复重播。
const discoveredNodes = new Map();

function renderDiscovered() {
  const box = $('discoveredList');
  const groups = state.discovered.filter((g) => {
    // 过滤本机 IP 的群（同机多实例测试时不显示自己）
    if (state.localIp && g.addr.startsWith(state.localIp + ':')) return false;
    return !state.session || g.addr !== state.session.addr;
  });

  if (groups.length === 0) {
    discoveredNodes.clear();
    box.innerHTML = `
      <div class="discovered-empty">
        <svg class="icon"><use href="#i-devices"/></svg>
        <span>${t('no_discovered')}</span>
      </div>`;
    return;
  }

  const wanted = new Set(groups.map((g) => g.id));
  // 移除已消失的群节点
  for (const [id, node] of discoveredNodes) {
    if (!wanted.has(id)) {
      node.remove();
      discoveredNodes.delete(id);
    }
  }
  // 空态占位存在时清掉（首次从空 → 有）
  const empty = box.querySelector('.discovered-empty');
  if (empty) empty.remove();

  groups.forEach((g, i) => {
    let el = discoveredNodes.get(g.id);
    if (el) {
      // 已存在：只更新内容 + 重绑点击（用最新 g），不动 DOM 结构 → 不重播挂载动画
      el.querySelector('.discovered-name').textContent = g.name;
      el.querySelector('.discovered-addr').textContent = g.addr;
      el.onclick = () => openPinDialog(g);
      return;
    }
    // 新群：创建节点，挂载动画只播这一次
    el = document.createElement('button');
    el.className = 'discovered-item';
    el.style.setProperty('--i', i);
    el.innerHTML = `
      <span class="discovered-dot"></span>
      <div class="discovered-meta">
        <span class="discovered-name">${escapeHtml(g.name)}</span>
        <span class="discovered-addr">${escapeHtml(g.addr)}</span>
      </div>
    `;
    el.onclick = () => openPinDialog(g);
    box.appendChild(el);
    discoveredNodes.set(g.id, el);
  });
}

// ── 加入群（PIN）弹窗：点击发现的群直接弹起 ──

function openPinDialog(group) {
  const modal = $('pinModal');
  const input = $('pinInput');
  $('pinTitle').textContent = t('join_group');
  $('pinName').textContent = group.name;
  $('pinAddr').textContent = group.addr;
  input.value = '';
  modal.classList.remove('hidden');
  setTimeout(() => input.focus(), 50);
  const close = () => {
    modal.classList.add('hidden');
    $('pinJoin').onclick = $('pinCancel').onclick = modal.onclick = null;
  };
  $('pinJoin').textContent = t('btn_join');
  $('pinCancel').textContent = t('confirm_cancel');
  const doJoin = async () => {
    const pin = input.value.trim();
    if (!pin) return toast(t('fill_addr_pin'), 'error');
    $('pinJoin').disabled = true;
    close();
    showLoading(); // Loading 立即出现
    await sleep(500); // 统一入群缓冲
    try {
      await invoke('join_group', { addr: group.addr, pin });
      await refresh();
    } catch (e) {
      hideLoading();
      toast(String(e));
    } finally {
      $('pinJoin').disabled = false;
    }
  };
  $('pinJoin').onclick = doJoin;
  $('pinCancel').onclick = close;
  modal.onclick = (e) => {
    if (e.target === modal) close();
  };
  input.onkeydown = (e) => {
    if (e.key === 'Enter') doJoin();
  };
}

// ── 动作：创建 / 手动加入 ─────────────────

$('btnCreate').onclick = async () => {
  $('btnCreate').disabled = true;
  try {
    const r = await invoke('create_group', {});
    toast(t('group_created', { pin: r.pin }), 'success');
    await refresh();
  } catch (e) {
    toast(String(e));
  } finally {
    $('btnCreate').disabled = false;
  }
};

$('btnJoin').onclick = async () => {
  const addr = $('inputAddr').value.trim();
  const pin = $('inputPin').value.trim();
  if (!addr || !pin) return toast(t('fill_addr_pin'), 'error');
  $('btnJoin').disabled = true;
  showLoading(); // Loading 立即出现
  await sleep(500); // 统一入群缓冲
  try {
    await invoke('join_group', { addr, pin });
    await refresh();
  } catch (e) {
    hideLoading();
    toast(String(e));
  } finally {
    $('btnJoin').disabled = false;
  }
};
$('inputPin').addEventListener('keydown', (e) => e.key === 'Enter' && $('btnJoin').click());
$('inputAddr').addEventListener('keydown', (e) => e.key === 'Enter' && $('btnJoin').click());
