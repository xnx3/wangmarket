<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<!DOCTYPE HTML PUBLIC "-//W3C//DTD HTML 4.01 Transitional//EN">
<html>
	<head>
	<%-- 页签和正文统一使用前台访问时判定的暂停原因。 --%>
	<title><c:out value="${pauseReason}"/></title>
	<meta http-equiv="pragma" content="no-cache">
	<meta http-equiv="cache-control" content="no-cache">
	<meta http-equiv="expires" content="0">	
	
	<body>
		<div style="padding-top:250px; text-align:center;">
			<h1><c:out value="${pauseReason}"/></h1>
			<div>${url }</div>
		</div>

<jsp:include page="../common/translate.jsp"></jsp:include> 
<style> /* 显示多语种切换 */ .translateSelectLanguage{ display:block; } </style>