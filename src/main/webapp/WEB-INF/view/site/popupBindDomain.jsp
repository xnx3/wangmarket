<%@page import="com.xnx3.j2ee.Global"%>
<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@page import="com.xnx3.wangmarket.admin.G"%>
<jsp:include page="../iw/common/head.jsp">
	<jsp:param name="title" value="绑定域名"/>
</jsp:include>


<style>
ul{
	padding:10px;
}
li{
	list-style-type: decimal;
	padding-bottom: 10px;
}
.shuoming{
	font-size: 12px; 
	color: gray;
}
</style>
<div style="padding-left: 25px; background: #FFFFFF;">
	<ul>
		<li>
			设置你想绑定的域名 <span onclick="window.open('${bindDomainRegUrl}');" style=" padding-left: 15px; color: blue; text-decoration: underline; font-size: 12px; cursor:pointer;">没有？点此立即注册一个域名</span>
			<div style="margin-top: 10px; ">
				<input type="text" style="width:240px; float: left;" name="domain" id="domain" lay-verify="domain" autocomplete="off" placeholder="输入您的域名" class="layui-input" value="${site.bindDomain }">
				<button onclick="submitButton();" class="layui-btn">立即绑定</button>
			</div>
			<div class="shuoming">填写格式如： ${bindDomainDemo }</div>
		</li>
		<li>
			将上面绑定的域名，做 CNAME 记录解析至：
			<br/> <div clas="ignore" style="padding-left:10px; padding-top: 5px; max-height: 18px;">${cnameDomain}</div>
		</li>
		<li>
			等待十分钟，访问域名，便可见效果
		</li>
	</ul>
	
	<div style="color:gray; padding-bottom: 5px; font-size:14px;">
		提示：
		<br/>&nbsp;1. 中文域名无法绑定
		<br/>&nbsp;2. 如果您想解除域名绑定，可<a href="javascript:bindDomain('');" style="padding:2px; cursor:pointer; color: blue; text-decoration: underline;">点击此处取消绑定</a>
	</div>
</div>


<script>
try{
	//自适应弹出层大小
	var index = parent.layer.getFrameIndex(window.name); //获取窗口索引
	parent.layer.iframeAuto(index);
}catch(err){}


//点击保存的按钮
function submitButton(){
	if(document.getElementById('domain').value.length == 0){
		msg.failure("尚未输入");
		return;
	}
	
	bindDomain(document.getElementById('domain').value);
}

function bindDomain(newDomain){
	// 用户可能先改了输入框再点击解绑，确认时必须使用打开窗口时的主域名。
	var oldDomain = document.getElementById('domain').defaultValue;
	if(oldDomain == newDomain){
		if(oldDomain == ''){
			//还未绑定域名时，点击的取消绑定
			msg.info('尚未绑定，无需解绑。');
		}else{
			msg.success('您已绑定了');
		}
		return;
	}
	if(newDomain === '' && '${seoPublish}' === 'true'){
		var dialog = parent.layer || layer;
		var domain = $('<span>').text(oldDomain).html();
		dialog.confirm('解绑后，主域名 <b>' + domain + '</b> 和所有附加域名将立即停止访问本网站。'
			+ '<br>重新绑定前，无法生成整站或上传图片、附件。'
			+ '<br>已发布的页面、附件和附加域名设置会保留。换用新域名后，含原域名的链接可能失效。', {
			title: '确认解除主域名绑定？',
			btn: ['确认解绑', '取消']
		}, function(index){
			dialog.close(index);
			saveDomain('', oldDomain);
		});
		return;
	}
	saveDomain(newDomain);
}

function saveDomain(newDomain, confirmedDomain){
	if(newDomain.length == 0){
		msg.loading("解绑中");
	}else{
		msg.loading("绑定中");
	}
	var params = {bindDomain: newDomain};
	if(confirmedDomain){
		params.confirmedDomain = confirmedDomain;
	}
	$.post("/sites/updateBindDomain.do", params, function(data){
		msg.close();
		if(data.result == '1'){
			if(newDomain.length == 0){
				msg.success("已解绑", function(){
					//刷新当前页面
					location.reload();
				});
			}else{
				msg.success("绑定成功", function(){
					//刷新当前页面
					location.reload();
				});
			}
			
	 	}else if(data.result == '0'){
	 		msg.failure(data.info);
	 	}else{
	 		msg.failure('操作失败');
	 	}
	});
}
</script>

<jsp:include page="/wm/common/foot.jsp"></jsp:include> 
<style>
html{
	overflow: hidden;
}
</style>
