<%@ page contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<jsp:include page="../../iw/common/head.jsp">
    <jsp:param name="title" value="SSL管理"/>
</jsp:include>
<style>
.ssl { padding: 20px; line-height: 1.8; }
.ssl form { display: inline-block; }
.ssl input, .ssl select { padding: 6px; border: 1px solid #ccc; border-radius: 3px; }
.ssl h2, .ssl p, .ssl section { margin-bottom: 12px; }
.ssl .table-wrap { overflow-x: auto; }
.ssl td { overflow-wrap: anywhere; }
.ssl small { display: block; color: #616161; }
</style>
<main class="ssl">
    <h2>SSL管理</h2>
    <c:choose>
        <c:when test="${!enabled}">
            <p>自动 HTTPS 已关闭。请确认网站服务器已开放 80 和 443 端口，阅读并同意
                <a href="https://letsencrypt.org/repository/" target="_blank" rel="noopener">Let's Encrypt 订户协议</a>后，
                在管理后台的 application.properties 中设置 <code>https.enabled=true</code> 并重启后台。</p>
        </c:when>
        <c:when test="${admin}">
            <p><c:out value="${notice}"/></p>
            <p>系统自动申请和续期。管理后台会等本机附件域名证书生效后再自动跳转 HTTPS。</p>
        </c:when>
        <c:otherwise>
            <p>自定义域名解析到网站服务器后，系统将自动申请和续期证书。预览域名使用 HTTP。</p>
        </c:otherwise>
    </c:choose>
    <c:if test="${admin}">
        <section>
            <form id="search" method="get" action="index.do">
                <label>网站编号 <input type="number" min="0" name="siteid" value="<c:out value='${siteid}'/>"></label>
                <label>域名 <input name="domain" value="<c:out value='${domain}'/>"></label>
                <label>状态
                    <select name="status">
                        <option value="">全部</option>
                        <c:forTokens items="待申请,等待解析,申请失败,部署失败,已部署,暂停,已解绑" delims="," var="name">
                            <option ${status == name ? 'selected' : ''}><c:out value="${name}"/></option>
                        </c:forTokens>
                    </select>
                </label>
                <button class="layui-btn layui-btn-sm">查询</button>
            </form>
        </section>
    </c:if>
    <div class="table-wrap">
        <table class="layui-table">
            <thead><tr>
                <c:if test="${admin}"><th>网站编号或入口</th></c:if>
                <th>域名</th><th>状态</th>
                <c:if test="${admin}"><th>签发时间</th></c:if>
                <th>到期时间</th>
                <c:if test="${admin}"><th>下次处理</th><th>说明</th></c:if>
            </tr></thead>
            <tbody>
                <c:forEach items="${rows}" var="row">
                    <tr>
                        <c:if test="${admin}">
                            <td><c:out value="${row.type == 'admin' ? '管理后台' : row.type == 'attachments' ? '公共附件' : row.siteid}"/></td>
                        </c:if>
                        <td><c:out value="${row.domain}"/></td>
                        <td><c:out value="${row.status}"/></td>
                        <c:if test="${admin}"><td><c:out value="${row.applied}"/></td></c:if>
                        <td><c:out value="${row.expires}"/><small><c:out value="${row.remaining}"/></small></td>
                        <c:if test="${admin}">
                            <td><c:out value="${enabled and row.status != '暂停' and row.status != '已解绑' ? row.retry : '—'}"/></td>
                            <td>
                                <c:out value="${row.error}"/>
                                <c:if test="${enabled and (row.status == '等待解析' or row.status == '部署失败')}">
                                    <form method="post" action="recheck.do">
                                        <input type="hidden" name="token" value="<c:out value='${sessionScope.sslToken}'/>">
                                        <input type="hidden" name="domain" value="<c:out value='${row.domain}'/>">
                                        <button class="layui-btn layui-btn-sm">重新检查</button>
                                    </form>
                                </c:if>
                            </td>
                        </c:if>
                    </tr>
                </c:forEach>
            </tbody>
        </table>
    </div>
    <c:if test="${empty rows}"><p>暂无域名记录</p></c:if>
    <c:if test="${admin and (page > 1 or more)}">
        <c:if test="${page > 1}"><button class="layui-btn layui-btn-sm" form="search" name="page" value="${page - 1}">上一页</button></c:if>
        第 ${page} 页
        <c:if test="${more}"><button class="layui-btn layui-btn-sm" form="search" name="page" value="${page + 1}">下一页</button></c:if>
    </c:if>
</main>
</body>
</html>
