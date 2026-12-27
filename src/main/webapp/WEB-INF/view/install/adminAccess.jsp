<%@ page contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<jsp:include page="/wm/common/head.jsp">
	<jsp:param name="title" value="管理后台访问方式"/>
</jsp:include>
<form id="access" style="max-width:620px;margin:8vh auto;padding:24px;line-height:2">
	<h1>管理后台访问方式</h1>
	<p>网站访问服务器 IP 为 <c:out value="${websiteHost}"/></p>
	<p><label><input type="radio" name="mode" value="direct" checked> 直接使用管理后台的地址登录</label></p>
	<p>您可以从本机或内网登录，也可以自行配置公网地址或独立域名，直接访问管理后台。</p>
	<p><label><input type="radio" name="mode" value="public"> 像访问网站一样，从互联网打开后台登录页</label></p>
	<p>任何人都可以在浏览器中输入后台网址，打开登录页。使用有相应权限的账号登录后，才能管理网站。</p>
	<label id="address" hidden>网站服务器能连接到的管理后台地址和端口
		<input name="target" class="layui-input" placeholder="192.168.1.20:8085" disabled required>
	</label>
	<p id="feedback" role="status"></p>
	<a href="deployment.do" class="layui-btn layui-btn-primary">上一步</a>
	<button type="submit" class="layui-btn">下一步</button>
</form>
<script>
const form = document.getElementById('access');
form.onchange = function () {
	const direct = form.elements.mode.value === 'direct';
	document.getElementById('address').hidden = direct;
	form.elements.target.disabled = direct;
};
form.onsubmit = async function (event) {
	event.preventDefault();
	const button = form.querySelector('button');
	const feedback = document.getElementById('feedback');
	button.disabled = true;
	feedback.textContent = '正在保存后台访问设置…';
	try {
		const response = await fetch('adminAccess.do', {method:'POST', body:new URLSearchParams(new FormData(form))});
		const result = await response.json();
		if (result.result == 1) location.href = 'selectAttachment.do';
		else feedback.textContent = result.info;
	} catch (error) {
		feedback.textContent = '未收到响应，请检查网络后重试。';
	}
	button.disabled = false;
};
</script>
<jsp:include page="/wm/common/foot.jsp"/>
