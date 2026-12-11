'use strict';

const el = id => document.getElementById(id);
const labels = {
  invalid_admin_password: '管理员密码不正确。',
  too_many_attempts: '尝试次数过多，请稍后再登录。',
  admin_sign_in_required: '请重新登录后台。',
  invalid_account_credentials: '请填写账号和登录密码。更换账号时请重新填写密码和 PIN。',
  invalid_operation_pin: '请填写在比亚迪官方 APP 中设置的六位操作 PIN。',
  invalid_vin: '请输入有效的 17 位 VIN。',
  vehicle_selection_required: '账号有多辆车，请填写目标车辆的 VIN。',
  vehicle_not_found: '账号的车辆列表中没有这个 VIN。',
  account_not_configured: '请先校验并保存比亚迪账号。',
  invalid_report_time: '车辆上报时间无效。',
  vehicle_busy: '网关正在处理其他车云请求，请稍后再试。',
  upstream_rejected: '比亚迪服务拒绝了请求。',
  temporarily_unavailable: '操作暂时无法完成，请检查网关和网络。'
};

let config;

function note(id, message, failed = false) {
  el(id).textContent = message;
  el(id).dataset.error = String(failed);
}

function showLogin() {
  config = null;
  el('token').value = '';
  el('token-reveal').hidden = true;
  el('account-form').reset();
  note('account-note', '');
  note('token-note', '');
  note('account-health', '');
  el('account-notification').textContent = '';
  el('dashboard').hidden = true;
  el('logout').hidden = true;
  el('login').hidden = false;
  el('admin-password').focus();
}

function badge(id, active, text) {
  el(id).textContent = active ? text : '待配置';
  el(id).dataset.ready = String(active);
}

function showDashboard(updated) {
  config = updated;
  el('login').hidden = true;
  el('dashboard').hidden = false;
  el('logout').hidden = false;
  el('username').value = updated.username || '';
  el('authorized').checked = updated.authorized ?? true;
  el('vin').value = updated.vin || '';
  for (const id of ['password', 'pin']) {
    el(id).placeholder = updated.accountConfigured ? '同一账号留空沿用原值' : '';
    el(id).required = !updated.accountConfigured;
  }
  badge('account-state', updated.accountConfigured, '已保存');
  updateTokenState(updated.tokenConfigured);
  el('check-status').disabled = !updated.accountConfigured;
  showAccountHealth(updated.accountHealth);
}

function showAccountHealth(health) {
  if (!health) return;
  const statuses = {
    not_configured: '保存账号后启动检查。',
    pending: '等待首次检查。',
    healthy: '账号可用。',
    recovered: '账号已自动恢复。',
    check_unavailable: '本次检查未能确认账号状态。',
    recovery_failed: '账号自动恢复失败。'
  };
  const notifications = {
    disabled: '未配置 Server 酱通知',
    ready: '已启用 Server 酱通知',
    sent: 'Server 酱已接收本次告警',
    retry_pending: '通知发送失败，等待重试'
  };
  let message = statuses[health.state] || '账号状态未知。';
  if (health.upstreamCode) message += ` 比亚迪返回代码 ${health.upstreamCode}。`;
  else if (health.reason && labels[health.reason]) message += ' ' + labels[health.reason];
  if (health.checkedAt) message += ' 最近检查 ' + new Date(health.checkedAt).toLocaleString('zh-CN') + '。';
  note('account-health', message, health.state === 'recovery_failed');
  el('account-notification').textContent = notifications[health.notification] || '';
}

function updateTokenState(ready) {
  badge('token-state', ready, '已生成');
  el('generate-token').textContent = ready ? '重新生成令牌' : '生成令牌';
}

async function api(path, body) {
  const options = { cache: 'no-store', credentials: 'same-origin' };
  if (body !== undefined) {
    options.method = 'POST';
    options.headers = { 'Content-Type': 'application/json', 'X-QCBY-Admin': '1' };
    options.body = JSON.stringify(body);
  }
  const response = await fetch(`api/${path}`, options);
  const data = await response.json();
  if (!response.ok) {
    let message = labels[data.error] || '请求失败，请检查网关服务。';
    if (data.upstreamCode) message += `（代码 ${data.upstreamCode}）`;
    if (data.upstreamCode === '25') message += ' 请检查授权账号是否已在官方 APP 中设置操作 PIN。';
    if (response.status === 401 && path !== 'login') {
      showLogin();
      note('login-note', message, true);
    }
    throw new Error(message);
  }
  return data;
}

async function perform(button, messageId, waiting, work) {
  button.disabled = true;
  note(messageId, waiting);
  try {
    await work();
  } catch (error) {
    note(messageId, error.message || '请求失败。', true);
  } finally {
    button.disabled = false;
  }
}

el('login-form').addEventListener('submit', event => {
  event.preventDefault();
  perform(event.submitter, 'login-note', '正在登录…', async () => {
    const password = el('admin-password').value;
    el('admin-password').value = '';
    showDashboard(await api('login', { password }));
    note('login-note', '');
  });
});

el('account-form').addEventListener('submit', event => {
  event.preventDefault();
  perform(event.submitter, 'account-note', '正在登录比亚迪并校验操作 PIN…', async () => {
    const updated = await api('account', {
      username: el('username').value.trim(), password: el('password').value, pin: el('pin').value,
      authorized: el('authorized').checked, vin: el('vin').value.trim().toUpperCase()
    });
    el('password').value = '';
    el('pin').value = '';
    showDashboard(updated);
    note('account-note', '账号及操作 PIN 校验通过，配置已保存。');
  });
});

el('check-status').addEventListener('click', event => {
  perform(event.currentTarget, 'account-note', '正在读取车况…', async () => {
    const report = await api('status');
    const time = new Date(report.reportedAt).toLocaleString('zh-CN');
    note('account-note', `${report.fresh ? '已获取有效车况' : '已读取车况，数据较旧'}。车辆上报时间 ${time}。`);
  });
});

el('generate-token').addEventListener('click', event => {
  if (config.tokenConfigured && !window.confirm('重新生成后旧令牌会立即失效，需要在 ESP32 上更新。继续吗？')) return;
  perform(event.currentTarget, 'token-note', '正在生成…', async () => {
    const { token } = await api('token', {});
    config.tokenConfigured = true;
    updateTokenState(true);
    el('token').value = token;
    el('token-reveal').hidden = false;
    note('token-note', '请复制保存，并同步更新设备配置。');
  });
});

el('copy-token').addEventListener('click', async () => {
  try {
    await navigator.clipboard.writeText(el('token').value);
    note('token-note', '已复制令牌。');
  } catch {
    el('token').select();
    note('token-note', '请手动复制所选令牌。');
  }
});

el('logout').addEventListener('click', event => {
  const messageId = el('token-reveal').hidden ? 'account-note' : 'token-note';
  perform(event.currentTarget, messageId, '正在退出…', async () => {
    await api('logout', {});
    showLogin();
  });
});

api('config').then(showDashboard).catch(() => {
  showLogin();
  note('login-note', '');
});

setInterval(async () => {
  if (!config || document.hidden) return;
  try {
    const health = await api('account-health');
    if (config) showAccountHealth(health);
  } catch {
    // An expired admin session is handled by api(); a network failure can wait for the next poll.
  }
}, 30_000);
