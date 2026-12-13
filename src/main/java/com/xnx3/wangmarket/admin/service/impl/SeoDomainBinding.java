package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.JSchException;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.util.DomainUtil;

/** SEO 发布机的域名初始化，沿用原项目的站点目录与 Nginx 安装位置。 */
final class SeoDomainBinding {

	private static final Logger LOGGER = Logger.getLogger(SeoDomainBinding.class.getName());
	private static final String VHOSTS = "/mnt/nginx/conf/vhosts/";
	private static final String NGINX = "/mnt/nginx/sbin/nginx";

	private SeoDomainBinding() { }

	static BaseVO bind(Integer siteId, String domain) {
		return bind(siteId, domain, SeparatedSitePublisher::runRemoteCommand);
	}

	static BaseVO bind(Integer siteId, String domain, RemoteCommand remote) {
		String normalized = DomainUtil.normalizeBindDomain(domain);
		if (normalized == null || normalized.isEmpty()) {
			return BaseVO.failure("请填写有效的绑定域名");
		}
		// 编号目录和域名目录使用同一个父目录，纯数字名称留给站点编号。
		if (normalized.matches("[0-9]+")) {
			return BaseVO.failure("SEO 站点的绑定域名不能只包含数字");
		}
		try {
			remote.run(configureCommand(siteId, normalized), "配置 SEO 发布机域名 " + normalized);
			return BaseVO.success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return BaseVO.failure("配置 SEO 发布机域名已中断，请重新提交");
		} catch (IOException | JSchException e) {
			LOGGER.log(Level.WARNING, "配置 SEO 发布机域名失败：" + normalized, e);
			return BaseVO.failure("配置 SEO 发布机域名失败：" + HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		}
	}

	private static String configureCommand(Integer siteId, String domain) {
		String root = SeparatedSitePublisher.WEB_ROOT + domain;
		String config = VHOSTS + domain + ".conf";
		String draft = siteId != null && siteId > 0 ? SeparatedSitePublisher.WEB_ROOT + siteId : "";
		String legacy = draft.isEmpty() ? "" : SeparatedSitePublisher.LEGACY_DRAFT_ROOT + siteId;
		// 域名已通过 DomainUtil 校验，可以安全地放入固定脚本与 Nginx 配置。
		// 同一把锁串行执行配置检测与重载，暂存文件不匹配 vhosts/*.conf。
		// 只允许重试内容相同的配置，保留发布机上手工维护的同名配置。
		String lockDraft = draft.isEmpty() ? "" : "flock -w 30 " + SeparatedSitePublisher.publishLock(draft) + " ";
		return lockDraft + "flock -w 30 " + VHOSTS + ".wangmarket-bind.lock /bin/sh -s <<'WANGMARKET_BIND'\n"
				+ "set -eu\n"
				+ "root=" + root + "\n"
				+ "config=" + config + "\n"
				+ "draft=" + draft + "\n"
				+ "legacy=" + legacy + "\n"
				+ "if [ -L \"$root\" ] || [ -L \"$config\" ]; then echo '站点目录或配置是符号链接' >&2; exit 1; fi\n"
				+ "if [ ! -e \"$draft\" ] && [ ! -L \"$draft\" ]; then draft=$legacy; fi\n"
				+ "if [ -L \"$draft\" ] || { [ -e \"$draft\" ] && [ ! -d \"$draft\" ]; }; then "
				+ "echo '站点编号目录不是普通目录' >&2; exit 1; fi\n"
				+ "if [ -d \"$draft\" ] && [ -e \"$root\" ]; then "
				+ "echo '域名目录已存在，请管理员检查，本站编号目录已保留' >&2; exit 1; fi\n"
				+ "tmp=$(mktemp \"${config}.tmp.XXXXXX\")\n"
				+ "created=0\n"
				+ "moved=0\n"
				+ "cleanup() {\n"
				+ "    status=$?\n"
				+ "    set +e\n"
				+ "    if [ \"$status\" -ne 0 ]; then\n"
				+ "        if [ \"$created\" -eq 1 ]; then rm -f -- \"$config\"; fi\n"
				+ "        if [ \"$moved\" -eq 1 ]; then\n"
				+ "            [ -z \"$mode\" ] || chmod \"$mode\" -- \"$root\"\n"
				+ "            if ! mv -nT -- \"$root\" \"$draft\" || [ -e \"$root\" ]; then "
				+ "echo '编号目录恢复失败，请管理员检查' >&2; fi\n"
				+ "        fi\n"
				+ "    fi\n"
				+ "    rm -f -- \"$tmp\"\n"
				+ "}\n"
				+ "trap cleanup EXIT\n"
				+ "trap 'exit 1' HUP INT TERM\n"
				+ "cat >\"$tmp\" <<'WANGMARKET_NGINX'\n"
				+ "server {\n"
				+ "    listen 80;\n"
				+ "    server_name " + domain + ";\n"
				+ "    root " + root + "/;\n"
				+ "    index index.html;\n"
				+ "}\n"
				+ "WANGMARKET_NGINX\n"
				+ "if [ -e \"$config\" ]; then\n"
				+ "    if [ ! -f \"$config\" ] || ! cmp -s \"$tmp\" \"$config\"; then "
				+ "echo '发布机已有不同的同名 Nginx 配置，请管理员检查' >&2; exit 1; fi\n"
				+ "else\n"
				+ "    ln -T -- \"$tmp\" \"$config\"\n"
				+ "    created=1\n"
				+ "fi\n"
				+ "check=$(" + NGINX + " -t 2>&1) || { printf '%s\\n' \"$check\" >&2; exit 1; }\n"
				+ "if printf '%s\\n' \"$check\" | grep -Fq 'conflicting server name \"" + domain + "\"'; then "
				+ "printf '%s\\n' \"$check\" >&2; exit 1; fi\n"
				// 语法检查通过才移动页面。重载失败时把目录和权限恢复，便于原样重试。
				+ "if [ -d \"$draft\" ]; then\n"
				+ "    mode=$(stat -c '%a' -- \"$draft\")\n"
				+ "    if [ \"$(stat -c '%d' -- \"$draft\")\" != \"$(stat -c '%d' -- "
				+ SeparatedSitePublisher.WEB_ROOT + ")\" ]; then echo '编号目录和域名目录必须位于同一文件系统' >&2; exit 1; fi\n"
				+ "    mv -nT -- \"$draft\" \"$root\"\n"
				+ "    if [ -e \"$draft\" ]; then echo '域名目录已存在' >&2; exit 1; fi\n"
				+ "    moved=1\n"
				+ "    chmod 755 -- \"$root\"\n"
				+ "else\n"
				+ "    mkdir -p -- \"$root\"\n"
				+ "fi\n"
				+ NGINX + " -s reload\n"
				+ "WANGMARKET_BIND\n";
	}

	@FunctionalInterface
	interface RemoteCommand {
		void run(String command, String step) throws IOException, JSchException, InterruptedException;
	}
}
