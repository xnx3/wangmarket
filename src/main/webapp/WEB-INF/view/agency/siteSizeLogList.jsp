<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<%@ taglib uri="http://www.xnx3.com/java_xnx3/xnx3_tld" prefix="x" %>
<jsp:include page="../iw/common/head.jsp">
	<jsp:param name="title" value="站币变动明细"/>
</jsp:include>

<table class="layui-table iw_table">
	<thead>
		<tr>
			<th>变动数量（站币）</th>
			<th>变动前余额</th>
			<th>变动后余额</th>
			<%-- 历史流水只记录关联编号，可能对应网站或代理。 --%>
			<th>关联 ID</th>
			<th>时间</th>
		</tr> 
	</thead>
	<tbody>
		<c:forEach items="${list}" var="change">
			<tr>
				<td><c:if test="${change.siteSizeChange > 0}">+</c:if>${change.siteSizeChange}</td>
				<td>${change.changeBefore}</td>
				<td>${change.changeAfter}</td>
				<td>${change.goalid > 0 ? change.goalid : '—'}</td>
				<td><x:time linuxTime="${change.addtime}" format="yyyy-MM-dd HH:mm:ss"></x:time></td>
			</tr>
		</c:forEach>
		<c:if test="${empty list}">
			<tr><td colspan="5">暂无站币变动记录</td></tr>
		</c:if>
	</tbody>
</table>
<!-- 通用分页跳转 -->
<jsp:include page="../iw/common/page.jsp" ></jsp:include>

<jsp:include page="../iw/common/foot.jsp"></jsp:include>
