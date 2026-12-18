<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<jsp:include page="/wm/common/head.jsp">
	<jsp:param name="title" value="选择网站部署方式"/>
</jsp:include>
<style>
	#deployment {max-width:640px;margin:48px auto;padding:32px;box-shadow:0 1px 12px #0001;color:#263332;background:white}
	#deployment h1 {font-size:26px;margin:0 0 24px;text-align:center}
	#deployment .option {display:block;border:1px solid #dfe5e5;border-radius:6px;padding:18px;margin:14px 0;cursor:pointer}
	#deployment .option:has(:checked) {border-color:#008779;background:#f4fbf9}
	#deployment input[type=radio] {accent-color:#008779;margin-right:8px;vertical-align:middle}
	#deployment strong {font-size:17px;font-weight:600;line-height:1.6}
	#deployment p {margin:6px 0 0 24px;line-height:1.8;color:#556361}
	#deployment fieldset {border:0;padding:0}
	#requirements {display:grid;grid-template-columns:auto 1fr;gap:6px 16px;margin:16px 0;line-height:1.65}
	#requirements dt {font-weight:600}
	#requirements dd {margin:0;color:#556361}
	#server label {display:block;margin:12px 0}
	#server input {margin-top:5px;border-radius:4px}
	#deployment .actions {display:flex;justify-content:flex-end;gap:12px;margin-top:18px}
	#deployment button {margin:0;border-radius:4px}
	#deployment button:disabled {opacity:.65;cursor:wait}
	#deployment [hidden] {display:none}
	#feedback {line-height:1.6;color:#087363;overflow-wrap:anywhere}
	#feedback.error {color:#b53028}
	@media(max-width:720px) {#deployment {margin:0;padding:22px 16px;box-shadow:none}}
</style>
<form id="deployment" method="post">
	<h1>请选择网站部署方式</h1>
	<label class="option">
		<input type="radio" name="mode" value="combined" ${separated ? '' : 'checked'}><strong>管理后台与网站访问部署在一起（默认）</strong>
		<p>管理后台和用户建立的网站都运行在当前服务器上。</p>
	</label>
	<label class="option">
		<input type="radio" name="mode" value="separated" ${separated ? 'checked' : ''}><strong>管理后台与网站访问分离部署</strong>
		<p>管理后台可安装在办公电脑上，网站发布到独立的公网服务器，拥有极高的安全防护能力。</p>
	</label>
	<dl id="requirements" hidden>
		<dt>操作系统</dt>
		<dd>推荐 Ubuntu 24.04 LTS，也支持 CentOS 7 系列（如 7.4、7.9）。<br>CentOS 7 已停止维护，请确保 yum 软件源可用。</dd>
		<dt>参考配置</dt>
		<dd>访问量较小的网站可选 0.5 核 CPU、0.5 GB 内存。</dd>
		<dt>运行环境</dt>
		<dd>Linux x86_64，使用 systemd，系统软件源可用。</dd>
		<dt>首次安装</dt>
		<dd>请使用 root 账号和密码通过 SSH（22 端口）登录。<br>请开放网站访问端口 80，并确保该端口空闲。</dd>
	</dl>
	<fieldset id="server" hidden disabled>
		<label>公网服务器 IP<input class="layui-input" name="host" placeholder="例如 203.0.113.10" autocomplete="off" required></label>
		<label>SSH 登录账号<input class="layui-input" name="username" autocomplete="off" required></label>
		<label>SSH 登录密码<input class="layui-input" name="password" type="password" autocomplete="off" required></label>
	</fieldset>
	<div id="feedback" role="status" aria-live="polite"></div>
	<div class="actions">
		<button type="button" class="layui-btn layui-btn-primary" id="test" hidden>测试连接</button>
		<button type="submit" class="layui-btn" id="next">下一步</button>
	</div>
</form>
<script>
(function () {
	const form = document.getElementById('deployment');
	const requirements = document.getElementById('requirements');
	const server = document.getElementById('server');
	const test = document.getElementById('test');
	const next = document.getElementById('next');
	const feedback = document.getElementById('feedback');
	const local = ${localInstall};

	function displayMode() {
		const separate = form.elements.mode.value === 'separated';
		requirements.hidden = !separate;
		server.hidden = server.disabled = test.hidden = !separate || !local;
		next.disabled = !local && (separate || ${separated});
		next.textContent = separate ? '安装并继续' : '下一步';
		feedback.className = '';
		feedback.textContent = next.disabled ? '请在运行管理后台的电脑上使用 127.0.0.1 配置分离部署。' : '';
	}

	async function submit(testOnly) {
		if (next.disabled || !form.reportValidity()) return;
		const data = Object.fromEntries(new FormData(form));
		data.action = testOnly ? 'test' : 'install';
		form.querySelectorAll('input, button').forEach(item => item.disabled = true);
		feedback.className = '';
		feedback.textContent = testOnly ? '正在测试服务器连接…' :
			(data.mode === 'separated' ? '正在检查服务器并安装网站访问服务，请稍候…' : '正在保存…');
		try {
			const response = await fetch('deployment.do', {
				method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data)
			});
			const result = await response.json();
			if (result.result != 1) {
				feedback.className = 'error';
				feedback.textContent = result.info || '请检查部署配置';
			} else if (testOnly) {
				feedback.textContent = result.info;
			} else {
				location.href = 'selectAttachment.do';
				return;
			}
		} catch (error) {
			feedback.className = 'error';
			feedback.textContent = '未收到安装向导的响应，请检查网络后重试。';
		}
		form.querySelectorAll('input, button').forEach(item => item.disabled = false);
	}

	form.elements.mode.forEach(item => item.addEventListener('change', displayMode));
	window.addEventListener('pageshow', event => {
		if (event.persisted) location.reload();
	});
	test.addEventListener('click', () => submit(true));
	form.addEventListener('submit', event => {event.preventDefault(); submit(false);});
	displayMode();
})();
</script>
<jsp:include page="/wm/common/foot.jsp"/>
